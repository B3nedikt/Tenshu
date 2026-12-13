package org.tenshu.mail

import org.tenshu.core.Data
import org.tenshu.core.Operation
import org.tenshu.core.TByteArray
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.asTaskInteractor
import org.tenshu.core.core.findOperation
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.boolean
import org.tenshu.core.schema.byteArray
import org.tenshu.core.schema.int
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.string
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

/**
 * Imports one internet message from a file the user chose (an `.eml`, or one message of an mbox
 * export), read, filed by what its exporter said of it: Gmail's Trash and Spam to Trash, its Sent
 * to Sent, its Drafts to Drafts as the user's unsent drafts, the rest to Archive
 * (`docs/proposals/mail-private-email-service.md` §3.9 *Importing mail*). Returns [ImportMailMessage.LEFT_OUT] for a message the exporter marked deleted, which is
 * not imported; else nothing.
 *
 * [ownAddresses] are the user's own addresses (`MailOwnAddresses.encode`): where the exporter said
 * nothing of a message, one sent from them is the user's, filed in Sent (§3.9 *The user's own
 * addresses*). ⚠ They change filing only, never what the message is trusted with.
 *
 * With [gmailLabels], the labels the user made in Gmail (`GmailUserLabels`) are put on the message,
 * each made first if it does not exist. ⚠ Only for an export Gmail wrote in English
 * (`GmailUserLabels.isEnglishExport`), which the caller tells from the file as a whole: one message
 * often carries nothing that shows the export's language.
 *
 * With [thunderbirdFlags], the message's flags in Thunderbird's index of the file it came from
 * (`ThunderbirdIndex`), it is read, starred or left out as Thunderbird showed it. ⚠ They replace
 * the message's own `X-Mozilla-Status`, which Thunderbird wrote once and the index keeps current.
 *
 * Importing the same bytes again changes nothing: the message's key is a hash of them. Refused
 * with `OUT_OF_RANGE` when the message is larger than `MailMime.MAX_BYTES` or has more
 * attachments, or larger ones, than a message may hold (`MailAttachment`).
 */
suspend fun MailService.importMailMessage(
    data: TByteArray,
    ownAddresses: TString? = null,
    gmailLabels: Boolean = false,
    thunderbirdFlags: Int? = null,
): TResult<Data?> =
    findOperation<ImportMailMessage>(ImportMailMessage.ID)
        .importMailMessage(data, ownAddresses, gmailLabels, thunderbirdFlags)
        .asTaskInteractor<Data?>()
        .execute()

interface ImportMailMessage : Operation {

    override val schema: OperationSchema get() = Schema

    fun importMailMessage(
        data: TByteArray,
        ownAddresses: TString? = null,
        gmailLabels: Boolean = false,
        thunderbirdFlags: Int? = null,
    ): RequestObject

    companion object {
        const val ID = "${MailService.ID}/importMailMessage"

        /** The answer for a message left out: one the exporting program had marked deleted. */
        const val LEFT_OUT = "LEFT_OUT"

        val Schema = operation(
            id = ID,
            receiver = MailService.Schema.toType(),
            params = {
                byteArray(id = Params.DATA)
                string(id = Params.OWN_ADDRESSES, isOptional = true)
                boolean(id = Params.GMAIL_LABELS, isOptional = true)
                int(id = Params.THUNDERBIRD_FLAGS, isOptional = true)
            },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val DATA = "$ID/data"
        const val OWN_ADDRESSES = "$ID/ownAddresses"
        const val GMAIL_LABELS = "$ID/gmailLabels"
        const val THUNDERBIRD_FLAGS = "$ID/thunderbirdFlags"
    }
}
