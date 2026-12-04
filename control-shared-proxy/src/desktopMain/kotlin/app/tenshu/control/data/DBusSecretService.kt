@file:Suppress("FunctionName") // D-Bus member names are the method names of the proxy interfaces below.

package app.tenshu.control.data

import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.Tuple
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.Position
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.errors.NotSupported
import org.freedesktop.dbus.interfaces.DBus
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.types.UInt64
import org.freedesktop.dbus.types.Variant
import java.io.File
import java.math.BigInteger
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The freedesktop Secret Service on the user's **session bus**, through `dbus-java`: pure Java, over
 * the JDK's own AF_UNIX channel, so it runs on the JDK-17 shared modules and needs no native library.
 *
 * The bus is found the way every desktop client finds it: `DBUS_SESSION_BUS_ADDRESS`, else the
 * systemd user bus at `$XDG_RUNTIME_DIR/bus`. ⚠ Only a `unix:path=` address can be reached; an
 * abstract socket (`unix:abstract=`) cannot be opened from the JDK, and there is then no service.
 *
 * ⚠ The connection is opened per use and closed again ([SecretServiceWrappingKeyStore] runs once at
 * start). Nothing here stays resident on the bus.
 */
class SessionBusSecretService(
    private val environment: (String) -> String? = System::getenv,
    private val unlockPromptTimeoutSeconds: Long = UNLOCK_PROMPT_TIMEOUT_SECONDS,
) : SecretServiceConnector {

    override fun connect(): SecretServiceConnection? {
        val address = sessionBusAddress(environment) ?: return null
        val bus = DBusConnectionBuilder.forAddress(address).withShared(false).build()
        try {
            val daemon = bus.getRemoteObject("org.freedesktop.DBus", "/org/freedesktop/DBus", DBus::class.java)
            // Activatable counts: the bus starts the keyring daemon on the first call to it.
            val offered = daemon.NameHasOwner(SECRETS_BUS_NAME) || SECRETS_BUS_NAME in daemon.ListActivatableNames()
            if (!offered) {
                bus.close()
                return null
            }
            return DBusSecretServiceConnection(bus, unlockPromptTimeoutSeconds)
        } catch (e: Throwable) {
            bus.close()
            throw e
        }
    }

    companion object {
        /**
         * How long an unlock prompt may stay unanswered before this launch gives up on the keyring.
         * Control's start waits on it, so it is long enough to type a password and short enough that a
         * prompt nobody can see (no display, a broken prompter) does not hang the start for good.
         */
        const val UNLOCK_PROMPT_TIMEOUT_SECONDS = 120L

        internal const val SECRETS_BUS_NAME = "org.freedesktop.secrets"

        /** The first `unix:path=` session-bus address on offer, or null when there is none to connect to. */
        fun sessionBusAddress(environment: (String) -> String?): String? {
            // An address list with nothing this transport can reach (only abstract sockets) falls
            // through to the user bus below, where there usually is one.
            environment("DBUS_SESSION_BUS_ADDRESS")?.takeIf { it.isNotBlank() }
                ?.split(';')?.firstOrNull { it.startsWith("unix:") && "path=" in it }
                ?.let { return it }
            val userBus = environment("XDG_RUNTIME_DIR")?.takeIf { it.isNotBlank() }?.let { File(it, "bus") }
            return userBus?.takeIf { it.exists() }?.let { "unix:path=${it.path}" }
        }
    }
}

