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

/**
 * The Windows Imaging Component (WIC) over FFM: the decoder Windows' own apps use, so whatever codec
 * the machine has installed — HEIC/HEIF through the Store's *HEIF Image Extensions* (plus *HEVC Video
 * Extensions* for the HEVC payload), camera raw, WebP, AVIF — decodes here exactly as it does in
 * Photos.app. `javax.imageio` and Skia read neither HEIC nor raw (`drive-content-preview.md` §3.1).
 *
 * ⚠⚠ **Camera raw takes its embedded preview when that covers the bound.** Windows' raw decoder (the
 * Store's *Raw Image Extension*, LibRaw) develops the sensor data on demand — measured here, 1.2–2 s and
 * ~1 GB of peak working set for a 50 MP raw through the scaler — while almost every camera also stores
 * its own full-size JPEG rendering. So for a raw the preview is read instead whenever it is at least as
 * large as what was asked for and has the frame's shape, and only otherwise is the raw developed
 * (`desktop-windows-port.md` §3.13). A DNG goes to the raw decoder even where Windows' in-box DNG
 * decoder would claim it, since that one reads only IFD 0 — usually a 256 px preview.
 *
 * ⚠⚠ **This object must load on a JVM without `java.lang.foreign`**, like [WindowsDpapi]: every FFM
 * type lives in [WicBindings], reached only inside a `runCatching`, and every failure is an
 * [Outcome], never a throw.
 *
 * ⚠⚠ **In memory only.** The bytes are decrypted user content: they are copied into native memory,
 * read through an `IWICStream` over that memory, and the copy is zeroed before it is freed. Nothing
 * is written to disk, so the threat model's A5 (transient plaintext) surface is unchanged.
 *
 * ⚠ The pixels come back with the orientation still to apply reported beside them
 * ([Image.orientation]), so each caller keeps its own upright logic — and must read it from there.
 * [decodeUprightBgra] is the one entry that applies it itself.
 *
 * ⚠ COM: the first use keeps the process's multithreaded apartment alive for good
 * (`CoIncrementMTAUsage`, never released) and creates ONE `IWICImagingFactory` in it, shared by every
 * decode — WIC's factory is free-threaded. A calling thread that never initialised COM runs in that
 * implicit MTA; one that is a single-threaded apartment keeps its apartment, which WIC's objects work
 * in too. No call initialises or uninitialises COM on the caller's thread.
 */
object WicImageDecoder {

    /**
     * A decoded image: `width × height` packed ARGB, row-major, opaque (a pixel with alpha is
     * composited over white). [orientation] is the EXIF orientation 1–8 **still to apply** to these
     * pixels, `null` when the container records none.
     *
     * ⚠⚠ For a HEIC/HEIF that is always 1: WIC applies the container's own `irot`/`imir` transform
     * while decoding and ignores the EXIF tag inside it (informative there, per the HEIF spec). So the
     * caller turns by THIS value, never by the EXIF it parses out of the bytes itself — an iPhone HEIC
     * carries both, and applying the EXIF too turns it twice (`WicImageDecoderTest`).
     */
    class Image(val width: Int, val height: Int, val argb: IntArray, val orientation: Int?) {
        init {
            require(width > 0 && height > 0 && argb.size == width * height) { "${argb.size} pixels is not a ${width}x$height image" }
        }
    }

    /**
     * A decoded image already turned upright by WIC's reported orientation: `width × height` opaque
     * pixels as the bytes B, G, R, A, row-major — Skia's `BGRA_8888`, so a bitmap is one copy away.
     */
    class UprightBgra(val width: Int, val height: Int, val bgra: ByteArray) {
        init {
            require(width > 0 && height > 0 && bgra.size.toLong() == width.toLong() * height * 4) {
                "${bgra.size} bytes is not a ${width}x$height BGRA image"
            }
        }
    }

    sealed interface Outcome {
        class Decoded(val image: Image) : Outcome

        /**
         * No installed WIC codec reads these bytes (`WINCODEC_ERR_UNKNOWNIMAGEFORMAT` or
         * `WINCODEC_ERR_COMPONENTNOTFOUND`): for a HEIC, the HEIF/HEVC extensions are missing; for
         * anything else, it is not an image this PC can open. ⚠ WIC answers a file with a
         * recognisable header and no image data the same way, so this is "no codec here accepts these
         * bytes", not proof that a codec is missing — [heifSupport] is that question.
         */
        data object NoCodec : Outcome

        /** Not Windows, no FFM, or the codec was found and failed (a truncated or corrupt file). */
        data object Failed : Outcome
    }

    /**
     * Whether this PC decodes an HEVC-coded HEIC — the iPhone's format — and, when not, which Store
     * extension is missing.
     */
    enum class HeifSupport {
        /** WIC decoded the probe image ([HeifProbeSample]). */
        OK,

        /** No HEIF decoder is registered with WIC: the *HEIF Image Extensions* are not installed. */
        MISSING_HEIF,

        /**
         * The HEIF decoder is registered and still cannot decode the probe: the HEVC payload needs the
         * *HEVC Video Extensions*, which many PCs do not have.
         */
        MISSING_HEVC,
    }

