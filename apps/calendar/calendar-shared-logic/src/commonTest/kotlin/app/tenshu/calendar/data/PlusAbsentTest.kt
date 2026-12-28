package app.tenshu.calendar.data

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The window read's two halves are two subscriptions (`timeline-home-load-performance.md` §12.1),
 * so an event whose rule was just added or removed can arrive in both for one emission; the day
 * list keys rows by `eventId + recurrenceId`, and a duplicate key crashes it.
 */
class PlusAbsentTest {

    @Test
    fun anIdInBothHalvesIsKeptOnceAndTheFirstCopyWins() {
        val oneOffs = listOf("a" to "one-off", "b" to "one-off")
        val series = listOf("b" to "series", "c" to "series")

        assertEquals(
            listOf("a" to "one-off", "b" to "one-off", "c" to "series"),
            oneOffs.plusAbsent(series) { it.first },
        )
    }
}
