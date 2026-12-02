package app.tenshu.control.data

import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Linux wrapping-key store's rules, over a fake keyring so they run on every host. The real
 * session-bus calls are pinned by `SecretServiceIntegrationTest`, which needs a Secret Service.
 *
 * ⚠⚠ The ones that matter most are the refusals: a keyring that is locked, absent or failing must
 * leave whatever it holds untouched and must never be answered with a new key.
 */
class SecretServiceWrappingKeyStoreTest {

    private val dir: File = Files.createTempDirectory("secret-service-store").toFile()

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private val attributes = SecretServiceWrappingKeyStore.attributesFor("app.tenshu.control.desktop.master-key-store")

    private fun store(keyring: FakeKeyring) = SecretServiceWrappingKeyStore(keyring, attributes)

    private fun encoded(key: ByteArray): ByteArray = Base64.getEncoder().encode(key)

    @Test
    fun firstRun_mintsAKey_andARestartReadsTheSameOne() {
        val keyring = FakeKeyring()

        val first = store(keyring)
        val key = assertNotNull(first.loadOrCreate())
        assertEquals(32, key.size)
        assertEquals(KeyAtRest.KEPT, first.state)
        val item = keyring.items.single()
        assertEquals(attributes, item.attributes)
        assertEquals(SecretServiceWrappingKeyStore.ITEM_LABEL, item.label)

        assertContentEquals(key, store(keyring).loadOrCreate(), "a restart must read the same key back")
        assertEquals(1, keyring.items.size, "an existing key is read, never minted again")
    }

    @Test
    fun noSecretServiceMeansNoKey_andSaysWhy() {
        val keyring = FakeKeyring(reachable = false)
        val store = store(keyring)

        assertNull(store.loadOrCreate())
        assertEquals(KeyAtRest.NO_KEYRING, store.state)
    }

    @Test
    fun aServiceWithNoDefaultKeyringMeansNoKey_andNothingIsCreated() {
        val keyring = FakeKeyring(hasDefaultCollection = false)
        val store = store(keyring)

        assertNull(store.loadOrCreate())
        assertEquals(KeyAtRest.NO_KEYRING, store.state)
        assertEquals(0, keyring.creates)
    }

    /**
     * ⚠⚠ The failure this store exists to prevent. The key is there, the keyring is locked and the
     * user does not unlock it: reading that as "no key yet" would mint a second key, and every secret
     * under the first would be undecryptable from then on.
     */
    @Test
    fun aLockedKeyringThatStaysLocked_keepsItsKey_andNoNewKeyIsMade() {
        val keyring = FakeKeyring()
        val key = assertNotNull(store(keyring).loadOrCreate())
        keyring.locked = true
        keyring.unlockSucceeds = false

        val store = store(keyring)
        assertNull(store.loadOrCreate())
        assertEquals(KeyAtRest.KEYRING_LOCKED, store.state)
        assertEquals(1, keyring.unlockRequests, "the user is asked once")
        assertEquals(1, keyring.creates, "only the first run's key was ever created")
        assertEquals(0, keyring.deletes)

        keyring.locked = false
        assertContentEquals(key, store(keyring).loadOrCreate(), "unlocked on a later launch: the same key")
    }

    /**
     * A launch that gives up on a locked keyring still closes the connection it opened: nothing is
     * left holding the bus for a prompt this launch no longer waits on.
     */
    @Test
    fun aKeyringLeftLockedStillClosesItsConnection() {
        val keyring = FakeKeyring().apply { locked = true; unlockSucceeds = false }

        assertNull(store(keyring).loadOrCreate())

        assertEquals(1, keyring.unlockRequests)
        assertEquals(0, keyring.openConnections, "the connection that raised the prompt is closed")
    }

