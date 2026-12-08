package org.tenshu.mail.test

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import org.tenshu.core.Data
import org.tenshu.core.GenericError
import org.tenshu.core.TResult
import org.tenshu.core.core.TContext
import org.tenshu.sync.common.ShareRead
import org.tenshu.sync.common.ShareReader
import org.tenshu.sync.common.ShareRelayClient

/**
 * An in-memory share plane with the relay's semantics: a descriptor, then its chunks; anonymous
 * reads; `410` for anything absent, revoked or expired. Share one instance between test users
 * and attachments can travel between them.
 *
 * ⚠ It checks no credential and no storage cap. That the real routes and the real clients agree
 * is the relay's own tests.
 */
class FakeShareRelay(private val context: TContext, private val nowEpochMs: () -> Long = { 0L }) : ShareRelayClient, ShareReader {

    private class Share(val sealedMeta: ByteArray, val chunkCount: Int, val expiresAtMillis: Long?)

    private val shares = LinkedHashMap<String, Share>()
    private val chunks = HashMap<Pair<String, Int>, ByteArray>()

    /** When `true`, every upload fails: the device cannot write to the relay. */
    var failUploads: Boolean = false

    /** When `true`, a share can be created and every chunk upload fails: the upload is cut short. */
    var failChunkUploads: Boolean = false

    /** When `true`, every read is unreachable: the relay is down. */
    var unreachable: Boolean = false

    /** Shares the relay answers with an error for, while serving every other one. */
    val erroring = HashSet<String>()

    /** Every share id passed to [deleteShare]. */
    val revoked = ArrayList<String>()

    /** How many descriptor reads were served or refused. */
    var descriptorReads: Int = 0

    /** Every share id created, oldest first. */
    fun shareIds(): List<String> = shares.keys.toList()

    /** Everything the relay holds for [shareId], concatenated: what the relay itself can see. */
    fun storedBytes(shareId: String): ByteArray {
        val share = shares[shareId] ?: return ByteArray(0)
        return (0 until share.chunkCount).fold(share.sealedMeta) { all, index -> all + (chunks[shareId to index] ?: ByteArray(0)) }
    }

    /** Take a share away, as a revoke or the relay's own garbage collection would. */
    fun remove(shareId: String) {
        shares.remove(shareId)
        chunks.keys.removeAll { it.first == shareId }
    }

    /** Flip one byte of the first chunk of [shareId]. */
    fun tamper(shareId: String) {
        val chunk = chunks[shareId to 0] ?: error("no chunk to tamper with")
        chunks[shareId to 0] = chunk.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
    }

    private fun refused(): TResult<Data?> =
        TResult.Failure.create(context, GenericError.create(context = context, message = "upload refused by the test"))

    @OptIn(ExperimentalEncodingApi::class)
    override suspend fun createShare(descriptor: ShareRelayClient.ShareDescriptor): TResult<Data?> {
        if (failUploads) return refused()
        val sealed = descriptor.sealedMetaBase64Url
        shares[descriptor.shareId] = Share(
            sealedMeta = Base64.UrlSafe.decode(sealed + "=".repeat((4 - sealed.length % 4) % 4)),
            chunkCount = descriptor.chunkCount,
            expiresAtMillis = descriptor.expiresAtMillis,
        )
        return TResult.Success.create(context, null)
    }

    override suspend fun putChunk(shareId: String, chunkIndex: Int, ciphertext: ByteArray): TResult<Data?> {
        if (failUploads || failChunkUploads || shareId !in shares) return refused()
        chunks[shareId to chunkIndex] = ciphertext
        return TResult.Success.create(context, null)
    }

    override suspend fun deleteShare(shareId: String): TResult<Data?> {
        revoked += shareId
        remove(shareId)
        return TResult.Success.create(context, null)
    }

    private fun live(shareId: String): Share? =
        shares[shareId]?.takeIf { it.expiresAtMillis == null || it.expiresAtMillis > nowEpochMs() }

    override suspend fun descriptor(shareId: String): ShareRead<ShareReader.Descriptor> {
        descriptorReads++
        if (unreachable) return ShareRead.Unreachable
        if (shareId in erroring) return ShareRead.Failed
        val share = live(shareId) ?: return ShareRead.Gone
        return ShareRead.Ok(ShareReader.Descriptor(share.sealedMeta, share.chunkCount))
    }

    override suspend fun chunk(shareId: String, chunkIndex: Int): ShareRead<ByteArray> {
        if (unreachable) return ShareRead.Unreachable
        live(shareId) ?: return ShareRead.Gone
        return chunks[shareId to chunkIndex]?.let { ShareRead.Ok(it) } ?: ShareRead.Gone
    }
}
