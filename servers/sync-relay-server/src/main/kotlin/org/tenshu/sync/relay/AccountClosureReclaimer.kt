package org.tenshu.sync.relay

import org.tenshu.core.common.security.AccountClosureClaims
import org.tenshu.core.common.security.AccountClosureScope
import org.tenshu.core.common.security.Ed25519Backend
import org.tenshu.sync.relay.auth.DeviceRegistry
import org.tenshu.sync.relay.mailbox.AccountWitnessRegistry
import org.tenshu.sync.relay.mailbox.CredentialIssuanceRegistry
import org.tenshu.sync.relay.mailbox.MembershipRegistry
import org.tenshu.sync.relay.mailbox.RealmRegistry

/**
 * Turns a **verified** commerce account-closure record into the erasure of everything the relay holds
 * for that owner (`retention-quota-model.md` Face A / D4 — the trigger half of P3; since F12 the body
 * is [AccountErasure], not the content-only `reclaimOwner` it used to be).
 *
 * ⚠⚠ **This is the only thing in the system that can permanently destroy user content**, so every
 * decision it makes is a refusal until proven otherwise. Five independent brakes stand between a
 * request and a delete, and each one alone is sufficient to stop it:
 *
 *  1. **The flag.** [RelayConfig.accountClosureReclaim] defaults `false`. Production opened it on
 *     2026-10-24 by maintainer decision, ahead of ⚖️ counsel's review of the retention text (owed).
 *  2. **The signature.** The caller must present a record signed by the commerce issuer key the
 *     relay already trusts. Verification happens *before* this class is reached.
 *  3. **Freshness.** The record is short-lived; commerce stops re-issuing when an account reopens,
 *     so a stale record cannot authorise anything. Also enforced before this class.
 *  4. **Grace.** Measured from commerce's recorded closure time, never from delivery — a delayed or
 *     retried record cannot shorten the window.
 *  5. **The witness (T-CB-15).** Commerce takes an account's `ownerId` on the client's word, so a
 *     signed record proves only that *some* account named this realm. The record must carry a value
 *     a **still-admitted** device of the owner presented to this relay ([AccountWitnessRegistry]), and
 *     a realm that has ever had a member is never erased this way, because a member authenticates as
 *     the realm. A closure that fails this keeps the data: a wrongly retained realm can be erased
 *     later, and a wrongly erased one cannot come back.
 *
 * ⚠ P3's "unless an open account still holds the realm" is commerce's decision, made before a record
 * is minted (`closedAccountsWithOwners`). The relay erases exactly the `ownerId` it is handed.
 *
 * **Two kinds of record since SL-7** (`shared-realm-lifecycle.md` §7.2, §7.4):
 *  - ⭐ A **shared-realm** record ([AccountClosureScope.SHARED_REALM]) carries the realm master's allowance proof that
 *    commerce kept. Brake 5 is then the proof instead: it must verify against the realm's **stored** master key, and
 *    only then is `hasMemberHistory` passed over. A stranger cannot produce that proof and a member holds no master
 *    key. ⚠⚠ A realm any account's bearer token was presented for is personal and never erased this way. Any other
 *    `scope` keeps the data.
 *  - A **contested** record (an open account shares the owner, `heldUntil` set) is also held until `heldUntil`. Then the
 *    ordinary brakes apply.
 *
 * ⚠⚠ **Every personal record is held while the owner's own devices have presented a credential issued after the closure**
 * ([CredentialIssuanceRegistry]), contested or not. Commerce leaves a closure out of its sweep only while an open account
 * is bound to the realm *now*: the owner who came back on a new account and later signed in on another realm, or closed
 * that account too, makes the old closure mintable again, months past a grace that still runs from the first closure.
 * The newer account's own closure carries a newer `closedAt`, so it still erases, after its own full grace, if a
 * still-admitted device presented that account's token (brake 5). ⚠ Where none did (the device was removed, or the newer
 * credential was a synced record), both closures are held and only an operator's reviewed release erases. ⚠⚠ Never let a
 * later closure of *any* account naming the realm lift the hold instead: commerce takes the realm on the client's word,
 * so a stranger could open and close an account to erase a realm in use.
 *
 * ⚠ Deliberately *not* idempotency-tracked: erasing an already-erased owner is a no-op that reports
 * zeros ([AccountErasure] is safe to repeat, and finishes a previous run's byte phase), so a retried
 * delivery needs no dedupe state. Adding one would be state the relay has to keep correct for no gain.
 */