    /** Every other way out closes its connection too: a key kept, and a call that fails. */
    @Test
    fun aKeptKeyAndAFailedCallBothCloseTheirConnection() {
        val keyring = FakeKeyring()
        assertNotNull(store(keyring).loadOrCreate())
        assertEquals(0, keyring.openConnections)

        keyring.searchesFail = true
        assertNull(store(keyring).loadOrCreate())
        assertEquals(0, keyring.openConnections)
    }

    /** A provider that cannot search a locked keyring at all reports no item, locked or otherwise. */
    @Test
    fun aLockedKeyringThatHidesItsItems_isStillNotAFirstRun() {
        val keyring = FakeKeyring(searchSeesLockedItems = false)
        store(keyring).loadOrCreate()
        keyring.locked = true
        keyring.unlockSucceeds = false

        val store = store(keyring)
        assertNull(store.loadOrCreate())
        assertEquals(KeyAtRest.KEYRING_LOCKED, store.state)
        assertEquals(1, keyring.creates)
    }

    @Test
    fun aLockedKeyringTheUserUnlocks_givesItsKeyBack() {
        val keyring = FakeKeyring()
        val key = assertNotNull(store(keyring).loadOrCreate())
        keyring.locked = true

        val store = store(keyring)
        assertContentEquals(key, store.loadOrCreate())
        assertEquals(KeyAtRest.KEPT, store.state)
        assertEquals(1, keyring.unlockRequests)
        assertEquals(1, keyring.creates)
    }

    @Test
    fun aFirstRunOnALockedKeyringMintsOnlyAfterItIsUnlocked() {
        val keyring = FakeKeyring().apply { locked = true }

        assertNotNull(store(keyring).loadOrCreate())
        assertEquals(1, keyring.unlockRequests)
        assertFalse(keyring.locked)
        assertEquals(1, keyring.items.size)
    }

    /** Our item sits in a second keyring that is locked, while the default one is open. */
    @Test
    fun ourItemInAnotherLockedKeyring_isNotAFirstRunEither() {
        val keyring = FakeKeyring()
        keyring.items += FakeKeyring.Item(
            path = "/org/freedesktop/secrets/collection/other/1",
            attributes = attributes,
            secret = encoded(ByteArray(32) { 7 }),
            locked = true,
        )
        keyring.unlockSucceeds = false

        val store = store(keyring)
        assertNull(store.loadOrCreate())
        assertEquals(KeyAtRest.KEYRING_LOCKED, store.state)
        assertEquals(0, keyring.creates)
    }

    /**
     * ⚠ An item that opens but is not a key (edited by hand, damaged) is not used and not removed.
     * A new key goes in beside it and is the one every later launch reads: one re-pair, as on Windows.
     */
    @Test
    fun anItemOfTheWrongLengthIsLeftInPlace_andANewKeyLastsAcrossRestarts() {
        val keyring = FakeKeyring()
        val damaged = keyring.put(attributes, encoded(ByteArray(16) { 1 }))

        val fresh = assertNotNull(store(keyring).loadOrCreate())
        assertEquals(32, fresh.size)
        assertEquals(2, keyring.items.size)
        assertContentEquals(encoded(ByteArray(16) { 1 }), keyring.items.first { it.path == damaged }.secret, "the old item is untouched")
        assertEquals(0, keyring.deletes)

        assertContentEquals(fresh, store(keyring).loadOrCreate(), "the next start reads the new key: one re-pair, not one per launch")
        assertEquals(2, keyring.items.size)
    }

    @Test
    fun anItemThatIsNotBase64IsNotAKey() {
        val keyring = FakeKeyring()
        keyring.put(attributes, "not base64 at all !!".encodeToByteArray())

        assertEquals(32, assertNotNull(store(keyring).loadOrCreate()).size)
        assertEquals(2, keyring.items.size)
    }

