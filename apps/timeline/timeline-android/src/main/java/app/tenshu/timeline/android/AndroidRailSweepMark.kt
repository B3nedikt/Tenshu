package app.tenshu.timeline.android

import android.content.Context
import app.tenshu.timeline.data.capture.RailSweepMark

/**
 * [RailSweepMark] in the app's own preferences: device-local, never synced, and lost with the app's
 * data, which costs one full rail pass and nothing more.
 */
class AndroidRailSweepMark(context: Context) : RailSweepMark {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun read(): RailSweepMark.Mark? {
        if (!prefs.contains(KEY_GENERATION)) return null
        return RailSweepMark.Mark(
            generation = prefs.getInt(KEY_GENERATION, 0),
            fromEndMs = prefs.getLong(KEY_FROM_END, 0L),
            lastFullPassMs = prefs.getLong(KEY_LAST_FULL, 0L),
        )
    }

    override fun write(mark: RailSweepMark.Mark) {
        prefs.edit()
            .putInt(KEY_GENERATION, mark.generation)
            .putLong(KEY_FROM_END, mark.fromEndMs)
            .putLong(KEY_LAST_FULL, mark.lastFullPassMs)
            .apply()
    }

    private companion object {
        const val PREFS = "rail_sweep_mark"
        const val KEY_GENERATION = "generation"
        const val KEY_FROM_END = "from_end_ms"
        const val KEY_LAST_FULL = "last_full_pass_ms"
    }
}
