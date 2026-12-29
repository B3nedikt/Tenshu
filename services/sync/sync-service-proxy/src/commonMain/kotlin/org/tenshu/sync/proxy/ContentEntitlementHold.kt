package org.tenshu.sync.proxy

import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.entity.DataId
import org.tenshu.identity.Entitlement
import org.tenshu.identity.EntitlementSignature
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.math.min

/**
 * Holds a realm's content uploads after the relay refused one for **entitlement**: a `402`, or a
 * `403 entitlement_owner_mismatch`. One refused `PUT` per window, on the schedule [RejectionBackoff]
 * uses (2 s doubling to 2 min). `SyncScheduler` keeps a second, separate instance for shared realms' block pushes.
 *
 * ⚠⚠ **Keyed by realm owner.** Each realm presents its own credential, so a lapsed shared realm says
 * nothing about the personal realm. That is why this is neither [ContentEmitBackoff]'s plane breaker,
 * which serves every realm, nor the scheduler's `entitlementBackoff`.
 *
 * ⚠⚠ **Only an upload that landed, or a sign the credential changed, ends a hold.** The second includes
 * [credentialOf] answering differently than it did at the refusal: a shared realm's record is renewed, here or on
 * another of the owner's devices, without any signal reaching [releaseAll]. The block drain
 * clears `entitlementBackoff` on any pass that refused nothing, an empty queue included, so sharing
 * it would re-open this hold on every tick of a content-only backlog.
 *
 * ⚠ In memory: a restart costs one refused `PUT` per realm. Thread-safe, because inline uploads
 * report here from outside the scheduler's tick lock.
 */
@OptIn(ExperimentalAtomicApi::class)
class ContentEntitlementHold(
    private val nowMs: () -> Long,
    /**
     * Names the stored record a realm's writes present, see [storedCredential]. Read at a refusal and while a hold is
     * live. ⚠ No default: a hold that never asks makes a renewed realm wait out its window.
     */
    private val credentialOf: (ownerId: String) -> Any?,
    private val baseMs: Long = RejectionBackoff.DEFAULT_BASE_DELAY_MS,
    private val maxMs: Long = RejectionBackoff.DEFAULT_MAX_DELAY_MS,
) {
    private data class Hold(
        /** Monotonic, surviving a release, so a landing can tell whether a refusal came after it began. */
        val refusals: Long = 0,
        val windows: Int = 0,
        val untilMs: Long = 0,
        val recoveryTaken: Boolean = false,
        /** [credentialOf] when the relay refused. */
        val refusedCredential: Any? = null,
    )

    /** ⚠ Never longer than [maxMs] ahead: a wall clock set back during a hold must not stretch it. */
    private fun isLive(ownerId: String, hold: Hold, now: Long): Boolean =
        now < hold.untilMs && hold.untilMs - now <= maxMs && credentialOf(ownerId) == hold.refusedCredential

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
        return isLive(ownerId, hold, nowMs())
    }

    /** How many refusals [ownerId] has met; read before an attempt and handed to [accepted]. */
    fun refusals(ownerId: String): Long = holds.load()[ownerId]?.refusals ?: 0

    /**
     * The relay refused [ownerId]'s write. ⚠ A refusal inside a live window does not lengthen it:
     * concurrent uploads refused together are one answer, and must not skip the schedule ahead.
     *
     * @return whether this is the first refusal since the realm was last accepted or released.
     */
    fun refused(ownerId: String): Boolean {
        val now = nowMs()
        val credential = credentialOf(ownerId)
        var first = false
        update { current ->
            val hold = current[ownerId] ?: Hold()
            first = hold.windows == 0
            val next = if (isLive(ownerId, hold, now)) {
                hold.copy(refusals = hold.refusals + 1)
            } else {
                val windows = hold.windows + 1
                Hold(
                    refusals = hold.refusals + 1,
                    windows = windows,
                    untilMs = now + delayFor(windows),
                    refusedCredential = credential,
                )
            }
            current + (ownerId to next)
        }
        return first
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

/** The window of the entitlement record stored for [ownerId], which every renewal moves; `null` without a record. */
internal fun storedCredential(sessionContext: SessionContext, ownerId: String): Any? {
    val id = DataId.StringDataId.create(context = sessionContext.context, type = Entitlement.ID, keyValue = ownerId)
    return sessionContext.database.getData(id)?.let(EntitlementSignature::fieldsOf)?.let { it.validFrom to it.validUntil }
}
