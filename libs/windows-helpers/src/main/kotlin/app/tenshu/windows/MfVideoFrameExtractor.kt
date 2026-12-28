package app.tenshu.windows

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * One still frame out of a video, through **Media Foundation** over FFM — the poster frame a Windows
 * Control mints for a video, the twin of Android's `MediaMetadataRetriever` and iOS's
 * `AVAssetImageGenerator` (`photos-video-support.md` §16). H.264 decodes on every Windows 10/11;
 * HEVC — every iPhone video since 2017 — needs the Store's *HEVC Video Extensions*, the same package
 * the HEIC path names ([WicImageDecoder.HeifSupport.MISSING_HEVC]).
 *
 * ⚠⚠ **This object must load on a JVM without `java.lang.foreign`**, like [WicImageDecoder]: every FFM
 * type lives in [MfBindings], reached only inside a `runCatching`, and every failure is an [Outcome].
 * The one throw is [InterruptedException], which is the caller's own cancellation and is never
 * swallowed.
 *
 * ⚠⚠ **In memory only.** The bytes are decrypted user content: they are copied once into a native
 * `HGLOBAL`, read by Media Foundation through an `IStream` over it, and zeroed before the last
 * reference goes. Nothing is written to disk, so the threat model's A5 (transient plaintext) surface
 * is unchanged — which is also why this does not take a file or URL source: the plaintext is not on
 * disk at the point a poster is minted (the upload holds it in memory; a read decrypts it).
 *
 * ⚠ COM and MF: the first use keeps the process's multithreaded apartment alive for good
 * (`CoIncrementMTAUsage`) and calls `MFStartup` once, never `MFShutdown`. Every extraction runs on a
 * worker thread of this object's own pool, and each worker joins the MTA itself
 * (`CoInitializeEx(COINIT_MULTITHREADED)`, balanced when the worker retires) — so the caller's thread,
 * whatever its apartment, is never initialised or uninitialised here. The worker is also what bounds a
 * call: the caller waits at most its timeout, and the worker gives up between two samples once told.
 */
object MfVideoFrameExtractor {

    /**
     * One frame: `width × height` packed ARGB, row-major, opaque, **already upright** — the track's
     * rotation (an iPhone's portrait video is stored on its side) is applied here, so the caller treats
     * it as a picture with nothing left to turn. [timestampUs] is where the frame sits in the video.
     */
    class Frame(val width: Int, val height: Int, val argb: IntArray, val timestampUs: Long) {
        init {
            require(width > 0 && height > 0 && argb.size == width * height) { "${argb.size} pixels is not a ${width}x$height frame" }
        }
    }

    sealed interface Outcome {
        class Decoded(val frame: Frame) : Outcome

        /**
         * Media Foundation has nothing that reads these bytes: no container source for them
         * (`MF_E_UNSUPPORTED_BYTESTREAM_TYPE`), or no decoder for the video track
         * (`MF_E_TOPO_CODEC_NOT_FOUND`). For an iPhone's HEVC clip that is the missing *HEVC Video
         * Extensions*. [videoFormat] is the track's FourCC (`HEVC`, `H264`, …) when the container was
         * read far enough to say.
         */
        class NoCodec(val videoFormat: String?) : Outcome {
            override fun toString(): String = "NoCodec($videoFormat)"
        }

        /**
         * Not now: the call ran out of time (the caller's timeout, or the worker told to stop), ran out
         * of memory, or Media Foundation has not started yet ([Availability.NOT_NOW]). ⚠ Transient,
         * unlike [Failed]: the same bytes may well decode on a less busy machine, so a caller that
         * records a decline for good must not record this one.
         */
        data object TryLater : Outcome

        /** Not Windows, no FFM, no video track, or a corrupt or truncated file. */
        data object Failed : Outcome
    }

    private val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

    private val loadLock = Any()

    @Volatile
    private var loaded: MfBindings? = null

    /** The last failed load, or `null` if none has failed. */
    @Volatile
    private var lastFailure: LoadFailure? = null

    private class LoadFailure(val atNanos: Long, val transient: Boolean)

    /** Whether Media Foundation can be used here — and, when it cannot, whether that is for good. */
    enum class Availability {
        AVAILABLE,

        /**
         * ⚠ Not now: `MFStartup` failed or did not answer in time (a cold boot), or the load was
         * interrupted. Asked again after [LOAD_RETRY_MS]; a caller that records declines for good
         * must treat this as a failure to retry, never as "this platform has no decoder".
         */
        NOT_NOW,

        /** Not Windows, a JVM without FFM, a 32-bit JVM, a missing export: nothing to retry. */
        UNAVAILABLE,
    }

    /**
     * Loads the bindings on first use. ⚠ Only a success is kept for the process: a failed load is
     * asked again after [LOAD_RETRY_MS], and an interrupted one is not recorded at all — otherwise one
     * bad moment would switch posters off until a restart.
     */
    fun availability(): Availability {
        if (!isWindows) return Availability.UNAVAILABLE
        if (loaded != null) return Availability.AVAILABLE
        synchronized(loadLock) {
            if (loaded != null) return Availability.AVAILABLE
            lastFailure?.let { failure ->
                if (System.nanoTime() - failure.atNanos < LOAD_RETRY_MS * 1_000_000) {
                    return if (failure.transient) Availability.NOT_NOW else Availability.UNAVAILABLE
                }
            }
            return try {
                loaded = MfBindings.load()
                Availability.AVAILABLE
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                Availability.NOT_NOW
            } catch (e: MfStartupException) {
                lastFailure = LoadFailure(System.nanoTime(), transient = true)
                Availability.NOT_NOW
            } catch (e: Throwable) {
                if (e is VirtualMachineError && e !is OutOfMemoryError) throw e
                lastFailure = LoadFailure(System.nanoTime(), transient = false)
                Availability.UNAVAILABLE
            }
        }
    }

    internal fun bindings(): MfBindings? = if (availability() == Availability.AVAILABLE) loaded else null

    /**
     * Whether Media Foundation is callable right now: Windows, a 64-bit JVM with FFM, every symbol
     * resolved and `MFStartup` answered ([availability] says why not). A codec missing for one file is
     * that file's [Outcome.NoCodec], not this.
     */
    fun isAvailable(): Boolean = availability() == Availability.AVAILABLE

    /** How long a failed load stands before the next use tries again. */
    const val LOAD_RETRY_MS: Long = 60_000

    /**
     * Decodes the frame at the position [positionUsFor] picks from the video's duration (microseconds;
     * `0` when the container declares none). ⚠ The frame is the **sync frame at or before** that
     * position — Media Foundation's seek lands on the preceding key frame and this takes the first
     * picture decoded from there, as Android's `OPTION_CLOSEST_SYNC` takes a key frame rather than
     * decoding forward. A clip that yields nothing from that point is read once more from its start.
     *
     * [contentType] (`video/mp4`, `video/quicktime`, … — [contentTypeFor]) tells Media Foundation
     * which container to expect; `null` leaves it to sniff the bytes.
     *
     * Blocks for at most [timeoutMs] (answering [Outcome.TryLater] past it). ⚠ Throws
     * [InterruptedException] when the calling thread is interrupted while it waits, with the thread's
     * interrupt status set again: a cancellation is the caller's, not a failure to report.
     */
    fun extractFrame(
        bytes: ByteArray,
        contentType: String? = null,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        positionUsFor: (durationUs: Long) -> Long = { 0L },
    ): Outcome {
        if (bytes.isEmpty()) return Outcome.NoCodec(null)
        val decoded = onReader(bytes, contentType, timeoutMs, MfBindings.MF_VIDEO_FORMAT_RGB32) { b, reader, stop ->
            b.poster(reader, positionUsFor, stop)
        }
        return when (decoded) {
            is Decode.Done -> Outcome.Decoded(decoded.value)
            is Decode.NoCodec -> Outcome.NoCodec(decoded.videoFormat)
            Decode.TryLater, Decode.OutOfTime -> Outcome.TryLater
            Decode.Failed -> Outcome.Failed
        }
    }

    /**
     * The answer of every call that reads a video ([decodeClip], [decodeNv12]) or writes one
     * ([MfH264Mp4Writer]) — [Outcome]'s four cases around any value.
     */
    sealed interface Decode<out T> {
        class Done<T>(val value: T) : Decode<T>

