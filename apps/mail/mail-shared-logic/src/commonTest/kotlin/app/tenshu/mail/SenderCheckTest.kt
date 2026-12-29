package app.tenshu.mail

import app.tenshu.mail.model.MailMessageDetail
import app.tenshu.mail.model.MailMessageSummary
import app.tenshu.mail.model.MailPerson
import app.tenshu.mail.model.SenderCheck
import app.tenshu.mail.model.senderCheckLine
import kotlin.test.Test
import kotlin.test.assertEquals
import org.tenshu.mail.MailSecurity

/** What the edge's results say about a sender (`mail-private-email-service.md` §3.10 *Spam and sender trust*). */
class SenderCheckTest {

    private fun check(spf: String, dkim: String, dmarc: String) =
        SenderCheck.of(MailSecurity.edgeResultsOf(MailSecurity.ofEdge(spf = spf, dkim = dkim, dmarc = dmarc, arc = "none")))

    private fun detail(sender: MailPerson, check: SenderCheck) = MailMessageDetail(
        summary = MailMessageSummary(
            messageId = "m", threadId = "t", own = false, sender = sender, recipients = emptyList(), subject = "", preview = "",
            atEpochMs = 1, folder = "INBOX", read = true, draft = false, attachmentCount = 0,
        ),
        body = "", attachments = emptyList(), outbox = emptyMap(), senderCheck = check,
    )

    @Test
    fun onlyADmarcPassVerifies() {
        assertEquals(SenderCheck.VERIFIED, check("fail", "fail", "pass"))
        assertEquals(SenderCheck.NOT_VERIFIED, check("pass", "pass", "none"), "SPF and DKIM passing unaligned verify nothing")
    }

    @Test
    fun aFailedCheckFails() {
        assertEquals(SenderCheck.FAILED, check("pass", "pass", "fail"))
        assertEquals(SenderCheck.FAILED, check("fail", "none", "none"), "no DMARC verdict, SPF failed and DKIM did not pass")
        assertEquals(SenderCheck.NOT_VERIFIED, check("fail", "pass", "none"), "a DKIM pass outweighs an SPF fail without DMARC")
        assertEquals(SenderCheck.NOT_VERIFIED, check("softfail", "none", "none"))
    }

    @Test
    fun mailThatDidNotComeThroughTheEdgeIsNotChecked() {
        for (security in listOf(MailSecurity.LOCAL, MailSecurity.CONTACT_SEALED, MailSecurity.IMPORTED, "")) {
            assertEquals(SenderCheck.NONE, SenderCheck.of(MailSecurity.edgeResultsOf(security)), security)
        }
    }

    /** ⚠⚠ The display name is the sender's own words: no line about the check may carry it. */
    @Test
    fun theLine_namesTheDomainOrTheAddress_neverTheDisplayName() {
        fun names(check: SenderCheck, address: String): Pair<SenderCheck, String> =
            detail(MailPerson("", address, "ceo@bank.example"), check).senderCheckLine().let { it.check to it.names }
        assertEquals(SenderCheck.VERIFIED to "evil.example", names(SenderCheck.VERIFIED, "mallory@evil.example"))
        assertEquals(SenderCheck.FAILED to "mallory@evil.example", names(SenderCheck.FAILED, "mallory@evil.example"))
        assertEquals(SenderCheck.NOT_VERIFIED to "", names(SenderCheck.NOT_VERIFIED, "mallory@evil.example"))
        assertEquals(SenderCheck.NOT_VERIFIED to "", names(SenderCheck.VERIFIED, ""), "a pass with no domain to name")
        assertEquals(SenderCheck.VERIFIED to "evil.example", names(SenderCheck.VERIFIED, "a@evil\u202E.example"), "a bidi override")
    }
}