    /** Whether this PC decodes camera raw (DNG, CR2, CR3, NEF, ARW, …) and, when not, why. */
    enum class RawSupport {
        /** WIC's raw decoder decoded the probe image ([RawProbeSample]). */
        OK,

        /**
         * WIC's raw decoder is missing or cannot decode the probe. ⚠ Windows registers its raw decoder
         * (`Microsoft Raw Image Decoder`, in `windowscodecs.dll`) whether or not the Store's *Raw Image
         * Extension* is installed — the decoder is a shim that hands every file to that extension — so only a
         * decode tells. Either way the extension is what to install.
         */
        MISSING_RAW_EXTENSION,
    }

    private val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

    private val bindings: WicBindings? by lazy {
        if (!isWindows) null else runCatching { WicBindings.load() }.getOrNull()
    }

    /** Whether WIC is callable here: Windows, a 64-bit JVM with FFM, and every symbol resolved. */
    fun isAvailable(): Boolean = bindings != null

    /**
     * Decodes the first frame of [bytes], scaled (Fant) so its longer edge is at most [maxLongEdge];
     * `0` or less keeps the full size. Never upscales.
     */
    fun decode(bytes: ByteArray, maxLongEdge: Int = 0): Outcome =
        decode(bytes) { width, height -> if (maxLongEdge > 0) maxLongEdge else maxOf(width, height) }

    /** [decode], with the bound chosen from the source's own [width] × [height] once WIC knows them. */
    fun decode(bytes: ByteArray, longEdgeFor: (width: Int, height: Int) -> Int): Outcome {
        val b = bindings ?: return Outcome.Failed
        if (bytes.isEmpty()) return Outcome.NoCodec
        return try {
            Outcome.Decoded(b.decodeArgb(bytes, longEdgeFor = longEdgeFor))
        } catch (e: Throwable) {
            failure(e)
        }
    }

    /**
     * [decode] bounded by [maxLongEdge], turned upright by WIC's own orientation and written straight
     * into the BGRA bytes a Skia bitmap takes — one full-size copy instead of a pixel array, a turned
     * array and a byte array. `null` for every failure, out of memory included.
     */
    fun decodeUprightBgra(bytes: ByteArray, maxLongEdge: Int = 0): UprightBgra? {
        val b = bindings ?: return null
        if (bytes.isEmpty()) return null
        return try {
            b.decodeUprightBgra(bytes) { w, h -> if (maxLongEdge > 0) maxLongEdge else maxOf(w, h) }
        } catch (e: Throwable) {
            failure(e)
            null
        }
    }

    /**
     * [decode] for bytes the caller KNOWS are a camera raw (by the file's name): through WIC's raw decoder
     * alone, never the sniff. ⚠⚠ Most raws are TIFFs, and WIC's TIFF decoder and the in-box DNG decoder match
     * them too and read only IFD 0 — the camera's 160–256 px thumbnail. A thumbnail minted from that would be
     * a stamp synced to every peer for good, so a raw the raw decoder cannot read (no *Raw Image Extension*)
     * is [Outcome.NoCodec] or [Outcome.Failed], never that stamp.
     */
    fun decodeCameraRaw(bytes: ByteArray, maxLongEdge: Int = 0): Outcome {
        val b = bindings ?: return Outcome.Failed
        if (bytes.isEmpty()) return Outcome.NoCodec
        return try {
            Outcome.Decoded(
                b.decodeArgb(bytes, GUID_CONTAINER_FORMAT_RAW) { w, h -> if (maxLongEdge > 0) maxLongEdge else maxOf(w, h) },
            )
        } catch (e: Throwable) {
            failure(e)
        }
    }

    /** A decode's throw as its [Outcome]; ⚠ a JVM error other than running out of memory is rethrown. */
    private fun failure(e: Throwable): Outcome {
        if (e is VirtualMachineError && e !is OutOfMemoryError) throw e
        val hresult = (e as? WicException)?.hresult
        return if (hresult == WINCODEC_ERR_COMPONENTNOTFOUND || hresult == WINCODEC_ERR_UNKNOWNIMAGEFORMAT) {
            Outcome.NoCodec
        } else {
            Outcome.Failed
        }
    }

    /**
     * Whether this PC can decode an iPhone HEIC, found by **decoding** the bundled 16×16 HEVC HEIC
     * ([HeifProbeSample]): a registered HEIF decoder alone proves nothing, since the HEVC payload needs
     * a second extension that many PCs lack. `null` when that cannot be asked (not Windows, no FFM, WIC
     * itself erred).
     *
     * ⚠ Blocking — COM, the codec DLLs and one decode on first use — so call it off the UI thread. The
     * answer is cached: [HeifSupport.OK] for the life of the process, any other answer for
     * [PROBE_RETRY_MS], so an extension installed while the app runs is seen without a restart (as
     * far as WIC itself picks up a newly registered codec).
     */
    fun heifSupport(): HeifSupport? {
        val b = bindings ?: return null
        return heifProbe.answer(b)
    }

    /**
     * Whether this PC decodes camera raw, found by **decoding** a 32×32 DNG written on the spot
     * ([RawProbeSample]) through WIC's raw decoder — asked for by its container format, so an in-box DNG
     * decoder, where one exists, cannot answer for the *Raw Image Extension* that every other raw format
     * needs. `null` when that cannot be asked (not Windows, no FFM, WIC itself erred).
     *
     * ⚠ Blocking and cached exactly like [heifSupport].
     */
    fun rawSupport(): RawSupport? {
        val b = bindings ?: return null
        return rawProbe.answer(b)
    }

