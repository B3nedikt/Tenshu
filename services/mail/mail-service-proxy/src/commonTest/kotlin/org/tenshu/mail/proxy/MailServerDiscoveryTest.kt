package org.tenshu.mail.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.mail.DiscoverMailServers.Answer
import org.tenshu.mail.MailAccount
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MailServerDiscoveryTest {

    private class FakeLookup(
        val mx: Map<String, List<String>> = emptyMap(),
        val srv: Map<String, List<SrvRecord>> = emptyMap(),
        val pages: Map<String, String> = emptyMap(),
    ) : MailServerLookup {
        val asked = mutableListOf<String>()
        override suspend fun mx(domain: String): List<String> { asked += "mx:$domain"; return mx[domain].orEmpty() }
        override suspend fun srv(name: String): List<SrvRecord> { asked += "srv:$name"; return srv[name].orEmpty() }
        override suspend fun fetch(httpsUrl: String, maxBytes: Int): String? { asked += httpsUrl; return pages[httpsUrl] }
    }

    private val autoconfig = """
        <?xml version="1.0"?>
        <clientConfig version="1.1">
          <emailProvider id="example.org">
            <incomingServer type="pop3"><hostname>pop.example.org</hostname><port>995</port><socketType>SSL</socketType></incomingServer>
            <incomingServer type="imap">
              <hostname>mail.example.org</hostname>
              <port>993</port>
              <socketType>SSL</socketType>
              <username>%EMAILLOCALPART%</username>
            </incomingServer>
            <outgoingServer type="smtp">
              <hostname>mail.example.org</hostname>
              <port>587</port>
              <socketType>STARTTLS</socketType>
            </outgoingServer>
          </emailProvider>
        </clientConfig>
    """.trimIndent()

    @Test
    fun aCompanyDomainOnGoogleWorkspaceIsGooglesByItsMx() = runTest {
        val lookup = FakeLookup(mx = mapOf("company.example" to listOf("aspmx.l.google.com", "alt1.aspmx.l.google.com")))
        val found = MailServerDiscovery(lookup).find("Company.Example.")!!
        assertEquals(Answer.Providers.GOOGLE, found.provider)
        assertEquals(FoundServer("imap.gmail.com", 993, MailAccount.Security.TLS), found.imap)
        assertEquals(Answer.SOURCE_MX, found.source)
        // Found by MX: nothing else is asked.
        assertEquals(listOf("mx:company.example"), lookup.asked)
    }

    @Test
    fun onlyThePrimaryExchangerNamesTheProvider_andMicrosoftsNewNamesCount() = runTest {
        val gateway = FakeLookup(mx = mapOf("gated.example" to listOf("in.gateway.example", "aspmx.l.google.com")))
        assertNull(MailServerDiscovery(gateway).find("gated.example"))
        val dnssec = FakeLookup(mx = mapOf("new.example" to listOf("new-example.r-v1.mx.microsoft")))
        assertEquals(Answer.Providers.MICROSOFT, MailServerDiscovery(dnssec).find("new.example")!!.provider)
    }

    @Test
    fun microsoft365IsNamedButGivesNoServers() = runTest {
        val lookup = FakeLookup(mx = mapOf("firm.example" to listOf("firm-example.mail.protection.outlook.com")))
        val found = MailServerDiscovery(lookup).find("firm.example")!!
        assertEquals(Answer.Providers.MICROSOFT, found.provider)
        assertNull(found.imap)
        assertEquals("provider=microsoft\nsource=mx", found.encode())
    }

    @Test
    fun aDomainsOwnAutoconfigFileIsRead_imapNotPop() = runTest {
        val lookup = FakeLookup(
            mx = mapOf("example.org" to listOf("mx1.example.org")),
            pages = mapOf("https://example.org/.well-known/autoconfig/mail/config-v1.1.xml" to autoconfig),
        )
        val found = MailServerDiscovery(lookup).find("example.org")!!
        assertEquals(
            "imap=mail.example.org:993:${MailAccount.Security.TLS}\nsmtp=mail.example.org:587:${MailAccount.Security.STARTTLS}\nuser=local-part\nsource=autoconfig",
            found.encode(),
        )
        // ⚠ Only the domain is asked for: the address is never in a URL.
        assertTrue(lookup.asked.none { '@' in it || "emailaddress" in it }, "${lookup.asked}")
        assertEquals("https://autoconfig.example.org/mail/config-v1.1.xml", lookup.asked[1])
    }

    @Test
    fun anUnprotectedServerInAnAutoconfigFileIsNotOffered() {
        assertNull(MailServerDiscovery.parseAutoconfig(autoconfig.replace("<socketType>SSL</socketType>\n      <username>", "<socketType>plain</socketType>\n      <username>")))
        assertNull(MailServerDiscovery.parseAutoconfig("<html>not a config</html>"))
        assertNull(MailServerDiscovery.parseAutoconfig(autoconfig.replace("mail.example.org</hostname>\n      <port>993", "%EMAILDOMAIN%</hostname>\n      <port>993")))
    }

    @Test
    fun srvRecordsComeLast_andADotTargetMeansNone() = runTest {
        val lookup = FakeLookup(
            srv = mapOf(
                "_imaps._tcp.example.net" to listOf(SrvRecord(".", 0)),
                "_imap._tcp.example.net" to listOf(SrvRecord("imap.example.net.", 143)),
                "_submission._tcp.example.net" to listOf(SrvRecord("smtp.example.net", 587)),
            ),
        )
        val found = MailServerDiscovery(lookup).find("example.net")!!
        assertEquals(FoundServer("imap.example.net", 143, MailAccount.Security.STARTTLS), found.imap)
        assertEquals(FoundServer("smtp.example.net", 587, MailAccount.Security.STARTTLS), found.smtp)
        assertEquals(Answer.SOURCE_SRV, found.source)
    }

    @Test
    fun nothingFoundIsNull_andNoDomainAsksNothing() = runTest {
        val lookup = FakeLookup()
        assertNull(MailServerDiscovery(lookup).find("quiet.example"))
        assertNull(MailServerDiscovery(lookup).find("localhost"))
        assertNull(MailServerDiscovery(lookup).find("bad domain"))
        // No IMAP record: the sending ones are not asked for.
        assertEquals(5, lookup.asked.size, "${lookup.asked}")
    }
}