        /** As [Outcome.NoCodec]: no container source, or no decoder for the track ([videoFormat]). */
        class NoCodec(val videoFormat: String?) : Decode<Nothing> {
            override fun toString(): String = "NoCodec($videoFormat)"
        }

        /** Out of memory, or Media Foundation not started yet. Transient. */
        data object TryLater : Decode<Nothing>

        /**
         * The call's own time budget ran out (the caller's timeout, or the worker told to stop). ⚠ Kept
         * apart from [TryLater] because a caller may judge it differently: the poster retries it, the
         * `MOTION` mint — like Android's, on its decode and encode budgets — declines a file that is
         * simply too slow, rather than spending the budget again on every backfill tick.
         */
        data object OutOfTime : Decode<Nothing>

        /** As [Outcome.Failed]: not Windows, no FFM, no video track, a corrupt file, a frame over the caps. */
        data object Failed : Decode<Nothing>
    }

    /**
     * One decoded frame in NV12 — the visible picture only, packed: [width] × [height] luma bytes,
     * then [chromaHeight] rows of [chromaWidth] interleaved U, V pairs. **As stored**: the track's
     * rotation is not applied ([VideoTrack.rotationDegrees] says what is still to turn).
     */
    class Nv12Frame(val width: Int, val height: Int, val data: ByteArray, val timestampUs: Long) {
        val chromaWidth: Int get() = (width + 1) / 2
        val chromaHeight: Int get() = (height + 1) / 2
        val uvOffset: Int get() = width * height
        val uvRowBytes: Int get() = chromaWidth * 2

        init {
            require(width > 0 && height > 0 && data.size == width * height + chromaWidth * 2 * chromaHeight) {
                "${data.size} bytes is not a ${width}x$height NV12 frame"
            }
        }
    }

    /** What [decodeNv12] knows of the track before its first frame. */
    class VideoTrack(val durationUs: Long, val rotationDegrees: Int, val videoFormat: String?)

    /**
     * Every frame of a short clip, from its start, upright and opaque — the grid player's whole
     * decode, done once so that playback is only a clock (`photos-video-support.md` §17). More than
     * [maxFrames] frames, a frame past [maxLongEdge], or more than [maxPixels] in all, is
     * [Decode.Failed]: a `MOTION` clip is ~36 frames at 256 px, and a blob far past that is not one.
     */
    fun decodeClip(
        bytes: ByteArray,
        contentType: String? = "video/mp4",
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        maxFrames: Int = MAX_CLIP_FRAMES,
        maxLongEdge: Int = Int.MAX_VALUE,
        maxPixels: Long = MAX_CLIP_PIXELS,
    ): Decode<List<Frame>> {
        if (bytes.isEmpty()) return Decode.NoCodec(null)
        return onReader(bytes, contentType, timeoutMs, MfBindings.MF_VIDEO_FORMAT_RGB32) { _, reader, stop ->
            val frames = ArrayList<Frame>()
            var pixels = 0L
            while (true) {
                val frame = reader.next(stop) { sample, format, ts ->
                    // ⚠ Refused before the copy: a frame past the caps is never allocated at all.
                    val pixelsHere = format.visibleWidth.toLong() * format.visibleHeight
                    if (maxOf(format.visibleWidth, format.visibleHeight) > maxLongEdge ||
                        frames.size >= maxFrames || pixels + pixelsHere > maxPixels
                    ) {
                        throw MfException(MfFfm.E_FAIL)
                    }
                    reader.bgra(sample, format, ts)
                } ?: break
                pixels += frame.argb.size
                frames += frame
            }
            if (frames.isEmpty()) throw MfException(MfFfm.E_FAIL)
            frames
        }
    }

    /**
     * The frames of a video in NV12, from the key frame at or before [seekUsFor]'s answer (given the
     * duration in microseconds, 0 when undeclared) — the `MOTION` mint's decode. Each frame is offered
     * to [onFrame] with its presentation time; [onFrame] copies it out only by calling the supplier,
     * and stops the decode by answering `false`. A seek that yields nothing is read again from the
     * start. ⚠ [onFrame] runs on the extractor's worker, not the caller's thread.
     */
    fun decodeNv12(
        bytes: ByteArray,
        contentType: String? = null,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        seekUsFor: (durationUs: Long) -> Long = { 0L },
        onFrame: (track: VideoTrack, timestampUs: Long, frame: () -> Nv12Frame) -> Boolean,
    ): Decode<Unit> {
        if (bytes.isEmpty()) return Decode.NoCodec(null)
        return onReader(bytes, contentType, timeoutMs, MfBindings.MF_VIDEO_FORMAT_NV12) { _, reader, stop ->
            val track = VideoTrack(reader.durationUs, reader.rotation, reader.fourCc)
            val target = seekUsFor(track.durationUs).coerceAtLeast(0L)
            var retryFromStart = target > 0L && reader.seek(target)
            var any = false
            while (true) {
                val more = reader.next(stop) { sample, format, ts ->
                    onFrame(track, ts) { reader.nv12(sample, format, ts) }
                }
                if (more == null && !any && retryFromStart) {
                    retryFromStart = false
                    reader.seek(0L)
                    continue
                }
                if (more != true) break
                any = true
            }
        }
    }

    /**
     * [block] over an open reader on a worker, its throws as a [Decode]: no codec, transient (out of
     * time, memory, or MF not started), or failed. ⚠ A JVM error other than running out of memory is
     * rethrown, and so is the caller's [InterruptedException].
     */
    private fun <T> onReader(
        bytes: ByteArray,
        contentType: String?,
        timeoutMs: Long,
        subtype: String,
        block: (MfBindings, MfBindings.Reader, stop: () -> Boolean) -> T,
    ): Decode<T> {
        val b = bindings()
            // A load that may yet succeed is a transient answer, never a decline.
            ?: return if (availability() == Availability.NOT_NOW) Decode.TryLater else Decode.Failed
        return b.onWorker<Decode<T>>(timeoutMs, timedOut = Decode.OutOfTime) { stop ->
            try {
                Decode.Done(b.withReader(bytes, contentType, subtype) { reader -> block(b, reader, stop) })
            } catch (e: Throwable) {
                failure(e)
            }
        }
    }

    /** A worker's throw as its [Decode]; ⚠ a JVM error other than running out of memory is rethrown. */
    internal fun failure(e: Throwable): Decode<Nothing> {
        if (e is VirtualMachineError && e !is OutOfMemoryError) throw e
        if (e is MfNoCodecException) return Decode.NoCodec(e.videoFormat)
        // Memory pressure is transient too: the same clip may well fit once the machine is less busy.
        if (e is OutOfMemoryError) return Decode.TryLater
        return when ((e as? MfException)?.hresult) {
            MfBindings.E_ABORT -> Decode.OutOfTime
            MfBindings.E_OUTOFMEMORY -> Decode.TryLater
            else -> Decode.Failed
        }
    }

    /**
     * The container [bytes] are, by their first bytes, as [contentTypeFor] would name it from an
     * extension — for a caller that holds the bytes but no file name (the `MOTION` mint). ⚠ A memory
     * stream has no URL, so without a type a container whose handler is a Store extension (WebM) is
     * never found. `null` for anything not recognised; the resolver then sniffs.
     */
    fun contentTypeOf(bytes: ByteArray): String? {
        fun at(offset: Int, text: String) =
            bytes.size >= offset + text.length && text.indices.all { bytes[offset + it] == text[it].code.toByte() }
        return when {
            // ISO base media: size, then `ftyp` and the major brand — `qt  ` is QuickTime.
            at(4, "ftyp") -> if (at(8, "qt  ")) "video/quicktime" else if (at(8, "3g2")) "video/3gpp2" else if (at(8, "3gp")) "video/3gpp" else "video/mp4"
            // An old QuickTime file may open on its `moov`/`mdat`/`wide` atom with no `ftyp`.
            at(4, "moov") || at(4, "mdat") || at(4, "wide") || at(4, "free") -> "video/quicktime"
            // EBML: Matroska, or WebM when its DocType says so.
            bytes.size >= 4 && bytes[0] == 0x1A.toByte() && bytes[1] == 0x45.toByte() && bytes[2] == 0xDF.toByte() && bytes[3] == 0xA3.toByte() ->
                if (String(bytes, 0, minOf(bytes.size, 64), Charsets.ISO_8859_1).contains("webm")) "video/webm" else "video/x-matroska"
            at(0, "RIFF") && at(8, "AVI ") -> "video/avi"
            // The ASF header object's GUID: 30 26 B2 75 8E 66 CF 11.
            bytes.size >= 4 && bytes[0] == 0x30.toByte() && bytes[1] == 0x26.toByte() && bytes[2] == 0xB2.toByte() && bytes[3] == 0x75.toByte() -> "video/x-ms-asf"
            else -> null
        }
    }

