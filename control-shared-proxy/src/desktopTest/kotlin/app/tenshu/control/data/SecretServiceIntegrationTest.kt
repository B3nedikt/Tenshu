package app.tenshu.control.data

import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.junit.Assume.assumeTrue
import java.util.Base64
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Linux wrapping-key store against a **real** Secret Service on the session bus (GNOME Keyring,
 * KWallet, KeePassXC). Every test here is skipped by name when no session bus offers
 * `org.freedesktop.secrets`; `SecretServiceWrappingKeyStoreTest` covers the rules on every host.
 *
 * Each test works on an item of its own (a random `service` attribute) and removes it afterwards, so
 * it is safe on a desktop's own keyring. ⚠ The one test that **locks** the keyring runs only where
 * `TENSHU_SECRET_SERVICE_TEST_MAY_LOCK=1` says the keyring is a throwaway one
 * (`scripts/secret-service-test.sh` starts such a keyring); on a real desktop it would lock the user's
 * login keyring and raise its password prompt.
 */
class SecretServiceIntegrationTest {

    // A short prompt wait: where no prompter can show (a headless session) the service dismisses at once.
    private val service = SessionBusSecretService(unlockPromptTimeoutSeconds = 10)
    private val attributes = SecretServiceWrappingKeyStore.attributesFor("app.tenshu.control.test.${UUID.randomUUID()}")
    private val label = "Tenshu Control integration test (safe to delete)"

    private fun store() = SecretServiceWrappingKeyStore(service, attributes, label)

    private fun <T> connected(block: (SecretServiceConnection) -> T): T = assertNotNull(service.connect()).use(block)

    private fun assumeSecretService() {
        val offered = runCatching { service.connect()?.use { true } ?: false }.getOrDefault(false)
        assumeTrue("needs a Secret Service on the session bus (org.freedesktop.secrets)", offered)
        val usable = connected { c -> c.defaultCollection()?.let { !c.isLocked(it) } ?: false }
        assumeTrue("needs an unlocked default keyring in that Secret Service", usable)
    }

    @AfterTest
    fun removeTheTestItems() {
        runCatching { store().clear() }
    }

    @Test
    fun aKeyMintedInTheRealKeyringIsReadBackByTheNextLaunch() {
        assumeSecretService()

        val first = store()
        val key = assertNotNull(first.loadOrCreate())
        assertEquals(32, key.size)
        assertEquals(KeyAtRest.KEPT, first.state)

        assertContentEquals(key, store().loadOrCreate(), "a second launch must read the same key")
        connected { c ->
            val item = c.search(attributes).unlocked.single()
            assertContentEquals(Base64.getEncoder().encode(key), c.secretOf(item), "the keyring holds the key as Base64 text")
            assertTrue(c.createdAt(item) > 0)
        }
    }

    /** `CreateItem(replace = false)` against the real service: an existing item survives a new key. */
    @Test
    fun anItemThatIsNotAKeySurvivesTheNewKeyAddedBesideIt() {
        assumeSecretService()
        val notAKey = "edited by hand".encodeToByteArray()
        connected { c -> c.createItem(assertNotNull(c.defaultCollection()), label, attributes, notAKey) }

        val key = assertNotNull(store().loadOrCreate())

        connected { c ->
            val secrets = c.search(attributes).unlocked.map(c::secretOf)
            assertEquals(2, secrets.size, "the item that was there must still be there")
            assertTrue(secrets.any { it.contentEquals(notAKey) })
            assertTrue(secrets.any { it.contentEquals(Base64.getEncoder().encode(key)) })
        }
        assertContentEquals(key, store().loadOrCreate())
    }

    @Test
    fun theKeyCrossesTheBusEncrypted() {
        assumeSecretService()
        val connection = assertNotNull(service.connect()) as DBusSecretServiceConnection
        connection.use {
            val encrypted = runCatching { it.transferIsEncrypted }.getOrDefault(false)
            assumeTrue("needs a provider that offers ${SecretTransferSession.DH_ALGORITHM}", encrypted)
            // A value long enough to span several cipher blocks, through a real seal and unseal.
            val secret = ByteArray(100) { i -> i.toByte() }
            it.createItem(assertNotNull(it.defaultCollection()), label, attributes, secret)
            assertContentEquals(secret, it.secretOf(it.search(attributes).unlocked.single()))
        }
    }

    @Test
    fun clearRemovesTheItemFromTheRealKeyring() {
        assumeSecretService()
        val store = store()
        assertNotNull(store.loadOrCreate())

        store.clear()

        connected { c -> assertEquals(SecretSearch(emptyList(), emptyList()), c.search(attributes)) }
    }

    /**
     * ⚠⚠ The real service's locked keyring: no key comes back, no second key is made, and the item is
     * still there. Where a prompter can show, the service asks for the password instead and this
     * launch waits for it; in a headless throwaway session it dismisses at once.
     */
    @Test
    fun aLockedRealKeyringGivesNoKey_andKeepsTheOneItHolds() {
        assumeSecretService()
        // ⚠⚠ The value is the address of the bus that may be locked, not a flag: a build daemon that
        // kept another environment would otherwise lock the desktop's real login keyring.
        val mayLock = System.getenv("TENSHU_SECRET_SERVICE_TEST_MAY_LOCK").orEmpty()
        assumeTrue(
            "needs TENSHU_SECRET_SERVICE_TEST_MAY_LOCK=<this session bus's address>: it locks the keyring, so only on a throwaway one",
            mayLock.isNotBlank() && mayLock == System.getenv("DBUS_SESSION_BUS_ADDRESS"),
        )
        assertNotNull(store().loadOrCreate())
        val collection = connected { assertNotNull(it.defaultCollection()) }
        lock(collection)
        assumeTrue("the service did not lock the keyring without a prompt", connected { it.isLocked(collection) })

        val locked = store()
        assertNull(locked.loadOrCreate())
        assertEquals(KeyAtRest.KEYRING_LOCKED, locked.state)
        connected { c ->
            val found = c.search(attributes)
            assertEquals(1, found.unlocked.size + found.locked.size, "the key's item is still the only one")
        }
        assertNull(store().loadOrCreate(), "and a second launch does not mint one either")
    }

    private fun lock(collection: String) {
        val address = assertNotNull(SessionBusSecretService.sessionBusAddress(System::getenv))
        DBusConnectionBuilder.forAddress(address).withShared(false).build().use { bus ->
            bus.getRemoteObject(SessionBusSecretService.SECRETS_BUS_NAME, "/org/freedesktop/secrets", SecretServiceApi::class.java)
                .Lock(listOf(DBusPath(collection)))
        }
    }
}
