package org.tenshu.commerce.routing

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import org.tenshu.commerce.clientNetworkKey
import org.tenshu.commerce.EntitlementMinter
import org.tenshu.commerce.ProductCatalog
import org.tenshu.commerce.SessionTokens
import org.tenshu.commerce.RealmRelease
import org.tenshu.commerce.store.CommerceStore
import org.tenshu.commerce.store.PendingRealmRelease
import org.tenshu.sync.common.RealmDeletion
import org.tenshu.commerce.store.RealmAllowanceResult
import org.tenshu.core.common.entitlement.RealmAllowanceProof
import org.tenshu.core.common.entitlement.RealmMasterProof
import org.tenshu.core.common.entitlement.StorageTiers
import org.tenshu.core.common.security.BouncyCastleEd25519Backend
import org.tenshu.core.common.security.ownerIdForMasterPublicKey
import java.util.Base64
import kotlin.math.abs

/**
 * `POST /commerce/entitlement/realm`: the signed record that lets a shared realm's owner write into
 * it. The owner's account pays; shared bytes do not count against the plan, up to the hidden
 * [StorageTiers.sharedLimitBytes] (`commerce-billing-plane.md` §10).
 *
 * The record names **the realm** and nothing about the account, so the relay sees no link between the
 * two. ⚠⚠ Commerce does learn which realms an account owns (the widened A30, threat model §8.15).
 */
fun Route.configureRealmEntitlementRouting(
    minter: EntitlementMinter,
    store: CommerceStore,
    topTierQuotaBytes: Long,
    sessionTtlMs: Long,
    now: () -> Long = System::currentTimeMillis,
) {
    val ed25519 = BouncyCastleEd25519Backend()

    post("/commerce/entitlement/realm") {
        val request = runCatching { call.receive<RealmEntitlementRequest>() }.getOrNull()
        val masterPublicKey = request?.masterPublicKey?.let(::decodeBase64)
        val signature = request?.signature?.let(::decodeBase64)
        if (request == null || masterPublicKey == null || signature == null ||
            request.sessionToken.isBlank() || request.requestedBytes <= 0
        ) {
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to "bad_request"))
            return@post
        }

        val nowMs = now()
        val gate = when (val result = store.gateBySession(request.sessionToken, nowMs, sessionTtlMs)) {
            SessionGateResult.NoSession -> {
                call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "unauthorized"))
                return@post
            }
            SessionGateResult.NoEntitlement -> {
                call.respond(HttpStatusCode.Forbidden, mapOf("error" to "no_entitlement"))
                return@post
            }
            SessionGateResult.AccountClosed -> {
                call.respond(HttpStatusCode.Forbidden, mapOf("error" to "account_closed"))
                return@post
            }
            is SessionGateResult.Authorized -> result
        }

        // ⚠ One content-free code for every way the proof can fail.
        val proofHolds = abs(nowMs - request.issuedAtMs) <= RealmAllowanceProof.MAX_CLOCK_SKEW_MS &&
            ownerIdForMasterPublicKey(masterPublicKey) == request.realmId &&
            request.realmId != gate.ownerId &&
            runCatching {
                ed25519.verify(
                    masterPublicKey,
                    RealmAllowanceProof.message(
                        realmId = request.realmId,
                        sessionToken = request.sessionToken,
                        requestedBytes = request.requestedBytes,
                        issuedAtMs = request.issuedAtMs,
                    ),
                    signature,
                )
            }.getOrDefault(false)
        // ⚠⚠ Never a shared-folder record for a realm that is an account's own: the relay takes that record as the
        // evidence that lets a master-signed stop erase the realm, and a personal realm's master is whoever holds the
        // recovery phrase. A thief signing up a fresh account must not obtain one for the victim's personal realm.
        // ⚠⚠ But only for a realm commerce does not already know as a share (`shared-realm-lifecycle.md` §10.1): anyone
        // can sign up naming any `ownerId`, so once a share exists an account bound to its id is a stranger's binding,
        // and refusing on it would let anyone who learns a realm id freeze the share's renewals for good. The relay's
        // own personal-realm rule (an account witness) still guards a stop and a closure.
        if (!proofHolds || (!store.isKnownShare(request.realmId) && store.accountIdsForOwner(request.realmId).isNotEmpty())) {
            call.respond(HttpStatusCode.Forbidden, mapOf("error" to "invalid_realm_proof"))
            return@post
        }

        val accountId = store.getSession(SessionTokens.hash(request.sessionToken))?.accountId
        if (accountId == null) {
            call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "unauthorized"))
            return@post
        }
        val limitBytes = StorageTiers.sharedLimitBytes(
            ProductCatalog.credentialQuotaBytes(gate.productId, minter.topTierProductId, topTierQuotaBytes),
        )
        when (
            val reserved = store.reserveRealmAllowance(
                accountId = accountId,
                realmId = request.realmId,
                requestedBytes = request.requestedBytes,
                limitBytes = limitBytes,
                nowMs = nowMs,
                // §7.2: kept on the row, the session as its hash, so a closure can later erase this share on it.
                proof = RealmMasterProof(
                    masterPublicKey = masterPublicKey,
                    signature = signature,
                    sessionHash = RealmAllowanceProof.sessionHash(request.sessionToken),
                    requestedBytes = request.requestedBytes,
                    issuedAtMs = request.issuedAtMs,
                ),
            )
        ) {
            RealmAllowanceResult.HeldByAnotherAccount ->
                call.respond(HttpStatusCode.Conflict, mapOf("error" to "realm_held"))
            RealmAllowanceResult.LimitReached ->
                call.respond(HttpStatusCode.Conflict, mapOf("error" to "shared_limit_reached"))
            // §8.2: the share was stopped and erased. A renewal from an owner device that has not heard of it yet
            // must not reserve storage for it again.
            RealmAllowanceResult.Released ->
                call.respond(HttpStatusCode.Gone, mapOf("error" to "realm_released"))
            is RealmAllowanceResult.Granted -> {
                val signed = minter.mint(
                    ownerId = request.realmId,
                    productId = StorageTiers.sharedRealmAllowance(reserved.bytes),
                    nowMs = nowMs,
                )
                call.respond(
                    HttpStatusCode.OK,
                    MintedEntitlement(
                        ownerId = signed.ownerId,
                        publisherId = signed.publisherId,
                        productId = signed.productId,
                        validFrom = signed.validFrom,
                        validUntil = signed.validUntil,
                        publisherSignature = Base64.getEncoder().encodeToString(signed.signature),
                    ),
                )
            }
        }
    }
}

