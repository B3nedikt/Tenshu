package org.tenshu.core.common.delegate

import org.tenshu.core.common.epc.ControlSessionProvisioner
import org.tenshu.core.common.util.nextSecureRandomBytes
import kotlin.time.Clock

/**
 * The claim on minting this phone's realm (`ios-standalone-first-launch.md` §4.3): two first-party apps
 * launched for the first time together must not both create a realm. An add-only Keychain item in the
 * shared group, carrying a random nonce: the app whose add succeeds mints, every other one waits for
 * the bridge.
 *
 * The claimant checks it still holds the claim before it creates the realm and before it publishes.
 * A claim older than [STALE_AFTER_MS] (its app was killed mid-genesis) may be taken over.
 */
object StandaloneClaim {

    /** A claim this process holds. */
    class Held internal constructor(internal val value: String)

    /** Long past a genesis (an Argon2id stretch and the realm's first rows: seconds). */
    const val STALE_AFTER_MS: Long = 120_000L

    /** Take the claim, or null when another app holds a live one, or the Keychain refused. */
    fun take(): Held? = logic.take()

    /** Whether [held] is still the claim on record (not taken over meanwhile). */
    fun stillHeld(held: Held): Boolean = logic.stillHeld(held)

    /** Give [held] up, if it is still the claim on record. */
    fun release(held: Held) = logic.release(held)

    /**
     * Whether some app, this one included, holds a live claim: a genesis may be under way. A purge
     * asks this first (a mint's custody reads ABSENT until its first write). ⚠ A stamp nobody can parse
     * is not live (or a forget would wait on it for good), and neither is a Keychain read that failed:
     * the claim cannot tell that from absent. This process's own setup is covered apart from the
     * Keychain (`FirstPartyLocalRuntime.custodianRunning`).
     */
    fun isLive(): Boolean = logic.isLive()

    private val logic by lazy {
        ClaimLogic(
            store = SecurityClaimStore(SecurityFrameworkKeychain(ControlCustodyKeychain.SERVICE, ControlSessionProvisioner.ACCESS_GROUP)),
            now = { Clock.System.now().toEpochMilliseconds() },
            nonce = { nextSecureRandomBytes(16).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') } },
        )
    }

    internal const val ACCOUNT: String = "standalone.claim"
}

/** The claim's one Keychain item. `add` never replaces. */
internal interface ClaimStore {
    /** `true` added, `false` an item was there, `null` the Keychain failed. */
    fun add(value: String): Boolean?
    fun read(): String?
    fun delete()
}

private class SecurityClaimStore(private val keychain: SecurityFrameworkKeychain) : ClaimStore {
    override fun add(value: String): Boolean? = keychain.addIfAbsent(StandaloneClaim.ACCOUNT, value.encodeToByteArray())
    override fun read(): String? = keychain.get(StandaloneClaim.ACCOUNT)?.decodeToString()
    override fun delete() = keychain.delete(StandaloneClaim.ACCOUNT)
}

/** The claim's rules over a [ClaimStore]. A value is `<nonce>|<taken at, epoch ms>`. */
internal class ClaimLogic(
    private val store: ClaimStore,
    private val now: () -> Long,
    private val nonce: () -> String,
) {
    fun take(): StandaloneClaim.Held? {
        val value = "${nonce()}|${now()}"
        when (store.add(value)) {
            true -> return StandaloneClaim.Held(value)
            null -> return null
            false -> Unit
        }
        val current = store.read() ?: return retakeOnce(value)
        val takenAt = current.substringAfter('|', "").toLongOrNull()
        // An unreadable stamp is a claim nobody can ever release: as stale as a dead app's.
        val stale = takenAt == null || now() - takenAt > StandaloneClaim.STALE_AFTER_MS
        if (!stale) return null
        // ⚠ Re-read right before the delete: a second app may have taken the stale claim over since
        // the read above, and deleting ITS fresh claim would let both of us hold one. (The Keychain
        // has no compare-and-delete; this narrows the window to two calls.)
        if (store.read() != current) return null
        println("[standalone] the claim on minting is stale: taken over")
        store.delete()
        return retakeOnce(value)
    }

    /** One more add, after the item was gone or removed, confirmed by reading it back. */
    private fun retakeOnce(value: String): StandaloneClaim.Held? =
        if (store.add(value) == true && store.read() == value) StandaloneClaim.Held(value) else null

    fun stillHeld(held: StandaloneClaim.Held): Boolean = store.read() == held.value

    fun isLive(): Boolean {
        val current = store.read() ?: return false
        val takenAt = current.substringAfter('|', "").toLongOrNull() ?: return false
        return now() - takenAt <= StandaloneClaim.STALE_AFTER_MS
    }

    fun release(held: StandaloneClaim.Held) {
        if (stillHeld(held)) store.delete()
    }
}
