package org.tenshu.sync.relay.storage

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
import java.util.concurrent.CompletableFuture
import org.tenshu.sync.relay.RelayConfig
import org.tenshu.sync.relay.routing.DISK_FLOOR_ERROR
import org.tenshu.sync.relay.testModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The relay stops taking log entries while it still has disk left to delete with (threat model T-R-16): a full
 * volume fails every write for every realm, deletions and erasures included.
 */
class DiskFloorTest {

    @Test
    fun roomIsAskedAtMostOncePerInterval_andComesBack() {
        var now = 100L
        var usable = 101L
        var asked = 0
        val floor = DiskFloor(floorBytes = 100, volumeBytes = { asked++; usable }, refreshMs = 10, nowMs = { now })
        assertTrue(floor.hasRoom())
        usable = 100
        assertTrue(floor.hasRoom(), "not asked again yet")
        assertEquals(1, asked)

        now = 110
        assertFalse(floor.hasRoom())
        assertFailsWith<IllegalStateException> { floor.requireRoom() }
        assertEquals(2, asked)

        usable = 101
        now = 50
        assertTrue(floor.hasRoom(), "a clock set back does not keep the old answer")
        floor.requireRoom()
    }

    /** ⚠⚠ SQLite keeps what a delete frees, so the volume alone would stay under the floor for good. */
    @Test
    fun whatTheDatabaseCanReuse_counts_butNotDownToAnEmptyVolume() {
        val mib = 1024L * 1024
        var volume = 200 * mib
        var reusable: Long? = 400 * mib
        var now = 0L
        val floor = DiskFloor(512 * mib, volumeBytes = { volume }, reusableBytes = { reusable }, refreshMs = 1, nowMs = { now++ })
        assertTrue(floor.hasRoom())
        reusable = null
        assertTrue(floor.hasRoom(), "busy: the last figure stands")
        volume = DiskFloor.WAL_RESERVE_BYTES
        reusable = 1_000 * mib
        assertFalse(floor.hasRoom(), "a write goes to the WAL first, and that grows on the volume")
        volume = 200 * mib
        reusable = 0
        assertFalse(floor.hasRoom())
    }

    @Test
    fun rowsForSomethingNew_areTakenDownToHalfTheFloor() {
        var volume = 600L
        var now = 0L
        val floor = DiskFloor(1_000, volumeBytes = { volume }, refreshMs = 1, nowMs = { now++ })
        assertFalse(floor.hasRoom())
        assertTrue(floor.hasRoomForNewRows())
        volume = 500
        assertFalse(floor.hasRoomForNewRows())
        volume = 1_001
        assertTrue(floor.hasRoomForNewRows() && floor.hasRoom())
    }

