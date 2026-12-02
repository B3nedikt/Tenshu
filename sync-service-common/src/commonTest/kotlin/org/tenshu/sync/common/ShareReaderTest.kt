package org.tenshu.sync.common

import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.common.TestProxy
import org.tenshu.core.core.TContext
import org.tenshu.core.common.security.createDefaultSyncCryptoManager
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * [uploadShareBytes] and [fetchShare] against each other, with real cryptography: what one writes
 * the other reads, and everything a relay could do to a share in between is a named outcome.
 */
class ShareReaderTest {

    /** An in-memory relay: the sharer half writes what the reader half serves. */
    private class Relay(private val context: TContext) : ShareRelayClient, ShareReader {
        val descriptors = HashMap<String, ShareReader.Descriptor>()
        val chunks = HashMap<Pair<String, Int>, ByteArray>()
        var unreachable = false

        @OptIn(ExperimentalEncodingApi::class)
        override suspend fun createShare(descriptor: ShareRelayClient.ShareDescriptor): TResult<Data?> {
            val sealed = descriptor.sealedMetaBase64Url
            descriptors[descriptor.shareId] = ShareReader.Descriptor(
                Base64.UrlSafe.decode(sealed + "=".repeat((4 - sealed.length % 4) % 4)),
                descriptor.chunkCount,
            )
            return TResult.Success.create(context, null)
        }

        override suspend fun putChunk(shareId: String, chunkIndex: Int, ciphertext: ByteArray): TResult<Data?> {
            chunks[shareId to chunkIndex] = ciphertext
            return TResult.Success.create(context, null)
        }

        override suspend fun deleteShare(shareId: String): TResult<Data?> {
            descriptors.remove(shareId)
            return TResult.Success.create(context, null)
        }

        override suspend fun descriptor(shareId: String): ShareRead<ShareReader.Descriptor> = when {
            unreachable -> ShareRead.Unreachable
            else -> descriptors[shareId]?.let { ShareRead.Ok(it) } ?: ShareRead.Gone
        }

        var chunkReads = 0

        override suspend fun chunk(shareId: String, chunkIndex: Int): ShareRead<ByteArray> {
            chunkReads++
            return when {
                unreachable -> ShareRead.Unreachable
                else -> chunks[shareId to chunkIndex]?.let { ShareRead.Ok(it) } ?: ShareRead.Gone
            }
        }
    }

    private val crypto = createDefaultSyncCryptoManager()
    private val kShare = ByteArray(32) { (it * 5 + 3).toByte() }
    private val relay = Relay(TestProxy().tContext)

    private fun content(size: Int) = ByteArray(size) { (it * 31 + it / 7).toByte() }

    private suspend fun upload(shareId: String, bytes: ByteArray, name: String = "report.pdf") =
        uploadShareBytes(crypto, relay, shareId, kShare, ShareMeta(name, "application/pdf", bytes.size.toLong()), bytes, expiresAtMillis = 9_000L)

    private suspend fun fetch(shareId: String, key: ByteArray = kShare, maxBytes: Long = 64L * 1024 * 1024) =
        fetchShare(crypto, relay, shareId, key, maxBytes)

    @Test
    fun whatIsUploadedIsWhatIsFetched_acrossAChunkBoundary() = runTest {
        for (size in listOf(0, 1, SHARE_UPLOAD_CHUNK_BYTES, SHARE_UPLOAD_CHUNK_BYTES + 17)) {
            val bytes = content(size)
            assertNull(upload("s-$size", bytes), "upload of $size bytes failed")
            assertEquals(shareChunkCountFor(size.toLong()), relay.descriptors["s-$size"]!!.chunkCount)
            val fetched = assertIs<FetchedShare.Ok>(fetch("s-$size"), "$size bytes")
            assertContentEquals(bytes, fetched.bytes, "$size bytes")
            assertEquals("report.pdf", fetched.meta.fileName)
        }
    }

    @Test
    fun theRelayHoldsNoPlaintext() = runTest {
        val bytes = "a very recognisable sentence".encodeToByteArray()
        upload("s1", bytes, name = "recognisable-name.txt")
        val stored = relay.chunks.values.single().decodeToString() + relay.descriptors["s1"]!!.sealedMeta.decodeToString()
        assertEquals(false, stored.contains("recognisable"))
    }

