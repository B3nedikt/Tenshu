package app.tenshu.mail.ui

import androidx.compose.runtime.Composable
import app.tenshu.error.ErrorCopyKey
import app.tenshu.mail.data.MailSyncSummary
import app.tenshu.mail.model.MailLabelInfo
import app.tenshu.mail.model.MailPerson
import app.tenshu.mail.shared.resources.*
import app.tenshu.ui.error.label
import kotlin.time.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.stringResource
import org.tenshu.core.InvalidParameter
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailSyncResult

/* Every sentence Mail shows that depends on a value. ⚠ The words live in the string resources. */

/**
 * A folder's name: a system folder's from the resources, a user folder's from [userFolders], and a
 * folder this version does not know by its own name.
 */
@Composable
fun folderLabel(folder: String, userFolders: List<MailLabelInfo> = emptyList()): String = when (folder) {
    MailFolder.INBOX -> stringResource(Res.string.mail_folder_inbox)
    MailFolder.DRAFTS -> stringResource(Res.string.mail_folder_drafts)
    MailFolder.SENT -> stringResource(Res.string.mail_folder_sent)
    MailFolder.ARCHIVE -> stringResource(Res.string.mail_folder_archive)
    MailFolder.TRASH -> stringResource(Res.string.mail_folder_trash)
    MailLabel.STARRED -> stringResource(Res.string.mail_folder_starred)
    else -> userFolders.firstOrNull { it.labelId == folder }?.name ?: folder
}

/** The name to show for a party: the contact's, else what the message said, else a short key. */
@Composable
fun MailPerson.label(): String = when {
    name.isNotBlank() -> name
    fingerprint.isNotEmpty() -> stringResource(Res.string.mail_unnamed_contact, fingerprint.take(8))
    else -> address
}

/** [people]'s names, joined, without repeats: `""` for none. */
@Composable
fun peopleNames(people: List<MailPerson>): String = people.map { it.label() }.distinct().joinToString(", ")

@Composable
fun MailProblem.text(): String = when (this) {
    MailProblem.NoRecipient -> stringResource(Res.string.mail_problem_no_recipient)
    MailProblem.AttachmentNotHereYet -> stringResource(Res.string.mail_problem_attachment_not_here)
    MailProblem.AttachmentUnavailable -> stringResource(Res.string.mail_problem_attachment_unavailable)
    is MailProblem.DraftNotOpened -> stringResource(
        when (why) {
            ComposeDone.BODY_NOT_HERE -> Res.string.mail_problem_draft_not_here
            ComposeDone.FORMATTED -> Res.string.mail_problem_draft_formatted
            // The closes the user asked for are never a problem (`MailboxViewModel.composerClosed`).
            ComposeDone.MISSING, ComposeDone.SENT, ComposeDone.SAVED, ComposeDone.DISCARDED -> Res.string.mail_problem_draft_missing
        }
    )
    is MailProblem.FileFailed -> stringResource(
        if (action == MailAction.ATTACH) Res.string.mail_problem_read_file else Res.string.mail_problem_write_file
    )
    is MailProblem.Failed -> when {
        // The two refusals a user can do something about get their own sentence.
        action == MailAction.SEND && reason == InvalidParameter.Reasons.NOT_READY -> stringResource(Res.string.mail_problem_not_ready)
        action == MailAction.ATTACH && reason == InvalidParameter.Reasons.OUT_OF_RANGE ->
            stringResource(Res.string.mail_problem_attach_too_large, MAX_ATTACHMENT_MB)
        else -> {
            val what = stringResource(
                when (action) {
                    MailAction.SAVE_DRAFT -> Res.string.mail_problem_save_draft
                    MailAction.SEND -> Res.string.mail_problem_send
                    MailAction.MOVE -> Res.string.mail_problem_move
                    MailAction.MARK -> Res.string.mail_problem_mark
                    MailAction.DELETE -> Res.string.mail_problem_delete
                    MailAction.ATTACH -> Res.string.mail_problem_attach
                    MailAction.REMOVE_ATTACHMENT -> Res.string.mail_problem_remove_attachment
                    MailAction.OPEN_ATTACHMENT -> Res.string.mail_problem_open_attachment
                    MailAction.SYNC -> Res.string.mail_problem_sync
                    MailAction.LABEL -> Res.string.mail_problem_label
                    MailAction.EDIT_LABEL -> Res.string.mail_problem_edit_label
                }
            )
            // A typed error that is not a refused parameter says why in the catalogue's words. A
            // refused parameter's catalogue entry is the generic sentence, which adds nothing.
            val why = errorKey?.takeIf { reason == null && it != ErrorCopyKey.UNEXPECTED }?.label()
            if (why == null) what else "$what $why"
        }
    }
}