/** One connection's Secret Service calls. Decides nothing; see [SecretServiceConnection]. */
internal class DBusSecretServiceConnection(
    private val bus: DBusConnection,
    private val unlockPromptTimeoutSeconds: Long,
) : SecretServiceConnection {

    private val service = remote<SecretServiceApi>(SERVICE_PATH)

    /** Opened on the first secret that crosses the bus; a search or a lock check needs none. */
    private val session: SecretTransferSession by lazy { SecretTransferSession.negotiate(service) }

    /** Whether secrets on this connection cross the bus encrypted (see [SecretTransferSession]). */
    internal val transferIsEncrypted: Boolean get() = session.encrypted

    override fun defaultCollection(): String? =
        service.ReadAlias("default").path.takeUnless { it == NO_OBJECT }

    override fun isLocked(collection: String): Boolean = remote<Properties>(collection).Get<Boolean>(COLLECTION, "Locked")

    override fun search(attributes: Map<String, String>): SecretSearch {
        val found = service.SearchItems(attributes)
        return SecretSearch(unlocked = found.first.map { it.path }, locked = found.second.map { it.path })
    }

    override fun unlock(objectPaths: List<String>) {
        val prompt = service.Unlock(objectPaths.map(::DBusPath)).second.path
        if (prompt != NO_OBJECT) runPrompt(prompt)
    }

    override fun createdAt(item: String): Long = remote<Properties>(item).Get<UInt64>(ITEM, "Created").toLong()

    override fun secretOf(item: String): ByteArray = session.unseal(remote<SecretItemApi>(item).GetSecret(session.path))

    override fun createItem(collection: String, label: String, attributes: Map<String, String>, secret: ByteArray) {
        val properties = mapOf<String, Variant<*>>(
            "$ITEM.Label" to Variant(label),
            "$ITEM.Attributes" to Variant(attributes, "a{ss}"),
        )
        // ⚠⚠ `replace = false`: the service adds an item and leaves any other with these attributes alone.
        val created = remote<SecretCollectionApi>(collection).CreateItem(properties, session.seal(secret), false)
        if (created.second.path != NO_OBJECT) runPrompt(created.second.path)
    }

    override fun delete(item: String) {
        val prompt = remote<SecretItemApi>(item).Delete().path
        if (prompt != NO_OBJECT) runPrompt(prompt)
    }

    /**
     * Shows the service's own prompt and waits for the user, up to the timeout.
     *
     * ⚠⚠ A prompt left unanswered is **not** dismissed, and so it stays on screen after this launch
     * has stopped waiting for it. `Prompt.Dismiss` on an open unlock prompt aborts
     * gnome-keyring-daemon 46 (`gkd-secret-unlock.c: perform_next_unlock: assertion failed`), which
     * takes the keyring away from every program of the session and raises the desktop's crash
     * dialog. Closing this connection does not take the prompt down either, and does no harm
     * (`desktop-linux-port.md` §9.6, measured). Answering the leftover prompt unlocks the keyring for
     * the next launch, which is what the locked-keyring notice asks the user to do anyway.
     */
    private fun runPrompt(path: String) {
        val prompt = remote<SecretPromptApi>(path)
        val completed = CompletableFuture<Unit>()
        bus.addSigHandler(SecretPromptApi.Completed::class.java, prompt) { completed.complete(Unit) }.use {
            prompt.Prompt("")
            try {
                completed.get(unlockPromptTimeoutSeconds, TimeUnit.SECONDS)
            } catch (e: TimeoutException) {
                // Left up on purpose: see above.
            }
        }
    }

    override fun close() {
        runCatching { bus.close() }
    }

    private inline fun <reified T : DBusInterface> remote(path: String): T =
        bus.getRemoteObject(SessionBusSecretService.SECRETS_BUS_NAME, path, T::class.java)

    private companion object {
        const val SERVICE_PATH = "/org/freedesktop/secrets"
        const val COLLECTION = "org.freedesktop.Secret.Collection"
        const val ITEM = "org.freedesktop.Secret.Item"

        /** The object path the Secret Service returns for "no object": no prompt needed, no such alias. */
        const val NO_OBJECT = "/"
    }
}

