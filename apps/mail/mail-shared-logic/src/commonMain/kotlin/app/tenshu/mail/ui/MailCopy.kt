package app.tenshu.mail.ui

import app.tenshu.error.ErrorCopyKey
import app.tenshu.mail.data.MailSyncSummary
import org.tenshu.core.InvalidParameter
import org.tenshu.mail.MailSyncResult

/*
 * Which sentence a Mail screen shows, decided once for every shell (`mail-private-email-service.md`
 * §3.9 *The iOS app*). ⚠ The words are each shell's own: the Compose shell's string resources
 * (`MailText.kt`), the SwiftUI shell's `MailWords.swift`. Only the choice of sentence lives here, so
 * the two shells cannot disagree about which one a value earns.
 *
 * ⚠ `sentence`, never `copy`: these are exported to Swift, and an Objective-C selector that begins
 * with `copy` is in ARC's ownership-transferring family.
 */

/** The sentence a [MailProblem] earns. */
enum class MailProblemCopy {
    NO_RECIPIENT,
    RECIPIENTS_DO_NOT_FIT,
    ATTACHMENT_NOT_HERE,
    ATTACHMENT_UNAVAILABLE,
    DRAFT_NOT_HERE,
    DRAFT_FORMATTED,
    DRAFT_MISSING,
    READ_FILE,
    WRITE_FILE,

    /** Send refused: the message is not ready (an attachment still on its way). */
    NOT_READY,

    /** Attach refused: past the per-message limit. */
    ATTACH_TOO_LARGE,

    SAVE_DRAFT,
    SEND,
    MOVE,
    MARK,
    DELETE,
    ATTACH,
    REMOVE_ATTACHMENT,
    OPEN_ATTACHMENT,
    SYNC,
    LABEL,
    EDIT_LABEL,
}

/** Which sentence this problem earns. */
val MailProblem.sentence: MailProblemCopy
    get() = when (this) {
        MailProblem.NoRecipient -> MailProblemCopy.NO_RECIPIENT
        MailProblem.RecipientsDoNotFitSender -> MailProblemCopy.RECIPIENTS_DO_NOT_FIT
        MailProblem.AttachmentNotHereYet -> MailProblemCopy.ATTACHMENT_NOT_HERE
        MailProblem.AttachmentUnavailable -> MailProblemCopy.ATTACHMENT_UNAVAILABLE
        is MailProblem.DraftNotOpened -> when (why) {
            ComposeDone.BODY_NOT_HERE -> MailProblemCopy.DRAFT_NOT_HERE
            ComposeDone.FORMATTED -> MailProblemCopy.DRAFT_FORMATTED
            // The closes the user asked for are never a problem (`MailboxViewModel.composerClosed`).
            ComposeDone.MISSING, ComposeDone.SENT, ComposeDone.SAVED, ComposeDone.DISCARDED -> MailProblemCopy.DRAFT_MISSING
        }
        is MailProblem.FileFailed -> if (action == MailAction.ATTACH) MailProblemCopy.READ_FILE else MailProblemCopy.WRITE_FILE
        is MailProblem.Failed -> when {
            // The two refusals a user can do something about get their own sentence.
            action == MailAction.SEND && reason == InvalidParameter.Reasons.NOT_READY -> MailProblemCopy.NOT_READY
            action == MailAction.ATTACH && reason == InvalidParameter.Reasons.OUT_OF_RANGE -> MailProblemCopy.ATTACH_TOO_LARGE
            else -> when (action) {
                MailAction.SAVE_DRAFT -> MailProblemCopy.SAVE_DRAFT
                MailAction.SEND -> MailProblemCopy.SEND
                MailAction.MOVE -> MailProblemCopy.MOVE
                MailAction.MARK -> MailProblemCopy.MARK
                MailAction.DELETE -> MailProblemCopy.DELETE
                MailAction.ATTACH -> MailProblemCopy.ATTACH
                MailAction.REMOVE_ATTACHMENT -> MailProblemCopy.REMOVE_ATTACHMENT
                MailAction.OPEN_ATTACHMENT -> MailProblemCopy.OPEN_ATTACHMENT
                MailAction.SYNC -> MailProblemCopy.SYNC
                MailAction.LABEL -> MailProblemCopy.LABEL
                MailAction.EDIT_LABEL -> MailProblemCopy.EDIT_LABEL
            }
        }
    }

/**
 * The error-catalogue entry the sentence goes on with, or `null`. A typed error that is not a
 * refused parameter says why in the catalogue's words; a refused parameter's entry is the generic
 * sentence, which adds nothing, and so is [ErrorCopyKey.UNEXPECTED].
 */
val MailProblem.because: ErrorCopyKey?
    get() = (this as? MailProblem.Failed)?.takeIf { sentence != MailProblemCopy.NOT_READY && sentence != MailProblemCopy.ATTACH_TOO_LARGE }
        ?.errorKey?.takeIf { reason == null && it != ErrorCopyKey.UNEXPECTED }

/** The sentence a [MailSyncSummary] earns. [MailSyncSummary.held] is said after it, whatever it is. */
enum class MailSyncCopy { LOCKED, NOT_CONFIGURED, OFFLINE, BUSY, NOT_ENTITLED, SOME_FAILED, NOT_SIGNED_IN, WAITING, DONE }

val MailSyncSummary.sentence: MailSyncCopy
    get() {
        val outcomes = setOf(sendOutcome, collectOutcome)
        return when {
            // ⚠ The outcome a user can act on first: a locked Control explains everything after it.
            MailSyncResult.Outcome.LOCKED in outcomes -> MailSyncCopy.LOCKED
            MailSyncResult.Outcome.NOT_CONFIGURED in outcomes -> MailSyncCopy.NOT_CONFIGURED
            MailSyncResult.Outcome.OFFLINE in outcomes -> MailSyncCopy.OFFLINE
            MailSyncResult.Outcome.BUSY in outcomes -> MailSyncCopy.BUSY
            MailSyncResult.Outcome.NOT_ENTITLED in outcomes -> MailSyncCopy.NOT_ENTITLED
            // ⚠ Before NOT_SIGNED_IN: a copy given up in this run is final, and a device with no
            // credential still gives up a copy to a contact that is gone.
            failed > 0 -> MailSyncCopy.SOME_FAILED
            // Not NOT_ENTITLED's sentence: nothing is wrong with the plan, and what was sent here
            // still goes out through a device that has a credential.
            MailSyncResult.Outcome.NOT_SIGNED_IN in outcomes -> MailSyncCopy.NOT_SIGNED_IN
            // A message can stay owed with nothing wrong: its attachment is on another device, which
            // uploads it on its next exchange. "0 delivered" alone would read as a failed send.
            pending > 0 -> MailSyncCopy.WAITING
            else -> MailSyncCopy.DONE
        }
    }

/** Whether the held-mail sentence follows: only after a sentence about the exchange itself. */
val MailSyncSummary.saysHeld: Boolean
    get() = held > 0 && sentence !in setOf(MailSyncCopy.LOCKED, MailSyncCopy.NOT_CONFIGURED, MailSyncCopy.OFFLINE, MailSyncCopy.BUSY)
