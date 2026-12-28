package org.tenshu.sync.relay.routing

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import org.tenshu.sync.relay.auth.DeviceRegistry
import org.tenshu.sync.relay.mailbox.MembershipRegistry

/** The `error` of a write refused because it came from a member device of a shared realm. */
internal const val MEMBER_WRITE_REFUSED = "member_write_refused"

/**
 * Refuses a write into a shared realm from one of its **member** devices (threat model T-GR-10).
 * Returns true after having responded, so the caller returns.
 *
 * ⚠⚠ **An entitlement cannot answer this.** A member's device authenticates to the relay *as the realm*,
 * and commerce takes an account's `ownerId` from the client, so a member can sign up naming the realm
 * and hold a token that passes the owner check. The question is which device is writing, so this runs
 * **before** the entitlement gate and whatever credential the request carries.
 *
 * ⚠⚠ **`402`, never `403`.** An installed client's shared-realm drain stops its pass on a `402` or a
 * `401`, while a `403` is a per-block failure it retries for every queued block on every tick. An honest
 * member already gets `402` here, for holding no realm record.
 */
internal suspend fun refuseMemberWrite(
    call: ApplicationCall,
    ownerId: String,
    membership: MembershipRegistry,
): Boolean {
    val deviceId = call.authenticatedDeviceId ?: return false
    if (!membership.isMemberDevice(ownerId, deviceId)) return false
    respondMemberWriteRefused(call)
    return true
}

/**
 * Every refusal a realm write owes before its entitlement gate: a **member** device ([refuseMemberWrite]), and a
 * realm whose owner **stopped sharing** it, from any device ([refuseStoppedRealm]). One call, so no write route
 * can carry one guard and forget the other.
 */
internal suspend fun refuseRealmWrite(
    call: ApplicationCall,
    ownerId: String,
    membership: MembershipRegistry,
    realmEnds: org.tenshu.sync.relay.RealmEnds,
): Boolean = refuseMemberWrite(call, ownerId, membership) || refuseStoppedRealm(call, ownerId, realmEnds)

/** Why a write that passed its guards must not commit after all ([writerLostStanding]). */
internal enum class LostStanding { UNREGISTERED, MEMBER, STOPPED }

/**
 * [refuseRealmWrite] again, plus the registration itself, for **inside** the transaction that commits a write.
 *
 * ⚠⚠ The guards run before the body is read, and the sender decides how long that read takes. A member removed
 * meanwhile has no admission row left, so it no longer reads as a member: on `/push-tombstone` it would commit as an
 * **owner** device (T-GR-10). Its registration is gone too, and a revocation deletes that **first**, so asking for both
 * here leaves no order of the two in which a removed device still writes.
 *
 * [registered] is false only for a dev-mode `X-Dev-Owner` fixture, which never had a registration to lose.
 */
internal fun writerLostStanding(
    ownerId: String,
    deviceId: String?,
    registered: Boolean,
    devices: DeviceRegistry,
    membership: MembershipRegistry,
    realmEnds: org.tenshu.sync.relay.RealmEnds,
): LostStanding? = when {
    registered && (deviceId == null || devices.getPublicKey(ownerId, deviceId) == null) -> LostStanding.UNREGISTERED
    deviceId != null && membership.isMemberDevice(ownerId, deviceId) -> LostStanding.MEMBER
    realmEnds.isHolding(ownerId) -> LostStanding.STOPPED
    else -> null
}

/** Answers a [LostStanding] exactly as the guard that runs before the body would have. */
internal suspend fun respondLostStanding(call: ApplicationCall, lost: LostStanding) = when (lost) {
    LostStanding.UNREGISTERED -> call.respond(HttpStatusCode.Unauthorized, "Unknown device")
    LostStanding.MEMBER -> respondMemberWriteRefused(call)
    LostStanding.STOPPED -> respondRealmStopped(call)
}

/** The refusal itself, for a route that has to look at the request before deciding. */
internal suspend fun respondMemberWriteRefused(call: ApplicationCall) =
    call.respond(HttpStatusCode.PaymentRequired, mapOf("error" to MEMBER_WRITE_REFUSED))
