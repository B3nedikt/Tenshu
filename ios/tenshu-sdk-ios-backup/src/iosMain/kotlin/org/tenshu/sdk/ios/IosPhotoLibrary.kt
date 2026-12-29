@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.tenshu.sdk.ios

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.plus
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSLock
import platform.Foundation.NSMutableData
import platform.Foundation.NSNumber
import platform.Foundation.NSSelectorFromString
import platform.Foundation.valueForKey
import platform.Foundation.appendData
import platform.Photos.PHAsset
import platform.Photos.PHAssetResource
import platform.Photos.PHAssetResourceDataRequestID
import platform.Photos.PHAssetResourceManager
import platform.Photos.PHAssetResourceRequestOptions
import platform.Photos.PHFetchOptions
import platform.posix.memcpy
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import org.tenshu.core.common.proxy.IncomingFiles
import org.tenshu.core.common.util.LargestUploadBytes
import org.tenshu.core.common.util.WholeFileHashingWriter

/**
 * Thin PhotoKit access for the iOS Synced-Folders reframe (ios-drive-parity.md P6b).
 *
 * Central home for the PhotoKit reads the backup path needs: resolving a
 * `phasset://<localIdentifier>` back to its `PHAsset` (used by [IosMediaSourceProvider] to
 * enumerate), and writing an asset's **original** resource to a file a chunk at a time
 * ([exportOriginal]). Enumeration + authorization requesting live in the provider / Swift; this
 * is the shared plumbing.
 *
 * The uploaded bytes ride the ordinary route-1 upload op — which, since P3b, stages + enqueues the
 * sealed chunks on the background `URLSession`. So a photo backed up here survives suspension the
 * same way a picker upload does.
 */
object IosPhotoLibrary {

    const val SCHEME = "phasset://"

    /** `phasset://<localIdentifier>` for a [PHAsset]. */
    fun uriFor(localIdentifier: String): String = SCHEME + localIdentifier

    /** The `localIdentifier` inside a `phasset://…` URI, or null if it isn't one. */
    fun localIdentifierOf(uri: String): String? =
        if (uri.startsWith(SCHEME)) uri.removePrefix(SCHEME).ifEmpty { null } else null

    /** Resolve a `phasset://` URI (or bare local id) to its [PHAsset], or null if gone. */
    fun assetFor(uri: String): PHAsset? {
        val localId = localIdentifierOf(uri) ?: uri
        val result = PHAsset.fetchAssetsWithLocalIdentifiers(listOf(localId), options = null)
        return result.firstObject() as? PHAsset
    }

    /** The resource [readOriginalBytes] reads: the asset's first, its original. */
    fun originalResource(asset: PHAsset): PHAssetResource? =
        PHAssetResource.assetResourcesForAsset(asset).firstOrNull() as? PHAssetResource

    /** The asset's original filename (e.g. `IMG_0421.HEIC`), or a fallback derived from its id. */
    fun originalFileName(asset: PHAsset, resource: PHAssetResource? = originalResource(asset)): String =
        resource?.originalFilename
            ?: (asset.localIdentifier.substringBefore('/').ifEmpty { "photo" })

    /**
     * The largest original [readOriginalBytes] holds in memory: **256 MiB**.
     *
     * ⚠ The backup's `formerMaxVideoBytes`: videos larger than it can sit behind the video watermark,
     * left out.
     */
    const val MAX_ORIGINAL_BYTES: Long = 256L * 1024 * 1024

    /**
     * The largest original [exportOriginal] writes to a file: the largest file an upload takes.
     *
     * ⚠⚠ No video of several gigabytes kept in iCloud alone has gone through the export on a phone
     * (`file-streaming-upload.md` §6d).
     */
    const val MAX_EXPORT_BYTES: Long = LargestUploadBytes

    /**
     * [resource]'s size in bytes without reading it, or `null` when it cannot be had.
     *
     * ⚠ PhotoKit has no public accessor for this. `fileSize` is a property of
     * `PHAssetResource` that is not in its header, read here through key-value coding and only
     * after asking the object whether it answers to it: `valueForKey` on a key an object does
     * not have raises an Objective-C exception, which Kotlin/Native cannot catch. An iOS that
     * drops the property therefore yields `null`, and the read's own ceiling
     * ([readOriginalBytes]) is what stops an original that is too large.
     */
    fun sizeOf(resource: PHAssetResource): Long? {
        if (!resource.respondsToSelector(NSSelectorFromString(FILE_SIZE_KEY))) return null
        return (resource.valueForKey(FILE_SIZE_KEY) as? NSNumber)?.longLongValue?.takeIf { it > 0 }
    }

