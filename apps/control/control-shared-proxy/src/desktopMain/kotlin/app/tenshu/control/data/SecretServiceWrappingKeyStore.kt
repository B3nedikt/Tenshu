package app.tenshu.control.data

import java.security.SecureRandom
import java.util.Base64

/**
 * Linux [WrappingKeyStore]: the 32-byte wrapping key is an item in the user's login keyring, reached
 * through the freedesktop Secret Service (GNOME Keyring, KWallet's `ksecretd`, KeePassXC), with
 * `secrets.enc` beside the object store as on macOS and Windows
 * (`docs/proposals/desktop-linux-port.md` §3.2 and §9; threat model A15/A21, T-C-17).
 *
 * ⚠⚠ **A locked keyring is not "no key yet".** A keyring that is locked hides what it holds, so an
 * empty search proves nothing until the keyring is open. The store therefore asks the service to
 * unlock (the desktop shows its own password prompt) and mints a key only when the service has
 * answered, the default keyring is open, and no item under our attributes holds a key. Anything
 * short of that (no service, no default keyring, a prompt dismissed, a call that failed) returns
 * `null`, so [DesktopMasterKeyStore] runs in memory for this launch and the item, if there is one,
 * is exactly as it was. [state] says which of the two it was, for Settings and onboarding.
 *
 * ⚠⚠ **Nothing here replaces or deletes an item**, [clear] apart. A new key is *added*
 * ([SecretServiceConnection.createItem] never replaces), so a second Control that misreads the
 * keyring cannot destroy the key the first one depends on: the failure the shared macOS Keychain item
 * had (`wrapKeyServiceFor`). When more than one item answers, the oldest one holding a key wins, and
 * the key just written is used only once the keyring hands it back, so two Controls that race on a
 * first run settle on the same key.
 *
 * ⚠ An item that opens but holds no 32-byte key (edited by hand, or damaged) is left in place and a
 * new key is added beside it: one re-pair, as on Windows, never a device that can save nothing.
 *
 * ⚠⚠ **Saved secrets are the witness** ([KeyWitness]). When an earlier launch saved `secrets.enc`:
 *  - the key that opens it is the key, whichever item is oldest;
 *  - a keyring that cannot be reached at all is [KeyAtRest.KEYRING_UNREADABLE], not
 *    [KeyAtRest.NO_KEYRING]: the device was set up, so this is not a first run;
 *  - an open keyring with no key that opens it is [KeyAtRest.KEY_MISSING], and **nothing is minted**.
 *    The key may be in another desktop's keyring (GNOME Keyring one day, KWallet the next) or in a
 *    database that is not open now. A key minted here would have the next launch move the real
 *    `secrets.enc` aside.
 * Saved secrets that cannot be read from disk at all prove nothing about any key, and read as
 * [KeyAtRest.KEYRING_UNREADABLE]. Only a deliberate start over (`DesktopMasterKeyStore.startOver`)
 * asks again with nothing to match.
 *
 * ⚠ The key crosses the session bus Base64-encoded as `text/plain`: some providers treat a secret
 * as text and would mangle 32 raw bytes.
 */
