package org.tenshu.sync.relay.storage

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.server.testing.testApplication
import java.io.File
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.tenshu.core.common.security.ownerIdForMasterPublicKey
import org.tenshu.sync.common.RealmDeletion
import org.tenshu.sync.relay.ContentSweepMode
import org.tenshu.sync.relay.RealmEnds
import org.tenshu.sync.relay.RelayConfig
import org.tenshu.sync.relay.mailbox.AdmissionRevocationRegistry
import org.tenshu.sync.relay.mailbox.MembershipRegistry
import org.tenshu.sync.relay.mailbox.RealmEndRegistry
import org.tenshu.sync.relay.mailbox.RealmStore
import org.tenshu.sync.relay.mailbox.ShareStore
import org.tenshu.sync.relay.routing.OPERATOR_TOKEN_HEADER
import org.tenshu.sync.relay.testModule
import org.tenshu.core.security.stubEd25519Signature

/** A relay on a restored snapshot frees no content, whatever it is told (threat model T-R-20). */
class RestoredSnapshotTest {

    private val dir = File.createTempFile("relay-restored", "").also { it.delete(); it.mkdirs() }
    private val url = "jdbc:sqlite:${File(dir, "relay.db").absolutePath}"

    @AfterTest
    fun teardown() {
        dir.deleteRecursively()
    }

    private fun RelayDatabase.run(sql: String) = withConnection { conn -> conn.createStatement().use { it.execute(sql) } }

    @Test
    fun theMarkIsReadBack_andSurvivesBeingBackedUpAgain() = RelayDatabase(url).use { db ->
        assertNull(db.restoredFromSnapshotAtMs())
        db.markAsTheBackupDoes()
        db.markAsTheBackupDoes()
        assertEquals(1_700_000_000_000, db.restoredFromSnapshotAtMs())
    }

    /** The operator's setting says `armed`, as the default of a fresh box does, and the relay starts `off` all the same. */
    @Test
    fun anArmedRelay_startsOffOnARestoredDatabase() {
        assertTrue("\"mode\":\"armed\"" in statusOf(ContentSweepMode.ARMED))
        RelayDatabase(url).use { it.markAsTheBackupDoes() }
        val restored = statusOf(ContentSweepMode.ARMED)
        assertTrue("\"mode\":\"off\"" in restored && "\"restoredFromSnapshotAtMs\":1700000000000" in restored, restored)
        assertTrue("\"mode\":\"dry_run\"" in statusOf(ContentSweepMode.DRY_RUN), "which frees nothing")
    }

    private fun statusOf(mode: ContentSweepMode): String {
        var body = ""
        RelayDatabase(url).use { db ->
            testApplication {
                application {
                    testModule(
                        config = RelayConfig(devMode = true, bindHost = "127.0.0.1", port = 8080, contentSweepMode = mode, operatorToken = "secret"),
                        relayDatabase = db,
                    )
                }
                body = client.get("/ops/content-sweep/status") { header(OPERATOR_TOKEN_HEADER, "secret") }.bodyAsText()
            }
        }
        return body
    }

    /** The operator routes do not go by the mode. What an erased owner left is gone for certain, and may still be deleted. */
    @Test
    fun theOperatorsReclaim_queuesNothing_andDeletesOnlyWhatAnErasureLeft() = RelayDatabase(url).use { db ->
        val files = FileBlobStore(File(dir, "blobs"))
        val store = SqliteContentBlobStore(db, files)
        val job = ContentReclaimJob(db, files)
        val day = 24 * 3_600_000L
        val origins = listOf(FreeQueueOrigin.FREE, FreeQueueOrigin.OPERATOR, FreeQueueOrigin.ERASURE)
        for ((index, origin) in origins.withIndex()) {
            val ref = "blob-" + "$index".repeat(64)
            store.put("alice", ref, byteArrayOf(1), nowMs = 0)
            db.run("INSERT INTO content_free_queue(owner_id, ref, enqueued_at, byte_len, origin) VALUES('alice', '$ref', 0, 1, '$origin')")
        }
        db.markAsTheBackupDoes()

        val digest = job.plan("alice", day, 10 * day).candidateDigest
        assertFailsWith<ContentReclaimJob.Refused> { job.enqueue("alice", day, 10 * day, digest) }
        val drained = job.drain("alice")
        assertEquals(1, drained.deletedBlobs)
        assertEquals(2, drained.remaining)
        assertNull(files.get("alice/blob-${"2".repeat(64)}"))

        db.run("DROP TABLE snapshot_mark")
        assertEquals(2, job.drain("alice").deletedBlobs)
    }

