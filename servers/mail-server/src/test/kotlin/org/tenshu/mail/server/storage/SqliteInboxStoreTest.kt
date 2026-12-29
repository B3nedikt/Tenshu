package org.tenshu.mail.server.storage

import java.io.File
import java.sql.SQLException
import org.tenshu.mail.server.inbox.AddressRegistry
import org.tenshu.mail.server.inbox.InboxStore
import org.tenshu.mail.server.inbox.MailInboxLimits
import org.tenshu.mail.server.inbox.MemoryInboxStore
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The inbox queue and chunk store (`mail-private-email-service.md` §3.10 *What the edge stores*):
 * the same scenarios against [MemoryInboxStore] and [SqliteInboxStore], and for SQLite that a
 * committed message survives a reopen.
 */
class SqliteInboxStoreTest {

    private lateinit var dbFile: File
    private lateinit var url: String

    @BeforeTest
    fun setup() {
        dbFile = File.createTempFile("mail-inbox-test", ".db")
        url = "jdbc:sqlite:${dbFile.absolutePath}"
    }

    @AfterTest
    fun teardown() {
        dbFile.delete()
        File("${dbFile.absolutePath}-wal").delete()
        File("${dbFile.absolutePath}-shm").delete()
    }

    private fun backends(): List<Pair<String, InboxStore>> = listOf(
        "in-memory" to MemoryInboxStore(),
        "sqlite" to SqliteInboxStore(MailDatabase(url)),
    )

    private val inbox = "00112233445566778899aabbccddeeff"
    private val other = "ffeeddccbbaa99887766554433221100"
    private val stage = "0123456789abcdef0123456789abcdef"
    private val now = 1_000L
    private val far = now + 1_000_000L
    private val limits = MailInboxLimits()

    private fun InboxStore.deliver(inboxId: String, stageId: String, vararg chunks: String, header: String = "h", expiresAt: Long = far): Long {
        chunks.forEachIndexed { i, c -> assertIs<InboxStore.StageResult.Staged>(stageChunk(inboxId, stageId, i, c.encodeToByteArray(), now, limits)) }
        return assertIs<InboxStore.CommitResult.Stored>(commit(inboxId, stageId, header.encodeToByteArray(), chunks.size, now, expiresAt, limits)).seq
    }

    @Test
    fun aCommittedMessageListsWithItsChunks() {
        for ((name, store) in backends()) {
            val seq = store.deliver(inbox, stage, "one", "two", header = "head")
            val listed = store.list(inbox, 0, 10, now)
            assertEquals(1, listed.size, name)
            assertEquals(seq, listed[0].seq, name)
            assertEquals(2, listed[0].chunkCount, name)
            assertContentEquals("head".encodeToByteArray(), listed[0].header, name)
            assertContentEquals("one".encodeToByteArray(), store.chunk(inbox, seq, 0, now), name)
            assertContentEquals("two".encodeToByteArray(), store.chunk(inbox, seq, 1, now), name)
            assertNull(store.chunk(inbox, seq, 2, now), name)
            assertNull(store.chunk(other, seq, 0, now), "$name: a chunk is read only under its own inbox")
            assertEquals(emptyList(), store.list(other, 0, 10, now).map { it.seq }, name)
        }
    }

    @Test
    fun aStagedChunkIsInvisibleUntilCommitted() {
        for ((name, store) in backends()) {
            store.stageChunk(inbox, stage, 0, "x".encodeToByteArray(), now, limits)
            assertEquals(emptyList(), store.list(inbox, 0, 10, now).map { it.seq }, name)
        }
    }

