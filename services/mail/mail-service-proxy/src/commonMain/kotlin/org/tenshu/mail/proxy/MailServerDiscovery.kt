package org.tenshu.mail.proxy

import org.tenshu.mail.DiscoverMailServers.Answer
import org.tenshu.mail.MailAccount
import kotlinx.coroutines.withTimeoutOrNull
import org.tenshu.mail.proxy.impl.isMailHost

/**
 * What finding a domain's mail servers asks of the platform: DNS and one HTTPS read. Each answers
 * empty, or `null`, on any failure: a lookup that fails only means the next one is tried.
 *
 * ⚠ The only platform part of discovery: on iOS the Mail app runs this proxy code in its own
 * process (route 1), so an iOS lookup there is all iOS needs, with no Control app installed.
 */
interface MailServerLookup {
    /** The domain's MX hosts, lowercase, without the trailing dot; best preference first. */
    suspend fun mx(domain: String): List<String>

    /** The `SRV` records under [name] (`_imaps._tcp.<domain>`), best priority first. */
    suspend fun srv(name: String): List<SrvRecord>

    /** The body of [httpsUrl], at most [maxBytes], or `null`. ⚠ HTTPS only, and never a redirect off it. */
    suspend fun fetch(httpsUrl: String, maxBytes: Int): String?
}

data class SrvRecord(val host: String, val port: Int)

/** One server found: where, and how its connection is protected. */
data class FoundServer(val host: String, val port: Int, val security: String)

/** What [MailServerDiscovery.find] found: any part may be absent. */
data class FoundServers(
    val provider: String? = null,
    val imap: FoundServer? = null,
    val smtp: FoundServer? = null,
    val user: String? = null,
    val source: String,
) {
    /** The operation's answer (`DiscoverMailServers.Answer`). */
    fun encode(): String = buildList {
        provider?.let { add("${Answer.PROVIDER}=$it") }
        imap?.let { add("${Answer.IMAP}=${it.host}:${it.port}:${it.security}") }
        smtp?.let { add("${Answer.SMTP}=${it.host}:${it.port}:${it.security}") }
        user?.let { add("${Answer.USER}=$it") }
        add("${Answer.SOURCE}=$source")
    }.joinToString("\n")
}

/**
 * Finds the servers for a domain (`mail-private-email-service.md` §3.11 *Adding the accounts people
 * have, free first*, step 2). In order, the first that answers wins:
 *
 * 1. **MX**: a domain whose mail Google, Microsoft, iCloud or Fastmail holds is that provider's,
 *    whatever its name. This is what catches a company's own domain on Google Workspace or
 *    Microsoft 365, which a guessed `imap.<domain>` never reaches.
 * 2. **The domain's own autoconfig file** (Thunderbird's format), at `autoconfig.<domain>` and then
 *    under the domain's `.well-known`. ⚠ The address is never sent, only asked for by the domain.
 * 3. **RFC 6186 `SRV` records**.
 *
 * ⚠ What the domain answers is the domain owner's word, as a guessed `imap.<domain>` is: the user
 * sees the server before signing in, and a server without TLS is never offered unless it is this
 * computer, as the IMAP client allows.
 */
class MailServerDiscovery(private val lookup: MailServerLookup) {

    /** ⚠ Bounded by [TOTAL_TIMEOUT_MS] as a whole: an unreachable resolver answers nothing, not never. */
    suspend fun find(domain: String): FoundServers? {
        val d = domain.trim().trimEnd('.').lowercase()
        if (!isMailHost(d) || '.' !in d) return null
        return withTimeoutOrNull(TOTAL_TIMEOUT_MS) { fromMx(d) ?: fromAutoconfig(d) ?: fromSrv(d) }
    }

    private suspend fun fromMx(domain: String): FoundServers? {
        // ⚠ The primary exchanger only: a gateway in front of the mail (a filtering service) with a
        // provider as backup is not that provider's.
        val host = lookup.mx(domain).firstOrNull() ?: return null
        val provider = MX_PROVIDERS.firstOrNull { (suffixes, _) -> suffixes.any { host == it.trimStart('.') || host.endsWith(it) } }?.second
            ?: return null
        val servers = PROVIDER_SERVERS[provider]
        return FoundServers(provider = provider, imap = servers?.first, smtp = servers?.second, source = Answer.SOURCE_MX)
    }

    private suspend fun fromAutoconfig(domain: String): FoundServers? {
        for (url in listOf(
            "https://autoconfig.$domain/mail/config-v1.1.xml",
            "https://$domain/.well-known/autoconfig/mail/config-v1.1.xml",
        )) {
            val body = lookup.fetch(url, MAX_AUTOCONFIG_BYTES) ?: continue
            parseAutoconfig(body)?.let { return it }
        }
        return null
    }

