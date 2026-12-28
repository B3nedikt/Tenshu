package app.tenshu.photos.ui.screens.feed

import kotlin.concurrent.Volatile

/**
 * One line per step of the grid's motion (`photos-video-support.md` §17.7): the rotation's state, a
 * clip asked for and what came back, a turn given, and — from the platform player — the decode, the
 * frames shown and the hand-over. A shell that keeps a diagnostics file installs a sink; with none
 * installed every call is a field read.
 *
 * ⚠⚠ Why it exists: a packaged desktop app has no console, so "the tile does not move" had no
 * evidence on the Photos side at all — the mint was visible in Control's log, and everything after
 * it was a guess. Each line names the step, so a stopped chain shows where it stopped.
 *
 * ⚠ Device-local, like every `:diagnostics` file: the lines carry file names.
 */
object MotionTrace {

    @Volatile
    private var sink: ((String) -> Unit)? = null

    /** Where the lines go from now on; `null` stops them. */
    fun install(sink: ((String) -> Unit)?) {
        this.sink = sink
    }

    /** Whether anything is listening — for a line that costs something to build. */
    val enabled: Boolean get() = sink != null

    fun line(message: String) {
        val to = sink ?: return
        // ⚠ Never throws into the caller: a diagnostics write that failed must not end a turn.
        runCatching { to(message) }
    }

    /**
     * [line], with the message built only when a sink is installed. ⚠ The form every caller uses: on
     * Android and iOS nothing installs a sink, and a grid that scrolls must not build strings for
     * nobody on the UI thread.
     */
    inline fun line(message: () -> String) {
        if (enabled) line(message())
    }

    /** The name a line uses for a path: its last segment, which is what a person recognises. */
    fun name(path: String): String = path.substringAfterLast('/')
}