    /**
     * The MIME type Media Foundation's source resolver knows a container by, from [fileName]'s
     * extension; `null` for one it is left to sniff.
     */
    fun contentTypeFor(fileName: String): String? = when (fileName.substringAfterLast('.', "").lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "mov", "qt" -> "video/quicktime"
        "3gp" -> "video/3gpp"
        "3g2" -> "video/3gpp2"
        "wmv" -> "video/x-ms-wmv"
        "asf" -> "video/x-ms-asf"
        "avi" -> "video/avi"
        "mkv" -> "video/x-matroska"
        // ⚠ The resolver finds a handler by URL extension or this type, and a memory stream has no URL:
        // without it a WebM never meets the byte-stream handler a Store extension registers.
        "webm" -> "video/webm"
        else -> null
    }

    /** How long [extractFrame] waits by default — one poster, a decode from the nearest key frame. */
    const val DEFAULT_TIMEOUT_MS: Long = 20_000

    /** The largest frame copied out (8K is 33 MP): a memory bound, as `WIC_DECODE_CEILING` is for WIC. */
    internal const val MAX_FRAME_PIXELS: Long = 8_192L * 8_192L

    /** [decodeClip]'s frame bound: a `MOTION` clip is 3 s at 12 fps; 240 is 20 s of it. */
    const val MAX_CLIP_FRAMES: Int = 240

    /** [decodeClip]'s memory bound, in pixels over all frames (64 MP is 256 MB of ARGB). */
    const val MAX_CLIP_PIXELS: Long = 64L * 1024 * 1024

    /**
     * The EXIF orientation that turns a frame stored under Media Foundation's [rotation]
     * (`MF_MT_VIDEO_ROTATION`, degrees) upright, or 1 for none.
     *
     * ⚠⚠ The SDK's header calls the value an anticlockwise rotation, and reading it that way turns every
     * portrait clip upside down. What the MPEG-4 source actually reports is the **clockwise turn that
     * shows the frame** — an iPhone portrait clip, whose `tkhd` matrix says "turn 90° clockwise", reads
     * 90, the same number Android's `METADATA_KEY_VIDEO_ROTATION` gives. So 90 is EXIF 6 and 270 is
     * EXIF 8; `MfVideoFrameExtractorTest.aRotatedTrackIsTurnedUpright` pins it on a patched matrix.
     */
    internal fun orientationFor(rotation: Int): Int = when (((rotation % 360) + 360) % 360) {
        90 -> 6
        180 -> 3
        270 -> 8
        else -> 1
    }
}

/** A failed Media Foundation or COM call and its `HRESULT`. */
internal class MfException(val hresult: Int) : RuntimeException("HRESULT 0x%08X".format(hresult))

/** Nothing here reads the container (`videoFormat` null) or decodes the track ([MfVideoFrameExtractor.Decode.NoCodec]). */
internal class MfNoCodecException(val videoFormat: String?) : RuntimeException("no codec for $videoFormat")

/** `MFStartup` failed or did not answer in time — a load worth trying again ([MfVideoFrameExtractor.Availability.NOT_NOW]). */
internal class MfStartupException(cause: Throwable?) : RuntimeException("MFStartup did not succeed", cause)

/**
 * Every `java.lang.foreign` reference of [MfVideoFrameExtractor].
 *
 * Interface ids, attribute keys and vtable slots are the Windows SDK's (`mfidl.h`, `mfobjects.h`,
 * `mfreadwrite.h`, `mfapi.h`), each slot counted from `IUnknown` (`QueryInterface` 0, `AddRef` 1,
 * `Release` 2) — see [MfFfm].
 */
