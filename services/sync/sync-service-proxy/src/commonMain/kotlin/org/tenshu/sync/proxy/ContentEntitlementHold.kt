package org.tenshu.sync.proxy

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.math.min

/**
 * Holds a realm's content uploads after the relay refused one for **entitlement**: a `402`, or a
 * `403 entitlement_owner_mismatch`. One refused `PUT` per window, on the schedule [RejectionBackoff]
 * uses (2 s doubling to 2 min).
 *
 * ⚠⚠ **Keyed by realm owner.** Each realm presents its own credential, so a lapsed shared realm says
 * nothing about the personal realm. That is why this is neither [ContentEmitBackoff]'s plane breaker,
 * which serves every realm, nor the scheduler's `entitlementBackoff`.
 *
 * ⚠⚠ **Only an upload that landed, or a sign the credential changed, ends a hold.** The block drain
 * clears `entitlementBackoff` on any pass that refused nothing, an empty queue included, so sharing
 * it would re-open this hold on every tick of a content-only backlog.
 *
 * ⚠ In memory: a restart costs one refused `PUT` per realm. Thread-safe, because inline uploads
 * report here from outside the scheduler's tick lock.
 */
@OptIn(ExperimentalAtomicApi::class)
class ContentEntitlementHold(
    private val nowMs: () -> Long,
    private val baseMs: Long = RejectionBackoff.DEFAULT_BASE_DELAY_MS,
    private val maxMs: Long = RejectionBackoff.DEFAULT_MAX_DELAY_MS,
) {
    private data class Hold(
        /** Monotonic, surviving a release, so a landing can tell whether a refusal came after it began. */
        val refusals: Long = 0,
        val windows: Int = 0,
        val untilMs: Long = 0,
        val recoveryTaken: Boolean = false,
    )

    private val holds = AtomicReference<Map<String, Hold>>(emptyMap())

    private inline fun update(change: (Map<String, Hold>) -> Map<String, Hold>) {
        while (true) {
            val current = holds.load()
            if (holds.compareAndSet(current, change(current))) return
        }
    }

    /** Whether [ownerId]'s uploads are inside a window. */
    fun isHolding(ownerId: String): Boolean {
        val hold = holds.load()[ownerId] ?: return false
        return nowMs() < hold.untilMs
    }

    /** How many refusals [ownerId] has met; read before an attempt and handed to [accepted]. */
    fun refusals(ownerId: String): Long = holds.load()[ownerId]?.refusals ?: 0

    /**
     * The relay refused [ownerId]'s write. ⚠ A refusal inside a live window does not lengthen it:
     * concurrent uploads refused together are one answer, and must not skip the schedule ahead.
     */
    fun refused(ownerId: String) {
        val now = nowMs()
        update { current ->
            val hold = current[ownerId] ?: Hold()
            val next = if (now < hold.untilMs) {
                hold.copy(refusals = hold.refusals + 1)
            } else {
                val windows = hold.windows + 1
                Hold(refusals = hold.refusals + 1, windows = windows, untilMs = now + delayFor(windows))
            }
            current + (ownerId to next)
        }
    }

    /**
     * An upload for [ownerId] landed. The relay checks the credential before anything else on a
     * `PUT`, so this proves it works.
     *
     * ⚠⚠ Ignored when a refusal arrived after the upload began ([refusalsAtStart]): a slow upload that
     * passed the gate before the credential lapsed proves nothing about the credential now.
     */
    fun accepted(ownerId: String, refusalsAtStart: Long) {
        update { current ->
            val hold = current[ownerId]
            if (hold == null || hold.windows == 0 || hold.refusals != refusalsAtStart) {
                current
            } else {
                current + (ownerId to Hold(refusals = hold.refusals))
            }
        }
    }

    /** The credential may have changed (one appeared, or the network came back): every hold ends. */
    fun releaseAll() {
        update { current -> current.mapValues { (_, hold) -> Hold(refusals = hold.refusals) } }
    }

    /**
     * True once per window, when [ownerId]'s window has elapsed: the moment to fetch a missing
     * entitlement record before the next probe. ⚠ Once only, because a shut metered gate can leave a
     * window elapsed with no probe to re-arm it, and this must not become a request per tick.
     */
    fun takeRecovery(ownerId: String): Boolean {
        val now = nowMs()
        while (true) {
            val current = holds.load()
            val hold = current[ownerId] ?: return false
            if (hold.windows == 0 || now < hold.untilMs || hold.recoveryTaken) return false
            if (holds.compareAndSet(current, current + (ownerId to hold.copy(recoveryTaken = true)))) return true
        }
    }

    private fun delayFor(windows: Int): Long {
        val scaled = baseMs shl min(windows - 1, MAX_SHIFT)
        return if (scaled <= 0L) maxMs else min(scaled, maxMs)
    }

    private companion object {
        const val MAX_SHIFT = 30
    }
}
