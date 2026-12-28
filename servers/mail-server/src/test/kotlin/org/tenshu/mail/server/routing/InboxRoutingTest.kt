package org.tenshu.mail.server.routing

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.Base64
import kotlinx.serialization.json.Json
import org.tenshu.mail.server.EdgeAuth
import org.tenshu.mail.server.MailServerConfig
import org.tenshu.mail.server.devConfig
import org.tenshu.mail.server.inbox.MAX_INBOX_CHUNKS
import org.tenshu.mail.server.inbox.MAX_INBOX_CHUNK_BYTES
import org.tenshu.mail.server.inbox.MemoryInboxStore
import org.tenshu.mail.server.module
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** M1a's inbox routes (`mail-private-email-service.md` §3.10 *What the edge stores*). */
class InboxRoutingTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val inbox = "00112233445566778899aabbccddeeff"
    private val stage = "0123456789abcdef0123456789abcdef"
    private val edgeSecret = "edge-secret-for-tests"
    private val edgeHash = EdgeAuth.sha256(edgeSecret.encodeToByteArray()).joinToString("") { "%02x".format(it) }
    private val config = devConfig().copy(edgeCredentialSha256Hex = edgeHash)

    private suspend fun ApplicationTestBuilder.stage(index: Int, bytes: ByteArray, credential: String? = edgeSecret, stageId: String = stage): HttpResponse =
        client.put("/inbox/$inbox/stage/$stageId/$index") {
            credential?.let { header(EdgeAuth.EDGE_HEADER, it) }
            setBody(bytes)
        }

    private suspend fun ApplicationTestBuilder.commit(chunks: Int, header: String = "sealed-header", credential: String? = edgeSecret, stageId: String = stage): HttpResponse =
        client.post("/inbox/$inbox") {
            credential?.let { header(EdgeAuth.EDGE_HEADER, it) }
            contentType(ContentType.Application.Json)
            setBody("""{"header":"${Base64.getEncoder().encodeToString(header.encodeToByteArray())}","stageId":"$stageId","chunkCount":$chunks}""")
        }

    private suspend fun ApplicationTestBuilder.listed(after: Long = 0): ListInboxResponse =
        json.decodeFromString(client.get("/inbox/$inbox?after=$after").bodyAsText())

    @Test
    fun theEdgeAppendsAndADeviceReadsAndAcks() = testApplication {
        val store = MemoryInboxStore()
        application { module(config, inboxStore = store) }
        assertEquals(HttpStatusCode.NoContent, stage(0, "c0".encodeToByteArray()).status)
        assertEquals(HttpStatusCode.NoContent, stage(1, "c1".encodeToByteArray()).status)
        val committed = commit(2)
        assertEquals(HttpStatusCode.OK, committed.status)
        val seq = json.decodeFromString<CommitInboxResponse>(committed.bodyAsText()).seq

        // A device reads with no credential at all: the inbox id is the capability.
        val page = listed()
        assertEquals(listOf(seq), page.messages.map { it.seq })
        assertEquals(2, page.messages[0].chunkCount)
        assertContentEquals("sealed-header".encodeToByteArray(), Base64.getDecoder().decode(page.messages[0].header))
        assertContentEquals("c1".encodeToByteArray(), client.get("/inbox/$inbox/$seq/1").readRawBytes())
        assertEquals(HttpStatusCode.NotFound, client.get("/inbox/$inbox/$seq/2").status)

        val ack = client.post("/inbox/$inbox/ack") {
            contentType(ContentType.Application.Json)
            setBody("""{"seqs":[$seq]}""")
        }
        assertEquals(HttpStatusCode.NoContent, ack.status)
        assertEquals(emptyList(), listed().messages)
        assertEquals(HttpStatusCode.NotFound, client.get("/inbox/$inbox/$seq/0").status)
        assertEquals(0 to 0, store.counts(), "the ack deleted the header and its chunks")
    }

    @Test
    fun onlyTheEdgeMayAppend() = testApplication {
        application { module(config) }
        assertEquals(HttpStatusCode.Unauthorized, stage(0, "x".encodeToByteArray(), credential = null).status)
        assertEquals(HttpStatusCode.Unauthorized, stage(0, "x".encodeToByteArray(), credential = "guess").status)
        // A device's entitlement opens nothing here.
        val asDevice = client.put("/inbox/$inbox/stage/$stage/0") {
            header("X-Dev-Sender", "ana")
            setBody("x".encodeToByteArray())
        }
        assertEquals(HttpStatusCode.Unauthorized, asDevice.status)
        stage(0, "x".encodeToByteArray())
        assertEquals(HttpStatusCode.Unauthorized, commit(1, credential = null).status)
        assertEquals(emptyList(), listed().messages)
    }

    @Test
    fun aCommitWithAChunkMissingIs409AndQueuesNothing() = testApplication {
        application { module(config) }
        stage(0, "c0".encodeToByteArray())
        assertEquals(HttpStatusCode.Conflict, commit(2).status)
        assertEquals(emptyList(), listed().messages)
    }

    @Test
    fun anOversizedChunkIsRefused() = testApplication {
        application { module(config) }
        assertEquals(HttpStatusCode.PayloadTooLarge, stage(0, ByteArray(MAX_INBOX_CHUNK_BYTES + 1)).status)
        assertEquals(HttpStatusCode.NoContent, stage(0, ByteArray(MAX_INBOX_CHUNK_BYTES)).status)
    }

    @Test
    fun malformedIdsAreRefused() = testApplication {
        application { module(config) }
        assertEquals(HttpStatusCode.BadRequest, client.get("/inbox/not-an-inbox").status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/inbox/$inbox?after=-1").status)
        assertEquals(HttpStatusCode.BadRequest, stage(0, "x".encodeToByteArray(), stageId = "short").status)
        assertEquals(HttpStatusCode.BadRequest, stage(99, "x".encodeToByteArray()).status)
        assertEquals(HttpStatusCode.BadRequest, commit(0).status)
    }

    @Test
    fun anInboxNobodyWroteToListsEmpty() = testApplication {
        application { module(config) }
        val response = client.get("/inbox/ffeeddccbbaa99887766554433221100")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(emptyList(), json.decodeFromString<ListInboxResponse>(response.bodyAsText()).messages)
    }

    @Test
    fun anInboxOutOfBytesIs429_atTheSizeTheConfigNames() = testApplication {
        application { module(config.copy(maxInboxMib = 1)) }
        assertEquals(HttpStatusCode.NoContent, stage(0, ByteArray(1 shl 20)).status)
        assertEquals(HttpStatusCode.OK, commit(1).status)
        assertEquals(HttpStatusCode.TooManyRequests, stage(0, "b".encodeToByteArray(), stageId = "1123456789abcdef0123456789abcdef").status)
    }

    @Test
    fun theInboxSizeIsReadFromTheEnvironment_andOneNoMessageFitsInIsRefused() {
        fun parsed(value: String?) = MailServerConfig.fromEnv { if (it == "MAX_INBOX_MIB") value else if (it == "DEV_MODE") "true" else null }
        assertEquals(1L shl 30, parsed(null).inboxLimits.maxBytesPerInbox)
        assertEquals(2L shl 30, parsed("2048").also { it.validate() }.inboxLimits.maxBytesPerInbox)
        for (wrong in listOf("1GB", "0", "26")) assertFailsWith<IllegalArgumentException>(wrong) { parsed(wrong).validate() }
        val largest = MAX_INBOX_CHUNKS.toLong() * MAX_INBOX_CHUNK_BYTES
        assertTrue(parsed("${MailServerConfig.MIN_INBOX_MIB}").also { it.validate() }.inboxLimits.maxBytesPerInbox >= largest)
    }

    @Test
    fun theInboxCapIs429() = testApplication {
        application { module(config.copy(maxMessagesPerInbox = 1)) }
        stage(0, "a".encodeToByteArray())
        val next = "1123456789abcdef0123456789abcdef"
        // Staged while the inbox had room; the first commit fills it.
        assertEquals(HttpStatusCode.NoContent, stage(0, "b".encodeToByteArray(), stageId = next).status)
        assertEquals(HttpStatusCode.OK, commit(1).status)
        assertEquals(HttpStatusCode.TooManyRequests, commit(1, stageId = next).status)
        // A full inbox refuses the stage itself, so nothing is staged that could not be committed.
        assertEquals(HttpStatusCode.TooManyRequests, stage(0, "c".encodeToByteArray(), stageId = "2123456789abcdef0123456789abcdef").status)
    }
}
