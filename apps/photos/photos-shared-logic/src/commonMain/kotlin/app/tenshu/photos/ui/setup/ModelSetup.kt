package app.tenshu.photos.ui.setup

import app.tenshu.photos.model.PeopleStatus
import app.tenshu.photos.model.SemanticSearchStatus
import app.tenshu.photos.ui.screens.search.ModelsSwitchHome
import org.tenshu.core.app.OpenTargetUnavailable
import org.tenshu.core.common.app.OpenTargetResult
import org.tenshu.core.common.app.SettingsTopic
import org.tenshu.inference.FaceGroupsUnavailable
import org.tenshu.inference.InferenceCapability

/**
 * Which setup page a Photos status line can send the user to (`control-settings-topics.md` ST-2, ST-4).
 *
 * ⚠⚠ **Only where a tap can fix it.** The two reasons with a remedy on the feature page are "this
 * device has not said yes" and "no model here yet". Not indexed waits for the schedule, and the
 * other reasons have no remedy at all, so they get no button: a button that changes nothing is a nag.
 *
 * ⚠ Where Control owns the page ([ModelsSwitchHome.CONTROL]) the button opens it through a topic.
 * Where Photos owns it ([ModelsSwitchHome.THIS_APP], iOS) the button opens Photos' own Models screen,
 * with no app switch (ST-4). [button] names each.
 */
object ModelSetup {

    /**
     * The page that turns on face grouping, or `null` when the People line has no remedy.
     * [faceModelOffered] as `peopleStatusLine`'s: where Control lists no face model, `NO_BACKEND` has no
     * page to open — a Control without a face backend has no download on it.
     */
    fun forPeople(
        status: PeopleStatus,
        groupingRunsHere: Boolean,
        modelsSwitch: ModelsSwitchHome,
        faceModelOffered: Boolean? = null,
    ): SettingsTopic? {
        if (!groupingRunsHere) return null
        val reason = (status as? PeopleStatus.Unavailable)?.reason ?: return null
        return when (reason) {
            FaceGroupsUnavailable.Reasons.NO_CONSENT ->
                SettingsTopic.ModelCapability(InferenceCapability.FACE_CLUSTERING.id)
            // ⚠⚠ Where the download is differs: Control's feature page offers it, Photos' (iOS) does
            // not, so there the button opens the Models list, which does. A feature page with no
            // download, opened as a sheet's root, was a dead end.
            FaceGroupsUnavailable.Reasons.NO_BACKEND ->
                when {
                    modelsSwitch == ModelsSwitchHome.THIS_APP -> SettingsTopic.Models
                    faceModelOffered == false -> null
                    else -> SettingsTopic.ModelCapability(InferenceCapability.FACE_CLUSTERING.id)
                }
            // ⚠ Only where this app owns Models: its line says "Tap Index now, under Settings →
            // Models", and that button is on the Models list. Android indexes on its own schedule.
            FaceGroupsUnavailable.Reasons.NOT_INDEXED ->
                if (modelsSwitch == ModelsSwitchHome.THIS_APP) SettingsTopic.Models else null
            else -> null
        }
    }

    /** The page that turns on search by description, or `null` when the search note has no remedy. */
    fun forSearch(status: SemanticSearchStatus, modelsSwitch: ModelsSwitchHome): SettingsTopic? {
        val reason = (status as? SemanticSearchStatus.Unavailable)?.reason ?: return null
        return when (reason) {
            "noConsent" -> SettingsTopic.ModelCapability(InferenceCapability.SEMANTIC_IMAGE_SEARCH.id)
            // ⚠ As for People: on iOS the download is on the Models list, not the feature page.
            "noBackend" ->
                if (modelsSwitch == ModelsSwitchHome.THIS_APP) {
                    SettingsTopic.Models
                } else {
                    SettingsTopic.ModelCapability(InferenceCapability.SEMANTIC_IMAGE_SEARCH.id)
                }
            else -> null
        }
    }

    /** The button under a line that has a remedy, where Control owns the page. */
    const val BUTTON: String = "Open in Control"

    /** The same button where this app owns Settings → Models (iOS). */
    const val BUTTON_THIS_APP: String = "Open Settings → Models"

    /** The button's words for where the page lives. */
    fun button(modelsSwitch: ModelsSwitchHome): String = when (modelsSwitch) {
        ModelsSwitchHome.CONTROL -> BUTTON
        ModelsSwitchHome.THIS_APP -> BUTTON_THIS_APP
    }

    /**
     * The feature a topic opens, for a shell that navigates in-app (Photos on iOS). `null` for a
     * topic that is not a model feature.
     */
    fun capabilityOf(topic: SettingsTopic?): InferenceCapability? =
        (topic as? SettingsTopic.ModelCapability)?.let { t -> InferenceCapability.entries.firstOrNull { it.id == t.capabilityId } }

    /**
     * Why a page did not open, or `null` when it did (CO-D7: a tap that does nothing must say why).
     * ⚠ A kind rather than a sentence, so each shell says it in the device's language (Compose:
     * `photos_model_setup_*`). ⚠⚠ [OpenFailure.OLD_CONTROL] is an older Control, one that does not know
     * settings topics (ST-1's skew rule), never "this feature does not exist".
     */
    enum class OpenFailure { UNREACHABLE, OLD_CONTROL, NOT_IN_FRONT, OTHER }

    fun failureKind(result: OpenTargetResult): OpenFailure? = when (result) {
        OpenTargetResult.Delivered, OpenTargetResult.LaunchRequested -> null
        OpenTargetResult.Unreachable -> OpenFailure.UNREACHABLE
        is OpenTargetResult.Refused -> when (result.reason) {
            OpenTargetUnavailable.Reasons.NO_HANDLER -> OpenFailure.OLD_CONTROL
            OpenTargetUnavailable.Reasons.NOT_PERMITTED -> OpenFailure.NOT_IN_FRONT
            else -> OpenFailure.OTHER
        }
    }

    /** [failureKind] in English, for a shell that has no string resources of its own. */
    fun failure(result: OpenTargetResult): String? = when (result) {
        OpenTargetResult.Delivered, OpenTargetResult.LaunchRequested -> null
        OpenTargetResult.Unreachable -> "Can't reach Tenshu Control right now."
        is OpenTargetResult.Refused -> when (result.reason) {
            OpenTargetUnavailable.Reasons.NO_HANDLER ->
                "This version of Control can't open that page. Open Control and go to Settings → Models."
            OpenTargetUnavailable.Reasons.NOT_PERMITTED -> "Control didn't open, because Photos wasn't in front."
            else -> "Control didn't open. Open it and go to Settings → Models."
        }
    }
}
