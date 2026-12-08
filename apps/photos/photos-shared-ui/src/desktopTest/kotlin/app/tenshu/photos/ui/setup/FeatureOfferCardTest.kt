package app.tenshu.photos.ui.setup

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import org.tenshu.core.app.OpenTargetUnavailable
import org.tenshu.core.common.app.OpenTargetResult
import org.tenshu.core.common.app.SettingsTopic
import kotlin.test.Test
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlin.test.assertEquals

/** The first-run feature offer as drawn (`control-settings-topics.md` ST-3). */
@OptIn(ExperimentalTestApi::class)
class FeatureOfferCardTest {

    private class FakeSource(private val inputs: FeatureOffer.Inputs) : FeatureOfferSource {
        var answered = 0
        var installed: Set<String>? = emptySet()
        override suspend fun inputs() = inputs
        override suspend fun installedModelIds() = installed
        override suspend fun markAnswered() { answered++ }
    }

    private class FakeOpener(private val result: OpenTargetResult) : ModelSetupOpener {
        val opened = mutableListOf<SettingsTopic>()
        override suspend fun open(topic: SettingsTopic): OpenTargetResult { opened += topic; return result }
    }

    /** ⚠ Unconfined, so the fake source's answer lands before the first frame is checked. */
    private fun state(source: FeatureOfferSource) = FeatureOfferState(source, CoroutineScope(Dispatchers.Unconfined))

    private val offer = FeatureOffer.Inputs(
        answered = false,
        catalog = listOf(FeatureOffer.CatalogEntry("siglip", listOf("semanticImageSearch"), 383_000_000)),
        installedModelIds = emptySet(),
    )

    @Test
    fun setUpOpensTheFeaturePageAndEndsTheOffer() = runComposeUiTest {
        val source = FakeSource(offer)
        val opener = FakeOpener(OpenTargetResult.LaunchRequested)
        setContent { FeatureOfferCard(show = true, opener = opener, state = state(source)) }

        onNodeWithText("Search photos by description").assertIsDisplayed()
        onNodeWithText("A download of about 383 MB", substring = true).assertIsDisplayed()
        onNodeWithTag(FEATURE_OFFER_SET_UP_TAG).performClick()
        waitForIdle()

        assertEquals(listOf<SettingsTopic>(SettingsTopic.ModelCapability("semanticImageSearch")), opener.opened)
        assertEquals(1, source.answered)
        onAllNodesWithTag(FEATURE_OFFER_TAG).assertCountEquals(0)
    }

    @Test
    fun notNowEndsTheOfferWithoutOpeningAnything() = runComposeUiTest {
        val source = FakeSource(offer)
        val opener = FakeOpener(OpenTargetResult.Delivered)
        setContent { FeatureOfferCard(show = true, opener = opener, state = state(source)) }

        onNodeWithTag(FEATURE_OFFER_NOT_NOW_TAG).performClick()
        waitForIdle()

        assertEquals(emptyList(), opener.opened)
        assertEquals(1, source.answered)
        onAllNodesWithTag(FEATURE_OFFER_TAG).assertCountEquals(0)
    }

    @Test
    fun aFailedOpenSaysWhyAndKeepsTheOffer() = runComposeUiTest {
        val source = FakeSource(offer)
        val opener = FakeOpener(OpenTargetResult.Refused(OpenTargetUnavailable.Reasons.NO_HANDLER, ""))
        setContent { FeatureOfferCard(show = true, opener = opener, state = state(source)) }

        onNodeWithTag(FEATURE_OFFER_SET_UP_TAG).performClick()
        waitForIdle()

        onNodeWithText("Settings → Models", substring = true).assertIsDisplayed()
        onNodeWithTag(FEATURE_OFFER_TAG).assertIsDisplayed()
        assertEquals(0, source.answered)
    }

    @Test
    fun nothingWhenAnsweredHiddenOrUnbound() = runComposeUiTest {
        setContent {
            FeatureOfferCard(show = true, opener = FakeOpener(OpenTargetResult.Delivered), state = state(FakeSource(offer.copy(answered = true))))
            FeatureOfferCard(show = false, opener = FakeOpener(OpenTargetResult.Delivered), state = state(FakeSource(offer)))
            FeatureOfferCard(show = true, opener = null, state = state(FakeSource(offer)))
        }
        waitForIdle()
        onAllNodesWithTag(FEATURE_OFFER_TAG).assertCountEquals(0)
    }

    @Test
    fun theOfferIsReadOncePerRunAndStaysGoneOnceAnswered() = runComposeUiTest {
        var reads = 0
        val source = object : FeatureOfferSource {
            override suspend fun inputs(): FeatureOffer.Inputs { reads++; return offer }
            override suspend fun installedModelIds(): Set<String> = emptySet()
            override suspend fun markAnswered() {}
        }
        val shared = state(source)
        var shown by androidx.compose.runtime.mutableStateOf(true)
        setContent { if (shown) FeatureOfferCard(show = true, opener = FakeOpener(OpenTargetResult.Delivered), state = shared) }
        waitForIdle()
        // ⚠ Leaving the feed and coming back must not query again (the pop-in the review found).
        shown = false
        waitForIdle()
        shown = true
        waitForIdle()
        assertEquals(1, reads)
        onNodeWithTag(FEATURE_OFFER_NOT_NOW_TAG).performClick()
        waitForIdle()
        shown = false
        waitForIdle()
        shown = true
        waitForIdle()
        onAllNodesWithTag(FEATURE_OFFER_TAG).assertCountEquals(0)
    }

