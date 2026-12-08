package app.tenshu.ui.topics

import kotlinx.coroutines.test.runTest
import org.tenshu.core.app.OpenTargetUnavailable
import org.tenshu.core.common.app.OpenTargetResult
import org.tenshu.core.common.app.SettingsTopic
import org.tenshu.core.common.app.SettingsTopicOpener
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class SettingsTopicActionTest {

    @Test
    fun withoutAnOpener_theTapIsThePlainLaunch_orNothing() = runTest {
        val launch = {}
        assertSame(launch, settingsTopicAction(null, SettingsTopic.Storage, launch, backgroundScope))
        assertNull(settingsTopicAction(null, SettingsTopic.Storage, null, backgroundScope))
    }

    @Test
    fun aTopicThatOpens_doesNotAlsoLaunchControl() = runTest {
        val opened = mutableListOf<SettingsTopic>()
        var launches = 0
        val action = settingsTopicAction(
            opener = SettingsTopicOpener { opened += it; OpenTargetResult.LaunchRequested },
            topic = SettingsTopic.Storage,
            fallback = { launches++ },
            scope = this,
        )!!
        action()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf<SettingsTopic>(SettingsTopic.Storage), opened)
        assertEquals(0, launches)
    }

    @Test
    fun aTopicThatDoesNotOpen_stillOpensControl() = runTest {
        val results = listOf(
            OpenTargetResult.Unreachable,
            OpenTargetResult.Refused(OpenTargetUnavailable.Reasons.NO_HANDLER, "old"),
        )
        for (result in results) {
            var launches = 0
            settingsTopicAction(SettingsTopicOpener { result }, SettingsTopic.Storage, { launches++ }, this)!!()
            testScheduler.advanceUntilIdle()
            assertEquals(1, launches, "after $result")
        }
    }

    @Test
    fun noPlainLaunchToFallBackTo_meansNoButton_evenWithAnOpener() = runTest {
        val opener = SettingsTopicOpener { OpenTargetResult.Delivered }
        assertNull(settingsTopicAction(opener, SettingsTopic.Storage, null, backgroundScope))
    }
}