    /**
     * One probe's cached answer: [ok] for the life of the process, anything else — `null` included — for
     * [PROBE_RETRY_MS].
     */
    private class CachedProbe<T : Any>(private val ok: T, private val ask: (WicBindings) -> T?) {
        private class Answer<T>(val value: T?, val atNanos: Long)

        @Volatile
        private var last: Answer<T>? = null

        fun answer(b: WicBindings): T? {
            fresh(last)?.let { return it.value }
            synchronized(this) {
                fresh(last)?.let { return it.value }
                val value = ask(b)
                last = Answer(value, System.nanoTime())
                return value
            }
        }

        private fun fresh(answer: Answer<T>?): Answer<T>? = answer?.takeIf {
            it.value == ok || System.nanoTime() - it.atNanos < PROBE_RETRY_MS * 1_000_000
        }
    }

    private val heifProbe = CachedProbe(HeifSupport.OK) { b ->
        val registered = runCatching { b.hasDecoderFor(GUID_CONTAINER_FORMAT_HEIF) }.getOrElse { return@CachedProbe null }
        when {
            !registered -> HeifSupport.MISSING_HEIF
            decode(HeifProbeSample.bytes()) is Outcome.Decoded -> HeifSupport.OK
            else -> HeifSupport.MISSING_HEVC
        }
    }

    private val rawProbe = CachedProbe(RawSupport.OK) { b -> probeRaw(b, RawProbeSample.bytes()) }

    /**
     * [rawSupport]'s question, uncached: does WIC's raw decoder — asked for by its container format — decode
     * [sample]? `null` when WIC itself errs.
     */
    internal fun probeRaw(b: WicBindings, sample: ByteArray): RawSupport? {
        val registered = runCatching { b.hasDecoderFor(GUID_CONTAINER_FORMAT_RAW) }.getOrElse { return null }
        if (!registered) return RawSupport.MISSING_RAW_EXTENSION
        val decoded = try {
            b.decodeArgb(sample, GUID_CONTAINER_FORMAT_RAW) { w, h -> maxOf(w, h) }
            true
        } catch (e: Throwable) {
            if (e is VirtualMachineError && e !is OutOfMemoryError) throw e
            false
        }
        return if (decoded) RawSupport.OK else RawSupport.MISSING_RAW_EXTENSION
    }

    /** How long a negative [heifSupport] or [rawSupport] answer stands before it is probed again. */
    const val PROBE_RETRY_MS: Long = 60_000

    internal const val WINCODEC_ERR_COMPONENTNOTFOUND = 0x88982F50.toInt()
    internal const val WINCODEC_ERR_UNKNOWNIMAGEFORMAT = 0x88982F07.toInt()
    internal const val GUID_CONTAINER_FORMAT_HEIF = "E1E62521-6787-405B-A339-500715B5763F"

    /** `GUID_ContainerFormatRaw`: Windows' camera-raw decoder, the *Raw Image Extension*'s way in. */
    internal const val GUID_CONTAINER_FORMAT_RAW = "FE99CE60-F19C-433C-A3AE-00ACEFA9CA21"

    /** `GUID_ContainerFormatAdng`: the in-box DNG decoder some Windows builds carry beside the raw one. */
    internal const val GUID_CONTAINER_FORMAT_ADNG = "F3FF6D0D-38C0-41C4-B1FE-1F3824F17B84"

    /**
     * Where the stored pixel ([storedX], [storedY]) of a [width] × [height] image lands once EXIF
     * [orientation] is applied, as an index into the upright image's row-major pixels. Anything outside
     * 2..8 is upright already.
     */
    internal fun uprightIndex(storedX: Int, storedY: Int, width: Int, height: Int, orientation: Int): Int {
        val x: Int
        val y: Int
        when (orientation) {
            2 -> { x = width - 1 - storedX; y = storedY }
            3 -> { x = width - 1 - storedX; y = height - 1 - storedY }
            4 -> { x = storedX; y = height - 1 - storedY }
            5 -> { x = storedY; y = storedX }
            6 -> { x = height - 1 - storedY; y = storedX }
            7 -> { x = height - 1 - storedY; y = width - 1 - storedX }
            8 -> { x = storedY; y = width - 1 - storedX }
            else -> return storedY * width + storedX
        }
        val uprightWidth = if (orientation >= 5) height else width
        return y * uprightWidth + x
    }
}

/** A failed COM call and its `HRESULT`. */
internal class WicException(val hresult: Int) : RuntimeException("HRESULT 0x%08X".format(hresult))

/**
 * Every `java.lang.foreign` reference of [WicImageDecoder].
 *
 * Interface ids, class ids and vtable slots are the Windows SDK's (`wincodec.h`, `objidl.h`), each
 * slot counted from `IUnknown` (`QueryInterface` 0, `AddRef` 1, `Release` 2).
 */
internal class WicBindings private constructor(private val factory: MemorySegment) {