    @Test
    fun aModelInstalledMeanwhileTakesTheCardAway() = runComposeUiTest {
        // ⚠⚠ The review's first finding: a once-per-run snapshot kept offering a download the device had.
        val source = FakeSource(offer)
        val shared = state(source)
        var shown by androidx.compose.runtime.mutableStateOf(true)
        setContent { if (shown) FeatureOfferCard(show = true, opener = FakeOpener(OpenTargetResult.Delivered), state = shared) }
        waitForIdle()
        onNodeWithTag(FEATURE_OFFER_TAG).assertIsDisplayed()

        source.installed = setOf("siglip")
        shown = false
        waitForIdle()
        shown = true
        waitForIdle()

        onAllNodesWithTag(FEATURE_OFFER_TAG).assertCountEquals(0)
        assertEquals(0, source.answered, "installing elsewhere is not an answer to the offer")
    }

    @Test
    fun aSecondTapWhileOpeningDoesNothing() = runComposeUiTest {
        val gate = kotlinx.coroutines.CompletableDeferred<OpenTargetResult>()
        var opens = 0
        val opener = ModelSetupOpener { opens++; gate.await() }
        val shared = state(FakeSource(offer))
        setContent { FeatureOfferCard(show = true, opener = opener, state = shared) }
        onNodeWithTag(FEATURE_OFFER_SET_UP_TAG).performClick()
        onNodeWithTag(FEATURE_OFFER_SET_UP_TAG).performClick()
        waitForIdle()
        assertEquals(1, opens)
        gate.complete(OpenTargetResult.Delivered)
        waitForIdle()
        onAllNodesWithTag(FEATURE_OFFER_TAG).assertCountEquals(0)
    }

    @Test
    fun comingBackToTheFrontReChecksTheInstallList() = runComposeUiTest {
        // ⚠ Codex on the follow-up: installing in Control and returning to Photos keeps the feed
        // composed, so only a resume can notice the new model.
        val source = FakeSource(offer)
        val shared = state(source)
        val owner = object : androidx.lifecycle.LifecycleOwner {
            val registry = androidx.lifecycle.LifecycleRegistry.createUnsafe(this)
            override val lifecycle: androidx.lifecycle.Lifecycle get() = registry
        }
        owner.registry.currentState = androidx.lifecycle.Lifecycle.State.RESUMED
        setContent {
            androidx.compose.runtime.CompositionLocalProvider(androidx.lifecycle.compose.LocalLifecycleOwner provides owner) {
                FeatureOfferCard(show = true, opener = FakeOpener(OpenTargetResult.Delivered), state = shared)
            }
        }
        waitForIdle()
        onNodeWithTag(FEATURE_OFFER_TAG).assertIsDisplayed()

        owner.registry.currentState = androidx.lifecycle.Lifecycle.State.STARTED
        // ⚠ A frame while paused: a real trip to Control lasts far longer than one.
        waitForIdle()
        source.installed = setOf("siglip")
        owner.registry.currentState = androidx.lifecycle.Lifecycle.State.RESUMED
        waitForIdle()

        onAllNodesWithTag(FEATURE_OFFER_TAG).assertCountEquals(0)
    }

    @Test
    fun anUnknownReadIsRetriedWhenTheFeedBecomesEligible() = runComposeUiTest {
        var reads = 0
        var answer: FeatureOffer.Inputs = offer.copy(answered = null)
        val source = object : FeatureOfferSource {
            override suspend fun inputs(): FeatureOffer.Inputs { reads++; return answer }
            override suspend fun installedModelIds(): Set<String> = emptySet()
            override suspend fun markAnswered() {}
        }
        val shared = state(source)
        var show by androidx.compose.runtime.mutableStateOf(true)
        setContent { FeatureOfferCard(show = show, opener = FakeOpener(OpenTargetResult.Delivered), state = shared) }
        waitForIdle()
        onAllNodesWithTag(FEATURE_OFFER_TAG).assertCountEquals(0)

        // The feed empties and fills again while Photos stays in front, and identity has resolved.
        show = false
        waitForIdle()
        answer = offer
        show = true
        waitForIdle()

        onNodeWithTag(FEATURE_OFFER_TAG).assertIsDisplayed()
        assertEquals(2, reads)
    }

