package org.tenshu.mail.proxy.impl

import org.tenshu.core.common.delegate.SecureStorageDelegate
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.util.toHexLower
import org.tenshu.mail.MailFolder

/**
 * Where an account's login lives on this device (`mail-private-email-service.md` §3.11 *Accounts
 * and the one-way mirror*, threat model A54): the password in the secret store, and a list of the
 * accounts whose login this device holds, so a removed account's can be found and forgotten.
 *
 * ⚠⚠ The password never leaves [secrets]: not into the realm, the file store or a log.
 */
internal class MailAccountLogins(
    private val secrets: SecureStorageDelegate,
    private val files: FileDatabase,
) {
    fun password(accountId: String): String? = secrets.getSecret(keyOf(accountId))

    fun keep(accountId: String, password: String) {
        secrets.storeSecret(keyOf(accountId), password)
        writeHeld(held() + accountId)
    }

    /** Forgets the login and the mirror state of [accountId]. */
    fun forget(accountId: String) {
        secrets.remove(keyOf(accountId))
        files.deleteFile(MailAccountState.pathOf(accountId))
        writeHeld(held() - accountId)
    }

    /** The accounts whose login this device holds. */
    fun held(): Set<String> =
        files.readBytes(HELD_PATH)?.get()?.decodeToString()?.lines()?.filter { it.isNotBlank() }?.toSet() ?: emptySet()

    private fun writeHeld(ids: Set<String>) {
        files.writeRawByteArray(HELD_PATH, ids.sorted().joinToString("\n").encodeToByteArray())
    }

    companion object {
        private const val HELD_PATH = "/.mail/accounts/logins"

        /** The secret store's key for the password of [accountId]. */
        fun keyOf(accountId: String): String = "tenshu.mail.account.$accountId.password"
    }
}

/**
 * What this device has mirrored of one account, per mailbox: a cache of the server's state, not the
 * user's data. Lost, the next run writes the same rows again (their ids come from the server).
 *
 * Per mailbox: its `UIDVALIDITY`, [Mailbox.top] (the UID after the newest mirrored),
 * [Mailbox.bottom] (the oldest UID looked at going back), [Mailbox.exists] and, per UID mirrored, the
 * flags last seen on the server ([Bits]), so only a change on the server is copied into the realm,
 * and on Gmail the message id the row is keyed by ([Mailbox.gmailIds]).
 *
 * ⚠ [Mailbox.aliases] is the one part that is not only a cache: a message Mail moved on a server
 * other than Gmail has a new UID there, and keeps its row by it. Lost, the next run writes that
 * message again under a new id and takes the old row out, as for a move made on the server.
 */
