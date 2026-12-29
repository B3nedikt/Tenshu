package app.tenshu.macos.video

import app.tenshu.macos.ffi.Dispatch
import app.tenshu.macos.ffi.ObjC
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Where a streamed video's bytes come from: ranged reads over content that is never a local file
 * (`drive-streaming-preview.md` S9).
 *
 * ⚠ [read] blocks, and is called from several threads at once: AVFoundation keeps more than one
 * request open (a file's index and its samples, or audio and video that are not interleaved).
 */
interface MacVideoByteSource {
    /** The whole content's length in bytes. */
    val totalSize: Long

    /**
     * Up to [length] bytes at [offset]; empty at or past the end, `null` when the bytes cannot be
     * had (the stream is closed, or a block failed its integrity check).
     */
    fun read(offset: Long, length: Int): ByteArray?
}

/**
 * Answers AVFoundation's requests for byte ranges of one asset from a [MacVideoByteSource]: the
 * `AVAssetResourceLoaderDelegate` that `StreamingVideoLoader.swift` is on an iPhone, as an
 * Objective-C class defined from Kotlin.
 *
 * ⚠⚠ **The callback only hands the request over.** It runs on the loader's dispatch queue and
 * must return at once; the reads happen on this loader's own threads, each request on its own,
 * because a read is a round trip to Control and one request waiting on another would stall
 * playback.
 *
 * ⚠⚠ **A request is answered in pieces of [RANGE_BYTES], checking for cancellation between them.**
 * AVFoundation asks for "everything from here to the end" and cancels that request when the user
 * seeks. Answered in one piece it would read the rest of the file into memory first.
 */
internal class MacVideoStreamLoader private constructor(
    private val source: MacVideoByteSource,
    private val contentType: String,
) {
    private val closed = AtomicBoolean(false)
    private var delegate: MemorySegment = MemorySegment.NULL
    private val workers: ExecutorService = Executors.newCachedThreadPool { task ->
        Thread(task, "tenshu-video-stream-${threadIds.incrementAndGet()}").apply { isDaemon = true }
    }

    /** Take [loadingRequest] (kept alive until it is finished) and answer it on a worker. */
    private fun accept(loadingRequest: MemorySegment): Boolean {
        if (closed.get()) return false
        val request = ObjC.send(loadingRequest, "retain")
        try {
            workers.execute {
                try {
                    fulfil(request)
                } catch (_: Throwable) {
                    runCatching { fail(request) }
                } finally {
                    ObjC.release(request)
                }
            }
        } catch (_: RuntimeException) {
            // Closed between the check and the hand-over.
            ObjC.release(request)
            return false
        }
        return true
    }

    private fun fulfil(request: MemorySegment) {
        val total = source.totalSize
        var offset = 0L
        var end = 0L
        val data = ObjC.autoreleasePool {
            val info = ObjC.send(request, "contentInformationRequest")
            if (!ObjC.isNull(info)) {
                ObjC.sendVoid(info, "setContentType:", ObjC.nsString(contentType))
                ObjC.sendWithLong(info, "setContentLength:", total)
                ObjC.sendVoidWithBool(info, "setByteRangeAccessSupported:", true)
            }
            val data = ObjC.send(request, "dataRequest")
            if (ObjC.isNull(data)) {
                ObjC.sendVoid(request, "finishLoading")
                return@autoreleasePool null
            }
            offset = ObjC.sendLong(data, "currentOffset")
            end = if (ObjC.sendBool(data, "requestsAllDataToEndOfResource")) {
                total
            } else {
                minOf(total, ObjC.sendLong(data, "requestedOffset") + ObjC.sendLong(data, "requestedLength"))
            }
            // Owned by the request, which this loader holds until the request is done.
            data
        } ?: return
        while (offset < end) {
            // A cancelled request must not be finished; a closed loader's is failed, not left open.
            if (isCancelled(request)) return
            if (closed.get()) return fail(request)
            val want = minOf(RANGE_BYTES.toLong(), end - offset).toInt()
            val bytes = source.read(offset, want) ?: return fail(request)
            // Short of the end with nothing read, or more than was asked: not the content it said.
            if (bytes.isEmpty() || bytes.size > want) return fail(request)
            // ⚠ A pool per piece: one request can last the whole video, and a pool around all of
            // it would keep every piece answered so far alive until the end.
            val answered = ObjC.autoreleasePool {
                if (ObjC.sendBool(request, "isCancelled")) return@autoreleasePool false
                respond(data, bytes)
                true
            }
            if (!answered) return
            offset += bytes.size
        }
        ObjC.autoreleasePool {
            if (!ObjC.sendBool(request, "isCancelled")) ObjC.sendVoid(request, "finishLoading")
        }
    }

    private fun isCancelled(request: MemorySegment): Boolean =
        ObjC.autoreleasePool { ObjC.sendBool(request, "isCancelled") }

    private fun respond(dataRequest: MemorySegment, bytes: ByteArray) {
        Arena.ofConfined().use { arena ->
            val native = arena.allocate(bytes.size.toLong())
            MemorySegment.copy(bytes, 0, native, ValueLayout.JAVA_BYTE, 0, bytes.size)
            // `dataWithBytes:length:` copies, so the arena may close as soon as this returns.
            val nsData = ObjC.sendWithPointerAndLong(
                ObjC.cls("NSData"), "dataWithBytes:length:", native, bytes.size.toLong(),
            )
            ObjC.sendVoid(dataRequest, "respondWithData:", nsData)
        }
    }

    private fun fail(request: MemorySegment): Unit = ObjC.autoreleasePool {
        if (ObjC.sendBool(request, "isCancelled") || ObjC.sendBool(request, "isFinished")) return@autoreleasePool
        // `NSURLErrorResourceUnavailable` in `NSURLErrorDomain`: what a loader over HTTP would report.
        val error = ObjC.sendWithPointerLongAndPointers(
            ObjC.cls("NSError"), "errorWithDomain:code:userInfo:",
            ObjC.nsString("NSURLErrorDomain"), -1008L, MemorySegment.NULL,
        )
        ObjC.sendVoid(request, "finishLoadingWithError:", error)
    }

    /**
     * Stop answering and let the delegate go. ⚠ After the player and its item are released: that
     * is what cancels the requests still open, and a worker in the middle of a read sees it next.
     */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        loaders.remove(delegate.address())
        workers.shutdown()
        ObjC.release(delegate)
    }

    companion object {
        /** One read. Matches the iPhone loader, and stays inside what one ranged read returns. */
        const val RANGE_BYTES = 256 * 1024

        /** A made-up scheme, so AVFoundation asks the delegate instead of fetching the URL itself. */
        private const val SCHEME = "tenshustream"
        private const val DELEGATE_CLASS = "TenshuVideoStreamLoaderDelegate"
        private const val FALLBACK_CONTENT_TYPE = "public.movie"

        private val threadIds = AtomicInteger()

        /** Delegate object address → its loader: one Objective-C class serves every open video. */
        private val loaders = ConcurrentHashMap<Long, MacVideoStreamLoader>()

        /** One queue for every loader: a callback only hands its request to a worker. */
        private val queue: MemorySegment by lazy { Dispatch.serialQueue("app.tenshu.video.stream-loader") }

        private val delegateClass: MemorySegment by lazy {
            ObjC.registerClass(
                name = DELEGATE_CLASS,
                superclassName = "NSObject",
                boolMethods2 = mapOf(
                    "resourceLoader:shouldWaitForLoadingOfRequestedResource:" to (
                        "B@:@@" to ObjC.BoolMethod2 { self, _, _, loadingRequest ->
                            // ⚠ Nothing may be thrown out of an upcall: it ends the process.
                            try {
                                if (loaders[self.address()]?.accept(loadingRequest) == true) 1 else 0
                            } catch (_: Throwable) {
                                0
                            }
                        }
                    ),
                ),
            )
        }

        /**
         * An asset whose bytes come from [source], and the loader answering for it, or `null` when
         * the bridge is unavailable. ⚠ Inside an autorelease pool: the asset is not retained.
         */
        fun assetOver(source: MacVideoByteSource, fileName: String): Pair<MemorySegment, MacVideoStreamLoader>? {
            if (ObjC.isNull(delegateClass)) return null
            if (ObjC.isNull(queue)) return null
            // The name is not put in the URL: only its extension matters, and that travels as the content type.
            val url = ObjC.send(ObjC.cls("NSURL"), "URLWithString:", ObjC.nsString("$SCHEME://video/content"))
            if (ObjC.isNull(url)) return null
            val asset = ObjC.send(ObjC.cls("AVURLAsset"), "URLAssetWithURL:options:", url, MemorySegment.NULL)
            if (ObjC.isNull(asset)) return null
            val delegate = ObjC.allocInit(DELEGATE_CLASS)
            if (ObjC.isNull(delegate)) return null
            val loader = MacVideoStreamLoader(source, contentTypeOf(fileName))
            loader.delegate = delegate
            loaders[delegate.address()] = loader
            ObjC.sendVoid(ObjC.send(asset, "resourceLoader"), "setDelegate:queue:", delegate, queue)
            return asset to loader
        }

        /** The uniform type identifier AVFoundation picks a parser by, from the file's extension. */
        internal fun contentTypeOf(fileName: String): String {
            val extension = fileName.substringAfterLast('.', "").lowercase()
            if (extension.isEmpty() || !extension.all { it.isLetterOrDigit() }) return FALLBACK_CONTENT_TYPE
            ObjC.framework("UniformTypeIdentifiers")
            val typeClass = ObjC.cls("UTType")
            if (ObjC.isNull(typeClass)) return FALLBACK_CONTENT_TYPE
            val type = ObjC.send(typeClass, "typeWithFilenameExtension:", ObjC.nsString(extension))
            if (ObjC.isNull(type)) return FALLBACK_CONTENT_TYPE
            val identifier = ObjC.send(type, "identifier")
            if (ObjC.isNull(identifier)) return FALLBACK_CONTENT_TYPE
            // An extension the system does not know gets a made-up "dyn." type no parser claims.
            return ObjC.kotlinString(identifier).takeUnless { it.startsWith("dyn.") } ?: FALLBACK_CONTENT_TYPE
        }
    }
}
