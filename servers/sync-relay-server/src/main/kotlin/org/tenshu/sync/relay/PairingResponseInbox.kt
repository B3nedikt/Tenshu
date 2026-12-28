package org.tenshu.sync.relay

import org.tenshu.core.common.util.HlcStamp
import org.tenshu.sync.relay.mailbox.PairingOfferRegistry
import java.util.concurrent.ConcurrentHashMap

/**
 * The join flow's response mailbox — `POST /sync/pairing/response` fills it, the joiner peeks
 * (`POST /sync/pairing/response/peek`) and acks (`POST /sync/pairing/ack`) — held in memory for
 * both mailbox implementations, like [PairingRequestInbox].
 *
 * Keyed by the joiner's `pairingSecretHash` (F7, `relay-metadata-minimisation.md`): the relay is
 * never sent the pairing secret, so it cannot key anything by it.
 *
 * ⚠⚠ **Bounded in time the way the offer flow is** (`PairingOfferRegistry`):
 *  - a response is served and kept for [ttlMs] — [PAIRING_REQUEST_TTL_MS], the five-minute
 *    pairing window plus the offer flow's two-minute grace ([RelayConfig.PAIRING_OFFER_RESPONSE_TTL_MS]).
 *    Before this, a response the joiner never acked (it gave up, crashed past its budget, or
 *    never existed) held an encrypted master-key blob until the process restarted;
 *  - an **ack** removes the response and leaves a **consumed marker** for [consumedRetentionMs]
 *    ([PairingOfferRegistry.CONSUMED_RETENTION_MS], 24 h), so the same hash cannot be filled a
 *    second time. A host session mints a fresh secret per pairing, so a legitimate second fill of
 *    an acked hash does not exist.
 *
 *
 * ⚠⚠ **The joiner's relay registration rides the response and is applied on delivery.**
 * Registering the joiner's signing key when the host *posts* would let a joiner that never fetched
 * within [ttlMs] (it gave up, crashed, or the host approved a request whose device had gone)
 * leave a registered device whose key was never delivered — a permanent member of
 * `DeviceRegistry.deviceIds`, which never acks a tombstone, so the realm's tombstone GC quorum
 * (`MailboxStore.gcSweep`) could never be met again. So [post] stores a [PendingRegistration] with
 * the response, verified by the route, and [peek] hands it back with the bytes so
 * the route registers it **before** serving them: the joiner's first authenticated call (after it
 * has decrypted the key) finds its registration, and a response that expires undelivered leaves
 * nothing behind. A relay restart loses both together, which is the same consistent outcome.
 *
 * ⚠ The posting route is JWT-authenticated, but realm creation is open and the hash is the poster's to make up, so a
 * realm holds at most [MAX_LIVE_RESPONSES_PER_OWNER] live responses, oldest dropped first.
 * Sweeps run on the write path at most once per [PairingRequestInbox.SWEEP_INTERVAL_MS], for the
 * reason [PairingRequestInbox] gives.
 */
