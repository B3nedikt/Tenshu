package app.tenshu.ui.map

import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The consent and lifecycle rules of the live Apple map, against a fake view: nothing contacts Apple. */
class AppleLiveMapControllerTest {

    private class FakePort : AppleMapViewPort {
        val created = mutableListOf<Long>()
        val destroyed = mutableListOf<Long>()
        val hiddenCalls = mutableListOf<Pair<Long, Boolean>>()
        val frames = mutableListOf<AppleMapFrame>()
        val darkCalls = mutableListOf<Boolean>()
        var createdHidden: Boolean? = null
        var failCreate = false
        var failedIds = mutableSetOf<Long>()
        private var next = 1L

        override fun create(windowHandle: Long, scene: AppleMapScene, dark: Boolean, hidden: Boolean, frame: AppleMapFrame): Long? {
            if (failCreate) return null
            createdHidden = hidden
            return next++.also(created::add)
        }

        override fun setFrame(id: Long, frame: AppleMapFrame) { frames += frame }
        override fun setHidden(id: Long, hidden: Boolean) { hiddenCalls += id to hidden }
        override fun setDark(id: Long, dark: Boolean) { darkCalls += dark }
        override fun hasFailed(id: Long) = id in failedIds
        override fun destroy(id: Long) { destroyed += id }
    }

    private val scene = AppleMapScene(listOf(43.76, 43.77), listOf(11.25, 11.26), 0x2F6FEB)
    private val frame = AppleMapFrame(0.0, 56.0, 800.0, 600.0)

    private fun inputs(
        elected: Boolean = true,
        handle: Long = 42L,
        scene: AppleMapScene = this.scene,
        frame: AppleMapFrame? = this.frame,
        covered: Boolean = false,
        dark: Boolean = false,
    ) = AppleMapInputs(elected, handle, scene, frame, covered, dark)

    @Test
    fun noViewIsEverCreatedWithoutAnElection() {
        val port = FakePort()
        val controller = AppleLiveMapController(port)
        repeat(3) { controller.sync(inputs(elected = false)) }
        assertTrue(port.created.isEmpty())
        assertFalse(controller.hasView)
    }

    @Test
    fun revokingDestroysTheViewOnTheNextPass() {
        val port = FakePort()
        val controller = AppleLiveMapController(port)
        controller.sync(inputs())
        assertEquals(listOf(1L), port.created)

        controller.sync(inputs(elected = false))

        assertEquals(listOf(1L), port.destroyed)
        assertFalse(controller.hasView)
    }

    @Test
    fun leavingDestroysTheViewExactlyOnce() {
        val port = FakePort()
        val controller = AppleLiveMapController(port)
        controller.sync(inputs())
        controller.tearDown()
        controller.tearDown()
        assertEquals(listOf(1L), port.destroyed)
    }

    @Test
    fun noViewBeforeTheSurfaceAndWindowExist() {
        val port = FakePort()
        val controller = AppleLiveMapController(port)
        controller.sync(inputs(frame = null))
        controller.sync(inputs(frame = AppleMapFrame(0.0, 0.0, 0.0, 0.0)))
        controller.sync(inputs(handle = 0L))
        assertTrue(port.created.isEmpty())
        assertFalse(controller.failed, "a window still being built is not a failure")
    }

    @Test
    fun aDialogHidesTheViewAndClosingItShowsItAgain() {
        val port = FakePort()
        val controller = AppleLiveMapController(port)
        controller.sync(inputs())
        controller.sync(inputs(covered = true))
        controller.sync(inputs(covered = true))
        controller.sync(inputs(covered = false))
        assertEquals(listOf(1L to true, 1L to false), port.hiddenCalls)
    }

    @Test
    fun aViewCreatedWhileCoveredStartsHidden() {
        val port = FakePort()
        AppleLiveMapController(port).sync(inputs(covered = true))
        assertEquals(true, port.createdHidden)
    }

    @Test
    fun aLostFrameHidesTheViewRatherThanLeavingItOverOtherContent() {
        val port = FakePort()
        val controller = AppleLiveMapController(port)
        controller.sync(inputs())
        controller.sync(inputs(frame = AppleMapFrame(0.0, 0.0, 0.0, 0.0)))
        assertEquals(listOf(1L to true), port.hiddenCalls)
    }

