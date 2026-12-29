package app.tenshu.ui.map

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select

/** What a desktop engine says about a frame it drew, as far as [awaitFirstMapFrame] cares. */
enum class MapFrameSignal {
    /** A frame with tiles still being read: at first the background colour alone. */
    Partial,

    /** A frame with every tile in view read. */
    Full,

    /** Nothing left to load or animate. */
    Idle,
}

/**
 * How long a map may draw incomplete frames before [MapLoading] steps aside anyway: a streamed region over a
 * slow connection then fills in in front of the user rather than behind a spinner.
 */
const val MAP_FIRST_FRAME_GRACE_MS = 5_000L

/**
 * Returns once [signals] report the first complete frame ([MapFrameSignal.Full] or [MapFrameSignal.Idle]), or
 * [graceMs] after the first [MapFrameSignal.Partial] one, whichever is first. Also returns if [signals] end.
 *
 * ⚠⚠ Not the first frame of any kind: MapLibre's first frame is drawn before any tile is read and shows only
 * the style's background (measured on Windows, `photos-places-map.md` §6.1b), which is the empty square this
 * waits out. ⚠ Never returns while no frame at all is drawn: a map that never draws keeps saying it is loading,
 * which is what it is doing; a load that fails says so through the style's failure instead.
 */
suspend fun awaitFirstMapFrame(signals: Flow<MapFrameSignal>, graceMs: Long = MAP_FIRST_FRAME_GRACE_MS) {
    coroutineScope {
        val drawing = CompletableDeferred<Unit>()
        val complete = launch {
            signals.firstOrNull { signal ->
                if (signal == MapFrameSignal.Partial) drawing.complete(Unit)
                signal != MapFrameSignal.Partial
            }
        }
        val grace = launch {
            drawing.await()
            delay(graceMs)
        }
        select {
            complete.onJoin {}
            grace.onJoin {}
        }
        complete.cancel()
        grace.cancel()
    }
}
