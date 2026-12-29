package org.tenshu.sync

import org.tenshu.core.fold
import org.tenshu.core.getOrNull

/**
 * A client-side handle to an open seekable content stream (D2b S3,
 * `docs/proposals/drive-streaming-preview.md` §3.5). Returned by [openStreamingContent]; bridges a
 * platform consumer (the Android `openProxyFileDescriptor` `onRead`, the iOS
 * `AVAssetResourceLoaderDelegate`, a bounded copy to a private file) to the [ReadContentRange] /
 * [CloseContentStream] ops without exposing the proxy/IPC types. [readRange] decrypts only the chunk(s) the range touches (bounded memory); [close]
 * releases the proxy-side session.
 *
 * Decoupled from the client by construction: the op-calling closures are injected, so this stays
 * plain logic (and unit-testable with fakes).
 */
class StreamingContentHandle(
    /** Opaque proxy-side session handle. */
    val handle: String,
    /** Total plaintext size of the file, for the consumer's content-length up front. */
    val totalSize: Long,
    private val readRangeFn: suspend (handle: String, offset: Long, length: Int) -> ByteArray?,
    private val closeFn: suspend (handle: String) -> Unit,
) {
    /**
     * Read up to [length] bytes at [offset]. Returns the bytes (≤ [length]; empty at/after EOF),
     * or `null` if the stream is closed or a covering chunk fails its integrity gate.
     */
    suspend fun readRange(offset: Long, length: Int): ByteArray? = readRangeFn(handle, offset, length)

    /** Close the stream and release its proxy-side decrypted-chunk buffers. Idempotent. */
    suspend fun close() = closeFn(handle)
}

/** [opening] as a handle whose reads and close go back to this service. */
fun SyncService.streamingHandle(opening: ContentStreamHandle): StreamingContentHandle =
    StreamingContentHandle(
        handle = opening.handle.get(),
        totalSize = opening.totalSize.get(),
        readRangeFn = { h, offset, length ->
            readContentRange(h, offset, length).fold(onSuccess = { it.getOrNull() }, onFailure = { null })
        },
        closeFn = { h -> closeContentStream(h) },
    )

/**
 * [openContentStream] as a [StreamingContentHandle], or `null` when the stream cannot be opened.
 * The caller fills the resolve triple, as for the op (a personal file is `(File.ID, path, File.Data.id)`).
 */
suspend fun SyncService.openStreamingContent(
    entityType: String,
    entityKey: String,
    propertyId: String,
): StreamingContentHandle? =
    openContentStream(entityType, entityKey, propertyId)
        .fold(onSuccess = { streamingHandle(it) }, onFailure = { null })
