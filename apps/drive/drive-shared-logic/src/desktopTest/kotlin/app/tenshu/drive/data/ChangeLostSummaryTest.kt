package app.tenshu.drive.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Change-lost notices fold into one message. One message per notice read as a broken Dismiss button:
 * twelve notices on a real phone, each tap swapping in the next near-identical sentence.
 */
class ChangeLostSummaryTest {

    private fun notice(n: Int) = ChangeLostModel(id = "id-$n", fileName = "IMG_000$n.HEIC", path = "/Photos/IMG_000$n.HEIC")

    @Test
    fun `nothing open says nothing`() {
        assertNull(ChangeLostSummary.of(emptyList(), emptySet()))
        assertNull(ChangeLostSummary.of(listOf(notice(1), notice(2)), setOf("id-1", "id-2")))
    }

    @Test
    fun `names the newest and covers every open notice`() {
        val summary = ChangeLostSummary.of(listOf(notice(7), notice(8), notice(6)), emptySet())!!
        assertEquals(notice(7), summary.newest)
        assertEquals(listOf("id-7", "id-8", "id-6"), summary.ids)
        assertEquals(2, summary.others)
    }

    @Test
    fun `dismissing what was shown clears the message in one step`() {
        val notices = listOf(notice(7), notice(8), notice(6))
        val shown = ChangeLostSummary.of(notices, emptySet())!!
        assertNull(ChangeLostSummary.of(notices, shown.ids.toSet()))
    }

    @Test
    fun `a notice that arrives after the message was shown survives the dismiss`() {
        val shown = ChangeLostSummary.of(listOf(notice(7), notice(8)), emptySet())!!
        val after = ChangeLostSummary.of(listOf(notice(9), notice(7), notice(8)), shown.ids.toSet())!!
        assertEquals(notice(9), after.newest)
        assertEquals(0, after.others)
    }
}
