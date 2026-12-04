package org.tenshu.sync.relay

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.tenshu.core.common.security.JwtClaims
import org.tenshu.core.common.security.encodeJwt
import org.tenshu.core.security.stubEd25519Signature
import org.tenshu.sync.common.RelationSliceSnapshot
import org.tenshu.sync.common.keyScopedManifestPreimage
import org.tenshu.sync.common.keyScopedManifestRefOf
import org.tenshu.sync.common.manifestKeyTag
import org.tenshu.sync.common.manifestRefOf
import org.tenshu.sync.relay.auth.KnownDevicesStore
import org.tenshu.sync.relay.mailbox.ContentBlobRegistry
import org.tenshu.sync.relay.mailbox.ContentBlobRegistry.PutResult
import org.tenshu.sync.relay.mailbox.ContentBlobStore
import org.tenshu.sync.relay.storage.FileBlobStore
import org.tenshu.sync.relay.storage.RelayDatabase
import org.tenshu.sync.relay.storage.SqliteContentBlobStore
import java.io.File
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A stored chunk cannot be replaced by other bytes (T-R-09), while a manifest or slice, whose ref is
 * not a hash of its body, can still be re-sealed. Every case runs over both real stores.
 */
class ContentChunkImmutabilityTest {

    private val cleanup = mutableListOf<() -> Unit>()

    @AfterTest
    fun teardown() = cleanup.forEach { it() }

    private val deviceKey = "immutability-device-key".encodeToByteArray()

    private fun stores(): List<ContentBlobRegistry> = listOf(ContentBlobStore(), sqlite())

    private fun sqlite(): ContentBlobRegistry {
        val dbFile = File.createTempFile("relay-immutable-test", ".db")
        val blobDir = File.createTempFile("relay-immutable-blobs", "").also { it.delete(); it.mkdirs() }
        val db = RelayDatabase("jdbc:sqlite:${dbFile.absolutePath}")
        cleanup += {
            db.close()
            listOf("", "-wal", "-shm").forEach { File("${dbFile.absolutePath}$it").delete() }
            blobDir.deleteRecursively()
        }
        return SqliteContentBlobStore(db, FileBlobStore(blobDir))
    }

    private fun sha256Hex(bytes: ByteArray) =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun chunkRef(body: ByteArray) = "blob-" + sha256Hex(body)

    private fun manifestRef(contentId: String) = manifestRefOf(contentId)

    private fun body(seed: Int, size: Int = 96) = ByteArray(size) { i -> (i * 31 + seed).toByte() }

    private fun withRelay(block: suspend ApplicationTestBuilder.(ContentBlobRegistry) -> Unit) {
        for (store in stores()) {
            testApplication {
                application {
                    testModule(
                        config = RelayConfig(devMode = false, bindHost = "127.0.0.1", port = 8080),
                        knownDevices = KnownDevicesStore().apply { register("alice", "d1", deviceKey) },
                        contentBlobStore = store,
                    )
                }
                block(store)
            }
        }
    }

    private fun token(): String {
        val nowSec = System.currentTimeMillis() / 1000
        return encodeJwt(JwtClaims("alice", "d1", nowSec - 5, nowSec + 60)) { msg ->
            stubEd25519Signature(deviceKey, msg)
        }
    }

    private suspend fun ApplicationTestBuilder.putBlob(ref: String, bytes: ByteArray): HttpResponse =
        client.put("/sync/content/$ref") {
            contentType(ContentType.Application.OctetStream)
            header("Authorization", "Bearer ${token()}")
            setBody(bytes)
        }

    private suspend fun ApplicationTestBuilder.served(ref: String): ByteArray =
        client.get("/sync/content/$ref") { header("Authorization", "Bearer ${token()}") }.bodyAsBytes()

    @Test
    fun case1_aBodyThatHashesToItsRefLands_andARetryIsIdempotent() = withRelay {
        val chunk = body(1)
        val ref = chunkRef(chunk)

        assertEquals(HttpStatusCode.NoContent, putBlob(ref, chunk).status)
        assertEquals(HttpStatusCode.NoContent, putBlob(ref, chunk).status, "a retry of a real chunk")
        assertContentEquals(chunk, served(ref))
    }

    @Test
    fun case1_aCorrectUploadRepairsATruncatedBlob() = withRelay { store ->
        val chunk = body(2)
        val ref = chunkRef(chunk)
        store.put("alice", ref, chunk.copyOf(50))

        assertEquals(HttpStatusCode.NoContent, putBlob(ref, chunk).status)

        assertContentEquals(chunk, served(ref))
        assertEquals(chunk.size.toLong(), store.storedLength("alice", ref))
    }

    @Test
    fun case2_aBodyUnderAnUnusedRefLands_itMayBeAManifest() = withRelay {
        val ref = manifestRef("content-new")
        val manifest = body(3)

        assertEquals(HttpStatusCode.NoContent, putBlob(ref, manifest).status)
        assertContentEquals(manifest, served(ref))
    }