    @Test
    fun aCommitMissingAChunkChangesNothing() {
        for ((name, store) in backends()) {
            store.stageChunk(inbox, stage, 0, "a".encodeToByteArray(), now, limits)
            store.stageChunk(inbox, stage, 2, "c".encodeToByteArray(), now, limits)
            assertEquals(
                InboxStore.CommitResult.ChunksMissing,
                store.commit(inbox, stage, "h".encodeToByteArray(), 3, now, far, limits),
                name,
            )
            // A count lower than what is staged is refused too: a chunk would be left behind.
            assertEquals(
                InboxStore.CommitResult.ChunksMissing,
                store.commit(inbox, stage, "h".encodeToByteArray(), 1, now, far, limits),
                name,
            )
            assertEquals(emptyList(), store.list(inbox, 0, 10, now).map { it.seq }, name)
            // Staging the missing chunk lets the same commit through.
            store.stageChunk(inbox, stage, 1, "b".encodeToByteArray(), now, limits)
            assertIs<InboxStore.CommitResult.Stored>(store.commit(inbox, stage, "h".encodeToByteArray(), 3, now, far, limits), name)
        }
    }

    @Test
    fun anAckDeletesTheHeaderAndItsChunks() {
        for ((name, store) in backends()) {
            val first = store.deliver(inbox, stage, "a", "b")
            val second = store.deliver(inbox, "1123456789abcdef0123456789abcdef", "c")
            assertEquals(0, store.ack(other, listOf(first)), "$name: an ack under another inbox deletes nothing")
            assertEquals(1, store.ack(inbox, listOf(first)), name)
            assertEquals(listOf(second), store.list(inbox, 0, 10, now).map { it.seq }, name)
            assertNull(store.chunk(inbox, first, 0, now), name)
            assertEquals(1 to 1, store.counts(), "$name: the acked message's chunks are gone")
            assertEquals(0, store.ack(inbox, listOf(first)), "$name: a second ack is a no-op")
        }
    }

    @Test
    fun theInboxCapRefusesTheCommitAndKeepsTheStage() {
        for ((name, store) in backends()) {
            val tight = MailInboxLimits(maxMessagesPerInbox = 1)
            val next = "2123456789abcdef0123456789abcdef"
            // Both staged while the inbox had room; the first commit fills it.
            store.stageChunk(inbox, stage, 0, "a".encodeToByteArray(), now, tight)
            assertEquals(InboxStore.StageResult.Staged, store.stageChunk(inbox, next, 0, "b".encodeToByteArray(), now, tight), name)
            assertIs<InboxStore.CommitResult.Stored>(store.commit(inbox, stage, "h".encodeToByteArray(), 1, now, far, tight))
            assertEquals(InboxStore.CommitResult.InboxFull, store.commit(inbox, next, "h".encodeToByteArray(), 1, now, far, tight), name)
            assertEquals(1 to 2, store.counts(), "the single commit keeps its stage: $name")
            // Another inbox is not affected by this one's cap.
            store.stageChunk(other, next, 0, "b".encodeToByteArray(), now, tight)
            assertIs<InboxStore.CommitResult.Stored>(store.commit(other, next, "h".encodeToByteArray(), 1, now, far, tight), name)
        }
    }

    @Test
    fun theStagedBytesCapRefusesAChunk() {
        for ((name, store) in backends()) {
            val tight = MailInboxLimits(maxStagedBytesPerInbox = 5)
            assertEquals(InboxStore.StageResult.Staged, store.stageChunk(inbox, stage, 0, "abc".encodeToByteArray(), now, tight), name)
            assertEquals(InboxStore.StageResult.Full, store.stageChunk(inbox, stage, 1, "def".encodeToByteArray(), now, tight), name)
            // Replacing a staged chunk counts the new bytes, not both.
            assertEquals(InboxStore.StageResult.Staged, store.stageChunk(inbox, stage, 0, "abcde".encodeToByteArray(), now, tight), name)
        }
    }