    /**
     * ⚠⚠ An item that is there but cannot be read (the service refuses, the session breaks) is
     * not "no key": nothing is created, nothing is removed, and this launch runs in memory.
     */
    @Test
    fun anItemThatCannotBeReadIsNeverReplaced() {
        val keyring = FakeKeyring()
        val key = assertNotNull(store(keyring).loadOrCreate())
        keyring.readsFail = true

        val store = store(keyring)
        assertNull(store.loadOrCreate())
        assertEquals(KeyAtRest.KEYRING_UNREADABLE, store.state, "an item that exists is not a missing keyring")
        assertEquals(1, keyring.creates, "no second key")
        assertEquals(0, keyring.deletes)
        assertContentEquals(encoded(key), keyring.items.single().secret)

        keyring.readsFail = false
        assertContentEquals(key, store(keyring).loadOrCreate(), "the service recovers: the same key")
    }

    @Test
    fun aSearchThatFailsIsNotAnEmptySearch() {
        val keyring = FakeKeyring()
        store(keyring).loadOrCreate()
        keyring.searchesFail = true

        val store = store(keyring)
        assertNull(store.loadOrCreate())
        assertEquals(KeyAtRest.KEYRING_UNREADABLE, store.state, "the key is there; the service just did not answer")
        assertEquals(1, keyring.creates)
    }

    /** Two Controls on a first run: both add a key, both must end on the same one. */
    @Test
    fun whenTwoKeysExistTheOldestWins() {
        val keyring = FakeKeyring()
        val older = ByteArray(32) { 1 }
        val newer = ByteArray(32) { 2 }
        keyring.put(attributes, encoded(newer), created = 200)
        keyring.put(attributes, encoded(older), created = 100)

        assertContentEquals(older, store(keyring).loadOrCreate())
    }

    @Test
    fun aKeyAnotherControlAddedFirstIsTheOneUsed() {
        val keyring = FakeKeyring()
        val theirs = ByteArray(32) { 9 }
        // The other Control's key lands between this one's empty search and its own write.
        keyring.beforeCreate = { keyring.put(attributes, encoded(theirs), created = 0) }

        assertContentEquals(theirs, store(keyring).loadOrCreate())
    }

    /** The key is used only once the keyring hands it back; one that vanished is not trusted. */
    @Test
    fun aKeyTheKeyringDidNotKeepIsNotUsed() {
        val keyring = FakeKeyring().apply { dropsNewItems = true }
        val store = store(keyring)

        assertNull(store.loadOrCreate())
        assertEquals(KeyAtRest.NO_KEYRING, store.state)
    }

    @Test
    fun aKeyringThatLocksBeforeTheKeyIsSaved_keepsNothingAndSaysLocked() {
        val keyring = FakeKeyring()
        keyring.beforeCreate = { keyring.locked = true }

        val store = store(keyring)
        assertNull(store.loadOrCreate())
        assertEquals(KeyAtRest.KEYRING_LOCKED, store.state)
        assertEquals(0, keyring.items.size)
    }

    /** The other side of that window: the keyring locks once the item is in. The key is there, unread. */
    @Test
    fun aKeyringThatLocksRightAfterTheKeyIsSaved_isNotUsedThisLaunch_andIsTheKeyOfTheNext() {
        val keyring = FakeKeyring()
        keyring.afterCreate = { keyring.locked = true }

        val store = store(keyring)
        assertNull(store.loadOrCreate(), "a key that cannot be read back is not trusted")
        assertEquals(KeyAtRest.KEYRING_LOCKED, store.state)
        assertEquals(1, keyring.items.size)

        keyring.afterCreate = null
        keyring.locked = false
        assertContentEquals(Base64.getDecoder().decode(keyring.items.single().secret), store(keyring).loadOrCreate())
        assertEquals(1, keyring.creates, "the next launch reads that key and makes no second one")
    }

