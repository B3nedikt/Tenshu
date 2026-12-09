package org.tenshu.sync.relay.storage

import java.io.File
import org.tenshu.sync.relay.mailbox.MembershipRegistry
import org.tenshu.sync.relay.mailbox.MembershipStore
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The floor a stop must clear (`shared-realm-lifecycle.md` §6.2): the newest capability of a member **currently**
 * admitted. A revoked member's capability no longer counts, and the SQLite and in-memory stores agree.
 */
class AdmittedCapabilityFloorTest {

    private val dbFile = File.createTempFile("relay-cap-floor", ".db")

    @AfterTest
    fun teardown() {
        dbFile.delete()
        File("${dbFile.absolutePath}-wal").delete()
        File("${dbFile.absolutePath}-shm").delete()
    }

    private fun bothStores(block: (MembershipRegistry) -> Unit) {
        RelayDatabase("jdbc:sqlite:${dbFile.absolutePath}").use { block(SqliteMembershipStore(it)) }
        block(MembershipStore())
    }

    @Test
    fun theFloorIsTheNewestCurrentlyAdmittedCapability() = bothStores { store ->
        val a = ByteArray(32) { 1 }
        val b = ByteArray(32) { 2 }
        assertNull(store.newestAdmittedCapability("realm", unknownAt = 0L))

        store.recordAdmission("realm", a, "dev-a")
        store.recordAdmittedCapability("realm", a, 100L)
        store.recordAdmission("realm", b, "dev-b")
        store.recordAdmittedCapability("realm", b, 300L)
        store.recordAdmittedCapability("realm", b, 200L)
        store.recordAdmission("other", a, "dev-x")
        store.recordAdmittedCapability("other", a, 999L)

        assertEquals(300L, store.newestAdmittedCapability("realm", unknownAt = 0L), "the newest, never lowered, of this realm only")

        store.clearAdmissions("realm", b)
        assertEquals(100L, store.newestAdmittedCapability("realm", unknownAt = 0L), "a revoked member no longer counts")
    }

    /**
     * ⚠⚠ Codex: a row an older relay image inserted (no capability column, or a rollback) has no floor of its own. It
     * counts as [unknownAt], pinned on first read so it never moves, and a capability recorded later still raises it.
     */
    @Test
    fun anAdmissionWithNoCapability_isPinnedAtTheFirstRead() = bothStores { store ->
        val legacy = ByteArray(32) { 7 }
        store.recordAdmission("legacy", legacy, "dev-l")

        assertEquals(500L, store.newestAdmittedCapability("legacy", unknownAt = 500L))
        assertEquals(500L, store.newestAdmittedCapability("legacy", unknownAt = 900L), "pinned, not moved")

        store.recordAdmittedCapability("legacy", legacy, 800L)
        assertEquals(800L, store.newestAdmittedCapability("legacy", unknownAt = 900L))
    }
}
