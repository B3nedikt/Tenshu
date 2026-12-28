package app.tenshu.mail.ui

import app.tenshu.error.ErrorCopyKey
import app.tenshu.mail.model.MailResult

/**
 * Why a Mail screen could not do what was asked, as a value. ⚠ The words are the renderer's
 * (`docs/agent.md`, *Errors*): never an error's own message.
 */
sealed interface MailProblem {

    /** An operation failed. [reason] is the service's code for a refused parameter, if it was one. */
    data class Failed(val action: MailAction, val errorKey: ErrorCopyKey? = null, val reason: String? = null) : MailProblem

    /** Send was pressed on a message addressed to nobody. */
    data object NoRecipient : MailProblem

    /** A contact on mail from an account, or an address on Tenshu mail (§3.11 *Sending from an account*). */
    data object RecipientsDoNotFitSender : MailProblem

    /** This device does not have an attachment's bytes yet; the next exchange fetches them. */
    data object AttachmentNotHereYet : MailProblem

    /** A file could not be read to attach it, or an attachment could not be written where the user chose. */
    data class FileFailed(val action: MailAction) : MailProblem

    /** The attachment's transit copy is gone and this device never fetched it. */
    data object AttachmentUnavailable : MailProblem

    /** A draft the composer did not open, or closed on: why, as [ComposeDone] says. */
    data class DraftNotOpened(val why: ComposeDone) : MailProblem

    companion object {
        fun of(action: MailAction, failure: MailResult.Failure): Failed = Failed(action, failure.key, failure.reason)
    }
}

/** What was being done when a [MailProblem.Failed] happened. */
enum class MailAction { SAVE_DRAFT, SEND, MOVE, MARK, DELETE, ATTACH, REMOVE_ATTACHMENT, OPEN_ATTACHMENT, SYNC, LABEL, EDIT_LABEL }
