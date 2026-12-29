package app.tenshu.ui.components

/**
 * One appearance shared by every screen that asks for it: the first to [hold] applies it, the last to
 * [release] puts back what was there before the first.
 *
 * ⚠⚠ Two screens overlap while one gives way to the other, and the new one enters before the old one
 * leaves. If each restored what it found, the old one would undo the appearance under the new one.
 */
internal class HeldAppearance {
    private var holders = 0
    private var restore: () -> Unit = {}

    /** [apply] changes the appearance and returns what undoes it. Called for the first holder only. */
    fun hold(apply: () -> () -> Unit) {
        if (holders++ == 0) restore = apply()
    }

    fun release() {
        if (--holders > 0) return
        val undo = restore
        restore = {}
        undo()
    }
}
