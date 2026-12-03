package org.tenshu.mail

/**
 * The folders a [MailMessage] can be in, and which of them a given message may occupy
 * (`docs/proposals/mail-private-email-service.md` §3.6).
 *
 * **Exactly one folder per message**; labels are rows of their own (§3.6). Strings rather than a constant family,
 * so adding a folder (`SPAM`, with the M1 mail edge) reshapes nothing.
 *
 * ⚠⚠ [isAllowed] and [defaultFor] are the **single** statement of the placement rules. The move
 * operation refuses with them and the sync merger repairs with them; a second copy of either rule
 * would let two devices settle on different folders for one message.
 *
 * ⚠⚠ **A folder this version does not know is kept, not repaired.** A newer client may write one
 * (`SPAM`, a user folder, an inbox category) without a version bump; were it repaired to
 * [defaultFor], a device one version behind would move that mail back to the inbox and sync the
 * move to every device. So an unknown folder is judged only by its form ([isWellFormed]) and
 * placed like [ARCHIVE]. The move operation still accepts only [ALL]: this version cannot *write*
 * a folder it does not know.
 */
object MailFolder {
    const val INBOX = "INBOX"
    const val SENT = "SENT"
    const val DRAFTS = "DRAFTS"
    const val ARCHIVE = "ARCHIVE"
    const val TRASH = "TRASH"

    val ALL: Set<String> = setOf(INBOX, SENT, DRAFTS, ARCHIVE, TRASH)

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
     *  - [ARCHIVE] and [TRASH] take anything that is not an unsent draft; [TRASH] takes drafts too.
     *  - A folder this version does not know takes what [ARCHIVE] takes, if it [isWellFormed].
     */
    fun isAllowed(origin: String, sentAtEpochMs: Long, folder: String): Boolean {
        val received = origin != MailOrigin.OWN
        val unsentDraft = !received && sentAtEpochMs <= 0L
        return when (folder) {
            INBOX -> received
            SENT -> !received && !unsentDraft
            DRAFTS -> unsentDraft
            ARCHIVE -> !unsentDraft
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
}