    /** [container], when given, picks the decoder by its container format instead of letting WIC sniff. */
    fun decodeArgb(bytes: ByteArray, container: String? = null, longEdgeFor: (Int, Int) -> Int): WicImageDecoder.Image =
        decodeWith(bytes, longEdgeFor, container) { arena, source, width, height, orientation ->
            val argb = IntArray(Math.multiplyExact(width, height))
            forEachBand(arena, source, width, height) { band, y, rows ->
                for (i in 0 until rows * width) argb[y * width + i] = overWhite(band[i])
            }
            WicImageDecoder.Image(width, height, argb, orientation)
        }

    fun decodeUprightBgra(bytes: ByteArray, longEdgeFor: (Int, Int) -> Int): WicImageDecoder.UprightBgra =
        decodeWith(bytes, longEdgeFor, container = null) { arena, source, width, height, orientation ->
            val turn = orientation ?: 1
            val bgra = ByteArray(Math.multiplyExact(Math.multiplyExact(width, height), 4))
            forEachBand(arena, source, width, height) { band, y, rows ->
                for (row in 0 until rows) for (x in 0 until width) {
                    val pixel = overWhite(band[row * width + x])
                    val at = WicImageDecoder.uprightIndex(x, y + row, width, height, turn) * 4
                    bgra[at] = pixel.toByte()
                    bgra[at + 1] = (pixel ushr 8).toByte()
                    bgra[at + 2] = (pixel ushr 16).toByte()
                    bgra[at + 3] = (pixel ushr 24).toByte()
                }
            }
            val swaps = turn in 5..8
            WicImageDecoder.UprightBgra(if (swaps) height else width, if (swaps) width else height, bgra)
        }

    /**
     * [decodeOnce] with the decoder WIC sniffs — except for a TIFF-structured file, which is offered to the raw
     * decoder first.
     *
     * ⚠⚠ **A raw TIFF is not left to the sniff.** WIC's TIFF decoder and Windows' in-box DNG decoder
     * (`GUID_ContainerFormatAdng`) match a raw's header too and read only IFD 0, where a camera keeps its
     * small preview (measured: a 400 × 300 DNG with a 160 × 120 IFD 0 preview came back 160 × 120). So the
     * raw decoder is tried first; a plain TIFF, which it refuses, then goes to the sniff as before. ⚠ A DNG
     * the raw decoder refuses is refused here too: the sniff would only give its IFD 0 stamp.
     */
    private fun <T> decodeWith(
        bytes: ByteArray,
        longEdgeFor: (Int, Int) -> Int,
        container: String?,
        read: (arena: Arena, source: MemorySegment, width: Int, height: Int, orientation: Int?) -> T,
    ): T {
        if (container == null && isTiff(bytes)) {
            try {
                return decodeOnce(bytes, longEdgeFor, WicImageDecoder.GUID_CONTAINER_FORMAT_RAW, read)
            } catch (e: WicException) {
                if (isDng(bytes)) throw e
            }
        }
        return decodeOnce(bytes, longEdgeFor, container, read)
    }

    /**
     * Frame 0 of [bytes] — or, for camera raw, the embedded preview when it covers the bound
     * ([coveringPreview]) — scaled and converted to 32bpp BGRA, handed to [read] with its size and its
     * orientation; every COM object is released and the native copy of the bytes zeroed afterwards.
     */
    private fun <T> decodeOnce(
        bytes: ByteArray,
        longEdgeFor: (Int, Int) -> Int,
        container: String?,
        read: (arena: Arena, source: MemorySegment, width: Int, height: Int, orientation: Int?) -> T,
    ): T = Arena.ofConfined().use { arena ->
        val data = arena.allocate(bytes.size.toLong(), 8L)
        MemorySegment.copy(MemorySegment.ofArray(bytes), 0L, data, 0L, bytes.size.toLong())
        val held = ArrayList<MemorySegment>()
        try {
            val stream = out(arena) { call(factory, FACTORY_CREATE_STREAM, PTR_ARG, it) }.also(held::add)
            hr(call(stream, STREAM_INITIALIZE_FROM_MEMORY, PTR_INT_ARGS, data, bytes.size))
            val decoder = if (container == null) {
                out(arena) {
                    call(
                        factory, FACTORY_CREATE_DECODER_FROM_STREAM, PTR_PTR_INT_PTR_ARGS,
                        stream, MemorySegment.NULL, WIC_DECODE_METADATA_CACHE_ON_DEMAND, it,
                    )
                }.also(held::add)
            } else {
                out(arena) {
                    call(factory, FACTORY_CREATE_DECODER, PTR_PTR_PTR_ARGS, guid(arena, container), MemorySegment.NULL, it)
                }.also(held::add).also {
                    hr(call(it, DECODER_INITIALIZE, PTR_INT_ARGS, stream, WIC_DECODE_METADATA_CACHE_ON_DEMAND))
                }
            }
            val frame = out(arena) { call(decoder, DECODER_GET_FRAME, INT_PTR_ARGS, 0, it) }.also(held::add)
            val orientation = orientationOf(arena, frame)

            val (width, height) = size(arena, frame)
            if (width <= 0 || height <= 0) throw WicException(E_FAIL)
            val longEdge = longEdgeFor(width, height)
            var source = frame
            var sourceWidth = width
            var sourceHeight = height
            if (isCameraRaw(arena, decoder)) {
                coveringPreview(arena, decoder, width, height, longEdge)?.let { preview ->
                    held.add(preview)
                    source = preview
                    size(arena, preview).let { (w, h) -> sourceWidth = w; sourceHeight = h }
                }
            }
            val (outWidth, outHeight) = bounded(sourceWidth, sourceHeight, longEdge)
            if (outWidth != sourceWidth || outHeight != sourceHeight) {
                val scaler = out(arena) { call(factory, FACTORY_CREATE_BITMAP_SCALER, PTR_ARG, it) }.also(held::add)
                hr(call(scaler, SCALER_INITIALIZE, SCALER_INIT_ARGS, source, outWidth, outHeight, WIC_INTERPOLATION_FANT))
                source = scaler
            }
            val converter = out(arena) { call(factory, FACTORY_CREATE_FORMAT_CONVERTER, PTR_ARG, it) }.also(held::add)
            hr(
                call(
                    converter, CONVERTER_INITIALIZE, CONVERTER_INIT_ARGS,
                    source, guid(arena, GUID_PIXEL_FORMAT_32BPP_BGRA), WIC_DITHER_NONE,
                    MemorySegment.NULL, 0.0, WIC_PALETTE_CUSTOM,
                ),
            )
            read(arena, converter, outWidth, outHeight, orientation)
        } finally {
            held.asReversed().forEach { runCatching { release(it) } }
            // The bytes are decrypted user content: leave none of them behind in freed native memory.
            data.fill(0.toByte())
        }
    }

