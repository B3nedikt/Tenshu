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
 * Takes [address] off the edge's address registry, so internet mail to it is no longer accepted
 * for the user (`docs/proposals/mail-private-email-service.md` §3.10 *The inbox*). The reverse of
 * [RegisterMailAddress]. Mail already queued in the inbox stays there and is drained as before.
 *
 * Answers one of [Outcome]. Refused with `BAD_FORMAT` for something that is not one address, and
 * `NOT_READY` on a host with no mail server configured.
 *
 * ⚠ The registry answers the same whether the address was the user's, another account's or
 * nobody's, so releasing cannot be used to learn who holds an address; only the holder's release
 * removes anything.
 */
suspend fun MailService.releaseMailAddress(address: TString): TResult<Data?> =
    findOperation<ReleaseMailAddress>(ReleaseMailAddress.ID)
        .releaseMailAddress(address)
        .asTaskInteractor<Data?>()
        .execute()

interface ReleaseMailAddress : Operation {

    override val schema: OperationSchema get() = Schema

    fun releaseMailAddress(address: TString): RequestObject

    companion object {
        const val ID = "${MailService.ID}/releaseMailAddress"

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
        /** The registry no longer names the user's inbox for the address, if it ever did. */
        const val RELEASED = "released"

        /** The mail server could not be reached. Try again later. */
        const val OFFLINE = "offline"

        /** The server refused this device's credential. */
        const val NOT_ENTITLED = "not-entitled"

        /** This device has no credential to present; a signed-in device of the user can release. */
        const val NOT_SIGNED_IN = "not-signed-in"
    }
}
