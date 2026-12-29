package org.tenshu.mail.proxy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.tenshu.core.TResult
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.mail.MailAccount
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailService
import org.tenshu.mail.addMailAccount
import org.tenshu.mail.applyMailLabel
import org.tenshu.mail.deleteMailMessage
import org.tenshu.mail.mirrorMailAccounts
import org.tenshu.mail.moveMailMessage
import org.tenshu.mail.setMailMessageRead
import org.tenshu.mail.proxy.imap.ImapConnector
import org.tenshu.mail.proxy.imap.ImapTransport
import org.tenshu.mail.test.TestClock
import org.tenshu.mail.test.createMailProxy
import org.tenshu.mail.test.environmentFor
import org.tenshu.mail.test.mailMessages
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Gmail's side of the changes on the server (`mail-private-email-service.md` §3.11 *Changes on the
 * server*): a message keeps its `X-GM-MSGID` across All Mail, Trash and Spam, so a message gone from
 * one mailbox may be held by another. Against [FakeGmail], an IMAP server with Gmail's extensions.
 */
class MailAccountGmailMirrorTest {

    private val gmail = FakeGmail()

    private inner class Device(scope: CoroutineScope) {
        val proxy = createMailProxy(
            coroutineScope = scope,
            clock = TestClock(System.currentTimeMillis()),
            attachments = MailAttachmentStore(fileDatabase = InMemoryFileDatabase()),
            accounts = MailAccountComponents(
                connector = gmail,
                secrets = InMemorySecureStorageDelegate(),
                deviceId = { "device-a" },
                gate = MailSyncGate(),
            ),
        )

        suspend fun service(): MailService = environmentFor(proxy).getService(MailService.ID)

        suspend fun add() {
            val result = service().addMailAccount("ann@gmail.com", "127.0.0.1", 1143, MailAccount.Security.NONE, "ann@gmail.com", "app password")
            assertTrue(result is TResult.Success<*>, "addMailAccount failed: $result")
        }

        suspend fun mirror() {
            assertTrue(service().mirrorMailAccounts() is TResult.Success<*>)
        }

        fun folders(): Map<String, String> = proxy.mailMessages().associate { it.subject.get() to it.folder.get() }
    }

    @Test
    fun aMessageTrashedOnGmail_movesToTrash_evenWhenAllMailIsFoundToHaveLostItARunLater() = runTest {
        gmail.add(ALL_MAIL, "Lunch", gmailId = 100, labels = listOf("\\Inbox"))
        val device = Device(backgroundScope)
        device.add()
        device.mirror()
        assertEquals(mapOf("Lunch" to MailFolder.INBOX), device.folders())

        // Trashed while a run was between All Mail and Trash: Trash has it, All Mail still lists it.
        gmail.add(TRASH, "Lunch", gmailId = 100, labels = emptyList())
        device.mirror()
        assertEquals(mapOf("Lunch" to MailFolder.TRASH), device.folders())

        // The next run finds All Mail lost it, and Trash has nothing new: the row is still Trash's.
        gmail.remove(ALL_MAIL, gmailId = 100)
        device.mirror()
        assertEquals(mapOf("Lunch" to MailFolder.TRASH), device.folders())

        // Emptied from Trash on Gmail: gone from Mail.
        gmail.remove(TRASH, gmailId = 100)
        device.mirror()
        assertEquals(emptyMap(), device.folders())
    }

    @Test
    fun aMessageTrashedAndRestoredOnGmail_followsBothWays() = runTest {
        gmail.add(ALL_MAIL, "Lunch", gmailId = 100, labels = listOf("\\Inbox"))
        val device = Device(backgroundScope)
        device.add()
        device.mirror()

        gmail.remove(ALL_MAIL, gmailId = 100)
        gmail.add(TRASH, "Lunch", gmailId = 100, labels = emptyList())
        device.mirror()
        assertEquals(mapOf("Lunch" to MailFolder.TRASH), device.folders())

        gmail.remove(TRASH, gmailId = 100)
        gmail.add(ALL_MAIL, "Lunch", gmailId = 100, labels = listOf("\\Inbox"))
        device.mirror()
        assertEquals(mapOf("Lunch" to MailFolder.INBOX), device.folders())
    }

    @Test
    fun archivingOnGmail_movesTheRowToArchive() = runTest {
        gmail.add(ALL_MAIL, "Lunch", gmailId = 100, labels = listOf("\\Inbox"))
        val device = Device(backgroundScope)
        device.add()
        device.mirror()

        gmail.relabel(ALL_MAIL, gmailId = 100, labels = emptyList())
        device.mirror()

        assertEquals(mapOf("Lunch" to MailFolder.ARCHIVE), device.folders())
    }

