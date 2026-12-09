package org.tenshu.core.common.app

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.tenshu.core.entity.DataId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OpenTargetInboxTest {

    private fun target(key: String) =
        DataId.StringDataId.create(context = null, type = "tenshu/file", keyValue = key)

    @Test
    fun aTargetDeliveredBeforeTheFirstCollectorStillReachesIt() = runTest {
        val inbox = OpenTargetInbox()
        inbox.deliver(target("/a.jpg"))

        assertEquals(target("/a.jpg"), inbox.unhandledTargets.first())
    }

    @Test
    fun aRecreatedCollectorIsNotHandedATargetAlreadyActedOn() = runTest {
        val inbox = OpenTargetInbox()
        inbox.deliver(target("/a.jpg"))
        inbox.unhandledTargets.first()

        val seen = mutableListOf<DataId>()
        val recreated = launch { inbox.unhandledTargets.collect { seen += it } }
        advanceUntilIdle()
        recreated.cancel()

        assertTrue(seen.isEmpty(), "a rotation must not reopen $seen")
    }

    @Test
    fun theSameTargetAskedForAgainIsDeliveredAgain() = runTest {
        val inbox = OpenTargetInbox()
        val received = async(start = CoroutineStart.UNDISPATCHED) {
            inbox.unhandledTargets.take(2).toList()
        }

        inbox.deliver(target("/a.jpg"))
        advanceUntilIdle()
        inbox.deliver(target("/a.jpg"))
        advanceUntilIdle()

        assertEquals(listOf(target("/a.jpg"), target("/a.jpg")), received.await())
    }
}