class SecretServiceWrappingKeyStore(
    private val connector: SecretServiceConnector,
    private val attributes: Map<String, String>,
    private val label: String = ITEM_LABEL,
) : WitnessedWrappingKeyStore {

    /** What the last [loadOrCreate] found. [KeyAtRest.KEPT] until it has run. */
    @Volatile
    var state: KeyAtRest = KeyAtRest.KEPT
        private set

    override fun loadOrCreate(witness: KeyWitness): ByteArray? {
        if (witness.exists && !witness.readable) {
            // ⚠⚠ Not KEY_MISSING: nothing was compared, so the key may be right there in the keyring.
            return notKept(KeyAtRest.KEYRING_UNREADABLE, "this device's saved secrets could not be read from disk")
        }
        val connection = try {
            connector.connect()
        } catch (e: Exception) {
            return noKeyring(witness, "the Secret Service could not be reached (${e.describe()})")
        } catch (e: LinkageError) {
            // The D-Bus client needs `jdk.security.auth`; a runtime image without it lands here.
            return noKeyring(witness, "the D-Bus client could not load (${e.describe()})")
        } ?: return noKeyring(witness, "no Secret Service on the session bus")
        return try {
            connection.use { loadOrCreateOver(it, witness) }
        } catch (e: Exception) {
            // ⚠⚠ Not NO_KEYRING: a service that answered and then failed (a keyring that locked
            // between two calls, a refused or timed-out read) may hold this device's key.
            notKept(KeyAtRest.KEYRING_UNREADABLE, "a Secret Service call failed (${e.describe()})")
        } catch (e: LinkageError) {
            noKeyring(witness, "the D-Bus client could not load (${e.describe()})")
        }
    }

    /**
     * No keyring to ask at all. ⚠⚠ On a device with saved secrets that is not a first run: the key
     * they were written under exists somewhere this launch cannot reach (no session bus, a provider
     * that is not running), so it reads as unreadable and the user is told, not offered *Start fresh*.
     */
    private fun noKeyring(witness: KeyWitness, detail: String): ByteArray? =
        if (witness.exists) {
            notKept(KeyAtRest.KEYRING_UNREADABLE, "$detail, and this device has saved secrets")
        } else {
            notKept(KeyAtRest.NO_KEYRING, detail)
        }

    private fun loadOrCreateOver(connection: SecretServiceConnection, witness: KeyWitness): ByteArray? {
        var found = connection.search(attributes)
        val collection = connection.defaultCollection() ?: return if (found.unlocked.isEmpty() && found.locked.isEmpty()) {
            noKeyring(witness, "the Secret Service has no default keyring")
        } else {
            // An item of ours with no default keyring to go with it is not a first run either.
            notKept(KeyAtRest.KEYRING_UNREADABLE, "the Secret Service has no default keyring, but holds an item under this name")
        }
        // Our item in a locked keyring, or a locked default keyring that may hold it unseen.
        val locked = found.locked + listOfNotNull(collection.takeIf(connection::isLocked))
        if (locked.isNotEmpty()) {
            connection.unlock(locked)
            found = connection.search(attributes)
            if (found.locked.isNotEmpty() || connection.isLocked(collection)) {
                return notKept(KeyAtRest.KEYRING_LOCKED, "the keyring is locked and was not unlocked")
            }
        }
        val keys = keysOldestFirst(connection, found.unlocked)
        if (witness.exists) {
            // ⚠⚠ The key is the one that opens what was saved, and without one nothing is minted.
            keys.firstOrNull(witness::opensWith)?.let { return kept(it) }
            return notKept(
                KeyAtRest.KEY_MISSING,
                "this device has saved secrets and none of the ${keys.size} key(s) in the keyring opens them",
            )
        }
        keys.firstOrNull()?.let { return kept(it) }
        if (found.unlocked.isNotEmpty()) {
            log("${found.unlocked.size} item(s) under this name hold no key; left in place, a new key is added beside them")
        }

        val fresh = ByteArray(WRAP_KEY_LEN).also { SecureRandom().nextBytes(it) }
        try {
            connection.createItem(collection, label, attributes, Base64.getEncoder().encode(fresh))
        } catch (e: Exception) {
            // Locked between the search and the write (a screen lock, another client): say so.
            if (runCatching { connection.isLocked(collection) }.getOrDefault(false)) {
                return notKept(KeyAtRest.KEYRING_LOCKED, "the keyring locked before the key could be saved")
            }
            throw e
        }
        val after = connection.search(attributes)
        if (after.locked.isNotEmpty()) return notKept(KeyAtRest.KEYRING_LOCKED, "the keyring locked while the key was being saved")
        return keysOldestFirst(connection, after.unlocked).firstOrNull()?.let(::kept)
            ?: notKept(KeyAtRest.NO_KEYRING, "the keyring did not return the key it was given")
    }

    /** The keys [items] hold, the oldest item's first. An item that holds no key is skipped. */
    private fun keysOldestFirst(connection: SecretServiceConnection, items: List<String>): List<ByteArray> =
        items.map { it to connection.createdAt(it) }
            // Creation times have one-second resolution; the path settles a tie the same way everywhere.
            .sortedWith(compareBy<Pair<String, Long>> { it.second }.thenBy { it.first.length }.thenBy { it.first })
            .mapNotNull { (item, _) -> decodeKey(connection.secretOf(item)) }

    private fun decodeKey(secret: ByteArray): ByteArray? = try {
        Base64.getDecoder().decode(secret.decodeToString().trim()).takeIf { it.size == WRAP_KEY_LEN }
    } catch (e: IllegalArgumentException) {
        null
    }

    /** Removes every item under our attributes (idempotent, best effort: a locked keyring keeps its item). */
    override fun clear() {
        try {
            connector.connect()?.use { connection ->
                val found = connection.search(attributes)
                if (found.locked.isNotEmpty()) connection.unlock(found.locked)
                connection.search(attributes).unlocked.forEach(connection::delete)
            }
        } catch (e: Exception) {
            log("could not remove the key from the keyring (${e.describe()})")
        } catch (e: LinkageError) {
            log("could not remove the key from the keyring (${e.describe()})")
        }
    }

    private fun kept(key: ByteArray): ByteArray {
        state = KeyAtRest.KEPT
        return key
    }

    private fun notKept(why: KeyAtRest, detail: String): ByteArray? {
        state = why
        log("$detail; secrets will not persist")
        return null
    }

    private fun log(message: String) = System.err.println("[SecretServiceWrappingKeyStore] $message")

    private fun Throwable.describe(): String = "${this::class.simpleName}: $message"

    companion object {
        /** What a keyring manager (Seahorse, KWalletManager) shows for the item. */
        const val ITEM_LABEL = "Tenshu Control device key"

        private const val WRAP_KEY_LEN = 32

        /**
         * The attributes the item is found by. ⚠ Permanent once a build has shipped: change one and
         * every installed Control stops finding its key. [service] is `wrapKeyServiceFor`'s name, so a
         * Control given its own data root gets its own item, as on macOS.
         */
        fun attributesFor(service: String): Map<String, String> = mapOf(
            "xdg:schema" to "app.tenshu.control.WrappingKey",
            "service" to service,
            "account" to "master-wrap-key",
        )
    }
}