    fun hasDecoderFor(containerFormat: String): Boolean = Arena.ofConfined().use { arena ->
        val slot = arena.allocate(PTR)
        val result = call(
            factory, FACTORY_CREATE_DECODER, PTR_PTR_PTR_ARGS,
            guid(arena, containerFormat), MemorySegment.NULL, slot,
        )
        when {
            result >= 0 -> {
                release(slot.get(PTR, 0L))
                true
            }
            result == WicImageDecoder.WINCODEC_ERR_COMPONENTNOTFOUND -> false
            else -> throw WicException(result)
        }
    }

    /** Whether WIC chose a camera-raw decoder for these bytes: the raw one, or the in-box DNG one. */
    private fun isCameraRaw(arena: Arena, decoder: MemorySegment): Boolean {
        val format = arena.allocate(16L, 8L)
        if (call(decoder, DECODER_GET_CONTAINER_FORMAT, PTR_ARG, format) < 0) return false
        return RAW_CONTAINERS.any { format.mismatch(guid(arena, it)) == -1L }
    }

    /**
     * A camera raw's embedded preview (`IWICBitmapDecoder::GetPreview`: the camera's own full-size JPEG, which
     * Windows' raw decoder hands back without developing the sensor data) when it is at least as large as
     * what is asked for — [longEdge], or the full [width] × [height] frame — and has the frame's shape;
     * otherwise `null`, and the caller develops the raw frame itself.
     *
     * Measured on this port's dev PC: developing a 50 MP raw through the scaler takes 1.2–2 s and ~1 GB of peak
     * working set, while a preview is a JPEG decode; a thumbnail, a viewer render and an index pass never need more than the preview carries.
     *
     * ⚠ Same shape or nothing: the preview is stored in the frame's own orientation, and the frame's
     * orientation is what the caller turns by. A preview of another shape (a camera that stores it turned,
     * or cropped to another aspect) would come out turned wrong or squeezed, so the frame wins.
     */
    private fun coveringPreview(arena: Arena, decoder: MemorySegment, width: Int, height: Int, longEdge: Int): MemorySegment? {
        val slot = arena.allocate(PTR)
        if (call(decoder, DECODER_GET_PREVIEW, PTR_ARG, slot) < 0) return null
        val preview = slot.get(PTR, 0L)
        if (preview == MemorySegment.NULL) return null
        val (w, h) = runCatching { size(arena, preview) }.getOrDefault(0 to 0)
        val needed = if (longEdge > 0) minOf(longEdge, maxOf(width, height)) else maxOf(width, height)
        val sameShape = w > 0 && h > 0 && (w >= h) == (width >= height) &&
            Math.abs(w.toDouble() / h - width.toDouble() / height) <= PREVIEW_ASPECT_TOLERANCE * width / height
        if (sameShape && maxOf(w, h) >= needed) return preview
        release(preview)
        return null
    }

    private fun size(arena: Arena, source: MemorySegment): Pair<Int, Int> {
        val w = arena.allocate(INT)
        val h = arena.allocate(INT)
        hr(call(source, SOURCE_GET_SIZE, PTR_PTR_ARGS, w, h))
        return w.get(INT, 0L) to h.get(INT, 0L)
    }

