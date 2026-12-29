package org.tenshu.mail.proxy.impl

import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.relation.relationReference
import org.tenshu.core.common.util.nextSecureRandomBytes
import org.tenshu.core.common.util.toHexLower
import org.tenshu.core.entity.DataId
import org.tenshu.mail.MailAccount
import org.tenshu.mail.MailAccountChange
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailSecurity
import org.tenshu.mail.MailService
import org.tenshu.mail.common.accountMailMessageId
import org.tenshu.mail.proxy.MailProxyComponents
import org.tenshu.mail.proxy.imap.ImapClient
import org.tenshu.mail.proxy.imap.ImapException
import org.tenshu.mail.proxy.imap.ImapMailbox

/** Every change waiting for an account's login device that this device holds. */
internal fun SessionContext.mailAccountChanges(): List<MailAccountChange> =
    (database.getArrayData(relationReference(MailService.Relations.ACCOUNT_CHANGES))?.toList() ?: emptyList())
        .filterIsInstance<MailAccountChange>()

internal fun SessionContext.mailAccountChangeDataId(changeId: String): DataId =
    DataId.StringDataId.create(context = context, type = MailAccountChange.ID, keyValue = changeId)

/**
 * Queues [kind] (one of [MailAccountChange.Kind]) for those of [messages] mirrored from an account
 * this device has a row of, for the device holding its login to make on the server
 * (`mail-private-email-service.md` §3.11 *Mail's changes on the server*). One row per account.
 *
 * ⚠ Only the user's own operations call this, never the mirror: what the server already did must
 * not go back to it.
 */
internal fun SessionContext.queueAccountChange(messages: List<MailMessage>, kind: String, nowEpochMs: Long, folder: String = "") {
    val byAccount = messages.groupBy { MailSecurity.accountIdOf(it.security.get()) }.filterKeys { it != null }
    if (byAccount.isEmpty()) return
    val accounts = mailAccounts().map { it.accountId.get() }.toSet()
    for ((accountId, rows) in byAccount) {
        if (accountId == null || accountId !in accounts) continue
        for (chunk in rows.map { it.messageId.get() }.distinct().chunked(MailAccountChange.MAX_MESSAGES)) {
            saveData(
                MailAccountChange.create(
                    context,
                    changeId = nextSecureRandomBytes(MailAccount.ACCOUNT_ID_BYTES).toHexLower(),
                    accountId = accountId,
                    kind = kind,
                    messageIds = chunk,
                    folder = folder,
                    createdAtEpochMs = nowEpochMs,
                ),
            )
        }
    }
}

/** Deletes [changes] on every device. */
internal fun SessionContext.deleteAccountChanges(changes: List<MailAccountChange>, components: MailProxyComponents) {
    for (change in changes) {
        val dataId = mailAccountChangeDataId(change.changeId.get())
        deleteData(dataId)
        components.tombstoneEmitter?.emit(targetEntityId = dataId, targetEntityType = MailAccountChange.ID)
    }
}

/**
 * Makes the changes the user queued in Mail ([MailAccountChange]) on one account's server, at the
 * start of a mirror run, so the run then reads the server as Mail left it
 * (`mail-private-email-service.md` §3.11 *Mail's changes on the server*).
 *
 * Where a message is comes from [MailAccountState]: each mirrored UID's row id. A message this
 * device never mirrored (skipped, or mirrored by a device that held the login before) cannot be
 * found, and its change is dropped. ⚠ The state is updated as the server is changed, so the run
 * that follows reads none of it as a change made on the server: a flag pushed is the flag last
 * seen, and a message moved is taken out of its old mailbox's count and, where the server said its
 * new UID (`COPYUID`), kept by its row there ([MailAccountState.Mailbox.aliases]).
 *
 * A change the server refuses (`NO`, `BAD`) is dropped; a broken session leaves the rest for the
 * next run. At most [limit] messages a run, the rest on the next.
 */
