package org.tenshu.inference.proxy.catalog

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.tenshu.core.common.proxy.FileDatabase

/**
 * How one transfer ended, in the words [BackgroundModelDownloader.transferFinished] takes.
 * ⚠ [delivered] is whether `<ref>.delivered` is there now; nothing else says so.
 */
data class ModelTransferEnd(val statusCode: Int, val errorMessage: String?, val delivered: Boolean)

/**
 * **One plain GET of one artifact, delivered whole** — the fetch behind the Android and desktop
 * [ModelTransferPort]s (`photos-feature-onboarding.md` §6, OB-1). It does what iOS's background
 * `URLSession` does for [BackgroundModelDownloader]: the body goes to `<ref>.delivered` and nowhere
 * else, and only once all of it arrived with a 2xx status.
 *
 * ⚠⚠ **It verifies nothing.** The downloader checks the delivered file's size and sha256 from disk
 * before anything is staged; this is a transport, not a gate.
 *
 * ⚠⚠ **What it fetched survives the transfer**, in a partial file named by the artifact and **not**
 * by the network choice ([partialPath]). So a transfer that was stopped (the process died, a job's
 * time ran out, the network rule paused it) resumes with a `Range` for the tail, and so does a
 * transfer of the same artifact started again under the other mobile-data choice: a ref names the
 * choice ([BackgroundModelDownloader.refOf]), the bytes do not. Who deletes a partial is the
 * port's business ([discardPartial]).
 *
 * ⚠ A `Range` answered with the whole body (200, not 206) starts the partial again: appending a
 * whole body to a head is a corrupt file the digest would only catch after the full download.
 * A `416` is a partial the server says is past the end (a process that died between the last
 * write and the move): it is dropped, and the transfer fails as one worth another try, from zero.
 *
 * ⚠⚠ **Only a failure with no answer is worth another try**, and a connection that drops or times
 * out **after** a `200`/`206` is one: it is reported with status `0`, never with the status the
 * response began with, or the port would give up on the commonest failure of all. ⚠ A failure to
 * *write* what arrived (a full disk) is this device's, not the network's: it keeps the status. So is a body that
 * ended early (fewer bytes than the response said it carried): it is never delivered.
 *
 * ⚠⚠ **One transfer per artifact at a time** in this process ([artifactLocks]): a cancelled
 * transfer can still be finishing when the other mobile-data choice starts, and both would write,
 * delete or move one partial.
 */
class ModelTransferRunner(
    private val httpClient: HttpClient,
    private val files: FileDatabase,
    private val downloadsDir: String = BackgroundModelDownloader.DEFAULT_DOWNLOADS_DIR,
    private val chunkBytes: Int = ModelDownloadChunkBytes,
) {

    /**
     * Fetches [url] for [ref]. [progressed] is told the bytes of the body held so far, partial
     * included. ⚠ A cancellation propagates and keeps the partial.
     */
    suspend fun run(ref: String, url: String, progressed: (Long) -> Unit = {}): ModelTransferEnd {
        if (!BackgroundModelDownloader.isRef(ref)) return ModelTransferEnd(0, "Not a transfer ref: '$ref'.", delivered = false)
        return lockOf(artifactOf(ref)).withLock { runAlone(ref, url, progressed) }
    }

    /** A failure on this side of the body (writing it, or its progress), not the network's. */
    private class LocalFailure(cause: Exception) : Exception(cause)

    private val locksLock = SynchronizedObject()
    private val artifactLocks = HashMap<String, Mutex>()

    private fun lockOf(artifact: String): Mutex = synchronized(locksLock) { artifactLocks.getOrPut(artifact) { Mutex() } }

    private suspend fun runAlone(ref: String, url: String, progressed: (Long) -> Unit): ModelTransferEnd {
        val partial = partialPath(downloadsDir, ref)
        var resumeFrom: Long = files.fileSize(partial) ?: 0L
        var status = 0
        var refusal: String? = null
        try {
            httpClient.prepareGet(url) {
                if (resumeFrom > 0L) header(HttpHeaders.Range, "bytes=$resumeFrom-")
            }.execute { response: HttpResponse ->
                status = response.status.value
                if (response.status == HttpStatusCode.RequestedRangeNotSatisfiable) {
                    files.deleteFile(partial)
                    // ⚠ Worth another try: without the partial the next one asks for all of it.
                    status = 0
                    refusal = "The server has no bytes past the $resumeFrom already held."
                    return@execute
                }
                if (!response.status.isSuccess()) {
                    refusal = "The server answered ${response.status}."
                    return@execute
                }
                if (resumeFrom > 0L && response.status != HttpStatusCode.PartialContent) {
                    files.deleteFile(partial)
                    resumeFrom = 0L
                }
                progressed(resumeFrom)
                val expectedEnd: Long? = response.contentLength()?.let { it + resumeFrom }
                var written = resumeFrom
                val channel = response.bodyAsChannel()
                val buffer = ByteArray(chunkBytes)
                while (true) {
                    val read = channel.readAvailable(buffer, 0, buffer.size)
                    if (read <= 0) break
                    try {
                        // ⚠ A copy: the buffer is reused, and a FileDatabase may keep what it is handed.
                        files.writeBytesRange(partial, written, buffer.copyOf(read))
                        written += read
                        progressed(written)
                    } catch (local: Exception) {
                        if (local is kotlinx.coroutines.CancellationException) throw local
                        throw LocalFailure(local)
                    }
                }
                if (expectedEnd != null && written != expectedEnd) {
                    // ⚠ Kept: the next try asks for the rest.
                    status = 0
                    refusal = "The body ended after $written of $expectedEnd bytes."
                }
            }
        } catch (failure: kotlinx.coroutines.CancellationException) {
            throw failure
        } catch (local: LocalFailure) {
            // ⚠ This device's own failure (a full disk): another try would meet it again.
            return ModelTransferEnd(status, local.cause?.message ?: local.toString(), delivered = false)
        } catch (failure: Exception) {
            // ⚠⚠ Status 0 whatever the response began with: a dropped or timed-out body is no answer.
            return ModelTransferEnd(0, failure.message ?: failure.toString(), delivered = false)
        }
        refusal?.let { return ModelTransferEnd(status, it, delivered = false) }
        val delivered = BackgroundModelDownloader.deliveredPath(downloadsDir, ref)
        // An earlier delivery under the same ref is the same content-addressed artifact.
        files.deleteFile(delivered)
        if (files.fileSize(partial) == null) files.writeRawByteArray(partial, ByteArray(0))
        files.moveFile(partial, delivered)
        return ModelTransferEnd(status, null, delivered = files.fileSize(delivered) != null)
    }

    /** Deletes what [ref]'s artifact had fetched so far, under either choice. */
    fun discardPartial(ref: String) {
        if (BackgroundModelDownloader.isRef(ref)) files.deleteFile(partialPath(downloadsDir, ref))
    }

    companion object {
        const val PARTIAL_SUFFIX: String = ".partial"

        /** [ref] without its network choice: what names the artifact's bytes. */
        fun artifactOf(ref: String): String = ref.substringBeforeLast('.')

        /** Where the bytes of [ref]'s artifact gather before they are delivered. */
        fun partialPath(downloadsDir: String, ref: String): String = "$downloadsDir/${artifactOf(ref)}$PARTIAL_SUFFIX"
    }
}