/**
 * How a secret crosses the session bus for one connection.
 *
 * **Diffie-Hellman where the service offers it, plain otherwise.** With
 * `dh-ietf1024-sha256-aes128-cbc-pkcs7` the key is AES-encrypted in transit, so it does not appear in
 * a capture of the session bus (`dbus-monitor`, a bug-report trace). ⚠ That is all it buys: any
 * process in the same session can open its own session and ask the unlocked keyring for the item, and
 * the exchange is unauthenticated, so it is no defence against the bus or the service itself. A
 * provider without it gets `plain`, which is no worse against anyone who can already ask
 * (threat model T-C-17, Linux).
 */
internal class SecretTransferSession private constructor(val path: DBusPath, private val aesKey: ByteArray?) {

    val encrypted: Boolean get() = aesKey != null

    /** The `(oayays)` struct carrying [secret] to the service. */
    fun seal(secret: ByteArray): SecretStruct {
        val key = aesKey ?: return SecretStruct(path, ByteArray(0), secret, CONTENT_TYPE)
        val iv = ByteArray(AES_BLOCK).also { SecureRandom().nextBytes(it) }
        return SecretStruct(path, iv, aes(Cipher.ENCRYPT_MODE, key, iv, secret), CONTENT_TYPE)
    }

    /** The secret inside a struct the service sent over this session. */
    fun unseal(sealed: SecretStruct): ByteArray {
        val key = aesKey ?: return sealed.value
        return aes(Cipher.DECRYPT_MODE, key, sealed.parameters, sealed.value)
    }

    companion object {
        const val DH_ALGORITHM = "dh-ietf1024-sha256-aes128-cbc-pkcs7"
        private const val CONTENT_TYPE = "text/plain; charset=utf8"
        private const val AES_BLOCK = 16
        private const val DH_ATTEMPTS = 8

        fun negotiate(service: SecretServiceApi): SecretTransferSession {
            repeat(DH_ATTEMPTS) {
                val keyPair = SecretServiceDh.KeyPair.generate()
                val opened = try {
                    service.OpenSession(DH_ALGORITHM, Variant(keyPair.publicBytes(), "ay"))
                } catch (e: NotSupported) {
                    return SecretTransferSession(service.OpenSession("plain", Variant("")).second, aesKey = null)
                }
                val theirs = when (val value = opened.first.value) {
                    is ByteArray -> value
                    is List<*> -> ByteArray(value.size) { (value[it] as Number).toByte() }
                    else -> error("the service answered the key exchange with ${value?.let { it::class.simpleName }}")
                }
                // Null: the rare shared secret providers disagree on how to pad. Ask again with a new key.
                keyPair.aesKeyWith(theirs)?.let { return SecretTransferSession(opened.second, it) }
            }
            error("no usable Diffie-Hellman session after $DH_ATTEMPTS attempts")
        }

        private fun aes(mode: Int, key: ByteArray, iv: ByteArray, input: ByteArray): ByteArray =
            Cipher.getInstance("AES/CBC/PKCS5Padding")
                .apply { init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(iv)) }
                .doFinal(input)
    }
}

/**
 * The key agreement of the Secret Service's `dh-ietf1024-sha256-aes128-cbc-pkcs7` algorithm: the
 * 1024-bit MODP group of RFC 2409 §6.2, then HKDF-SHA256 (no salt, no info) down to an AES-128 key.
 */
internal object SecretServiceDh {
    internal val PRIME = BigInteger(
        "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DD" +
            "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
            "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE65381FFFFFFFFFFFFFFFF",
        16,
    )
    private val GENERATOR = BigInteger.TWO
    private const val PRIME_BYTES = 128
    private const val AES_KEY_BYTES = 16

    class KeyPair private constructor(private val exponent: BigInteger, private val publicKey: BigInteger) {

        fun publicBytes(): ByteArray = unsigned(publicKey)