class AccountClosureReclaimer(
    private val erasure: AccountErasure,
    private val config: RelayConfig,
    private val witnesses: AccountWitnessRegistry,
    private val devices: DeviceRegistry,
    private val realms: RealmRegistry,
    private val membership: MembershipRegistry,
    /** Checks a shared-realm record's master proof against the realm's stored key. */
    private val ed25519: Ed25519Backend,
    /** `latest_credential_issued_at`, which holds any personal record older than it (§7.4). */
    private val credentialIssuance: CredentialIssuanceRegistry,
    /** Where a shared-realm record with a verified proof is kept for `standing` (§7.2). */
    private val notices: SharedRealmClosureNotices = SharedRealmClosureNotices(),
) {

    /** What [reclaimIfDue] decided — every outcome is reportable, none is silent. */
    sealed interface Outcome {
        /** The flag is off (the default). Nothing was read or written. */
        data object Disabled : Outcome

        /** Valid closure, but still inside the grace window. Nothing was deleted. */
        data class WithinGrace(val remainingMs: Long) : Outcome

        /** Past grace, but nothing ties the closed account to this realm. Nothing was deleted. */
        data object NotWitnessed : Outcome

        /**
         * A shared-realm record whose master proof does not verify against this realm's stored key, names a realm this
         * relay does not hold, or names a personal realm; or a `scope` this relay does not know. Nothing was deleted.
         */
        data object NoMasterProof : Outcome

        /**
         * A personal record, held (§7.4). [untilMs] is when a contested record's hold ends unless a newer credential is
         * presented first; `null` when the owner's own devices have presented a credential issued after the closure,
         * which holds any personal record.
         */
        data class ContestedHold(val untilMs: Long?) : Outcome

        /** Past grace: everything the relay held for the owner was erased (bar the `erased_realm` tombstone). */
        data class Reclaimed(val result: AccountErasure.Report) : Outcome
    }

    /**
     * Erase [claims]'s owner if the closure is past the configured grace window.
     *
     * [nowMs] is injected rather than read from the clock so the grace boundary is testable and so
     * a caller can pin one instant across a batch. [notice] is the record's verified members' notice, kept for
     * `standing` when it is a shared-realm record the relay would act on. ⚠⚠ Never the actionable record itself:
     * `standing` needs no authentication, and that record erases.
     */
    fun reclaimIfDue(claims: AccountClosureClaims, nowMs: Long, notice: SharedRealmClosureNotices.Notice? = null): Outcome {
        if (!config.accountClosureReclaim) return Outcome.Disabled
        // ⚠⚠ Before anything else: a scoped record is decided by its own evidence alone, and never by the personal rules.
        if (claims.scope != null) return sharedRealm(claims, nowMs, notice)

        withinGrace(claims, nowMs)?.let { return it }
        return eraseUnless(claims.ownerId) { refusal(claims, nowMs) }
    }

    private fun refusal(claims: AccountClosureClaims, nowMs: Long): Outcome? {
        // ⚠⚠ First: a re-post is how an interrupted erasure finishes (`AccountErasure`), and nothing is left to protect. A
        // request that was under way can have written a newer credential after the rows went; it must not hold the rest.
        if (realms.isErased(claims.ownerId)) return null
        if (isInUseSinceClosure(claims) && !isReleased(claims)) return Outcome.ContestedHold(untilMs = null)
        claims.heldUntilSec?.let { heldUntilSec ->
            val untilMs = heldUntilSec * 1_000
            if (nowMs < untilMs) return Outcome.ContestedHold(untilMs)
        }
        return if (isWitnessed(claims)) null else Outcome.NotWitnessed
    }

    /**
     * Erases [ownerId] unless [refusal] finds a reason not to. ⚠⚠ The one way to an erasure here: [refusal] runs inside
     * the erasing transaction, so a device that comes back meanwhile is either seen by it or finds the realm gone.
     */
    private fun eraseUnless(ownerId: String, refusal: () -> Outcome?): Outcome {
        var refused: Outcome? = null
        val rows = erasure.eraseOwnerRows(ownerId) {
            refused = refusal()
            refused == null
        }
        refused?.let { return it }
        return Outcome.Reclaimed(erasure.eraseOwnerLogAndBytes(ownerId).let { it.copy(rowsErased = it.rowsErased + rows) })
    }

    private fun withinGrace(claims: AccountClosureClaims, nowMs: Long): Outcome.WithinGrace? {
        val elapsedMs = nowMs - claims.closedAtSec * 1_000
        // ⚠ `>=` not `>`: with a zero grace window (a deliberate operator choice, e.g. for an
        // erasure request) a closure must be actionable immediately rather than never.
        if (elapsedMs >= config.accountClosureGraceMs) return null
        return Outcome.WithinGrace(remainingMs = config.accountClosureGraceMs - elapsedMs)
    }

    /**
     * §7.4: one of the owner's own devices presented a credential issued after this closure, so another account is in use
     * on the realm. ⚠⚠ Both times are commerce's (a credential's issue time, the closure time), never the relay's clock.
     * ⚠ A credential must be issued a margin after the closure ([CONTESTED_CREDENTIAL_MARGIN_MS]): one minted in the same
     * second as the close (`closed` is sent in whole seconds) would otherwise hold the erasure for good.
     */
    private fun isInUseSinceClosure(claims: AccountClosureClaims): Boolean {
        val latest = credentialIssuance.latest(claims.ownerId) ?: return false
        return latest > claims.closedAtSec * 1_000 + CONTESTED_CREDENTIAL_MARGIN_MS
    }

    /**
     * An operator reviewed this hold and released it. ⚠⚠ Never a contested record: an open account is bound to the realm,
     * so its devices' newer credential is that account in use. A realm with members stays held by [isWitnessed].
     */
    private fun isReleased(claims: AccountClosureClaims): Boolean =
        claims.heldUntilSec == null && claims.ownerId in config.accountClosureReleasedOwners

    /** §7.2: a shared realm the closed account paid for, erased on the realm master's proof. */
    private fun sharedRealm(claims: AccountClosureClaims, nowMs: Long, notice: SharedRealmClosureNotices.Notice?): Outcome {
        if (claims.scope != AccountClosureScope.SHARED_REALM) return Outcome.NoMasterProof
        val realmId = claims.ownerId
        // ⚠ Already erased (by a stop, or a previous post whose byte phase a crash cut short): finish it, nothing is left
        // to protect. A realm erased that way has no stored key to check a proof against.
        if (realms.isErased(realmId)) {
            withinGrace(claims, nowMs)?.let { return it }
            notices.forget(realmId)
            return Outcome.Reclaimed(erasure.eraseOwner(realmId))
        }
        val stored = realms.get(realmId)?.masterPublicKey ?: return Outcome.NoMasterProof
        val proof = claims.masterProof ?: return Outcome.NoMasterProof
        // ⚠⚠ The stored key, never one the record names: commerce takes a realm id on the client's word too.
        if (!proof.verifies(realmId, stored, ed25519::verify)) return Outcome.NoMasterProof
        // ⚠⚠ A personal realm writes with a bearer token and has a master key too, held by whoever holds the recovery
        // phrase: a share's evidence must never erase one (the same rule as *Stop sharing*).
        fun personal(): Outcome? = if (witnesses.hasAnyWitness(realmId)) Outcome.NoMasterProof else null
        personal()?.let { return it }
        notice?.takeIf { it.isFor(claims) }?.let(notices::remember)
        withinGrace(claims, nowMs)?.let { return it }
        return eraseUnless(realmId, ::personal).also { if (it is Outcome.Reclaimed) notices.forget(realmId) }
    }

    private fun isWitnessed(claims: AccountClosureClaims): Boolean {
        val ownerId = claims.ownerId
        // ⚠⚠ Before the operator release too: no reviewed list may erase a share out from under members.
        if (membership.hasMemberHistory(ownerId)) return false
        if (ownerId in config.accountClosureReleasedOwners) return true
        val witness = claims.accountWitness ?: return false
        return witnesses.devices(ownerId, witness).any { devices.getPublicKey(ownerId, it) != null }
    }

    companion object {
        /** §7.4: how long after the closure a credential must be issued to count as an open account in use. */
        const val CONTESTED_CREDENTIAL_MARGIN_MS = 60_000L
    }
}