    /**
     * ⚠⚠ A service that answered and then refused is not a device without a keyring: the screen that
     * offers a fresh start reads this state, and "no keyring" would let it offer one at once.
     */
    @Test
    fun aCallThatFailsOnAnOpenKeyringReadsAsUnreadable_notAsNoKeyring() {
        val refusing = FakeKeyring().apply { createsFail = true }
        val refused = store(refusing)
        assertNull(refused.loadOrCreate())
        assertEquals(KeyAtRest.KEYRING_UNREADABLE, refused.state)
        assertEquals(0, refusing.items.size)

        val silent = FakeKeyring().apply { searchesFail = true }
        val unanswered = store(silent)
        assertNull(unanswered.loadOrCreate())
        assertEquals(KeyAtRest.KEYRING_UNREADABLE, unanswered.state)
    }

    /** No default keyring is a first run only when nothing of ours is in any other keyring. */
    @Test
    fun anItemOfOursWithNoDefaultKeyringIsNotAFirstRun() {
        val keyring = FakeKeyring(hasDefaultCollection = false)
        keyring.put(attributes, encoded(ByteArray(32) { 7 }))

        val store = store(keyring)
        assertNull(store.loadOrCreate())
        assertEquals(KeyAtRest.KEYRING_UNREADABLE, store.state)
        assertEquals(0, keyring.creates)
        assertEquals(1, keyring.items.size)
    }

    @Test
    fun attributesOfAnotherDataRootAreAnotherItem() {
        val keyring = FakeKeyring()
        val installed = assertNotNull(store(keyring).loadOrCreate())
        val dev = SecretServiceWrappingKeyStore(
            keyring,
            SecretServiceWrappingKeyStore.attributesFor("app.tenshu.control.desktop.master-key-store.root-0011223344556677"),
        )

        assertFalse(installed.contentEquals(assertNotNull(dev.loadOrCreate())))
        assertEquals(2, keyring.items.size)
        assertContentEquals(installed, store(keyring).loadOrCreate())
    }

    @Test
    fun clearRemovesTheKey_soTheNextStartMintsAgain() {
        val keyring = FakeKeyring()
        val store = store(keyring)
        val first = assertNotNull(store.loadOrCreate())

        store.clear()
        assertEquals(0, keyring.items.size)
        assertFalse(first.contentEquals(assertNotNull(store.loadOrCreate())))
    }

    @Test
    fun clearWithNoServiceDoesNothing() {
        store(FakeKeyring(reachable = false)).clear()
    }

    /** The end-to-end property that matters: secrets written by one Control are read by the next. */
    @Test
    fun secretsPersistAcrossARestartThroughTheMasterKeyStore() {
        val keyring = FakeKeyring()
        DesktopMasterKeyStore(dir, store(keyring)).storeSecret("OWNER_ID", "owner-42")

        val restarted = DesktopMasterKeyStore(dir, store(keyring))
        assertTrue(restarted.isPersistent())
        assertEquals(KeyAtRest.KEPT, restarted.keyAtRest())
        assertEquals("owner-42", restarted.getSecret("OWNER_ID"))
    }

    /**
     * ⚠⚠ A launch with the keyring locked runs in memory and writes nothing, so `secrets.enc` and the
     * key are both as they were, and the next launch with the keyring open has its realm back.
     */
    @Test
    fun aLaunchWithTheKeyringLocked_runsInMemory_andTheNextOneHasItsSecretsBack() {
        val keyring = FakeKeyring()
        DesktopMasterKeyStore(dir, store(keyring)).storeSecret("OWNER_ID", "owner-42")
        keyring.locked = true
        keyring.unlockSucceeds = false

        val lockedOut = DesktopMasterKeyStore(dir, store(keyring))
        assertFalse(lockedOut.isPersistent())
        assertEquals(KeyAtRest.KEYRING_LOCKED, lockedOut.keyAtRest())
        assertNull(lockedOut.getSecret("OWNER_ID"))
        lockedOut.storeSecret("OWNER_ID", "someone-else") // in memory only

        keyring.locked = false
        assertEquals("owner-42", DesktopMasterKeyStore(dir, store(keyring)).getSecret("OWNER_ID"))
    }