/**
 * Whether this device's key survives a restart, and if not, why. Read by Settings and by the
 * onboarding step that would otherwise promise secure storage.
 */
enum class KeyAtRest {
    /** The wrapping key is in the OS credential store; secrets are encrypted at rest. */
    KEPT,

    /** No credential store could be used: secrets live in memory and the device forgets them on restart. */
    NO_KEYRING,

    /** The keyring is there but stayed locked. A key it may hold is untouched and unread until a later launch. */
    KEYRING_LOCKED,

    /**
     * A Secret Service answered, but what it holds could not be read: a call failed, was refused or
     * timed out. As with [KEYRING_LOCKED], a key it may hold is untouched, so this is not a first run.
     */
    KEYRING_UNREADABLE,

    /**
     * The keyring is open and readable, this device has saved secrets, and no key in the keyring
     * opens them. The key may be lost, or it may be in a keyring this session does not use. Nothing
     * was minted and the saved secrets are untouched; only the user can say the setup is gone.
     */
    KEY_MISSING,
}

/** Where Settings and onboarding read [KeyAtRest] from; bound in the desktop proxy graph. */
fun interface KeyAtRestSource {
    fun keyAtRest(): KeyAtRest
}

/**
 * The user's decision, on a [KeyAtRest.KEY_MISSING] device, that its saved setup is gone: bound in
 * the desktop proxy graph to `DesktopMasterKeyStore.startOver`. ⚠ Blocks on the keyring: never call
 * it on the UI thread.
 */
fun interface DeviceKeyStartOver {
    fun startOver(): StartOver
}

/** Opens a [SecretServiceConnection], or returns null when no Secret Service can be asked at all. */
fun interface SecretServiceConnector {
    fun connect(): SecretServiceConnection?
}

/**
 * The Secret Service calls [SecretServiceWrappingKeyStore] makes, over one open connection. It
 * decides nothing: every rule about locked keyrings and existing items lives in the store, so the
 * same rules run against the fake in tests and against the session bus.
 *
 * Objects are named by their D-Bus object path. Any call may throw; the store then keeps no key and
 * touches nothing further.
 */
interface SecretServiceConnection : AutoCloseable {
    /** The keyring behind the `default` alias, or null when the service has none. */
    fun defaultCollection(): String?

    /** Whether the keyring [collection] is locked. */
    fun isLocked(collection: String): Boolean

    /** The items carrying [attributes], in any keyring. */
    fun search(attributes: Map<String, String>): SecretSearch

    /**
     * Asks the service to unlock [objectPaths], waiting while the desktop shows its password prompt.
     * Returns whether or not it worked: the caller looks again.
     */
    fun unlock(objectPaths: List<String>)

    /** When [item] was created, in seconds since the epoch. */
    fun createdAt(item: String): Long

    /** The secret [item] holds. */
    fun secretOf(item: String): ByteArray

    /** Adds an item to [collection]. ⚠ Never replaces one that carries the same attributes. */
    fun createItem(collection: String, label: String, attributes: Map<String, String>, secret: ByteArray)

    fun delete(item: String)

    override fun close()
}

/** A [SecretServiceConnection.search] result: the items that can be read now, and those in a locked keyring. */
data class SecretSearch(val unlocked: List<String>, val locked: List<String>)
