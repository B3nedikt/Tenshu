package app.tenshu.mail.model

import org.tenshu.mail.DiscoverMailServers
import org.tenshu.mail.MailAccount

/*
 * Accounts at other providers, mirrored into Mail (`mail-private-email-service.md` §3.11 *Accounts
 * and the one-way mirror*): what the screen lists, what it asks to add one, and how adding ended.
 */

/** An account as listed. ⚠ Never its password: that stays in Control on the device that was given it. */
data class MailAccountInfo(
    val accountId: String,
    val address: String,
    val host: String,
    val port: Int,
    /** `MailAccount.Security`. */
    val security: String,
    val username: String,
    /** The server it sends through, or `null` while it cannot send (§3.11 *Sending from an account*). */
    val sending: MailSendingSetup? = null,
)

/** The SMTP server an account sends through; it signs in with the account's own login. */
data class MailSendingSetup(
    val host: String,
    val port: Int,
    /** `MailAccount.Security`. */
    val security: String,
) {
    /** Whether the fields can be sent as they are; the server decides the rest. */
    val complete: Boolean
        get() = host.isNotBlank() && port in 1..65_535 && security in MailAccount.Security.ALL &&
            (security != MailAccount.Security.NONE || MailAccountSetups.isThisComputer(host))
}

/** Where an account's mail is and who to sign in as; the password travels beside it, never in it. */
data class MailAccountSetup(
    val address: String,
    val host: String,
    val port: Int,
    /** `MailAccount.Security`. */
    val security: String,
    val username: String,
    /** The server to send through, signed in to right after the account is added; `null` for none. */
    val sending: MailSendingSetup? = null,
) {
    /** Whether the fields can be sent as they are; the server decides the rest. */
    val complete: Boolean
        get() = (sending == null || sending.complete) && MailAccountSetups.isAddress(address) && !MailAccountSetups.isMicrosoft(address) && host.isNotBlank() && port in 1..65_535 &&
            security in MailAccount.Security.ALL && username.isNotBlank() &&
            (security != MailAccount.Security.NONE || MailAccountSetups.isThisComputer(host))
}

/** How adding an account ended (`AddMailAccount.Outcome`). The UI writes the sentence. */
enum class AccountAnswer {
    /** Signed in: the account is saved and its mail starts to arrive. */
    ADDED,

    /** The server refused the user name and password. */
    AUTH_FAILED,

    /** The server did not answer: a wrong host or port, or no network. */
    UNREACHABLE,

    /** The server's certificate did not check out, or TLS could not be set up. */
    TLS,

    /** The connection would not have been protected. */
    INSECURE,

    /** The server stopped answering. */
    TIMEOUT,

    /** This device's Control cannot reach mail servers (only the desktop can yet). */
    NOT_SUPPORTED,

    /** A field the service refused. */
    BAD_INPUT,

    /** Anything else: nothing was saved. */
    FAILED,

    /** Added, but its outgoing server refused the sign-in or was not reached: it cannot send yet. */
    ADDED_NOT_SENDING,

    /** Only the device that was given the account's password can set up its sending. */
    NOT_HERE,
}

/**
 * The providers the add-account screen lists first, as Gmail's app does, each with what the user does
 * before signing in (§3.11 *Adding the accounts people have, free first*).
 */
enum class MailProvider(
    val way: Way,
    /** The provider's own page for that step, opened in the user's browser; `null` for none. */
    val helpUrl: String?,
    /** The domains whose addresses are this provider's. */
    val domains: Set<String>,
) {
    GOOGLE(Way.APP_PASSWORD, "https://myaccount.google.com/apppasswords", setOf("gmail.com", "googlemail.com")),
    MICROSOFT(
        Way.NOT_YET,
        null,
        setOf("outlook.com", "hotmail.com", "live.com", "msn.com", "outlook.de", "hotmail.de", "live.de", "hotmail.co.uk", "outlook.fr", "hotmail.fr"),
    ),
    YAHOO(
        Way.APP_PASSWORD,
        "https://login.yahoo.com/myaccount/security",
        setOf("yahoo.com", "yahoo.de", "yahoo.co.uk", "yahoo.fr", "ymail.com", "rocketmail.com"),
    ),
    AOL(Way.APP_PASSWORD, "https://login.aol.com/myaccount/security", setOf("aol.com", "aol.de")),
    ICLOUD(Way.APP_PASSWORD, "https://account.apple.com", setOf("icloud.com", "me.com", "mac.com")),
    GMX(Way.TURN_ON_IMAP, "https://hilfe.gmx.net/pop-imap/einschalten.html", setOf("gmx.de", "gmx.net", "gmx.at", "gmx.ch")),
    WEB_DE(Way.TURN_ON_IMAP, "https://hilfe.web.de/pop-imap/einschalten.html", setOf("web.de")),
    PROTON(Way.BRIDGE, "https://proton.me/mail/bridge", setOf("proton.me", "protonmail.com", "protonmail.ch", "pm.me")),

    /** Any other provider: the address's server is guessed, and can be changed. */
    OTHER(Way.PASSWORD, null, emptySet()),
    ;

    /** What the user does before Mail can sign in. */
    enum class Way {
        /** The account's own password. */
        PASSWORD,

        /** A password the provider makes for one app, never the account's own. */
        APP_PASSWORD,

        /** The account's own password, once IMAP access is switched on in the provider's web mail. */
        TURN_ON_IMAP,

        /** The password Proton Mail Bridge shows, on this computer. */
        BRIDGE,

        /** A sign-in Mail cannot do yet (Microsoft's OAuth): nothing is offered. */
        NOT_YET,
    }

    companion object {
        /** The rows of the screen's list, in order: the rest are reached through [OTHER] by their address. */
        val listed: List<MailProvider> = listOf(GOOGLE, MICROSOFT, YAHOO, ICLOUD, GMX, WEB_DE, OTHER)

        /** The provider [address] is at, or `null` for one Mail has no row for. */
        fun of(address: String): MailProvider? {
            val domain = address.trim().substringAfterLast('@', "").lowercase()
            if (domain.isEmpty()) return null
            return entries.firstOrNull { domain in it.domains }
        }
    }
}

