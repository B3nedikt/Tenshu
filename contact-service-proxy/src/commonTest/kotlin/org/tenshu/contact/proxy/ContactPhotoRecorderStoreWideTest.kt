package org.tenshu.contact.proxy

import org.tenshu.contact.test.createContactTestRegistry
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.core.common.storeWideCopiesOf
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `core-session-proxy-context.md` SC1b: [ContactPhotoSupersededRecorder] is one store-wide copy on
 * the proxy and on no session's registry, so a card saved or deleted through any session, the proxy
 * caller or ingest is noted once (the proxy registry dispatches each of its observers once per save
 * through any context, `ProxyObserverRegistryTest`).
 */
class ContactPhotoRecorderStoreWideTest {

    @Test
    fun theRecorderIsOneCopyOnTheProxy() {
        val proxy = TestProxy(schemaRegistry = createContactTestRegistry())
        val photos = InMemoryFileDatabase()
        val sessions = listOf("app.contacts", "app.control").map { clientId ->
            proxy.clientRegistry.getExecutionContext(clientId).also { it.initContactService { photos } }
        }
        val store = proxy.clientRegistry.proxy
        assertEquals(
            listOf("proxy"),
            storeWideCopiesOf(store, sessions + store.caller) { it is ContactPhotoSupersededRecorder },
        )
    }
}
