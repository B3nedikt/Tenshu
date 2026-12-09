package app.tenshu.ui.map.desktop

import app.tenshu.macos.MacScrollMonitor
import kotlin.math.abs
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val BEGAN = 1L
private const val CHANGED = 4L
private const val ENDED = 8L
private const val MAY_BEGIN = 32L

class TrackpadScrollRouterTest {
    private fun TrackpadScrollRouter.gesture(
        phase: Long = 0L,
        momentum: Long = 0L,
        precise: Boolean = true,
        zoomModifier: Boolean = false,
    ) = route(precise, phase, momentum, zoomModifier)

    @Test
    fun `a notched wheel keeps zooming`() {
        val router = TrackpadScrollRouter()
        assertEquals(ScrollRoute.Library, router.gesture(precise = false))
        assertEquals(ScrollClaim.None, router.claim())
    }

    @Test
    fun `imprecise deltas zoom even if a phase is reported`() {
        assertEquals(ScrollRoute.Library, TrackpadScrollRouter().gesture(phase = BEGAN, precise = false))
    }

    @Test
    fun `a smooth mouse with precise deltas and no phase keeps zooming`() {
        val router = TrackpadScrollRouter()
        assertEquals(ScrollRoute.Library, router.gesture())
        assertEquals(ScrollClaim.None, router.claim())
    }

    @Test
    fun `a gesture waits for the map to claim it and then pans through momentum`() {
        val router = TrackpadScrollRouter()
        assertEquals(ScrollRoute.Await, router.gesture(phase = BEGAN))
        assertEquals(ScrollClaim.Started, router.claim())
        assertEquals(ScrollRoute.Pan, router.gesture(phase = CHANGED))
        assertEquals(ScrollRoute.Pan, router.gesture(phase = ENDED))
        assertEquals(ScrollRoute.Pan, router.gesture(momentum = BEGAN))
        assertEquals(ScrollRoute.Pan, router.gesture(momentum = CHANGED))
        assertEquals(ScrollRoute.Pan, router.gesture(momentum = ENDED))
    }

    @Test
    fun `a gesture nothing claimed never pans`() {
        val router = TrackpadScrollRouter()
        router.gesture(phase = BEGAN)
        assertEquals(ScrollRoute.Await, router.gesture(phase = CHANGED))
        assertEquals(ScrollRoute.Await, router.gesture(momentum = CHANGED))
    }

    @Test
    fun `resting fingers start a gesture`() {
        assertEquals(ScrollRoute.Await, TrackpadScrollRouter().gesture(phase = MAY_BEGIN))
    }

    @Test
    fun `a claim is only a start once`() {
        val router = TrackpadScrollRouter()
        router.gesture(phase = BEGAN)
        router.claim()
        assertEquals(ScrollClaim.Consume, router.claim())
    }

    @Test
    fun `a new gesture must be claimed again`() {
        val router = TrackpadScrollRouter()
        router.gesture(phase = BEGAN)
        router.claim()
        assertEquals(ScrollRoute.Await, router.gesture(phase = BEGAN))
    }

    @Test
    fun `command or option at the start keeps zoom for the whole gesture`() {
        val router = TrackpadScrollRouter()
        assertEquals(ScrollRoute.Library, router.gesture(phase = BEGAN, zoomModifier = true))
        assertEquals(ScrollClaim.None, router.claim())
        assertEquals(ScrollRoute.Library, router.gesture(phase = CHANGED, zoomModifier = false))
    }

    @Test
    fun `the tail of a gesture from before this map neither pans nor zooms`() {
        val router = TrackpadScrollRouter()
        assertEquals(ScrollRoute.Tail, router.gesture(momentum = CHANGED))
        assertEquals(ScrollClaim.Consume, router.claim())
        assertEquals(ScrollRoute.Tail, router.gesture(momentum = CHANGED))
    }

    @Test
    fun `a late tail with a modifier stays with the library`() {
        assertEquals(ScrollRoute.Library, TrackpadScrollRouter().gesture(momentum = CHANGED, zoomModifier = true))
    }