    /**
     * ⚠⚠ The owner may have undone *Stop sharing* after the snapshot, and no device says so twice. Only a hold that began
     * after the snapshot, or that an operator started anew, ends in an erasure.
     */
    @Test
    fun aStopFromBeforeTheSnapshot_erasesNothingUntilAnOperatorConfirmsIt() = RelayDatabase(url).use { db ->
        val taken = 1_700_000_000_000
        val hold = RelayConfig.DEFAULT_REALM_STOP_HOLD_MS
        val records = SqliteRealmEndStore(db)
        fun stopped(realmId: String, at: Long) = records.put(
            RealmEndRegistry.Record(realmId, ByteArray(32), at, ByteArray(64), at + hold, RealmEndRegistry.State.HOLDING, null, null),
        )
        fun stateOf(realmId: String) = records.get(realmId)!!.state

        stopped("before", at = taken)
        stopped("after", at = taken + 1)
        db.markAsTheBackupDoes()
        testApplication {
            var ends: RealmEnds? = null
            application {
                testModule(
                    config = RelayConfig(devMode = true, bindHost = "127.0.0.1", port = 8080),
                    relayDatabase = db,
                    realmEndStore = records,
                    realmEndClock = { taken + 100 * hold },
                    realmEndsReady = { ends = it },
                )
            }
            startApplication()
            assertEquals(1, ends!!.awaitingConfirmation())
            assertEquals(1, ends!!.sweep())
            assertEquals(RealmEndRegistry.State.HOLDING, stateOf("before"))
            assertEquals(RealmEndRegistry.State.ERASED, stateOf("after"))

            stopped("before", at = taken + hold)
            assertEquals(0, ends!!.awaitingConfirmation())
            assertEquals(1, ends!!.sweep())
            assertEquals(RealmEndRegistry.State.ERASED, stateOf("before"))
        }
    }

    /**
     * ⚠⚠ The owner undid the old stop and stops the share again. The newer deletion is the confirmation, and the old hold
     * must not swallow it: the share would then wait for an operator although its owner has spoken. An owner device's
     * re-post carries no share record. The old deletion posted again confirms nothing.
     */
    @Test
    fun theOwnerStoppingTheShareAgain_confirmsAWaitingStop() = RelayDatabase(url).use { db ->
        val taken = 1_700_000_000_000
        val hold = RelayConfig.DEFAULT_REALM_STOP_HOLD_MS
        var now = taken + 100 * hold
        val master = "restored-share-master".encodeToByteArray().copyOf(32)
        val realmId = ownerIdForMasterPublicKey(master)
        fun deletion(at: Long) = RealmDeletion(realmId, at, stubEd25519Signature(master, RealmDeletion.message(realmId, at)))
        val records = SqliteRealmEndStore(db)
        records.put(
            RealmEndRegistry.Record(realmId, master, taken, deletion(taken).signature, taken + hold, RealmEndRegistry.State.HOLDING, null, null),
        )
        val realms = RealmStore()
        realms.createIfAbsent(RealmStore.RealmRecord(realmId, master, taken - 1))
        db.markAsTheBackupDoes()
        testApplication {
            var ends: RealmEnds? = null
            application {
                testModule(
                    config = RelayConfig(
                        devMode = true,
                        bindHost = "127.0.0.1",
                        port = 8080,
                        entitlementIssuerPublicKeyB64 = Base64.getEncoder().encodeToString(ByteArray(32) { 7 }),
                    ),
                    realmStore = realms,
                    relayDatabase = db,
                    realmEndStore = records,
                    realmEndClock = { now },
                    realmEndsReady = { ends = it },
                )
            }
            startApplication()
            val again = assertIs<RealmEnds.StopOutcome.Holding>(ends!!.stop(deletion(taken), shareRecord = null))
            assertEquals(taken + hold, again.record.erasesAt)
            assertEquals(1, ends!!.awaitingConfirmation())
            assertEquals(0, ends!!.sweep())

            val confirmed = assertIs<RealmEnds.StopOutcome.Holding>(ends!!.stop(deletion(taken + 1), shareRecord = null))
            assertEquals(taken + 1, confirmed.record.deletedAt)
            assertEquals(now + hold, confirmed.record.erasesAt)
            assertEquals(0, ends!!.awaitingConfirmation())
            assertEquals(0, ends!!.sweep())
            now += hold
            assertEquals(1, ends!!.sweep())
        }
    }

