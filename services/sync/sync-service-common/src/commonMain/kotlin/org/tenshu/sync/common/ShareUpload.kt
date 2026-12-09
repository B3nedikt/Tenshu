package org.tenshu.sync.common

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import org.tenshu.core.TResult
import org.tenshu.core.security.SyncCryptoManager

/** The plaintext window one share chunk holds; under the relay's 8 MiB chunk cap once sealed. */
const val SHARE_UPLOAD_CHUNK_BYTES: Int = 2 * 1024 * 1024

/** How many chunks [uploadShareBytes] writes for [size] bytes. */
fun shareChunkCountFor(size: Long): Int =
    if (size <= 0L) 0 else ((size + SHARE_UPLOAD_CHUNK_BYTES - 1) / SHARE_UPLOAD_CHUNK_BYTES).toInt()

/**
 * Create the share [shareId] and upload [bytes] to it, sealed under [kShare]: the descriptor with
 * its sealed [meta] first, then each chunk AEAD-bound by [shareChunkAad]. The whole-buffer sibling
 * of Drive's streaming share upload, for content already in memory; [fetchShare] reads it back.
 *
 * @return `null` when every chunk is stored, else the relay's failure. ⚠ On a failure the share
 *   may exist with some of its chunks; the caller revokes it or lets it expire.
 */
@OptIn(ExperimentalEncodingApi::class)
suspend fun uploadShareBytes(
    crypto: SyncCryptoManager,
    relay: ShareRelayClient,
    shareId: String,
    kShare: ByteArray,
    meta: ShareMeta,
    bytes: ByteArray,
    expiresAtMillis: Long?,
): TResult.Failure<*>? {
    require(meta.size == bytes.size.toLong()) { "the sealed size must be the size uploaded" }
    val chunkCount = shareChunkCountFor(meta.size)
    val created = relay.createShare(
        ShareRelayClient.ShareDescriptor(
            shareId = shareId,
            sealedMetaBase64Url = Base64.UrlSafe.encode(sealShareMeta(crypto, kShare, shareId, chunkCount, meta)).trimEnd('='),
            chunkCount = chunkCount,
            chunkHashesBase64Url = emptyList(),
            expiresAtMillis = expiresAtMillis,
            maxOpens = null,
        )
    )
    if (created is TResult.Failure<*>) return created
    for (index in 0 until chunkCount) {
        val from = index * SHARE_UPLOAD_CHUNK_BYTES
        val plain = bytes.copyOfRange(from, minOf(from + SHARE_UPLOAD_CHUNK_BYTES, bytes.size))
        val put = relay.putChunk(shareId, index, crypto.encryptWithAad(plain, kShare, shareChunkAad(shareId, index, chunkCount)))
        if (put is TResult.Failure<*>) return put
    }
    return null
}
