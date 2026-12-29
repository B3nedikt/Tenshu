package app.tenshu.timeline.data

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The traces read's burst filter (`timeline-home-load-performance.md` §6.2). */
class CoalesceBurstsTest {

    @Test
    fun aBurstPassesItsFirstValueAndItsLastNothingBetween() = runTest {
        val out = flow {
            (1..30).forEach { emit(it); delay(5) }
        }.coalesceBursts(250).toList()

        assertEquals(1, out.first(), "the first value waited for the window")
        assertEquals(30, out.last(), "the burst's last value was dropped")
        assertEquals(listOf(1, 30), out, "a 150 ms burst crossed the 250 ms window more than once")
    }

    @Test
    fun valuesFurtherApartThanTheWindowAllPass() = runTest {
        val out = flow { (1..4).forEach { emit(it); delay(300) } }.coalesceBursts(250).toList()
        assertEquals(listOf(1, 2, 3, 4), out)
    }
}