/**
 * What Control found for a domain (`DiscoverMailServers`, §3.11 *Adding the accounts people have,
 * free first*, step 2): the provider its MX names, and the servers, any of them absent.
 */
data class MailDiscovery(
    val domain: String,
    val provider: MailProvider? = null,
    val incoming: MailSendingSetup? = null,
    val sending: MailSendingSetup? = null,
    /** Sign in with the address's local part, not the whole address. */
    val localPartUser: Boolean = false,
) {
    companion object {
        /** [answer] as the operation wrote it; `null` for "nothing found" or a host that cannot look. */
        fun parse(domain: String, answer: String): MailDiscovery? {
            if (answer.isBlank() || answer == DiscoverMailServers.Answer.NOT_SUPPORTED) return null
            val fields = answer.lines().mapNotNull { line -> line.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
            fun server(value: String?): MailSendingSetup? {
                val parts = value?.split(':') ?: return null
                if (parts.size != 3) return null
                val port = parts[1].toIntOrNull() ?: return null
                return MailSendingSetup(parts[0], port, parts[2]).takeIf { it.complete }
            }
            val provider = when (fields[DiscoverMailServers.Answer.PROVIDER]) {
                DiscoverMailServers.Answer.Providers.GOOGLE -> MailProvider.GOOGLE
                DiscoverMailServers.Answer.Providers.MICROSOFT -> MailProvider.MICROSOFT
                DiscoverMailServers.Answer.Providers.ICLOUD -> MailProvider.ICLOUD
                else -> null
            }
            val found = MailDiscovery(
                domain = domain.lowercase(),
                provider = provider,
                incoming = server(fields[DiscoverMailServers.Answer.IMAP]),
                sending = server(fields[DiscoverMailServers.Answer.SMTP]),
                localPartUser = fields[DiscoverMailServers.Answer.USER] == DiscoverMailServers.Answer.USER_LOCAL_PART,
            )
            return found.takeIf { it.provider != null || it.incoming != null }
        }
    }
}

/** The servers of common providers, so the user types an address and a password and little else. */
object MailAccountSetups {
    private val PRESETS: Map<String, Triple<String, Int, String>> = buildMap {
        val gmail = Triple("imap.gmail.com", 993, MailAccount.Security.TLS)
        put("gmail.com", gmail)
        put("googlemail.com", gmail)
        val icloud = Triple("imap.mail.me.com", 993, MailAccount.Security.TLS)
        listOf("icloud.com", "me.com", "mac.com").forEach { put(it, icloud) }
        MailProvider.YAHOO.domains.forEach { put(it, Triple("imap.mail.yahoo.com", 993, MailAccount.Security.TLS)) }
        MailProvider.AOL.domains.forEach { put(it, Triple("imap.aol.com", 993, MailAccount.Security.TLS)) }
        listOf("gmx.de", "gmx.net", "gmx.at", "gmx.ch").forEach { put(it, Triple("imap.gmx.net", 993, MailAccount.Security.TLS)) }
        put("web.de", Triple("imap.web.de", 993, MailAccount.Security.TLS))
        put("posteo.de", Triple("posteo.de", 993, MailAccount.Security.TLS))
        put("mailbox.org", Triple("imap.mailbox.org", 993, MailAccount.Security.TLS))
        // Proton is read through Proton Mail Bridge, on this computer (its own port and certificate).
        val bridge = Triple("127.0.0.1", 1143, MailAccount.Security.NONE)
        listOf("proton.me", "protonmail.com", "protonmail.ch", "pm.me").forEach { put(it, bridge) }
    }

    /** The outgoing servers of the same providers. Proton's Bridge takes SMTP on its own port. */
    private val SENDING: Map<String, MailSendingSetup> = buildMap {
        val gmail = MailSendingSetup("smtp.gmail.com", 465, MailAccount.Security.TLS)
        put("gmail.com", gmail)
        put("googlemail.com", gmail)
        val icloud = MailSendingSetup("smtp.mail.me.com", 587, MailAccount.Security.STARTTLS)
        listOf("icloud.com", "me.com", "mac.com").forEach { put(it, icloud) }
        MailProvider.YAHOO.domains.forEach { put(it, MailSendingSetup("smtp.mail.yahoo.com", 465, MailAccount.Security.TLS)) }
        MailProvider.AOL.domains.forEach { put(it, MailSendingSetup("smtp.aol.com", 465, MailAccount.Security.TLS)) }
        listOf("gmx.de", "gmx.net", "gmx.at", "gmx.ch").forEach { put(it, MailSendingSetup("mail.gmx.net", 465, MailAccount.Security.TLS)) }
        put("web.de", MailSendingSetup("smtp.web.de", 587, MailAccount.Security.STARTTLS))
        put("posteo.de", MailSendingSetup("posteo.de", 465, MailAccount.Security.TLS))
        put("mailbox.org", MailSendingSetup("smtp.mailbox.org", 465, MailAccount.Security.TLS))
        val bridge = MailSendingSetup("127.0.0.1", 1025, MailAccount.Security.NONE)
        listOf("proton.me", "protonmail.com", "protonmail.ch", "pm.me").forEach { put(it, bridge) }
    }

    /**
     * What to fill in for [address]: a known provider's servers, else [provider]'s (an address at a
     * company's own domain whose mail Google or Apple holds, chosen by its row), else `imap.<domain>`
     * and `smtp.<domain>` over TLS.
     */
    fun guess(address: String, provider: MailProvider? = null, found: MailDiscovery? = null): MailAccountSetup {
        val trimmed = address.trim()
        val domain = trimmed.substringAfterLast('@', "").lowercase()
        // ⚠ Only what was found for this very domain: an answer for the address before a typo was fixed is not.
        val here = found?.takeIf { it.domain == domain && domain !in PRESETS }
        val byProvider = (here?.provider ?: provider)?.domains?.firstOrNull()?.let(PRESETS::get)
        val (host, port, security) = PRESETS[domain]
            ?: here?.incoming?.let { Triple(it.host, it.port, it.security) }
            ?: byProvider
            ?: Triple(if (domain.isEmpty()) "" else "imap.$domain", 993, MailAccount.Security.TLS)
        val username = if (here?.localPartUser == true && here.incoming != null) trimmed.substringBeforeLast('@') else trimmed
        val sending = SENDING[domain] ?: here?.sending ?: guessSending(trimmed, here?.provider ?: provider)
        return MailAccountSetup(trimmed, host, port, security, username, sending)
    }

    /** The domains whose servers are built in: nothing needs looking up for them. */
    fun isKnownDomain(address: String): Boolean = address.trim().substringAfterLast('@', "").lowercase() in PRESETS

    /** What to fill in for sending from [address]: as [guess], with `smtp.<domain>` over TLS last. */
    fun guessSending(address: String, provider: MailProvider? = null): MailSendingSetup {
        val domain = address.trim().substringAfterLast('@', "").lowercase()
        return SENDING[domain] ?: provider?.domains?.firstOrNull()?.let(SENDING::get)
            ?: MailSendingSetup(if (domain.isEmpty()) "" else "smtp.$domain", 465, MailAccount.Security.TLS)
    }

    /**
     * Microsoft's own domains: Outlook.com takes no password over IMAP any more (OAuth only, §3.11's
     * provider table), so Mail says so rather than let a sign-in fail as a wrong password.
     */
    fun isMicrosoft(address: String): Boolean = MailProvider.of(address) == MailProvider.MICROSOFT

    /** Whether [address]'s mail is read through Proton Mail Bridge, which gives its own password. */
    fun isProton(address: String): Boolean = MailProvider.of(address) == MailProvider.PROTON

    /** Whether [address]'s provider wants an app password rather than the account's own (Gmail, iCloud, Yahoo, AOL). */
    fun wantsAppPassword(address: String): Boolean = MailProvider.of(address)?.way == MailProvider.Way.APP_PASSWORD

    /**
     * The only hosts a connection without TLS may go to: loopback, as the IMAP client allows
     * (`JvmImapConnector`). ⚠ No `[::1]`: the service takes a host without brackets.
     */
    fun isThisComputer(host: String): Boolean {
        val h = host.trim().lowercase()
        return h == "localhost" || h == "::1" || LOOPBACK_V4.matches(h)
    }

    private val LOOPBACK_V4 = Regex("""127\.\d{1,3}\.\d{1,3}\.\d{1,3}""")

    fun isAddress(value: String): Boolean {
        val v = value.trim()
        return v.count { it == '@' } == 1 && !v.startsWith('@') && !v.endsWith('@') && v.none { it.isWhitespace() }
    }
}