    @Test
    fun theByteCapOfAnInbox_holdsAtStagingAndAtTheCommit_andLiftsWithAnAck() {
        for ((name, store) in backends()) {
            val tight = MailInboxLimits(maxBytesPerInbox = 10)
            fun stage(inboxId: String, stageId: String, index: Int, size: Int) = store.stageChunk(inboxId, stageId, index, ByteArray(size), now, tight)
            fun commit(stageId: String, chunks: Int) = store.commit(inbox, stageId, "h".encodeToByteArray(), chunks, now, far, tight)
            // One message's own chunks count together, and a chunk sent again counts once.
            assertEquals(InboxStore.StageResult.Staged, stage(inbox, stage, 0, 4), name)
            assertEquals(InboxStore.StageResult.Full, stage(inbox, stage, 1, 7), name)
            assertEquals(InboxStore.StageResult.Staged, stage(inbox, stage, 0, 6), name)
            // Two messages that each fit: the second may only be queued if both do.
            assertEquals(InboxStore.StageResult.Staged, stage(inbox, stage2, 0, 5), name)
            val first = assertIs<InboxStore.CommitResult.Stored>(commit(stage, 1), name).seq
            assertEquals(InboxStore.CommitResult.InboxFull, commit(stage2, 1), name)
            // Full for a large message is not full for a small one, and never for another inbox.
            assertEquals(InboxStore.StageResult.Full, stage(inbox, stage2, 0, 5), name)
            assertEquals(InboxStore.StageResult.Staged, stage(other, stage2, 0, 10), name)
            assertEquals(InboxStore.StageResult.Staged, stage(inbox, stage2, 0, 4), name)
            assertIs<InboxStore.CommitResult.Stored>(commit(stage2, 1), name)
            assertEquals(1, store.ack(inbox, listOf(first)), name)
            assertEquals(InboxStore.StageResult.Staged, stage(inbox, stage, 0, 6), name)
            assertIs<InboxStore.CommitResult.Stored>(commit(stage, 1), name)
            // Mail past its time no longer counts, swept or not.
            assertEquals(InboxStore.StageResult.Staged, store.stageChunk(inbox, "11111111111111111111111111111111", 0, ByteArray(10), far, tight), name)
        }
    }

    @Test
    fun aBatchThatWouldPassAnInboxsBytes_commitsNone_countingItsOwnItems() {
        for ((name, store) in backends()) {
            val tight = MailInboxLimits(maxBytesPerInbox = 10)
            fun staged() = listOf(InboxStore.BatchItem(other, stage, "ho".encodeToByteArray(), 1)) + listOf(stage, stage2).map { id ->
                assertEquals(InboxStore.StageResult.Staged, store.stageChunk(inbox, id, 0, ByteArray(6), now, tight), name)
                InboxStore.BatchItem(inbox, id, "h".encodeToByteArray(), 1)
            }.also { store.stageAll(other, stage, "o") }
            assertEquals(InboxStore.BatchResult.InboxFull(inbox), store.commitBatch(staged(), now, far, tight), name)
            assertEquals(0 to 0, store.counts(), "refused, so every stage is dropped: $name")
            assertIs<InboxStore.BatchResult.Stored>(store.commitBatch(staged().take(2), now, far, tight), name)
            store.dropStage(inbox, stage2)
            store.stageChunk(inbox, stage2, 0, ByteArray(4), now, tight)
            assertIs<InboxStore.BatchResult.Stored>(store.commitBatch(listOf(InboxStore.BatchItem(inbox, stage2, "h".encodeToByteArray(), 1)), now, far, tight), name)
        }
    }

    /** Two deliveries staged side by side each see an empty inbox; the second one's commit must see the first. */
    @Test
    fun aBatchStagedBesideAnother_countsWhatThatOneQueued() {
        for ((name, store) in backends()) {
            val tight = MailInboxLimits(maxBytesPerInbox = 10)
            fun batch(id: String) = store.commitBatch(listOf(InboxStore.BatchItem(inbox, id, "h".encodeToByteArray(), 1)), now, far, tight)
            for (id in listOf(stage, stage2)) {
                assertEquals(InboxStore.StageResult.Staged, store.stageChunk(inbox, id, 0, ByteArray(6), now, tight), name)
            }
            assertIs<InboxStore.BatchResult.Stored>(batch(stage), name)
            assertEquals(InboxStore.BatchResult.InboxFull(inbox), batch(stage2), name)
        }
    }