    @Test
    fun aMailboxWithoutACount_isNeverReadAsEmpty() = runTest {
        gmail.add(ALL_MAIL, "Lunch", gmailId = 100, labels = listOf("\\Inbox"))
        val device = Device(backgroundScope)
        device.add()
        device.mirror()

        gmail.omitExists = true
        device.mirror()

        assertEquals(mapOf("Lunch" to MailFolder.INBOX), device.folders())
    }

    // ── Mail's own changes, made on Gmail ───────────────────────────────────────────────

    private suspend fun Device.idOf(subject: String): String = proxy.mailMessages().single { it.subject.get() == subject }.messageId.get()

    @Test
    fun archivedAndBackInMail_takesGmailsInboxLabelOffAndOn() = runTest {
        gmail.add(ALL_MAIL, "Lunch", gmailId = 100, labels = listOf("\\Inbox"))
        val device = Device(backgroundScope)
        device.add()
        device.mirror()
        val id = device.idOf("Lunch")

        device.service().moveMailMessage(id, MailFolder.ARCHIVE)
        device.mirror()
        assertEquals(emptyList(), gmail.messagesIn(ALL_MAIL).single().labels)
        device.mirror()
        assertEquals(mapOf("Lunch" to MailFolder.ARCHIVE), device.folders())

        device.service().moveMailMessage(id, MailFolder.INBOX)
        device.mirror()
        device.mirror()
        assertEquals(listOf("\\Inbox"), gmail.messagesIn(ALL_MAIL).single().labels)
        assertEquals(mapOf("Lunch" to MailFolder.INBOX), device.folders())
    }

    @Test
    fun trashedInMail_movesToGmailsTrash_andTheRowStaysThere() = runTest {
        gmail.add(ALL_MAIL, "Lunch", gmailId = 100, labels = listOf("\\Inbox"))
        val device = Device(backgroundScope)
        device.add()
        device.mirror()
        val id = device.idOf("Lunch")

        device.service().moveMailMessage(id, MailFolder.TRASH)
        device.mirror()
        device.mirror()

        assertTrue(gmail.messagesIn(ALL_MAIL).isEmpty())
        assertEquals(1, gmail.messagesIn(TRASH).size)
        assertEquals(listOf(id), device.proxy.mailMessages().map { it.messageId.get() })
        assertEquals(mapOf("Lunch" to MailFolder.TRASH), device.folders())
    }

    @Test
    fun notSpamInMail_movesItOutOfGmailsSpamIntoTheInbox() = runTest {
        gmail.add(SPAM, "Offer", gmailId = 200, labels = emptyList())
        val device = Device(backgroundScope)
        device.add()
        device.mirror()
        assertEquals(mapOf("Offer" to MailFolder.SPAM), device.folders())

        device.service().moveMailMessage(device.idOf("Offer"), MailFolder.INBOX)
        device.mirror()
        device.mirror()

        assertTrue(gmail.messagesIn(SPAM).isEmpty())
        assertEquals(listOf("\\Inbox"), gmail.messagesIn(ALL_MAIL).single().labels)
        assertEquals(mapOf("Offer" to MailFolder.INBOX), device.folders())
    }

    @Test
    fun deletedForGoodInMail_isGoneFromGmail_notLeftInItsTrash() = runTest {
        gmail.add(ALL_MAIL, "Lunch", gmailId = 100, labels = listOf("\\Inbox"))
        val device = Device(backgroundScope)
        device.add()
        device.mirror()

        device.service().deleteMailMessage(device.idOf("Lunch"))
        device.mirror()
        device.mirror()

        assertTrue(gmail.messagesIn(ALL_MAIL).isEmpty())
        assertTrue(gmail.messagesIn(TRASH).isEmpty())
        assertEquals(emptyMap(), device.folders())
    }

    @Test
    fun readAndStarredInMail_areGmailsFlags() = runTest {
        gmail.add(ALL_MAIL, "Lunch", gmailId = 100, labels = listOf("\\Inbox"))
        val device = Device(backgroundScope)
        device.add()
        device.mirror()
        val id = device.idOf("Lunch")

        device.service().setMailMessageRead(listOf(id), read = true)
        device.service().applyMailLabel(id, MailLabel.STARRED)
        device.mirror()

        assertEquals(setOf("\\Seen", "\\Flagged"), gmail.messagesIn(ALL_MAIL).single().flags)
    }

    companion object {
        const val ALL_MAIL = "[Gmail]/All Mail"
        const val TRASH = "[Gmail]/Trash"
        const val SPAM = "[Gmail]/Spam"
    }
}

