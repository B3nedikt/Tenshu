package app.tenshu.control.data

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.SecureRandom
import java.util.Base64
import java.util.Properties
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Desktop encrypted-at-rest store for the master-key **secret** bucket
 * (`RECOVERY_PHRASE`, `*_WRAPPER`, `OWNER_ID`, `JOINER_PAYLOAD`, volume/identity
 * keys — everything `SyncManagerImpl` writes via `storeSecret`/`getSecret`).
 *
 * The secrets live in an `AES-256-GCM`-encrypted blob (`secrets.enc`) keyed by a
 * 32-byte wrapping key held in an OS credential store via [wrappingKeyStore]. On
 * macOS that's the login Keychain (works under ad-hoc/dev signing, no biometric);
 * see [KeychainWrappingKeyStore]. This is the **baseline** at-rest path of
 * `docs/proposals/desktop-masterkeystore.md` §3 — Phase 1. The biometric /
 * Touch-ID gate (§4) is Phase 2 and reuses the same wrapping-key indirection.
 *
 * On Windows the key is sealed with DPAPI ([DpapiWrappingKeyStore]); on Linux it is an item in the
 * login keyring ([SecretServiceWrappingKeyStore]).
 *
 * When no wrapping key is available ([WrappingKeyStore.loadOrCreate] returns
 * `null` — no keyring on Linux or one that stayed locked, DPAPI or `security`
 * unavailable) the store runs **in-memory only**: secrets are lost on restart
 * and the device must re-pair. [isPersistent] reports which mode is active, and
 * [keyAtRest] why.
 *
 * Threat model: `docs/sync/threat-model.md` asset **A21** + threat **T-C-17**.
 */
