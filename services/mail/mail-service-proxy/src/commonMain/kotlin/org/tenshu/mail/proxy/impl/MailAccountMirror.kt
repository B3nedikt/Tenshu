package org.tenshu.mail.proxy.impl

import kotlinx.coroutines.CancellationException
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.mail.MailAccount
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailLabelEntry
import org.tenshu.mail.MailLabelEntryValues
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailMessageValues
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailSecurity
import org.tenshu.mail.common.accountMailMessageId
import org.tenshu.mail.common.internetThreadId
import org.tenshu.mail.mime.MailMime
import org.tenshu.mail.proxy.MailAccountComponents
import org.tenshu.mail.proxy.MailAttachmentStore
import org.tenshu.mail.proxy.MailProxyComponents
import org.tenshu.mail.proxy.imap.ImapClient
import org.tenshu.mail.proxy.smtp.SmtpClient
import org.tenshu.mail.proxy.imap.ImapException
import org.tenshu.mail.proxy.imap.ImapMailbox
import org.tenshu.mail.proxy.imap.ImapSecurity
import org.tenshu.mail.proxy.imap.ImapSummary
import org.tenshu.mail.values

/**
 * Mirrors one account's mail from its IMAP server into the realm
 * (`mail-private-email-service.md` §3.11 *Accounts and the one-way mirror*, *Changes on the server*).
 *
 * Per mailbox Mail mirrors ([folderOf]): first what is new since the last run, oldest first; then a
 * batch of older mail going back; then the read and starred state of the newest mirrored mail,
 * copied **only where the server's changed since the last run** ([MailAccountState.Bits]), and on
 * Gmail where its labels place it. Bounded per run by [MailAccountComponents.limits].
 *
 * A message gone from the server goes from Mail too: moved elsewhere on a server other than Gmail,
 * it is a new message there and the old row goes. ⚠⚠ Taken out only at the end of a run that
 * reached every mailbox's new mail, and only where no mailbox still holds it this run: Gmail moves
 * a message to Trash or Spam under the same id, and the row must move rather than go
 * ([resolveGone]). At most [MailAccountComponents.Limits.deletionsPerRun] a run.
 * ⚠⚠ Row ids come from where the server keeps a message ([accountMailMessageId]), never from what
 * it says about itself, so a run that repeats writes the same rows.
 */
