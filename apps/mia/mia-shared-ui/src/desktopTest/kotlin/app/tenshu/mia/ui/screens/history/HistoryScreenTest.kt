package app.tenshu.mia.ui.screens.history

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.runtime.mutableStateOf
import app.tenshu.mia.data.ConversationRepository
import app.tenshu.mia.data.MockConversationRepository
import app.tenshu.mia.model.Conversation
import app.tenshu.ui.format.WallClock
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant
import kotlinx.coroutines.flow.flowOf
import kotlinx.datetime.TimeZone
import app.tenshu.mia.composeVmTest

@OptIn(ExperimentalTestApi::class)
class HistoryScreenTest {

    @Test
    fun seededSessionsListAndOpen() = composeVmTest { vms ->
        val vm = vms.own(MiaHistoryViewModel(MockConversationRepository()))
        var opened: String? = null
        setContent {
            TenshuTheme {
                HistoryScreen(viewModel = vm, onOpen = { opened = it })
            }
        }

        waitUntil {
            onAllNodesWithText("Show me photos from the lake", useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("Where was that ramen place?", useUnmergedTree = true).assertIsDisplayed()

        onNodeWithText("Show me photos from the lake", useUnmergedTree = true).performClick()
        waitUntil { opened != null }
        assertEquals("conversation-1", opened)
    }

    @Test
    fun aZoneChangeRedatesTheConversations() = composeVmTest { vms ->
        val startedAt = Instant.parse("2026-11-21T23:30:00Z")
        val conversation = Conversation("late", startedAt, "Late question", emptyList())
        val repository = object : ConversationRepository by MockConversationRepository() {
            override fun history() = flowOf(listOf(conversation))
        }
        val vm = vms.own(MiaHistoryViewModel(repository))
        val wallClock = mutableStateOf(WallClock(startedAt.toEpochMilliseconds(), TimeZone.UTC))
        setContent {
            TenshuTheme {
                HistoryScreen(viewModel = vm, onOpen = {}, wallClock = wallClock)
            }
        }
        waitUntil {
            onAllNodesWithText("2026-11-21", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }

        wallClock.value = wallClock.value.copy(timeZone = TimeZone.of("Asia/Tokyo"))
        waitForIdle()

        onNodeWithText("2026-11-22", useUnmergedTree = true).assertIsDisplayed()
    }
}
