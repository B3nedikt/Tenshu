package app.tenshu.photos.ui.screens.collections

import app.tenshu.photos.model.PeopleStatus
import app.tenshu.photos.ui.screens.search.ModelsSwitchHome
import org.tenshu.inference.FaceGroupsUnavailable

/**
 * The one line under the People header that says why it holds nobody, or `null` for no line.
 *
 * ⚠⚠ **Why the section says anything at all.** An absent People section cannot be told apart from
 * a library with nobody in it, from People switched off, or from a phone that has not indexed yet,
 * and only the last of those fixes itself. [PeopleStatus] was carried to the state precisely so the
 * screen could tell them apart; until this line nothing rendered it.
 *
 * ⚠ Photos' own wording, as `PhotoSearchScreen`'s `unavailableText` is: the reasons are shared
 * (`FaceGroupsUnavailable.Reasons`), the sentences are not.
 *
 * ⚠⚠ `NO_CONSENT` names the feature in Control's own words, and says **for this device**. The
 * proxy returns it when either the realm's answer or this device's is off and cannot say which;
 * Control's feature screen has one switch that settles both — *This device*
 * (`inference-service.md` §38.2).
 *
 * ⚠ `NO_BACKEND` names the models, not a model name: the catalog owns the names and Photos never sees
 * them, and the backend needs both face artifacts (detector and embedder) before it claims the
 * capability.
 *
 * ⚠⚠ [groupingRunsHere] silences every line on a platform that cannot group faces. Its proxy answers
 * `NO_BACKEND` before consent, forever, and a remedy it cannot take is a nag, not information.
 *
 * ⚠⚠ [modelsSwitch] says WHERE Settings → Models is (`ios-face-grouping.md` F7): Control's on Android,
 * Photos' own on iOS, where Photos runs its own proxy and Control-on-iOS has no such screen. The
 * search bar's rule (`PhotoSearchCopy.off`). ⚠ On iOS a pass runs when *Index now* is tapped, so the
 * not-indexed line names that button rather than Android's idle-and-charging schedule.
 * [faceModelPending] (this app only): the face model is installed and still being prepared or probed.
 *
 * ⚠ A refusal is shown even when [hasPeople]: a name synced from another device appears here from
 * its labels alone, while this device still groups nobody. Only `Available` goes quiet with people.
 * ⚠⚠ But worded for a row that has cards: "People appear after…" above people already shown reads as
 * broken. With people, each remedy says what it adds — everyone else, not anyone at all.
 *
 * ⚠⚠ [faceModelOffered] is whether Control's catalog lists a face model for this device
 * ([app.tenshu.photos.ui.setup.ControlModelOffer]); `null` while unknown. [groupingRunsHere] is this
 * build's fact, and the Control beside it may be older: one with no face backend answers `NO_BACKEND`
 * for good, and "download" would send the user to a page with nothing to download. Only `false` changes
 * the line; unknown keeps it.
 *
 * ⚠⚠ [indexingRemedy] is what the not-indexed line tells the user to do where Control owns the models
 * ([IndexingRemedy]): wait for the phone's idle-and-charging pass on Android, press *Index now* on a
 * desktop. Ignored where this app owns them, which always names *Index now*.
 */
fun peopleStatusLine(
    status: PeopleStatus,
    hasPeople: Boolean,
    groupingRunsHere: Boolean,
    modelsSwitch: ModelsSwitchHome = ModelsSwitchHome.CONTROL,
    faceModelPending: Boolean = false,
    faceModelOffered: Boolean? = null,
    indexingRemedy: IndexingRemedy = IndexingRemedy.WAIT_FOR_IDLE_AND_CHARGING,
): String? {
    if (!groupingRunsHere) return null
    if (modelsSwitch == ModelsSwitchHome.THIS_APP) return thisAppLine(status, hasPeople, faceModelPending)
    return when (status) {
        PeopleStatus.Available -> if (hasPeople) null else "No people found yet."
        PeopleStatus.Failed -> "People isn't available right now."
        is PeopleStatus.Unavailable -> when (status.reason) {
            FaceGroupsUnavailable.Reasons.NO_CONSENT ->
                if (hasPeople) {
                    "To see everyone here, turn on \"Group photos by people\" for this device in Control, " +
                        "under Settings → Models."
                } else {
                    "To see people here, turn on \"Group photos by people\" for this device in Control, " +
                        "under Settings → Models."
                }
            FaceGroupsUnavailable.Reasons.NO_BACKEND ->
                if (faceModelOffered == false) {
                    NO_FACE_MODEL_OFFERED
                } else if (hasPeople) {
                    "To see everyone here, download the face models in Control, under Settings → Models."
                } else {
                    "To see people here, download the face models in Control, under Settings → Models."
                }
            FaceGroupsUnavailable.Reasons.NOT_INDEXED -> when (indexingRemedy) {
                // ⚠ "Idle and charging" is Control's own schedule on a phone (Settings → Models), said
                // here so the wait does not read as a stall.
                IndexingRemedy.WAIT_FOR_IDLE_AND_CHARGING -> if (hasPeople) {
                    "Some people may be missing until this device indexes your photos, while it's idle and charging."
                } else {
                    "People appear after this device indexes your photos, while it's idle and charging."
                }
                IndexingRemedy.INDEX_NOW -> if (hasPeople) {
                    "Some people may be missing until this device looks through your photos. " +
                        "To start now, choose Index now in Control, under Settings → Models."
                } else {
                    NOT_INDEXED_INDEX_NOW_IN_CONTROL
                }
            }
            // ⚠ UNCALIBRATED is a gap in the build with no user remedy, so no action is offered; an
            // unknown reason (a newer proxy) gets the same honest, generic answer.
            else -> if (hasPeople) UNAVAILABLE_WITH_PEOPLE else "People isn't available on this device yet."
        }
    }
}

