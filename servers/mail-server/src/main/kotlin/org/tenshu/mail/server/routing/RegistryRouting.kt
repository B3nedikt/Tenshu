package org.tenshu.mail.server.routing

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import java.util.Base64
import org.tenshu.core.common.security.createDefaultSyncCryptoManager
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.mail.common.MailAddressRules
import org.tenshu.mail.common.NO_SUCH_ADDRESS
import org.tenshu.mail.common.canonicalMailAddress
import org.tenshu.mail.common.isUsableInboxKey
import org.tenshu.mail.server.ClientRateLimiter
import org.tenshu.mail.server.ClosureAuth
import org.tenshu.mail.server.EdgeAuth
import org.tenshu.mail.server.SenderAuth
import org.tenshu.mail.server.inbox.AddressRegistry
import org.tenshu.mail.server.inbox.isValidInboxId
import org.tenshu.mail.server.inbox.isValidInboxKeyId

/**
 * The address registry (`docs/proposals/mail-private-email-service.md` §3.10 *The inbox* and *The
 * registry, bound to accounts*):
 *
 *  - `POST /registry`         : a device claims an address for its inbox key.   *Entitlement token*
 *  - `POST /registry/release` : a device gives one of its addresses up.          *Entitlement token*
 *  - `POST /registry/closure` : commerce says an account closed.                 *Mail-scoped closure record*
 *  - `POST /registry/lookup`  : the edge reads where an address's mail goes.    *Edge credential*
 *
 * Every address is canonicalised first (`canonicalMailAddress`), so `ana.b+news@` is `anab@`
 * everywhere. A claim answers:
 *  - 204, registered (or the holder pointing its address at a new key);
 *  - 400 `address_not_allowed`: not on [claimableDomain], or against the local-part rules
 *    ([MailAddressRules.claimRefusal]); the app checks the same rules before it asks;
 *  - 422 `address_reserved`: a reserved name;
 *  - 409 `address_taken`: another account holds it, or ⚠⚠ it was released or closed: an address
 *    is never handed to another account, and the answer says nothing more specific. The account that
 *    gave it up may register it again for 30 days ([AddressRegistry.RECLAIM_WINDOW_MS]);
 *  - 409 `address_limit`: this account already holds another address (one per account, D20), which the answer names in
 *    `address`: a device of a new realm has no other way to learn it, and can neither move nor release what it cannot
 *    name;
 *  - 409 `address_yearly_limit`: this account registered its number of new addresses this year;
 *  - 429 `too_many_claims`: [CLAIMS_PER_ACCOUNT_PER_DAY] claims at once, then one more every 48 minutes, whatever the
 *    answers were, so one account cannot ask for name after name to learn which exist.
 *
 * ⚠ With `heldOnly` the request is no claim: it points an address the account holds at a new key, and answers
 * `address_taken` for every other, one the account could take back included. A key rotation sends it, so a device that
 * has not synced another's release cannot undo it.
 *
 * ⚠ The token must be one asked for with `MailAccountKey.TOKEN_PURPOSE` ([SenderAuth.requireAccount]); any other names
 * no account here: 403.
 *
 * ⚠ The address is always in the body, never the path: a route template is logged, a body never.
 * ⚠ Lookup is the edge's alone, so nobody else can ask which addresses exist or turn an address
 * into its inbox id, which is the capability that reads the inbox.
 * ⚠ Release and closure answer 204 whoever holds the address, or nobody: only the holder's
 * release removes it, and the answer says nothing about which it was.
 */