    @Test
    fun theSweepDropsExpiredMessagesAndStaleStages() {
        for ((name, store) in backends()) {
            val old = store.deliver(inbox, stage, "a", expiresAt = now + 10)
            val live = store.deliver(inbox, "3123456789abcdef0123456789abcdef", "b", expiresAt = now + 2 * InboxStore.STAGE_TTL_MS)
            store.stageChunk(inbox, "4123456789abcdef0123456789abcdef", 0, "s".encodeToByteArray(), now, limits)
            assertEquals(emptyList(), store.list(inbox, 0, 10, now + 10).filter { it.seq == old }, "$name: expired is unlisted")
            assertNull(store.chunk(inbox, old, 0, now + 10), name)
            assertEquals(1, store.gcSweep(now + InboxStore.STAGE_TTL_MS), name)
            assertEquals(listOf(live), store.list(inbox, 0, 10, now).map { it.seq }, name)
            assertEquals(1 to 1, store.counts(), "$name: only the live message's chunk is left")
        }
    }

    @Test
    fun listingPagesBySeq() {
        for ((name, store) in backends()) {
            val seqs = (0 until 5).map { store.deliver(inbox, "${it}123456789abcdef0123456789abcdef".take(32), "c$it") }
            assertEquals(seqs.take(2), store.list(inbox, 0, 2, now).map { it.seq }, name)
            assertEquals(seqs.drop(2).take(2), store.list(inbox, seqs[1], 2, now).map { it.seq }, name)
        }
    }

    private fun InboxStore.stageAll(inboxId: String, stageId: String, vararg chunks: String) =
        chunks.forEachIndexed { i, c -> assertIs<InboxStore.StageResult.Staged>(stageChunk(inboxId, stageId, i, c.encodeToByteArray(), now, limits)) }

    private val stage2 = "fedcba9876543210fedcba9876543210"

    @Test
    fun aBatchCommitsEveryItem_inOrder_withItsOwnChunks() {
        for ((name, store) in backends()) {
            store.stageAll(inbox, stage, "a0", "a1")
            store.stageAll(other, stage, "b0")
            store.stageAll(inbox, stage2, "c0")
            val result = store.commitBatch(
                listOf(
                    InboxStore.BatchItem(inbox, stage, "ha".encodeToByteArray(), 2),
                    InboxStore.BatchItem(other, stage, "hb".encodeToByteArray(), 1),
                    InboxStore.BatchItem(inbox, stage2, "hc".encodeToByteArray(), 1),
                ),
                now, far, limits,
            )
            val seqs = assertIs<InboxStore.BatchResult.Stored>(result, name).seqs
            assertEquals(3, seqs.toSet().size, name)
            assertEquals(listOf("ha", "hc"), store.list(inbox, 0, 10, now).map { it.header.decodeToString() }, name)
            assertContentEquals("a1".encodeToByteArray(), store.chunk(inbox, seqs[0], 1, now), name)
            assertContentEquals("b0".encodeToByteArray(), store.chunk(other, seqs[1], 0, now), name)
            assertContentEquals("c0".encodeToByteArray(), store.chunk(inbox, seqs[2], 0, now), name)
            assertEquals(3 to 4, store.counts(), name)
        }
    }

    @Test
    fun aBatchWithOneItemMissingAChunk_commitsNone() {
        for ((name, store) in backends()) {
            store.stageAll(inbox, stage, "a0")
            store.stageAll(other, stage, "b0")
            val result = store.commitBatch(
                listOf(InboxStore.BatchItem(inbox, stage, "ha".encodeToByteArray(), 1), InboxStore.BatchItem(other, stage, "hb".encodeToByteArray(), 2)),
                now, far, limits,
            )
            assertEquals(InboxStore.BatchResult.ChunksMissing, result, name)
            assertEquals(0, store.counts().first, name)
            assertEquals(0, store.counts().second, "a refused batch drops every item's stage: $name")
        }
    }

