package org.tenshu.sync.common

import org.tenshu.core.security.SyncCryptoManager

/**
 * The **recipient** half of the Mode-A share plane: the two anonymous reads of the relay's
 * `configureShareRouting` (`GET /share/{shareId}` and `GET /share/{shareId}/chunk/{index}`).
 * The sharer half is [ShareRelayClient].
 *
 * It carries no credential and no key: the relay serves opaque ciphertext to anyone who names a
 * `shareId`, and only the holder of `K_share` can open it. Use [fetchShare] to read a whole share;
 * it is the one copy of the open-and-verify logic outside the web viewer.
 *
 * ⚠ A descriptor read counts as one **open** against a share's `maxOpens`, so a caller that polls
 * must not use a capped share.
 */
interface ShareReader {

    suspend fun descriptor(shareId: String): ShareRead<Descriptor>

    suspend fun chunk(shareId: String, chunkIndex: Int): ShareRead<ByteArray>

    /** What the relay serves for a share: its sealed metadata and how many chunks it declares. */
    class Descriptor(val sealedMeta: ByteArray, val chunkCount: Int)
}

/** The outcome of one anonymous read. */
sealed interface ShareRead<out T> {
    class Ok<T>(val value: T) : ShareRead<T>

    /** The relay answered `410`: absent, revoked, expired or out of opens. It will not come back. */
    data object Gone : ShareRead<Nothing>

    /**
     * The relay answered, and not with this share: a server error, a rate limit, a reply that
     * does not parse. Worth trying again later, and says nothing about any other share.
     */
    data object Failed : ShareRead<Nothing>

    /** No answer at all: offline, or the relay is down. Every other read would fail the same way. */
    data object Unreachable : ShareRead<Nothing>
}

/** The outcome of reading a whole share with [fetchShare]. */
sealed interface FetchedShare {
    class Ok(val meta: ShareMeta, val bytes: ByteArray) : FetchedShare

    /** See [ShareRead.Gone]. */
    data object Gone : FetchedShare

    /** See [ShareRead.Failed]. */
    data object Failed : FetchedShare

    /** See [ShareRead.Unreachable]. */
    data object Unreachable : FetchedShare

    /**
     * The relay answered, and what it served does not open under this key, is not the share's
     * declared size, or is larger than the caller allows. ⚠ Permanent for this share and key:
     * the bytes are AEAD-bound to `(shareId, index, chunkCount)`, so a retry reads the same thing.
     */
    data object Corrupt : FetchedShare
}

/**
 * Read and open the share [shareId] under [kShare]: the sealed metadata, then every chunk in
 * order, each verified by its AEAD frame ([shareChunkAad]) and the total against the sealed size.
 *
 * @param maxBytes the most plaintext the caller will accept. ⚠⚠ Checked against the **sealed**
 *   size before the first chunk is fetched and against the running total after each one, so a
 *   share that lies about its size cannot make the caller hold more than this.
 * @param maxChunks the most chunks the caller will fetch; by default what [uploadShareBytes]
 *   writes for [maxBytes].
 *
 * ⚠⚠ **The chunk count is the sharer's word.** It is bound into the sealed metadata, but the
 * sharer sealed that, and the relay only refuses a negative one. So it is bounded here before
 * anything is sized or fetched by it: at most [maxChunks], and no more chunks than bytes. An empty
 * chunk is refused too, or a share could declare a small size and still cost one request per
 * chunk.
 *
 * ⚠ Never throws for a bad share, a wrong key or an unreachable relay: the answer is one of the
 * [FetchedShare] cases. It holds the whole plaintext in memory, so [maxBytes] is also the caller's
 * memory bound.
 */
suspend fun fetchShare(
    crypto: SyncCryptoManager,
    reader: ShareReader,
    shareId: String,
    kShare: ByteArray,
    maxBytes: Long,
    maxChunks: Int = shareChunkCountFor(maxBytes),
): FetchedShare {
    val descriptor = when (val read = reader.descriptor(shareId)) {
        is ShareRead.Ok -> read.value
        ShareRead.Gone -> return FetchedShare.Gone
        ShareRead.Failed -> return FetchedShare.Failed
        ShareRead.Unreachable -> return FetchedShare.Unreachable
    }
    if (descriptor.chunkCount < 0 || descriptor.chunkCount > maxChunks) return FetchedShare.Corrupt
    // Throwable, not Exception: on JS the crypto library rejects a bad key or blob with a plain
    // JavaScript `Error`, which is not a Kotlin Exception.
    val meta = try {
        openShareMeta(crypto, kShare, shareId, descriptor.chunkCount, descriptor.sealedMeta)
    } catch (e: Throwable) {
        return FetchedShare.Corrupt
    }
    if (meta.size > maxBytes || descriptor.chunkCount > meta.size) return FetchedShare.Corrupt

    // ⚠ Not pre-sized by the declared count.
    val parts = ArrayList<ByteArray>()
    var total = 0L
    for (index in 0 until descriptor.chunkCount) {
        val cipher = when (val read = reader.chunk(shareId, index)) {
            is ShareRead.Ok -> read.value
            ShareRead.Gone -> return FetchedShare.Gone
            ShareRead.Failed -> return FetchedShare.Failed
            ShareRead.Unreachable -> return FetchedShare.Unreachable
        }
        val plain = try {
            crypto.decryptWithAad(cipher, kShare, shareChunkAad(shareId, index, descriptor.chunkCount))
        } catch (e: Throwable) {
            return FetchedShare.Corrupt
        }
        total += plain.size
        if (plain.isEmpty() || total > meta.size) return FetchedShare.Corrupt
        parts += plain
    }
    if (total != meta.size) return FetchedShare.Corrupt

    val bytes = ByteArray(total.toInt())
    var offset = 0
    for (part in parts) {
        part.copyInto(bytes, offset)
        offset += part.size
    }
    return FetchedShare.Ok(meta, bytes)
}