/**
 * `POST /commerce/entitlement/realm/release` (`shared-realm-lifecycle.md` §8.2): release a stopped share's allowance.
 *
 * ⚠ No session: the realm master's signature over the `RealmDeletion` is the authority, so a lapsed owner can release
 * too, and so can anyone holding the record (members receive it). That is harmless: nothing is freed until the relay
 * says the realm is **erased** ([RealmRelease]), and then nothing is left to protect.
 */
fun Route.configureRealmReleaseRouting(
    store: CommerceStore,
    realmRelease: RealmRelease,
    now: () -> Long,
    /**
     * Per caller network ([clientNetworkKey]: an IPv6 caller by its /64). ⚠ The route needs no session and every valid request makes one relay request, so without it anyone
     * could turn commerce into a request amplifier against the relay. An owner releases once per stop.
     */
    perIp: org.tenshu.commerce.RateLimiter = org.tenshu.commerce.RateLimiter(limit = 30, windowMs = 60L * 60 * 1000),
) {
    val ed25519 = BouncyCastleEd25519Backend()

    post("/commerce/entitlement/realm/release") {
        if (!perIp.tryAcquire(clientNetworkKey(call.clientIp()), now())) {
            call.respond(HttpStatusCode.TooManyRequests, mapOf("error" to "rate_limited"))
            return@post
        }
        val request = runCatching { call.receive<RealmReleaseRequest>() }.getOrNull()
        val masterPublicKey = request?.masterPublicKey?.let(::decodeBase64)
        val signature = request?.signature?.let(::decodeBase64)
        if (request == null || masterPublicKey == null || signature == null) {
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to "bad_request"))
            return@post
        }
        val deletion = RealmDeletion(request.realmId, request.deletedAt, signature)
        if (!deletion.isSignedBy(masterPublicKey, ed25519::verify, ::ownerIdForMasterPublicKey)) {
            call.respond(HttpStatusCode.Forbidden, mapOf("error" to "invalid_realm_proof"))
            return@post
        }
        if (store.isRealmReleased(request.realmId)) {
            call.respond(HttpStatusCode.OK, RealmReleaseResponse("released"))
            return@post
        }
        val pending = PendingRealmRelease(request.realmId, masterPublicKey, request.deletedAt, signature, now())
        // ⚠⚠ The relay is asked BEFORE anything is stored. This route needs no session, and any fresh keypair signs a
        // valid deletion of its own made-up realm: storing first would let anyone grow `realm_release` without bound.
        when (val outcome = realmRelease.advance(pending)) {
            RealmRelease.Outcome.Released -> call.respond(HttpStatusCode.OK, RealmReleaseResponse("released"))
            is RealmRelease.Outcome.Holding -> {
                // A stop the relay holds: keep it, so the sweep releases it once the relay erases. ⚠ Only if it is the
                // stop the relay holds: an older or another device's deletion would be refused later, and clears nothing.
                if (outcome.deletedAt == null || outcome.deletedAt == pending.deletedAt) store.markRealmReleasing(pending)
                call.respond(HttpStatusCode.Accepted, RealmReleaseResponse("holding", erasesAt = outcome.erasesAt))
            }
            RealmRelease.Outcome.Cancelled -> call.respond(HttpStatusCode.Conflict, mapOf("error" to "cancelled"))
            is RealmRelease.Outcome.Refused ->
                call.respond(HttpStatusCode.Forbidden, mapOf("error" to "not_releasable"))
            // ⚠⚠ Not a refusal (Codex): a rolled-back relay or a wrong `REALM_RELEASE_RELAY_URL` answers `404` too, and a
            // client takes `403` as final and drops the master key its release needs. Retryable, and still not stored:
            // the client asks again, and junk for a realm that does not exist leaves nothing behind.
            RealmRelease.Outcome.RealmUnknown ->
                call.respond(HttpStatusCode.BadGateway, mapOf("error" to "relay_unavailable"))
            // ⚠ Transient: kept, so the sweep asks again; a refusal it then gets drops it.
            RealmRelease.Outcome.RelayUnavailable -> {
                store.markRealmReleasing(pending)
                call.respond(HttpStatusCode.BadGateway, mapOf("error" to "relay_unavailable"))
            }
        }
    }
}

@Serializable
data class RealmReleaseRequest(
    val realmId: String,
    val masterPublicKey: String,
    val deletedAt: Long,
    val signature: String,
)

@Serializable
data class RealmReleaseResponse(val state: String, val erasesAt: Long? = null)

private fun decodeBase64(value: String): ByteArray? =
    runCatching { Base64.getDecoder().decode(value) }.getOrNull()

@Serializable
data class RealmEntitlementRequest(
    val sessionToken: String,
    val realmId: String,
    val masterPublicKey: String,
    val signature: String,
    val requestedBytes: Long,
    val issuedAtMs: Long,
)
