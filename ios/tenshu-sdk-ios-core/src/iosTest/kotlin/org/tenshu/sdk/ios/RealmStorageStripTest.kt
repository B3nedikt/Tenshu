package org.tenshu.sdk.ios

import app.tenshu.reachability.SuiteSyncProblem
import app.tenshu.reachability.UnreachableReason
import app.tenshu.reachability.evaluateSuiteSyncProblem
import org.tenshu.sync.SyncHealthStatus
import org.tenshu.storage.common.RealmStorageState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `suite-sync-status.md` SS-1b: what iOS's sync strip says for each problem. */
class RealmStorageStripTest {

    /** ⚠⚠ The 2026-11-12 state: a device the relay no longer accepts, said in the app, with a way out. */
    @Test
    fun aDeviceTheRelayNoLongerAccepts_isSaid_asAnError_withOpenControl() {
        val text = assertNotNull(stripText(SuiteSyncProblem.DeviceUnrecognized))
        assertTrue(text.startsWith("This device isn't connected to your account any more"), text)
        assertTrue(text.contains("Don't use Forget this device first"), text)
        assertTrue(stripIsError(SuiteSyncProblem.DeviceUnrecognized))
        assertEquals("Open Control", stripActionLabel(SuiteSyncProblem.DeviceUnrecognized))
    }

    /** `ios-standalone-first-launch.md` §4.5: a phone an app set up, with no Control to sell storage. */
    @Test
    fun noPlanWithNoControl_saysThisIphoneOnly_andOffersControl_neverStorage() {
        val copy = assertNotNull(stripCopy(SuiteSyncProblem.NoPlan, controlInstalled = false))
        assertEquals(THIS_IPHONE_ONLY, copy.key)
        assertTrue(copy.text.startsWith("Saved on this iPhone only."), copy.text)
        assertEquals("Get Tenshu Control", copy.actionLabel)
        assertFalse(stripIsError(SuiteSyncProblem.NoPlan), "still information, not a fault")
        // With Control there, the plan is what is missing.
        assertEquals("no_plan", stripCopy(SuiteSyncProblem.NoPlan, controlInstalled = true)?.key)
        // Every other problem reads the same either way.
        for (problem in listOf(SuiteSyncProblem.Offline, SuiteSyncProblem.StorageFull(null), SuiteSyncProblem.Locked)) {
            assertEquals(stripCopy(problem)?.key, stripCopy(problem, controlInstalled = false)?.key, "$problem")
        }
        assertNull(stripCopy(SuiteSyncProblem.None, controlInstalled = false))
    }

    /** `ios-standalone-first-launch.md` §9.14: the standalone notice can be closed, and nothing else can. */
    @Test
    fun onlyTheStandaloneNotice_canBeClosed_andClosedIsSilence() {
        assertTrue(assertNotNull(stripCopy(SuiteSyncProblem.NoPlan, controlInstalled = false)).dismissible)
        assertNull(stripCopy(SuiteSyncProblem.NoPlan, controlInstalled = false, standaloneNoticeClosed = true))

        // ⚠⚠ A closed notice silences no problem: with Control installed, no plan is said again.
        val problems = listOf(
            SuiteSyncProblem.NoPlan,
            SuiteSyncProblem.Locked,
            SuiteSyncProblem.DeviceUnrecognized,
            SuiteSyncProblem.StorageFull(null),
            SuiteSyncProblem.NeedsAttention,
            SuiteSyncProblem.Offline,
        )
        for (problem in problems) {
            val copy = assertNotNull(stripCopy(problem, controlInstalled = true, standaloneNoticeClosed = true), "$problem")
            assertFalse(copy.dismissible, "$problem")
        }
        for (problem in problems - SuiteSyncProblem.NoPlan) {
            val copy = assertNotNull(stripCopy(problem, controlInstalled = false, standaloneNoticeClosed = true), "$problem")
            assertFalse(copy.dismissible, "$problem")
        }
    }

    @Test
    fun everyProblem_hasWords_andNoneOrControlHasNone() {
        val problems = listOf(
            SuiteSyncProblem.Locked,
            SuiteSyncProblem.DeviceUnrecognized,
            SuiteSyncProblem.NoPlan,
            SuiteSyncProblem.StorageFull(RealmStorageState.Full(10, 10)),
            SuiteSyncProblem.StorageFull(null),
            SuiteSyncProblem.NeedsAttention,
            SuiteSyncProblem.Offline,
        )
        for (problem in problems) assertNotNull(stripText(problem), "$problem")
        assertNull(stripText(SuiteSyncProblem.None))
        // Control's banner is each Swift root's own; this strip never repeats it.
        assertNull(stripText(SuiteSyncProblem.Control(UnreachableReason.Transport)))
    }

