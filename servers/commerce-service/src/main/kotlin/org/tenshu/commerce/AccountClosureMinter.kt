package org.tenshu.commerce

import org.tenshu.commerce.store.ClosedAccount
import org.tenshu.commerce.store.CommerceStore
import org.tenshu.commerce.store.SharedRealmClosure
import org.tenshu.core.common.security.AccountClosureClaims
import org.tenshu.core.common.security.AccountClosureScope
import org.tenshu.core.common.security.AccountOwnerWitness
import org.tenshu.core.common.security.MailAccountKey
import org.tenshu.core.common.security.encodeAccountClosureToken

/**
 * Mints the **account-closure records** the relay verifies before reclaiming an owner's content
 * (`retention-quota-model.md` Face A / D4) — the third thing signed by the A29 issuer key,
 * alongside [EntitlementMinter] (the synced record) and [EntitlementTokenMinter] (the bearer token).
 *
 * ⚠⚠ **A record minted here authorises permanent deletion of a person's files.** The mint authority
 * is a closed account row and nothing else: no lapse, no expiry, no failed payment. Those are all
 * frequent and benign; only a closure means "this person is done".
 *
 * ⚠ **Short-lived and re-minted on every sweep, exactly like the entitlement token.** The TTL is
 * not a property of the closure (a closure is durable) — it is what makes *reopening* safe: an
 * account that reopens stops appearing in [CommerceStore.closedAccountsWithOwners], nothing is
 * re-minted, and the last record simply expires. Without that, a leaked record would be a permanent
 * delete-this-owner capability that could fire against a live account.
 *
 * ⚠ `closedAt` rides as the **recorded closure time**, never "now": the relay measures its grace
 * window from it, so re-minting the same closure must not restart that clock.
 *
 * ⚠⚠ **`iat` is backdated by [IAT_BACKDATE_SEC].** The relay refuses a record whose `iat` is ahead
 * of its own clock and applies no leeway (`decodeAccountClosureToken`), and re-posting does not heal
 * a *persistent* skew: if this box runs fast, every record it ever mints is "not yet valid" and every
 * sweep fails the same way (commerce has run 1.7 s fast before). Backdating absorbs a commerce clock
 * up to that far ahead. It widens nothing that matters: grace runs from `closed`, never from `iat`,
 * and `exp` stays `iat + TTL`, so the record's lifetime is unchanged — it just ends that much sooner.
 *
 * **Three kinds of record** (`shared-realm-lifecycle.md` §7):
 *  - a closed account's **own** realm, unless an open account is bound to it too (T-CB-15);
 *  - ⚠⚠ behind [CommerceConfig.accountClosureContestedMint] (off by default), that skipped case as a **contested**
 *    record with `heldUntil = closedAt + 30 d` (§7.4, decision 12.13). A relay without the contested hold erases on
 *    it, so the flag waits for the relay;
 *  - every **shared realm** a closed account paid for and holds a master proof for (§7.2): no witness, the proof
 *    instead. A relay without SL-7 finds no witness on it and keeps the realm.
 */