class DesktopMasterKeyStore(
    storageDir: File,
    private val wrappingKeyStore: WrappingKeyStore,
) {

    private val file = File(storageDir, "secrets.enc")

    /**
     * `secrets.enc` as it was when this launch began, read once: its bytes, `null` when there is no
     * file or an empty one, or the failure to read what is there. The witness and
     * [loadInitial] both work on this one read, so what the key was proved against is what is loaded.
     */
    private val savedBlob: Result<ByteArray?> = runCatching {
        when {
            !file.exists() -> null
            file.isFile && file.length() == 0L -> null
            // Anything else at that path is read, and what cannot be read (no permission, an IO error,
            // something that is not a file) is a failure, never "nothing saved".
            else -> file.readBytes()
        }
    }.onFailure { System.err.println("[DesktopMasterKeyStore] secrets.enc could not be read (${it::class.simpleName})") }

    /**
     * What an earlier launch saved, as the wrapping-key store may ask about it. A file that is there
     * and cannot be read is [KeyWitness.exists] and not [KeyWitness.readable]: it says nothing about
     * any key, and must not pass for "no key opens it".
     *
     * ⚠⚠ `secrets.enc` is authenticated (AES-GCM), so it tells this device's key from any other, and
     * a device that was set up from one that never was. A store that has no key for a file that
     * exists is not looking at a first run (`desktop-linux-port.md` §9.4).
     */
    private val saved: KeyWitness = when {
        savedBlob.isFailure -> KeyWitness(exists = true, readable = false) { false }
        else -> when (val blob = savedBlob.getOrNull()) {
            null -> KeyWitness.None
            else -> KeyWitness(exists = true) { key -> runCatching { decrypt(key, blob) }.isSuccess }
        }
    }

    /** `null` ⇒ no OS credential store, or none with this device's key ⇒ in-memory-only fallback. */
    @Volatile
    private var wrapKey: ByteArray? = try {
        when (wrappingKeyStore) {
            is WitnessedWrappingKeyStore -> wrappingKeyStore.loadOrCreate(saved)
            else -> wrappingKeyStore.loadOrCreate()
        }
    } catch (e: Exception) {
        System.err.println("[DesktopMasterKeyStore] wrapping-key store failed (${e.message}); secrets will not persist")
        null
    }

    private val secrets: MutableMap<String, String> = loadInitial()

    /** True when secrets survive a restart (encrypted at rest); false in fallback. */
    fun isPersistent(): Boolean = wrapKey != null

    /**
     * [isPersistent], with the reason when it is false. Only the Linux store can tell a locked
     * keyring from a missing one; every other in-memory fallback reads as [KeyAtRest.NO_KEYRING].
     */
    fun keyAtRest(): KeyAtRest = when {
        wrapKey != null -> KeyAtRest.KEPT
        wrappingKeyStore is SecretServiceWrappingKeyStore ->
            wrappingKeyStore.state.takeUnless { it == KeyAtRest.KEPT } ?: KeyAtRest.NO_KEYRING
        else -> KeyAtRest.NO_KEYRING
    }

    /**
     * The user's own decision that this device's saved setup is gone for good
     * ([KeyAtRest.KEY_MISSING]). In this order, so that no failure on the way loses anything:
     *  1. the keyring is asked once more with the saved secrets as witness. A key that opens them now
     *     (the right database was opened, a read that was refused is allowed this time) means the
     *     setup is **not** gone: nothing is changed and the answer is [StartOver.KEY_FOUND], for a
     *     restart. This launch already runs on an identity of its own and cannot switch under it;
     *  2. a key is taken from the keyring with nothing to match it against: the oldest one it holds,
     *     or a new one;
     *  3. only then is the old `secrets.enc` moved aside, never overwritten, and what this launch
     *     holds is saved under that key.
     *
     * ⚠⚠ Never called on its own account. The store cannot tell a key that is lost from one that
     * sits in another desktop's keyring, and moving the file aside is what turns the second case into
     * a lost identity. Only the Welcome screen's deliberate step calls this.
     * ⚠ A locked or unreachable keyring is not this case and changes nothing here.
     * ⚠ The keyring is asked outside this object's monitor: it may raise its unlock prompt, and every
     * reader of a secret waits on that monitor. Never throws.
     */
    fun startOver(): StartOver {
        if (wrapKey != null) return StartOver.STARTED_OVER
        val store = wrappingKeyStore as? WitnessedWrappingKeyStore ?: return StartOver.FAILED
        if (keyAtRest() != KeyAtRest.KEY_MISSING) return StartOver.FAILED
        return try {
            when {
                store.loadOrCreate(saved) != null -> StartOver.KEY_FOUND
                // Locked or unreadable by now: the key may be there after all.
                keyAtRest() != KeyAtRest.KEY_MISSING -> StartOver.FAILED
                else -> when (val key = store.loadOrCreate(KeyWitness.None)) {
                    null -> StartOver.FAILED
                    else -> if (replaceSavedSecretsUnder(key)) StartOver.STARTED_OVER else StartOver.FAILED
                }
            }
        } catch (e: Exception) {
            System.err.println("[DesktopMasterKeyStore] starting over failed (${e::class.simpleName}: ${e.message}); secrets stay in memory")
            StartOver.FAILED
        }
    }

    /** Step 3 of [startOver]. False when the old file could not be moved aside or the new one not written. */
    @Synchronized
    private fun replaceSavedSecretsUnder(key: ByteArray): Boolean {
        if (wrapKey != null) return true
        if (file.exists() && keepAside(file) == null) {
            System.err.println("[DesktopMasterKeyStore] secrets.enc could not be moved aside; secrets stay in memory")
            return false
        }
        wrapKey = key
        persist()
        return true
    }

    @Synchronized
    fun storeSecret(key: String, value: String) {
        secrets[key] = value
        persist()
    }

    @Synchronized
    fun getSecret(key: String): String? = secrets[key]

    @Synchronized
    fun remove(key: String) {
        if (secrets.remove(key) != null) persist()
    }

    private fun loadInitial(): MutableMap<String, String> {
        val key = wrapKey ?: return mutableMapOf()
        if (!file.exists()) return mutableMapOf()
        return try {
            val plain = decrypt(key, savedBlob.getOrNull() ?: file.readBytes())
            val props = Properties().apply { load(ByteArrayInputStream(plain)) }
            props.entries.associate { it.key.toString() to it.value.toString() }.toMutableMap()
        } catch (e: Exception) {
            // Wrong/rotated/orphaned wrapping key, or a corrupt blob: treat as an
            // empty bucket (forces a re-pair) rather than crashing — mirrors
            // Android's KeyInvalidated "re-enroll" semantics. The unreadable file is
            // moved aside, never overwritten: the next write would otherwise destroy
            // the only copy of what may yet open (a profile restored, a key back).
            val aside = keepAside(file)
            System.err.println(
                "[DesktopMasterKeyStore] secrets.enc unreadable (${e.message}); treating as empty — " +
                    "re-pair required" + (aside?.let { "; kept as ${it.name}" } ?: ""),
            )
            mutableMapOf()
        }
    }

    private fun persist() {
        val key = wrapKey ?: return // in-memory only — nothing to write
        val props = Properties().apply { secrets.forEach { (k, v) -> setProperty(k, v) } }
        val plain = ByteArrayOutputStream().also { props.store(it, null) }.toByteArray()
        val blob = encrypt(key, plain)
        replaceFile(file, blob)
    }

    private fun encrypt(key: ByteArray, plaintext: ByteArray): ByteArray {
        val nonce = ByteArray(NONCE_LEN).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        }
        return nonce + cipher.doFinal(plaintext)
    }

    private fun decrypt(key: ByteArray, blob: ByteArray): ByteArray {
        require(blob.size > NONCE_LEN) { "blob too short" }
        val nonce = blob.copyOfRange(0, NONCE_LEN)
        val ciphertext = blob.copyOfRange(NONCE_LEN, blob.size)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        }
        return cipher.doFinal(ciphertext)
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val NONCE_LEN = 12
        const val GCM_TAG_BITS = 128
    }
}

