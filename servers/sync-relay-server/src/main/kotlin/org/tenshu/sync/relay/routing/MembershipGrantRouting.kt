package org.tenshu.sync.relay.routing

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import java.util.Base64
import org.tenshu.core.common.security.Ed25519Backend
import org.tenshu.core.common.security.ownerIdForMasterPublicKey
import org.tenshu.sync.common.MembershipAdmission
import org.tenshu.sync.common.MembershipCapability
import org.tenshu.sync.common.MembershipChainVerifier
import org.tenshu.sync.common.MembershipRevocation
import org.tenshu.sync.common.MemberDeviceBinding
import org.tenshu.sync.relay.RelayConfig
import org.tenshu.sync.relay.auth.DeviceRegistry
import org.tenshu.sync.relay.auth.DeviceRevocation
import org.tenshu.sync.relay.auth.JwtAuthenticator
import org.tenshu.sync.relay.auth.RelayEntitlementVerifier
import org.tenshu.sync.relay.mailbox.MAX_REVOCATIONS_UNDER_HALF_THE_FLOOR
import org.tenshu.sync.relay.mailbox.MAX_REVOCATIONS_PER_REALM
import org.tenshu.sync.relay.mailbox.GrantRegistry
import org.tenshu.sync.relay.mailbox.MembershipRegistry
import org.tenshu.sync.relay.mailbox.RealmRegistry

/**
 * Shared-realm membership grant relay surface
 * (`docs/proposals/shared-realm-membership-grant.md` §4, GR-2) — three endpoints
 * across two route groups:
 *
 *  - `POST /sync/grant/{address}`         — grantor drops a sealed grant.     *JWT-required*
 *  - `GET  /sync/grant/{address}`         — grantee picks up + deletes it.    *Anonymous — address is the capability*
 *  - `POST /sync/realm-member/admit`      — admit a member device by chain.   *Unauthenticated — the capability chain gates it*
 *  - `POST /sync/realm-member/revoke`     — revoke a member authority.        *Unauthenticated — the master signature gates it*
 *  - `POST /sync/realm-member/standing`   — why a member is refused.          *Unauthenticated — the signatures are the credential*
 *
 * *Stop sharing* (SL-6) reaches here twice: `/admit` refuses a stopped share's capabilities ([RealmEnds.refusesCapability]),
 * and `/standing` serves its master-signed stop record ([RealmEnds.visibleTo]).
 *
 * Grant issuance is authenticated so the mailbox is bounded per grantor
 * ([RelayConfig.maxOpenGrantsPerOwner]); pickup carries no JWT so the grantee
 * stays protocol-anonymous — the **address-as-bearer** is an HKDF of the
 * handshake secret (D3, Q-c), and the blob is sealed to the grantee's A13, so a
 * leaked address yields denial, never disclosure.
 *
 * Admission mirrors `POST /sync/admit-device`: no JWT, the master-signed Q30
 * capability chain ([MembershipChainVerifier]) is the capability. Revocation
 * mirrors it the other way — the realm-master signature over the revocation is
 * the authorisation. House Rule #1: the relay stores routing metadata, public
 * keys, sealed blobs, and master-signed tokens only — never a realm key.
 */