    private const val FILE_SIZE_KEY = "fileSize"

    /**
     * Read the asset's **original** resource bytes (full quality, incl. video) into a single
     * `ByteArray` via [PHAssetResourceManager.requestDataForResource]. Suspends until the
     * completion handler fires; null on any PhotoKit error or if the asset has no resource.
     *
     * The whole file is accumulated in memory — the P3b background session then chunks +
     * streams the sealed bytes — so the read is bounded: an original known to be larger than
     * [maxBytes] is not requested at all, and one whose size was unknown is abandoned at the
     * first byte past it. Both answer `null`, as a failed read does.
     */
    suspend fun readOriginalBytes(asset: PHAsset, maxBytes: Long = MAX_ORIGINAL_BYTES): ByteArray? {
        val resource = originalResource(asset) ?: return null
        val known = sizeOf(resource) ?: 0L
        if (known > maxBytes) {
            // ⚠ "Too large" is what the backup leaves out for good: only what no upload takes, not what this
            // read cannot hold.
            if (known > MAX_EXPORT_BYTES) foundOverCeiling(asset.localIdentifier)
            return null
        }
        val options = PHAssetResourceRequestOptions().apply {
            setNetworkAccessAllowed(true) // fetch from iCloud if the original isn't local
        }
        val buffer = NSMutableData()
        val manager = PHAssetResourceManager.defaultManager()
        var tooLarge = false
        // ⚠ The ceiling answers by itself, without waiting for PhotoKit to call the completion
        // handler of a request it was told to cancel; whichever comes first is the one answer.
        val answered = AtomicInt(0)
        return suspendCancellableCoroutine { continuation ->
            var request: PHAssetResourceDataRequestID = 0
            request = manager.requestDataForAssetResource(
                resource = resource,
                options = options,
                dataReceivedHandler = { data: NSData? ->
                    if (data != null && !tooLarge) {
                        if (overCeiling(buffer.length.toLong(), data.length.toLong(), maxBytes)) {
                            // Past the ceiling: stop asking, and hold none of it.
                            tooLarge = true
                            buffer.setLength(0u)
                            if (maxBytes >= MAX_EXPORT_BYTES) foundOverCeiling(asset.localIdentifier)
                            manager.cancelDataRequest(request)
                            if (answered.compareAndSet(0, 1)) continuation.resume(null)
                        } else {
                            buffer.appendData(data)
                        }
                    }
                },
                completionHandler = { error: NSError? ->
                    if (answered.compareAndSet(0, 1)) {
                        continuation.resume(if (error != null || tooLarge) null else buffer.toByteArray())
                    }
                },
            )
            continuation.invokeOnCancellation { manager.cancelDataRequest(request) }
        }
    }