    @Test
    fun aFailedCreateIsFinalAndNeverRetriesAgainstApple() {
        val port = FakePort().apply { failCreate = true }
        val controller = AppleLiveMapController(port)
        controller.sync(inputs())
        assertTrue(controller.failed)
        port.failCreate = false
        controller.sync(inputs())
        assertTrue(port.created.isEmpty())
    }

    /** A map that did not load is removed and made again after a wait, as the places map's is. */
    @Test
    fun aMapThatDidNotLoadIsMadeAgainAfterAWait() {
        val port = FakePort()
        var now = 0L
        val controller = AppleLiveMapController(port, nowMs = { now })
        controller.sync(inputs())
        port.failedIds += 1L
        controller.sync(inputs())
        controller.sync(inputs())
        assertFalse(controller.failed)
        assertTrue(controller.retrying)
        assertEquals(listOf(1L), port.destroyed)
        assertEquals(listOf(1L), port.created, "no new view before the wait is over")

        now = AppleMapRetry.DELAYS_MS.first()
        controller.sync(inputs())
        assertEquals(listOf(1L, 2L), port.created)
        assertFalse(controller.retrying)
    }

    /** ⚠⚠ Bounded: never a loop against Apple. */
    @Test
    fun afterTheLastTryANativeFailureStaysFailed() {
        val port = FakePort()
        var now = 0L
        val controller = AppleLiveMapController(port, nowMs = { now })
        controller.sync(inputs())
        repeat(AppleMapRetry.DELAYS_MS.size + 3) {
            port.failedIds += port.created
            controller.sync(inputs())
            now += AppleMapRetry.DELAYS_MS.last()
            controller.sync(inputs())
        }
        assertTrue(controller.failed)
        assertEquals(1 + AppleMapRetry.DELAYS_MS.size, port.created.size)
        assertEquals(port.created, port.destroyed)
    }

    /** Revoking while a failed map waits for its next try leaves nothing to come back. */
    @Test
    fun revokingWhileWaitingMakesNoView() {
        val port = FakePort()
        var now = 0L
        val controller = AppleLiveMapController(port, nowMs = { now })
        controller.sync(inputs())
        port.failedIds += 1L
        controller.sync(inputs())
        now = AppleMapRetry.DELAYS_MS.last()
        controller.sync(inputs(elected = false))
        assertEquals(listOf(1L), port.created)
    }

    @Test
    fun aNewRouteIsANewMap() {
        val port = FakePort()
        val controller = AppleLiveMapController(port)
        controller.sync(inputs())
        controller.sync(inputs(scene = scene.copy(rgb = 0xFF0000)))
        assertEquals(listOf(1L), port.destroyed)
        assertEquals(listOf(1L, 2L), port.created)
    }

    @Test
    fun boundsAndThemeFollowWithoutRecreating() {
        val port = FakePort()
        val controller = AppleLiveMapController(port)
        controller.sync(inputs())
        val moved = frame.copy(width = 500.0)
        controller.sync(inputs(frame = moved, dark = true))
        controller.sync(inputs(frame = moved, dark = true))
        assertEquals(listOf(moved), port.frames)
        assertEquals(listOf(true), port.darkCalls)
        assertEquals(listOf(1L), port.created)
    }

    @Test
    fun theEngineChoiceHonoursElectionAndSurface() {
        fun engine(elected: Boolean, snapshot: Boolean, live: Boolean, inline: Boolean) =
            desktopRouteEngine(elected, snapshot, live, if (inline) 200.dp else null)

        assertEquals(DesktopRouteEngine.Default, engine(elected = false, snapshot = true, live = true, inline = false))
        assertEquals(DesktopRouteEngine.Default, engine(elected = false, snapshot = true, live = true, inline = true))
        assertEquals(DesktopRouteEngine.AppleLiveView, engine(elected = true, snapshot = true, live = true, inline = false))
        assertEquals(DesktopRouteEngine.AppleSnapshot, engine(elected = true, snapshot = true, live = true, inline = true))
        assertEquals(DesktopRouteEngine.Default, engine(elected = true, snapshot = true, live = false, inline = false))
        assertEquals(DesktopRouteEngine.Default, engine(elected = true, snapshot = false, live = true, inline = true))
    }

    @Test
    fun onlyASecondSemanticsOwnerMeansSomethingIsAboveTheContent() {
        assertFalse(hasComposeLayerAbove(0))
        assertFalse(hasComposeLayerAbove(1))
        assertTrue(hasComposeLayerAbove(2))
    }
}