    private fun inTempDir(block: (File) -> Unit) {
        val dir = File.createTempFile("relay-disk-floor", "").also { it.delete(); it.mkdirs() }
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun RelayDatabase.run(sql: String) = withConnection { conn -> conn.createStatement().use { it.execute(sql) } }

    @Test
    fun theDatabaseSaysWhatADeleteFreed_andNothingWhileItIsBusy() = inTempDir { dir ->
        RelayDatabase("jdbc:sqlite:${File(dir, "relay.db").absolutePath}").use { db ->
            db.run("CREATE TABLE filler (bytes BLOB)")
            db.run("INSERT INTO filler VALUES (zeroblob(4194304))")
            val before = db.freePageBytesOrNull()!!
            db.run("DELETE FROM filler")
            assertTrue(db.freePageBytesOrNull()!! - before >= 4_000_000)
            db.withConnection {
                assertEquals(null, CompletableFuture.supplyAsync(db::freePageBytesOrNull).get(), "another thread holds the connection")
            }
        }
    }

    /**
     * ⚠⚠ A `sqlite3` by hand is another process. If this one has let go of SQLite's lock on the file, by closing any
     * descriptor of it, that one takes itself for the last one out: it deletes the WAL, and the relay goes
     * on writing into a file that no longer has a name.
     *
     * ⚠ The lock itself is asked for, and not whether a row got lost: a `sqlite3` of 3.53 no longer deletes the WAL then,
     * one of 3.50 does, and the relay's Ubuntu 22.04 has an older one still.
     */
    @Test
    fun askingForRoom_neverLetsGoOfTheDatabase() = inTempDir { dir ->
        val file = File(dir, "relay.db")
        val url = "jdbc:sqlite:${file.absolutePath}"
        RelayDatabase(url).use { db ->
            db.run("CREATE TABLE kept (n INTEGER)")
            assertEquals("held", lockAnotherProcessSees(file))
            testApplication {
                application {
                    testModule(RelayConfig(devMode = true, bindHost = "127.0.0.1", port = 8080, databaseUrl = url, minFreeDiskBytes = 1), relayDatabase = db)
                }
                assertEquals(HttpStatusCode.OK, client.get("/health").status)
                assertEquals(HttpStatusCode.NoContent, client.push("/sync/push/probe").status)
            }
            assertEquals("held", lockAnotherProcessSees(file))
        }
    }

    private fun lockAnotherProcessSees(database: File): String {
        val classes = listOf(OtherProcess::class.java, Unit::class.java).map { File(it.protectionDomain.codeSource.location.toURI()).path }
        val process = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").path, "-cp", classes.joinToString(File.pathSeparator),
            OtherProcess::class.java.name, database.absolutePath,
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        return process.inputStream.bufferedReader().readText().trim().also { assertEquals(0, process.waitFor()) }
    }

    /** Tries for the exclusive lock the last connection to a database takes before it deletes the WAL. */
    object OtherProcess {
        /** `SHARED_FIRST` and `SHARED_SIZE` of SQLite's file format: every open WAL connection holds a read lock there. */
        private const val SHARED_FIRST = 0x40000002L
        private const val SHARED_SIZE = 510L

        @JvmStatic
        fun main(args: Array<String>) {
            java.io.RandomAccessFile(args.single(), "rw").use { file ->
                println(if (file.channel.tryLock(SHARED_FIRST, SHARED_SIZE, false) == null) "held" else "free")
            }
        }
    }

    private fun relay(minFree: Long, check: suspend io.ktor.server.testing.ApplicationTestBuilder.() -> Unit) = inTempDir { dir ->
        testApplication {
            application {
                testModule(
                    config = RelayConfig(
                        devMode = true, bindHost = "127.0.0.1", port = 8080,
                        databaseUrl = "jdbc:sqlite:${File(dir, "relay.db").absolutePath}", minFreeDiskBytes = minFree,
                    ),
                )
            }
            check()
        }
    }

    private suspend fun io.ktor.client.HttpClient.push(path: String) = post(path) {
        header("X-Dev-Owner", "alice")
        contentType(ContentType.Application.OctetStream)
        setBody(ByteArray(8))
    }

    @Test
    fun underTheFloor_pushesAreRefused_healthFails_andReadsGoOn() = relay(minFree = Long.MAX_VALUE) {
        val routes = listOf("/sync/push/probe", "/sync/push", "/sync/content/declare", "/sync/content/reap")
        val blob = client.put("/sync/content/blob-${"a".repeat(64)}") {
            header("X-Dev-Owner", "alice")
            setBody(ByteArray(64))
        }
        val share = client.post("/share") {
            header("X-Dev-Owner", "alice")
            contentType(ContentType.Application.Json)
            setBody("""{"shareId":"${"s".repeat(22)}","sealedMeta":"${"A".repeat(44)}","chunkCount":1,"chunkHashes":[]}""")
        }
        for ((path, refused) in routes.map { it to client.push(it) } + ("blob" to blob) + ("share" to share)) {
            assertEquals(HttpStatusCode.InsufficientStorage, refused.status, path)
            assertTrue(DISK_FLOOR_ERROR in refused.bodyAsText(), path)
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, client.get("/health").status)
        assertEquals(HttpStatusCode.OK, client.get("/sync/usage") { header("X-Dev-Owner", "alice") }.status)
    }

    /** ⚠ The check before a body says nothing about the bodies that were already on their way. */
    @Test
    fun roomThatEndsWhileABodyArrives_refusesIt() = testApplication {
        var room = 0
        var now = 0L
        val floor = DiskFloor(1, volumeBytes = { if (room-- > 0) Long.MAX_VALUE else 0 }, refreshMs = 1, nowMs = { now++ })
        application { testModule(diskFloor = floor) }
        val shareId = "s".repeat(22)
        suspend fun share() = client.post("/share") {
            header("X-Dev-Owner", "alice")
            contentType(ContentType.Application.Json)
            setBody("""{"shareId":"$shareId","sealedMeta":"${"A".repeat(44)}","chunkCount":1,"chunkHashes":[]}""")
        }.status
        suspend fun chunk() = client.put("/share/$shareId/chunk/0") { header("X-Dev-Owner", "alice"); setBody(ByteArray(64)) }.status
        suspend fun blob() = client.put("/sync/content/blob-${"a".repeat(64)}") { header("X-Dev-Owner", "alice"); setBody(ByteArray(64)) }.status
        suspend fun declare() = client.post("/sync/content/declare") {
            header("X-Dev-Owner", "alice")
            contentType(ContentType.Application.Json)
            setBody("""{"contents":[]}""")
        }.status
        suspend fun reap() = client.post("/sync/content/reap") {
            header("X-Dev-Owner", "alice")
            contentType(ContentType.Application.Json)
            setBody("""{"relayProtocolVersion":${org.tenshu.core.common.RELAY_PROTOCOL_VERSION},"removals":[]}""")
        }.status
        room = 1
        assertEquals(HttpStatusCode.Created, share())
        for ((name, request) in mapOf("chunk" to ::chunk, "blob" to ::blob, "declare" to ::declare, "reap" to ::reap)) {
            for (looks in 0..1) {
                room = looks
                assertEquals(HttpStatusCode.InsufficientStorage, request(), "$name, room at $looks looks")
            }
        }
        room = 2
        assertEquals(HttpStatusCode.NoContent, chunk())
    }

    @Test
    fun aboveTheFloor_orWithNone_pushesAreTaken() {
        for (minFree in listOf(0L, 1L)) relay(minFree) {
            assertEquals(HttpStatusCode.NoContent, client.push("/sync/push/probe").status)
            assertEquals(HttpStatusCode.BadRequest, client.push("/sync/push").status, "read, and found to be no push")
            assertEquals(HttpStatusCode.OK, client.get("/health").status)
        }
    }
}
