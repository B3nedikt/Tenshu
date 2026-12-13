package app.tenshu.photos

import app.tenshu.photos.model.PeopleStatus
import app.tenshu.photos.model.SemanticSearchStatus
import app.tenshu.photos.ui.screens.search.ModelsSwitchHome
import app.tenshu.photos.ui.setup.ModelSetup
import org.tenshu.core.app.OpenTargetUnavailable
import org.tenshu.core.common.app.OpenTargetResult
import org.tenshu.core.common.app.SettingsTopic
import org.tenshu.inference.FaceGroupsUnavailable.Reasons
import org.tenshu.inference.InferenceCapability
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which Photos lines can send the user to a setup page (`control-settings-topics.md` ST-2). */
class ModelSetupTest {

    private val faces = SettingsTopic.ModelCapability(InferenceCapability.FACE_CLUSTERING.id)
    private val search = SettingsTopic.ModelCapability(InferenceCapability.SEMANTIC_IMAGE_SEARCH.id)

    @Test
    fun peopleOffersTheFacePageOnlyForAReasonATapCanFix() {
        listOf(Reasons.NO_CONSENT, Reasons.NO_BACKEND).forEach { reason ->
            assertEquals(faces, ModelSetup.forPeople(PeopleStatus.Unavailable(reason), true, ModelsSwitchHome.CONTROL), reason)
        }
        // ⚠ Not indexed waits for Android's schedule; the rest have no remedy at all.
        listOf(Reasons.NOT_INDEXED, Reasons.UNCALIBRATED, "someNewerReason").forEach { reason ->
            assertNull(ModelSetup.forPeople(PeopleStatus.Unavailable(reason), true, ModelsSwitchHome.CONTROL), reason)
        }
        assertNull(ModelSetup.forPeople(PeopleStatus.Available, true, ModelsSwitchHome.CONTROL))
        assertNull(ModelSetup.forPeople(PeopleStatus.Failed, true, ModelsSwitchHome.CONTROL))
    }

    @Test
    fun whereThisAppOwnsModelsTheButtonOpensItsOwnScreen() {
        // ⚠⚠ iOS: Photos owns Settings → Models there (ST-4), so the topic is the same and only the
        // words and the navigation differ.
        val noConsent = PeopleStatus.Unavailable(Reasons.NO_CONSENT)
        assertEquals(faces, ModelSetup.forPeople(noConsent, true, ModelsSwitchHome.THIS_APP))
        assertEquals(search, ModelSetup.forSearch(SemanticSearchStatus.Unavailable("noConsent"), ModelsSwitchHome.THIS_APP))
        // ⚠⚠ No model yet: on iOS the download is on the Models list, never the feature page (a dead end).
        assertEquals(SettingsTopic.Models, ModelSetup.forPeople(PeopleStatus.Unavailable(Reasons.NO_BACKEND), true, ModelsSwitchHome.THIS_APP))
        assertEquals(SettingsTopic.Models, ModelSetup.forSearch(SemanticSearchStatus.Unavailable("noBackend"), ModelsSwitchHome.THIS_APP))
        // Not indexed: iOS's line names Index now on the Models list; Android's schedule needs no tap.
        assertEquals(SettingsTopic.Models, ModelSetup.forPeople(PeopleStatus.Unavailable(Reasons.NOT_INDEXED), true, ModelsSwitchHome.THIS_APP))
        assertNull(ModelSetup.forPeople(PeopleStatus.Unavailable(Reasons.NOT_INDEXED), true, ModelsSwitchHome.CONTROL))
        assertEquals("Open in Control", ModelSetup.button(ModelsSwitchHome.CONTROL))
        assertEquals("Open Settings → Models", ModelSetup.button(ModelsSwitchHome.THIS_APP))
        assertEquals(InferenceCapability.FACE_CLUSTERING, ModelSetup.capabilityOf(faces))
        assertNull(ModelSetup.capabilityOf(SettingsTopic.Models))
    }

    @Test
    fun noButtonWhereGroupingCannotRun() {
        assertNull(ModelSetup.forPeople(PeopleStatus.Unavailable(Reasons.NO_CONSENT), false, ModelsSwitchHome.CONTROL))
    }

    /**
     * ⚠⚠ This build groups faces, the Control beside it may not (`photos-ai-windows.md` §3.5): where its
     * catalog lists no face model, NO_BACKEND has no page to open. Unknown keeps the button; consent is
     * still asked for (a switch is not a download); iOS, where Photos owns Models, is not affected.
     */
    @Test
    fun noDownloadButtonWhereControlOffersNoFaceModel() {
        val noBackend = PeopleStatus.Unavailable(Reasons.NO_BACKEND)
        assertNull(ModelSetup.forPeople(noBackend, true, ModelsSwitchHome.CONTROL, faceModelOffered = false))
        assertEquals(faces, ModelSetup.forPeople(noBackend, true, ModelsSwitchHome.CONTROL, faceModelOffered = true))
        assertEquals(faces, ModelSetup.forPeople(noBackend, true, ModelsSwitchHome.CONTROL, faceModelOffered = null))
        assertEquals(faces, ModelSetup.forPeople(PeopleStatus.Unavailable(Reasons.NO_CONSENT), true, ModelsSwitchHome.CONTROL, faceModelOffered = false))
        assertEquals(SettingsTopic.Models, ModelSetup.forPeople(noBackend, true, ModelsSwitchHome.THIS_APP, faceModelOffered = false))
    }

    @Test
    fun searchOffersTheSearchPageOnlyForConsentOrAMissingModel() {
        listOf("noConsent", "noBackend").forEach { reason ->
            assertEquals(search, ModelSetup.forSearch(SemanticSearchStatus.Unavailable(reason), ModelsSwitchHome.CONTROL), reason)
        }
        listOf("notIndexed", "noTextEmbedding", "someNewerReason").forEach { reason ->
            assertNull(ModelSetup.forSearch(SemanticSearchStatus.Unavailable(reason), ModelsSwitchHome.CONTROL), reason)
        }
        assertNull(ModelSetup.forSearch(SemanticSearchStatus.Available, ModelsSwitchHome.CONTROL))
        assertNull(ModelSetup.forSearch(SemanticSearchStatus.NotBuiltHere("iPad"), ModelsSwitchHome.CONTROL))
    }

    @Test
    fun theTopicsAreOnTheAllowlist() {
        // ⚠⚠ A capability id that drifted would be refused as NO_HANDLER by every Control.
        assertEquals(faces, SettingsTopic.parse(faces.key))
        assertEquals(search, SettingsTopic.parse(search.key))
    }

    @Test
    fun aPageThatOpenedSaysNothingAndEveryOtherAnswerSaysWhy() {
        assertNull(ModelSetup.failure(OpenTargetResult.Delivered))
        assertNull(ModelSetup.failure(OpenTargetResult.LaunchRequested))
        assertNotNull(ModelSetup.failure(OpenTargetResult.Unreachable))
        // ⚠⚠ An older Control: never "this feature does not exist".
        val skew = ModelSetup.failure(OpenTargetResult.Refused(OpenTargetUnavailable.Reasons.NO_HANDLER, ""))!!
        assertTrue("Settings → Models" in skew, skew)
        listOf(OpenTargetUnavailable.Reasons.NOT_PERMITTED, OpenTargetUnavailable.Reasons.LAUNCH_FAILED, "newer").forEach {
            assertNotNull(ModelSetup.failure(OpenTargetResult.Refused(it, "")), it)
        }
    }
}
