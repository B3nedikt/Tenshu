package org.tenshu.core.common.delegate

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `ios-standalone-first-launch.md` §4.3: the claim on minting this phone's realm. */
class StandaloneClaimTest {

    private class FakeStore : ClaimStore {
        var item: String? = null
        var failing = false
        /** Runs once, right after the next read returns: another app acting between two of ours. */
        var afterRead: (() -> Unit)? = null
        override fun add(value: String): Boolean? = when {
            failing -> null
            item != null -> false
            else -> { item = value; true }
        }
        override fun read(): String? = item.also { afterRead?.let { act -> afterRead = null; act() } }
        override fun delete() { item = null }
    }

    private var clock = 1_000_000L
    private var counter = 0

    private fun logic(store: FakeStore) = ClaimLogic(store, now = { clock }, nonce = { "n${counter++}" })

    @Test
    fun theFirstAppTakesTheClaimAndASecondIsRefused() {
        val store = FakeStore()
        val first = assertNotNull(logic(store).take())
        assertNull(logic(store).take(), "a live claim is never shared")
        assertTrue(logic(store).stillHeld(first))
    }

    @Test
    fun aStaleClaimIsTakenOverAndItsOldHolderSeesItLost() {
        val store = FakeStore()
        val old = assertNotNull(logic(store).take())
        clock += StandaloneClaim.STALE_AFTER_MS + 1
        val fresh = assertNotNull(logic(store).take(), "a dead app's claim is taken over")
        assertFalse(logic(store).stillHeld(old), "the suspended claimant finds its claim gone")
        assertTrue(logic(store).stillHeld(fresh))
    }

    @Test
    fun aClaimJustUnderTheLimitIsStillLive() {
        val store = FakeStore()
        assertNotNull(logic(store).take())
        clock += StandaloneClaim.STALE_AFTER_MS - 1
        assertNull(logic(store).take())
    }

    @Test
    fun anUnreadableStampIsStale() {
        val store = FakeStore().also { it.item = "garbage" }
        assertNotNull(logic(store).take())
    }

    @Test
    fun releaseLeavesAClaimItNoLongerHolds() {
        val store = FakeStore()
        val old = assertNotNull(logic(store).take())
        clock += StandaloneClaim.STALE_AFTER_MS + 1
        val fresh = assertNotNull(logic(store).take())
        logic(store).release(old)
        assertEquals(fresh.value, store.item, "the old holder never removes the new holder's claim")
        logic(store).release(fresh)
        assertNull(store.item)
    }

    @Test
    fun aTakeoverThatLostTheRaceNeverDeletesTheWinnersClaim() {
        val store = FakeStore()
        assertNotNull(logic(store).take())
        clock += StandaloneClaim.STALE_AFTER_MS + 1
        // Between our read of the stale claim and our delete, another app takes it over.
        store.afterRead = { store.item = "winner|$clock" }
        assertNull(logic(store).take(), "the stale claim we read is no longer the one on record")
        assertEquals("winner|$clock", store.item, "the winner's claim is untouched")
    }

    @Test
    fun aClaimIsLiveUntilReleasedOrStale() {
        val store = FakeStore()
        assertTrue(!logic(store).isLive())
        val held = assertNotNull(logic(store).take())
        assertTrue(logic(store).isLive())
        clock += StandaloneClaim.STALE_AFTER_MS + 1
        assertTrue(!logic(store).isLive(), "a dead app's claim holds nothing up")
        clock -= StandaloneClaim.STALE_AFTER_MS + 1
        logic(store).release(held)
        assertTrue(!logic(store).isLive())
    }

    @Test
    fun aKeychainThatFailsGivesNoClaim() {
        val store = FakeStore().also { it.failing = true }
        assertNull(logic(store).take())
    }
}
