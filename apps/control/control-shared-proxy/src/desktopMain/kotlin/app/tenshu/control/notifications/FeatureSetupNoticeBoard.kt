package app.tenshu.control.notifications

/**
 * OB-D6 on macOS, behind the proxy's `FeatureSetupNotifier` (`photos-feature-onboarding.md` §20): the setups an app asked for, kept for the
 * tray to post as notices (§25: Linux and Windows too). On macOS and Windows the daemon cannot post one
 * itself, only the tray agent holds the notification identity, so the agent polls `featureSetupNotices`
 * (the pending-request split); on Linux Control is its own tray and reads this in-process.
 *
 * - **One per app:** a second press replaces the first, with a new [FeatureSetupNotice.key], so the
 *   agent posts it again under the same notification id, replacing rather than stacking.
 * - ⚠ **Kept for [keepMillis] only.** The agent remembers what it posted per process, so a notice
 *   still here when it restarts is posted once more; after that window it is history, not news.
 * - ⚠ The app is named by its **attested** caller id, never by anything it sent; the bridge turns
 *   that into a name from the bundled catalogue.
 */
class FeatureSetupNoticeBoard(
    private val now: () -> Long,
    private val keepMillis: Long = KEEP_MILLIS,
) {

    private val lock = Any()
    private val notices = LinkedHashMap<String, FeatureSetupNotice>()
    private var presses = 0L

    /**
     * [features] are capability names. ⚠ Names, not the enum: the bridge reading this board lives in a
     * module that does not see the inference service, and the proxy's `FeatureSetupNotifier` is adapted to it where
     * it is bound.
     */
    fun turnedOn(callerId: String, features: List<String>) {
        if (features.isEmpty()) return
        synchronized(lock) {
            presses++
            notices[callerId] = FeatureSetupNotice(
                key = "featureSetup:$callerId:$presses",
                callerId = callerId,
                features = features,
                atMillis = now(),
            )
        }
    }

    /** The notices still worth posting, newest first. */
    fun current(): List<FeatureSetupNotice> = synchronized(lock) {
        val cutoff = now() - keepMillis
        notices.values.removeAll { it.atMillis < cutoff }
        notices.values.sortedByDescending { it.atMillis }
    }

    companion object {
        const val KEEP_MILLIS: Long = 10 * 60 * 1000L
    }
}

/**
 * One app's setup. [key] changes with every press (the agent's "already posted" test);
 * the notification id is per [callerId], so a later press replaces an earlier one.
 */
data class FeatureSetupNotice(
    val key: String,
    val callerId: String,
    val features: List<String>,
    val atMillis: Long,
)
