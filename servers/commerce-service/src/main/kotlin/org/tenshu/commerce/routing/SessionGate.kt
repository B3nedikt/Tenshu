package org.tenshu.commerce.routing

import org.tenshu.commerce.SessionTokens
import org.tenshu.commerce.store.AccountStatus
import org.tenshu.commerce.store.CommerceStore
import org.tenshu.commerce.store.Session

/**
 * The mint authority for `/mint` + `/token` (`commerce-accounts-and-sessions.md` §4.3): a request
 * is authorised iff it carries a **valid commerce session** whose account holds a **current
 * entitlement** with a **live owner**. Replaces the Phase-1 email whitelist as the request gate.
 */
sealed interface SessionGateResult {
    /** Mint for [ownerId] (the account's live owner) at [productId] (its current entitlement). */
    data class Authorized(val ownerId: String, val productId: String, val accountId: String) : SessionGateResult

    /** No/expired session → 401. */
    data object NoSession : SessionGateResult

    /** Valid session but no current entitlement / no live owner → 403. */
    data object NoEntitlement : SessionGateResult

    /**
     * Valid session on a **closed** account → 403.
     *
     * ⚠⚠ Without this the two halves of retention P3 contradicted each other: the closure sweep
     * tells the relay to delete this owner's content, while `/mint` and `/token` kept issuing
     * credentials for it — for the ~10-year window the Free ledger row carries
     * (`FREE_ENTITLEMENT_WINDOW_MS`), because `currentEntitlement` filters on validity and nothing
     * looked at [AccountStatus] at all.
     */
    data object AccountClosed : SessionGateResult
}

/**
 * Decides for [sessionToken], and renews the session it lets through: a device asks here for its plan
 * every few days, so a sign-in in use never runs out before its absolute lifetime (T-CB-20). Nothing
 * else renews it, because installed apps call no refresh of their own.
 */
fun CommerceStore.gateBySession(sessionToken: String, nowMs: Long, sessionTtlMs: Long): SessionGateResult {
    if (sessionToken.isBlank()) return SessionGateResult.NoSession
    val session = getSession(SessionTokens.hash(sessionToken))
        ?: return SessionGateResult.NoSession
    if (!session.isValid(nowMs)) {
        deleteSession(session.tokenHash)
        return SessionGateResult.NoSession
    }
    // Closure is checked BEFORE the entitlement: a closed account may well still hold a
    // long-window ledger row, and that row is exactly what used to keep it minting.
    if (findAccountById(session.accountId)?.status == AccountStatus.Closed) {
        return SessionGateResult.AccountClosed
    }
    val entitlement = currentEntitlement(session.accountId, nowMs)
        ?: return SessionGateResult.NoEntitlement
    val ownerId = liveOwner(session.accountId)
        ?: return SessionGateResult.NoEntitlement
    if (!renewOnUse(session, nowMs, sessionTtlMs)) return SessionGateResult.NoSession
    return SessionGateResult.Authorized(ownerId = ownerId, productId = entitlement.productId, accountId = session.accountId)
}

/** A full TTL from now, but never past the session's absolute lifetime ([Session.MAX_LIFETIME_MS]). */
internal fun Session.renewedExpiry(nowMs: Long, sessionTtlMs: Long): Long =
    minOf(nowMs + sessionTtlMs, createdAt + Session.MAX_LIFETIME_MS)

/**
 * Moves [session]'s expiry forward when there is at least a [RENEWAL_STEPS_PER_TTL]th of the TTL to
 * gain (a day at the default 30), so a busy device does not cost a write per request. Never backward:
 * a TTL lowered in the configuration shortens new sign-ins, not the ones already given out.
 *
 * False when the row to move is gone. ⚠⚠ That is a sign-out or an erasure that won the race, so the
 * caller must refuse the request and not issue a credential for it.
 */
private fun CommerceStore.renewOnUse(session: Session, nowMs: Long, sessionTtlMs: Long): Boolean {
    val expiresAt = session.renewedExpiry(nowMs, sessionTtlMs)
    if (expiresAt - session.expiresAt < maxOf(1, sessionTtlMs / RENEWAL_STEPS_PER_TTL)) return true
    return extendSession(session.tokenHash, expiresAt)
}

private const val RENEWAL_STEPS_PER_TTL = 30