    /**
     * The frame's EXIF orientation. ⚠ The names differ by container — the Windows property
     * `System.Photo.Orientation` covers JPEG and TIFF, the raw paths cover the rest — so each is asked
     * in turn and the first answer in 1..8 wins. A container with no metadata reader is "none".
     */
    private fun orientationOf(arena: Arena, frame: MemorySegment): Int? {
        val slot = arena.allocate(PTR)
        if (call(frame, FRAME_GET_METADATA_QUERY_READER, PTR_ARG, slot) < 0) return null
        val reader = slot.get(PTR, 0L)
        try {
            for (name in ORIENTATION_QUERIES) {
                val value = arena.allocate(PROPVARIANT_SIZE, 8L)
                if (call(reader, READER_GET_METADATA_BY_NAME, PTR_PTR_ARGS, wide(arena, name), value) < 0) continue
                try {
                    val orientation = when (value.get(ValueLayout.JAVA_SHORT, 0L).toInt()) {
                        VT_UI2 -> value.get(ValueLayout.JAVA_SHORT, 8L).toInt() and 0xFFFF
                        VT_UI4, VT_I4 -> value.get(INT, 8L)
                        else -> null
                    }
                    if (orientation != null && orientation in 1..8) return orientation
                } finally {
                    propVariantClear.invokeWithArguments(value)
                }
            }
            return null
        } finally {
            release(reader)
        }
    }

    /**
     * The source's pixels in bands of rows, so the native buffer stays small however large the image:
     * [onBand] gets each band as packed ints and its first row. WIC's 32bpp BGRA is the bytes B, G, R,
     * A — a little-endian `0xAARRGGBB`, so each pixel already reads as ARGB; its alpha is still to
     * flatten ([overWhite]).
     */
    private inline fun forEachBand(
        arena: Arena,
        source: MemorySegment,
        width: Int,
        height: Int,
        onBand: (band: IntArray, y: Int, rows: Int) -> Unit,
    ) {
        val stride = Math.multiplyExact(width, 4)
        val bandRows = (BAND_BYTES / stride).coerceIn(1, height)
        val buffer = arena.allocate(stride.toLong() * bandRows, 8L)
        val band = IntArray(width * bandRows)
        val rect = arena.allocate(16L, 4L)
        var y = 0
        while (y < height) {
            val rows = minOf(bandRows, height - y)
            rect.set(INT, 0L, 0)
            rect.set(INT, 4L, y)
            rect.set(INT, 8L, width)
            rect.set(INT, 12L, rows)
            hr(call(source, SOURCE_COPY_PIXELS, COPY_PIXELS_ARGS, rect, stride, stride * rows, buffer))
            MemorySegment.copy(buffer, LE_INT, 0L, band, 0, rows * width)
            onBand(band, y, rows)
            y += rows
        }
    }

    // Unbound handles, one per signature: the function pointer is the first argument, `this` the second.
    private val PTR_ARG = method(PTR)
    private val PTR_PTR_ARGS = method(PTR, PTR)
    private val PTR_INT_ARGS = method(PTR, INT)
    private val INT_PTR_ARGS = method(INT, PTR)
    private val PTR_PTR_PTR_ARGS = method(PTR, PTR, PTR)
    private val PTR_PTR_INT_PTR_ARGS = method(PTR, PTR, INT, PTR)
    private val SCALER_INIT_ARGS = method(PTR, INT, INT, INT)
    private val CONVERTER_INIT_ARGS = method(PTR, PTR, INT, PTR, ValueLayout.JAVA_DOUBLE, INT)
    private val COPY_PIXELS_ARGS = method(PTR, INT, INT, PTR)

    companion object {
        private val INT = ValueLayout.JAVA_INT
        private val PTR = ValueLayout.ADDRESS
        private val LE_INT = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN)
        private val linker = Linker.nativeLinker()
        private val releaseHandle = linker.downcallHandle(FunctionDescriptor.of(INT, PTR))

        private fun method(vararg arguments: MemoryLayout): MethodHandle =
            linker.downcallHandle(FunctionDescriptor.of(INT, PTR, *arguments))

        private fun symbol(library: String, name: String): MemorySegment =
            SymbolLookup.libraryLookup(library, Arena.global()).find(name).orElseThrow()

        private lateinit var coInitializeEx: MethodHandle
        private lateinit var coCreateInstance: MethodHandle
        private const val COINIT_MULTITHREADED = 0
        private lateinit var propVariantClear: MethodHandle

        /**
         * Resolves the symbols, keeps the MTA alive for the rest of the process and creates the one
         * shared factory.
         *
         * ⚠ The factory is created on a fresh worker thread that joins the MTA itself
         * (`CoInitializeEx(COINIT_MULTITHREADED)`) before `CoCreateInstance`: created on a caller that
         * happens to be a single-threaded apartment (a Swing thread can be one), it would belong to
         * that apartment. The worker never calls `CoUninitialize` — the factory outlives it and is used
         * for the rest of the process, and the MTA it lives in is held open by `CoIncrementMTAUsage`.
         */
        fun load(): WicBindings {
            check(PTR.byteSize() == 8L) { "64-bit only" }
            val coIncrementMtaUsage = linker.downcallHandle(
                symbol("ole32.dll", "CoIncrementMTAUsage"), FunctionDescriptor.of(INT, PTR),
            )
            coInitializeEx = linker.downcallHandle(
                symbol("ole32.dll", "CoInitializeEx"), FunctionDescriptor.of(INT, PTR, INT),
            )
            coCreateInstance = linker.downcallHandle(
                symbol("ole32.dll", "CoCreateInstance"), FunctionDescriptor.of(INT, PTR, PTR, INT, PTR, PTR),
            )
            propVariantClear = linker.downcallHandle(
                symbol("ole32.dll", "PropVariantClear"), FunctionDescriptor.of(INT, PTR),
            )
            // The cookie is never handed back: the MTA must outlive every decode, and the process.
            hr(coIncrementMtaUsage.invokeWithArguments(Arena.global().allocate(PTR)) as Int)
            return WicBindings(
                onFreshThread {
                    // S_OK or S_FALSE (already in the MTA through the usage cookie): both leave this
                    // thread in the MTA. Deliberately unbalanced — see the KDoc.
                    hr(coInitializeEx.invokeWithArguments(MemorySegment.NULL, COINIT_MULTITHREADED) as Int)
                    Arena.ofConfined().use { createFactory(it) }
                },
            )
        }