    @Test
    fun aRefreshInFlightWhenNotNowIsPressedDoesNotRestoreTheCard() = kotlinx.coroutines.test.runTest {
        // ⚠ The wide case: Not now lands while a re-check is waiting on the install list. ⚠ Codex's
        // narrower window, between the re-check's last "answered?" test and its write, is two lines on a
        // background thread and cannot be hit deterministically; `_card.update` in `refresh` closes it.
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val source = object : FeatureOfferSource {
            override suspend fun inputs(): FeatureOffer.Inputs = offer
            override suspend fun installedModelIds(): Set<String> { gate.await(); return emptySet() }
            override suspend fun markAnswered() {}
        }
        val shared = state(source)
        shared.refresh()
        kotlin.test.assertNotNull(shared.card.value)
        shared.refresh() // a card is up: this one waits on the install list
        shared.answer()
        gate.complete(Unit)
        kotlin.test.assertNull(shared.card.value, "a dismissed offer came back")
    }

    @Test
    fun regainingWindowFocusReChecksTheInstallList() = runComposeUiTest {
        // ⚠ Desktop: the lifecycle never leaves RESUMED, so focus is the "came back from Control" signal.
        val source = FakeSource(offer)
        val shared = state(source)
        var focused by androidx.compose.runtime.mutableStateOf(true)
        val info = object : androidx.compose.ui.platform.WindowInfo {
            override val isWindowFocused: Boolean get() = focused
        }
        setContent {
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalWindowInfo provides info) {
                FeatureOfferCard(show = true, opener = FakeOpener(OpenTargetResult.Delivered), state = shared)
            }
        }
        waitForIdle()
        onNodeWithTag(FEATURE_OFFER_TAG).assertIsDisplayed()

        focused = false
        waitForIdle()
        source.installed = setOf("siglip")
        focused = true
        waitForIdle()

        onAllNodesWithTag(FEATURE_OFFER_TAG).assertCountEquals(0)
    }

    @Test
    fun aTriggerDuringAReadIsQueuedNotDropped() = kotlinx.coroutines.test.runTest {
        // ⚠ Codex: the read in flight comes back unknown; the trigger that arrived meanwhile must run.
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var reads = 0
        val source = object : FeatureOfferSource {
            override suspend fun inputs(): FeatureOffer.Inputs {
                reads++
                return if (reads == 1) { gate.await(); offer.copy(answered = null) } else offer
            }
            override suspend fun installedModelIds(): Set<String> = emptySet()
            override suspend fun markAnswered() {}
        }
        val shared = state(source)
        shared.refresh() // waits on the gate
        shared.refresh() // arrives while the first is in flight
        gate.complete(Unit)
        assertEquals(2, reads)
        kotlin.test.assertNotNull(shared.card.value, "the queued read never ran")
    }

    @Test
    fun anUnknownReadIsRetriedOnATimerWhileTheFeedSitsThere() = kotlinx.coroutines.test.runTest {
        // ⚠ Fable on the follow-up: a slow Control at start, and no trigger would ever fire again.
        var reads = 0
        val source = object : FeatureOfferSource {
            override suspend fun inputs(): FeatureOffer.Inputs { reads++; return if (reads < 3) offer.copy(answered = null) else offer }
            override suspend fun installedModelIds(): Set<String> = emptySet()
            override suspend fun markAnswered() {}
        }
        val shared = FeatureOfferState(source, backgroundScope)
        shared.refresh()
        testScheduler.runCurrent()
        assertEquals(1, reads)
        kotlin.test.assertNull(shared.card.value)

        testScheduler.advanceTimeBy(FeatureOfferState.RETRY_AFTER * 2)
        testScheduler.runCurrent()

        assertEquals(3, reads)
        kotlin.test.assertNotNull(shared.card.value)
    }

    @Test
    fun retriesStopAtTheirLimit() = kotlinx.coroutines.test.runTest {
        var reads = 0
        val source = object : FeatureOfferSource {
            override suspend fun inputs(): FeatureOffer.Inputs { reads++; return offer.copy(answered = null) }
            override suspend fun installedModelIds(): Set<String> = emptySet()
            override suspend fun markAnswered() {}
        }
        val shared = FeatureOfferState(source, backgroundScope, maxRetries = 3)
        shared.refresh()
        testScheduler.advanceTimeBy(FeatureOfferState.RETRY_AFTER * 10)
        testScheduler.runCurrent()
        assertEquals(4, reads, "one read plus three retries, then it waits for a trigger")
    }

    @Test
    fun aCardThatIsUpGoesWhenTheFeedStopsBeingEligible() = runComposeUiTest {
        // ⚠ The selection-mode case: deleting `if (!show) return` must fail a test.
        val shared = state(FakeSource(offer))
        var show by androidx.compose.runtime.mutableStateOf(true)
        var height = -1f
        setContent {
            FeatureOfferCard(show = show, opener = FakeOpener(OpenTargetResult.Delivered), state = shared, onHeight = { height = it.value })
        }
        waitForIdle()
        onNodeWithTag(FEATURE_OFFER_TAG).assertIsDisplayed()
        kotlin.test.assertTrue(height > 0f, "the feed was not told the card's height")
        show = false
        waitForIdle()
        onAllNodesWithTag(FEATURE_OFFER_TAG).assertCountEquals(0)
        assertEquals(0f, height, "the feed kept room for a card that is gone")
    }
}
