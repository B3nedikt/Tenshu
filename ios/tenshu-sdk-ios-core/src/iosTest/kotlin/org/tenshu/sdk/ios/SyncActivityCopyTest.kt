package org.tenshu.sdk.ios

import org.tenshu.sync.common.SyncActivity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The capsule as data for Swift to translate ([SyncActivitySurface.observeCopy]): each activity
 * gets the key Swift's `SyncActivityWords` switches on, and the English it falls back to.
 */
class SyncActivityCopyTest {

    @Test
    fun idleHasNoCopy() {
        assertNull(SyncActivitySurface.copy(SyncActivity.Idle))
    }

    @Test
    fun catchingUpIsSyncing() {
        val copy = SyncActivitySurface.copy(SyncActivity.CatchingUp)
        assertEquals(
            SyncActivityCopy("syncing", null, null, "Syncing…", "Syncing with your other devices"),
            copy,
        )
    }

    @Test
    fun uploadingWithACountCarriesBothFigures() {
        val copy = SyncActivitySurface.copy(SyncActivity.Uploading(SyncActivity.Progress(completed = 27, total = 40)))
        assertEquals(
            SyncActivityCopy("uploading_count", 27, 40, "Uploading 27 of 40", "Uploading to your other devices"),
            copy,
        )
    }

    @Test
    fun uploadingWithoutACountHasNoFigures() {
        val copy = SyncActivitySurface.copy(SyncActivity.Uploading(null))
        assertEquals(
            SyncActivityCopy("uploading", null, null, "Uploading…", "Uploading to your other devices"),
            copy,
        )
    }
}