/** The generic refusal, above people other devices found: "isn't available" would deny what is on screen. */
const val UNAVAILABLE_WITH_PEOPLE: String =
    "Some people may be missing, because this device can't group photos by people yet."

/**
 * People's line where Control lists no face model for this device: an older Control without a face
 * backend, or a current Control whose published catalog has no entry for it yet. ⚠ The copy fits both
 * causes: it offers updating Control and waiting, and claims neither will work. No button goes with it
 * ([app.tenshu.photos.ui.setup.ModelSetup.forPeople]).
 */
const val NO_FACE_MODEL_OFFERED: String =
    "Control doesn't offer a face model for this device yet. Update Control, or try again later."

/**
 * What People's not-indexed line tells the user to do where Control indexes this device: the shell's
 * fact (`faceGroupingRunsHere`'s neighbour in photos-shared-ui's `BuildFeatures`), because the schedule
 * is Control's and differs by platform (`inference-service.md` §32.9, §34).
 */
enum class IndexingRemedy {
    /**
     * Android: WorkManager wakes Control for its scheduled pass while the phone is idle and charging,
     * even with Control closed, so waiting on the charger is the remedy.
     */
    WAIT_FOR_IDLE_AND_CHARGING,

    /**
     * Desktop: the scheduled pass runs only inside a running Control, and only once the computer is on
     * mains power and untouched for five minutes (`DesktopIndexingConditions`; never on a Linux desktop
     * whose idle time cannot be read). ⚠ *Index now* is what reliably starts it: it asks only that the
     * battery is not low.
     */
    INDEX_NOW,
}

/**
 * People's not-indexed line on a desktop ([IndexingRemedy.INDEX_NOW]). ⚠ Names no charger: a desktop
 * PC has none, and a laptop's pass started from *Index now* runs on battery.
 */
const val NOT_INDEXED_INDEX_NOW_IN_CONTROL: String =
    "People appear after this device looks through your photos. " +
        "To start now, choose Index now in Control, under Settings → Models."

/**
 * [peopleStatusLine] where this app runs its own proxy and has its own Models screen (Photos on iOS).
 * ⚠ The same reasons and the same voice as Control's lines; only where to go, and what starts a pass, differ.
 */
private fun thisAppLine(status: PeopleStatus, hasPeople: Boolean, faceModelPending: Boolean): String? = when (status) {
    PeopleStatus.Available -> if (hasPeople) null else "No people found yet."
    PeopleStatus.Failed -> "People isn't available right now."
    is PeopleStatus.Unavailable -> when (status.reason) {
        FaceGroupsUnavailable.Reasons.NO_CONSENT -> if (hasPeople) {
            "To see everyone here, turn on \"Group photos by people\" for this device in Photos, " +
                "under Settings → Models."
        } else {
            "To see people here, turn on \"Group photos by people\" for this device in Photos, " +
                "under Settings → Models."
        }
        // ⚠ One model here: Vision finds the faces, so only the embedder is downloaded. ⚠⚠ While it is
        // being prepared or probed the proxy answers `NO_BACKEND` too, and "download" would ask for a
        // model the phone already has ([faceModelPending], the face readiness's answer).
        FaceGroupsUnavailable.Reasons.NO_BACKEND -> when {
            faceModelPending && hasPeople -> "Some people may be missing until the face model is ready on this device."
            faceModelPending -> "People appear once the face model is ready on this device."
            hasPeople -> "To see everyone here, download the face model in Photos, under Settings → Models."
            else -> "To see people here, download the face model in Photos, under Settings → Models."
        }
        FaceGroupsUnavailable.Reasons.NOT_INDEXED -> if (hasPeople) {
            "Some people may be missing until Photos looks through your photos on this device. " +
                "Tap Index now, under Settings → Models."
        } else {
            "People appear after Photos looks through your photos on this device. " +
                "Tap Index now, under Settings → Models."
        }
        else -> if (hasPeople) UNAVAILABLE_WITH_PEOPLE else "People isn't available on this device yet."
    }
}
