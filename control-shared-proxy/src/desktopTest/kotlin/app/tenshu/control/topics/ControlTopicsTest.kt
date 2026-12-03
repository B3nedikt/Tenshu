package app.tenshu.control.topics

import app.tenshu.control.di.callerIsFrontmostOnMac
import org.tenshu.core.common.app.HandlerTable
import org.tenshu.core.common.app.SettingsTopic
import org.tenshu.core.common.createTestContext
import org.tenshu.core.entity.DataId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class ControlTopicsTest {

    private val context = createTestContext()

    @Test
    fun aTopicIsHeldUntilConsumedAndRaisesTheWindow() {
        val topics = ControlTopics()
        var raised = 0
        topics.raise = { raised++ }
        val target = SettingsTopic.Models.toDataId(context)

        assertTrue(topics.deliver(target))
        assertEquals(target, topics.pending.value)
        assertEquals(1, raised)

        // ⚠⚠ Consumed once, so a rebuilt composition (an Android rotation) does not open it again.
        topics.consume(target)
        assertNull(topics.pending.value)
    }

    @Test
    fun aNewerTopicSurvivesTheOlderOnesConsume() {
        val topics = ControlTopics()
        val older = SettingsTopic.Models.toDataId(context)
        val newer = SettingsTopic.Storage.toDataId(context)
        topics.deliver(older)
        topics.deliver(newer)

        topics.consume(older)

        assertEquals(newer, topics.pending.value)
    }

    @Test
    fun aRowIsNeverATopic() {
        val topics = ControlTopics()
        val row = DataId.StringDataId.create(context = context, type = HandlerTable.FILE_TYPE, keyValue = "models")

        assertFalse(topics.deliver(row))
        assertNull(topics.pending.value)
    }

    @Test
    fun onlyTheFrontmostCallerPasses() {
        assertEquals(true, callerIsFrontmostOnMac("app.tenshu.photos.ios", frontmost = { "app.tenshu.photos.ios" }))
        assertEquals(false, callerIsFrontmostOnMac("app.tenshu.photos.ios", frontmost = { "com.apple.Safari" }))
        // ⚠⚠ Unknown is read as no by the resolver: no front app, or no attested caller.
        assertNull(callerIsFrontmostOnMac("app.tenshu.photos.ios", frontmost = { null }))
        assertNull(callerIsFrontmostOnMac(null, frontmost = { "app.tenshu.photos.ios" }))
    }

    @Test
    fun aClaimedTopicMayWaitThroughTheLockButNotForever() {
        val time = TestTimeSource()
        val topics = ControlTopics(time)
        assertFalse(topics.isStale())

        topics.deliver(SettingsTopic.Models.toDataId(context))
        topics.onScreenVisible(true)
        assertTrue(topics.isClaimed())
        time += ControlTopics.MAX_WAIT - 1.seconds
        assertFalse(topics.isStale())
        time += 2.seconds
        assertTrue(topics.isStale())
    }

    @Test
    fun aTopicControlNeverCameUpForIsDroppedQuickly() {
        // ⚠⚠ A caller that never fires its ticket must not leave a page for the next ordinary visit.
        val time = TestTimeSource()
        val topics = ControlTopics(time)
        topics.deliver(SettingsTopic.Models.toDataId(context))
        assertFalse(topics.isClaimed())
        assertFalse(topics.isStale())

        time += ControlTopics.CLAIM_WINDOW + 1.seconds
        assertTrue(topics.isStale())
        // A screen starting late does not claim it.
        topics.onScreenVisible(true)
        assertFalse(topics.isClaimed())
    }

    @Test
    fun aScreenStartingInTimeClaimsAndVisibilityIsCounted() {
        val time = TestTimeSource()
        val topics = ControlTopics(time)
        topics.deliver(SettingsTopic.Storage.toDataId(context))
        time += 3.seconds
        topics.onScreenVisible(true)
        assertTrue(topics.isClaimed())
        assertTrue(topics.isVisible)

        // ⚠ Two Control activities: one stopping after the other started leaves Control visible.
        topics.onScreenVisible(true)
        topics.onScreenVisible(false)
        assertTrue(topics.isVisible)
        topics.onScreenVisible(false)
        assertFalse(topics.isVisible)
        topics.onScreenVisible(false)
        assertFalse(topics.isVisible)
    }

    @Test
    fun aDesktopRaiseClaimsAtOnce() {
        val topics = ControlTopics(TestTimeSource())
        topics.raise = {}
        topics.deliver(SettingsTopic.Models.toDataId(context))
        assertTrue(topics.isClaimed())
        assertTrue(ControlTopics.MAX_WAIT <= 5.minutes)
    }
}