    @Test
    fun `a wheel event clears a held gesture`() {
        val router = TrackpadScrollRouter()
        router.gesture(phase = BEGAN)
        router.claim()
        assertEquals(ScrollRoute.Library, router.gesture(precise = false))
        assertEquals(ScrollClaim.None, router.claim())
    }
}

class PannedCenterTest {
    @Test
    fun `content moving down and right moves the centre north and west`() {
        val next = assertNotNull(pannedCenter(43.77, 11.25, 14.0, 10.0, 10.0))
        assertTrue(next.latitude > 43.77)
        assertTrue(next.longitude < 11.25)
    }

    @Test
    fun `a pan is one to one with content at this zoom`() {
        val zoom = 14.0
        val dx = 37.0
        val dy = -21.0
        val next = assertNotNull(pannedCenter(43.77, 11.25, zoom, dx, dy))
        val world = WORLD_DP * 2.0.pow(zoom)
        assertEquals(-dx, (mercatorX(next.longitude) - mercatorX(11.25)) * world, 1e-6)
        assertEquals(-dy, (mercatorY(next.latitude) - mercatorY(43.77)) * world, 1e-6)
    }

    @Test
    fun `longitude wraps across the antimeridian`() {
        val next = assertNotNull(pannedCenter(0.0, 179.99, 10.0, -100.0, 0.0))
        assertTrue(next.longitude < -179.0, "was ${next.longitude}")
    }

    @Test
    fun `latitude stops at the mercator limit`() {
        val north = assertNotNull(pannedCenter(85.0, 0.0, 2.0, 0.0, 1e7))
        val south = assertNotNull(pannedCenter(-85.0, 0.0, 2.0, 0.0, -1e7))
        assertTrue(abs(north.latitude - 85.0511) < 0.001, "was ${north.latitude}")
        assertTrue(abs(south.latitude + 85.0511) < 0.001, "was ${south.latitude}")
    }

    @Test
    fun `the same screen distance covers less latitude toward the pole`() {
        val high = assertNotNull(pannedCenter(70.0, 0.0, 10.0, 0.0, 100.0)).latitude - 70.0
        val low = assertNotNull(pannedCenter(0.0, 0.0, 10.0, 0.0, 100.0)).latitude
        assertTrue(high < low, "high=$high low=$low")
    }

    @Test
    fun `unusable input gives no camera`() {
        for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            assertNull(pannedCenter(bad, 0.0, 10.0, 1.0, 1.0))
            assertNull(pannedCenter(0.0, bad, 10.0, 1.0, 1.0))
            assertNull(pannedCenter(0.0, 0.0, bad, 1.0, 1.0))
            assertNull(pannedCenter(0.0, 0.0, 10.0, bad, 1.0))
            assertNull(pannedCenter(0.0, 0.0, 10.0, 1.0, bad))
        }
    }

    @Test
    fun `a zoom too large for the world size gives no camera`() {
        assertNull(pannedCenter(0.0, 0.0, 5000.0, 1.0, 1.0))
    }

    @Test
    fun `a zoom too small for the world size gives no camera`() {
        assertNull(pannedCenter(0.0, 0.0, -5000.0, 1.0, 1.0))
    }
}

class PanCameraBaseTest {
    @Test
    fun `a stale camera report does not lose earlier movement`() {
        val base = PanCameraBase()
        val first = assertNotNull(base.next(43.0, 11.0, 14.0, 10.0, 0.0))
        // The engine still reports the camera from before the first write.
        val second = assertNotNull(base.next(43.0, 11.0, 14.0, 10.0, 0.0))
        val expected = assertNotNull(pannedCenter(first.latitude, first.longitude, 14.0, 10.0, 0.0))
        assertEquals(expected.longitude, second.longitude, 1e-12)
    }

    @Test
    fun `reset reads the camera again`() {
        val base = PanCameraBase()
        base.next(43.0, 11.0, 14.0, 10.0, 0.0)
        base.reset()
        val next = assertNotNull(base.next(50.0, 20.0, 14.0, 0.0, 0.0))
        assertEquals(50.0, next.latitude, 1e-9)
        assertEquals(20.0, next.longitude, 1e-9)
    }

