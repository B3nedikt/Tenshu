package app.tenshu.control.ui

import app.tenshu.control.ui.navigation.Destination
import org.tenshu.core.common.app.SettingsTopic
import org.tenshu.inference.InferenceCapability
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Control's receiving half for settings topics (`control-settings-topics.md` ST-D7). */
class SettingsTopicNavigationTest {

    @Test
    fun everyTopicOpensItsPage() {
        val capability = InferenceCapability.entries.first().id
        assertEquals(Destination.OfflineMaps, topicDestination(SettingsTopic.OfflineMaps))
        assertEquals(Destination.OfflineMapsRegion("europe-italy"), topicDestination(SettingsTopic.OfflineMapsRegion("europe-italy")))
        assertEquals(Destination.Models, topicDestination(SettingsTopic.Models))
        assertEquals(Destination.ModelFeature(capability), topicDestination(SettingsTopic.ModelCapability(capability)))
        assertEquals(Destination.Services, topicDestination(SettingsTopic.Storage))
    }

    @Test
    fun anUnknownCapabilityOpensModelsNotAnEmptyFeaturePage() {
        // ⚠⚠ The feature page pops itself for an unknown id, and a topic's page is the only entry.
        assertEquals(Destination.Models, topicDestination(SettingsTopic.ModelCapability("notACapability")))
    }

    @Test
    fun aTopicWaitsThroughTheLockAndOnboarding() {
        // ⚠⚠ A topic must never skip unlock or interrupt setup.
        assertFalse(topicMayEnter(showNav = false, backStack = listOf(Destination.Locked)))
        assertFalse(topicMayEnter(showNav = false, backStack = listOf(Destination.Welcome)))
        assertFalse(topicMayEnter(showNav = false, backStack = listOf(Destination.RecoveryPhrase)))
        assertFalse(topicMayEnter(showNav = true, backStack = listOf(Destination.Welcome, Destination.PairingWizard)))
        assertTrue(topicMayEnter(showNav = true, backStack = listOf(Destination.Home)))
    }

    @Test
    fun backFromTheOnlyEntryLeavesTheAppOrFallsBackHome() {
        var left = 0
        val stack = mutableListOf<Destination>(Destination.OfflineMaps)
        stack.backOrLeave(exitApp = { left++ })
        assertEquals(1, left, "back on Android should return the user to the caller")
        assertEquals(listOf<Destination>(Destination.OfflineMaps), stack)

        // ⚠ Desktop has no such move, and popping the last entry crashes NavDisplay.
        stack.backOrLeave(exitApp = null)
        assertEquals(listOf<Destination>(Destination.Home), stack)

        val deeper = mutableListOf<Destination>(Destination.Models, Destination.ModelFeature("x"))
        deeper.backOrLeave(exitApp = { left++ })
        assertEquals(listOf<Destination>(Destination.Models), deeper)
        assertEquals(1, left)
    }

    @Test
    fun aTopicWaitsForAFlowTheUserStarted() {
        // ⚠ Entering clears the stack, so a pairing or checkout in progress would be lost.
        listOf(
            Destination.PairingWizard, Destination.EpcPairing, Destination.Checkout("p"),
            Destination.AccountDeletion, Destination.SettingsEncryptSetup,
        ).forEach { flow ->
            assertFalse(topicMayEnter(showNav = true, backStack = listOf(Destination.Settings, flow)), "$flow")
        }
    }

    @Test
    fun theStepDropsUnknownAndStaleTopicsAndWaitsBehindTheLock() {
        val home = listOf<Destination>(Destination.Home)
        assertEquals(TopicStep.Drop, nextTopicStep(null, stale = false, showNav = true, backStack = home))
        assertEquals(TopicStep.Drop, nextTopicStep(SettingsTopic.Models, stale = true, showNav = true, backStack = home))
        assertEquals(
            TopicStep.Wait,
            nextTopicStep(SettingsTopic.Models, stale = false, showNav = false, backStack = listOf(Destination.Locked)),
        )
        assertEquals(
            TopicStep.Enter(Destination.Models),
            nextTopicStep(SettingsTopic.Models, stale = false, showNav = true, backStack = home),
        )
    }

    @Test
    fun aTopicWaitsWhileTheForgetDeviceConfirmationIsOpen() {
        // ⚠⚠ That dialog shows the recovery phrase and is not on the back stack.
        assertEquals(
            TopicStep.Wait,
            nextTopicStep(
                SettingsTopic.Models,
                stale = false,
                showNav = true,
                backStack = listOf(Destination.Settings),
                sensitiveDialogOpen = true,
            ),
        )
    }

    @Test
    fun anUnclaimedTopicWaits() {
        assertEquals(
            TopicStep.Wait,
            nextTopicStep(SettingsTopic.Models, stale = false, showNav = true, backStack = listOf(Destination.Home), claimed = false),
        )
    }

    @Test
    fun theRequestedRegionIsPinnedOnlyWhenItIsInTheList() {
        val regions = listOf(
            app.tenshu.control.ui.screens.offlinemaps.OfflineMapRegion(regionId = "a", name = "A", byteSize = 1, installed = false),
            app.tenshu.control.ui.screens.offlinemaps.OfflineMapRegion(regionId = "b", name = "B", byteSize = 1, installed = true),
        )
        assertEquals("b", app.tenshu.control.ui.screens.offlinemaps.pinnedRegion("b", regions)?.regionId)
        kotlin.test.assertNull(app.tenshu.control.ui.screens.offlinemaps.pinnedRegion("zz", regions), "an unknown id pins nothing")
        kotlin.test.assertNull(app.tenshu.control.ui.screens.offlinemaps.pinnedRegion(null, regions))
    }
}