    @Test
    fun aBatchRefusedForItsRouting_dropsEveryStage_andCommitsNone() {
        for ((name, store) in backends()) {
            store.stageAll(inbox, stage, "a0")
            store.stageAll(other, stage, "b0", "b1")
            val items = listOf(InboxStore.BatchItem(inbox, stage, "ha".encodeToByteArray(), 1), InboxStore.BatchItem(other, stage, "hb".encodeToByteArray(), 2))
            assertEquals(InboxStore.BatchResult.NotRouted, store.commitBatch(items, now, far, limits) { false }, name)
            assertEquals(0 to 0, store.counts(), name)
        }
    }

    @Test
    fun dropStage_dropsOnlyThatStagesUncommittedChunks() {
        for ((name, store) in backends()) {
            store.deliver(inbox, stage2, "kept")
            store.stageAll(inbox, stage, "a0", "a1")
            store.stageAll(other, stage, "b0")
            store.dropStage(inbox, stage)
            store.dropStage(inbox, stage2)
            assertEquals(1 to 2, store.counts(), "the committed chunk and the other inbox's stage stay: $name")
        }
    }

    @Test
    fun anInboxAtItsMessageCap_refusesStaging_soNothingIsStagedThatCouldNotCommit() {
        for ((name, store) in backends()) {
            val one = MailInboxLimits(maxMessagesPerInbox = 1)
            store.deliver(inbox, stage2, "x")
            assertEquals(InboxStore.StageResult.Full, store.stageChunk(inbox, stage, 0, "a".encodeToByteArray(), now, one), name)
            assertEquals(InboxStore.StageResult.Staged, store.stageChunk(other, stage, 0, "b".encodeToByteArray(), now, one), name)
        }
    }

    @Test
    fun aBatchThatWouldPassAnInboxsCap_commitsNone_countingItsOwnItems() {
        for ((name, store) in backends()) {
            val two = MailInboxLimits(maxMessagesPerInbox = 2)
            store.deliver(inbox, "11111111111111111111111111111111", "x")
            store.stageAll(inbox, stage, "a0")
            store.stageAll(inbox, stage2, "c0")
            store.stageAll(other, stage, "b0")
            val items = listOf(
                InboxStore.BatchItem(other, stage, "hb".encodeToByteArray(), 1),
                InboxStore.BatchItem(inbox, stage, "ha".encodeToByteArray(), 1),
                InboxStore.BatchItem(inbox, stage2, "hc".encodeToByteArray(), 1),
            )
            assertEquals(InboxStore.BatchResult.InboxFull(inbox), store.commitBatch(items, now, far, two), name)
            assertEquals(1 to 1, store.counts(), "only the queued message's chunk stays: $name")
            store.stageAll(inbox, stage, "a0")
            store.stageAll(other, stage, "b0")
            assertIs<InboxStore.BatchResult.Stored>(store.commitBatch(items.take(2), now, far, two), name)
        }
    }

    @Test
    fun aBatchTheRouteCheckRefuses_commitsNone_andTheCheckRunsLast() {
        for ((name, store) in backends()) {
            store.stageAll(inbox, stage, "a0")
            var asked = 0
            val items = listOf(InboxStore.BatchItem(inbox, stage, "ha".encodeToByteArray(), 1))
            assertEquals(InboxStore.BatchResult.NotRouted, store.commitBatch(items, now, far, limits) { asked++; false }, name)
            assertEquals(1, asked, name)
            assertEquals(0 to 0, store.counts(), "refused, so its stage is dropped too: $name")
            store.stageAll(inbox, stage, "a0")
            assertIs<InboxStore.BatchResult.Stored>(store.commitBatch(items, now, far, limits) { true }, name)
        }
    }

    private fun walBytes() = File("${dbFile.absolutePath}-wal").length()

    private fun MailDatabase.count(table: String): Int = withConnection { conn ->
        conn.createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM $table").use { rs -> rs.next(); rs.getInt(1) } }
    }