/**
 * Just enough of Gmail's IMAP for the mirror: login, `LIST`, `EXAMINE`, `UID FETCH` with
 * `X-GM-MSGID` and `X-GM-LABELS`, and `BODY.PEEK[]`. Each mailbox gives its messages new UIDs, as
 * Gmail does when a message comes into it.
 */
private class FakeGmail : ImapConnector {
    class Message(val uid: Long, val subject: String, val gmailId: Long, var labels: List<String>, var flags: Set<String> = emptySet())

    private val mailboxes = linkedMapOf(
        "INBOX" to mutableListOf<Message>(),
        MailAccountGmailMirrorTest.ALL_MAIL to mutableListOf(),
        MailAccountGmailMirrorTest.SPAM to mutableListOf(),
        MailAccountGmailMirrorTest.TRASH to mutableListOf(),
    )
    private val attributes = mapOf(
        MailAccountGmailMirrorTest.ALL_MAIL to "\\All",
        MailAccountGmailMirrorTest.SPAM to "\\Junk",
        MailAccountGmailMirrorTest.TRASH to "\\Trash",
    )
    private val nextUid = mutableMapOf<String, Long>()

    /** The server leaves out `* n EXISTS`, as a broken proxy might. */
    var omitExists = false

    fun add(mailbox: String, subject: String, gmailId: Long, labels: List<String>) {
        val uid = nextUid.getOrElse(mailbox) { 1L }
        nextUid[mailbox] = uid + 1
        mailboxes.getValue(mailbox) += Message(uid, subject, gmailId, labels)
    }

    fun remove(mailbox: String, gmailId: Long) {
        assertTrue(mailboxes.getValue(mailbox).removeAll { it.gmailId == gmailId })
    }

    fun relabel(mailbox: String, gmailId: Long, labels: List<String>) {
        mailboxes.getValue(mailbox).single { it.gmailId == gmailId }.labels = labels
    }

    /** The messages [mailbox] has now. */
    fun messagesIn(mailbox: String): List<Message> = mailboxes.getValue(mailbox).toList()

    override suspend fun connect(host: String, port: Int, security: org.tenshu.mail.proxy.imap.ImapSecurity): ImapTransport = Session()

    private fun raw(m: Message) =
        "From: Bob <bob@example.org>\r\nTo: ann@gmail.com\r\nSubject: ${m.subject}\r\nDate: Thu, 10 Dec 2026 17:53:58 +0100\r\n" +
            "Message-ID: <${m.gmailId}@example.org>\r\nContent-Type: text/plain\r\n\r\nbody\r\n"

    private inner class Session : ImapTransport {
        private var out = "* OK [CAPABILITY IMAP4rev1 X-GM-EXT-1 MOVE UIDPLUS] Gimap ready\r\n".encodeToByteArray()
        private var position = 0
        private var selected: String? = null

        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (position >= out.size) return -1
            val count = minOf(length, out.size - position)
            out.copyInto(into, offset, position, position + count)
            position += count
            return count
        }

        override suspend fun write(bytes: ByteArray) {
            for (line in bytes.decodeToString().split("\r\n").filter { it.isNotBlank() }) respond(line)
        }

        override suspend fun startTls() = Unit

        override fun close() = Unit

        private fun send(text: String) {
            out = out.copyOfRange(position, out.size) + text.encodeToByteArray()
            position = 0
        }

        private fun respond(line: String) {
            val tag = line.substringBefore(' ')
            val command = line.substringAfter(' ')
            val word = command.substringBefore(' ').uppercase()
            when {
                word == "LOGIN" -> send("$tag OK [CAPABILITY IMAP4rev1 X-GM-EXT-1 MOVE UIDPLUS] in\r\n")
                word == "CAPABILITY" -> send("* CAPABILITY IMAP4rev1 X-GM-EXT-1 MOVE UIDPLUS\r\n$tag OK\r\n")
                word == "LIST" -> send(
                    mailboxes.keys.joinToString("") { name -> "* LIST (\\HasNoChildren${attributes[name]?.let { " $it" } ?: ""}) \"/\" \"$name\"\r\n" } +
                        "$tag OK\r\n"
                )
                word == "EXAMINE" || word == "SELECT" -> {
                    val name = command.substringAfter(' ').trim('"')
                    selected = name
                    val box = mailboxes.getValue(name)
                    val count = if (omitExists) "" else "* ${box.size} EXISTS\r\n"
                    send("$count* OK [UIDVALIDITY 1]\r\n* OK [UIDNEXT ${nextUid.getOrElse(name) { 1L }}]\r\n$tag OK [READ-ONLY]\r\n")
                }
                command.startsWith("UID FETCH ") -> fetch(tag, command.removePrefix("UID FETCH "))
                command.startsWith("UID STORE ") -> store(tag, command.removePrefix("UID STORE "))
                command.startsWith("UID MOVE ") -> move(tag, command.removePrefix("UID MOVE "))
                command.startsWith("UID EXPUNGE ") -> {
                    val uids = uidsOf(command.removePrefix("UID EXPUNGE "))
                    mailboxes.getValue(selected!!).removeAll { it.uid in uids && "\\Deleted" in it.flags }
                    send("$tag OK\r\n")
                }
                word == "LOGOUT" -> send("* BYE\r\n$tag OK\r\n")
                else -> send("$tag BAD unknown\r\n")
            }
        }

