package app.tenshu.control.notifications

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** `photos-feature-onboarding.md` §20: what the macOS menu-bar agent is given to post. */
class FeatureSetupNoticeBoardTest {

    private var clock = 1_000_000L
    private val board = FeatureSetupNoticeBoard(now = { clock }, keepMillis = 600_000L)

    @Test
    fun aSetupIsKeptForTheAgentToSay() {
        board.turnedOn("app.tenshu.photos.ios", listOf("FACE_CLUSTERING"))
        val notice = board.current().single()
        assertEquals("app.tenshu.photos.ios", notice.callerId)
        assertEquals(listOf("FACE_CLUSTERING"), notice.features)
    }

    @Test
    fun aSecondPressReplacesTheFirstWithANewKeySoItIsSaidAgain() {
        board.turnedOn("app.tenshu.photos.ios", listOf("FACE_CLUSTERING"))
        val first = board.current().single().key
        clock += 1_000
        board.turnedOn("app.tenshu.photos.ios", listOf("PET_RECOGNITION"))
        val second = board.current().single()
        assertNotEquals(first, second.key)
        assertEquals(listOf("PET_RECOGNITION"), second.features)
    }

    @Test
    fun eachAppHasItsOwnNoticeNewestFirst() {
        board.turnedOn("a", listOf("FACE_CLUSTERING"))
        clock += 1_000
        board.turnedOn("b", listOf("FACE_CLUSTERING"))
        assertEquals(listOf("b", "a"), board.current().map { it.callerId })
    }

    @Test
    fun anOldSetupIsHistoryNotNews() {
        board.turnedOn("a", listOf("FACE_CLUSTERING"))
        clock += 600_001
        assertTrue(board.current().isEmpty())
    }

    @Test
    fun nothingTurnedOnIsNothingToSay() {
        board.turnedOn("a", emptyList())
        assertTrue(board.current().isEmpty())
    }
}