    @Test
    fun case3_aStoredChunkIsNotReplaced_andTheRefusalSaysNothingAboutIt() = withRelay { store ->
        val chunk = body(4)
        val ref = chunkRef(chunk)
        // A stamp the route's real clock can never produce, so any refresh shows.
        store.put("alice", ref, chunk, nowMs = 1_000L)

        val refused = putBlob(ref, body(5, size = 64))

        assertEquals(HttpStatusCode.Conflict, refused.status)
        assertEquals("""{"error":"content_immutable"}""", refused.bodyAsText())
        assertEquals(1_000L, store.lastReferencedAt("alice", listOf(ref)).getValue(ref), "no liveness refresh")
        assertEquals(chunk.size.toLong(), store.storedLength("alice", ref))
        assertContentEquals(chunk, served(ref))
    }

    @Test
    fun case3_theQuotaPathRefusesToo_evenForABodyThatWouldNotFit() {
        for (store in stores()) {
            val chunk = body(6)
            val ref = chunkRef(chunk)
            store.put("alice", ref, chunk)

            val result = store.putWithinQuota(
                "alice", ref, body(7, size = 200), quotaBytes = 100, mayReplace = { false },
            )

            assertEquals(PutResult.REFUSED_IMMUTABLE, result)
            assertContentEquals(chunk, store.get("alice", ref))
        }
    }

    @Test
    fun case4_aRealManifestIsResealedInPlace() = withRelay {
        val ref = manifestRef("content-1")
        val first = body(8)
        val resealed = body(9)

        assertEquals(HttpStatusCode.NoContent, putBlob(ref, first).status)
        assertEquals(HttpStatusCode.NoContent, putBlob(ref, resealed).status)

        assertContentEquals(resealed, served(ref))
    }

    /**
     * ⚠⚠ A derived ref's preimage is public: `manifest:<contentId>` hashes to the manifest's ref. If
     * those bytes counted as a chunk, one upload would freeze the address and refuse every real
     * manifest from then on, with no way to repair it.
     */
    @Test
    fun aManifestRefPreimageDoesNotFreezeTheManifest() = withRelay {
        val contentId = "c".repeat(64)
        val ref = manifestRefOf(contentId)
        val manifest = body(13)
        assertEquals(HttpStatusCode.NoContent, putBlob(ref, manifest).status)

        assertEquals(HttpStatusCode.NoContent, putBlob(ref, "manifest:$contentId".encodeToByteArray()).status)
        assertEquals(HttpStatusCode.NoContent, putBlob(ref, manifest).status, "the real manifest repairs it")

        assertContentEquals(manifest, served(ref))
    }

    /**
     * ⚠⚠ The same for a re-sealed copy of a shared realm's manifest (`shared-realm-lifecycle.md` §5.6): only a key
     * holder can compute its preimage, but one who could write would otherwise freeze the copy against the owner.
     */
    @Test
    fun aKeyScopedManifestRefPreimageDoesNotFreezeTheCopy() = withRelay {
        val contentId = "c".repeat(64)
        val tag = manifestKeyTag(ByteArray(32) { it.toByte() })
        val ref = keyScopedManifestRefOf(contentId, tag)
        val copy = body(15)
        assertEquals(HttpStatusCode.NoContent, putBlob(ref, copy).status)

        assertEquals(HttpStatusCode.NoContent, putBlob(ref, keyScopedManifestPreimage(contentId, tag)).status)
        assertEquals(HttpStatusCode.NoContent, putBlob(ref, copy).status, "the real copy repairs it")

        assertContentEquals(copy, served(ref))
    }

    @Test
    fun aSliceRefPreimageDoesNotFreezeTheSlice() = withRelay {
        val (realm, relation, key) = Triple("r".repeat(32), "relation", "slice-key")
        val ref = RelationSliceSnapshot.ref(realm, relation, key)
        val sealed = body(14)
        assertEquals(HttpStatusCode.NoContent, putBlob(ref, sealed).status)

        assertEquals(
            HttpStatusCode.NoContent,
            putBlob(ref, "snapshot:$realm:$relation:$key".encodeToByteArray()).status,
        )
        assertEquals(HttpStatusCode.NoContent, putBlob(ref, sealed).status, "the real slice repairs it")

        assertContentEquals(sealed, served(ref))
    }

    /**
     * ⚠⚠ Without the guard inside the store's lock, a wrong body can see an empty ref, lose to the real
     * chunk, and then overwrite it. The writer below must stay blocked for as long as the guard runs.
     */
    @Test
    fun theGuardAndTheWriteAreOneCriticalSection() {
        for (store in stores()) {
            val ref = manifestRef("raced")
            store.put("alice", ref, body(10))
            val writerDone = CountDownLatch(1)
            var writer: Thread? = null

            val result = store.put("alice", ref, body(11), mayReplace = {
                writer = thread {
                    store.put("alice", ref, body(12))
                    writerDone.countDown()
                }
                assertFalse(writerDone.await(200, TimeUnit.MILLISECONDS), "a write ran inside the guard")
                true
            })

            assertEquals(PutResult.STORED, result)
            assertTrue(writerDone.await(5, TimeUnit.SECONDS))
            writer?.join()
            assertContentEquals(body(12), store.get("alice", ref), "the blocked writer lands after")
        }
    }
}