        private fun <T> onFreshThread(block: () -> T): T {
            var result: Result<T>? = null
            val thread = Thread({ result = runCatching(block) }, "wic-factory")
            thread.isDaemon = true
            thread.start()
            thread.join()
            return checkNotNull(result).getOrThrow()
        }

        private fun createFactory(arena: Arena): MemorySegment = out(arena) {
            coCreateInstance.invokeWithArguments(
                guid(arena, CLSID_WIC_IMAGING_FACTORY_2), MemorySegment.NULL, CLSCTX_INPROC_SERVER,
                guid(arena, IID_WIC_IMAGING_FACTORY), it,
            ) as Int
        }

        private fun release(instance: MemorySegment) {
            releaseHandle.invokeWithArguments(slot(instance, SLOT_RELEASE), instance)
        }

        /** Invokes vtable [index] of [instance] through the shared [handle]; every method used here returns an HRESULT. */
        private fun call(instance: MemorySegment, index: Int, handle: MethodHandle, vararg arguments: Any): Int =
            handle.invokeWithArguments(slot(instance, index), instance, *arguments) as Int

        /** Runs [create] with a fresh out-pointer and answers what it wrote, or throws its HRESULT. */
        private inline fun out(arena: Arena, create: (MemorySegment) -> Int): MemorySegment {
            val slot = arena.allocate(PTR)
            hr(create(slot))
            val instance = slot.get(PTR, 0L)
            if (instance == MemorySegment.NULL) throw WicException(E_POINTER)
            return instance
        }

        private fun slot(instance: MemorySegment, index: Int): MemorySegment {
            val table = instance.reinterpret(PTR.byteSize()).get(PTR, 0L)
            return table.reinterpret(PTR.byteSize() * (index + 1)).getAtIndex(PTR, index.toLong())
        }

        private fun hr(result: Int) {
            if (result < 0) throw WicException(result)
        }

        /** [width] × [height] scaled so the longer edge is at most [longEdge]; never upscaled. */
        internal fun bounded(width: Int, height: Int, longEdge: Int): Pair<Int, Int> {
            val long = maxOf(width, height)
            if (longEdge <= 0 || long <= longEdge) return width to height
            val scale = longEdge.toDouble() / long
            val w = Math.round(width * scale).toInt().coerceIn(1, longEdge)
            val h = Math.round(height * scale).toInt().coerceIn(1, longEdge)
            return w to h
        }

        /**
         * Whether [bytes] are a DNG: a TIFF whose IFD 0 carries `DNGVersion` (tag 50706). Bounds-checked
         * throughout — these are untrusted bytes — and anything malformed is "no".
         */
        internal fun isDng(bytes: ByteArray): Boolean {
            val order = tiffOrder(bytes) ?: return false
            val buffer = ByteBuffer.wrap(bytes).order(order)
            val ifd = buffer.getInt(4).toLong() and 0xFFFFFFFFL
            if (ifd + 2 > bytes.size) return false
            val count = buffer.getShort(ifd.toInt()).toInt() and 0xFFFF
            for (i in 0 until count) {
                val entry = ifd + 2 + i * 12L
                if (entry + 12 > bytes.size) return false
                if ((buffer.getShort(entry.toInt()).toInt() and 0xFFFF) == TAG_DNG_VERSION) return true
            }
            return false
        }

        private const val TAG_DNG_VERSION = 50706

        /** Whether [bytes] open as a classic TIFF (`II*\0` or `MM\0*`) — the frame most camera raws use. */
        internal fun isTiff(bytes: ByteArray): Boolean = tiffOrder(bytes) != null

        private fun tiffOrder(bytes: ByteArray): ByteOrder? {
            if (bytes.size < 8) return null
            val order = when {
                bytes[0] == 'I'.code.toByte() && bytes[1] == 'I'.code.toByte() -> ByteOrder.LITTLE_ENDIAN
                bytes[0] == 'M'.code.toByte() && bytes[1] == 'M'.code.toByte() -> ByteOrder.BIG_ENDIAN
                else -> return null
            }
            return order.takeIf { ByteBuffer.wrap(bytes).order(order).getShort(2).toInt() == 42 }
        }

