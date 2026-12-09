package org.tenshu.sync.proxy

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.tenshu.identity.EntitlementSignature
import org.tenshu.sync.common.MemberStanding
import org.tenshu.sync.common.SyncRelay

/**
 * Whether each folder shared **with** this member is ending, or gone, because its owner closed their account
 * (`shared-realm-lifecycle.md` §7.2, SL-7). In memory only: it is the relay's latest answer, checked here.
 *
 * - **Closing** needs a commerce-signed closure record that verifies against the A29 trust anchor and names this
 *   realm as a shared one ([MemberStanding.verifiedClosure]). A relay can withhold one, never invent one.
 * - **Unavailable** is the relay's unsigned `realmErased`. ⚠⚠ It only lets the app *offer* to remove the copy
 *   ([SharedRealmEnder.endUnavailable], on the user's tap): nothing here deletes anything (decision 12.4, R6), so a
 *   relay that lies costs a false notice and no data.
 *
 * It asks about each member realm once per session and once a day ([onSyncCycle]), and also hears the answer
 * [SharedRealmEnder.assess] fetches after a `401` ([observe]). Owned realms are never asked about here.
 */
internal class ShareAvailabilityTracker(
    private val relay: SyncRelay,
    /** The A29 keys a closure record may be signed by. */
    private val trustedIssuerKeys: () -> List<ByteArray>,
    private val verify: (publicKey: ByteArray, message: ByteArray, signature: ByteArray) -> Boolean,
    /** The realms this device is a **member** of, with its current member key. ⚠ Never an owned realm. */
    private val memberRealms: () -> List<MemberRealm>,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
    private val isForgetting: () -> Boolean = { false },
    private val checkIntervalMs: Long = CHECK_INTERVAL_MS,
) {
    class MemberRealm(val realmId: String, val memberKey: ByteArray, val masterPublicKey: ByteArray?)

    /** One realm's state. [erasesAt] is set only from a verified record, and holds only until [closureExpiresAt]. */
    data class State(val erasesAt: Long?, val unavailable: Boolean, val closureExpiresAt: Long? = null)

    private val lock = reentrantLock()
    private val states = HashMap<String, State>()
    private val nextCheckAt = HashMap<String, Long>()

    /** Consecutive checks of a realm the relay did not answer, for the backoff ([checkOne]). */
    private val unanswered = HashMap<String, Int>()
    private var running: Job? = null

    /** Take in a `standing` answer for the member realm [realmId]. */
    fun observe(realmId: String, answer: MemberStanding) {
        val closure = answer.verifiedClosure(realmId, nowMs(), trustedIssuerKeys(), verify)
        val state = State(erasesAt = closure?.erasesAt, unavailable = answer.realmErased, closureExpiresAt = closure?.expiresAt)
        lock.withLock {
            if (state.erasesAt == null && !state.unavailable) states.remove(realmId) else states[realmId] = state
            // ⚠ Asked again once the record expires, not a day later: commerce re-posts a live one every sweep, and a
            // reclaimed share's last one simply runs out ([current]).
            closure?.expiresAt?.let { expires -> nextCheckAt[realmId] = minOf(nextCheckAt[realmId] ?: Long.MAX_VALUE, expires) }
        }
    }

    /**
     * The member realms that are ending or gone, by realm id. ⚠ Only realms this device is still a member of.
     *
     * ⚠⚠ A closing state is read against its record's expiry every time (finding 10): the record lives two commerce
     * sweeps, and a share its owner took back must stop saying it ends once the last record ran out, not a day later at
     * the next check.
     */
    fun current(): Map<String, State> {
        val members = memberRealms().map { it.realmId }.toSet()
        val now = nowMs()
        return lock.withLock {
            states.filterKeys { it in members }
                .mapValues { (_, state) ->
                    val expired = state.closureExpiresAt?.let { now >= it } == true
                    if (expired) state.copy(erasesAt = null, closureExpiresAt = null) else state
                }
                .filterValues { it.erasesAt != null || it.unavailable }
        }
    }

    fun isUnavailable(realmId: String): Boolean = current()[realmId]?.unavailable == true

    /** The copy of [realmId] is gone from this device: nothing more to say about it. */
    fun forget(realmId: String) = lock.withLock {
        states.remove(realmId)
        nextCheckAt.remove(realmId)
        unanswered.remove(realmId)
    }

    /** Called on every tick. Launches at most one pass, beside the tick. */
    fun onSyncCycle() {
        if (isForgetting()) return
        if (running?.isActive == true) return
        val now = nowMs()
        val due = memberRealms().filter { realm -> lock.withLock { now >= (nextCheckAt[realm.realmId] ?: Long.MIN_VALUE) } }
        if (due.isEmpty()) return
        running = scope.launch {
            try {
                due.forEach { checkOne(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println("ShareAvailabilityTracker -> pass failed (next cycle retries): ${e.message}")
            }
        }
    }

    /** Ask about one member realm. Exposed for tests. */
    suspend fun checkOne(realm: MemberRealm) {
        // ⚠ The daily deadline moves only on an answer: a relay outage must not put the next check a day away. ⚠⚠ Nor
        // every tick (finding 10): an unanswered check backs off, doubling from [UNANSWERED_RETRY_MS] up to an hour.
        val answer = relay.realmStanding(realm.realmId, realm.memberKey, realm.masterPublicKey)
        if (answer == null) {
            lock.withLock {
                val misses = (unanswered[realm.realmId] ?: 0) + 1
                unanswered[realm.realmId] = misses
                val wait = minOf(UNANSWERED_RETRY_MS shl minOf(misses - 1, 10), MAX_UNANSWERED_RETRY_MS)
                nextCheckAt[realm.realmId] = nowMs() + wait
            }
            return
        }
        lock.withLock {
            unanswered.remove(realm.realmId)
            nextCheckAt[realm.realmId] = nowMs() + checkIntervalMs
        }
        observe(realm.realmId, answer)
    }

    companion object {
        /** How often a member device asks about each folder shared with it, beyond once per session. */
        const val CHECK_INTERVAL_MS: Long = 24L * 60 * 60 * 1000

        /** The first wait after a check the relay did not answer; it doubles per miss. */
        const val UNANSWERED_RETRY_MS: Long = 2L * 60 * 1000

        /** The longest wait between unanswered checks. */
        const val MAX_UNANSWERED_RETRY_MS: Long = 60L * 60 * 1000

        /**
         * The commerce issuer keys this build trusts (A29): the built-in ones and a build-configured one in force.
         * ⚠ Not the dev publisher's, which signs test records and never a closure.
         */
        fun trustedCommerceIssuerKeys(): List<ByteArray> = EntitlementSignature.trustedPublisherIds()
            .filter { it != EntitlementSignature.DEV_PUBLISHER_ID }
            .flatMap { EntitlementSignature.publicKeysFor(it) }
    }
}
