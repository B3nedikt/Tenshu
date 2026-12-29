package org.tenshu.mail.proxy.impl

import org.tenshu.mail.MailFolder
import org.tenshu.mail.common.accountMailMessageId
import org.tenshu.mail.proxy.imap.ImapDates
import org.tenshu.mail.proxy.imap.ImapMailbox
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/** The pure parts of the account mirror (`mail-private-email-service.md` §3.11). */
class MailAccountMirrorUnitTest {
    private fun box(name: String, vararg attributes: String) = ImapMailbox(name, "/", attributes.toSet())

    private fun folder(box: ImapMailbox, gmail: Boolean = false, allMail: Boolean = gmail) =
        MailAccountMirror.folderOf(box, gmail, allMail)

    @Test
    fun mailboxesMapBySpecialUse_elseByName() {
        assertEquals(MailFolder.INBOX, folder(box("INBOX")))
        assertEquals(MailFolder.SENT, folder(box("Whatever", "\\Sent")))
        assertEquals(MailFolder.SENT, folder(box("Gesendet")))
        assertEquals(MailFolder.TRASH, folder(box("Papierkorb")))
        assertEquals(MailFolder.SPAM, folder(box("Junk")))
        assertEquals(MailFolder.ARCHIVE, folder(box("Projects/Tenshu")))
        assertNull(folder(box("Drafts")))
        assertNull(folder(box("Starred", "\\Flagged")))
        assertNull(folder(box("Parent", "\\Noselect")))
    }

    @Test
    fun protonBridgesLabelsAreNotCopiesOfMail() {
        assertNull(folder(box("Labels/Receipts")))
        assertEquals(MailFolder.ARCHIVE, folder(box("Folders/Receipts")))
    }

    @Test
    fun gmailMirrorsAllMail_orInboxAndSentWhenAllMailIsHidden() {
        assertEquals(MailAccountMirror.GMAIL_ALL_MAIL, folder(box("[Gmail]/All Mail", "\\All"), gmail = true))
        assertNull(folder(box("INBOX"), gmail = true))
        assertNull(folder(box("[Gmail]/Sent Mail", "\\Sent"), gmail = true))
        assertNull(folder(box("Receipts"), gmail = true))
        assertEquals(MailFolder.SPAM, folder(box("[Gmail]/Spam", "\\Junk"), gmail = true))

        assertEquals(MailFolder.INBOX, folder(box("INBOX"), gmail = true, allMail = false))
        assertEquals(MailFolder.SENT, folder(box("[Gmail]/Sent Mail", "\\Sent"), gmail = true, allMail = false))
        assertNull(folder(box("Receipts"), gmail = true, allMail = false))
    }

    @Test
    fun theStateSurvivesItsOwnEncoding() {
        val state = MailAccountState()
        state.mailboxes["Grüße/Ordner"] = MailAccountState.Mailbox(uidValidity = 7, top = 40, bottom = 3).also {
            it.seen[5] = MailAccountState.Bits.SEEN or MailAccountState.Bits.FLAGGED
            it.seen[39] = MailAccountState.Bits.SKIPPED
        }
        val back = MailAccountState.decode(state.encode()).mailboxes.getValue("Grüße/Ordner")
        assertEquals(listOf(7L, 40L, 3L), listOf(back.uidValidity, back.top, back.bottom))
        assertEquals(state.mailboxes.getValue("Grüße/Ordner").seen, back.seen)
        assertEquals(emptyMap(), MailAccountState.decode("not a state".encodeToByteArray()).mailboxes)
    }

    @Test
    fun theStateKeepsWhatAChangeOnTheServerIsFoundBy() {
        val state = MailAccountState()
        state.mailboxes["[Gmail]/All Mail"] = MailAccountState.Mailbox(uidValidity = 1, top = 9, bottom = 1, exists = 4).also {
            it.seen[3] = MailAccountState.Bits.of(seen = true, flagged = false, folder = MailFolder.INBOX)
            it.gmailIds[3] = "1789"
        }
        val back = MailAccountState.decode(state.encode()).mailboxes.getValue("[Gmail]/All Mail")
        assertEquals(4L, back.exists)
        assertEquals(mapOf(3L to "1789"), back.gmailIds)
        assertEquals(MailFolder.INBOX, MailAccountState.Bits.folderOf(back.seen.getValue(3)))
        assertEquals(null, MailAccountState.Bits.folderOf(MailAccountState.Bits.SEEN), "a run before folders were kept placed nothing")
    }

    @Test
    fun theStateKeepsWhatWasSentUntilItsCopyIsRead() {
        val state = MailAccountState()
        state.mailboxes["Sent"] = MailAccountState.Mailbox(uidValidity = 3, top = 9, bottom = 1).also { it.aliases[9] = "m-0a1b" }
        state.awaited["m-0a1b@example.com"] = MailAccountState.Awaited("m-0a1b", 1_797_614_760_000L, "m-0a1b@example.com")

        val back = MailAccountState.decode(state.encode())
        val awaited = back.awaitedFor("m-0a1b")
        assertEquals("m-0a1b@example.com", awaited?.messageIdHeader)
        assertEquals(1_797_614_760_000L, awaited?.sentAtEpochMs)
        assertEquals("m-0a1b", back.mailboxes.getValue("Sent").aliases[9], "a draft's id is an alias too")
        // A state written before Mail sent from accounts is read, with nothing awaited.
        val three = "tenshu-mail-account-state 3\nM 7 40 3 12 ${"INBOX".encodeToByteArray().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }}\n".encodeToByteArray()
        val old = MailAccountState.decode(three)
        assertEquals(setOf("INBOX"), old.mailboxes.keys)
        assertEquals(emptyMap(), old.awaited)
    }

    @Test
    fun aStateFromTheFirstVersionIsRead_withItsCountUnknown() {
        val name = "INBOX".encodeToByteArray().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
        val back = MailAccountState.decode("tenshu-mail-account-state 1\nM 7 40 3 $name\n5 1\n".encodeToByteArray()).mailboxes.getValue("INBOX")
        assertEquals(listOf(7L, 40L, 3L, -1L), listOf(back.uidValidity, back.top, back.bottom, back.exists))
        assertEquals(mapOf(5L to MailAccountState.Bits.SEEN), back.seen)
    }

    @Test
    fun idsSayWhereTheServerKeepsAMessage() {
        val a = accountMailMessageId("00112233aabbccdd", "INBOX", 1, 5, null)
        assertEquals(a, accountMailMessageId("00112233aabbccdd", "INBOX", 1, 5, null))
        assertNotEquals(a, accountMailMessageId("00112233aabbccdd", "INBOX", 2, 5, null))
        assertNotEquals(a, accountMailMessageId("ffffffffffffffff", "INBOX", 1, 5, null))
        // Gmail's own id names the message wherever it is.
        assertEquals(
            accountMailMessageId("00112233aabbccdd", "INBOX", 1, 5, "1789"),
            accountMailMessageId("00112233aabbccdd", "[Gmail]/Sent Mail", 9, 77, "1789"),
        )
    }

    @Test
    fun internalDatesParseStrictly() {
        assertEquals(1_765_385_638_000L, ImapDates.parse("10-Dec-2025 17:53:58 +0100"))
        assertNull(ImapDates.parse("yesterday"))
    }
}
