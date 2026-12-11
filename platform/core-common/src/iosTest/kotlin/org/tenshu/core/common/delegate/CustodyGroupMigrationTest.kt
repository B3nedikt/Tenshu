package org.tenshu.core.common.delegate

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

// `ios-standalone-first-launch.md` §4.2 (S1): Control's custody bucket moves from its private
// Keychain group into the shared first-party group by copy, verify, then delete. What these pin:
// nothing is deleted unless every copy verified, a kill at any point leaves a state the next run
// finishes, and anything short of a finished move answers the pre-move behaviour (no group).
class CustodyGroupMigrationTest {

    private val service = "svc"
    private val private = "TEAM.app.tenshu.control.ios"
    private val shared = "TEAM.app.tenshu.shared"

    /** Items keyed by (group, account). Knobs to fail individual operations. */
    private class FakeKeychain : GroupedKeychain {
        val items = linkedMapOf<Pair<String, String>, ByteArray>()
        var writable: (group: String, account: String) -> Boolean = { _, _ -> true }
        var corruptWrites = false
        var listFails = false
        var deletesIgnored: Set<String> = emptySet()
        /** The original's group and the shared one are the same group: deleting one deletes both. */
        var aliasDeletes: Pair<String, String>? = null
        /** Writes into the shared group fail once the deletes have started. */
        var failWritesAfterDelete = false
        val deleted = mutableListOf<Pair<String, String>>()

        override fun items(service: String): List<GroupedItem>? =
            if (listFails) null else items.keys.map { (group, account) -> GroupedItem(account, group) }

        override fun read(service: String, account: String, accessGroup: String) = items[accessGroup to account]?.copyOf()

        override fun write(service: String, account: String, accessGroup: String, data: ByteArray): Boolean {
            if (!writable(accessGroup, account)) return false
            if (failWritesAfterDelete && deleted.isNotEmpty() && !account.startsWith("__")) return false
            items[accessGroup to account] = if (corruptWrites && !account.startsWith("__")) byteArrayOf(0) else data.copyOf()
            return true
        }

        override fun delete(service: String, account: String, accessGroup: String) {
            if (account in deletesIgnored) return
            deleted += accessGroup to account
            items.remove(accessGroup to account)
            aliasDeletes?.let { (from, to) -> if (accessGroup == from) items.remove(to to account) }
        }
    }

    private fun custody(kc: FakeKeychain) {
        kc.items[private to "secret.owner_id"] = byteArrayOf(1, 2, 3)
        kc.items[private to "plain.device_id"] = byteArrayOf(4)
        kc.items[private to "__wrap_key__"] = ByteArray(32) { it.toByte() }
    }

    private fun run(kc: FakeKeychain) = CustodyGroupMigration(kc).run(service, shared)

    @Test
    fun moves_every_item_and_answers_the_shared_group() {
        val kc = FakeKeychain().also(::custody)
        val before = kc.items.mapKeys { it.key.second }

        val outcome = run(kc)

        assertEquals(shared, outcome.accessGroup)
        assertTrue(kc.items.keys.all { it.first == shared }, "nothing left outside the shared group: ${kc.items.keys}")
        before.forEach { (account, data) -> assertContentEquals(data, kc.items[shared to account]) }
        assertNull(kc.items[shared to "__custody_group_probe__"], "the probe is removed")
    }

    @Test
    fun already_moved_is_a_no_op() {
        val kc = FakeKeychain()
        kc.items[shared to "secret.owner_id"] = byteArrayOf(9)

        val outcome = run(kc)

        assertEquals(shared, outcome.accessGroup)
        assertContentEquals(byteArrayOf(9), kc.items[shared to "secret.owner_id"])
    }

    @Test
    fun a_fresh_device_uses_the_shared_group() {
        assertEquals(shared, run(FakeKeychain()).accessGroup)
    }

    @Test
    fun unwritable_shared_group_keeps_custody_and_answers_no_group() {
        val kc = FakeKeychain().also(::custody)
        kc.writable = { group, _ -> group != shared }
        val before = kc.items.toMap()

        val outcome = run(kc)

        assertNull(outcome.accessGroup)
        assertEquals(before.keys, kc.items.keys)
        assertTrue(kc.deleted.none { it.first == private })
    }

    @Test
    fun one_failed_copy_deletes_nothing() {
        val kc = FakeKeychain().also(::custody)
        kc.writable = { group, account -> !(group == shared && account == "plain.device_id") }

        val outcome = run(kc)

        assertNull(outcome.accessGroup)
        assertTrue(kc.deleted.none { it.first == private }, "no original deleted: ${kc.deleted}")
        assertEquals(3, kc.items.keys.count { it.first == private })
    }

    @Test
    fun a_copy_that_does_not_verify_deletes_nothing() {
        val kc = FakeKeychain().also(::custody)
        kc.corruptWrites = true

        val outcome = run(kc)

        assertNull(outcome.accessGroup)
        assertTrue(kc.deleted.none { it.first == private })
    }

    @Test
    fun a_failed_listing_moves_nothing() {
        val kc = FakeKeychain().also(::custody)
        kc.listFails = true

        assertNull(run(kc).accessGroup)
        assertEquals(3, kc.items.keys.count { it.first == private })
    }

    @Test
    fun a_kill_after_some_copies_is_finished_by_the_next_run_from_the_originals() {
        val kc = FakeKeychain().also(::custody)
        // A previous run copied one item and died. Its copy is stale relative to the original
        // (written afterwards by the old build): the original is the source of truth.
        kc.items[shared to "secret.owner_id"] = byteArrayOf(7, 7)

        val outcome = run(kc)

        assertEquals(shared, outcome.accessGroup)
        assertContentEquals(byteArrayOf(1, 2, 3), kc.items[shared to "secret.owner_id"])
        assertTrue(kc.items.keys.all { it.first == shared })
    }

    @Test
    fun originals_that_survive_the_delete_answer_no_group_until_the_next_run() {
        val kc = FakeKeychain().also(::custody)
        kc.deletesIgnored = setOf("plain.device_id")

        val first = run(kc)

        assertNull(first.accessGroup, "a remaining original means reads must still match any group")
        assertContentEquals(kc.items[private to "plain.device_id"], kc.items[shared to "plain.device_id"])

        kc.deletesIgnored = emptySet()
        assertEquals(shared, run(kc).accessGroup)
        assertTrue(kc.items.keys.all { it.first == shared })
    }

    @Test
    fun a_copy_the_delete_took_with_it_is_restored_from_the_verified_bytes() {
        val kc = FakeKeychain().also(::custody)
        kc.aliasDeletes = private to shared
        val before = kc.items.mapKeys { it.key.second }

        val outcome = run(kc)

        assertEquals(shared, outcome.accessGroup)
        before.forEach { (account, data) -> assertContentEquals(data, kc.items[shared to account], account) }
    }

    @Test
    fun a_lost_copy_that_cannot_be_restored_answers_no_group() {
        val kc = FakeKeychain().also(::custody)
        kc.aliasDeletes = private to shared
        kc.failWritesAfterDelete = true

        assertNull(run(kc).accessGroup)
    }
}
