package org.tenshu.mail

/**
 * The folders a [MailMessage] can be in, and which of them a given message may occupy
 * (`docs/proposals/mail-private-email-service.md` §3.6).
 *
 * **Exactly one folder per message**; labels are rows of their own (§3.6). Strings rather than a constant family,
 * so adding a folder reshapes nothing: [SPAM] was added in place at version 1 (D14, §3.10).
 *
 * ⚠⚠ [isAllowed] and [defaultFor] are the **single** statement of the placement rules. The move
 * operation refuses with them and the sync merger repairs with them; a second copy of either rule
 * would let two devices settle on different folders for one message.
 *
 * ⚠⚠ **A folder this version does not know is kept, not repaired.** A newer client may write one
 * (a user folder, an inbox category) without a version bump; were it repaired to
 * [defaultFor], a device one version behind would move that mail back to the inbox and sync the
 * move to every device. So an unknown folder is judged only by its form ([isWellFormed]) and
 * placed like [ARCHIVE]. The move operation accepts [ALL] and the user folders that exist (a
 * `MailLabel` of kind `FOLDER`, whose id is the folder value): this version cannot *write* a folder
 * it does not know.
 *
 * ## User folders
 *
 * A user folder's value is its `MailLabel.labelId`, which is never [isSystemShaped]. So a listing
 * can tell the two kinds of unknown value apart: a system-shaped one is a folder a newer version
 * knows and is shown by its name; any other is a user folder, and if no such folder exists any
 * more (it was deleted) its mail is shown under [ARCHIVE] ([listedAs]).
 */
object MailFolder {
    const val INBOX = "INBOX"
    const val SENT = "SENT"
    const val DRAFTS = "DRAFTS"
    const val ARCHIVE = "ARCHIVE"
    const val TRASH = "TRASH"

    /**
     * Mail the edge suspects is spam, and Gmail's Spam on import (D14, §3.10 *Spam and sender
     * trust*). Never unread, as Trash's mail is not; takes what [ARCHIVE] takes.
     */
    const val SPAM = "SPAM"

    val ALL: Set<String> = setOf(INBOX, SENT, DRAFTS, ARCHIVE, SPAM, TRASH)

    /** The longest folder value a row may carry, known or not. */
    const val MAX_FOLDER_LENGTH = 256

    /**
     * Where a message belongs before the user has filed it anywhere:
     * received → [INBOX]; written here and sent → [SENT]; written here and not sent → [DRAFTS].
     *
     * @param origin one of [MailOrigin]; anything else is treated as received, the side on which
     *   a wrong guess cannot make a message editable.
     */
    fun defaultFor(origin: String, sentAtEpochMs: Long): String = when {
        origin != MailOrigin.OWN -> INBOX
        sentAtEpochMs > 0L -> SENT
        else -> DRAFTS
    }

    /**
     * Whether a message with this origin may sit in [folder].
     *
     *  - [INBOX] holds only received mail, [SENT] only mail sent from here.
     *  - An unsent draft lives in [DRAFTS] or [TRASH] and nowhere else, and nothing else may be
     *    put in [DRAFTS]: a draft is the one kind of message whose content can still change.
     *  - [ARCHIVE], [SPAM] and [TRASH] take anything that is not an unsent draft; [TRASH] takes drafts too.
     *  - A folder this version does not know takes what [ARCHIVE] takes, if it [isWellFormed].
     */
    fun isAllowed(origin: String, sentAtEpochMs: Long, folder: String): Boolean {
        val received = origin != MailOrigin.OWN
        val unsentDraft = !received && sentAtEpochMs <= 0L
        return when (folder) {
            INBOX -> received
            SENT -> !received && !unsentDraft
            DRAFTS -> unsentDraft
            ARCHIVE, SPAM -> !unsentDraft
            TRASH -> true
            else -> isWellFormed(folder) && !unsentDraft
        }
    }

    /**
     * Whether [folder] could be a folder at all: non-empty, at most [MAX_FOLDER_LENGTH] characters,
     * no whitespace or control characters, and not a different spelling of a known folder
     * (`inbox` is a malformed [INBOX], not a new folder).
     *
     * ⚠ Form only, never existence: the merger cannot look up whether a user folder still exists
     * and still converge on every device.
     */
    fun isWellFormed(folder: String): Boolean =
        folder.isNotEmpty() &&
            folder.length <= MAX_FOLDER_LENGTH &&
            folder.none { it.isWhitespace() || it.isISOControl() } &&
            (folder in ALL || ALL.none { it.equals(folder, ignoreCase = true) })

    /**
     * Whether [value] is shaped like a system folder or label: an upper-case letter, then upper-case
     * letters, digits and `_`. Every system name, now and later, has this shape and no user label id
     * may (`MailLabel.isValidId`).
     */
    fun isSystemShaped(value: String): Boolean =
        value.isNotEmpty() && value[0] in 'A'..'Z' && value.all { it in 'A'..'Z' || it in '0'..'9' || it == '_' }

    /**
     * The folder a listing shows a message with [folder] in: [folder] itself if it is a known or
     * system-shaped folder or one of [userFolders], else [ARCHIVE]. A deleted user folder's mail
     * is not lost from sight.
     */
    fun listedAs(folder: String, userFolders: Set<String>): String =
        if (folder in ALL || isSystemShaped(folder) || folder in userFolders) folder else ARCHIVE
}