fun Route.configureMembershipGrantRouting(
    config: RelayConfig,
    jwtAuthenticator: JwtAuthenticator,
    grantStore: GrantRegistry,
    membershipStore: MembershipRegistry,
    /** Stopped shares (§6.2), whose writes are refused ([refuseRealmWrite]). No default: an empty one is no guard. */
    realmEnds: org.tenshu.sync.relay.RealmEnds,
    realmStore: RealmRegistry,
    knownDevices: DeviceRegistry,
    /** F11: member-device removal also forgets the device's tip and cursor in this realm. */
    deviceRevocation: DeviceRevocation,
    ed25519: Ed25519Backend,
    nowEpochMillis: () -> Long = { System.currentTimeMillis() },
    entitlementVerifier: RelayEntitlementVerifier? = null,
    /** SL-7 (§7.2): shared-realm closure records the relay would act on, served by `standing`. */
    closureNotices: org.tenshu.sync.relay.SharedRealmClosureNotices = org.tenshu.sync.relay.SharedRealmClosureNotices(),
    diskFloor: org.tenshu.sync.relay.storage.DiskFloor? = null,
) {
    route("/sync/grant/{address}") {
        post {
            val ownerId = requireOwnerId(call, config, jwtAuthenticator) ?: return@post
            // ⚠ Only a drop made AS the realm. A member's acceptance goes out under its personal JWT.
            if (refuseRealmWrite(call, ownerId, membershipStore, realmEnds)) return@post
            // §8 Phase 2 write-gating: a grant drop requires a live, owner-bound entitlement when
            // enforcement is on (opt-in; a no-op otherwise). The anonymous pickup GET and the
            // capability-chain-gated admit/revoke endpoints stay ungated (§9 Q5).
            if (!requireEntitlement(call, ownerId, entitlementVerifier, config.entitlementEnforce)) {
                return@post
            }
            val address = call.parameters["address"]
            if (!isValidGrantAddress(address)) {
                call.respond(HttpStatusCode.BadRequest, "Invalid grant address")
                return@post
            }
            val body = try {
                call.receive<PostGrantRequest>()
            } catch (e: Exception) {
                call.respond(HttpStatusCode.BadRequest, "Malformed JSON body")
                return@post
            }
            val sealed = try {
                decodeGrantCapped(body.sealedGrant)
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, "Invalid base64 payload")
                return@post
            }
            if (sealed == null) {
                call.respond(HttpStatusCode.PayloadTooLarge, "sealed grant exceeds $MAX_GRANT_BLOB_BYTES bytes")
                return@post
            }
            if (refuseNewRowUnderDiskFloor(call, diskFloor)) return@post
            val now = nowEpochMillis()
            when (
                grantStore.put(
                    address = address!!,
                    ownerId = ownerId,
                    sealedGrant = sealed,
                    expiresAtMs = now + GRANT_TTL_MS,
                    nowMs = now,
                    maxOpenPerOwner = config.maxOpenGrantsPerOwner,
                )
            ) {
                GrantRegistry.PutResult.STORED -> call.respond(HttpStatusCode.NoContent)
                GrantRegistry.PutResult.CAP_EXCEEDED ->
                    call.respond(HttpStatusCode.TooManyRequests, "open-grant cap reached")
            }
        }

        get {
            // Anonymous: knowledge of the address is the capability; the grant is
            // sealed to the grantee's A13, so the relay relays bytes it cannot read.
            val address = call.parameters["address"]
            if (!isValidGrantAddress(address)) {
                call.respond(HttpStatusCode.BadRequest, "Invalid grant address")
                return@get
            }
            when (val pickup = grantStore.pickup(address!!, nowEpochMillis())) {
                is GrantRegistry.Pickup.Found ->
                    call.respond(HttpStatusCode.OK, GetGrantResponse(sealedGrant = b64encode(pickup.sealedGrant)))

                GrantRegistry.Pickup.Empty ->
                    call.respond(HttpStatusCode.NotFound, "No grant available")
            }
        }
    }

    route("/sync/realm-member") {
        // Admit a member's device to a shared realm by verifying the Q30 capability
        // chain against the realm's stored master key + revocation list (D1/D6). No
        // JWT — the chain is the capability, the `/admit-device` posture.
        post("/admit") {
            val body = try {
                call.receive<AdmitMemberRequest>()
            } catch (e: Exception) {
                call.respond(HttpStatusCode.BadRequest, "Malformed JSON body")
                return@post
            }
            val capability = try {
                MembershipCapability(
                    realmId = body.realmId,
                    memberAuthorityPublicKey = decodeB64(body.capability.memberAuthorityPublicKey),
                    epoch = body.capability.epoch,
                    issuedAt = body.capability.issuedAt,
                    signature = decodeB64(body.capability.signature),
                )
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, "Invalid base64 in capability")
                return@post
            }
            val binding = try {
                MemberDeviceBinding(
                    realmId = body.realmId,
                    deviceId = body.deviceBinding.deviceId,
                    perRealmDevicePublicKey = decodeB64(body.deviceBinding.perRealmDevicePublicKey),
                    boundAt = body.deviceBinding.boundAt,
                    signature = decodeB64(body.deviceBinding.signature),
                )
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, "Invalid base64 in deviceBinding")
                return@post
            }

            // B1: the per-realm device key and the authority key are Ed25519 keys; the bound id is
            // printable — before anything is verified or registered.
            if (!RegistrationInputRules.isEd25519PublicKey(binding.perRealmDevicePublicKey) ||
                !RegistrationInputRules.isEd25519PublicKey(capability.memberAuthorityPublicKey)
            ) {
                return@post call.respond(HttpStatusCode.BadRequest, RegistrationInputRules.KEY_REFUSAL)
            }
            if (!RegistrationInputRules.isWellFormedDeviceId(binding.deviceId)) {
                return@post call.respond(HttpStatusCode.BadRequest, RegistrationInputRules.DEVICE_ID_REFUSAL)
            }
            // Workstream B: the realm-local id is the per-realm key's (a fresh key, a fresh unlinkable id).
            if (!RegistrationInputRules.isKeyDerivedDeviceId(binding.deviceId, binding.perRealmDevicePublicKey)) {
                return@post call.respond(HttpStatusCode.BadRequest, RegistrationInputRules.DEVICE_ID_NOT_KEY_DERIVED_REFUSAL)
            }

            val realm = realmStore.get(body.realmId) ?: run {
                call.respond(HttpStatusCode.NotFound, "Realm not found")
                return@post
            }
            // §6.2: a stopped share admits no member during its hold, and after a cancel no capability issued at
            // or before the cancelled deletion, so previous members stay out until they are invited again.
            // ⚠ The same `403` a revoked authority gets, which an installed app already handles.
            if (realmEnds.refusesCapability(body.realmId, capability.issuedAt)) {
                call.respond(HttpStatusCode.Forbidden, "Membership has been revoked")
                return@post
            }

            fun verdict() = MembershipChainVerifier.verifyAdmission(
                masterPublicKey = realm.masterPublicKey,
                capability = capability,
                binding = binding,
                revocations = listOfNotNull(
                    membershipStore.revocationOf(body.realmId, capability.memberAuthorityPublicKey),
                ).map {
                    MembershipRevocation(
                        realmId = it.realmId,
                        memberAuthorityPublicKey = it.memberAuthorityPublicKey,
                        epoch = it.epoch,
                        revokedAt = it.revokedAt,
                        signature = it.signature,
                    )
                },
                verify = ed25519::verify,
            )

            when (verdict()) {
                MembershipAdmission.Admit -> {
                    // ⚠⚠ A binding may not claim an id already registered in this realm unless this
                    // same authority admitted it (a re-admit). Device public keys are not secret, so
                    // otherwise a member could bind an OWNER device's id under its own authority: the
                    // T-GR-08 guard would then treat that owner device as a member (ignoring its
                    // revocations), and the owner's `/revoke` of the member would purge it.
                    val alreadyRegistered = knownDevices.getPublicKey(body.realmId, binding.deviceId) != null
                    if (!alreadyRegistered &&
                        refuseMemberDeviceFlood(call, body.realmId, capability.memberAuthorityPublicKey, knownDevices, membershipStore, diskFloor)
                    ) {
                        return@post
                    }
                    if (alreadyRegistered &&
                        binding.deviceId !in
                        membershipStore.admittedDevices(body.realmId, capability.memberAuthorityPublicKey)
                    ) {
                        call.respond(HttpStatusCode.Conflict, "Device is already registered in this realm")
                        return@post
                    }
                    // ⚠⚠ Serialised against a stop of this realm, from recording the capability through the last hold
                    // check (Codex, `RealmEnds.admitting`): either the stop's floor counts this capability, or the check
                    // below sees the stop's hold. Nothing in here suspends.
                    val admitted = realmEnds.admitting(body.realmId) {
                        membershipStore.recordAdmission(body.realmId, capability.memberAuthorityPublicKey, binding.deviceId)
                        membershipStore.recordAdmittedCapability(body.realmId, capability.memberAuthorityPublicKey, capability.issuedAt)
                        // §5b R3: the admission stamp. ⚠⚠ The MEMBER writes it, so a future value is clamped
                        // (`admissionStamp`) — else a member device could make itself unremovable.
                        knownDevices.register(
                            body.realmId,
                            binding.deviceId,
                            binding.perRealmDevicePublicKey,
                            admittedAt = admissionStamp(body.admittedAtHlc, nowEpochMillis()),
                        )
                        // ⚠⚠ Asked again now the device is registered. A `/revoke` running alongside could
                        // have snapshotted this admission before the key landed, then cleared the row: the
                        // device would stay registered and read as an OWNER device, past every member guard.
                        // `/revoke` appends before it snapshots, so one of the two always sees the other.
                        // ⚠⚠ Every device of this authority is purged before its rows go: `/revoke` may not have
                        // snapshotted yet, and would then find no row for a device that is still registered.
                        if (verdict() == MembershipAdmission.RejectRevoked) {
                            (membershipStore.admittedDevices(body.realmId, capability.memberAuthorityPublicKey) + binding.deviceId)
                                .forEach { deviceRevocation.revokeMemberDevice(body.realmId, it) }
                            membershipStore.clearAdmissions(body.realmId, capability.memberAuthorityPublicKey)
                            return@admitting false
                        }
                        // ⚠⚠ And the stop, for the same reason (Codex): a `/realm/delete` landing between the check above
                        // and the registration purged the devices it could see, not this one. A stop records its hold
                        // before it purges, so either it sees this device or this check sees the hold. The admission
                        // row stays, as a stop keeps every admission row, so `standing` still answers this member.
                        if (realmEnds.refusesCapability(body.realmId, capability.issuedAt)) {
                            deviceRevocation.revokeMemberDevice(body.realmId, binding.deviceId)
                            return@admitting false
                        }
                        true
                    }
                    if (!admitted) {
                        call.respond(HttpStatusCode.Forbidden, "Membership has been revoked")
                        return@post
                    }
                    call.respond(HttpStatusCode.OK, "OK")
                }

                MembershipAdmission.RejectBadCapability,
                MembershipAdmission.RejectBadBinding ->
                    call.respond(HttpStatusCode.Unauthorized, "Invalid membership capability chain")

                MembershipAdmission.RejectRevoked ->
                    call.respond(HttpStatusCode.Forbidden, "Membership has been revoked")
            }
        }

        // Revoke a member authority: append a master-signed revocation and purge that
        // authority's already-admitted device registrations (D6 immediacy). No JWT —
        // the realm-master signature over the revocation is the authorisation.
        post("/revoke") {
            val body = try {
                call.receive<RevokeMemberRequest>()
            } catch (e: Exception) {
                call.respond(HttpStatusCode.BadRequest, "Malformed JSON body")
                return@post
            }
            val memberAuthorityPublicKey = try {
                decodeB64(body.memberAuthorityPublicKey)
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, "Invalid base64 in memberAuthorityPublicKey")
                return@post
            }
            if (!RegistrationInputRules.isEd25519PublicKey(memberAuthorityPublicKey)) {
                call.respond(HttpStatusCode.BadRequest, "memberAuthorityPublicKey: ${RegistrationInputRules.KEY_REFUSAL}")
                return@post
            }
            val signature = try {
                decodeB64(body.signature)
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, "Invalid base64 in signature")
                return@post
            }

            val realm = realmStore.get(body.realmId) ?: run {
                call.respond(HttpStatusCode.NotFound, "Realm not found")
                return@post
            }

            val revocation = MembershipRevocation(
                realmId = body.realmId,
                memberAuthorityPublicKey = memberAuthorityPublicKey,
                epoch = body.epoch,
                revokedAt = body.revokedAt,
                signature = signature,
            )
            if (!ed25519.verify(realm.masterPublicKey, revocation.signedMessage(), signature)) {
                call.respond(HttpStatusCode.Unauthorized, "Invalid revocation signature")
                return@post
            }

            val fullDisk = diskFloor?.hasRoomForNewRows() == false
            val recorded = membershipStore.appendRevocation(
                MembershipRegistry.RevocationRecord(
                    realmId = body.realmId,
                    memberAuthorityPublicKey = memberAuthorityPublicKey,
                    epoch = body.epoch,
                    revokedAt = body.revokedAt,
                    signature = signature,
                ),
                maxOnRecord = if (fullDisk) MAX_REVOCATIONS_UNDER_HALF_THE_FLOOR else MAX_REVOCATIONS_PER_REALM,
            )
            if (!recorded) {
                if (fullDisk) respondUnderDiskFloor(call) else respondTooManyRevocations(call)
                return@post
            }
            // Immediacy (D6 step a): purge the per-realm device registrations bound by
            // this authority, then forget the now-stale associations.
            membershipStore.admittedDevices(body.realmId, memberAuthorityPublicKey).forEach { deviceId ->
                deviceRevocation.revokeMemberDevice(body.realmId, deviceId)
            }
            membershipStore.clearAdmissions(body.realmId, memberAuthorityPublicKey)
            call.respond(HttpStatusCode.NoContent)
        }

        // What a member's app asks after a `401` (`shared-realm-lifecycle.md` §5.1). It returns only a revocation of
        // the authority asked about, which a member can already read in the realm's records.
        // ⚠ The relay vouches for nothing here: the device checks the signature against the realm's own key.
        post("/standing") {
            val body = try {
                call.receive<MemberStandingRequest>()
            } catch (e: Exception) {
                call.respond(HttpStatusCode.BadRequest, "Malformed JSON body")
                return@post
            }
            val authority = try {
                body.memberAuthorityPublicKey?.let(::decodeB64)
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, "Invalid base64 in memberAuthorityPublicKey")
                return@post
            }
            val namedMaster = try {
                body.masterPublicKey?.let(::decodeB64)
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, "Invalid base64 in masterPublicKey")
                return@post
            }
            if (authority == null && namedMaster == null) {
                call.respond(HttpStatusCode.BadRequest, "memberAuthorityPublicKey or masterPublicKey is required")
                return@post
            }
            val realm = realmStore.get(body.realmId)
            val revocation = if (realm == null || authority == null) null else {
                membershipStore.revocationOf(body.realmId, authority)
            }
            // SL-6: the owner's stop record, to a caller that named the realm's master key or one of its member
            // authorities (`RealmEnds.visibleTo`). The record outlives the erasure, but the member history does not: past
            // the erasure only a caller naming the master key gets it. A member that cannot keeps its copy (R6 holds).
            val stop = realmEnds.visibleTo(body.realmId, authority, namedMaster)
            // SL-7 (§7.2): the owner's account closed, and the relay holds a commerce-signed closure record whose master
            // proof it verified. The device checks it against the A29 key. ⚠⚠ To the master key or a CURRENT member only,
            // never a revoked authority (decided in the share lifecycle's final review, finding 10): a removed member's
            // access already ended, so the notice gives it nothing to act on, and would tell someone the owner removed
            // when the owner's account closed. A stop record still goes to a revoked authority: its app ends on it.
            // ⚠ A removed member's app names the master key too (it read it from a row the owner signed), so a revoked
            // authority named beside it refuses the notice as well. A modified app that names the master key alone still
            // learns it: the master public key is no secret from anyone who was ever a member.
            val closure = closureNotices.current(body.realmId)?.takeIf {
                realm != null && revocation == null && (
                    realmEnds.namesTheRealm(body.realmId, null, namedMaster) ||
                        realmEnds.namesTheRealm(body.realmId, authority, null)
                    )
            }
            // ⚠ Past an erasure no member history is left, so only a caller naming the master key learns the realm is
            // gone. Unsigned and advisory: a member's app offers to remove its copy, and never removes it on this.
            val realmErased = namedMaster != null && ownerIdForMasterPublicKey(namedMaster) == body.realmId &&
                realmStore.isErased(body.realmId)
            // ⚠⚠ The realm's key only alongside a record the caller may see: otherwise the route would tell anyone
            // holding a realm id whether that realm exists.
            val masterPublicKey = when {
                revocation != null -> realm?.masterPublicKey
                stop != null -> stop.masterPublicKey
                closure != null -> realm?.masterPublicKey
                else -> null
            }
            call.respond(
                HttpStatusCode.OK,
                MemberStandingResponse(
                    masterPublicKey = masterPublicKey?.let(::b64encode),
                    revocation = revocation?.let {
                        MemberStandingRevocation(
                            memberAuthorityPublicKey = b64encode(it.memberAuthorityPublicKey),
                            epoch = it.epoch,
                            revokedAt = it.revokedAt,
                            signature = b64encode(it.signature),
                        )
                    },
                    realmDeletion = stop?.let { MemberStandingDeletion(it.deletedAt, b64encode(it.signature)) },
                    erasesAt = stop?.erasesAt,
                    cancelledThrough = realmEnds.cancelledThroughFor(body.realmId, namedMaster),
                    erased = stop?.state == org.tenshu.sync.relay.mailbox.RealmEndRegistry.State.ERASED,
                    accountClosure = closure?.token,
                    closureErasesAt = closure?.let { it.claims.closedAtSec * 1_000 + config.accountClosureGraceMs },
                    realmErased = realmErased,
                ),
            )
        }
    }
}