/** What [DesktopMasterKeyStore.startOver] did. */
enum class StartOver {
    /** The old setup was given up: its file is kept under another name and secrets are kept at rest again. */
    STARTED_OVER,

    /** A key that opens the saved secrets is there now. Nothing was changed; a restart has the setup back. */
    KEY_FOUND,

    /** Nothing was given up and nothing is kept at rest: the keyring is locked, unreachable, or refused. */
    FAILED,
}

/**
 * What already exists on disk under a wrapping key, for a store that may hold several keys or none.
 *
 * @param exists an earlier launch saved secrets. A store with no key that [opensWith] them is then
 *   not looking at a first run, and must not mint.
 * @param readable the saved secrets could be read from disk. When they could not, no key can be
 *   judged against them, and "no key opens them" would be a guess.
 */
class KeyWitness(val exists: Boolean, val readable: Boolean = true, private val opens: (ByteArray) -> Boolean) {

    /** Whether [key] is the one the saved secrets were written under. Never throws. */
    fun opensWith(key: ByteArray): Boolean = exists && readable && runCatching { opens(key) }.getOrDefault(false)

    companion object {
        /** Nothing saved yet: a first run, or a deliberate start over. */
        val None = KeyWitness(exists = false) { false }
    }
}

/**
 * A [WrappingKeyStore] that can hold more than one key, or be unable to say whether it holds one, and
 * so is told what the key it returns has to open.
 */
interface WitnessedWrappingKeyStore : WrappingKeyStore {
    fun loadOrCreate(witness: KeyWitness): ByteArray?

    override fun loadOrCreate(): ByteArray? = loadOrCreate(KeyWitness.None)
}

/**
 * Source of the 32-byte wrapping key that protects [DesktopMasterKeyStore]'s
 * blob. Implementations hold the key in an OS credential store so it never
 * touches disk in plaintext.
 */
interface WrappingKeyStore {
    /**
     * Returns the persistent wrapping key, creating one on first call, or `null`
     * when no OS credential store is available (caller falls back to in-memory).
     */
    fun loadOrCreate(): ByteArray?

    /** Removes the stored wrapping key (idempotent). */
    fun clear()
}

/**
 * macOS [WrappingKeyStore] backed by the login Keychain via the `security` CLI
 * (`/usr/bin/security`). Works under ad-hoc/dev signing because the creating
 * application on the item's ACL is the Apple-signed `security` binary, so the
 * same binary reads it back without a prompt — no provisioning profile, no
 * Secure-Enclave entitlement (that's the Phase-2 path).
 *
 * Caveat (documented in threat-model T-C-17): the one-time create passes the
 * base64 key as an argv to `add-generic-password`, briefly visible to a
 * co-resident process via `ps`. Read-back uses stdout, not argv. The Phase-2
 * Secure-Enclave path removes this by generating the key in-enclave.
 *
 * Any failure (non-zero exit, `security` missing) yields `null` ⇒ in-memory
 * fallback rather than a hard error.
 */