internal class MailAccountState(
    val mailboxes: MutableMap<String, Mailbox> = mutableMapOf(),
    /**
     * Mail sent from the account whose copy on the server has not been mirrored yet, by its
     * `Message-ID` (§3.11 *Sending from an account*). ⚠ Not only a cache either: it is how this
     * device knows a message went out, so a send cut short after the server took it is not sent
     * twice, and how the server's copy joins the sent row instead of becoming a second one.
     */
    val awaited: MutableMap<String, Awaited> = mutableMapOf(),
) {

    /** A message sent as [rowId] at [sentAtEpochMs], whose copy on the server is looked for by [messageIdHeader]. */
    class Awaited(val rowId: String, val sentAtEpochMs: Long, val messageIdHeader: String)

    /** The awaited send of the row [rowId], or `null`. */
    fun awaitedFor(rowId: String): Awaited? = awaited.values.firstOrNull { it.rowId == rowId }

    /**
     * @param exists how many of the server's messages had a UID below [top] at the end of the last
     *   run, plus those found gone and not yet taken out: fewer now means some were expunged, and
     *   only then is the mailbox's UID list read. `-1` when not known.
     */
    class Mailbox(
        val uidValidity: Long,
        var top: Long,
        var bottom: Long,
        var exists: Long = -1,
        val seen: MutableMap<Long, Int> = mutableMapOf(),
        val gmailIds: MutableMap<Long, String> = mutableMapOf(),
        /** The row of a UID that Mail moved here, when its id is not this place's (§3.11). */
        val aliases: MutableMap<Long, String> = mutableMapOf(),
    )

    /** What [MailAccountState] remembers of a UID's flags. */
    object Bits {
        const val SEEN = 1
        const val FLAGGED = 2

        /** Not mirrored (too large, or unreadable): not tried again. */
        const val SKIPPED = 4

        /** In Gmail's All Mail, where its labels placed it: [FOLDER_KNOWN] with Inbox, Sent, or else Archive. */
        const val FOLDER_KNOWN = 8
        const val FOLDER_INBOX = 16
        const val FOLDER_SENT = 32
        private const val FOLDER_BITS = FOLDER_KNOWN or FOLDER_INBOX or FOLDER_SENT

        fun of(seen: Boolean, flagged: Boolean, folder: String? = null): Int =
            (if (seen) SEEN else 0) or (if (flagged) FLAGGED else 0) or when (folder) {
                null -> 0
                MailFolder.INBOX -> FOLDER_KNOWN or FOLDER_INBOX
                MailFolder.SENT -> FOLDER_KNOWN or FOLDER_SENT
                else -> FOLDER_KNOWN
            }

        /** The folder [bits] recorded, or null when they recorded none. */
        fun folderOf(bits: Int): String? = when {
            bits and FOLDER_KNOWN == 0 -> null
            bits and FOLDER_INBOX != 0 -> MailFolder.INBOX
            bits and FOLDER_SENT != 0 -> MailFolder.SENT
            else -> MailFolder.ARCHIVE
        }

        fun withoutFolder(bits: Int): Int = bits and FOLDER_BITS.inv()
    }

    fun encode(): ByteArray = buildString {
        append(HEADER).append('\n')
        for ((name, box) in mailboxes.entries.sortedBy { it.key }.map { it.key to it.value }) {
            append("M ").append(box.uidValidity).append(' ').append(box.top).append(' ').append(box.bottom)
                .append(' ').append(box.exists).append(' ').append(name.encodeToByteArray().toHexLower()).append('\n')
            for ((uid, bits) in box.seen.entries.sortedBy { it.key }.map { it.key to it.value }) {
                append(uid).append(' ').append(bits)
                box.gmailIds[uid]?.let { append(' ').append(it) }
                append('\n')
            }
            for ((uid, messageId) in box.aliases.entries.sortedBy { it.key }.map { it.key to it.value }) {
                append("A ").append(uid).append(' ').append(messageId).append('\n')
            }
        }
        for (sent in awaited.values.sortedBy { it.messageIdHeader }) {
            append("W ").append(sent.sentAtEpochMs).append(' ').append(sent.messageIdHeader.encodeToByteArray().toHexLower())
                .append(' ').append(sent.rowId.encodeToByteArray().toHexLower()).append('\n')
        }
    }.encodeToByteArray()

    companion object {
        private const val HEADER = "tenshu-mail-account-state 4"

        /** Before Mail sent mail from an account: no awaited sends. Read, and written as [HEADER] from then on. */
        private const val HEADER_3 = "tenshu-mail-account-state 3"

        /** Before Mail moved messages: no aliases. Read, and written as [HEADER] from then on. */
        private const val HEADER_2 = "tenshu-mail-account-state 2"

        /** The first version: no `exists`, no Gmail ids. Read, and written as [HEADER] from then on. */
        private const val HEADER_1 = "tenshu-mail-account-state 1"

        private const val MAX_ROW_ID = 200

        fun pathOf(accountId: String): String = "/.mail/accounts/$accountId.state"

        fun load(files: FileDatabase, accountId: String): MailAccountState =
            files.readBytes(pathOf(accountId))?.get()?.let(::decode) ?: MailAccountState()

        fun save(files: FileDatabase, accountId: String, state: MailAccountState) {
            files.writeRawByteArray(pathOf(accountId), state.encode())
        }

        /** The state in [bytes]; empty when they are not a state this version wrote. */
        fun decode(bytes: ByteArray): MailAccountState {
            val lines = bytes.decodeToString().lines()
            val first = when (lines.firstOrNull()) {
                HEADER, HEADER_3, HEADER_2 -> false
                HEADER_1 -> true
                else -> return MailAccountState()
            }
            val mailboxParts = if (first) 5 else 6
            val state = MailAccountState()
            var current: Mailbox? = null
            for (line in lines.drop(1)) {
                if (line.isBlank()) continue
                val parts = line.split(' ')
                if (parts[0] == "M" && parts.size == mailboxParts) {
                    val name = hexToBytes(parts.last())?.decodeToString() ?: return MailAccountState()
                    current = Mailbox(
                        uidValidity = parts[1].toLongOrNull() ?: return MailAccountState(),
                        top = parts[2].toLongOrNull() ?: return MailAccountState(),
                        bottom = parts[3].toLongOrNull() ?: return MailAccountState(),
                        exists = if (first) -1 else parts[4].toLongOrNull() ?: return MailAccountState(),
                    )
                    state.mailboxes[name] = current
                } else if (parts[0] == "A" && parts.size == 3 && !first) {
                    val uid = parts[1].toLongOrNull() ?: return MailAccountState()
                    // A row id: a mirrored message's 64 hex characters, or a sent draft's own id.
                    val messageId = parts[2].takeIf { id -> id.length in 1..MAX_ROW_ID && id.all { it.code in 0x21..0x7e } } ?: return MailAccountState()
                    (current ?: return MailAccountState()).aliases[uid] = messageId
                } else if (parts[0] == "W" && parts.size == 4 && !first) {
                    val sentAt = parts[1].toLongOrNull() ?: return MailAccountState()
                    val header = hexToBytes(parts[2])?.decodeToString()?.takeIf { it.isNotEmpty() } ?: return MailAccountState()
                    val rowId = hexToBytes(parts[3])?.decodeToString()?.takeIf { it.isNotEmpty() } ?: return MailAccountState()
                    state.awaited[header] = Awaited(rowId, sentAt, header)
                } else if (parts.size == 2 || (parts.size == 3 && !first)) {
                    val uid = parts[0].toLongOrNull() ?: return MailAccountState()
                    val bits = parts[1].toIntOrNull() ?: return MailAccountState()
                    val box = current ?: return MailAccountState()
                    box.seen[uid] = bits
                    if (parts.size == 3) box.gmailIds[uid] = parts[2].takeIf { id -> id.isNotEmpty() && id.all { it.isDigit() } } ?: return MailAccountState()
                } else {
                    return MailAccountState()
                }
            }
            return state
        }

        private fun hexToBytes(hex: String): ByteArray? {
            if (hex.length % 2 != 0) return null
            return ByteArray(hex.length / 2) { i ->
                hex.substring(i * 2, i * 2 + 2).toIntOrNull(16)?.toByte() ?: return null
            }
        }
    }
}