    @Test
    fun withoutAKeyringTheMasterKeyStoreSaysItForgets() {
        val store = DesktopMasterKeyStore(dir, store(FakeKeyring(reachable = false)))

        assertFalse(store.isPersistent())
        assertEquals(KeyAtRest.NO_KEYRING, store.keyAtRest())
        assertEquals(KeyAtRest.NO_KEYRING, DesktopMasterKeyStore(dir, NoWrappingKeyStore).keyAtRest())
    }
}

/**
 * An in-memory Secret Service with one default keyring: items, a lock, and the ways a real one fails.
 * It models only what the service does, so every decision under test is the store's own.
 */
internal class FakeKeyring(
    private val reachable: Boolean = true,
    private val hasDefaultCollection: Boolean = true,
    /** GNOME Keyring lists a locked keyring's items as locked; a provider that cannot lists none. */
    private val searchSeesLockedItems: Boolean = true,
) : SecretServiceConnector {

    class Item(
        val path: String,
        val attributes: Map<String, String>,
        val secret: ByteArray,
        val label: String = "",
        val created: Long = 0,
        /** Locked on its own account: an item of a keyring other than the default one. */
        val locked: Boolean = false,
    )

    val items = mutableListOf<Item>()
    var locked = false
    var unlockSucceeds = true
    var readsFail = false
    var searchesFail = false
    var dropsNewItems = false
    var beforeCreate: (() -> Unit)? = null
    var afterCreate: (() -> Unit)? = null
    var createsFail = false

    var unlockRequests = 0

    /** Connections handed out and not yet closed. */
    var openConnections = 0
    var creates = 0
    var deletes = 0
    private var nextId = 1

    fun put(attributes: Map<String, String>, secret: ByteArray, created: Long = nextId.toLong()): String {
        val path = "$COLLECTION/${nextId++}"
        items += Item(path, attributes, secret, created = created)
        return path
    }

    override fun connect(): SecretServiceConnection? = if (reachable) Connection().also { openConnections += 1 } else null

    private inner class Connection : SecretServiceConnection {
        override fun defaultCollection(): String? = COLLECTION.takeIf { hasDefaultCollection }

        override fun isLocked(collection: String): Boolean = locked

        override fun search(attributes: Map<String, String>): SecretSearch {
            if (searchesFail) error("the service did not answer")
            val (inLocked, readable) = items.filter { it.attributes == attributes }
                .partition { it.locked || (locked && it.path.startsWith("$COLLECTION/")) }
            return SecretSearch(
                unlocked = readable.map { it.path },
                locked = if (searchSeesLockedItems) inLocked.map { it.path } else inLocked.filter { it.locked }.map { it.path },
            )
        }

        override fun unlock(objectPaths: List<String>) {
            unlockRequests++
            if (unlockSucceeds) {
                locked = false
                items.replaceAll { if (it.locked) Item(it.path, it.attributes, it.secret, it.label, it.created) else it }
            }
        }

        override fun createdAt(item: String): Long = items.first { it.path == item }.created

        override fun secretOf(item: String): ByteArray {
            if (readsFail) error("Cannot get secret of a locked object")
            return items.first { it.path == item }.secret
        }

        override fun createItem(collection: String, label: String, attributes: Map<String, String>, secret: ByteArray) {
            beforeCreate?.invoke()
            if (locked) error("Cannot create an item in a locked collection")
            if (createsFail) error("the service refused the item")
            creates++
            if (dropsNewItems) return
            items += Item("$COLLECTION/${nextId++}", attributes, secret, label, created = System.currentTimeMillis() / 1000)
            afterCreate?.invoke()
        }

        override fun delete(item: String) {
            deletes++
            items.removeAll { it.path == item }
        }

        override fun close() {
            openConnections -= 1
        }
    }

    private companion object {
        const val COLLECTION = "/org/freedesktop/secrets/collection/login"
    }
}