        /** A non-premultiplied ARGB pixel composited over white, opaque. */
        internal fun overWhite(pixel: Int): Int {
            val a = pixel ushr 24
            if (a == 0xFF) return pixel
            val inverse = 0xFF - a
            fun channel(shift: Int): Int = (((pixel ushr shift) and 0xFF) * a + 0xFF * inverse + 127) / 0xFF
            return (0xFF shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
        }

        private fun wide(arena: Arena, text: String): MemorySegment {
            val bytes = (text + '\u0000').toByteArray(Charsets.UTF_16LE)
            val segment = arena.allocate(bytes.size.toLong(), 2L)
            MemorySegment.copy(MemorySegment.ofArray(bytes), 0L, segment, 0L, bytes.size.toLong())
            return segment
        }

        /** A `GUID`: three little-endian fields, then eight bytes in text order. */
        private fun guid(arena: Arena, text: String): MemorySegment {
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

        private const val CLSCTX_INPROC_SERVER = 1
        private const val E_FAIL = 0x80004005.toInt()
        private const val E_POINTER = 0x80004003.toInt()

        internal const val CLSID_WIC_IMAGING_FACTORY_2 = "317D06E8-5F24-433D-BDF7-79CE68D8ABC2"
        internal const val IID_WIC_IMAGING_FACTORY = "EC5EC8A9-C395-4314-9C77-54D7A935FF70"
        internal const val GUID_PIXEL_FORMAT_32BPP_BGRA = "6FDDC324-4E03-4BFE-B185-3D77768DC90F"

        private const val WIC_DECODE_METADATA_CACHE_ON_DEMAND = 0
        private const val WIC_INTERPOLATION_FANT = 3
        private const val WIC_DITHER_NONE = 0
        private const val WIC_PALETTE_CUSTOM = 0

        private const val VT_I4 = 3
        private const val VT_UI2 = 18
        private const val VT_UI4 = 19

        /** `PROPVARIANT` on x64: an 8-byte header (`vt` and three reserved words), then a 16-byte union. */
        private const val PROPVARIANT_SIZE = 24L

        /** The native band [forEachBand] copies through: 4 MiB. */
        private const val BAND_BYTES = 4 shl 20

        internal val ORIENTATION_QUERIES = listOf(
            "System.Photo.Orientation",
            "/app1/ifd/{ushort=274}",
            "/ifd/{ushort=274}",
        )

        // IUnknown.
        internal const val SLOT_RELEASE = 2

        // IWICImagingFactory: IUnknown (0–2), then CreateDecoderFromFilename 3,
        // CreateDecoderFromStream 4, CreateDecoderFromFileHandle 5, CreateComponentInfo 6,
        // CreateDecoder 7, CreateEncoder 8, CreatePalette 9, CreateFormatConverter 10,
        // CreateBitmapScaler 11, CreateBitmapClipper 12, CreateBitmapFlipRotator 13, CreateStream 14.
        internal const val FACTORY_CREATE_DECODER_FROM_STREAM = 4
        internal const val FACTORY_CREATE_DECODER = 7
        internal const val FACTORY_CREATE_FORMAT_CONVERTER = 10
        internal const val FACTORY_CREATE_BITMAP_SCALER = 11
        internal const val FACTORY_CREATE_STREAM = 14

        // IWICStream: IUnknown (0–2), ISequentialStream Read 3 / Write 4, IStream Seek 5 … Clone 13,
        // then InitializeFromIStream 14, InitializeFromFilename 15, InitializeFromMemory 16.
        internal const val STREAM_INITIALIZE_FROM_MEMORY = 16

        // IWICBitmapDecoder: IUnknown (0–2), QueryCapability 3, Initialize 4, GetContainerFormat 5,
        // GetDecoderInfo 6, CopyPalette 7, GetMetadataQueryReader 8, GetPreview 9,
        // GetColorContexts 10, GetThumbnail 11, GetFrameCount 12, GetFrame 13.
        internal const val DECODER_INITIALIZE = 4
        internal const val DECODER_GET_CONTAINER_FORMAT = 5
        internal const val DECODER_GET_PREVIEW = 9
        internal const val DECODER_GET_FRAME = 13

        /** The container formats whose embedded preview [coveringPreview] may use. */
        private val RAW_CONTAINERS = listOf(
            WicImageDecoder.GUID_CONTAINER_FORMAT_RAW,
            WicImageDecoder.GUID_CONTAINER_FORMAT_ADNG,
        )

        /** How far a preview's aspect may stray from the frame's, as a fraction of it (a few px of crop). */
        private const val PREVIEW_ASPECT_TOLERANCE = 0.02

        // IWICBitmapSource: IUnknown (0–2), GetSize 3, GetPixelFormat 4, GetResolution 5,
        // CopyPalette 6, CopyPixels 7. Its children continue at 8.
        internal const val SOURCE_GET_SIZE = 3
        internal const val SOURCE_COPY_PIXELS = 7

        // IWICBitmapFrameDecode: IWICBitmapSource (0–7), GetMetadataQueryReader 8.
        internal const val FRAME_GET_METADATA_QUERY_READER = 8

        // IWICBitmapScaler / IWICFormatConverter: IWICBitmapSource (0–7), Initialize 8.
        internal const val SCALER_INITIALIZE = 8
        internal const val CONVERTER_INITIALIZE = 8

        // IWICMetadataQueryReader: IUnknown (0–2), GetContainerFormat 3, GetLocation 4,
        // GetMetadataByName 5.
        internal const val READER_GET_METADATA_BY_NAME = 5
    }
}
