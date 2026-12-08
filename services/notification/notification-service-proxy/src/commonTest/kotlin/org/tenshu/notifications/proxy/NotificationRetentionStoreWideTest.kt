package org.tenshu.notifications.proxy

import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.relation.relationReference
import org.tenshu.core.common.storeWideCopiesOf
import org.tenshu.core.notifications.AppRegisteredNotification
import org.tenshu.core.notifications.Notification
import org.tenshu.core.notifications.NotificationService
import org.tenshu.notifications.test.createNotificationProxy
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `core-session-proxy-context.md` SC1b: [NotificationRetention] is one store-wide copy on the
 * proxy, so a notice saved through any session or the proxy caller reaches it once.
 */
class NotificationRetentionStoreWideTest {

    @Test
    fun theRetentionIsOneCopyOnTheProxy() = runTest {
        val proxy = createNotificationProxy(this)
        val (control, drive) = twoSessions(proxy)
        val store = proxy.clientRegistry.proxy
        assertEquals(
            listOf("proxy"),
            storeWideCopiesOf(store, listOf(proxy.sessionContext, control, drive, store.caller)) {
                it is NotificationRetention
            },
        )
    }

    /** Notices saved through the proxy caller, which no session's copy saw, keep the log at the cap. */
    @Test
    fun noticesSavedThroughTheProxyCaller_keepTheLogAtTheCap() = runTest {
        val proxy = createNotificationProxy(this)
        twoSessions(proxy)
        val caller = proxy.clientRegistry.proxy.caller
        repeat(NotificationRetention.RETAIN_ROWS + 1) {
            caller.saveData(AppRegisteredNotification.create(caller.context, uuid = "n$it", timestamp = it.toLong(), appName = "App"))
        }
        advanceUntilIdle()
        runCurrent()

        assertEquals(NotificationRetention.RETAIN_ROWS, notices(caller).size)
    }

    private fun kotlinx.coroutines.test.TestScope.twoSessions(proxy: TestProxy): Pair<SessionContext, SessionContext> {
        fun session(clientId: String) = proxy.clientRegistry.getSessionContext(clientId).also {
            it.initNotificationService(tombstoneEmitterHolder = null, retentionScope = backgroundScope)
        }
        return session("control") to session("drive")
    }

    private fun notices(context: SessionContext): List<Notification> =
        context.getArrayData(context.relationReference(NotificationService.Relations.NOTIFICATIONS))
            ?.toList().orEmpty().filterIsInstance<Notification>()
}