internal class MailAccountMirror(
    private val sessionContext: SessionContext,
    private val components: MailProxyComponents,
    private val accounts: MailAccountComponents,
    private val store: MailAttachmentStore,
    private val logins: MailAccountLogins,
) {
    /** What one run did for one account: for a log line and tests. */
    data class Report(
        val written: Int = 0,
        val updated: Int = 0,
        val skipped: Int = 0,
        val failure: ImapException.Reason? = null,
        val deleted: Int = 0,
        val moved: Int = 0,
        /** Changes made in Mail that this run made on the server, and those it could not make. */
        val pushed: Int = 0,
        val dropped: Int = 0,
        /** Mail sent from the account in this run, and mail given up on (§3.11 *Sending from an account*). */
        val sent: Int = 0,
        val sendFailed: Int = 0,
    )

    suspend fun run(account: MailAccount): Report {
        val accountId = account.accountId.get()
        val password = logins.password(accountId) ?: return Report(failure = ImapException.Reason.AUTH_FAILED)
        val state = MailAccountState.load(store.fileDatabase, accountId)
        val budget = Budget(accounts.limits.messagesPerRun, accounts.limits.bytesPerRun)
        val tally = Tally()
        val changes = Changes()
        var client: ImapClient? = null
        try {
            client = ImapClient.connect(
                accounts.connector,
                account.host.get(),
                account.port.get().toInt(),
                ImapSecurity.valueOf(account.security.get()),
                accounts.imapLimits,
            )
            client.login(account.username.get(), password)
            val listed = client.listMailboxes()
            val gmail = client.has("X-GM-EXT-1")
            // ⚠ Gmail lets a user hide All Mail from IMAP; then its Inbox and Sent are mirrored instead.
            val allMail = gmail && listed.any { box -> box.selectable && box.attributes.any { it.equals("\\All", ignoreCase = true) } }
            val mailboxes = listed
                .mapNotNull { box -> folderOf(box, gmail, allMail)?.let { box to it } }
                .sortedBy { (_, folder) -> MIRROR_ORDER.indexOf(folder).let { if (it < 0) MIRROR_ORDER.size else it } }
            // Mail's own changes first, so the run reads the server as Mail left it.
            val writeBack = MailAccountWriteBack(sessionContext, components, accounts.limits.writesPerRun, accounts.writeFailures)
                .apply(client, account, listed, mailboxes.associate { (box, folder) -> box.name to folder }, gmail, state)
            tally.pushed += writeBack.applied
            tally.dropped += writeBack.dropped
            MailAccountState.save(store.fileDatabase, accountId, state)
            // Then what was sent from the account in Mail, before any mailbox is read, so the copy a
            // server keeps in Sent is read as the sent row it is.
            val sending = MailAccountSender(sessionContext, components, accounts.writeFailures).send(
                imap = client,
                account = account,
                password = password,
                connect = { server ->
                    SmtpClient.connect(accounts.connector, server.host, server.port, MailAccountSender.securityOf(server.security))
                },
                mirrored = mailboxes.associate { (box, folder) -> box.name to folder },
                gmail = gmail,
                state = state,
                saveState = { MailAccountState.save(store.fileDatabase, accountId, state) },
            )
            tally.sent += sending.sent
            tally.sendFailed += sending.failed
            MailAccountState.save(store.fileDatabase, accountId, state)
            var complete = true
            for ((box, folder) in mailboxes) {
                if (budget.spent || accounts.waiting.value > 0) {
                    complete = false
                    break
                }
                try {
                    if (!mirrorMailbox(client, account, box, folder, gmail, state, budget, tally, changes)) complete = false
                } catch (e: ImapException) {
                    // A mailbox the server will not open (no right to read it): the session goes on.
                    if (e.reason != ImapException.Reason.NO) throw e
                    complete = false
                }
                MailAccountState.save(store.fileDatabase, accountId, state)
            }
            if (complete) resolveGone(state, changes, tally)
            client.logout()
            return tally.report()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ImapException) {
            return tally.report(failure = e.reason)
        } catch (e: Exception) {
            // A failed write or a broken reply: this account stops, the other accounts still run.
            println("MailAccountMirror -> ${e::class.simpleName}")
            return tally.report(failure = ImapException.Reason.PROTOCOL)
        } finally {
            client?.close()
            // ⚠ Not for an account removed meanwhile: its state was deleted with its login.
            if (logins.password(accountId) != null) MailAccountState.save(store.fileDatabase, accountId, state)
        }
    }

    private suspend fun mirrorMailbox(
        client: ImapClient,
        account: MailAccount,
        box: ImapMailbox,
        folder: String,
        gmail: Boolean,
        state: MailAccountState,
        budget: Budget,
        tally: Tally,
        changes: Changes,
    ): Boolean {
        val selected = client.examine(box.name)
        val known = state.mailboxes[box.name]
        // ⚠ No count from the server: nothing here can be told gone, and an empty mailbox is not assumed.
        if (!selected.existsReported) return false
        // A new UIDVALIDITY means the old UIDs name other messages now: start again, under new ids.
        val continued = known != null && known.uidValidity == selected.uidValidity
        val mailbox = if (continued && known != null) {
            known
        } else {
            val start = selected.uidNext ?: 1L
            MailAccountState.Mailbox(selected.uidValidity, top = start, bottom = start).also { state.mailboxes[box.name] = it }
        }
        val place = Place(account, box.name, folder, selected.uidValidity, gmail, state)

        // New since the last run, oldest first.
        val fresh = if (selected.exists == 0L) emptyList() else client.fetchSummaries(fromUid = mailbox.top)
        // Arrived after EXAMINE counted: in `fresh`, not in `exists`.
        val arrivedSince = selected.uidNext?.let { next -> fresh.count { it.uid >= next } } ?: 0
        val gone = findGone(client, place, mailbox, selected.exists, fresh.size - arrivedSince, changes)
        var reachedNewest = true
        for (summary in fresh) {
            if (budget.spent) {
                reachedNewest = false
                break
            }
            mirrorOne(client, place, summary, mailbox, budget, tally, changes, arrived = continued)
            mailbox.top = summary.uid + 1
        }
        // What the next run compares against: the messages below `top` now, and those found gone
        // that are still to be taken out (each taken out counts itself off, [resolveGone]).
        mailbox.exists = selected.exists + arrivedSince - fresh.count { it.uid >= mailbox.top } + gone
        if (selected.exists == 0L) return true
        // Older mail, a window at a time, newest first: windows until the budget is spent, as UIDs
        // can be sparse (a Gmail All Mail with millions of UIDs and far fewer messages).
        var windows = 0
        while (!budget.spent && mailbox.bottom > 1 && windows++ < accounts.limits.backfillWindowsPerRun) {
            val from = maxOf(1L, mailbox.bottom - accounts.limits.backfillWindow)
            val older = client.fetchSummaries(fromUid = from, toUid = mailbox.bottom - 1).sortedByDescending { it.uid }
            var reached = from
            for (summary in older) {
                if (budget.spent) {
                    reached = summary.uid + 1
                    break
                }
                mirrorOne(client, place, summary, mailbox, budget, tally, changes, arrived = false)
            }
            mailbox.bottom = reached
        }
        // Read and starred state of the newest mirrored, where the server's changed.
        val newest = mailbox.seen.keys.sortedDescending().take(accounts.limits.refreshNewest)
        if (newest.isNotEmpty()) {
            for (summary in client.fetchSummaries(fromUid = newest.last(), toUid = newest.first())) {
                refresh(place, summary, mailbox, tally)
            }
        }
        return reachedNewest
    }

    /**
     * Notes the messages mirrored from this mailbox that the server no longer has, for
     * [resolveGone]; how many. The UID list is read only when the count says some were expunged:
     * the messages below `top` now, against [MailAccountState.Mailbox.exists] last time.
     */
    private suspend fun findGone(
        client: ImapClient,
        place: Place,
        mailbox: MailAccountState.Mailbox,
        exists: Long,
        freshCount: Int,
        changes: Changes,
    ): Int {
        if (mailbox.seen.isEmpty()) return 0
        val below = exists - freshCount
        // Unknown (a state from before this was counted), or fewer than last time: read the list.
        if (mailbox.exists >= 0 && mailbox.exists == below) return 0
        val onServer = if (exists == 0L) emptySet() else client.fetchUids(fromUid = mailbox.seen.keys.min())
        val gone = mailbox.seen.keys.filter { it !in onServer }
        for (uid in gone) changes.gone += Gone(mailbox, uid, place.messageIdOf(uid, mailbox), mailbox.gmailIds[uid])
        return gone.size
    }

    /**
     * Takes out of Mail what the server no longer has ([findGone]), now that every mailbox's new
     * mail has been seen. ⚠⚠ A row any mailbox still holds stays: one it took this run, or on Gmail
     * one whose id any mailbox's state still has, as Trash may have taken a message runs before
     * All Mail is found to have lost it.
     */
    private fun resolveGone(state: MailAccountState, changes: Changes, tally: Tally) {
        val goneUids = changes.gone.groupBy({ it.mailbox }, { it.uid }).mapValues { it.value.toSet() }
        val stillHeld = state.mailboxes.values.flatMapTo(HashSet()) { box ->
            val goneHere = goneUids[box].orEmpty()
            box.gmailIds.filterKeys { it !in goneHere }.values
        }
        var deleted = 0
        for (gone in changes.gone) {
            if (deleted >= accounts.limits.deletionsPerRun) break
            gone.mailbox.seen.remove(gone.uid)
            gone.mailbox.gmailIds.remove(gone.uid)
            gone.mailbox.aliases.remove(gone.uid)
            gone.mailbox.exists--
            val messageId = gone.messageId ?: continue
            if (messageId in changes.held || gone.gmailId in stillHeld) continue
            if (sessionContext.mailMessageById(messageId) == null) continue
            sessionContext.deleteMessageForGood(messageId, components)
            deleted++
        }
        tally.deleted += deleted
    }

    private suspend fun mirrorOne(
        client: ImapClient,
        place: Place,
        summary: ImapSummary,
        mailbox: MailAccountState.Mailbox,
        budget: Budget,
        tally: Tally,
        changes: Changes,
        arrived: Boolean,
    ) {
        if (summary.uid in mailbox.seen) return
        val folder = place.folderFor(summary) ?: return
        val messageId = place.messageIdOf(summary, mailbox)
        val bits = place.bitsOf(summary)
        if (place.gmail) summary.gmailMessageId?.let { mailbox.gmailIds[summary.uid] = it }
        val existing = sessionContext.mailMessageById(messageId)
        if (existing != null) {
            // Already a row: written by an earlier run, or in another of Gmail's mailboxes, where a
            // message moved to Trash or Spam, or back out of them, keeps its id. ⚠ Moved only for a
            // message that newly [arrived] in a mailbox already mirrored: older mail read again
            // (lost state, a new UIDVALIDITY, back-fill) would undo moves the user made in Mail.
            changes.held += messageId
            mailbox.seen[summary.uid] = bits
            val was = existing.folder.get()
            if (arrived && was != folder && (was in BINNED || folder in BINNED)) {
                sessionContext.saveData(sessionContext.withFolder(existing, folder, components.nowEpochMs()))
                tally.moved++
            }
            return
        }
        val size = summary.size ?: 0L
        if (size > MailMime.MAX_BYTES) {
            mailbox.seen[summary.uid] = MailAccountState.Bits.SKIPPED
            tally.skipped++
            return
        }
        // ⚠ Marked skipped while it is fetched: a message that ends the session every time (a size the
        // server under-reported, a reply the client refuses) must not stop the mailbox for good.
        mailbox.seen[summary.uid] = MailAccountState.Bits.SKIPPED
        changes.held += messageId
        val raw = try {
            client.fetchMessage(summary.uid)
        } catch (e: ImapException) {
            if (e.reason != ImapException.Reason.TOO_LARGE && e.reason != ImapException.Reason.PROTOCOL) mailbox.seen.remove(summary.uid)
            throw e
        }
        budget.take(raw?.size?.toLong() ?: 0L)
        // ⚠⚠ The server's copy of mail sent from Mail: it joins the sent row, never a second one.
        if (raw != null && joinSent(place, summary, mailbox, raw, changes)) {
            tally.joined++
            return
        }
        if (raw == null || !write(place, summary, folder, messageId, raw)) {
            mailbox.seen[summary.uid] = MailAccountState.Bits.SKIPPED
            tally.skipped++
            return
        }
        mailbox.seen[summary.uid] = bits
        tally.written++
    }

    /**
     * Whether [raw] is the server's copy of a message sent from Mail ([MailAccountState.awaited]): then
     * its UID is kept as an alias of the sent row, which every later run reads it by, and no row is
     * written. ⚠ Only a row that is still there: one deleted since is not brought back.
     */
    private fun joinSent(
        place: Place,
        summary: ImapSummary,
        mailbox: MailAccountState.Mailbox,
        raw: ByteArray,
        changes: Changes,
    ): Boolean {
        val state = place.state ?: return false
        if (state.awaited.isEmpty()) return false
        val header = MailMime.readHeaders(raw).messageId.takeIf { it.isNotEmpty() } ?: return false
        val sent = state.awaited[header] ?: return false
        if (sessionContext.mailMessageById(sent.rowId) == null) {
            // ⚠ Deleted in Mail before its copy was read: the copy stays on the server, and is not
            // brought back into Mail as a new row.
            mailbox.seen[summary.uid] = MailAccountState.Bits.SKIPPED
            if (!place.gmail) state.awaited.remove(header)
            return true
        }
        mailbox.aliases[summary.uid] = sent.rowId
        mailbox.seen[summary.uid] = place.bitsOf(summary)
        changes.held += sent.rowId
        // ⚠ On Gmail one message shows in more than one mailbox (Inbox and Sent, when All Mail is
        // hidden), so it is looked for until it ages out. Elsewhere a copy is found once.
        if (!place.gmail) state.awaited.remove(header)
        return true
    }

    /** Writes the row [messageId] from [raw]. False when the import's receive path would refuse it. */
    private suspend fun write(place: Place, summary: ImapSummary, folder: String, messageId: String, raw: ByteArray): Boolean {
        if (raw.size > MailMime.MAX_BYTES) return false
        // ⚠⚠ Without `X-GM-THRID`: in the bytes it is the sender's header, and would let anyone place
        // a message in any of the user's threads.
        val mime = MailMime.read(raw).copy(gmailThreadId = null)
        val reading = ImportedReading.of(mime, raw.size.toLong(), messageId, components.readerVersion) ?: return false
        sessionContext.keepInternetMessage(store, raw, reading)
        val now = components.nowEpochMs()
        val receivedAt = (summary.internalDateEpochMs ?: now).coerceIn(1L, maxOf(1L, now))
        // The message's own date, but never after the server took it: a future date would pin it to the top.
        val sentAt = (mime.dateEpochMs ?: receivedAt).coerceIn(1L, receivedAt)
        val own = folder == MailFolder.SENT
        val values = reading.applyTo(
            MailMessageValues(
                messageId = messageId,
                threadId = internetThreadId(mime) ?: messageId,
                origin = if (own) MailOrigin.OWN else MailOrigin.RECEIVED,
                identity = place.account.address.get().lowercase(),
                sentAtEpochMs = sentAt,
                receivedAtEpochMs = receivedAt,
                folder = folder,
                // Sent mail is the user's own, and Spam and Trash are never unread (D14).
                read = summary.seen || own || folder == MailFolder.SPAM || folder == MailFolder.TRASH,
            ),
        )
        sessionContext.saveData(
            MailMessage.create(sessionContext.context, values.copy(security = MailSecurity.ofAccount(place.account.accountId.get()))),
        )
        if (summary.flagged) setStarred(messageId, starred = true)
        return true
    }

    /** Copies a change of `\Seen` or `\Flagged` on the server into the row, and only a change. */
    private fun refresh(place: Place, summary: ImapSummary, mailbox: MailAccountState.Mailbox, tally: Tally) {
        val before = mailbox.seen[summary.uid] ?: return
        if (before and MailAccountState.Bits.SKIPPED != 0) return
        // Mirrored before Gmail ids were kept: kept now, so its deletion can be told.
        if (place.gmail) summary.gmailMessageId?.let { mailbox.gmailIds.getOrPut(summary.uid) { it } }
        val now = place.bitsOf(summary)
        if (now == before) return
        mailbox.seen[summary.uid] = now
        val messageId = place.messageIdOf(summary, mailbox)
        var row = sessionContext.mailMessageById(messageId) ?: return
        var changed = false
        // Gmail's labels moved it (Inbox, Archive), and the row is still where they had it: Mail
        // follows. ⚠ Not out of Trash or Spam, nor from a place the user moved it to in Mail.
        val wasPlaced = MailAccountState.Bits.folderOf(before)
        val placed = MailAccountState.Bits.folderOf(now)
        if (wasPlaced != null && placed != null && placed != wasPlaced && row.folder.get() == wasPlaced) {
            row = sessionContext.withFolder(row, placed, components.nowEpochMs())
            sessionContext.saveData(row)
            tally.moved++
        }
        if ((now and MailAccountState.Bits.SEEN) != (before and MailAccountState.Bits.SEEN) && row.read.get() != summary.seen) {
            sessionContext.saveData(sessionContext.withRead(row, summary.seen, components.nowEpochMs()))
            changed = true
        }
        if ((now and MailAccountState.Bits.FLAGGED) != (before and MailAccountState.Bits.FLAGGED)) {
            changed = setStarred(messageId, summary.flagged) || changed
        }
        if (changed) tally.updated++
    }

    /** Applies or removes Starred, as the user's own choice would; false when it already was so. */
    private fun setStarred(messageId: String, starred: Boolean): Boolean {
        val existing = sessionContext.labelEntry(messageId, MailLabel.STARRED)
        if (existing != null && existing.applied.get() == starred) return false
        if (existing == null && !starred) return false
        val message = sessionContext.mailMessageById(messageId) ?: return false
        sessionContext.saveData(
            MailLabelEntry.create(
                sessionContext.context,
                MailLabelEntryValues(
                    messageId = messageId,
                    labelId = MailLabel.STARRED,
                    sortKey = MailLabelEntry.listingDateOf(message),
                    applied = starred,
                    byUser = true,
                    changedAtEpochMs = advancedStamp(components.nowEpochMs(), existing?.changedAtEpochMs?.get() ?: 0L),
                ),
            )
        )
        return true
    }

    /** Where a mailbox's messages go, and their ids. */
    private class Place(
        val account: MailAccount,
        val mailbox: String,
        val folder: String,
        val uidValidity: Long,
        val gmail: Boolean,
        /** The account's whole state, for what is kept across mailboxes ([MailAccountState.awaited]). */
        val state: MailAccountState? = null,
    ) {
        /** The row id of [summary]: where Mail moved it here, the row it was moved from. */
        fun messageIdOf(summary: ImapSummary, state: MailAccountState.Mailbox): String = state.aliases[summary.uid] ?: accountMailMessageId(
            accountId = account.accountId.get(),
            mailbox = mailbox,
            uidValidity = uidValidity,
            uid = summary.uid,
            gmailMessageId = summary.gmailMessageId?.takeIf { gmail },
        )

        /** The id of [uid], mirrored before; null on Gmail when its id was not kept (an older state). */
        fun messageIdOf(uid: Long, state: MailAccountState.Mailbox): String? {
            state.aliases[uid]?.let { return it }
            val gmailId = if (gmail) state.gmailIds[uid] ?: return null else null
            return accountMailMessageId(accountId = account.accountId.get(), mailbox = mailbox, uidValidity = uidValidity, uid = uid, gmailMessageId = gmailId)
        }

        /** What is kept of [summary]: its flags, and in Gmail's All Mail where its labels place it. */
        fun bitsOf(summary: ImapSummary): Int =
            MailAccountState.Bits.of(summary.seen, summary.flagged, folderFor(summary)?.takeIf { gmail && folder == GMAIL_ALL_MAIL })

        /**
         * The folder of [summary]: the mailbox's, except in Gmail's All Mail, where its labels say
         * (Inbox, Sent, or else Archive); null for a draft, which is not mirrored.
         */
        fun folderFor(summary: ImapSummary): String? {
            if (!gmail || folder != GMAIL_ALL_MAIL) return folder
            val labels = summary.gmailLabels.map { it.lowercase() }
            return when {
                "\\draft" in labels -> null
                "\\inbox" in labels -> MailFolder.INBOX
                "\\sent" in labels -> MailFolder.SENT
                else -> MailFolder.ARCHIVE
            }
        }
    }

    private class Budget(private var messages: Int, private var bytes: Long) {
        val spent: Boolean get() = messages <= 0 || bytes <= 0

        fun take(size: Long) {
            messages--
            bytes -= size
        }
    }

    private class Tally {
        var written = 0
        var updated = 0
        var skipped = 0
        var deleted = 0
        var moved = 0
        var pushed = 0
        var dropped = 0
        var sent = 0
        var sendFailed = 0
        var joined = 0

        fun report(failure: ImapException.Reason? = null) =
            Report(written, updated, skipped, failure, deleted, moved, pushed, dropped, sent, sendFailed)
    }

    /** A message mirrored from [mailbox] as [uid] that the server no longer has. */
    private class Gone(val mailbox: MailAccountState.Mailbox, val uid: Long, val messageId: String?, val gmailId: String?)

    /** One run's changes on the server: what went, and the rows a mailbox still holds. */
    private class Changes {
        val gone = mutableListOf<Gone>()
        val held = mutableSetOf<String>()
    }

    companion object {
        /** A placeholder folder: Gmail's All Mail, whose messages are placed by their labels. */
        internal const val GMAIL_ALL_MAIL = "\u0000gmail-all"

        /** Where Gmail moves a message under the same id, and from where it comes back. */
        private val BINNED = setOf(MailFolder.TRASH, MailFolder.SPAM)

        /** Inbox first, so a run with little budget fills what the user looks at first. */
        private val MIRROR_ORDER = listOf(MailFolder.INBOX, GMAIL_ALL_MAIL, MailFolder.SENT, MailFolder.ARCHIVE, MailFolder.SPAM, MailFolder.TRASH)

        private val SENT_NAMES = setOf("sent", "sent items", "sent mail", "sent messages", "gesendet", "gesendete elemente", "gesendete objekte")
        private val TRASH_NAMES = setOf("trash", "deleted items", "deleted messages", "papierkorb", "gelöschte elemente", "gelöschte objekte")
        private val SPAM_NAMES = setOf("junk", "spam", "junk e-mail", "junk email", "bulk mail")
        private val DRAFT_NAMES = setOf("drafts", "draft", "entwürfe")

        /**
         * The folder a mailbox's mail goes to, or null when it is not mirrored: drafts, and views of
         * mail another mailbox has (`\Flagged`, Gmail's `\Important` and labels). By its special use
         * (RFC 6154) where the server gives one, else by its common names.
         *
         * On Gmail only All Mail, Spam and Trash are mirrored: every label is a mailbox there, and
         * All Mail holds each message once, with its labels to place it by. With All Mail hidden from
         * IMAP ([allMail] false), Inbox and Sent instead, under Gmail's message ids.
         */
        fun folderOf(box: ImapMailbox, gmail: Boolean, allMail: Boolean = gmail): String? {
            if (!box.selectable) return null
            val attributes = box.attributes.map { it.lowercase() }.toSet()
            if ("\\important" in attributes || "\\flagged" in attributes || "\\drafts" in attributes) return null
            // Proton Mail Bridge shows each label as a mailbox under `Labels`: copies of mail kept elsewhere.
            if (box.delimiter != null && box.name.substringBefore(box.delimiter) == "Labels" && box.name != "Labels") return null
            val leaf = box.displayName.substringAfterLast(box.delimiter ?: "\u0000").lowercase()
            return when {
                gmail && "\\all" in attributes -> GMAIL_ALL_MAIL
                "\\all" in attributes -> null
                box.specialUse == ImapMailbox.INBOX -> if (allMail) null else MailFolder.INBOX
                gmail && !allMail && "\\sent" in attributes -> MailFolder.SENT
                "\\junk" in attributes -> MailFolder.SPAM
                "\\trash" in attributes -> MailFolder.TRASH
                gmail -> null
                "\\sent" in attributes -> MailFolder.SENT
                "\\archive" in attributes -> MailFolder.ARCHIVE
                leaf in DRAFT_NAMES -> null
                leaf in SENT_NAMES -> MailFolder.SENT
                leaf in TRASH_NAMES -> MailFolder.TRASH
                leaf in SPAM_NAMES -> MailFolder.SPAM
                else -> MailFolder.ARCHIVE
            }
        }
    }
}