fun Route.configureRegistryRouting(
    senderAuth: SenderAuth,
    edgeAuth: EdgeAuth,
    closureAuth: ClosureAuth,
    registry: AddressRegistry,
    claimableDomain: String,
    reservedNames: Set<String> = emptySet(),
    /** Spent per account key by each claim the rules let through; `null` is no budget. */
    claimBudget: ClientRateLimiter? = null,
    nowEpochMillis: () -> Long = { System.currentTimeMillis() },
    crypto: SyncCryptoManager = createDefaultSyncCryptoManager(),
) {
    post("/registry") {
        val accountKey = senderAuth.requireAccount(call) ?: return@post
        val body = try {
            call.receive<RegisterAddressRequest>()
        } catch (e: Exception) {
            call.respond(HttpStatusCode.BadRequest, "Malformed JSON body")
            return@post
        }
        val address = canonicalMailAddress(body.address)
        val publicKey = runCatching { Base64.getDecoder().decode(body.publicKey) }.getOrNull()
        if (address == null || !isValidInboxId(body.inboxId) || !isValidInboxKeyId(body.keyId) ||
            // ⚠⚠ A key nothing can be sealed to would hold up mail for everyone a message names beside this address.
            publicKey == null || !isUsableInboxKey(crypto, publicKey)
        ) {
            call.respond(HttpStatusCode.BadRequest, "Invalid registration")
            return@post
        }
        // The rules gate a new claim. The holder pointing its address at a new key is not one, even
        // after the reserved list grew or the domain changed: key rotation must still reach it.
        val holds = registry.holds(address, accountKey)
        val claims = !holds && !body.heldOnly
        val refusal = if (!claims) null else MailAddressRules.claimRefusal(body.address, claimableDomain, reservedNames)
        when (refusal) {
            null -> Unit
            MailAddressRules.Refusal.RESERVED -> {
                call.respond(HttpStatusCode.UnprocessableEntity, mapOf("error" to ADDRESS_RESERVED))
                return@post
            }
            else -> {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to ADDRESS_NOT_ALLOWED))
                return@post
            }
        }
        val limited = if (!claims) null else claimBudget?.tryAcquire(accountKey) as? ClientRateLimiter.Decision.Limited
        if (limited != null) {
            call.response.header(HttpHeaders.RetryAfter, limited.retryAfterSeconds.toString())
            call.respond(HttpStatusCode.TooManyRequests, mapOf("error" to TOO_MANY_CLAIMS))
            return@post
        }
        val entry = AddressRegistry.Entry(body.inboxId, body.keyId, publicKey)
        when (val result = registry.register(address, accountKey, entry, nowEpochMillis(), body.heldOnly)) {
            AddressRegistry.RegisterResult.Registered -> call.respond(HttpStatusCode.NoContent)
            AddressRegistry.RegisterResult.Taken -> call.respond(HttpStatusCode.Conflict, mapOf("error" to ADDRESS_TAKEN))
            is AddressRegistry.RegisterResult.Limit -> call.respond(HttpStatusCode.Conflict, mapOf("error" to ADDRESS_LIMIT, "address" to result.held))
            AddressRegistry.RegisterResult.YearlyLimit -> call.respond(HttpStatusCode.Conflict, mapOf("error" to ADDRESS_YEARLY_LIMIT))
        }
    }

    post("/registry/release") {
        val accountKey = senderAuth.requireAccount(call) ?: return@post
        val body = try {
            call.receive<ReleaseAddressRequest>()
        } catch (e: Exception) {
            call.respond(HttpStatusCode.BadRequest, "Malformed JSON body")
            return@post
        }
        val address = canonicalMailAddress(body.address) ?: run {
            call.respond(HttpStatusCode.BadRequest, "Invalid address")
            return@post
        }
        registry.release(address, accountKey, nowEpochMillis())
        call.respond(HttpStatusCode.NoContent)
    }

    // The record commerce re-posts every sweep while the account stays closed: idempotent.
    post("/registry/closure") {
        val token = call.receiveText()
        if (token.length > MAX_CLOSURE_RECORD_CHARS) {
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to "closure_record_too_large"))
            return@post
        }
        when (val result = closureAuth.read(token)) {
            ClosureAuth.Result.Invalid -> call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "closure_record_invalid"))
            ClosureAuth.Result.NotAnAccount -> call.respond(HttpStatusCode.UnprocessableEntity, mapOf("error" to "closure_record_names_no_account"))
            is ClosureAuth.Result.Closed -> {
                registry.closeAccount(result.accountKey, nowEpochMillis())
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }

    post("/registry/lookup") {
        if (!edgeAuth.requireEdge(call)) return@post
        val body = try {
            call.receive<LookupAddressRequest>()
        } catch (e: Exception) {
            call.respond(HttpStatusCode.BadRequest, "Malformed JSON body")
            return@post
        }
        val address = canonicalMailAddress(body.address) ?: run {
            call.respond(HttpStatusCode.BadRequest, "Invalid address")
            return@post
        }
        val entry = registry.lookup(address) ?: run {
            call.respond(HttpStatusCode.NotFound, NO_SUCH_ADDRESS)
            return@post
        }
        call.respond(
            HttpStatusCode.OK,
            LookupAddressResponse(inboxId = entry.inboxId, keyId = entry.keyId, publicKey = Base64.getEncoder().encodeToString(entry.publicKey)),
        )
    }
}

/** The `error` codes of a refused claim; `RestMailInboxClient` reads them, [TOO_MANY_CLAIMS] excepted. */
internal const val ADDRESS_TAKEN = "address_taken"
internal const val ADDRESS_LIMIT = "address_limit"
internal const val ADDRESS_YEARLY_LIMIT = "address_yearly_limit"
internal const val ADDRESS_RESERVED = "address_reserved"
internal const val ADDRESS_NOT_ALLOWED = "address_not_allowed"
internal const val TOO_MANY_CLAIMS = "too_many_claims"

/** Names one account may try at once, and then again spread over a day: plenty to find a free one, far too few to list what others hold. */
internal const val CLAIMS_PER_ACCOUNT_PER_DAY: Int = 30

/** A closure record is a few hundred characters; anything far past that is not one. */
private const val MAX_CLOSURE_RECORD_CHARS = 16 * 1024

@kotlinx.serialization.Serializable
internal data class RegisterAddressRequest(
    val address: String,
    val inboxId: String,
    val keyId: String,
    val publicKey: String,
    /** Only point an address the account holds at this key; claim nothing. */
    val heldOnly: Boolean = false,
)

@kotlinx.serialization.Serializable
internal data class ReleaseAddressRequest(val address: String)

@kotlinx.serialization.Serializable
internal data class LookupAddressRequest(val address: String)

@kotlinx.serialization.Serializable
internal data class LookupAddressResponse(val inboxId: String, val keyId: String, val publicKey: String)