    @Test
    fun anAbsentShareIsGone_andADownRelayIsUnreachable() = runTest {
        assertEquals(FetchedShare.Gone, fetch("never-created"))
        upload("s1", content(10))
        relay.chunks.clear()
        assertEquals(FetchedShare.Gone, fetch("s1"), "a share whose chunk is gone")
        relay.unreachable = true
        assertEquals(FetchedShare.Unreachable, fetch("s1"))
    }

    @Test
    fun aWrongKey_aTamperedChunk_orASwappedChunkIsCorrupt() = runTest {
        upload("s1", content(SHARE_UPLOAD_CHUNK_BYTES + 5))
        assertEquals(FetchedShare.Corrupt, fetch("s1", key = ByteArray(32) { 9 }))
        assertEquals(FetchedShare.Corrupt, fetch("s1", key = ByteArray(5)))

        val first = relay.chunks["s1" to 0]!!
        val second = relay.chunks["s1" to 1]!!
        relay.chunks["s1" to 0] = second
        relay.chunks["s1" to 1] = first
        assertEquals(FetchedShare.Corrupt, fetch("s1"), "chunks swapped")

        relay.chunks["s1" to 0] = first.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
        relay.chunks["s1" to 1] = second
        assertEquals(FetchedShare.Corrupt, fetch("s1"), "a chunk tampered with")
    }

    /** ⚠⚠ The size is checked against the sealed metadata before any chunk is fetched. */
    @Test
    fun aShareLargerThanTheCallerAllowsIsRefused_beforeAnyChunkIsRead() = runTest {
        upload("s1", content(1_000))
        val reads = relay.chunkReads
        assertEquals(FetchedShare.Corrupt, fetch("s1", maxBytes = 999))
        assertEquals(reads, relay.chunkReads)
    }

    /**
     * ⚠⚠ The chunk count is the sharer's word, and the relay only refuses a negative one. A share
     * declaring billions of chunks must be refused before anything is sized or fetched by that
     * count — it used to be an out-of-memory error on every sync.
     */
    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun aShareDeclaringMoreChunksThanItsSizeAllowsIsRefused_beforeAnyChunkIsRead() = runTest {
        suspend fun declare(shareId: String, chunkCount: Int, size: Long) = relay.createShare(
            ShareRelayClient.ShareDescriptor(
                shareId = shareId,
                sealedMetaBase64Url = Base64.UrlSafe.encode(
                    sealShareMeta(crypto, kShare, shareId, chunkCount, ShareMeta("a.bin", "", size))
                ).trimEnd('='),
                chunkCount = chunkCount,
                chunkHashesBase64Url = emptyList(),
                expiresAtMillis = null,
                maxOpens = null,
            )
        )
        declare("huge", chunkCount = Int.MAX_VALUE, size = 1)
        declare("more-chunks-than-bytes", chunkCount = 3, size = 2)
        declare("over-the-callers-limit", chunkCount = 5, size = 5L * SHARE_UPLOAD_CHUNK_BYTES)

        assertEquals(FetchedShare.Corrupt, fetch("huge"))
        assertEquals(FetchedShare.Corrupt, fetch("more-chunks-than-bytes"))
        assertEquals(FetchedShare.Corrupt, fetch("over-the-callers-limit", maxBytes = 2L * SHARE_UPLOAD_CHUNK_BYTES))
        assertEquals(0, relay.chunkReads, "a chunk was fetched for a share that was refused")
    }

    /** A share cannot declare a small size and still cost one request per chunk. */
    @Test
    fun anEmptyChunkIsRefused() = runTest {
        upload("s1", content(10))
        relay.chunks["s1" to 0] = crypto.encryptWithAad(ByteArray(0), kShare, shareChunkAad("s1", 0, 1))
        assertEquals(FetchedShare.Corrupt, fetch("s1"))
    }

    /** A chunk from another share of the same key does not open here: the AAD binds the share id. */
    @Test
    fun aChunkFromAnotherShareDoesNotOpen() = runTest {
        upload("s1", content(100))
        upload("s2", content(100))
        relay.chunks["s1" to 0] = relay.chunks["s2" to 0]!!
        assertEquals(FetchedShare.Corrupt, fetch("s1"))
    }
}