internal class MailAccountWriteBack(
    private val sessionContext: SessionContext,
    private val components: MailProxyComponents,
    private val limit: Int,
    /** How often each change broke the session, by its id: this runtime's, shared across runs. */
    private val failures: MutableMap<String, Int>,
) {
    /** What one run made on the server: for the mirror's report. */
    data class Outcome(val applied: Int = 0, val dropped: Int = 0)

    private class Location(val mailbox: String, val uid: Long)

    suspend fun apply(
        client: ImapClient,
        account: MailAccount,
        listed: List<ImapMailbox>,
        mirrored: Map<String, String>,
        gmail: Boolean,
        state: MailAccountState,
    ): Outcome {
        val accountId = account.accountId.get()
        val changes = sessionContext.mailAccountChanges()
            .filter { it.accountId.get() == accountId && it.kind.get() in MailAccountChange.Kind.ALL }
            .sortedWith(compareBy({ it.createdAtEpochMs.get() }, { it.changeId.get() }))
        if (changes.isEmpty()) return Outcome()
        val run = Run(client, accountId, listed, mirrored, gmail, state)
        var budget = limit
        var applied = 0
        var dropped = 0
        for (change in changes) {
            val messageIds = MailAccountChange.messageIdsOf(change.messageIds.get())
            if (messageIds.size > budget) break
            budget -= messageIds.size
            for (messageId in messageIds) {
                val made = try {
                    run.applyTo(messageId, change.kind.get(), change.folder.get())
                } catch (e: ImapException) {
                    // Refused: it cannot be made, and is dropped. Anything else broke the session: it
                    // stays for the next run, ⚠ but not for ever, or it would stop the account's mirror.
                    if (e.reason != ImapException.Reason.NO && e.reason != ImapException.Reason.BAD) {
                        val tries = (failures[change.changeId.get()] ?: 0) + 1
                        failures[change.changeId.get()] = tries
                        if (tries < MAX_TRIES) throw e
                        failures.remove(change.changeId.get())
                        sessionContext.deleteAccountChanges(listOf(change), components)
                        throw e
                    }
                    false
                }
                if (made) applied++ else dropped++
            }
            sessionContext.deleteAccountChanges(listOf(change), components)
        }
        return Outcome(applied, dropped)
    }

    private inner class Run(
        val client: ImapClient,
        val accountId: String,
        val listed: List<ImapMailbox>,
        /** Mailbox name to the folder its mail is mirrored into. */
        val mirrored: Map<String, String>,
        val gmail: Boolean,
        val state: MailAccountState,
    ) {
        private var selected: String? = null
        private val index: MutableMap<String, MutableList<Location>> by lazy { buildIndex() }

        /** Makes [kind] on [messageId]; false when the message cannot be found or the change made. */
        suspend fun applyTo(messageId: String, kind: String, folder: String): Boolean {
            val locations = index[messageId]?.toList()?.takeIf { it.isNotEmpty() } ?: return false
            return when (kind) {
                MailAccountChange.Kind.READ -> flag(locations, MailAccountState.Bits.SEEN, "\\Seen", add = true)
                MailAccountChange.Kind.UNREAD -> flag(locations, MailAccountState.Bits.SEEN, "\\Seen", add = false)
                MailAccountChange.Kind.STAR -> flag(locations, MailAccountState.Bits.FLAGGED, "\\Flagged", add = true)
                MailAccountChange.Kind.UNSTAR -> flag(locations, MailAccountState.Bits.FLAGGED, "\\Flagged", add = false)
                MailAccountChange.Kind.MOVE -> if (gmail) moveOnGmail(messageId, locations, serverFolderOf(folder)) else move(messageId, locations.first(), serverFolderOf(folder))
                MailAccountChange.Kind.DELETE -> delete(messageId, locations)
                else -> false
            }
        }

        /** On Gmail a flag is the message's, wherever it is: set once, kept on every location. */
        private suspend fun flag(locations: List<Location>, bit: Int, flag: String, add: Boolean): Boolean {
            val at = locations.first()
            open(at.mailbox)
            client.storeFlags(listOf(at.uid), add, listOf(flag))
            for (location in if (gmail) locations else listOf(at)) {
                val box = state.mailboxes[location.mailbox] ?: continue
                val bits = box.seen[location.uid] ?: continue
                box.seen[location.uid] = if (add) bits or bit else bits and bit.inv()
            }
            return true
        }

        private suspend fun move(messageId: String, at: Location, folder: String): Boolean {
            if (mirrored[at.mailbox] == folder) return true
            val destination = mailboxFor(folder) ?: return false
            moveTo(messageId, at, destination)
            return true
        }

        /**
         * Gmail: Inbox and Archive are its `\Inbox` label, set or taken off where the message is;
         * Trash and Spam are mailboxes it is moved into, and out of.
         */
        private suspend fun moveOnGmail(messageId: String, locations: List<Location>, folder: String): Boolean {
            val (binned, placed) = locations.partition { mirrored[it.mailbox] in BINNED }
            when (folder) {
                MailFolder.TRASH, MailFolder.SPAM -> {
                    if (binned.any { mirrored[it.mailbox] == folder }) return true
                    val destination = mailboxFor(folder) ?: return false
                    moveTo(messageId, (placed + binned).first(), destination)
                }
                MailFolder.INBOX, MailFolder.ARCHIVE -> {
                    val inbox = folder == MailFolder.INBOX
                    val at = placed.firstOrNull()
                    if (at != null) {
                        open(at.mailbox)
                        client.storeGmailLabels(listOf(at.uid), add = inbox, labels = listOf("\\Inbox"))
                        // ⚠ All Mail's folder bits are left as they were: the run reads the new labels as a
                        // change, and moves a row only if it is still where the old ones had it, which
                        // the user's move in Mail is not. Set here, a message also labelled Sent would
                        // read as moved from Archive to Sent.
                        if (!inbox && mirrored[at.mailbox] == MailFolder.INBOX) {
                            // All Mail hidden from IMAP: archived, it leaves Inbox, and no mirrored mailbox
                            // has it. Out of the state, so the run does not read it as deleted on Gmail.
                            forget(at)
                        }
                    } else {
                        // Only in Trash or Spam: moved back out, into Inbox, or into All Mail for Archive.
                        val destination = if (inbox) listed.firstOrNull { it.specialUse == ImapMailbox.INBOX }?.name else mailboxFor(MailAccountMirror.GMAIL_ALL_MAIL)
                        moveTo(messageId, binned.first(), destination ?: return false)
                    }
                }
                else -> return false
            }
            return true
        }

        /**
         * Deleted for good, as the provider's own "delete forever": out of Trash where it is there,
         * else moved to Trash and deleted there. ⚠ A server without `UIDPLUS` can only move it to
         * Trash: deleting one message there would delete every message another app marked deleted.
         */
        private suspend fun delete(messageId: String, locations: List<Location>): Boolean {
            val trashed = locations.firstOrNull { mirrored[it.mailbox] == MailFolder.TRASH }
            if (trashed != null) {
                if (!client.canExpunge) return false
                open(trashed.mailbox)
                client.expunge(listOf(trashed.uid))
                forget(trashed)
                return true
            }
            // ⚠ Not moved at all without `UIDPLUS`: it could not then be deleted in Trash, and would
            // come back into Mail's Trash as a message the next run finds there.
            if (!client.canExpunge) return false
            val trash = mailboxFor(MailFolder.TRASH) ?: return false
            val moved = moveTo(messageId, locations.first(), trash) ?: return true
            if (!client.canExpunge) return true
            open(trash)
            client.expunge(listOf(moved.uid))
            forget(moved)
            return true
        }

        /**
         * Moves the message at [at] to [destination], and keeps the state as the server now is.
         * Returns where it is now, when the server said.
         */
        private suspend fun moveTo(messageId: String, at: Location, destination: String): Location? {
            open(at.mailbox)
            val moved = client.move(listOf(at.uid), destination)
            val gmailId = state.mailboxes[at.mailbox]?.gmailIds?.get(at.uid)
            val bits = state.mailboxes[at.mailbox]?.seen?.get(at.uid)
            // ⚠ A server with `UIDPLUS` names every message it moved: one it does not name was gone
            // already, and stays in the state, so the run finds it gone and takes its row out.
            if (client.canExpunge && at.uid !in moved.uids) return null
            forget(at)
            // ⚠ Gmail's other labels go with it: taken out of every mailbox it was in.
            if (gmail) index[messageId]?.toList()?.forEach { forget(it) }
            val newUid = moved.uids[at.uid] ?: return null
            val location = Location(destination, newUid)
            // A mailbox not mirrored yet (a new account still filling its Inbox) starts here, at this
            // UID: its older mail is read going back from it, as for any new mailbox.
            val target = state.mailboxes[destination]
                ?: if (destination in mirrored && moved.uidValidity != null) {
                    MailAccountState.Mailbox(moved.uidValidity, top = newUid, bottom = newUid).also { state.mailboxes[destination] = it }
                } else {
                    null
                }
            if (target == null || target.uidValidity != moved.uidValidity) return location
            target.seen[newUid] = MailAccountState.Bits.withoutFolder(bits ?: 0) or
                if (mirrored[destination] == MailAccountMirror.GMAIL_ALL_MAIL) MailAccountState.Bits.of(false, false, MailFolder.ARCHIVE) else 0
            if (gmailId != null) {
                target.gmailIds[newUid] = gmailId
            } else {
                val there = accountMailMessageId(accountId, destination, target.uidValidity, newUid)
                if (there != messageId) target.aliases[newUid] = messageId
            }
            if (target.exists >= 0 && newUid < target.top) target.exists++
            index.getOrPut(messageId) { mutableListOf() } += location
            return location
        }

        /** [at] is no longer on the server: out of the state, its mailbox's count and the index. */
        private fun forget(at: Location) {
            val box = state.mailboxes[at.mailbox]
            if (box != null && box.seen.remove(at.uid) != null) {
                box.aliases.remove(at.uid)
                box.gmailIds.remove(at.uid)
                if (box.exists > 0 && at.uid < box.top) box.exists--
            }
            for (list in index.values) list.removeAll { it.mailbox == at.mailbox && it.uid == at.uid }
        }

        /**
         * Opens [mailbox] to change it. ⚠⚠ Refused with `NO` (the change is dropped) when its
         * `UIDVALIDITY` is not the state's: its UIDs now name other messages, and a delete would
         * delete one of them.
         */
        private suspend fun open(mailbox: String) {
            if (selected == mailbox) return
            selected = null
            val opened = client.select(mailbox)
            val known = state.mailboxes[mailbox]
            if (known != null && known.uidValidity != opened.uidValidity) {
                throw ImapException(ImapException.Reason.NO, "The mailbox's UIDs changed since it was mirrored")
            }
            selected = mailbox
        }

        /**
         * The mailbox a Mail folder is on the server: the one mirrored into it, and for Archive the
         * one marked `\Archive` or named Archive; null when there is none.
         */
        private fun mailboxFor(folder: String): String? {
            if (folder == MailFolder.ARCHIVE && !gmail) {
                listed.firstOrNull { box -> box.attributes.any { it.equals("\\Archive", ignoreCase = true) } }?.let { return it.name }
                return listed.firstOrNull { box ->
                    box.selectable && mirrored[box.name] == MailFolder.ARCHIVE && box.displayName.substringAfterLast(box.delimiter ?: "\u0000").equals("Archive", ignoreCase = true)
                }?.name
            }
            if (folder == MailFolder.INBOX && !gmail) return listed.firstOrNull { it.specialUse == ImapMailbox.INBOX }?.name
            return mirrored.entries.firstOrNull { it.value == folder }?.key
        }

        /** Where a message mirrored from this account can be, by its row id. */
        private fun buildIndex(): MutableMap<String, MutableList<Location>> {
            val index = HashMap<String, MutableList<Location>>()
            for ((name, box) in state.mailboxes) {
                for ((uid, bits) in box.seen) {
                    if (bits and MailAccountState.Bits.SKIPPED != 0) continue
                    val gmailId = if (gmail) box.gmailIds[uid] ?: continue else null
                    val messageId = box.aliases[uid] ?: accountMailMessageId(accountId, name, box.uidValidity, uid, gmailId)
                    index.getOrPut(messageId) { mutableListOf() } += Location(name, uid)
                }
            }
            return index
        }
    }

    private companion object {
        /** Runs a change may break the session in before it is dropped. */
        const val MAX_TRIES = 3

        /** Where Gmail keeps a message under its own mailbox rather than a label. */
        val BINNED = setOf(MailFolder.TRASH, MailFolder.SPAM)

        /** The server's side of a Mail folder: a folder of the user's own is Archive there. */
        fun serverFolderOf(folder: String): String =
            if (folder in setOf(MailFolder.INBOX, MailFolder.ARCHIVE, MailFolder.SPAM, MailFolder.TRASH, MailFolder.SENT)) folder else MailFolder.ARCHIVE
    }
}