/** 16 bytes hex-encoded — the canonical grant-address wire form (`deriveGrantAddress`). */
private fun isValidGrantAddress(address: String?): Boolean =
    address != null && address.length == 32 && address.all { it in '0'..'9' || it in 'a'..'f' }

/** Decode a base64 sealed grant, or null when it exceeds [MAX_GRANT_BLOB_BYTES]. */
private fun decodeGrantCapped(encoded: String): ByteArray? {
    if (encoded.length > (MAX_GRANT_BLOB_BYTES * 4 / 3) + 4) return null
    val decoded = Base64.getDecoder().decode(encoded)
    return decoded.takeIf { it.size <= MAX_GRANT_BLOB_BYTES }
}

private fun decodeB64(encoded: String): ByteArray = Base64.getDecoder().decode(encoded)

private fun b64encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

/**
 * §4: the sealed grant carries `wrappedKr + capability + label + fingerprint`,
 * larger than an invite blob — an 8 KiB cap leaves generous headroom.
 */
internal const val MAX_GRANT_BLOB_BYTES: Int = 8 * 1024

/** D4: an unaccepted grant expires after 30 days. Server-fixed; the grantor sets no expiry. */
internal const val GRANT_TTL_MS: Long = 30L * 24L * 60L * 60L * 1_000L

