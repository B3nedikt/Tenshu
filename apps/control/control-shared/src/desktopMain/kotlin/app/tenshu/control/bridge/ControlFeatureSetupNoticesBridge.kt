package app.tenshu.control.bridge

import app.tenshu.control.data.BundledAppCatalogue
import app.tenshu.control.notifications.FeatureSetupNotice
import app.tenshu.control.notifications.FeatureSetupNoticeBoard
import org.koin.core.Koin
import org.tenshu.core.common.proxy.NativeBridgeServer

/**
 * `featureSetupNotices` (`photos-feature-onboarding.md` §20): the setups an app asked for, which the
 * macOS and Windows tray agents post as *"Photos turned on features"*, the desktop half of OB-D6. They
 * poll, as for `pendingRequests`, because only they hold the notification identity. Linux posts
 * in-process ([FeatureSetupNoticeTexts]).
 */
fun NativeBridgeServer.registerFeatureSetupNoticeMethods(koin: Koin) {
    register("featureSetupNotices") {
        featureSetupNoticesResult(koin.get<FeatureSetupNoticeBoard>().current(), ::firstPartyAppName)
    }
}

/**
 * `{ notices: [{ key, notificationId, app }] }`. [FeatureSetupNotice.key] is the agent's "posted
 * already" test and changes with each press; `notificationId` is per app, so a second press replaces
 * the first. ⚠ `app` comes from the attested caller id through the bundled catalogue; a caller it does
 * not know is said as no name, and the agent words it generically.
 */
internal fun featureSetupNoticesResult(
    notices: List<FeatureSetupNotice>,
    nameOf: (callerId: String) -> String?,
): Map<String, Any?> = mapOf(
    "notices" to notices.map { notice ->
        mapOf(
            "key" to notice.key,
            "notificationId" to "tenshu.featureSetup.${notice.callerId}",
            "app" to nameOf(notice.callerId),
        )
    },
)

internal fun firstPartyAppName(callerId: String): String? =
    BundledAppCatalogue.appIdByClientId[callerId]?.let { BundledAppCatalogue.manifestsByAppId[it]?.name }

/** One setup notice, worded, for a host that posts it in-process (Linux, §25). */
data class FeatureSetupNoticeText(
    /** The press: what [FeatureSetupNoticeTexts.said] marks. */
    val key: String,
    /** Per app: a second press replaces the first. */
    val notificationKey: String,
    val title: String,
    val body: String,
)

/**
 * The in-process twin of the agents' "posted already" memory (`photos-feature-onboarding.md` §25).
 * ⚠ A notice is marked [said] only once it was posted, so one whose post failed is offered again.
 * ⚠ Per process, like the agents': a notice still on the board when Control restarts is said once
 * more, and replaces the earlier one.
 */
class FeatureSetupNoticeTexts(private val nameOf: (callerId: String) -> String? = ::firstPartyAppName) {
    private val posted = HashSet<String>()

    /** The notices on [notices] not said yet, oldest first, so the newest is shown last. */
    fun fresh(notices: List<FeatureSetupNotice>): List<FeatureSetupNoticeText> =
        notices.sortedBy { it.atMillis }.filter { it.key !in posted }.map { notice ->
            FeatureSetupNoticeText(
                key = notice.key,
                notificationKey = "tenshu.featureSetup.${notice.callerId}",
                title = featureSetupNoticeTitle(nameOf(notice.callerId)),
                body = FEATURE_SETUP_NOTICE_BODY,
            )
        }

    /** [text] was posted: it is not offered again. */
    fun said(text: FeatureSetupNoticeText) {
        posted += text.key
    }
}

/** The agents' title: the app by its catalogue name, or generically for a caller with none. */
fun featureSetupNoticeTitle(app: String?): String =
    if (app != null) "$app turned on features" else "An app turned on features"

const val FEATURE_SETUP_NOTICE_BODY = "They are set up on this computer. Open Control to see them or turn them off."