    /**
     * ⚠⚠ A commit goes on under the disk floor, so it must not need room of its own. Were a chunk's bytes in the row a
     * commit changes, SQLite would write all of them again, for every recipient in one transaction.
     */
    @Test
    fun aCommitWritesNoChunkBytesAgain() {
        val db = MailDatabase(url)
        val store = SqliteInboxStore(db)
        val items = (0 until 8).map { InboxStore.BatchItem("%032x".format(it), "%032x".format(100 + it), "h".encodeToByteArray(), 2) }
        for (item in items) repeat(2) { store.stageChunk(item.inboxId, item.stageId, it, ByteArray(1024 * 1024) { 7 }, now, limits) }
        db.withConnection { conn -> conn.createStatement().use { it.execute("PRAGMA wal_checkpoint(TRUNCATE)") } }
        assertEquals(0, walBytes())
        assertIs<InboxStore.BatchResult.Stored>(store.commitBatch(items, now, far, limits) { true })
        assertTrue(walBytes() in 1..1024L * 1024, "${walBytes()} bytes for 16 MiB of chunks")
    }

    /** ⚠ SQLite reuses the WAL and never shrinks it by itself: what one burst took would stay gone from the volume. */
    @Test
    fun theWalIsCutBackAfterABurst() {
        val db = MailDatabase(url)
        fun run(sql: String) = db.withConnection { conn -> conn.createStatement().use { it.execute(sql) } }
        run("CREATE TABLE filler (bytes BLOB)")
        run("INSERT INTO filler VALUES (zeroblob(${100 * 1024 * 1024}))")
        assertTrue(walBytes() > 100L * 1024 * 1024)
        run("INSERT INTO filler VALUES (zeroblob(1))")
        assertTrue(walBytes() <= 64L * 1024 * 1024, "${walBytes()}")
    }

    /** ⚠ SQLite ends the transaction by itself then, and a rollback of none must not hide the reason from the log. */
    @Test
    fun aFullDisk_isReportedAsOne_andStagingGoesOnOnceThereIsRoom() {
        val db = MailDatabase(url)
        val store = SqliteInboxStore(db)
        fun pragma(sql: String) = db.withConnection { conn ->
            conn.createStatement().use { st -> st.executeQuery("PRAGMA $sql").use { rs -> rs.next(); rs.getInt(1) } }
        }
        val bytes = ByteArray(1024 * 1024) { 7 }
        pragma("max_page_count = ${pragma("page_count") + 20}")
        val error = assertFailsWith<SQLException> { store.stageChunk(inbox, stage, 0, bytes, now, limits) }
        assertTrue("SQLITE_FULL" in error.message.orEmpty(), "$error")
        pragma("max_page_count = 100000")
        assertIs<InboxStore.StageResult.Staged>(store.stageChunk(inbox, stage, 0, bytes, now, limits))
        assertEquals(1, db.count("inbox_blob"))
    }

    @Test
    fun aChunksBytesGoWithIt_howeverItGoes() {
        val db = MailDatabase(url)
        val store = SqliteInboxStore(db)
        fun stageId(n: Int) = "%032x".format(n)
        val acked = store.deliver(inbox, stageId(1), "a", "b")
        store.deliver(inbox, stageId(2), "c", expiresAt = now + 1)
        store.stageChunk(inbox, stageId(3), 0, "dropped".encodeToByteArray(), now, limits)
        store.stageChunk(inbox, stageId(4), 0, "abandoned".encodeToByteArray(), now, limits)
        store.stageChunk(inbox, stageId(4), 0, "abandoned, sent again".encodeToByteArray(), now, limits)
        assertEquals(5, db.count("inbox_blob"), "a chunk sent again replaces its bytes")
        store.ack(inbox, listOf(acked))
        assertEquals(3, db.count("inbox_blob"))
        store.dropStage(inbox, stageId(3))
        assertEquals(2, db.count("inbox_blob"))
        store.gcSweep(now + InboxStore.STAGE_TTL_MS)
        assertEquals(0, db.count("inbox_blob"))
    }