    /**
     * Writes the asset's **original** into [incoming] under [name] as PhotoKit delivers it and
     * hashes it on the way (`file-streaming-upload.md` D6a). At most one 2 MiB stride of it is
     * in hand beside the chunk PhotoKit delivered. Throws on any failure or cancellation, and
     * then leaves no file.
     *
     * [admit] is asked once, before anything is written, with the size when PhotoKit tells it
     * ([sizeOf]): the caller's own refusals, which let a video of gigabytes not be fetched from
     * iCloud only to be refused. ⚠ Not asked for an original that does not tell its size.
     *
     * ⚠⚠ The disk is checked first, for [copies] times the size ([requireRoomFor]). A phone
     * that is nearly full is refused before the export, not half-way through.
     *
     * ⚠ [maxBytes] is the ceiling ([MAX_EXPORT_BYTES]):
     * an original past it is abandoned at the first byte beyond and remembered ([wasOverCeiling]).
     * `null` is no ceiling.
     *
     * ⚠ Assumes what [readOriginalBytes] assumes of PhotoKit: chunks arrive in order, and the
     * completion after the last. The length written is not compared with [sizeOf], which reads
     * an undocumented property.
     */
    suspend fun exportOriginal(
        asset: PHAsset,
        incoming: IncomingFiles,
        name: String,
        maxBytes: Long? = MAX_EXPORT_BYTES,
        copies: Int = 2,
        admit: suspend (size: Long) -> Unit = {},
    ): ExportedOriginal {
        val resource = originalResource(asset) ?: error("PhotoKit asset has no original: ${asset.localIdentifier}")
        val knownSize = sizeOf(resource)
        if (maxBytes != null && (knownSize ?: 0L) > maxBytes) {
            foundOverCeiling(asset.localIdentifier)
            throw OriginalTooLargeException(asset.localIdentifier)
        }
        if (knownSize != null) admit(knownSize)
        requireRoomFor(knownSize, incoming.availableSpaceBytes(), copies)

        val options = PHAssetResourceRequestOptions().apply {
            setNetworkAccessAllowed(true) // fetch from iCloud if the original isn't local
        }
        val manager = PHAssetResourceManager.defaultManager()
        val writer = WholeFileHashingWriter { offset, bytes -> incoming.writeRange(name, offset, bytes) }
        // ⚠⚠ One lock around every write and around the removal after a failure. PhotoKit writes
        // from its own queue while a cancellation removes the file from another thread, and a
        // write that lands after the removal would put the file back with nothing left to name it.
        val lock = NSLock()
        var stopped = false // guarded by `lock`
        fun <T> locked(block: () -> T): T {
            lock.lock()
            try {
                return block()
            } finally {
                lock.unlock()
            }
        }
        try {
            return suspendCancellableCoroutine { continuation ->
                var request: PHAssetResourceDataRequestID = 0
                fun stop(cause: Throwable) {
                    val first = locked { !stopped.also { stopped = true } }
                    if (first) {
                        manager.cancelDataRequest(request)
                        // ⚠ Answered here, without waiting for the completion handler of a request
                        // that was told to cancel.
                        continuation.resumeWithException(cause)
                    }
                }
                request = manager.requestDataForAssetResource(
                    resource = resource,
                    options = options,
                    dataReceivedHandler = { data: NSData? ->
                        // ⚠ Nothing may be thrown out of a block PhotoKit calls: it would end the app.
                        val failure: Throwable? = if (data == null) null else locked {
                            if (stopped) return@locked null
                            try {
                                if (maxBytes != null && overCeiling(writer.size, data.length.toLong(), maxBytes)) {
                                    foundOverCeiling(asset.localIdentifier)
                                    throw OriginalTooLargeException(asset.localIdentifier)
                                }
                                // ⚠ In strides: PhotoKit does not say how large a chunk is, and one
                                // copied whole would be the original in memory after all.
                                val length = data.length.toInt()
                                var at = 0
                                while (at < length) {
                                    val n = minOf(EXPORT_STRIDE_BYTES, length - at)
                                    writer.append(data.toByteArray(at, n))
                                    at += n
                                }
                                null
                            } catch (e: Throwable) {
                                e
                            }
                        }
                        if (failure != null) stop(failure)
                    },
                    completionHandler = { error: NSError? ->
                        if (error != null) {
                            stop(IllegalStateException("PhotoKit could not deliver the original: ${error.localizedDescription}"))
                        } else {
                            val result: Result<ExportedOriginal>? = locked {
                                if (stopped) return@locked null
                                stopped = true
                                runCatching { ExportedOriginal(name, contentHash = writer.finish(), size = writer.size) }
                            }
                            result?.let(continuation::resumeWith)
                        }
                    },
                )
                continuation.invokeOnCancellation {
                    locked { stopped = true }
                    manager.cancelDataRequest(request)
                }
            }
        } catch (e: Throwable) {
            locked {
                stopped = true
                incoming.delete(name)
            }
            throw e
        }
    }

