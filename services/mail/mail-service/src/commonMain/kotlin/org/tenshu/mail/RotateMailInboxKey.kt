package org.tenshu.mail

import org.tenshu.core.Data
import org.tenshu.core.Operation
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.asTaskInteractor
import org.tenshu.core.core.findOperation
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.list
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

/**
 * Rotates the user's inbox key (`docs/proposals/mail-private-email-service.md` §3.10 *Rotating the
 * inbox key*; threat model A51): makes a new current [MailInboxKey], with a new random key id and a
 * new random inbox id, and registers each of [addresses] with the address registry under it.
 *
 * [addresses] are the addresses the user receives at, as the app lists them (its `REALM`
 * preference `mail.addresses.receiving`): the proxy keeps no list of its own (§3.10 for why). At
 * most [MAX_ADDRESSES]; empty is allowed, and then only the key changes, for the next registration.
 *
 * Answers one of [Outcome]. Refused with `BAD_FORMAT` for an entry that is not one address and
 * `OUT_OF_RANGE` for too many, before anything changes, and `NOT_READY` on a host with no mail
 * server configured.
 *
 * ⚠⚠ The old keys stay, and their inboxes are still drained: mail the edge sealed to the old key
 * before the registry named the new one still arrives. Nothing is ever retired (§3.10).
 * ⚠ A call that stops on a registry failure leaves the new key current and some addresses still on
 * the old one. Calling again with the same addresses completes it: this device does not make
 * another key while its rotation is unfinished, it registers what is left under the one it made.
 */
suspend fun MailService.rotateMailInboxKey(addresses: List<String>): TResult<Data?> =
    findOperation<RotateMailInboxKey>(RotateMailInboxKey.ID)
        .rotateMailInboxKey(addresses)
        .asTaskInteractor<Data?>()
        .execute()

interface RotateMailInboxKey : Operation {

    override val schema: OperationSchema get() = Schema

    fun rotateMailInboxKey(addresses: List<String>): RequestObject

    companion object {
        const val ID = "${MailService.ID}/rotateMailInboxKey"

        /**
         * The most addresses one call registers again, one registry request each: as many as the
         * app's lists hold ([MailOwnAddresses.MAX]), so a whole list always fits in one call.
         */
        const val MAX_ADDRESSES: Int = MailOwnAddresses.MAX

        val Schema = operation(
            id = ID,
            receiver = MailService.Schema.toType(),
            params = {
                list(id = Params.ADDRESSES, of = TString.Schema)
            },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val ADDRESSES = "$ID/addresses"
    }

    /** Wire-stable answers; the app writes the sentence. */
    object Outcome {
        /** A new key is current, and the registry names it for every address given. */
        const val ROTATED = "rotated"

        /**
         * As [ROTATED], except that this account does not hold at least one of the addresses (another
         * account does, or it was given up), which was left as it is: a rotation claims nothing and
         * takes nothing back. The rotation is complete.
         */
        const val SOME_TAKEN = "some-taken"

        /**
         * The mail server could not be reached. The new key is current and some addresses may still
         * name the old one, whose inbox is still drained. Try again with the same addresses.
         */
        const val OFFLINE = "offline"

        /** The server refused this device's credential. As [OFFLINE], otherwise. */
        const val NOT_ENTITLED = "not-entitled"

        /** This device has no credential to present. As [OFFLINE], otherwise. */
        const val NOT_SIGNED_IN = "not-signed-in"
    }
}