        /**
         * The AES key shared with the holder of [peerPublic], or null when the shared secret begins
         * with a zero byte. ⚠ Providers differ on whether that secret is left-padded to the prime's
         * length before the key is derived, so about one exchange in 256 would derive two different
         * keys. Such a session is not used; the caller opens another.
         */
        fun aesKeyWith(peerPublic: ByteArray): ByteArray? {
            val theirs = BigInteger(1, peerPublic)
            require(theirs > BigInteger.ONE && theirs < PRIME - BigInteger.ONE) { "the service sent an invalid Diffie-Hellman key" }
            val shared = unsigned(theirs.modPow(exponent, PRIME))
            if (shared.size != PRIME_BYTES) return null
            return hkdfSha256(shared, AES_KEY_BYTES)
        }

        companion object {
            fun generate(random: SecureRandom = SecureRandom()): KeyPair {
                val exponent = BigInteger(PRIME.bitLength() - 1, random).max(BigInteger.TWO)
                return KeyPair(exponent, GENERATOR.modPow(exponent, PRIME))
            }
        }
    }

    /** HKDF (RFC 5869) with SHA-256, a zero salt and empty info; [length] at most one hash block. */
    fun hkdfSha256(inputKey: ByteArray, length: Int): ByteArray {
        require(length <= 32)
        val pseudoRandomKey = hmacSha256(ByteArray(32), inputKey)
        return hmacSha256(pseudoRandomKey, byteArrayOf(1)).copyOf(length)
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    /** Big-endian magnitude with no sign byte. */
    private fun unsigned(value: BigInteger): ByteArray =
        value.toByteArray().let { if (it.size > 1 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
}

// The Secret Service API as dbus-java proxy interfaces. Method names are the D-Bus member names.
// https://specifications.freedesktop.org/secret-service-spec/latest/

/** Two out-arguments of one D-Bus method. */
internal class DBusPair<A, B>(@field:Position(0) val first: A, @field:Position(1) val second: B) : Tuple()

/**
 * The spec's `Secret` struct, `(oayays)`: session, algorithm parameters, value, content type.
 *
 * ⚠⚠ Never log or print one. dbus-java's `toString()` is final and prints every field, and over a
 * `plain` session [value] is the key itself.
 */
internal class SecretStruct(
    @field:Position(0) val session: DBusPath,
    @field:Position(1) val parameters: ByteArray,
    @field:Position(2) val value: ByteArray,
    @field:Position(3) val contentType: String,
) : Struct()

@DBusInterfaceName("org.freedesktop.Secret.Service")
@JvmSuppressWildcards
internal interface SecretServiceApi : DBusInterface {
    fun OpenSession(algorithm: String, input: Variant<*>): DBusPair<Variant<*>, DBusPath>
    fun SearchItems(attributes: Map<String, String>): DBusPair<List<DBusPath>, List<DBusPath>>
    fun Unlock(objects: List<DBusPath>): DBusPair<List<DBusPath>, DBusPath>
    fun Lock(objects: List<DBusPath>): DBusPair<List<DBusPath>, DBusPath>
    fun ReadAlias(name: String): DBusPath
}

@DBusInterfaceName("org.freedesktop.Secret.Collection")
@JvmSuppressWildcards
internal interface SecretCollectionApi : DBusInterface {
    fun CreateItem(properties: Map<String, Variant<*>>, secret: SecretStruct, replace: Boolean): DBusPair<DBusPath, DBusPath>
}

@DBusInterfaceName("org.freedesktop.Secret.Item")
internal interface SecretItemApi : DBusInterface {
    fun GetSecret(session: DBusPath): SecretStruct
    fun Delete(): DBusPath
}

@DBusInterfaceName("org.freedesktop.Secret.Prompt")
internal interface SecretPromptApi : DBusInterface {
    fun Prompt(windowId: String)

    // ⚠⚠ `Dismiss` is left out on purpose, so nothing here can call it: see `runPrompt`.

    /** Emitted when the prompt closes, answered or dismissed. */
    class Completed(path: String, val dismissed: Boolean, val result: Variant<*>) : DBusSignal(path, dismissed, result)
}