class PairingResponseInbox(
    private val ttlMs: Long = PAIRING_REQUEST_TTL_MS,
    private val consumedRetentionMs: Long = PairingOfferRegistry.CONSUMED_RETENTION_MS,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    /** Outcome of [post]. */
    enum class PostResult { STORED, CONSUMED }

    /**
     * The `DeviceRegistry.register` call a verified `POST /sync/pairing/response` would have made,
     * deferred until the joiner fetches the response (class KDoc). [admittedAt] is opaque here.
     */
    class PendingRegistration(
        val ownerId: String,
        val deviceId: String,
        publicKey: ByteArray,
        val admittedAt: HlcStamp?,
        /**
         * The encoded A33 admission chain this admission was verified through (null when A1 signed
         * it directly). ⚠⚠ The whole chain is **re-verified at delivery** — the approver against
         * the removal ledger AND the key-scoped revocation list (§7j, §7j.10): it was verified at
         * post time, up to one TTL earlier, and a remover strips the key at once while the removal
         * tombstone lands later. Device ids alone would miss the revocation half (S1).
         */
        admissionCertChain: ByteArray? = null,
    ) {
        val publicKey: ByteArray = publicKey.copyOf()
        val admissionCertChain: ByteArray? = admissionCertChain?.copyOf()
    }

    /** What [peek] serves: the sealed response and the registration it carries. */
    class Delivery(val encryptedKey: ByteArray, val registration: PendingRegistration?)

    private class Live(
        val encryptedKey: ByteArray,
        val registration: PendingRegistration?,
        val storedAtMs: Long,
    )

    private val live = ConcurrentHashMap<String, Live>()
    private val consumedAtMs = ConcurrentHashMap<String, Long>()

    /** Serialises [post]'s consumed-check + insert with [ack]'s remove + retire. */
    private val transition = Any()

    @Volatile
    private var lastSweepMs: Long = 0L

    /**
     * Test seam: runs inside [post]'s transition, between the consumed check and the insert — the
     * window an overlapping [ack] must not be able to complete in. `null` in production. Set and
     * read on the posting thread only (the ack never reads it), so it needs no `@Volatile`.
     */
    internal var afterConsumedCheck: (() -> Unit)? = null

    /**
     * Store (or replace — the host's self-heal retry re-posts the same response) the response
     * for [pairingSecretHash]. Refused once the hash has been acked.
     */
    fun post(
        pairingSecretHash: String,
        encryptedKey: ByteArray,
        registration: PendingRegistration? = null,
    ): PostResult {
        val now = nowMs()
        maybeSweep(now)
        // ⚠ Check-and-insert is one transition with [ack]'s remove-and-retire: otherwise a retry
        // that read "not consumed" could insert AFTER an overlapping ack retired the hash, and the
        // mailbox would report consumed while serving the refill for another TTL.
        synchronized(transition) {
            if (isConsumed(pairingSecretHash)) return PostResult.CONSUMED
            afterConsumedCheck?.invoke()
            registration?.let { dropOldestOver(it.ownerId, except = pairingSecretHash) }
            live[pairingSecretHash] = Live(encryptedKey, registration, now)
        }
        return PostResult.STORED
    }

    /** Makes room for one more response of [ownerId]. ⚠ Held under [transition], like the insert it precedes. */
    private fun dropOldestOver(ownerId: String, except: String) {
        val ofOwner = live.entries.filter { it.value.registration?.ownerId == ownerId && it.key != except }
        val excess = ofOwner.size - (MAX_LIVE_RESPONSES_PER_OWNER - 1)
        if (excess > 0) ofOwner.sortedBy { it.value.storedAtMs }.take(excess).forEach { live.remove(it.key) }
    }

    /**
     * Peek — never destructive; `null` when absent or past [ttlMs]. The caller applies
     * [Delivery.registration] before serving [Delivery.encryptedKey] (class KDoc).
     */
    fun peek(pairingSecretHash: String): Delivery? {
        val now = nowMs()
        val entry = live[pairingSecretHash] ?: return null
        if (now - entry.storedAtMs >= ttlMs) {
            live.remove(pairingSecretHash, entry)
            return null
        }
        return Delivery(entry.encryptedKey, entry.registration)
    }

    /** [peek]'s bytes alone — for tests of the TTL and consumed marker. */
    fun get(pairingSecretHash: String): ByteArray? = peek(pairingSecretHash)?.encryptedKey

    /**
     * The joiner consumed the response: drop it and retire the hash. Marks the hash consumed only
     * when a response was actually live, so an ack under a guessed hash cannot pre-empt a future
     * response (hashes are 256-bit, but the route is unauthenticated).
     */
    fun ack(pairingSecretHash: String) {
        val now = nowMs()
        synchronized(transition) {
            if (live.remove(pairingSecretHash) != null) consumedAtMs[pairingSecretHash] = now
        }
        maybeSweep(now)
    }

    /** `true` while [pairingSecretHash] carries a consumed marker inside its retention. */
    fun isConsumed(pairingSecretHash: String): Boolean {
        val consumed = consumedAtMs[pairingSecretHash] ?: return false
        return nowMs() - consumed < consumedRetentionMs
    }

    /** Drops expired responses and consumed markers past their retention. */
    fun sweep(now: Long = nowMs()) {
        live.entries.removeIf { now - it.value.storedAtMs >= ttlMs }
        consumedAtMs.entries.removeIf { now - it.value >= consumedRetentionMs }
    }

    /**
     * Account closure (F12): drop every live response whose queued registration names [ownerId],
     * and return how many. ⚠ Without this a peek inside the TTL after erasure would re-register
     * the joiner into the erased realm — the registration outlives `DeviceRegistry.eraseOwner`
     * because it is not in the registry yet. Consumed markers carry no owner and stay.
     */
    fun eraseOwner(ownerId: String): Int {
        var removed = 0
        synchronized(transition) {
            val it = live.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value.registration?.ownerId == ownerId) {
                    it.remove()
                    removed++
                }
            }
        }
        return removed
    }

    /**
     * The registrations of [deviceId] into [ownerId] that live (unexpired) responses queue.
     * ⚠⚠ Not every one orders a removal — `routing/QueuedAdmission.kt` decides which stamps count.
     */
    fun pendingRegistrations(ownerId: String, deviceId: String): List<PendingRegistration> {
        val now = nowMs()
        return live.values
            .filter { now - it.storedAtMs < ttlMs }
            .mapNotNull { it.registration }
            .filter { it.ownerId == ownerId && it.deviceId == deviceId }
    }

    /** Live response count — for the bound's tests, not for logic. */
    fun liveCount(): Int = live.size

    /** Consumed-marker count — for the bound's tests, not for logic. */
    fun consumedCount(): Int = consumedAtMs.size

    private fun maybeSweep(now: Long) {
        if (now - lastSweepMs >= PairingRequestInbox.SWEEP_INTERVAL_MS) {
            lastSweepMs = now
            sweep(now)
        }
    }

    companion object {
        /** Live responses one realm may hold: the same figure as the requests they answer. */
        const val MAX_LIVE_RESPONSES_PER_OWNER: Int = MAX_PENDING_PAIRING_REQUESTS_PER_OWNER
    }
}