/** Body of `POST /sync/grant/{address}`; `sealedGrant` is base64. */
@kotlinx.serialization.Serializable
internal data class PostGrantRequest(val sealedGrant: String)

/** Reply to `GET /sync/grant/{address}`. */
@kotlinx.serialization.Serializable
internal data class GetGrantResponse(val sealedGrant: String)

/** The Q30 capability fields (base64 byte fields) inside an admit request. */
@kotlinx.serialization.Serializable
internal data class AdmitCapabilityDto(
    val memberAuthorityPublicKey: String,
    val epoch: Long,
    val issuedAt: Long,
    val signature: String,
)

/** The device-binding fields (base64 byte fields) inside an admit request. */
@kotlinx.serialization.Serializable
internal data class AdmitDeviceBindingDto(
    val deviceId: String,
    val perRealmDevicePublicKey: String,
    val boundAt: Long,
    val signature: String,
)

/** Body of `POST /sync/realm-member/admit`. */
@kotlinx.serialization.Serializable
internal data class AdmitMemberRequest(
    val realmId: String,
    val capability: AdmitCapabilityDto,
    val deviceBinding: AdmitDeviceBindingDto,
    /** §5b R3: `HlcStamp.encode()` of the admission; optional. */
    val admittedAtHlc: String? = null,
)

