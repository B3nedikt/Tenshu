package app.tenshu.mail.ui

import androidx.compose.runtime.Composable
import app.tenshu.mail.data.MailSyncSummary
import app.tenshu.mail.model.MailLabelInfo
import app.tenshu.mail.model.MailPerson
import app.tenshu.mail.shared.resources.*
import app.tenshu.ui.error.label
import kotlin.time.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.stringResource
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel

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
    MailFolder.SPAM -> stringResource(Res.string.mail_folder_spam)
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

/** The sentence for this problem; which one is `MailProblem.sentence`'s choice (`MailCopy.kt`), shared with iOS. */
@Composable
fun MailProblem.text(): String {
    val what = when (sentence) {
        MailProblemCopy.NO_RECIPIENT -> stringResource(Res.string.mail_problem_no_recipient)
        MailProblemCopy.RECIPIENTS_DO_NOT_FIT -> stringResource(Res.string.mail_problem_recipients_do_not_fit)
        MailProblemCopy.ATTACHMENT_NOT_HERE -> stringResource(Res.string.mail_problem_attachment_not_here)
        MailProblemCopy.ATTACHMENT_UNAVAILABLE -> stringResource(Res.string.mail_problem_attachment_unavailable)
        MailProblemCopy.DRAFT_NOT_HERE -> stringResource(Res.string.mail_problem_draft_not_here)
        MailProblemCopy.DRAFT_FORMATTED -> stringResource(Res.string.mail_problem_draft_formatted)
        MailProblemCopy.DRAFT_MISSING -> stringResource(Res.string.mail_problem_draft_missing)
        MailProblemCopy.READ_FILE -> stringResource(Res.string.mail_problem_read_file)
        MailProblemCopy.WRITE_FILE -> stringResource(Res.string.mail_problem_write_file)
        MailProblemCopy.NOT_READY -> stringResource(Res.string.mail_problem_not_ready)
        MailProblemCopy.ATTACH_TOO_LARGE -> stringResource(Res.string.mail_problem_attach_too_large, MAX_ATTACHMENT_MB)
        MailProblemCopy.SAVE_DRAFT -> stringResource(Res.string.mail_problem_save_draft)
        MailProblemCopy.SEND -> stringResource(Res.string.mail_problem_send)
        MailProblemCopy.MOVE -> stringResource(Res.string.mail_problem_move)
        MailProblemCopy.MARK -> stringResource(Res.string.mail_problem_mark)
        MailProblemCopy.DELETE -> stringResource(Res.string.mail_problem_delete)
        MailProblemCopy.ATTACH -> stringResource(Res.string.mail_problem_attach)
        MailProblemCopy.REMOVE_ATTACHMENT -> stringResource(Res.string.mail_problem_remove_attachment)
        MailProblemCopy.OPEN_ATTACHMENT -> stringResource(Res.string.mail_problem_open_attachment)
        MailProblemCopy.SYNC -> stringResource(Res.string.mail_problem_sync)
        MailProblemCopy.LABEL -> stringResource(Res.string.mail_problem_label)
        MailProblemCopy.EDIT_LABEL -> stringResource(Res.string.mail_problem_edit_label)
    }
    val why = because?.label()
    return if (why == null) what else "$what $why"
}

/** One line about an import the user asked for. */
@Composable
fun app.tenshu.mail.data.MailImportSummary.text(): String {
    val done = stringResource(Res.string.mail_import_done, imported)
    val left = tooLarge + failed
    val notImported = if (left == 0) "" else " " + stringResource(Res.string.mail_import_some_left, left)
    val leftDeleted = if (deleted == 0) "" else " " + stringResource(Res.string.mail_import_deleted, deleted)
    val leftOld = if (notOnServer == 0) "" else " " + stringResource(Res.string.mail_import_not_on_server, notOnServer)
    return done + notImported + leftDeleted + leftOld
}

/** One line about an exchange the user asked for; which sentence is `MailSyncSummary.sentence`'s choice. */
@Composable
fun MailSyncSummary.text(): String {
    val exchange = when (sentence) {
        MailSyncCopy.LOCKED -> return stringResource(Res.string.mail_sync_locked)
        MailSyncCopy.NOT_CONFIGURED -> return stringResource(Res.string.mail_sync_not_configured)
        MailSyncCopy.OFFLINE -> return stringResource(Res.string.mail_sync_offline)
        MailSyncCopy.BUSY -> return stringResource(Res.string.mail_sync_busy)
        MailSyncCopy.NOT_ENTITLED -> stringResource(Res.string.mail_sync_not_entitled)
        MailSyncCopy.SOME_FAILED -> stringResource(Res.string.mail_sync_some_failed, failed)
        MailSyncCopy.NOT_SIGNED_IN -> stringResource(Res.string.mail_sync_not_signed_in)
        MailSyncCopy.WAITING -> stringResource(Res.string.mail_sync_waiting, received, delivered, pending)
        MailSyncCopy.DONE -> stringResource(Res.string.mail_sync_done, received, delivered)
    }
    // ⚠ Said whatever else the run did: held mail is the user's, and nothing else shows it.
    if (!saysHeld) return exchange
    return exchange.trimEnd().let { if (it.endsWith('.')) it else "$it." } + " " + stringResource(Res.string.mail_sync_held, held)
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