class KeychainWrappingKeyStore(
    private val service: String,
    private val account: String = "master-wrap-key",
) : WrappingKeyStore {

    override fun loadOrCreate(): ByteArray? {
        read()?.let { return it }
        val fresh = ByteArray(WRAP_KEY_LEN).also { SecureRandom().nextBytes(it) }
        return if (store(fresh)) fresh else null
    }

    override fun clear() {
        security("delete-generic-password", "-s", service, "-a", account)
    }

    private fun read(): ByteArray? {
        val out = security("find-generic-password", "-w", "-s", service, "-a", account) ?: return null
        return try {
            Base64.getDecoder().decode(out.trim())
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private fun store(key: ByteArray): Boolean {
        val b64 = Base64.getEncoder().encodeToString(key)
        return security("add-generic-password", "-U", "-s", service, "-a", account, "-w", b64) != null
    }

    /** Runs `/usr/bin/security <args>`; returns stdout on exit 0, else `null`. */
    private fun security(vararg args: String): String? = try {
        val proc = ProcessBuilder(listOf(SECURITY_BIN) + args).start()
        val stdout = proc.inputStream.readBytes().decodeToString()
        if (!proc.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            null
        } else if (proc.exitValue() == 0) {
            stdout
        } else {
            null
        }
    } catch (e: Exception) {
        null
    }

    private companion object {
        const val SECURITY_BIN = "/usr/bin/security"
        const val WRAP_KEY_LEN = 32
        const val TIMEOUT_SECONDS = 10L
    }
}

/**
 * Windows [WrappingKeyStore]: the 32-byte wrapping key sealed with DPAPI (user scope) in
 * [blobFile] — `wrap-key.dpapi` beside `secrets.enc` — so only this Windows user on this machine can
 * open it (`docs/proposals/desktop-windows-port.md` §3.1; threat model A15/A21, T-C-17).
 *
 * ⚠ Unlike the Keychain, DPAPI stores nothing itself: it turns the key into a blob and back. So the
 * blob is a file, written atomically, and [clear] deletes it.
 *
 * ⚠⚠ A blob that exists but will not open (another user's profile copied in, an admin password
 * *reset* — not a change — which discards the DPAPI master key, or a corrupt file) is retried briefly,
 * then **moved aside** (`wrap-key.dpapi.unreadable-<time>`, never deleted) and a new key takes its place.
 * `DesktopMasterKeyStore` then cannot read `secrets.enc` either and keeps that aside too, so the device
 * re-pairs **once** — as on macOS — with both old files still on disk for diagnosis or a manual restore.
 * ⚠ Not "keep the blob and run in memory": nothing could then ever be saved, and the device would
 * silently re-pair on every launch. If the blob cannot even be moved, that is still the answer (`null`).
 *
 * ⚠⚠ Only a blob that DPAPI **refuses** is set aside — never one it could not be asked about. When DPAPI
 * itself is unavailable (no native binding on this JVM) the blob stays where it is and the store runs in
 * memory, so the next launch with DPAPI back reads the same key. And the replacement is minted and
 * protected **before** the old blob moves, so a failure at any step leaves the existing key in place.
 *
 * [protect] / [unprotect] / [available] are seams for tests off Windows; production binds `WindowsDpapi`.
 */
class DpapiWrappingKeyStore(
    private val blobFile: File,
    private val protect: (ByteArray, ByteArray) -> ByteArray? = app.tenshu.windows.WindowsDpapi::protect,
    private val unprotect: (ByteArray, ByteArray) -> ByteArray? = app.tenshu.windows.WindowsDpapi::unprotect,
    private val available: () -> Boolean = app.tenshu.windows.WindowsDpapi::isAvailable,
) : WrappingKeyStore {

    override fun loadOrCreate(): ByteArray? {
        if (!available()) return null // nothing can be judged, and nothing is touched
        val existing = blobFile.exists()
        if (existing) open()?.let { return it }
        val fresh = ByteArray(WRAP_KEY_LEN).also { SecureRandom().nextBytes(it) }
        val blob = protect(fresh, ENTROPY) ?: return null
        if (existing) {
            val aside = keepAside(blobFile)
            if (aside == null) {
                System.err.println("[DpapiWrappingKeyStore] ${blobFile.name} will not open and cannot be moved aside; secrets will not persist")
                return null
            }
            System.err.println("[DpapiWrappingKeyStore] ${blobFile.name} will not open; kept as ${aside.name}, a new key is made and this device re-pairs once")
        }
        return runCatching {
            blobFile.parentFile?.mkdirs()
            val tmp = File(blobFile.parentFile, blobFile.name + ".tmp")
            tmp.writeBytes(blob)
            Files.move(tmp.toPath(), blobFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            fresh
        }.getOrNull()
    }

    /** The key, or null if the blob will not open after a few tries (a transient failure is not a lost key). */
    private fun open(): ByteArray? {
        repeat(OPEN_ATTEMPTS) { attempt ->
            val key = runCatching { unprotect(blobFile.readBytes(), ENTROPY) }.getOrNull()
            if (key != null) return key.takeIf { it.size == WRAP_KEY_LEN }
            if (attempt < OPEN_ATTEMPTS - 1) Thread.sleep(OPEN_RETRY_MILLIS)
        }
        return null
    }

    override fun clear() {
        blobFile.delete()
    }

    companion object {
        const val FILE_NAME = "wrap-key.dpapi"
        private const val WRAP_KEY_LEN = 32
        private const val OPEN_ATTEMPTS = 3
        private const val OPEN_RETRY_MILLIS = 200L

        /** DPAPI's optional entropy — see `WindowsDpapi` for what it does and does not protect. */
        private val ENTROPY = "app.tenshu.control.master-wrap-key.v1".encodeToByteArray()
    }
}

/**
 * Moves an unreadable secrets file aside as `<name>.unreadable-<epochMillis>` and returns where, or null when it
 * could not be moved (it is then left where it is).
 */
fun keepAside(file: File): File? {
    val aside = File(file.parentFile, "${file.name}.unreadable-${System.currentTimeMillis()}")
    return runCatching { Files.move(file.toPath(), aside.toPath()) }.map { aside }.getOrNull()
}

/**
 * Puts [bytes] in the place of [file]: after a crash or a power cut there is the old content or the new, never a part of it.
 *
 * ⚠⚠ The temp name is unique per write. Two processes over the same directory each have locks of their own, and with one
 * fixed name the first rename took the other's temp file away. Same directory, so the move stays a rename; the last writer wins.
 * ⚠ The bytes are on disk before the rename: the other way round a power cut leaves an empty file, and an empty
 * `secrets.enc` reads as a device that was never set up.
 */
internal fun replaceFile(file: File, bytes: ByteArray) {
    val tmp = Files.createTempFile(file.absoluteFile.parentFile.toPath(), file.name + ".", ".tmp")
    try {
        Files.write(tmp, bytes)
        FileChannel.open(tmp, StandardOpenOption.WRITE).use { it.force(true) }
        replaceAtomically(tmp, file.toPath())
    } finally {
        Files.deleteIfExists(tmp)
    }
}

/**
 * ⚠ On Windows `MoveFileEx(REPLACE_EXISTING)` fails with `ERROR_ACCESS_DENIED` while another writer's replace of the same
 * target is still in flight (`concurrentWritersOnOneDirectory_neverCollideOnTheTempFile`). It clears within milliseconds,
 * so the move is retried briefly there. Elsewhere access denied is real and thrown.
 */
private fun replaceAtomically(tmp: Path, target: Path) {
    var attempt = 0
    while (true) {
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            return
        } catch (e: AccessDeniedException) {
            if (!IS_WINDOWS || ++attempt >= WINDOWS_REPLACE_ATTEMPTS) throw e
            Thread.sleep(WINDOWS_REPLACE_BACKOFF_MS)
        }
    }
}

private val IS_WINDOWS = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
private const val WINDOWS_REPLACE_ATTEMPTS = 50
private const val WINDOWS_REPLACE_BACKOFF_MS = 10L

/** [WrappingKeyStore] that never persists — forces [DesktopMasterKeyStore] into its in-memory fallback. */
object NoWrappingKeyStore : WrappingKeyStore {
    override fun loadOrCreate(): ByteArray? = null
    override fun clear() = Unit
}
