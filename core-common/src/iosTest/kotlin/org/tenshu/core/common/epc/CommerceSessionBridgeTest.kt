package org.tenshu.core.common.epc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [CommerceSessionBridge] against an in-memory Keychain: the coordinates the token lives at (Drive reads it from the
 * same ones), and that a sign-out removes it rather than leaving a live session readable.
 */
class CommerceSessionBridgeTest {

    private class FakeKeychain : SharedKeychainWriter, SharedKeychainReader {
        val items = mutableMapOf<Triple<String, String, String>, ByteArray>()
        var writes = 0
        var deletes = 0

        override fun write(service: String, account: String, accessGroup: String, value: ByteArray): Boolean {
            writes++
            items[Triple(service, account, accessGroup)] = value
            return true
        }

        override fun delete(service: String, account: String, accessGroup: String) {
            deletes++
            items.remove(Triple(service, account, accessGroup))
        }

        override fun read(service: String, account: String, accessGroup: String): ByteArray? =
            items[Triple(service, account, accessGroup)]
    }

    @Test
    fun a_published_token_is_read_back_from_the_shared_group() {
        val keychain = FakeKeychain()
        val bridge = CommerceSessionBridge(keychain, keychain)

        assertTrue(bridge.publish("session-abc"))

        assertEquals("session-abc", bridge.read())
        assertEquals(
            setOf(Triple("app.tenshu.commerce.session", "session-token", "app.tenshu.shared")),
            keychain.items.keys,
        )
    }

    @Test
    fun a_null_token_clears_the_published_one() {
        val keychain = FakeKeychain()
        val bridge = CommerceSessionBridge(keychain, keychain)
        bridge.publish("session-abc")

        bridge.publish(null)

        assertNull(bridge.read())
        assertTrue(keychain.items.isEmpty())
    }

    @Test
    fun a_blank_token_clears_too_and_a_blank_item_reads_as_none() {
        val keychain = FakeKeychain()
        val bridge = CommerceSessionBridge(keychain, keychain)
        bridge.publish("session-abc")

        bridge.publish("  ")
        assertNull(bridge.read())

        keychain.write("app.tenshu.commerce.session", "session-token", "app.tenshu.shared", " ".encodeToByteArray())
        assertNull(bridge.read())
    }

    @Test
    fun clear_removes_the_item() {
        val keychain = FakeKeychain()
        val bridge = CommerceSessionBridge(keychain, keychain)
        bridge.publish("session-abc")

        bridge.clear()

        assertNull(bridge.read())
    }

    @Test
    fun an_unchanged_token_is_not_rewritten() {
        val keychain = FakeKeychain()
        val bridge = CommerceSessionBridge(keychain, keychain)
        bridge.publish("session-abc")
        val writes = keychain.writes

        assertTrue(bridge.publish("session-abc"))

        assertEquals(writes, keychain.writes, "Control's start reconciles every launch; an equal value must not churn")
    }

    @Test
    fun clearing_an_empty_bridge_touches_nothing() {
        val keychain = FakeKeychain()
        val bridge = CommerceSessionBridge(keychain, keychain)

        assertTrue(bridge.publish(null))

        assertEquals(0, keychain.deletes)
    }
}
