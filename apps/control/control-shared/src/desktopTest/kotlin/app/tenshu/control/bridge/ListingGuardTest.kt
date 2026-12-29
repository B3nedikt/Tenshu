package app.tenshu.control.bridge

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A listing that would remove most of what was shown is held back until it says so again (`desktop-macos-integration.md` §6e). */
class ListingGuardTest {
    private var now = 1_000L
    private val guard = ListingGuard { now }
    private val shown = (1..40).map { "/f$it" }

    @Test
    fun anEmptyListingIsHeldBack_andBelievedOnceItSaysSoAgainLater() {
        assertTrue(guard.distrusts("realm", shown, emptySet()))
        now += ListingGuard.CONFIRM_MILLIS - 1
        assertTrue(guard.distrusts("realm", shown, emptySet()), "still inside the wait")
        now += 1
        assertFalse(guard.distrusts("realm", shown, emptySet()), "the same answer after the wait is what the realm holds")
    }

    @Test
    fun aListingThatIsWholeAgain_startsTheWaitOver() {
        assertTrue(guard.distrusts("realm", shown, emptySet()))
        now += ListingGuard.CONFIRM_MILLIS / 2
        assertFalse(guard.distrusts("realm", shown, shown.toSet()))
        now += ListingGuard.CONFIRM_MILLIS
        assertTrue(guard.distrusts("realm", shown, emptySet()), "a second emptiness is not confirmed by the first")
    }

    @Test
    fun aPartialListingIsHeldBackToo_butOrdinaryRemovalsAreNot() {
        assertTrue(guard.distrusts("realm", shown, shown.take(19).toSet()), "more than half gone")
        assertFalse(guard.distrusts("other", shown, shown.take(20).toSet()), "half is not more than half")
        assertFalse(guard.distrusts("few", shown.take(10), emptySet()), "ten or fewer are removed at once, as before")
        assertFalse(guard.distrusts("moved", shown, shown.drop(5).toSet() + (1..5).map { "/g$it" }))
    }

    @Test
    fun eachScopeWaitsOnItsOwn() {
        assertTrue(guard.distrusts("folder:/a", shown, emptySet()))
        now += ListingGuard.CONFIRM_MILLIS
        assertTrue(guard.distrusts("folder:/b", shown, emptySet()), "another folder's wait does not confirm this one")
        assertFalse(guard.distrusts("folder:/a", shown, emptySet()))
    }
}