    @Test
    fun aChunkSentAgainAfterTheCommit_changesNothing() {
        for ((name, store) in backends()) {
            val seq = store.deliver(inbox, stage, "one")
            store.stageChunk(inbox, stage, 0, "other".encodeToByteArray(), now, limits)
            assertContentEquals("one".encodeToByteArray(), store.chunk(inbox, seq, 0, now), name)
        }
    }

    /**
     * Migrations 5 and 6 on a database that holds mail: what was queued is still read, what was staged still commits,
     * and an address given up before tombstones said whose it was is nobody's to take back.
     */
    @Test
    fun mailStoredBeforeTheBytesMoved_isStillThere() {
        MailDatabase(url).use { db ->
            db.withConnection { conn ->
                conn.createStatement().use { st ->
                    for (sql in listOf(
                        "DELETE FROM schema_version WHERE version >= 5",
                        "DROP TABLE address_claim",
                        "DROP TABLE inbox_address_tombstone",
                        "CREATE TABLE inbox_address_tombstone (address TEXT PRIMARY KEY) WITHOUT ROWID",
                        "INSERT INTO inbox_address_tombstone VALUES ('ana@x.example')",
                        "DROP TABLE inbox_chunk",
                        "DROP TABLE inbox_blob",
                        "CREATE TABLE inbox_chunk (inbox_id TEXT NOT NULL, stage_id TEXT NOT NULL, idx INTEGER NOT NULL, seq INTEGER, " +
                            "bytes BLOB NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY (inbox_id, stage_id, idx))",
                        "CREATE INDEX idx_inbox_chunk_seq ON inbox_chunk(seq, idx)",
                        "INSERT INTO inbox_message VALUES (7, '$inbox', x'68', 2, $now, $far)",
                        "INSERT INTO inbox_chunk VALUES ('$inbox', '$stage', 1, 7, CAST('two' AS BLOB), $now)",
                        "INSERT INTO inbox_chunk VALUES ('$inbox', '$stage', 0, 7, CAST('one' AS BLOB), $now)",
                        "INSERT INTO inbox_chunk VALUES ('$other', '$stage', 0, NULL, CAST('staged' AS BLOB), $now)",
                    )) st.execute(sql)
                }
            }
        }
        val db = MailDatabase(url)
        val store = SqliteInboxStore(db)
        assertEquals(listOf("one", "two"), (0..1).map { store.chunk(inbox, 7, it, now)!!.decodeToString() })
        val seq = assertIs<InboxStore.CommitResult.Stored>(store.commit(other, stage, "h".encodeToByteArray(), 1, now, far, limits)).seq
        assertContentEquals("staged".encodeToByteArray(), store.chunk(other, seq, 0, now))
        store.ack(inbox, listOf(7))
        assertEquals(1, db.count("inbox_blob"))

        val registry = SqliteAddressRegistry(db)
        registry.sweep(now)
        assertEquals(
            AddressRegistry.RegisterResult.Taken,
            registry.register("ana@x.example", "a:ana", AddressRegistry.Entry(inbox, "0011223344556677", ByteArray(32)), now),
        )
    }

    @Test
    fun aCommittedMessageSurvivesAReopen() {
        val seq = SqliteInboxStore(MailDatabase(url)).deliver(inbox, stage, "a", "b")
        val reopened = SqliteInboxStore(MailDatabase(url))
        assertEquals(listOf(seq), reopened.list(inbox, 0, 10, now).map { it.seq })
        assertContentEquals("b".encodeToByteArray(), reopened.chunk(inbox, seq, 1, now))
        assertIs<InboxStore.CommitResult.Stored>(
            run {
                reopened.stageChunk(inbox, "5123456789abcdef0123456789abcdef", 0, "c".encodeToByteArray(), now, limits)
                reopened.commit(inbox, "5123456789abcdef0123456789abcdef", "h".encodeToByteArray(), 1, now, far, limits)
            },
        ).also { assertEquals(true, it.seq > seq, "the seq counter does not restart") }
    }
}