    /**
     * ⚠⚠ The runbook's own SQL, run over the old database and then on the restored one. A device or a member removed after
     * the snapshot is out again, and everyone else is still in.
     */
    @Test
    fun theRunbook_carriesRemovalsOverFromTheOldDatabase() {
        val member = ByteArray(32) { 1 }
        val memberBack = ByteArray(32) { 2 }
        val stamp = org.tenshu.core.common.util.HlcStamp(5, 0, "owner's phone")
        val snapshot = File(dir, "snapshot.db")
        val carried = RelayDatabase(url).use { db ->
            val devices = SqliteDeviceRegistry(db)
            val membership = SqliteMembershipStore(db)
            listOf("phone", "lost", "it's").forEach { devices.register("alice", it, ByteArray(32)) }
            listOf("m1" to member, "m2" to memberBack).forEach { (device, authority) ->
                devices.register("share", device, ByteArray(32))
                membership.recordAdmission("share", authority, device)
            }
            val shares = SqliteShareStore(db, FileBlobStore(File(dir, "blobs")))
            listOf("kept", "revoked", "opened").forEach {
                shares.create(ShareStore.ShareRecord(it, "alice", ByteArray(1), 0, emptyList(), expiresAtMillis = null, maxOpens = 2, createdAtMs = 1))
            }
            db.snapshotTo(snapshot)

            shares.revoke("revoked", "alice", 700)
            repeat(2) { shares.open("opened", 700) }
            listOf("lost", "it's").forEach { assertTrue(devices.revokeIfNotStale("alice", it, stamp)) }
            for (authority in listOf(member, memberBack)) {
                membership.appendRevocation(MembershipRegistry.RevocationRecord("share", authority, 1, 900, ByteArray(64) { 7 }), 100)
                membership.admittedDevices("share", authority).forEach { devices.revoke("share", it) }
                membership.clearAdmissions("share", authority)
            }
            // Invited again since: the old database has the admission, so the restored one keeps it.
            devices.register("share", "m2", ByteArray(32))
            membership.recordAdmission("share", memberBack, "m2")
            SqliteAdmissionRevocationStore(db)
                .appendRevocation(AdmissionRevocationRegistry.RevocationRecord("alice", "lost", 1, 900, ByteArray(64) { 8 }, ByteArray(32) { 9 }))

            val sql = Regex("""-readonly /mnt/relay_data/relay\.db\.before-restore "([^"]*)" \| head -c 200000000 > /root/removals-before-restore\.sql""")
                .find(repositoryFile("docs/how-to/back-up-the-relay-database.md"))!!.groupValues[1]
            sql.split(";\n").map { it.trim().removeSuffix(";") }.filter { it.isNotEmpty() }.flatMap { select ->
                db.withConnection { conn ->
                    conn.createStatement().use { st -> st.executeQuery(select).use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } } }
                }
            }
        }
        assertEquals("BEGIN;" to "COMMIT;", carried.first() to carried.last())

        RelayDatabase("jdbc:sqlite:${snapshot.absolutePath}").use { db ->
            // JDBC runs one statement a call.
            carried.flatMap { it.split(";") }.filter { it.isNotBlank() }.forEach { db.run(it) }
            val devices = SqliteDeviceRegistry(db)
            val membership = SqliteMembershipStore(db)
            assertEquals(setOf("phone"), devices.deviceIds("alice"))
            assertTrue(devices.wasRemoved("alice", "lost") && devices.wasRemoved("alice", "it's"))
            assertEquals(setOf("m2"), devices.deviceIds("share"))
            assertEquals(emptySet(), membership.admittedDevices("share", member))
            assertEquals(setOf("m2"), membership.admittedDevices("share", memberBack))
            assertEquals(listOf(900L, 900L), listOf(member, memberBack).map { membership.revocationOf("share", it)?.revokedAt })
            assertEquals(1, SqliteAdmissionRevocationStore(db).revocations("alice").size)
            val shares = SqliteShareStore(db, FileBlobStore(File(dir, "blobs")))
            assertEquals(listOf("kept"), listOf("kept", "revoked", "opened").filter { shares.open(it, 800) != null })
        }
    }

    /** ⚠⚠ A copy that the backup did not make has no mark, or the one of an earlier restore: step 1b gives it a new one. */
    @Test
    fun stepOneB_marksACopyThatWasNotMadeByTheBackup() {
        val marking = repositoryFile("docs/how-to/back-up-the-relay-database.md").substringAfter("# 1b.").substringBefore("# 2.")
        val statements = Regex("""relay-\w+\.db "([^"]*)"""").findAll(marking).flatMap { it.groupValues[1].split(";") }
            .map { it.trim().replace("$(date -u +%s)000", "5000") }.filter { it.isNotEmpty() && !it.startsWith("SELECT") }.toList()
        assertEquals(3, statements.size, "$statements")
        fun markAsInStepOneB() = java.sql.DriverManager.getConnection(url).use { conn ->
            statements.forEach { sql ->
                // The shell ignores that the column may be there already.
                try { conn.createStatement().use { it.execute(sql) } } catch (e: java.sql.SQLException) { if ("ALTER" !in sql) throw e }
            }
        }
        fun sequence(atMs: Long) = RelayDatabase(url, nowMs = { atMs }).use { db ->
            db.withConnection { conn -> conn.createStatement().use { st -> st.executeQuery("SELECT value FROM relay_seq").use { it.next(); it.getLong(1) } } }
        }
        assertEquals(0, sequence(atMs = 10_000))
        for (restoredAt in listOf(20_000L, 30_000L)) {
            markAsInStepOneB()
            markAsInStepOneB()
            assertEquals(restoredAt, sequence(restoredAt))
            assertEquals(restoredAt, sequence(restoredAt + 5_000))
        }
    }
}

/** The text of [path], a file of this repository. */
private fun repositoryFile(path: String): String =
    generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, path) }.first { it.isFile }.readText()

/** ⚠⚠ The backup script's own SQL, not a copy of it: the mark is only worth something if both sides mean the same table. */
internal fun RelayDatabase.markAsTheBackupDoes() {
    val statements = Regex("""snap\.execute\("([^"]*snapshot_mark[^"]*)"""")
        .findAll(repositoryFile("deploy/scaleway-relay/backup-relay-db.sh")).map { it.groupValues[1] }.toList()
    assertEquals(2, statements.size, "$statements")
    statements.forEach { sql -> withConnection { conn -> conn.createStatement().use { it.execute(sql.replace("?", "1700000000000")) } } }
}

/** A copy of this database, taken as the backup takes it, at [file]. */
internal fun RelayDatabase.snapshotTo(file: File): String {
    withConnection { conn -> conn.createStatement().use { it.execute("VACUUM INTO '${file.absolutePath}'") } }
    return "jdbc:sqlite:${file.absolutePath}"
}