    @Test
    fun `a zoom change reads the camera again`() {
        val base = PanCameraBase()
        base.next(43.0, 11.0, 14.0, 10.0, 0.0)
        val next = assertNotNull(base.next(50.0, 20.0, 14.5, 0.0, 0.0))
        assertEquals(50.0, next.latitude, 1e-9)
        assertEquals(20.0, next.longitude, 1e-9)
    }

    @Test
    fun `a rejected pan keeps the previous base`() {
        val base = PanCameraBase()
        val first = assertNotNull(base.next(43.0, 11.0, 14.0, 10.0, 0.0))
        assertNull(base.next(43.0, 11.0, 14.0, Double.NaN, 0.0))
        val next = assertNotNull(base.next(43.0, 11.0, 14.0, 0.0, 0.0))
        assertEquals(first.longitude, next.longitude, 1e-12)
    }
}

class MacTrackpadPanTest {
    private val window = 77L

    private fun sample(
        windowHandle: Long = window,
        precise: Boolean = true,
        phase: Long = BEGAN,
        momentum: Long = 0L,
        modifier: Boolean = false,
        dx: Double = 3.0,
        dy: Double = 4.0,
    ) = MacScrollMonitor.Sample(windowHandle, precise, phase, momentum, modifier, dx, dy)

    private class Rig(window: Long, scale: Double = 1.0) {
        val queued = ArrayDeque<Runnable>()
        val pans = mutableListOf<Pair<Double, Double>>()
        val pan = MacTrackpadPan({ window }, { scale }, { queued += it }) { dx, dy -> pans += dx to dy }

        fun runQueued() {
            while (queued.isNotEmpty()) queued.removeFirst().run()
        }
    }

    /** A rig whose gesture the map has already claimed, with nothing held. */
    private fun claimed(scale: Double = 1.0) = Rig(window, scale).apply {
        pan.onScroll(sample(dx = 0.0, dy = 0.0))
        pan.claimScroll()
    }

    @Test
    fun `the first event reaches Compose and its scaled deltas apply on claim`() {
        val rig = Rig(window, scale = 2.0)
        assertFalse(rig.pan.onScroll(sample()))
        assertTrue(rig.pans.isEmpty())
        assertTrue(rig.pan.claimScroll())
        assertEquals(listOf(6.0 to 8.0), rig.pans)
    }

    @Test
    fun `after a claim events are withheld and pan by scaled deltas`() {
        val rig = claimed(scale = 2.0)
        assertTrue(rig.pan.onScroll(sample(phase = CHANGED)))
        rig.runQueued()
        assertEquals(listOf(6.0 to 8.0), rig.pans)
    }

    @Test
    fun `an unclaimed gesture over something else never moves the map`() {
        val rig = Rig(window)
        assertFalse(rig.pan.onScroll(sample()))
        assertFalse(rig.pan.onScroll(sample(phase = CHANGED)))
        rig.runQueued()
        assertTrue(rig.pans.isEmpty())
    }

    @Test
    fun `deltas held from an unclaimed gesture do not leak into the next`() {
        val rig = Rig(window)
        rig.pan.onScroll(sample(dx = 100.0, dy = 100.0))
        rig.pan.onScroll(sample())
        rig.pan.claimScroll()
        assertEquals(listOf(3.0 to 4.0), rig.pans)
    }

    @Test
    fun `a tail claim drops its deltas`() {
        val rig = Rig(window)
        assertFalse(rig.pan.onScroll(sample(phase = 0L, momentum = CHANGED)))
        assertTrue(rig.pan.claimScroll())
        rig.runQueued()
        assertTrue(rig.pans.isEmpty())
    }

    @Test
    fun `a wheel event reaches the library unclaimed`() {
        val rig = Rig(window)
        assertFalse(rig.pan.onScroll(sample(precise = false, phase = 0L)))
        assertFalse(rig.pan.claimScroll())
        assertTrue(rig.pans.isEmpty())
    }