/** Body of `POST /sync/realm-member/revoke`; key + signature are base64. */
@kotlinx.serialization.Serializable
internal data class RevokeMemberRequest(
    val realmId: String,
    val memberAuthorityPublicKey: String,
    val epoch: Long,
    val revokedAt: Long,
    val signature: String,
)

/** Body of `POST /sync/realm-member/standing`; the key is base64. */
@kotlinx.serialization.Serializable
internal data class MemberStandingRequest(
    val realmId: String,
    val memberAuthorityPublicKey: String? = null,
    /** SL-6: an owner device, or a member that knows it, names the realm's master key instead (or as well). */
    val masterPublicKey: String? = null,
)

/** A stored `RealmDeletion`, as signed by the realm master; the signature is base64. */
@kotlinx.serialization.Serializable
internal data class MemberStandingDeletion(
    val deletedAt: Long,
    val signature: String,
)

/** A stored revocation, as signed by the realm master; byte fields are base64. */
@kotlinx.serialization.Serializable
internal data class MemberStandingRevocation(
    val memberAuthorityPublicKey: String,
    val epoch: Long,
    val revokedAt: Long,
    val signature: String,
)

/** Reply to `POST /sync/realm-member/standing`. Everything in it is checked by the device. */
@kotlinx.serialization.Serializable
internal data class MemberStandingResponse(
    val masterPublicKey: String? = null,
    val revocation: MemberStandingRevocation? = null,
    /** SL-6: the owner's *Stop sharing* record, while it stands (never once cancelled). */
    val realmDeletion: MemberStandingDeletion? = null,
    /** When the hold ends, by the relay's clock. Advisory. */
    val erasesAt: Long? = null,
    /** The newest cancelled stop, only to a caller that named the master key. Advisory. */
    val cancelledThrough: Long? = null,
    /** Only ever true together with [realmDeletion]: a stopped share whose hold ran out. */
    val erased: Boolean = false,
    /**
     * SL-7: the commerce-signed closure record of the account that paid for this shared realm (a compact JWT), while
     * it is valid. The device verifies it against the A29 key; it means the folder stops being available.
     */
    val accountClosure: String? = null,
    /** When the relay erases the realm on [accountClosure] (its closure time plus the relay's grace). Advisory. */
    val closureErasesAt: Long? = null,
    /**
     * SL-7: the relay holds nothing for this realm any more (`erased_realm`), served only to a caller that named the
     * master key. ⚠⚠ Unsigned: a device offers to remove its copy on it and never removes it by itself.
     */
    val realmErased: Boolean = false,
)
