package app.tenshu.mail

import app.tenshu.mail.model.MailAccountSetup
import app.tenshu.mail.model.MailAccountSetups
import app.tenshu.mail.model.MailProvider
import app.tenshu.mail.model.MailDiscovery
import app.tenshu.mail.model.MailSendingSetup
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.tenshu.mail.MailAccount

class MailAccountSetupsTest {
    @Test
    fun anAddressNamesItsProvider_andEachListedRowSaysWhatToDo() {
        assertEquals(MailProvider.GOOGLE, MailProvider.of(" Ann@GMail.com "))
        assertEquals(MailProvider.YAHOO, MailProvider.of("ann@ymail.com"))
        assertEquals(MailProvider.AOL, MailProvider.of("ann@aol.com"))
        assertEquals(MailProvider.MICROSOFT, MailProvider.of("ann@hotmail.de"))
        assertEquals(null, MailProvider.of("ann@example.org"))
        assertEquals(null, MailProvider.of("ann"))
        assertEquals(MailProvider.OTHER, MailProvider.listed.last())
        // Every row but Other and Microsoft's leads somewhere the user can do the step.
        MailProvider.listed.filter { it.way != MailProvider.Way.PASSWORD && it.way != MailProvider.Way.NOT_YET }.forEach {
            assertTrue(it.helpUrl!!.startsWith("https://"), "$it")
            assertTrue(it.domains.isNotEmpty(), "$it")
        }
        // An app-password provider's servers are known, sending too.
        assertEquals("imap.aol.com", MailAccountSetups.guess("ann@aol.com").host)
        assertEquals("smtp.mail.yahoo.com", MailAccountSetups.guessSending("ann@rocketmail.com").host)
        assertTrue(MailAccountSetups.wantsAppPassword("ann@icloud.com"))
        assertFalse(MailAccountSetups.wantsAppPassword("ann@gmx.de"))
        // A company's own domain under a provider's row: that provider's servers; a known domain wins.
        assertEquals("imap.mail.me.com", MailAccountSetups.guess("ann@family.example", MailProvider.ICLOUD).host)
        assertEquals("smtp.mail.me.com", MailAccountSetups.guessSending("ann@family.example", MailProvider.ICLOUD).host)
        assertEquals("imap.gmx.net", MailAccountSetups.guess("ann@gmx.de", MailProvider.GOOGLE).host)
        assertEquals("imap.family.example", MailAccountSetups.guess("ann@family.example", MailProvider.OTHER).host)
    }

    @Test
    fun controlsAnswerIsRead_andUsedOnlyForItsOwnDomain() {
        val found = MailDiscovery.parse("Family.Example", "imap=mail.family.example:993:TLS\nsmtp=mail.family.example:587:STARTTLS\nuser=local-part\nsource=autoconfig")!!
        assertEquals("family.example", found.domain)
        assertEquals(MailSendingSetup("mail.family.example", 993, MailAccount.Security.TLS), found.incoming)
        val setup = MailAccountSetups.guess("ann@family.example", null, found)
        assertEquals(listOf("mail.family.example", "ann", "mail.family.example"), listOf(setup.host, setup.username, setup.sending?.host))
        // A typo fixed since: the answer was for another domain.
        assertEquals("imap.family.example.org", MailAccountSetups.guess("ann@family.example.org", null, found).host)
        // MX naming Google: Google's servers; a built-in domain is never overridden.
        val google = MailDiscovery.parse("co.example", "provider=google\nimap=imap.gmail.com:993:TLS\nsource=mx")!!
        assertEquals(MailProvider.GOOGLE, google.provider)
        assertEquals("smtp.gmail.com", MailAccountSetups.guess("ann@co.example", null, google).sending?.host)
        assertEquals(MailProvider.MICROSOFT, MailDiscovery.parse("firm.example", "provider=microsoft\nsource=mx")!!.provider)
        assertEquals(null, MailDiscovery.parse("x.example", ""))
        assertEquals(null, MailDiscovery.parse("x.example", "not-supported"))
        assertEquals(null, MailDiscovery.parse("x.example", "imap=broken\nsource=autoconfig"))
    }

    @Test
    fun knownProvidersAreFilledIn_andOthersGuessed() {
        assertEquals("imap.gmail.com", MailAccountSetups.guess("Ann@GMail.com").host)
        assertEquals("imap.example.org", MailAccountSetups.guess(" ann@example.org ").host)
        assertEquals("ann@example.org", MailAccountSetups.guess(" ann@example.org ").username)
        assertEquals("", MailAccountSetups.guess("ann").host)
    }

    @Test
    fun microsoftsDomainsAreNeverComplete() {
        assertTrue(MailAccountSetups.isMicrosoft("Ann@Outlook.com"))
        assertFalse(MailAccountSetups.guess("ann@hotmail.com").complete)
        assertFalse(MailAccountSetups.isMicrosoft("ann@example.org"))
    }

    @Test
    fun protonIsReadThroughBridgeOnThisComputer() {
        val setup = MailAccountSetups.guess("ann@proton.me")
        assertEquals(listOf("127.0.0.1", "1143", MailAccount.Security.NONE), listOf(setup.host, setup.port.toString(), setup.security))
        assertTrue(setup.complete)
        assertTrue(MailAccountSetups.isProton("ann@pm.me"))
        assertTrue(MailAccountSetups.wantsAppPassword("ann@gmail.com"))
        assertFalse(MailAccountSetups.wantsAppPassword("ann@proton.me"))
    }

    @Test
    fun noEncryptionIsCompleteOnlyForThisComputer() {
        val remote = MailAccountSetup("ann@example.org", "imap.example.org", 143, MailAccount.Security.NONE, "ann")
        assertFalse(remote.complete)
        assertTrue(remote.copy(host = "localhost").complete)
        assertTrue(remote.copy(host = "127.0.0.2").complete)
        assertTrue(remote.copy(host = "::1").complete)
        // The service takes a host without brackets.
        assertFalse(remote.copy(host = "[::1]").complete)
        assertFalse(remote.copy(host = "127.evil.example").complete)
        assertFalse(remote.copy(security = MailAccount.Security.TLS, port = 0).complete)
        assertFalse(remote.copy(security = MailAccount.Security.TLS, address = "nope").complete)
        assertTrue(remote.copy(security = MailAccount.Security.TLS).complete)
    }
}
