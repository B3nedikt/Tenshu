package org.tenshu.mail

import org.tenshu.core.Data
import org.tenshu.core.Operation
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.asTaskInteractor
import org.tenshu.core.core.findOperation
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.string
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

/**
 * Registers [address] with the edge's address registry: internet mail to it is sealed to the
 * user's current inbox key and queued in the user's one inbox
 * (`docs/proposals/mail-private-email-service.md` §3.10 *The inbox*, D13). Makes the inbox key
 * first, on the first call on any device ([MailInboxKey]).
 *
 * Answers one of [Outcome]. Refused with `BAD_FORMAT` for something that is not one address
 * ([MailOwnAddresses.normalize]), and `NOT_READY` on a host with no mail server configured.
 *
 * ⚠ Which addresses a user may have is the registry's to decide (§3.10 *The registry, bound to
 * accounts*): one per account, on its domain, by the local-part rules, never a reserved name, and
 * one given up before only for the account that had it, for 30 days. This operation only reports its
 * answer.
 */
suspend fun MailService.registerMailAddress(address: TString): TResult<Data?> =
    findOperation<RegisterMailAddress>(RegisterMailAddress.ID)
        .registerMailAddress(address)
        .asTaskInteractor<Data?>()
        .execute()

interface RegisterMailAddress : Operation {

    override val schema: OperationSchema get() = Schema

    fun registerMailAddress(address: TString): RequestObject

    companion object {
        const val ID = "${MailService.ID}/registerMailAddress"

        val Schema = operation(
            id = ID,
            receiver = MailService.Schema.toType(),
            params = {
                string(id = Params.ADDRESS)
            },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val ADDRESS = "$ID/address"
    }

    /** Wire-stable answers; the app writes the sentence. */
    object Outcome {
        /** The registry now names the current inbox key for the address. */
        const val REGISTERED = "registered"

        /**
         * Another account holds the address, or it was given up before: an address never goes to
         * another account, and back to its own only for 30 days. Nothing changed.
         */
        const val TAKEN = "taken"

        /**
         * This account already holds an address, and an account holds one. Nothing changed. Answered as
         * [limit] with the one it holds, so the user can register that one here, and then release it; bare, the
         * registry did not say which.
         */
        const val LIMIT = "limit"

        /** [LIMIT], naming the [held] address. [heldAddressOf] reads it back. */
        fun limit(held: String): String = "$LIMIT:$held"

        /** The address an answer made by [limit] names, or `null` for any other answer. */
        fun heldAddressOf(answer: String?): String? = answer?.takeIf { it.startsWith("$LIMIT:") }?.substringAfter(':')

        /** This account has registered as many new addresses as it may in a year. Nothing changed. */
        const val YEARLY_LIMIT = "yearly-limit"

        /** A reserved name, which nobody may claim. Nothing changed. */
        const val RESERVED = "reserved"

        /** Not an address the registry hands out: another domain, or against the local-part rules. */
        const val NOT_ALLOWED = "not-allowed"

        /** The mail server could not be reached. Try again later. */
        const val OFFLINE = "offline"

        /** The server refused this device's credential. */
        const val NOT_ENTITLED = "not-entitled"

        /** This device has no credential to present; a signed-in device of the user can register. */
        const val NOT_SIGNED_IN = "not-signed-in"
    }
}