    /**
     * Refuses what the disk has no room for: [size], [copies] times over, with
     * [FREE_SPACE_MARGIN_BYTES] left free. An upload needs two copies, the stored file and,
     * while it uploads, the sealed chunks staged for the background session, which can be as
     * large again; a duplicate check needs the one. An unknown [size] is held to the margin
     * alone, and an unknown [available] to nothing: the write itself fails cleanly when the
     * disk does fill.
     */
    internal fun requireRoomFor(size: Long?, available: Long?, copies: Int = 2) {
        if (available == null) return
        val needed = copies * (size ?: 0L) + FREE_SPACE_MARGIN_BYTES
        if (needed > available) throw NotEnoughSpaceOnDeviceException()
    }

    /** The most of a delivered chunk copied out at once: the store's own stride. */
    private const val EXPORT_STRIDE_BYTES: Int = 2 * 1024 * 1024

    /** What an export leaves free at the least: room for the system and for what else is written. */
    internal const val FREE_SPACE_MARGIN_BYTES: Long = 256L * 1024 * 1024

    /**
     * The originals a read gave up on as larger than its ceiling, by local identifier. Kept for
     * the process: the backup asks after a read came back empty, and leaves such a video out
     * instead of reading it up to the ceiling again on every drain.
     */
    private val overCeilingIds = AtomicReference<Set<String>>(emptySet())

    internal fun foundOverCeiling(localIdentifier: String) {
        while (true) {
            val known = overCeilingIds.value
            if (localIdentifier in known || overCeilingIds.compareAndSet(known, known + localIdentifier)) return
        }
    }

    /** Whether a read of the asset behind [uri] gave up at the ceiling in this process. */
    fun wasOverCeiling(uri: String): Boolean = localIdentifierOf(uri)?.let { it in overCeilingIds.value } == true

    /**
     * The originals whose last upload was refused for want of room on the device, by local
     * identifier: what lets the backup's summary say so ([wasShortOfSpace]), since the refusal
     * itself crosses the upload op as an untyped failure. Kept by [PhotoExports], which sees
     * every attempt begin and every refusal.
     */
    private val shortOfSpaceIds = AtomicReference<Set<String>>(emptySet())

    internal fun shortOfSpace(localIdentifier: String, short: Boolean) {
        while (true) {
            val known = shortOfSpaceIds.value
            if ((localIdentifier in known) == short) return
            val next = if (short) known + localIdentifier else known - localIdentifier
            if (shortOfSpaceIds.compareAndSet(known, next)) return
        }
    }

    /** Whether the last upload of the original behind [uri] was refused for want of room on the device. */
    fun wasShortOfSpace(uri: String): Boolean = localIdentifierOf(uri)?.let { it in shortOfSpaceIds.value } == true

    /** Whether [incoming] more bytes on top of [held] would pass [maxBytes]. */
    internal fun overCeiling(held: Long, incoming: Long, maxBytes: Long): Boolean = held + incoming > maxBytes
}

/** An original written to a file by [IosPhotoLibrary.exportOriginal]: its name there, its hash, its length. */
class ExportedOriginal(val name: String, val contentHash: String, val size: Long)

/**
 * This iPhone has no room for an original and the copies made while it uploads.
 * ⚠ Its message does not reach the user: the op reports an untyped failure by its id alone.
 * The backup learns the cause from [IosPhotoLibrary.wasShortOfSpace].
 */
class NotEnoughSpaceOnDeviceException : IllegalStateException("Not enough free space on this iPhone to back up this item")

/** An original larger than the export's ceiling; the backup leaves it out and says so. */
class OriginalTooLargeException(localIdentifier: String) : IllegalStateException("The original is too large to back up: $localIdentifier")

/** Filter for images-only vs images+video fetches (mirrors the provider's `includeVideo`). */
internal fun imageOnlyFetchOptions(includeVideo: Boolean): PHFetchOptions = PHFetchOptions()

/** [length] bytes of this data from [offset]. */
private fun NSData.toByteArray(offset: Int, length: Int): ByteArray {
    val out = ByteArray(length)
    val from = bytes?.reinterpret<ByteVar>() ?: return out
    if (length > 0) out.usePinned { pinned -> memcpy(pinned.addressOf(0), from + offset, length.convert()) }
    return out
}

private fun NSData.toByteArray(): ByteArray {
    val size = length.toInt()
    if (size == 0) return ByteArray(0)
    val out = ByteArray(size)
    out.usePinned { pinned -> memcpy(pinned.addressOf(0), bytes, size.convert()) }
    return out
}