/** One line about an import the user asked for. */
@Composable
fun app.tenshu.mail.data.MailImportSummary.text(): String {
    val done = stringResource(Res.string.mail_import_done, imported)
    val left = tooLarge + failed
    val notImported = if (left == 0) "" else " " + stringResource(Res.string.mail_import_some_left, left)
    val leftDeleted = if (deleted == 0) "" else " " + stringResource(Res.string.mail_import_deleted, deleted)
    return done + notImported + leftDeleted
}

/** One line about an exchange the user asked for. */
@Composable
fun MailSyncSummary.text(): String {
    val outcomes = setOf(sendOutcome, collectOutcome)
    // ⚠ The outcome a user can act on first: a locked Control explains everything after it.
    return when {
        MailSyncResult.Outcome.LOCKED in outcomes -> stringResource(Res.string.mail_sync_locked)
        MailSyncResult.Outcome.NOT_CONFIGURED in outcomes -> stringResource(Res.string.mail_sync_not_configured)
        MailSyncResult.Outcome.OFFLINE in outcomes -> stringResource(Res.string.mail_sync_offline)
        MailSyncResult.Outcome.BUSY in outcomes -> stringResource(Res.string.mail_sync_busy)
        MailSyncResult.Outcome.NOT_ENTITLED in outcomes -> stringResource(Res.string.mail_sync_not_entitled)
        // ⚠ Before NOT_SIGNED_IN: a copy given up in this run is final, and a device with no
        // credential still gives up a copy to a contact that is gone.
        failed > 0 -> stringResource(Res.string.mail_sync_some_failed, failed)
        // Not NOT_ENTITLED's sentence: nothing is wrong with the plan, and what was sent here still
        // goes out through a device that has a credential.
        MailSyncResult.Outcome.NOT_SIGNED_IN in outcomes -> stringResource(Res.string.mail_sync_not_signed_in)
        // A message can stay owed with nothing wrong: its attachment is on another device, which
        // uploads it on its next exchange. "0 delivered" alone would read as a failed send.
        pending > 0 -> stringResource(Res.string.mail_sync_waiting, received, delivered, pending)
        else -> stringResource(Res.string.mail_sync_done, received, delivered)
    }
}

/** The time for a message from today, the date for an older one. Numeric, so it needs no translation. */
fun mailTimeLabel(epochMs: Long, nowEpochMs: Long, zone: TimeZone = TimeZone.currentSystemDefault()): String {
    if (epochMs <= 0L) return ""
    val at = Instant.fromEpochMilliseconds(epochMs).toLocalDateTime(zone)
    val today = Instant.fromEpochMilliseconds(nowEpochMs).toLocalDateTime(zone).date
    fun two(value: Int) = value.toString().padStart(2, '0')
    return if (at.date == today) "${two(at.hour)}:${two(at.minute)}" else at.date.toString()
}

/** The attachment limit in whole megabytes, for the sentence that names it. */
internal val MAX_ATTACHMENT_MB: Int = (MailAttachment.MAX_BYTES_PER_MESSAGE / (1024 * 1024)).toInt()

/**
 * `2 MB`, `12 kB`, `300 B`. Whole numbers of an SI unit symbol on purpose: neither a decimal
 * separator nor a unit name is in it, so it reads the same in every language.
 */
fun mailSizeLabel(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> "${(bytes + 512 * 1024) / (1024 * 1024)} MB"
    bytes >= 1024 -> "${(bytes + 512) / 1024} kB"
    else -> "$bytes B"
}
