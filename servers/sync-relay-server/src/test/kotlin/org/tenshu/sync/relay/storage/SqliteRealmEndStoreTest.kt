package org.tenshu.sync.relay.storage

import java.io.File
import org.tenshu.sync.relay.mailbox.RealmEndRegistry
import org.tenshu.sync.relay.mailbox.RealmEndRegistry.State
import org.tenshu.sync.relay.mailbox.RealmEndStore
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * `realm_end_record` (`shared-realm-lifecycle.md` §6.2): a stopped share's record round-trips, survives a restart
 * (forgetting it would lift the stopped share's refusals and its hold), and the in-memory twin agrees.
 */
class SqliteRealmEndStoreTest {

    private val dbFile = File.createTempFile("relay-realm-end", ".db")

    @AfterTest
    fun teardown() {
        dbFile.delete()
        File("${dbFile.absolutePath}-wal").delete()
        File("${dbFile.absolutePath}-shm").delete()
    }

    private fun record(state: State = State.HOLDING, erasesAt: Long = 10L, through: Long? = null, erasedAt: Long? = null) =
        RealmEndRegistry.Record(
            realmId = "realm-a",
            masterPublicKey = ByteArray(32) { 7 },
            deletedAt = 5L,
            signature = ByteArray(64) { 9 },
            erasesAt = erasesAt,
            state = state,
            cancelledThrough = through,
            erasedAt = erasedAt,
        )

    private fun assertSame(expected: RealmEndRegistry.Record, actual: RealmEndRegistry.Record?) {
        actual!!
        assertEquals(expected.realmId, actual.realmId)
        assertContentEquals(expected.masterPublicKey, actual.masterPublicKey)
        assertEquals(expected.deletedAt, actual.deletedAt)
        assertContentEquals(expected.signature, actual.signature)
        assertEquals(expected.erasesAt, actual.erasesAt)
        assertEquals(expected.state, actual.state)
        assertEquals(expected.cancelledThrough, actual.cancelledThrough)
        assertEquals(expected.erasedAt, actual.erasedAt)
    }

    private fun bothStores(block: (RealmEndRegistry) -> Unit) {
        RelayDatabase("jdbc:sqlite:${dbFile.absolutePath}").use { block(SqliteRealmEndStore(it)) }
        block(RealmEndStore())
    }

    @Test
    fun aRecordRoundTrips_andIsReplacedInPlace() = bothStores { store ->
        assertNull(store.get("realm-a"))
        store.put(record())
        assertSame(record(), store.get("realm-a"))

        val cancelled = record(state = State.CANCELLED, through = 5L)
        store.put(cancelled)
        assertSame(cancelled, store.get("realm-a"))

        val erased = record(state = State.ERASED, through = 5L, erasedAt = 20L)
        store.put(erased)
        assertSame(erased, store.get("realm-a"))
    }

    @Test
    fun onlyAHoldingRecordPastItsHoldIsDue() = bothStores { store ->
        store.put(record(erasesAt = 10L))
        assertEquals(emptyList(), store.dueForErasure(9L))
        assertEquals(listOf("realm-a"), store.dueForErasure(10L).map { it.realmId })
        store.put(record(state = State.CANCELLED, erasesAt = 10L, through = 5L))
        assertEquals(emptyList(), store.dueForErasure(100L))
        store.put(record(state = State.ERASED, erasesAt = 10L, erasedAt = 11L))
        assertEquals(emptyList(), store.dueForErasure(100L))
    }

    @Test
    fun aRecordSurvivesARestart() {
        RelayDatabase("jdbc:sqlite:${dbFile.absolutePath}").use { SqliteRealmEndStore(it).put(record()) }
        RelayDatabase("jdbc:sqlite:${dbFile.absolutePath}").use { db ->
            assertSame(record(), SqliteRealmEndStore(db).get("realm-a"))
            assertEquals(1, SqliteRealmEndStore(db).dueForErasure(10L).size)
        }
    }
}
