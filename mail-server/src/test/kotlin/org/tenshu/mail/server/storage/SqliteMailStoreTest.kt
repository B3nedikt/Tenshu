package org.tenshu.mail.server.storage

import java.io.File
import org.tenshu.mail.server.mailbox.MailRegistry
import org.tenshu.mail.server.mailbox.MailStore
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The mail queue (`mail-private-email-service.md` §3.5): SPI parity between the in-memory
 * [MailStore] and [SqliteMailStore] (the same scenario asserted against both), and — for SQLite —
 * that queued mail and the seq counter survive a reopen.
 */
class SqliteMailStoreTest {

    private lateinit var dbFile: File
    private lateinit var url: String

    @BeforeTest
    fun setup() {
        dbFile = File.createTempFile("mail-server-test", ".db")
        url = "jdbc:sqlite:${dbFile.absolutePath}"
    }

    @AfterTest
    fun teardown() {
        dbFile.delete()
        File("${dbFile.absolutePath}-wal").delete()
        File("${dbFile.absolutePath}-shm").delete()
    }

    private fun backends(): List<Pair<String, MailRegistry>> = listOf(
        "in-memory" to MailStore(),
        "sqlite" to SqliteMailStore(MailDatabase(url)),
    )

    private val now = 1_000L
    private val far = now + 1_000_000L

    private fun MailRegistry.send(address: String, owner: String, body: String, expiresAt: Long = far): Long =
        assertIs<MailRegistry.AppendResult.Stored>(
            append(address, owner, body.encodeToByteArray(), expiresAt, now, maxOpenPerSender = 100, maxPerAddress = 100),
        ).seq

    private fun MailRegistry.bodies(address: String, after: Long = 0, limit: Int = 100, at: Long = now): List<String> =
        list(address, after, limit, at).map { it.sealedMessage.decodeToString() }

    @Test
    fun appendKeepsEveryMessage_inOrder() {
        for ((name, store) in backends()) {
            val first = store.send("addr-a", "alice", "one")
            val second = store.send("addr-a", "alice", "two")
            store.send("addr-b", "alice", "elsewhere")
            assertTrue(second > first, name)
            assertEquals(listOf("one", "two"), store.bodies("addr-a"), name)
            assertEquals(listOf("elsewhere"), store.bodies("addr-b"), name)
            assertEquals(emptyList(), store.bodies("addr-unknown"), name)
        }
    }

    @Test
    fun readingDeletesNothing_ackDeletesExactlyWhatItNames() {
        for ((name, store) in backends()) {
            val one = store.send("addr-a", "alice", "one")
            val two = store.send("addr-a", "alice", "two")
            val other = store.send("addr-b", "alice", "other")

            store.bodies("addr-a")
            assertEquals(listOf("one", "two"), store.bodies("addr-a"), "$name: a read must not consume")

            // An ack is scoped to its address: naming another mailbox's seq deletes nothing there.
            assertEquals(1, store.ack("addr-a", listOf(one, other, 999_999L)), name)
            assertEquals(listOf("two"), store.bodies("addr-a"), name)
            assertEquals(listOf("other"), store.bodies("addr-b"), name)

            assertEquals(0, store.ack("addr-a", listOf(one)), "$name: a repeated ack is a no-op")
            assertEquals(1, store.ack("addr-a", listOf(two, two)), name)
            assertEquals(1, store.recordCount(), name)
        }
    }

    @Test
    fun cursorAndLimitPage_andSeqsAreNeverReused() {
        for ((name, store) in backends()) {
            val seqs = (1..5).map { store.send("addr-a", "alice", "m$it") }
            assertEquals(listOf("m1", "m2"), store.bodies("addr-a", limit = 2), name)
            assertEquals(listOf("m3", "m4", "m5"), store.bodies("addr-a", after = seqs[1]), name)

            // Delete the newest, then append: the new message must sort after the deleted one's seq,
            // or a reader holding that cursor would never see it.
            store.ack("addr-a", listOf(seqs.last()))
            val next = store.send("addr-a", "alice", "m6")
            assertTrue(next > seqs.last(), "$name: seq ${seqs.last()} was reused as $next")
            assertEquals(listOf("m6"), store.bodies("addr-a", after = seqs.last()), name)
        }
    }

    @Test
    fun expiredMailIsNeitherListedNorCounted_andTheSweepDropsIt() {
        for ((name, store) in backends()) {
            store.send("addr-a", "alice", "old", expiresAt = now + 10)
            store.send("addr-a", "alice", "fresh")
            assertEquals(listOf("fresh"), store.bodies("addr-a", at = now + 10), name)

            // An expired message no longer counts against either cap.
            assertIs<MailRegistry.AppendResult.Stored>(
                store.append("addr-a", "alice", byteArrayOf(1), far, now + 10, maxOpenPerSender = 2, maxPerAddress = 2),
                name,
            )
            assertEquals(1, store.gcSweep(now + 10), name)
            assertEquals(2, store.recordCount(), name)
        }
    }

    @Test
    fun capsRefuseWithoutStoring() {
        for ((name, store) in backends()) {
            fun put(address: String, owner: String) =
                store.append(address, owner, byteArrayOf(1), far, now, maxOpenPerSender = 2, maxPerAddress = 3)

            put("addr-a", "alice"); put("addr-a", "alice")
            assertEquals(MailRegistry.AppendResult.SenderCapExceeded, put("addr-b", "alice"), name)
            // A different sender still fits, until the address itself is full.
            assertIs<MailRegistry.AppendResult.Stored>(put("addr-a", "bob"), name)
            assertEquals(MailRegistry.AppendResult.MailboxFull, put("addr-a", "carol"), name)
            assertEquals(3, store.recordCount(), name)
        }
    }

    @Test
    fun sqlite_queuedMailAndTheSeqCounterSurviveAReopen() {
        val payload = ByteArray(40_000) { (it % 251).toByte() }
        val seq = MailDatabase(url).use { db ->
            val store = SqliteMailStore(db)
            val first = store.send("addr-a", "alice", "gone")
            store.ack("addr-a", listOf(first))
            assertIs<MailRegistry.AppendResult.Stored>(
                store.append("addr-a", "alice", payload, far, now, maxOpenPerSender = 10, maxPerAddress = 10),
            ).seq
        }
        MailDatabase(url).use { db ->
            val store = SqliteMailStore(db)
            val messages = store.list("addr-a", afterSeq = 0, limit = 10, nowMs = now)
            assertEquals(listOf(seq), messages.map { it.seq })
            assertContentEquals(payload, messages.single().sealedMessage)
            assertTrue(store.send("addr-a", "alice", "later") > seq)
        }
    }
}