        private fun uidsOf(set: String): Set<Long> = set.split(',').flatMap { part ->
            val from = part.substringBefore(':').toLong()
            (from..part.substringAfter(':', part).toLong()).toList()
        }.toSet()

        /** `UID STORE set ±FLAGS.SILENT (…)` and `±X-GM-LABELS (…)`. */
        private fun store(tag: String, rest: String) {
            val uids = uidsOf(rest.substringBefore(' '))
            val item = rest.substringAfter(' ').substringBefore(' ')
            val values = rest.substringAfter('(').substringBefore(')').split(' ').filter { it.isNotEmpty() }
            for (m in mailboxes.getValue(selected!!).filter { it.uid in uids }) {
                val add = item.startsWith("+")
                if ("X-GM-LABELS" in item) {
                    m.labels = if (add) (m.labels + values).distinct() else m.labels - values.toSet()
                } else {
                    m.flags = if (add) m.flags + values else m.flags - values.toSet()
                }
            }
            send("$tag OK\r\n")
        }

        /**
         * `UID MOVE set mailbox`, as Gmail does it: a message moved to Inbox lands in All Mail with
         * the Inbox label, one moved to Trash or Spam leaves All Mail. Says the new UIDs (`COPYUID`).
         */
        private fun move(tag: String, rest: String) {
            val uids = uidsOf(rest.substringBefore(' '))
            val name = rest.substringAfter(' ').trim('"')
            val target = if (name == "INBOX") MailAccountGmailMirrorTest.ALL_MAIL else name
            val moving = mailboxes.getValue(selected!!).filter { it.uid in uids }
            mailboxes.getValue(selected!!).removeAll { it in moving }
            val placed = moving.map { m ->
                val uid = nextUid.getOrElse(target) { 1L }
                nextUid[target] = uid + 1
                mailboxes.getValue(target) += Message(uid, m.subject, m.gmailId, if (name == "INBOX") listOf("\\Inbox") else m.labels, m.flags)
                m.uid to uid
            }
            val code = if (placed.isEmpty()) "" else "* OK [COPYUID 1 ${placed.joinToString(",") { "${it.first}" }} ${placed.joinToString(",") { "${it.second}" }}]\r\n"
            send("$code$tag OK\r\n")
        }

        private fun fetch(tag: String, rest: String) {
            val box = mailboxes.getValue(selected!!)
            val range = rest.substringBefore(' ')
            val from = range.substringBefore(':').toLong()
            val to = range.substringAfter(':', range).let { if (it == "*") Long.MAX_VALUE else it.toLong() }
            var hits = box.withIndex().filter { (_, m) -> m.uid in from..to }
            // `n:*` names the newest message even when its UID is below `n` (RFC 3501 §6.4.8).
            if (hits.isEmpty() && to == Long.MAX_VALUE && box.isNotEmpty()) hits = listOf(box.withIndex().last())
            val text = StringBuilder()
            for ((index, m) in hits) {
                val seq = index + 1
                if ("BODY.PEEK[]" in rest) {
                    val bytes = raw(m)
                    text.append("* $seq FETCH (UID ${m.uid} BODY[] {${bytes.length}}\r\n$bytes)\r\n")
                } else if (rest.endsWith("(UID)")) {
                    text.append("* $seq FETCH (UID ${m.uid})\r\n")
                } else {
                    text.append(
                        "* $seq FETCH (UID ${m.uid} FLAGS (${m.flags.joinToString(" ")}) RFC822.SIZE ${raw(m).length} INTERNALDATE \"10-Dec-2026 17:53:58 +0100\" " +
                            "X-GM-MSGID ${m.gmailId} X-GM-LABELS (${m.labels.joinToString(" ")}))\r\n"
                    )
                }
            }
            send("$text$tag OK\r\n")
        }
    }
}
