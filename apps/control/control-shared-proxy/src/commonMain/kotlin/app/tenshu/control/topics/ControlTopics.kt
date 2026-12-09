package app.tenshu.control.topics

import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.tenshu.core.common.app.SettingsTopic
import org.tenshu.core.entity.DataId

/**
 * Control's receiving half for settings topics (`control-settings-topics.md` ST-D7). One per
 * process: the proxy's in-process delivery on Android and desktop, and Control's navigation, share it.
 *
 * ⚠⚠ **Held until consumed, not replayed.** A replaying inbox would send the user back to the topic
 * page every time Control's composition is rebuilt (an Android rotation), long after they moved on.
 *
 * ⚠⚠ **A topic must be claimed by Control coming up.** On Android the topic arrives in-process before
 * the caller fires the ticket that raises Control, and a caller may never fire it. So a topic counts
 * only once a Control screen starts within [CLAIM_WINDOW] of its arrival (or, on desktop, once this
 * process raised the window itself). An unclaimed one is dropped, so it can never take over the user's
 * next ordinary visit. A claimed one may wait through the lock for up to [MAX_WAIT].
 *
 * ⚠ Nothing here is durable (CO-D8): a process death drops the topic, and the user lands on home.
 */
class ControlTopics(private val timeSource: TimeSource = TimeSource.Monotonic) {

    private val _pending = MutableStateFlow<DataId?>(null)
    private val visibleScreens = MutableStateFlow(0)

    @Volatile
    private var deliveredAt: TimeMark? = null

    @Volatile
    private var claimed: Boolean = false

    /** The topic waiting to be shown, or `null`. */
    val pending: StateFlow<DataId?> = _pending.asStateFlow()

    /**
     * Brings Control's window forward. Set by the desktop entry point, which owns the window; `null`
     * on Android, where the caller's launch ticket raises Control.
     */
    @Volatile
    var raise: (() -> Unit)? = null

    /** Whether a Control screen is started now. */
    val isVisible: Boolean get() = visibleScreens.value > 0

    /**
     * Hands [target] to Control's navigation. `false` for anything that is not an allowlisted topic,
     * so a row type can never reach Control's pages by this route.
     */
    fun deliver(target: DataId): Boolean {
        if (SettingsTopic.parse(target) == null) return false
        deliveredAt = timeSource.markNow()
        val raiser = raise
        // ⚠ Desktop raises in-process, so the topic is Control's own doing and claimed at once.
        claimed = raiser != null
        _pending.value = target
        raiser?.invoke()
        return true
    }

    /**
     * A Control screen started ([started] `true`) or stopped. Counted, because Android can briefly
     * have two Control activities, and the order of one stopping and the other starting is not fixed.
     */
    fun onScreenVisible(started: Boolean) {
        visibleScreens.update { if (started) it + 1 else maxOf(0, it - 1) }
        if (started && !claimed && deliveredAt?.let { it.elapsedNow() <= CLAIM_WINDOW } == true) claimed = true
    }

    /** Whether Control came up for the pending topic. */
    fun isClaimed(): Boolean = claimed

    /** Whether the pending topic should be dropped: never claimed in time, or waited too long. */
    fun isStale(): Boolean {
        val at = deliveredAt ?: return false
        return (!claimed && at.elapsedNow() > CLAIM_WINDOW) || at.elapsedNow() > MAX_WAIT
    }

    /** Marks [target] as shown, or dropped. ⚠ A newer topic that arrived meanwhile is kept. */
    fun consume(target: DataId) {
        _pending.compareAndSet(target, null)
    }

    companion object {
        /** How long Control may take to come up for a topic before it is dropped. */
        val CLAIM_WINDOW: Duration = 10.seconds

        /** How long a claimed topic may wait for unlock before it is dropped. */
        val MAX_WAIT: Duration = 5.minutes
    }
}