class AccountClosureMinter(
    private val config: CommerceConfig,
    private val issuerKeypair: IssuerKeypair,
    private val store: CommerceStore,
) {

    /** One closed account's owner and its freshly-signed record. [sharedRealm]: a §7.2 shared-realm record. */
    data class MintedClosure(val ownerId: String, val token: String, val sharedRealm: Boolean = false)

    /**
     * Mint a record for every closed account that still has a live owner binding, and for every shared realm a closed
     * account paid for (see the class KDoc).
     *
     * ⚠ Accounts without a live owner are already excluded by the store — there is no keyspace to
     * name, and guessing one is the single worst mistake available here.
     */
    fun mintAll(nowMs: Long): List<MintedClosure> {
        // ⚠⚠ Each kind, and each row, on its own (share lifecycle's final review, finding 4): one query or one row that
        // fails for good (a malformed proof, say) must not stop every other closure from being delivered on every sweep.
        // A failure is reported by its class only: a row names an owner, and a record is a delete capability.
        val personal = guarded("personal") { store.closedAccountsWithOwners() }.mapNotNull { row -> each("personal") { mint(row, nowMs) } }
        val contested = if (config.accountClosureContestedMint) {
            guarded("contested") { store.contestedClosedAccounts() }.mapNotNull { row -> each("contested") { mintContested(row, nowMs) } }
        } else {
            emptyList()
        }
        val shared = guarded("shared") { store.sharedRealmClosures() }.mapNotNull { row -> each("shared") { mintSharedRealm(row, nowMs) } }
        return personal + contested + shared
    }

    /**
     * The records for the mail server's address registry (`mail-private-email-service.md` §3.10 *M1b-3 as built*): every
     * closed account with a live owner, **contested ones included**, whatever [CommerceConfig.accountClosureContestedMint]
     * says. The registry keys an address by the account ([MailAccountKey]), never by the realm, so another account bound to
     * the same `ownerId` (the owner back, or a stranger) must not keep a closed account's address alive.
     *
     * ⚠⚠ Scoped [AccountClosureScope.MAIL_ADDRESS], so the relay erases nothing on one, which is what makes minting
     * for a contested closure safe here.
     */
    fun mintForMailServer(nowMs: Long): List<MintedClosure> {
        val closed = guarded("personal") { store.closedAccountsWithOwners() } + guarded("contested") { store.contestedClosedAccounts() }
        return closed.distinctBy { it.accountId }.mapNotNull { row ->
            each("mail") {
                val claims = baseClaims(row.ownerId, row.closedAt, nowMs).copy(
                    accountWitness = MailAccountKey.of(row.accountId),
                    scope = AccountClosureScope.MAIL_ADDRESS,
                )
                MintedClosure(ownerId = row.ownerId, token = encodeAccountClosureToken(claims) { issuerKeypair.sign(it) })
            }
        }
    }

    private inline fun <T> guarded(kind: String, read: () -> List<T>): List<T> = try {
        read()
    } catch (e: Exception) {
        println("Account-closure minting: could not list the $kind closures (${e::class.simpleName}); the others go ahead")
        emptyList()
    }

    private inline fun each(kind: String, mint: () -> MintedClosure): MintedClosure? = try {
        mint()
    } catch (e: Exception) {
        println("Account-closure minting: skipped one $kind closure (${e::class.simpleName})")
        null
    }

    private fun mint(account: ClosedAccount, nowMs: Long, heldUntilSec: Long? = null): MintedClosure {
        val claims = baseClaims(account.ownerId, account.closedAt, nowMs).copy(
            // ⚠⚠ The relay erases only if the owner's own device presented this account's token.
            accountWitness = AccountOwnerWitness.of(account.accountId, account.ownerId),
            heldUntilSec = heldUntilSec,
        )
        return MintedClosure(
            ownerId = account.ownerId,
            token = encodeAccountClosureToken(claims) { issuerKeypair.sign(it) },
        )
    }

    /**
     * §7.4 (decision 12.13, simplified from 12.9): a contested closure is held for the ordinary grace and no longer, unless
     * one of the realm's own devices shows the open account is the owner's. ⚠⚠ No later binding extends it, so a
     * stranger opening accounts cannot hold someone's data past the 30 days the closure promised.
     */
    private fun mintContested(contested: ClosedAccount, nowMs: Long): MintedClosure =
        mint(contested, nowMs, heldUntilSec = (contested.closedAt + CONTESTED_HOLD_MS) / 1000)

    /**
     * §7.2: ⚠⚠ no witness (a relay without SL-7 then keeps the realm), and the realm master's proof.
     *
     * ⚠⚠ **Short-lived: [sharedRealmTtlSec], two sweeps.** A reclaim or a reopen stops the minting, and the last record
     * must stop authorising an erasure soon after, not after the 72 h a personal record lives. And it carries a separate
     * [AccountClosureScope.SHARED_REALM_NOTICE] record for the members, because `standing` is unauthenticated: a member
     * holding the actionable record could post it after the owner came back.
     */
    private fun mintSharedRealm(closure: SharedRealmClosure, nowMs: Long): MintedClosure {
        val base = baseClaims(closure.realmId, closure.closedAt, nowMs).let {
            it.copy(expiresAtSec = it.issuedAtSec + sharedRealmTtlSec)
        }
        val notice = encodeAccountClosureToken(base.copy(scope = AccountClosureScope.SHARED_REALM_NOTICE)) {
            issuerKeypair.sign(it)
        }
        val claims = base.copy(
            scope = AccountClosureScope.SHARED_REALM,
            masterProof = closure.proof,
            notice = notice,
        )
        return MintedClosure(
            ownerId = closure.realmId,
            token = encodeAccountClosureToken(claims) { issuerKeypair.sign(it) },
            sharedRealm = true,
        )
    }

    /** Two sweep intervals, so a record outlives one late sweep but not the owner's return by much. */
    internal val sharedRealmTtlSec: Long get() = 2 * config.accountClosureSweepMinutes * 60 + IAT_BACKDATE_SEC

    private fun baseClaims(ownerId: String, closedAtMs: Long, nowMs: Long): AccountClosureClaims {
        val issuedAtSec = nowMs / 1000 - IAT_BACKDATE_SEC
        return AccountClosureClaims(
            ownerId = ownerId,
            closedAtSec = closedAtMs / 1000,
            issuedAtSec = issuedAtSec,
            expiresAtSec = issuedAtSec + config.tokenTtlHours * SECONDS_PER_HOUR,
            keyId = config.signingKeyId,
        )
    }

    internal companion object {
        private const val SECONDS_PER_HOUR = 3_600L

        /**
         * How far ahead of the relay this box's clock may run before its records stop verifying.
         * ⚠ Must stay far below the TTL (hours), or a backdated record would be born expired.
         */
        const val IAT_BACKDATE_SEC = 30L

        /** §7.4 (decision 12.13): how long after the closure a contested erasure waits for the realm's devices to use it. */
        const val CONTESTED_HOLD_MS = 30L * 24 * 3_600_000
    }
}