internal class MfBindings private constructor(
    private val coInitializeEx: MethodHandle,
    private val coUninitialize: MethodHandle,
    internal val functions: Functions,
) {

    /** The flat exports this uses, resolved once. */
    internal class Functions(
        val mfStartup: MethodHandle,
        val mfCreateAttributes: MethodHandle,
        val mfCreateMediaType: MethodHandle,
        val mfCreateByteStreamOnStream: MethodHandle,
        val mfCreateSourceReaderFromByteStream: MethodHandle,
        val createStreamOnHGlobal: MethodHandle,
        val globalAlloc: MethodHandle,
        val globalLock: MethodHandle,
        val globalUnlock: MethodHandle,
        val globalFree: MethodHandle,
        val mfCreateSinkWriterFromUrl: MethodHandle,
        val mfCreateMemoryBuffer: MethodHandle,
        val mfCreateSample: MethodHandle,
        val shCreateMemStream: MethodHandle,
    )

    private val workerCount = AtomicInteger()

    /**
     * The workers. Cached rather than a single thread so two calls never queue behind each other's
     * timeout — the caller's own lane (`MediaWorkBudget`) is what bounds how many run at once.
     */
    private val workers: ExecutorService = Executors.newCachedThreadPool { work ->
        Thread({ inMta(work) }, "mf-video-frame-${workerCount.incrementAndGet()}").apply { isDaemon = true }
    }

    /** Runs [work] with this thread in the MTA, balanced: the pool retires an idle thread after a minute. */
    private fun inMta(work: Runnable) {
        val joined = (coInitializeEx.invokeWithArguments(MemorySegment.NULL, COINIT_MULTITHREADED) as Int) >= 0
        try {
            work.run()
        } finally {
            if (joined) coUninitialize.invokeWithArguments()
        }
    }

    /**
     * [task] on a worker, waited for at most [timeoutMs]. Past it the worker is told to stop (it checks
     * between two samples) and the answer is [timedOut]; an interrupted wait tells it the same and
     * rethrows. A throw out of [task] is rethrown here.
     */
    fun <T> onWorker(timeoutMs: Long, timedOut: T, task: (stop: () -> Boolean) -> T): T {
        val stopped = AtomicBoolean(false)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val stop = { stopped.get() || System.nanoTime() - deadline > 0 }
        val future = workers.submit(Callable { task(stop) })
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            stopped.set(true)
            timedOut
        } catch (e: InterruptedException) {
            stopped.set(true)
            Thread.currentThread().interrupt()
            throw e
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    /**
     * Opens a source reader over [bytes] decoding the first video track to [subtype] (RGB32 or NV12)
     * and hands it to [use]. Every COM object is released and the native copy of the bytes zeroed
     * before this returns, whatever it answers. ⚠ Throws [MfNoCodecException] when nothing here reads
     * the container or decodes the track; a [Reader] must not escape [use].
     */
    fun <T> withReader(
        bytes: ByteArray,
        contentType: String?,
        subtype: String,
        use: (Reader) -> T,
    ): T = Arena.ofConfined().use { arena ->
        val size = bytes.size.toLong()
        val global = functions.globalAlloc.invokeWithArguments(GMEM_MOVEABLE, size) as MemorySegment
        if (global == MemorySegment.NULL) throw OutOfMemoryError("GlobalAlloc of $size bytes")
        var stream: MemorySegment? = null
        val held = ArrayList<MemorySegment>()
        try {
            withGlobal(global, size) { MemorySegment.copy(MemorySegment.ofArray(bytes), 0L, it, 0L, size) }
            // fDeleteOnRelease: the stream frees the HGLOBAL with its last reference, so a reference
            // Media Foundation still holds can never outlive the memory under it.
            stream = MfFfm.out(arena) { functions.createStreamOnHGlobal.invokeWithArguments(global, 1, it) as Int }
            val byteStream = MfFfm.out(arena) {
                functions.mfCreateByteStreamOnStream.invokeWithArguments(stream, it) as Int
            }.also(held::add)
            if (contentType != null) setContentType(arena, byteStream, contentType)

            val attributes = MfFfm.out(arena) { functions.mfCreateAttributes.invokeWithArguments(it, 1) as Int }.also(held::add)
            MfFfm.hr(
                MfFfm.call(
                    attributes, MfFfm.ATTRIBUTES_SET_UINT32, MfFfm.PTR_INT_ARGS,
                    MfFfm.guid(arena, MF_SOURCE_READER_ENABLE_VIDEO_PROCESSING), 1,
                ),
            )
            val readerSlot = arena.allocate(MfFfm.PTR)
            val created = functions.mfCreateSourceReaderFromByteStream.invokeWithArguments(byteStream, attributes, readerSlot) as Int
            if (created == MF_E_UNSUPPORTED_BYTESTREAM_TYPE) throw MfNoCodecException(null)
            MfFfm.hr(created)
            val reader = readerSlot.get(MfFfm.PTR, 0L)
            if (reader == MemorySegment.NULL) throw MfException(MfFfm.E_POINTER)
            held += reader
            use(openReader(arena, reader, subtype))
        } finally {
            held.asReversed().forEach { runCatching { MfFfm.release(it) } }
            // The bytes are decrypted user content: leave none of them behind, even in memory a
            // straggling reference still keeps alive until it lets go.
            runCatching { withGlobal(global, size) { it.fill(0.toByte()) } }
            val owner = stream
            if (owner != null) runCatching { MfFfm.release(owner) } else functions.globalFree.invokeWithArguments(global)
        }
    }

    internal inline fun withGlobal(global: MemorySegment, size: Long, block: (MemorySegment) -> Unit) {
        val pointer = functions.globalLock.invokeWithArguments(global) as MemorySegment
        if (pointer == MemorySegment.NULL) throw MfException(MfFfm.E_FAIL)
        try {
            block(pointer.reinterpret(size))
        } finally {
            functions.globalUnlock.invokeWithArguments(global)
        }
    }

    /** Names the container for the source resolver (`MF_BYTESTREAM_CONTENT_TYPE`); best effort. */
    private fun setContentType(arena: Arena, byteStream: MemorySegment, contentType: String) {
        val attributes = MfFfm.queryInterface(arena, byteStream, IID_IMF_ATTRIBUTES) ?: return
        try {
            MfFfm.call(
                attributes, MfFfm.ATTRIBUTES_SET_STRING, MfFfm.PTR_PTR_ARGS,
                MfFfm.guid(arena, MF_BYTESTREAM_CONTENT_TYPE), MfFfm.wide(arena, contentType),
            )
        } finally {
            MfFfm.release(attributes)
        }
    }

    /** Selects the first video track alone and asks for [subtype]; the track's codec decides NoCodec. */
    private fun openReader(arena: Arena, reader: MemorySegment, subtype: String): Reader {
        MfFfm.hr(MfFfm.call(reader, READER_SET_STREAM_SELECTION, MfFfm.INT_INT_ARGS, ALL_STREAMS, 0))
        // No video track is not a missing codec: the file is not a video this can take a frame from.
        MfFfm.hr(MfFfm.call(reader, READER_SET_STREAM_SELECTION, MfFfm.INT_INT_ARGS, FIRST_VIDEO_STREAM, 1))
        val native = nativeFormat(arena, reader)

        val wanted = MfFfm.out(arena) { functions.mfCreateMediaType.invokeWithArguments(it) as Int }
        val set = try {
            MfFfm.hr(MfFfm.call(wanted, MfFfm.ATTRIBUTES_SET_GUID, MfFfm.PTR_PTR_ARGS, MfFfm.guid(arena, MF_MT_MAJOR_TYPE), MfFfm.guid(arena, MF_MEDIA_TYPE_VIDEO)))
            MfFfm.hr(MfFfm.call(wanted, MfFfm.ATTRIBUTES_SET_GUID, MfFfm.PTR_PTR_ARGS, MfFfm.guid(arena, MF_MT_SUBTYPE), MfFfm.guid(arena, subtype)))
            MfFfm.call(reader, READER_SET_CURRENT_MEDIA_TYPE, MfFfm.INT_PTR_PTR_ARGS, FIRST_VIDEO_STREAM, MemorySegment.NULL, wanted)
        } finally {
            MfFfm.release(wanted)
        }
        if (set == MF_E_TOPO_CODEC_NOT_FOUND || set == MF_E_INVALIDMEDIATYPE) throw MfNoCodecException(native.fourCc)
        MfFfm.hr(set)
        return Reader(arena, reader, native, currentFormat(arena, reader))
    }

    /**
     * One open source reader: the track's [rotation] and coding, its duration, a seek, and the decoded
     * samples one at a time. Lives only inside [withReader].
     */
    inner class Reader internal constructor(
        private val arena: Arena,
        private val reader: MemorySegment,
        private val native: NativeFormat,
        private var format: Format,
    ) {
        private val actualStream = arena.allocate(MfFfm.INT)
        private val flagsSlot = arena.allocate(MfFfm.INT)
        private val timestamp = arena.allocate(MfFfm.LONG)
        private val sampleSlot = arena.allocate(MfFfm.PTR)

        /** The clockwise turn that shows the frame (see [MfVideoFrameExtractor.orientationFor]). */
        val rotation: Int get() = native.rotation

        val fourCc: String? get() = native.fourCc

        val durationUs: Long by lazy { durationUs(arena, reader) }

        /** Seeks to [positionUs]; `false` when the source cannot. Lands on the key frame at or before it. */
        fun seek(positionUs: Long): Boolean = seek(arena, reader, positionUs)

        /**
         * The next decoded sample, handed to [read] with its presentation time and released after, or
         * `null` at the end of the stream. Checks [stop] between reads.
         */
        fun <R> next(stop: () -> Boolean, read: (sample: MemorySegment, format: Format, timestampUs: Long) -> R): R? {
            repeat(MAX_READS) {
                if (stop()) throw MfException(E_ABORT)
                sampleSlot.set(MfFfm.PTR, 0L, MemorySegment.NULL)
                MfFfm.hr(
                    MfFfm.call(
                        reader, READER_READ_SAMPLE, MfFfm.READ_SAMPLE_ARGS,
                        FIRST_VIDEO_STREAM, 0, actualStream, flagsSlot, timestamp, sampleSlot,
                    ),
                )
                val flags = flagsSlot.get(MfFfm.INT, 0L)
                val sample = sampleSlot.get(MfFfm.PTR, 0L)
                try {
                    if (flags and READERF_ERROR != 0) throw MfException(MfFfm.E_FAIL)
                    // Either change can move the frame size; a copy must never read by a stale one.
                    if (flags and (READERF_CURRENT_MEDIA_TYPE_CHANGED or READERF_NATIVE_MEDIA_TYPE_CHANGED) != 0) {
                        format = currentFormat(arena, reader)
                    }
                    if (sample != MemorySegment.NULL) {
                        if (stop()) throw MfException(E_ABORT)
                        return read(sample, format, timestamp.get(MfFfm.LONG, 0L) / 10)
                    }
                } finally {
                    if (sample != MemorySegment.NULL) MfFfm.release(sample)
                }
                if (flags and READERF_END_OF_STREAM != 0) return null
            }
            throw MfException(MfFfm.E_FAIL)
        }

        /** [sample] as an upright opaque ARGB frame — the reader must have been opened for RGB32. */
        fun bgra(sample: MemorySegment, format: Format, timestampUs: Long): MfVideoFrameExtractor.Frame =
            copyFrame(arena, sample, format, native.rotation, timestampUs)

        /** [sample] as a packed NV12 frame of the visible picture — the reader must have been opened for NV12. */
        fun nv12(sample: MemorySegment, format: Format, timestampUs: Long): MfVideoFrameExtractor.Nv12Frame =
            copyNv12(arena, sample, format, timestampUs)
    }

    /**
     * The poster: the frame [positionUsFor] picks, or — when nothing decodes from there — the first
     * picture from the start, Android's `getFrameAtTime()` without a time.
     */
    fun poster(reader: Reader, positionUsFor: (Long) -> Long, stop: () -> Boolean): MfVideoFrameExtractor.Frame {
        val target = positionUsFor(reader.durationUs).coerceAtLeast(0L)
        if (target > 0L && reader.seek(target)) {
            reader.next(stop) { sample, format, ts -> reader.bgra(sample, format, ts) }?.let { return it }
            reader.seek(0L)
        }
        return reader.next(stop) { sample, format, ts -> reader.bgra(sample, format, ts) }
            ?: throw MfException(MfFfm.E_FAIL)
    }

    class NativeFormat internal constructor(val fourCc: String?, val rotation: Int)

    /** The track's own coding (for [MfVideoFrameExtractor.Outcome.NoCodec]) and its rotation. */
    private fun nativeFormat(arena: Arena, reader: MemorySegment): NativeFormat {
        val slot = arena.allocate(MfFfm.PTR)
        if (MfFfm.call(reader, READER_GET_NATIVE_MEDIA_TYPE, MfFfm.INT_INT_PTR_ARGS, FIRST_VIDEO_STREAM, 0, slot) < 0) {
            return NativeFormat(null, 0)
        }
        val type = slot.get(MfFfm.PTR, 0L)
        try {
            val subtype = arena.allocate(16L, 8L)
            val fourCc = if (MfFfm.call(type, MfFfm.ATTRIBUTES_GET_GUID, MfFfm.PTR_PTR_ARGS, MfFfm.guid(arena, MF_MT_SUBTYPE), subtype) >= 0) {
                fourCcOf(subtype.get(MfFfm.INT, 0L))
            } else {
                null
            }
            val rotation = MfFfm.uint32(arena, type, MF_MT_VIDEO_ROTATION) ?: 0
            return NativeFormat(fourCc, rotation)
        } finally {
            MfFfm.release(type)
        }
    }

    /** The decoded frame's size, stride and the picture inside it (the minimum display aperture). */
    class Format internal constructor(
        val width: Int,
        val height: Int,
        val stride: Int,
        val x: Int,
        val y: Int,
        val visibleWidth: Int,
        val visibleHeight: Int,
        /** `MF_MT_DEFAULT_STRIDE` as the type declares it, `null` when absent ([stride] then assumes RGB32). */
        val declaredStride: Int? = null,
    )

    private fun currentFormat(arena: Arena, reader: MemorySegment): Format {
        val type = MfFfm.out(arena) { MfFfm.call(reader, READER_GET_CURRENT_MEDIA_TYPE, MfFfm.INT_PTR_ARGS, FIRST_VIDEO_STREAM, it) }
        try {
            val size = arena.allocate(MfFfm.LONG)
            MfFfm.hr(MfFfm.call(type, MfFfm.ATTRIBUTES_GET_UINT64, MfFfm.PTR_PTR_ARGS, MfFfm.guid(arena, MF_MT_FRAME_SIZE), size))
            val packed = size.get(MfFfm.LONG, 0L)
            val width = (packed ushr 32).toInt()
            val height = packed.toInt()
            if (width <= 0 || height <= 0) throw MfException(MfFfm.E_FAIL)
            // ⚠ Here, before any `ReadSample`: the decoder allocates and fills a whole frame of this size
            // before the copy could refuse it, so the cap must refuse the video, not the sample.
            if (width.toLong() * height > MfVideoFrameExtractor.MAX_FRAME_PIXELS) throw MfException(MfFfm.E_FAIL)
            val declaredStride = MfFfm.uint32(arena, type, MF_MT_DEFAULT_STRIDE)
            val stride = declaredStride ?: (width * 4)

            val area = arena.allocate(16L, 4L)
            val areaSize = arena.allocate(MfFfm.INT)
            val hasAperture = MfFfm.call(
                type, MfFfm.ATTRIBUTES_GET_BLOB, MfFfm.PTR_PTR_INT_PTR_ARGS,
                MfFfm.guid(arena, MF_MT_MINIMUM_DISPLAY_APERTURE), area, 16, areaSize,
            ) >= 0 && areaSize.get(MfFfm.INT, 0L) == 16
            if (hasAperture) {
                // MFVideoArea: OffsetX and OffsetY as MFOffset { WORD fract; short value }, then SIZE.
                val x = area.get(ValueLayout.JAVA_SHORT, 2L).toInt()
                val y = area.get(ValueLayout.JAVA_SHORT, 6L).toInt()
                val cx = area.get(MfFfm.INT, 8L)
                val cy = area.get(MfFfm.INT, 12L)
                if (x >= 0 && y >= 0 && cx > 0 && cy > 0 && x + cx <= width && y + cy <= height) {
                    return Format(width, height, stride, x, y, cx, cy, declaredStride)
                }
            }
            return Format(width, height, stride, 0, 0, width, height, declaredStride)
        } finally {
            MfFfm.release(type)
        }
    }

    /** The presentation's duration in microseconds, or 0 when the container declares none. */
    private fun durationUs(arena: Arena, reader: MemorySegment): Long {
        val value = arena.allocate(MfFfm.PROPVARIANT_SIZE, 8L)
        if (MfFfm.call(reader, READER_GET_PRESENTATION_ATTRIBUTE, MfFfm.INT_PTR_PTR_ARGS, MEDIA_SOURCE, MfFfm.guid(arena, MF_PD_DURATION), value) < 0) {
            return 0L
        }
        // VT_UI8 in 100-ns units; nothing to clear for an integer PROPVARIANT.
        return if (value.get(ValueLayout.JAVA_SHORT, 0L).toInt() == VT_UI8) value.get(MfFfm.LONG, 8L) / 10 else 0L
    }

    /** Seeks to [positionUs] (`VT_I8` in 100-ns units); `false` when the source cannot seek. */
    private fun seek(arena: Arena, reader: MemorySegment, positionUs: Long): Boolean {
        val value = arena.allocate(MfFfm.PROPVARIANT_SIZE, 8L)
        value.set(ValueLayout.JAVA_SHORT, 0L, VT_I8.toShort())
        value.set(MfFfm.LONG, 8L, positionUs * 10)
        return MfFfm.call(reader, READER_SET_CURRENT_POSITION, MfFfm.PTR_PTR_ARGS, MfFfm.guid(arena, GUID_NULL), value) >= 0
    }

    /** [sample]'s picture as opaque ARGB, cropped to [format]'s aperture and turned upright. */
    private fun copyFrame(arena: Arena, sample: MemorySegment, format: Format, rotation: Int, timestampUs: Long): MfVideoFrameExtractor.Frame {
        val width = format.visibleWidth
        val height = format.visibleHeight
        if (width.toLong() * height > MfVideoFrameExtractor.MAX_FRAME_PIXELS) throw MfException(MfFfm.E_FAIL)
        val buffer = MfFfm.out(arena) { MfFfm.call(sample, SAMPLE_CONVERT_TO_CONTIGUOUS_BUFFER, MfFfm.PTR_ARG, it) }
        try {
            val stored = IntArray(width * height)
            // ⚠ IMF2DBuffer2, not IMF2DBuffer: only IMF2DBuffer2::Lock2DSize says where the locked memory starts and
            // ends, and a row read past it is a crash no `catch` sees. A buffer without it takes the
            // plain `Lock`, whose length is checked below.
            val twoD = MfFfm.queryInterface(arena, buffer, IID_IMF_2D_BUFFER_2)
            if (twoD != null) {
                try {
                    val scanlineSlot = arena.allocate(MfFfm.PTR)
                    val pitchSlot = arena.allocate(MfFfm.INT)
                    val startSlot = arena.allocate(MfFfm.PTR)
                    val lengthSlot = arena.allocate(MfFfm.INT)
                    MfFfm.hr(
                        MfFfm.call(
                            twoD, BUFFER_2D_2_LOCK_2D_SIZE, MfFfm.LOCK_2D_SIZE_ARGS,
                            MF2D_BUFFER_LOCK_READ, scanlineSlot, pitchSlot, startSlot, lengthSlot,
                        ),
                    )
                    try {
                        val start = startSlot.get(MfFfm.PTR, 0L).address()
                        val end = start + (lengthSlot.get(MfFfm.INT, 0L).toLong() and 0xFFFFFFFFL)
                        copyRows(scanlineSlot.get(MfFfm.PTR, 0L).address(), pitchSlot.get(MfFfm.INT, 0L), format, stored, start, end)
                    } finally {
                        MfFfm.call(twoD, BUFFER_2D_UNLOCK_2D, MfFfm.NO_ARGS)
                    }
                } finally {
                    MfFfm.release(twoD)
                }
            } else {
                val dataSlot = arena.allocate(MfFfm.PTR)
                val length = arena.allocate(MfFfm.INT)
                MfFfm.hr(MfFfm.call(buffer, BUFFER_LOCK, MfFfm.PTR_PTR_PTR_ARGS, dataSlot, MemorySegment.NULL, length))
                try {
                    val pitch = format.stride
                    val rows = format.height.toLong()
                    if (length.get(MfFfm.INT, 0L).toLong() < Math.abs(pitch.toLong()) * rows) throw MfException(MfFfm.E_FAIL)
                    val base = dataSlot.get(MfFfm.PTR, 0L).address()
                    // A negative default stride is a bottom-up image: its top row is the last in memory.
                    val top = if (pitch < 0) base + (rows - 1) * -pitch.toLong() else base
                    copyRows(top, pitch, format, stored, base, base + (length.get(MfFfm.INT, 0L).toLong() and 0xFFFFFFFFL))
                } finally {
                    MfFfm.call(buffer, BUFFER_UNLOCK, MfFfm.NO_ARGS)
                }
            }
            return upright(stored, width, height, MfVideoFrameExtractor.orientationFor(rotation), timestampUs)
        } finally {
            MfFfm.release(buffer)
        }
    }

    /**
     * [sample]'s visible picture as packed NV12. The chroma plane starts [Format.height] (the coded
     * height — a 1080-row H.264 decodes 1088) rows of [pitch] after the luma; the aperture's offset
     * is halved into it. ⚠ Every row is checked against the locked memory, as in [copyRows].
     */
    private fun copyNv12(arena: Arena, sample: MemorySegment, format: Format, timestampUs: Long): MfVideoFrameExtractor.Nv12Frame {
        val width = format.visibleWidth
        val height = format.visibleHeight
        if (width.toLong() * height > MfVideoFrameExtractor.MAX_FRAME_PIXELS) throw MfException(MfFfm.E_FAIL)
        val chromaWidth = (width + 1) / 2
        val chromaHeight = (height + 1) / 2
        val data = ByteArray(width * height + chromaWidth * 2 * chromaHeight)
        val buffer = MfFfm.out(arena) { MfFfm.call(sample, SAMPLE_CONVERT_TO_CONTIGUOUS_BUFFER, MfFfm.PTR_ARG, it) }
        try {
            val twoD = MfFfm.queryInterface(arena, buffer, IID_IMF_2D_BUFFER_2)
            if (twoD != null) {
                try {
                    val scanlineSlot = arena.allocate(MfFfm.PTR)
                    val pitchSlot = arena.allocate(MfFfm.INT)
                    val startSlot = arena.allocate(MfFfm.PTR)
                    val lengthSlot = arena.allocate(MfFfm.INT)
                    MfFfm.hr(
                        MfFfm.call(
                            twoD, BUFFER_2D_2_LOCK_2D_SIZE, MfFfm.LOCK_2D_SIZE_ARGS,
                            MF2D_BUFFER_LOCK_READ, scanlineSlot, pitchSlot, startSlot, lengthSlot,
                        ),
                    )
                    try {
                        val start = startSlot.get(MfFfm.PTR, 0L).address()
                        val end = start + (lengthSlot.get(MfFfm.INT, 0L).toLong() and 0xFFFFFFFFL)
                        copyNv12Planes(scanlineSlot.get(MfFfm.PTR, 0L).address(), pitchSlot.get(MfFfm.INT, 0L), format, data, start, end)
                    } finally {
                        MfFfm.call(twoD, BUFFER_2D_UNLOCK_2D, MfFfm.NO_ARGS)
                    }
                } finally {
                    MfFfm.release(twoD)
                }
            } else {
                val dataSlot = arena.allocate(MfFfm.PTR)
                val length = arena.allocate(MfFfm.INT)
                MfFfm.hr(MfFfm.call(buffer, BUFFER_LOCK, MfFfm.PTR_PTR_PTR_ARGS, dataSlot, MemorySegment.NULL, length))
                try {
                    val base = dataSlot.get(MfFfm.PTR, 0L).address()
                    // A contiguous NV12 buffer's rows are the declared stride, or the width itself.
                    val pitch = format.declaredStride ?: format.width
                    copyNv12Planes(base, pitch, format, data, base, base + (length.get(MfFfm.INT, 0L).toLong() and 0xFFFFFFFFL))
                } finally {
                    MfFfm.call(buffer, BUFFER_UNLOCK, MfFfm.NO_ARGS)
                }
            }
            return MfVideoFrameExtractor.Nv12Frame(width, height, data, timestampUs)
        } finally {
            MfFfm.release(buffer)
        }
    }

    private fun copyNv12Planes(scanline0: Long, pitch: Int, format: Format, into: ByteArray, start: Long, end: Long) {
        // NV12 is top-down by definition; a negative pitch here is a buffer this does not understand.
        if (pitch <= 0 || pitch < format.x + format.visibleWidth) throw MfException(MfFfm.E_FAIL)
        val width = format.visibleWidth
        val height = format.visibleHeight
        val chromaRowBytes = ((width + 1) / 2) * 2
        val chromaHeight = (height + 1) / 2
        fun copy(address: Long, count: Int, at: Int) {
            if (address < start || address + count > end) throw MfException(MfFfm.E_FAIL)
            MemorySegment.copy(MemorySegment.ofAddress(address).reinterpret(count.toLong()), ValueLayout.JAVA_BYTE, 0L, into, at, count)
        }
        for (row in 0 until height) {
            copy(scanline0 + (format.y + row).toLong() * pitch + format.x, width, row * width)
        }
        val chroma = scanline0 + format.height.toLong() * pitch
        val chromaX = (format.x / 2) * 2
        for (row in 0 until chromaHeight) {
            copy(chroma + (format.y / 2 + row).toLong() * pitch + chromaX, chromaRowBytes, width * height + row * chromaRowBytes)
        }
    }

    /**
     * The aperture's rows from a frame whose top row starts at [scanline0] and whose rows are [pitch]
     * bytes apart (negative: bottom-up). RGB32 is the bytes B, G, R, X — a little-endian `0x??RRGGBB`,
     * whose fourth byte is padding, so every pixel is made opaque.
     */
    private fun copyRows(scanline0: Long, pitch: Int, format: Format, into: IntArray, start: Long, end: Long) {
        if (Math.abs(pitch.toLong()) < (format.x + format.visibleWidth).toLong() * 4) throw MfException(MfFfm.E_FAIL)
        val width = format.visibleWidth
        for (row in 0 until format.visibleHeight) {
            val address = scanline0 + (format.y + row).toLong() * pitch + format.x.toLong() * 4
            // Every row inside the locked memory, or no frame: a stale size must fail, not read past it.
            if (address < start || address + width.toLong() * 4 > end) throw MfException(MfFfm.E_FAIL)
            val line = MemorySegment.ofAddress(address).reinterpret(width.toLong() * 4)
            MemorySegment.copy(line, MfFfm.LE_INT, 0L, into, row * width, width)
            for (i in row * width until (row + 1) * width) into[i] = into[i] or OPAQUE
        }
    }

    private fun upright(stored: IntArray, width: Int, height: Int, orientation: Int, timestampUs: Long): MfVideoFrameExtractor.Frame {
        if (orientation == 1) return MfVideoFrameExtractor.Frame(width, height, stored, timestampUs)
        val turned = IntArray(stored.size)
        for (y in 0 until height) for (x in 0 until width) {
            turned[WicImageDecoder.uprightIndex(x, y, width, height, orientation)] = stored[y * width + x]
        }
        val swaps = orientation >= 5
        return MfVideoFrameExtractor.Frame(if (swaps) height else width, if (swaps) width else height, turned, timestampUs)
    }

    companion object {
        /**
         * Resolves the symbols, keeps the MTA alive for the rest of the process and starts Media
         * Foundation once, on a worker that joined the MTA — the same rule as WIC's factory
         * ([WicBindings.load]). `MFStartup` is reference-counted and never matched by `MFShutdown`.
         */
        fun load(): MfBindings {
            check(MfFfm.PTR.byteSize() == 8L) { "64-bit only" }
            val ole32 = "ole32.dll"
            val mfplat = "mfplat.dll"
            val kernel32 = "kernel32.dll"
            val int = MfFfm.INT
            val ptr = MfFfm.PTR
            val coIncrementMtaUsage = MfFfm.function(ole32, "CoIncrementMTAUsage", FunctionDescriptor.of(int, ptr))
            val bindings = MfBindings(
                coInitializeEx = MfFfm.function(ole32, "CoInitializeEx", FunctionDescriptor.of(int, ptr, int)),
                coUninitialize = MfFfm.function(ole32, "CoUninitialize", FunctionDescriptor.ofVoid()),
                functions = Functions(
                    mfStartup = MfFfm.function(mfplat, "MFStartup", FunctionDescriptor.of(int, int, int)),
                    mfCreateAttributes = MfFfm.function(mfplat, "MFCreateAttributes", FunctionDescriptor.of(int, ptr, int)),
                    mfCreateMediaType = MfFfm.function(mfplat, "MFCreateMediaType", FunctionDescriptor.of(int, ptr)),
                    mfCreateByteStreamOnStream = MfFfm.function(mfplat, "MFCreateMFByteStreamOnStream", FunctionDescriptor.of(int, ptr, ptr)),
                    mfCreateSourceReaderFromByteStream = MfFfm.function(
                        "mfreadwrite.dll", "MFCreateSourceReaderFromByteStream", FunctionDescriptor.of(int, ptr, ptr, ptr),
                    ),
                    createStreamOnHGlobal = MfFfm.function(ole32, "CreateStreamOnHGlobal", FunctionDescriptor.of(int, ptr, int, ptr)),
                    globalAlloc = MfFfm.function(kernel32, "GlobalAlloc", FunctionDescriptor.of(ptr, int, ValueLayout.JAVA_LONG)),
                    globalLock = MfFfm.function(kernel32, "GlobalLock", FunctionDescriptor.of(ptr, ptr)),
                    globalUnlock = MfFfm.function(kernel32, "GlobalUnlock", FunctionDescriptor.of(int, ptr)),
                    globalFree = MfFfm.function(kernel32, "GlobalFree", FunctionDescriptor.of(ptr, ptr)),
                    mfCreateSinkWriterFromUrl = MfFfm.function(
                        "mfreadwrite.dll", "MFCreateSinkWriterFromURL", FunctionDescriptor.of(int, ptr, ptr, ptr, ptr),
                    ),
                    mfCreateMemoryBuffer = MfFfm.function(mfplat, "MFCreateMemoryBuffer", FunctionDescriptor.of(int, int, ptr)),
                    mfCreateSample = MfFfm.function(mfplat, "MFCreateSample", FunctionDescriptor.of(int, ptr)),
                    shCreateMemStream = MfFfm.function("shlwapi.dll", "SHCreateMemStream", FunctionDescriptor.of(ptr, ptr, int)),
                ),
            )
            // The cookie is never handed back: the MTA must outlive every extraction, and the process.
            MfFfm.hr(coIncrementMtaUsage.invokeWithArguments(Arena.global().allocate(ptr)) as Int)
            val started = try {
                bindings.onWorker(STARTUP_TIMEOUT_MS, timedOut = false) {
                    MfFfm.hr(bindings.functions.mfStartup.invokeWithArguments(MF_VERSION, MFSTARTUP_LITE) as Int)
                    true
                }
            } catch (e: MfException) {
                throw MfStartupException(e)
            }
            if (!started) throw MfStartupException(null)
            return bindings
        }

        private const val STARTUP_TIMEOUT_MS = 10_000L
        private const val COINIT_MULTITHREADED = 0
        private const val GMEM_MOVEABLE = 0x0002

        /** `MF_VERSION`: `MF_SDK_VERSION` 2 in the high word, `MF_API_VERSION` 0x70 in the low. */
        private const val MF_VERSION = 0x00020070

        /** `MFSTARTUP_LITE`: no socket layer — nothing here reads a network source. */
        private const val MFSTARTUP_LITE = 1

        private const val OPAQUE = 0xFF shl 24

        /** How many `ReadSample` answers a frame may take: ticks, gaps and one restart from the top. */
        private const val MAX_READS = 256

        private const val VT_I8 = 20
        private const val VT_UI8 = 21

        private fun fourCcOf(data1: Int): String? {
            val chars = (0 until 4).map { ((data1 ushr (it * 8)) and 0xFF).toChar() }
            return if (chars.all { it in ' '..'~' }) chars.joinToString("").trim() else "0x%08X".format(data1)
        }

        // HRESULTs (mferror.h).
        internal const val MF_E_UNSUPPORTED_BYTESTREAM_TYPE = 0xC00D36C4.toInt()
        internal const val MF_E_INVALIDMEDIATYPE = 0xC00D36B4.toInt()
        internal const val MF_E_TOPO_CODEC_NOT_FOUND = 0xC00D5212.toInt()

        /** This object's own stop — the caller's timeout or interrupt — between two samples. */
        internal const val E_ABORT = 0x80004004.toInt()

        /** A native allocation that failed — MF's own, or the `HGLOBAL` the bytes are copied into. */
        internal const val E_OUTOFMEMORY = 0x8007000E.toInt()

        // IMFSourceReader stream indices and ReadSample flags (mfreadwrite.h).
        private const val FIRST_VIDEO_STREAM = 0xFFFFFFFC.toInt()
        private const val ALL_STREAMS = 0xFFFFFFFE.toInt()
        private const val MEDIA_SOURCE = 0xFFFFFFFF.toInt()
        private const val READERF_ERROR = 0x1
        private const val READERF_END_OF_STREAM = 0x2
        private const val READERF_NATIVE_MEDIA_TYPE_CHANGED = 0x10
        private const val READERF_CURRENT_MEDIA_TYPE_CHANGED = 0x20

        // Keys and values (mfapi.h, mfidl.h, mfreadwrite.h).
        internal const val GUID_NULL = "00000000-0000-0000-0000-000000000000"
        internal const val IID_IMF_ATTRIBUTES = "2CD2D921-C447-44A7-A13C-4ADABFC247E3"
        internal const val IID_IMF_2D_BUFFER_2 = "33AE5EA6-4316-436F-8DDD-D73D22F829EC"
        private const val MF2D_BUFFER_LOCK_READ = 1
        internal const val MF_SOURCE_READER_ENABLE_VIDEO_PROCESSING = "FB394F3D-CCF1-42EE-BBB3-F9B845D5681D"
        internal const val MF_BYTESTREAM_CONTENT_TYPE = "FC358289-3CB6-460C-A424-B6681260375A"
        internal const val MF_PD_DURATION = "6C990D33-BB8E-477A-8598-0D5D96FCD88A"
        internal const val MF_MT_MAJOR_TYPE = "48EBA18E-F8C9-4687-BF11-0A74C9F96A8F"
        internal const val MF_MT_SUBTYPE = "F7E34C9A-42E8-4714-B74B-CB29D72C35E5"
        internal const val MF_MT_FRAME_SIZE = "1652C33D-D6B2-4012-B834-72030849A37D"
        internal const val MF_MT_DEFAULT_STRIDE = "644B4E48-1E02-4516-B0EB-C01CA9D49AC6"
        internal const val MF_MT_MINIMUM_DISPLAY_APERTURE = "D7388766-18FE-48C6-A177-EE894867C8C4"
        internal const val MF_MT_VIDEO_ROTATION = "C380465D-2271-428C-9B83-ECEA3B4A85C1"
        internal const val MF_MEDIA_TYPE_VIDEO = "73646976-0000-0010-8000-00AA00389B71"
        internal const val MF_VIDEO_FORMAT_RGB32 = "00000016-0000-0010-8000-00AA00389B71"
        internal const val MF_VIDEO_FORMAT_NV12 = "3231564E-0000-0010-8000-00AA00389B71"

        // IMFSourceReader: IUnknown (0–2), GetStreamSelection 3, SetStreamSelection 4,
        // GetNativeMediaType 5, GetCurrentMediaType 6, SetCurrentMediaType 7, SetCurrentPosition 8,
        // ReadSample 9, Flush 10, GetServiceForStream 11, GetPresentationAttribute 12.
        internal const val READER_SET_STREAM_SELECTION = 4
        internal const val READER_GET_NATIVE_MEDIA_TYPE = 5
        internal const val READER_GET_CURRENT_MEDIA_TYPE = 6
        internal const val READER_SET_CURRENT_MEDIA_TYPE = 7
        internal const val READER_SET_CURRENT_POSITION = 8
        internal const val READER_READ_SAMPLE = 9
        internal const val READER_GET_PRESENTATION_ATTRIBUTE = 12

        // IMFSample: IMFAttributes (0–32), GetSampleFlags 33 … GetBufferByIndex 40,
        // ConvertToContiguousBuffer 41.
        internal const val SAMPLE_CONVERT_TO_CONTIGUOUS_BUFFER = 41

        // IMFMediaBuffer: IUnknown (0–2), Lock 3, Unlock 4.
        internal const val BUFFER_LOCK = 3
        internal const val BUFFER_UNLOCK = 4

        // IMF2DBuffer: IUnknown (0–2), Lock2D 3, Unlock2D 4, GetScanline0AndPitch 5, IsContiguousFormat 6,
        // GetContiguousLength 7, ContiguousCopyTo 8, ContiguousCopyFrom 9; IMF2DBuffer2 adds Lock2DSize 10.
        internal const val BUFFER_2D_UNLOCK_2D = 4
        internal const val BUFFER_2D_2_LOCK_2D_SIZE = 10
    }
}

/**
 * The COM-over-FFM plumbing [MfBindings] (and the tests' fixture writer) share: unbound vtable
 * handles, out-pointers, `GUID`s and `HRESULT`s. ⚠ [WicBindings] keeps its own copy, unchanged.
 */
internal object MfFfm {
    val INT: ValueLayout.OfInt = ValueLayout.JAVA_INT
    val LONG: ValueLayout.OfLong = ValueLayout.JAVA_LONG
    val PTR: java.lang.foreign.AddressLayout = ValueLayout.ADDRESS
    val LE_INT: ValueLayout.OfInt = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN)

    private val linker = Linker.nativeLinker()
    private val releaseHandle = linker.downcallHandle(FunctionDescriptor.of(INT, PTR))

    // Unbound handles, one per signature: the function pointer is the first argument, `this` the second.
    val NO_ARGS = method()
    val PTR_ARG = method(PTR)
    val PTR_PTR_ARGS = method(PTR, PTR)
    val PTR_INT_ARGS = method(PTR, INT)
    val INT_INT_ARGS = method(INT, INT)
    val INT_PTR_ARGS = method(INT, PTR)
    val INT_PTR_PTR_ARGS = method(INT, PTR, PTR)
    val INT_INT_PTR_ARGS = method(INT, INT, PTR)
    val PTR_PTR_PTR_ARGS = method(PTR, PTR, PTR)
    val PTR_PTR_INT_PTR_ARGS = method(PTR, PTR, INT, PTR)
    val READ_SAMPLE_ARGS = method(INT, INT, PTR, PTR, PTR, PTR)
    val LOCK_2D_SIZE_ARGS = method(INT, PTR, PTR, PTR, PTR)

    /** `PROPVARIANT` on x64: an 8-byte header (`vt` and three reserved words), then a 16-byte union. */
    const val PROPVARIANT_SIZE = 24L

    const val E_FAIL = 0x80004005.toInt()
    const val E_POINTER = 0x80004003.toInt()

    // IMFAttributes: IUnknown (0–2), GetItem 3, GetItemType 4, CompareItem 5, Compare 6, GetUINT32 7,
    // GetUINT64 8, GetDouble 9, GetGUID 10, GetStringLength 11, GetString 12, GetAllocatedString 13,
    // GetBlobSize 14, GetBlob 15, GetAllocatedBlob 16, GetUnknown 17, SetItem 18, DeleteItem 19,
    // DeleteAllItems 20, SetUINT32 21, SetUINT64 22, SetDouble 23, SetGUID 24, SetString 25.
    // IMFMediaType and IMFSample continue at 33.
    const val ATTRIBUTES_GET_UINT32 = 7
    const val ATTRIBUTES_GET_UINT64 = 8
    const val ATTRIBUTES_GET_GUID = 10
    const val ATTRIBUTES_GET_BLOB = 15
    const val ATTRIBUTES_SET_UINT32 = 21
    const val ATTRIBUTES_SET_GUID = 24
    const val ATTRIBUTES_SET_STRING = 25

    private const val SLOT_QUERY_INTERFACE = 0
    private const val SLOT_RELEASE = 2

    fun method(vararg arguments: MemoryLayout): MethodHandle =
        linker.downcallHandle(FunctionDescriptor.of(INT, PTR, *arguments))

    fun function(library: String, name: String, descriptor: FunctionDescriptor): MethodHandle =
        linker.downcallHandle(SymbolLookup.libraryLookup(library, Arena.global()).find(name).orElseThrow(), descriptor)

    /** Invokes vtable [index] of [instance] through the shared [handle]; every method used here returns an HRESULT. */
    fun call(instance: MemorySegment, index: Int, handle: MethodHandle, vararg arguments: Any): Int =
        handle.invokeWithArguments(slot(instance, index), instance, *arguments) as Int

    /** Runs [create] with a fresh out-pointer and answers what it wrote, or throws its HRESULT. */
    inline fun out(arena: Arena, create: (MemorySegment) -> Int): MemorySegment {
        val slot = arena.allocate(PTR)
        hr(create(slot))
        val instance = slot.get(PTR, 0L)
        if (instance == MemorySegment.NULL) throw MfException(E_POINTER)
        return instance
    }

    /** [instance] as the interface [iid], or `null` when it does not implement it. */
    fun queryInterface(arena: Arena, instance: MemorySegment, iid: String): MemorySegment? {
        val slot = arena.allocate(PTR)
        if (call(instance, SLOT_QUERY_INTERFACE, PTR_PTR_ARGS, guid(arena, iid), slot) < 0) return null
        return slot.get(PTR, 0L).takeIf { it != MemorySegment.NULL }
    }

    /** A `UINT32` attribute of [attributes], or `null` when it is not set. */
    fun uint32(arena: Arena, attributes: MemorySegment, key: String): Int? {
        val value = arena.allocate(INT)
        return if (call(attributes, ATTRIBUTES_GET_UINT32, PTR_PTR_ARGS, guid(arena, key), value) >= 0) value.get(INT, 0L) else null
    }

    fun release(instance: MemorySegment) {
        releaseHandle.invokeWithArguments(slot(instance, SLOT_RELEASE), instance)
    }

    /** The function pointer at vtable [index] of [instance] — for a method whose return is not an HRESULT ([MfVideoPlayer]). */
    fun slot(instance: MemorySegment, index: Int): MemorySegment {
        val table = instance.reinterpret(PTR.byteSize()).get(PTR, 0L)
        return table.reinterpret(PTR.byteSize() * (index + 1)).getAtIndex(PTR, index.toLong())
    }

    fun hr(result: Int) {
        if (result < 0) throw MfException(result)
    }

    fun wide(arena: Arena, text: String): MemorySegment {
        val bytes = (text + '\u0000').toByteArray(Charsets.UTF_16LE)
        val segment = arena.allocate(bytes.size.toLong(), 2L)
        MemorySegment.copy(MemorySegment.ofArray(bytes), 0L, segment, 0L, bytes.size.toLong())
        return segment
    }

    /** A `GUID`: three little-endian fields, then eight bytes in text order. */
    fun guid(arena: Arena, text: String): MemorySegment {
        val parts = text.split('-')
        val buffer = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(parts[0].toLong(16).toInt())
            .putShort(parts[1].toInt(16).toShort())
            .putShort(parts[2].toInt(16).toShort())
        (parts[3] + parts[4]).chunked(2).forEach { buffer.put(it.toInt(16).toByte()) }
        val segment = arena.allocate(16L, 8L)
        MemorySegment.copy(MemorySegment.ofArray(buffer.array()), 0L, segment, 0L, 16L)
        return segment
    }
}
