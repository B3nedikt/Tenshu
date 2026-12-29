package org.tenshu.mail.server.routing

import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.io.File
import java.util.Base64
import kotlinx.serialization.json.Json
import org.tenshu.mail.server.EdgeAuth
import org.tenshu.mail.server.devConfig
import org.tenshu.mail.server.inbox.AddressRegistry
import org.tenshu.mail.server.inbox.InboxStore
import org.tenshu.mail.server.inbox.MemoryAddressRegistry
import org.tenshu.mail.server.inbox.MemoryInboxStore
import org.tenshu.mail.server.module
import org.tenshu.mail.server.storage.MailDatabase
import org.tenshu.mail.server.storage.SqliteAddressRegistry
import org.tenshu.mail.server.storage.SqliteInboxStore
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * M1b-2's batch commit, `POST /inbox/batch` (`mail-private-email-service.md` §3.10 *M1b-2 as
 * built*): every recipient's header in one transaction, or none, and only while the registry still
 * routes every address where the edge sealed it. Each case runs against the memory backends and
 * against SQLite, where the registry and the queue share one database.
 */
class InboxBatchRoutingTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val ana = "00112233445566778899aabbccddeeff"
    private val bob = "ffeeddccbbaa99887766554433221100"
    private val anaKey = "0011223344556677"
    private val bobKey = "8899aabbccddeeff"
    private val stageA = "0123456789abcdef0123456789abcdef"
    private val stageB = "fedcba9876543210fedcba9876543210"
    private val edgeSecret = "edge-secret-for-tests"
    private val edgeHash = EdgeAuth.sha256(edgeSecret.encodeToByteArray()).joinToString("") { "%02x".format(it) }
    private val config = devConfig().copy(edgeCredentialSha256Hex = edgeHash, maxMessagesPerInbox = 2)
    private val dbFile = File.createTempFile("mail-batch-test", ".db")

    @AfterTest
    fun teardown() {
        listOf("", "-wal", "-shm").forEach { File(dbFile.absolutePath + it).delete() }
    }

    private class Backend(val name: String, val registry: AddressRegistry, val store: InboxStore)

    private fun backends(): List<Backend> {
        val db = MailDatabase("jdbc:sqlite:${dbFile.absolutePath}")
        return listOf(
            Backend("memory", MemoryAddressRegistry(), MemoryInboxStore()),
            Backend("sqlite", SqliteAddressRegistry(db), SqliteInboxStore(db)),
        )
    }

    private fun AddressRegistry.seed() {
        register("ana@tenshu.example", "account-ana", AddressRegistry.Entry(ana, anaKey, ByteArray(32) { 1 }), 1L)
        register("bob@tenshu.example", "account-bob", AddressRegistry.Entry(bob, bobKey, ByteArray(32) { 2 }), 1L)
    }

    private suspend fun ApplicationTestBuilder.stage(inbox: String, stageId: String, index: Int) =
        client.put("/inbox/$inbox/stage/$stageId/$index") {
            header(EdgeAuth.EDGE_HEADER, edgeSecret)
            setBody("chunk-$inbox-$index".encodeToByteArray())
        }.also { assertEquals(HttpStatusCode.NoContent, it.status) }

    private fun item(address: String, inbox: String, key: String, stageId: String, chunks: Int = 1, header: String = "sealed-$address") =
        """{"address":"$address","inboxId":"$inbox","keyId":"$key","stageId":"$stageId","header":"${Base64.getEncoder().encodeToString(header.encodeToByteArray())}","chunkCount":$chunks}"""

    private suspend fun ApplicationTestBuilder.batch(vararg items: String, credential: String? = edgeSecret): HttpResponse =
        client.post("/inbox/batch") {
            credential?.let { header(EdgeAuth.EDGE_HEADER, it) }
            contentType(ContentType.Application.Json)
            setBody("""{"items":[${items.joinToString(",")}]}""")
        }

    private suspend fun ApplicationTestBuilder.queued(inbox: String): Int =
        json.decodeFromString<ListInboxResponse>(client.get("/inbox/$inbox").bodyAsText()).messages.size

    @Test
    fun aBatchCommitsEveryRecipient_andAnswersTheirSeqs() {
        for (b in backends()) testApplication {
            b.registry.seed()
            application { module(config, addressRegistry = b.registry, inboxStore = b.store) }
            stage(ana, stageA, 0)
            stage(ana, stageA, 1)
            stage(bob, stageB, 0)
            // The address as the edge saw it is canonicalised here too.
            val response = batch(item("A.na+news@tenshu.example", ana, anaKey, stageA, chunks = 2), item("bob@tenshu.example", bob, bobKey, stageB))
            assertEquals(HttpStatusCode.OK, response.status, b.name)
            assertEquals(2, json.decodeFromString<CommitBatchResponse>(response.bodyAsText()).seqs.size, b.name)
            assertEquals(1, queued(ana), b.name)
            assertEquals(1, queued(bob), b.name)
        }
    }

    @Test
    fun aBatchIsAllOrNothing_forEachRefusal() {
        for (b in backends()) testApplication {
            b.registry.seed()
            application { module(config, addressRegistry = b.registry, inboxStore = b.store) }
            stage(ana, stageA, 0)
            stage(bob, stageB, 0)

            // A chunk missing for one item.
            val missing = batch(item("ana@tenshu.example", ana, anaKey, stageA), item("bob@tenshu.example", bob, bobKey, stageB, chunks = 2))
            assertEquals(HttpStatusCode.Conflict, missing.status, b.name)
            assertEquals(BATCH_CHUNKS_MISSING, json.decodeFromString<Map<String, String>>(missing.bodyAsText())["error"])
            assertEquals(0 to 0, b.store.counts(), "a refused batch drops every item's stage, the complete ones too: ${b.name}")
            stage(ana, stageA, 0)
            stage(bob, stageB, 0)

            // The edge sealed to a key the registry no longer names.
            val rotated = batch(item("ana@tenshu.example", ana, anaKey, stageA), item("bob@tenshu.example", bob, "0000000000000000", stageB))
            assertEquals(HttpStatusCode.Conflict, rotated.status, b.name)
            assertEquals(BATCH_REGISTRY_CHANGED, json.decodeFromString<Map<String, String>>(rotated.bodyAsText())["error"])
            assertEquals(0 to 0, b.store.counts(), b.name)
            stage(ana, stageA, 0)
            stage(bob, stageB, 0)

            // An address released since the edge looked it up.
            b.registry.release("bob@tenshu.example", "account-bob", nowMs = 0)
            val released = batch(item("ana@tenshu.example", ana, anaKey, stageA), item("bob@tenshu.example", bob, bobKey, stageB))
            assertEquals(HttpStatusCode.Conflict, released.status, b.name)
            assertEquals(BATCH_REGISTRY_CHANGED, json.decodeFromString<Map<String, String>>(released.bodyAsText())["error"])

            assertEquals(0, queued(ana), "nothing reached ana either: ${b.name}")
            assertEquals(0, queued(bob), b.name)
        }
    }

    @Test
    fun aFullInbox_is429_countingTheBatchsOwnItems() {
        for (b in backends()) testApplication {
            b.registry.seed()
            // Two addresses on one inbox, as abuse@ and postmaster@ share the operator's.
            b.registry.register("postmaster@tenshu.example", "operator", AddressRegistry.Entry(ana, anaKey, ByteArray(32) { 1 }), 1L)
            application { module(config, addressRegistry = b.registry, inboxStore = b.store) }
            stage(ana, "11111111111111111111111111111111", 0)
            assertEquals(HttpStatusCode.OK, batch(item("ana@tenshu.example", ana, anaKey, "11111111111111111111111111111111")).status, b.name)
            stage(ana, stageA, 0)
            stage(ana, stageB, 0)
            // One queued, two more would be three, past the cap of two.
            val full = batch(item("ana@tenshu.example", ana, anaKey, stageA), item("postmaster@tenshu.example", ana, anaKey, stageB))
            assertEquals(HttpStatusCode.TooManyRequests, full.status, b.name)
            assertEquals("""{"error":"inbox_full","inboxId":"$ana"}""", full.bodyAsText(), "the edge charges that inbox alone: ${b.name}")
            assertEquals(1, queued(ana), b.name)
            assertEquals(1 to 1, b.store.counts(), "only the queued message's chunk stays: ${b.name}")
        }
    }

    @Test
    fun theEdgeDropsAStage_andOnlyTheEdge() {
        for (b in backends()) testApplication {
            b.registry.seed()
            application { module(config, addressRegistry = b.registry, inboxStore = b.store) }
            stage(ana, stageA, 0)
            stage(ana, stageA, 1)
            assertEquals(HttpStatusCode.Unauthorized, client.delete("/inbox/$ana/stage/$stageA").status, b.name)
            assertEquals(HttpStatusCode.BadRequest, client.delete("/inbox/$ana/stage/nothex") { header(EdgeAuth.EDGE_HEADER, edgeSecret) }.status, b.name)
            assertEquals(0 to 2, b.store.counts(), b.name)
            repeat(2) {
                assertEquals(HttpStatusCode.NoContent, client.delete("/inbox/$ana/stage/$stageA") { header(EdgeAuth.EDGE_HEADER, edgeSecret) }.status, b.name)
            }
            assertEquals(0 to 0, b.store.counts(), b.name)
        }
    }

    @Test
    fun onlyTheEdge_andOnlyAWellFormedBatch() {
        for (b in backends()) testApplication {
            b.registry.seed()
            application { module(config, addressRegistry = b.registry, inboxStore = b.store) }
            stage(ana, stageA, 0)
            assertEquals(HttpStatusCode.Unauthorized, batch(item("ana@tenshu.example", ana, anaKey, stageA), credential = null).status)
            assertEquals(HttpStatusCode.Unauthorized, batch(item("ana@tenshu.example", ana, anaKey, stageA), credential = "wrong").status)
            assertEquals(HttpStatusCode.BadRequest, batch().status, "an empty batch")
            assertEquals(HttpStatusCode.BadRequest, batch(item("not an address", ana, anaKey, stageA)).status)
            assertEquals(HttpStatusCode.BadRequest, batch(item("ana@tenshu.example", "nothex", anaKey, stageA)).status)
            assertEquals(HttpStatusCode.BadRequest, batch(item("ana@tenshu.example", ana, anaKey, stageA, chunks = 0)).status)
            assertEquals(HttpStatusCode.BadRequest, batch(item("ana@tenshu.example", ana, anaKey, stageA), item("ana@tenshu.example", ana, anaKey, stageA)).status, "one stage twice")
            val tooMany = (0..MAX_BATCH_ITEMS).map { item("ana@tenshu.example", ana, anaKey, "%032x".format(it)) }.toTypedArray()
            assertEquals(HttpStatusCode.BadRequest, batch(*tooMany).status)
            assertEquals(0, queued(ana))
        }
    }
}
