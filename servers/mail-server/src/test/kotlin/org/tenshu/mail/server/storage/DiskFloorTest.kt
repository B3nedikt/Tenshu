package org.tenshu.mail.server.storage

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.io.File
import java.util.Base64
import java.util.concurrent.CompletableFuture
import org.tenshu.mail.server.EdgeAuth
import org.tenshu.mail.server.MailServerConfig
import org.tenshu.mail.server.devConfig
import org.tenshu.mail.server.module
import org.tenshu.mail.server.routing.DISK_FLOOR_ERROR
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The server stops taking mail while it still has disk left to deliver and delete with (threat model T-ML-14). */
class DiskFloorTest {

    private val mib = 1024L * 1024
    private val inbox = "00112233445566778899aabbccddeeff"
    private val address = "fedcba98765432100123456789abcdef"
    private val edgeSecret = "edge-secret-for-tests"

    @Test
    fun theFreePagesCount_butNotDownToAnEmptyVolume_andABusyDatabaseKeepsTheLastFigure() {
        var volume = 200 * mib
        var reusable: Long? = 400 * mib
        var now = 0L
        val floor = DiskFloor(512 * mib, volumeBytes = { volume }, reusableBytes = { reusable }, refreshMs = 1, nowMs = { now++ })
        assertTrue(floor.hasRoom())
        reusable = null
        assertTrue(floor.hasRoom())
        volume = DiskFloor.WAL_RESERVE_BYTES
        reusable = 1_000 * mib
        assertFalse(floor.hasRoom(), "a write goes to the WAL first, and that grows on the volume")
        assertFailsWith<IllegalStateException> { floor.requireRoom() }
        volume = 200 * mib
        reusable = 0
        assertFalse(floor.hasRoom())
    }

    @Test
    fun theDatabaseSaysWhatADeleteFreed_andNothingWhileItIsBusy() {
        val dir = File.createTempFile("mail-disk-floor", "").also { it.delete(); it.mkdirs() }
        try {
            MailDatabase("jdbc:sqlite:${File(dir, "mail.db").absolutePath}").use { db ->
                fun run(sql: String) = db.withConnection { conn -> conn.createStatement().use { it.execute(sql) } }
                run("CREATE TABLE filler (bytes BLOB)")
                run("INSERT INTO filler VALUES (zeroblob(4194304))")
                val before = db.freePageBytesOrNull()!!
                run("DELETE FROM filler")
                assertTrue(db.freePageBytesOrNull()!! - before >= 4_000_000)
                db.withConnection {
                    assertEquals(null, CompletableFuture.supplyAsync(db::freePageBytesOrNull).get(), "another thread holds the connection")
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    /** ⚠ The queues must still empty, or nothing would ever lift the floor, and an address can still be claimed. */
    @Test
    fun underTheFloor_newMailIsRefused_andTheQueuesStillEmpty() = testApplication {
        var free = 1_000 * mib
        var now = 0L
        val floor = DiskFloor(512 * mib, volumeBytes = { free }, refreshMs = 1, nowMs = { now++ })
        val hash = EdgeAuth.sha256(edgeSecret.encodeToByteArray()).joinToString("") { "%02x".format(it) }
        application { module(devConfig().copy(edgeCredentialSha256Hex = hash), diskFloor = floor) }
        suspend fun stage(index: Int) = client.put("/inbox/$inbox/stage/$address/$index") {
            header(EdgeAuth.EDGE_HEADER, edgeSecret)
            setBody(ByteArray(64))
        }
        suspend fun json(path: String, body: String) = client.post(path) {
            header("X-Dev-Sender", "ana")
            header(EdgeAuth.EDGE_HEADER, edgeSecret)
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        val sealed = Base64.getEncoder().encodeToString(ByteArray(64))
        assertEquals(HttpStatusCode.NoContent, stage(0).status)
        assertEquals(HttpStatusCode.OK, json("/mail/$address", """{"sealedMessage":"$sealed"}""").status)
        assertEquals(HttpStatusCode.OK, client.get("/health").status)

        free = 10 * mib
        for (refused in listOf(stage(1), json("/mail/$address", """{"sealedMessage":"$sealed"}"""))) {
            assertEquals(HttpStatusCode.InsufficientStorage, refused.status)
            assertTrue(DISK_FLOOR_ERROR in refused.bodyAsText())
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, client.get("/health").status)
        assertEquals(HttpStatusCode.OK, json("/inbox/$inbox", """{"header":"$sealed","stageId":"$address","chunkCount":1}""").status)
        assertEquals(HttpStatusCode.OK, client.get("/mail/$address").status)
        assertEquals(HttpStatusCode.NoContent, json("/mail/$address/ack", """{"seqs":[1]}""").status)
        assertEquals(HttpStatusCode.NoContent, json("/inbox/$inbox/ack", """{"seqs":[1]}""").status)
        val key = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
        assertEquals(
            HttpStatusCode.NoContent,
            json("/registry", """{"address":"ana@tenshu.example","inboxId":"$inbox","keyId":"0011223344556677","publicKey":"$key"}""").status,
        )
    }

    /** ⚠ The sender decides how long a body takes, so the one look before it says nothing about the moment it is stored. */
    @Test
    fun roomThatEndsWhileABodyArrives_refusesIt() = testApplication {
        var looks = 0
        var now = 0L
        // Room at the first look of each request, none at its second.
        val floor = DiskFloor(512 * mib, volumeBytes = { if (looks++ % 2 == 0) 1_000 * mib else 0 }, refreshMs = 1, nowMs = { now++ })
        val hash = EdgeAuth.sha256(edgeSecret.encodeToByteArray()).joinToString("") { "%02x".format(it) }
        application { module(devConfig().copy(edgeCredentialSha256Hex = hash), diskFloor = floor) }
        val staged = client.put("/inbox/$inbox/stage/$address/0") {
            header(EdgeAuth.EDGE_HEADER, edgeSecret)
            setBody(ByteArray(64))
        }
        assertEquals(HttpStatusCode.InsufficientStorage, staged.status)
        val sent = client.post("/mail/$address") {
            header("X-Dev-Sender", "ana")
            contentType(ContentType.Application.Json)
            setBody("""{"sealedMessage":"${Base64.getEncoder().encodeToString(ByteArray(64))}"}""")
        }
        assertEquals(HttpStatusCode.InsufficientStorage, sent.status)
        assertEquals(4, looks)
    }

    @Test
    fun theFloorIsReadInMib_andATypingErrorIsRefused() {
        fun parsed(value: String?) = MailServerConfig.fromEnv { if (it == "MIN_FREE_DISK_MIB") value else if (it == "DEV_MODE") "true" else null }
        assertEquals(listOf(512, 512, 2, 0), listOf(null, "", " 2 ", "0").map { parsed(it).also(MailServerConfig::validate).minFreeDiskMib })
        for (bad in listOf("512MB", "-1", "0.5")) assertFailsWith<IllegalArgumentException>(bad) { parsed(bad).validate() }
    }
}
