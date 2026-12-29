package org.tenshu.sync.relay.routing

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import java.util.Base64
import kotlinx.serialization.Serializable
import org.tenshu.sync.common.RealmDeletion
import org.tenshu.sync.common.RealmDeletionCancel
import org.tenshu.sync.common.ShareRecordEvidence
import org.tenshu.sync.relay.RealmEnds

/** The `error` of a write refused because the owner stopped sharing the realm (§6.2). */
internal const val REALM_STOPPED = "realm_stopped"

/**
 * *Stop sharing* (`shared-realm-lifecycle.md` §6.2):
 *
 *  - `POST /sync/realm/delete`        — the master-signed deletion. *Unauthenticated — the signature is the authority.*
 *  - `POST /sync/realm/delete/cancel` — undo it within the hold.     *Unauthenticated — the signature is the authority.*
 *
 * ⚠⚠ No JWT and no entitlement, so a lapsed owner can always end exposure, and the route is idempotent so
 * commerce can re-post a deletion to learn whether the realm is erased yet (`202` holding, `200` erased,
 * `409` cancelled) before it releases the allowance (§8.2). See [RealmEnds] for the brakes.
 */
fun Route.configureRealmEndRouting(realmEnds: RealmEnds) {
    post("/sync/realm/delete") {
        val body = runCatching { call.receive<RealmDeleteRequest>() }.getOrNull()
            ?: return@post call.respond(HttpStatusCode.BadRequest, RealmEndError("bad_request"))
        val deletion = decodeOrNull(body.signature)?.let { RealmDeletion(body.realmId, body.deletedAt, it) }
            ?: return@post call.respond(HttpStatusCode.BadRequest, RealmEndError("bad_request"))
        val shareRecord = body.shareRecord?.let { dto ->
            val signature = decodeOrNull(dto.sig)
                ?: return@post call.respond(HttpStatusCode.BadRequest, RealmEndError("bad_request"))
            ShareRecordEvidence(dto.ownerId, dto.publisherId, dto.productId, dto.validFrom, dto.validUntil, signature)
        }
        when (val outcome = realmEnds.stop(deletion, shareRecord)) {
            RealmEnds.StopOutcome.NotFound -> call.respond(HttpStatusCode.NotFound, RealmEndError("realm_not_found"))
            RealmEnds.StopOutcome.BadSignature -> call.respond(HttpStatusCode.Unauthorized, RealmEndError("invalid_signature"))
            RealmEnds.StopOutcome.NotAShare -> call.respond(HttpStatusCode.Forbidden, RealmEndError("not_a_share"))
            RealmEnds.StopOutcome.PersonalRealm -> call.respond(HttpStatusCode.Forbidden, RealmEndError("personal_realm"))
            is RealmEnds.StopOutcome.Stale ->
                call.respond(HttpStatusCode.Conflict, RealmEndError("stale_stop", floor = outcome.floor))
            is RealmEnds.StopOutcome.Cancelled ->
                call.respond(HttpStatusCode.Conflict, RealmEndError("cancelled", cancelledThrough = outcome.cancelledThrough))
            is RealmEnds.StopOutcome.Holding -> call.respond(
                HttpStatusCode.Accepted,
                RealmStopResponse("holding", outcome.record.deletedAt, outcome.record.erasesAt),
            )
            is RealmEnds.StopOutcome.Erased -> call.respond(
                HttpStatusCode.OK,
                RealmStopResponse("erased", outcome.record.deletedAt, outcome.record.erasesAt),
            )
        }
    }

    post("/sync/realm/delete/cancel") {
        val body = runCatching { call.receive<RealmDeleteCancelRequest>() }.getOrNull()
            ?: return@post call.respond(HttpStatusCode.BadRequest, RealmEndError("bad_request"))
        val signature = decodeOrNull(body.signature)
            ?: return@post call.respond(HttpStatusCode.BadRequest, RealmEndError("bad_request"))
        when (realmEnds.cancel(RealmDeletionCancel(body.realmId, body.deletedAt, signature))) {
            // ⚠⚠ `cancelledNow` names the one request that lifted the hold: only its device restores the share.
            RealmEnds.CancelOutcome.CANCELLED ->
                call.respond(HttpStatusCode.OK, RealmStopResponse("cancelled", body.deletedAt, cancelledNow = true))
            RealmEnds.CancelOutcome.ALREADY_CANCELLED ->
                call.respond(HttpStatusCode.OK, RealmStopResponse("cancelled", body.deletedAt, cancelledNow = false))
            RealmEnds.CancelOutcome.ERASED -> call.respond(HttpStatusCode.Gone, RealmEndError("erased"))
            RealmEnds.CancelOutcome.NO_STOP -> call.respond(HttpStatusCode.NotFound, RealmEndError("no_stop"))
            RealmEnds.CancelOutcome.DIFFERENT_STOP -> call.respond(HttpStatusCode.Conflict, RealmEndError("different_stop"))
            RealmEnds.CancelOutcome.BAD_SIGNATURE -> call.respond(HttpStatusCode.Unauthorized, RealmEndError("invalid_signature"))
        }
    }
}

/**
 * Refuses a write into a realm its owner stopped sharing, from **any** device, the owner's included. Returns
 * true after having responded.
 *
 * ⚠⚠ **`402`**, like [refuseMemberWrite] and for the same reason: an installed client's drain stops its pass
 * on a `402`, while a `403` is a per-block failure retried for every queued block on every tick.
 */
internal suspend fun refuseStoppedRealm(call: ApplicationCall, ownerId: String, realmEnds: RealmEnds): Boolean {
    if (!realmEnds.isHolding(ownerId)) return false
    respondRealmStopped(call)
    return true
}

internal suspend fun respondRealmStopped(call: ApplicationCall) =
    call.respond(HttpStatusCode.PaymentRequired, mapOf("error" to REALM_STOPPED))

private fun decodeOrNull(value: String): ByteArray? = runCatching { Base64.getDecoder().decode(value) }.getOrNull()

/** Body of `POST /sync/realm/delete`; byte fields are base64. */
@Serializable
internal data class RealmDeleteRequest(
    val realmId: String,
    val deletedAt: Long,
    val signature: String,
    val shareRecord: ShareRecordDto? = null,
)

/** The realm's commerce-signed shared-folder record, as share evidence; [sig] is base64. */
@Serializable
internal data class ShareRecordDto(
    val ownerId: String,
    val publisherId: String,
    val productId: String,
    val validFrom: Long,
    val validUntil: Long,
    val sig: String,
)

/** Body of `POST /sync/realm/delete/cancel`. */
@Serializable
internal data class RealmDeleteCancelRequest(val realmId: String, val deletedAt: Long, val signature: String)

@Serializable
internal data class RealmStopResponse(
    val state: String,
    val deletedAt: Long,
    val erasesAt: Long? = null,
    /** Cancel only: whether this request lifted the hold (`true`) or an earlier one had (`false`). */
    val cancelledNow: Boolean? = null,
)

@Serializable
internal data class RealmEndError(val error: String, val cancelledThrough: Long? = null, val floor: Long? = null)