    private suspend fun fromSrv(domain: String): FoundServers? {
        val imap = srvServer("_imaps._tcp.$domain", MailAccount.Security.TLS)
            ?: srvServer("_imap._tcp.$domain", MailAccount.Security.STARTTLS)
            ?: return null
        val smtp = srvServer("_submissions._tcp.$domain", MailAccount.Security.TLS)
            ?: srvServer("_submission._tcp.$domain", MailAccount.Security.STARTTLS)
        return FoundServers(imap = imap, smtp = smtp, source = Answer.SOURCE_SRV)
    }

    private suspend fun srvServer(name: String, security: String): FoundServer? =
        lookup.srv(name).firstOrNull()
            // RFC 2782: a target of "." says the service is not offered at this domain.
            ?.takeIf { it.host.isNotEmpty() && it.host != "." && isMailHost(it.host) && it.port in 1..65_535 }
            ?.let { FoundServer(it.host.trimEnd('.').lowercase(), it.port, security) }

    companion object {
        /** A config file is a few hundred bytes; more is not one. */
        const val MAX_AUTOCONFIG_BYTES = 64 * 1024

        /** The whole search, every lookup together. */
        const val TOTAL_TIMEOUT_MS = 20_000L

        private val MX_PROVIDERS: List<Pair<List<String>, String>> = listOf(
            listOf(".google.com", ".googlemail.com") to Answer.Providers.GOOGLE,
            listOf(".outlook.com", ".mx.microsoft") to Answer.Providers.MICROSOFT,
            listOf(".mail.icloud.com") to Answer.Providers.ICLOUD,
            listOf(".messagingengine.com") to Answer.Providers.FASTMAIL,
        )

        /** Microsoft's has none: it takes no password, and Mail has no Microsoft sign-in yet. */
        private val PROVIDER_SERVERS: Map<String, Pair<FoundServer, FoundServer>> = mapOf(
            Answer.Providers.GOOGLE to (FoundServer("imap.gmail.com", 993, MailAccount.Security.TLS) to FoundServer("smtp.gmail.com", 465, MailAccount.Security.TLS)),
            Answer.Providers.ICLOUD to (FoundServer("imap.mail.me.com", 993, MailAccount.Security.TLS) to FoundServer("smtp.mail.me.com", 587, MailAccount.Security.STARTTLS)),
            Answer.Providers.FASTMAIL to (FoundServer("imap.fastmail.com", 993, MailAccount.Security.TLS) to FoundServer("smtp.fastmail.com", 465, MailAccount.Security.TLS)),
        )

        /**
         * Reads the first IMAP incoming and the first SMTP outgoing server of a Thunderbird
         * autoconfig file. Not a general XML reader: the format is flat and small, and anything
         * this does not recognise is left out rather than guessed.
         */
        fun parseAutoconfig(xml: String): FoundServers? {
            // ⚠ The user name from the same block as the server it is for.
            val imapBlock = servers(xml, "incomingServer", "imap").firstOrNull { server(it) != null } ?: return null
            val imap = server(imapBlock)!!
            val smtp = servers(xml, "outgoingServer", "smtp").firstNotNullOfOrNull(::server)
            val username = tag(imapBlock, "username")
            val user = when (username) {
                "%EMAILADDRESS%" -> Answer.USER_ADDRESS
                "%EMAILLOCALPART%" -> Answer.USER_LOCAL_PART
                else -> null
            }
            return FoundServers(imap = imap, smtp = smtp, user = user, source = Answer.SOURCE_AUTOCONFIG)
        }

        private fun servers(xml: String, element: String, type: String): List<String> =
            // `[\s\S]`, not `.` with DOT_MATCHES_ALL, which only the JVM has.
            Regex("""<$element\s+type\s*=\s*["']$type["']\s*>([\s\S]*?)</$element>""")
                .findAll(xml).map { it.groupValues[1] }.toList()

        private fun tag(block: String, name: String): String? =
            Regex("""<$name>\s*([^<]*?)\s*</$name>""").find(block)?.groupValues?.get(1)

        /** A server block as found, or `null` when it is incomplete or offers no protection. */
        private fun server(block: String): FoundServer? {
            val host = tag(block, "hostname")?.lowercase()?.trimEnd('.') ?: return null
            val port = tag(block, "port")?.toIntOrNull()?.takeIf { it in 1..65_535 } ?: return null
            val security = when (tag(block, "socketType")?.uppercase()) {
                "SSL" -> MailAccount.Security.TLS
                "STARTTLS" -> MailAccount.Security.STARTTLS
                else -> return null
            }
            if (!isMailHost(host) || '%' in host) return null
            return FoundServer(host, port, security)
        }
    }
}