    /**
     * `core-schema-fence-relaxation.md` §4.16: a held service of this app is said on the strip, as
     * information with no button, and ranks where the fence does: below locked, above storage.
     */
    @Test
    fun aHeldServiceOfThisApp_isSaid_withoutAButton_andNoneIsSilent() {
        assertNull(heldReason(emptyList()))
        val reason = assertNotNull(heldReason(listOf("tenshu/calendar/service")))
        val held = evaluateSuiteSyncProblem(reason, connectivity = null, storage = RealmStorageState.NoPlan)

        val copy = assertNotNull(stripCopy(held))
        assertEquals(WAITING_FOR_UPDATE, copy.key)
        assertTrue(copy.text.startsWith("Update this app to get everything."), copy.text)
        assertNull(copy.actionLabel)
        assertFalse(stripIsError(held))
        assertEquals(
            "locked",
            stripCopy(evaluateSuiteSyncProblem(reason, SyncHealthStatus.CONNECTIVITY_LOCKED, RealmStorageState.Ok))?.key,
        )
    }

    /**
     * A fenced realm is said on the strip too, in the fence's words and not the hold's, and wins
     * over a hold: nothing arrives at all.
     */
    @Test
    fun aFencedRealm_isSaid_inItsOwnWords_andOutranksAHold() {
        assertNull(behindReason(fenced = emptyList(), held = emptyList()))
        val held = listOf("tenshu/calendar/service")
        assertEquals(heldReason(held), behindReason(fenced = emptyList(), held = held))
        val reason = assertNotNull(behindReason(fenced = listOf("tenshu/file/service"), held = held))
        val fenced = evaluateSuiteSyncProblem(reason, connectivity = null, storage = RealmStorageState.NoPlan)

        val copy = assertNotNull(stripCopy(fenced))
        assertEquals(NEEDS_UPDATE, copy.key)
        assertTrue(copy.text.startsWith("Update this app to keep syncing."), copy.text)
        assertNull(copy.actionLabel)
        assertEquals(
            "locked",
            stripCopy(evaluateSuiteSyncProblem(reason, SyncHealthStatus.CONNECTIVITY_LOCKED, RealmStorageState.Ok))?.key,
        )
    }

    /** Offline and locked recover without a fault; no plan is not an error either. */
    @Test
    fun tones_andButtons() {
        assertFalse(stripIsError(SuiteSyncProblem.Offline))
        assertFalse(stripIsError(SuiteSyncProblem.Locked))
        assertFalse(stripIsError(SuiteSyncProblem.NoPlan))
        assertTrue(stripIsError(SuiteSyncProblem.StorageFull(null)))
        assertNull(stripActionLabel(SuiteSyncProblem.Offline), "offline recovers by itself")
        assertEquals("Set up storage", stripActionLabel(SuiteSyncProblem.NoPlan))
        assertEquals("Manage storage", stripActionLabel(SuiteSyncProblem.StorageFull(null)))
        assertEquals("Open Control", stripActionLabel(SuiteSyncProblem.Locked))
    }

    /** The figures still show when the storage row has them. */
    @Test
    fun aFullRealmWithFigures_saysHowFull() {
        val text = assertNotNull(stripText(SuiteSyncProblem.StorageFull(RealmStorageState.Full(2_000_000, 2_000_000))))
        assertTrue(text.startsWith("Storage full: "), text)
        assertTrue(text.contains(" of "), text)
    }

    /** The Swift banner words the strip by key, so every worded problem has one, and only those. */
    @Test
    fun everyWordedProblem_hasAKey_andAFullRealmItsFigures() {
        val problems = listOf(
            SuiteSyncProblem.Locked,
            SuiteSyncProblem.DeviceUnrecognized,
            SuiteSyncProblem.NoPlan,
            SuiteSyncProblem.StorageFull(RealmStorageState.Full(10, 10)),
            SuiteSyncProblem.StorageFull(null),
            SuiteSyncProblem.NeedsAttention,
            SuiteSyncProblem.Offline,
            SuiteSyncProblem.None,
            SuiteSyncProblem.Control(UnreachableReason.Transport),
        )
        for (problem in problems) {
            val copy = stripCopy(problem)
            assertEquals(stripText(problem) == null, copy == null, "$problem")
            if (copy != null) {
                assertEquals(stripText(problem), copy.text)
                assertEquals(stripActionLabel(problem), copy.actionLabel)
            }
        }
        assertEquals(6, problems.mapNotNull(::stripKey).toSet().size, "one key per sentence")
        val full = assertNotNull(stripCopy(SuiteSyncProblem.StorageFull(RealmStorageState.Full(2_000_000, 2_000_000))))
        assertNotNull(full.used); assertNotNull(full.limit)
        val unknown = assertNotNull(stripCopy(SuiteSyncProblem.StorageFull(null)))
        assertNull(unknown.used); assertNull(unknown.limit)
    }
}