    @Test
    fun `another window's event is left alone`() {
        val rig = claimed()
        assertFalse(rig.pan.onScroll(sample(windowHandle = 78L, phase = CHANGED)))
        assertTrue(rig.queued.isEmpty())
    }

    @Test
    fun `no window handle yet means no interception`() {
        val rig = Rig(0L)
        assertFalse(rig.pan.onScroll(sample(windowHandle = 0L)))
        assertFalse(rig.pan.claimScroll())
    }

    @Test
    fun `a zero delta is withheld without scheduling a pan`() {
        val rig = claimed()
        assertTrue(rig.pan.onScroll(sample(phase = CHANGED, dx = 0.0, dy = 0.0)))
        assertTrue(rig.queued.isEmpty())
    }

    @Test
    fun `a claim with nothing held makes no empty pan`() {
        val rig = Rig(window)
        rig.pan.onScroll(sample(dx = 0.0, dy = 0.0))
        assertTrue(rig.pan.claimScroll())
        assertTrue(rig.pans.isEmpty())
    }

    @Test
    fun `a horizontal only delta still pans`() {
        val rig = claimed()
        rig.pan.onScroll(sample(phase = CHANGED, dx = 5.0, dy = 0.0))
        rig.runQueued()
        assertEquals(listOf(5.0 to 0.0), rig.pans)
    }

    @Test
    fun `a vertical only delta still pans`() {
        val rig = claimed()
        rig.pan.onScroll(sample(phase = CHANGED, dx = 0.0, dy = 5.0))
        rig.runQueued()
        assertEquals(listOf(0.0 to 5.0), rig.pans)
    }

    @Test
    fun `deltas before one frame merge into one pan`() {
        val rig = claimed()
        rig.pan.onScroll(sample(phase = CHANGED))
        rig.pan.onScroll(sample(phase = CHANGED))
        assertEquals(1, rig.queued.size)
        rig.runQueued()
        assertEquals(listOf(6.0 to 8.0), rig.pans)
    }

    @Test
    fun `a drain re-arms the next pan`() {
        val rig = claimed()
        rig.pan.onScroll(sample(phase = CHANGED))
        rig.runQueued()
        rig.pan.onScroll(sample(phase = CHANGED))
        rig.runQueued()
        assertEquals(listOf(3.0 to 4.0, 3.0 to 4.0), rig.pans)
    }

    @Test
    fun `a press stops a coasting gesture and drops what was queued`() {
        val rig = claimed()
        rig.pan.onScroll(sample(phase = CHANGED))
        rig.pan.interrupt()
        rig.runQueued()
        assertTrue(rig.pans.isEmpty())
        assertFalse(rig.pan.onScroll(sample(phase = 0L, momentum = CHANGED)))
        assertTrue(rig.pan.claimScroll())
        rig.runQueued()
        assertTrue(rig.pans.isEmpty())
    }

    @Test
    fun `a press does not turn a wheel or zoom gesture into a tail`() {
        val rig = Rig(window)
        rig.pan.onScroll(sample(modifier = true))
        rig.pan.interrupt()
        assertFalse(rig.pan.claimScroll())
    }

    @Test
    fun `each claimed gesture announces its start before its first pan`() {
        val calls = mutableListOf<String>()
        val pan = MacTrackpadPan({ window }, { 1.0 }, { it.run() }, { calls += "start" }) { _, _ -> calls += "pan" }
        pan.onScroll(sample())
        pan.claimScroll()
        pan.claimScroll()
        assertEquals(listOf("start", "pan"), calls)
    }

    @Test
    fun `a closed map stops intercepting and claiming`() {
        val rig = claimed()
        rig.pan.close()
        assertFalse(rig.pan.onScroll(sample(phase = CHANGED)))
        assertTrue(rig.queued.isEmpty())
        assertFalse(rig.pan.claimScroll())
    }

    @Test
    fun `a pan queued before close does not reach a disposed map`() {
        val rig = claimed()
        rig.pan.onScroll(sample(phase = CHANGED))
        rig.pan.close()
        rig.runQueued()
        assertTrue(rig.pans.isEmpty())
    }
}
