package app.tenshu.ui.format

import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.Test
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlinx.datetime.TimeZone

@OptIn(ExperimentalTestApi::class)
class WallClockTest {

    private class MutableClock(var ms: Long) : Clock {
        override fun now(): Instant = Instant.fromEpochMilliseconds(ms)
    }

    @Test
    fun aTickPicksUpBothTheNewTimeAndTheNewZone() = runComposeUiTest {
        val clock = MutableClock(1_000L)
        var zone: TimeZone = TimeZone.UTC
        val readZone = { zone }
        setContent {
            val wallClock by rememberWallClock(clock, readZone, interval = 10.milliseconds)
            Text("${wallClock.nowMs} ${wallClock.timeZone.id}")
        }
        onNodeWithText("1000 UTC").assertIsDisplayed()

        clock.ms = 61_000L
        zone = TimeZone.of("Asia/Tokyo")

        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithText("61000 Asia/Tokyo").fetchSemanticsNodes().isNotEmpty()
        }
    }
}
