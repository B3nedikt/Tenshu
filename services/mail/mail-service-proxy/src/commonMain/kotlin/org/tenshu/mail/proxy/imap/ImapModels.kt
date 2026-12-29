package org.tenshu.mail.proxy.imap

/** Why an IMAP exchange failed. The server's own words, when it gave any, are the message. */
class ImapException(val reason: Reason, message: String) : Exception(message) {
    enum class Reason {
        /** The host did not resolve or did not answer. */
        UNREACHABLE,

        /** TLS could not be set up, or the server's certificate did not check out. */
        TLS,

        /** The connection would not be protected: plaintext to another host, or no `STARTTLS`. */
        INSECURE,

        /** The server refused the user name and password. */
        AUTH_FAILED,

        /** The server answered `NO` to a command. */
        NO,

        /** The server answered `BAD`: it did not understand the command. */
        BAD,

        /** The server said `BYE` or closed the connection. */
        CLOSED,

        /** The server sent something that is not IMAP, or more than the limits allow. */
        PROTOCOL,

        /** A message is larger than the client reads ([ImapLimits.maxMessageBytes]). */
        TOO_LARGE,

        TIMEOUT,

        /** The connection broke. */
        IO,
    }
}

/**
 * The most the client reads from a server. The server is another provider's, so what it sends is
 * bounded like any input from outside: past any of these the session ends.
 */
data class ImapLimits(
    /** One message's bytes: the one literal a response may hold beyond [maxResponseBytes]. */
    val maxMessageBytes: Int = DEFAULT_MAX_MESSAGE_BYTES,
    /** Everything else in one response, literals included. */
    val maxResponseBytes: Int = DEFAULT_MAX_RESPONSE_BYTES,
    /** How many values one response may hold, lists' members included. */
    val maxValuesPerResponse: Int = DEFAULT_MAX_VALUES_PER_RESPONSE,
    /** Everything the responses to one command hold, but a message's bytes: page a large mailbox. */
    val maxCommandBytes: Long = DEFAULT_MAX_COMMAND_BYTES,
    /** How deep lists may nest. */
    val maxDepth: Int = DEFAULT_MAX_DEPTH,
) {
    companion object {
        /** As much as the MIME reader reads (`MailMime.MAX_BYTES`). */
        const val DEFAULT_MAX_MESSAGE_BYTES: Int = 64 * 1024 * 1024
        const val DEFAULT_MAX_RESPONSE_BYTES: Int = 16 * 1024 * 1024
        const val DEFAULT_MAX_VALUES_PER_RESPONSE: Int = 10_000
        const val DEFAULT_MAX_COMMAND_BYTES: Long = 64L * 1024 * 1024
        const val DEFAULT_MAX_DEPTH: Int = 32
    }
}

/**
 * A mailbox (folder) as `LIST` names it.
 *
 * @property name the server's name, as it is sent back in commands: modified UTF-7 (RFC 3501
 *   §5.1.3). Never shown; [displayName] is.
 * @property delimiter what separates the levels of a hierarchy, or null for a flat server.
 * @property attributes the flags `LIST` gave, such as `\Noselect`, `\HasChildren`, and the
 *   special-use ones of RFC 6154 (`\Sent`, `\Trash`, `\Junk`, `\Drafts`, `\Archive`, `\All`).
 */
data class ImapMailbox(
    val name: String,
    val delimiter: String?,
    val attributes: Set<String>,
) {
    val displayName: String get() = ImapMailboxNames.decode(name)

    /** Whether it holds messages: a `\Noselect` mailbox is only a level of the hierarchy. */
    val selectable: Boolean
        get() = attributes.none { it.equals("\\Noselect", true) || it.equals("\\NonExistent", true) }

    /** The RFC 6154 role, such as `\Sent`, or `\Inbox` for the inbox; null for any other mailbox. */
    val specialUse: String?
        get() = if (name.equals("INBOX", ignoreCase = true)) {
            INBOX
        } else {
            attributes.firstOrNull { attribute -> SPECIAL_USE.any { it.equals(attribute, true) } }
                ?.let { attribute -> SPECIAL_USE.first { it.equals(attribute, true) } }
        }

    companion object {
        const val INBOX: String = "\\Inbox"
        val SPECIAL_USE: List<String> =
            listOf("\\All", "\\Archive", "\\Drafts", "\\Flagged", "\\Junk", "\\Sent", "\\Trash")
    }
}

/**
 * A mailbox as `EXAMINE` or `SELECT` opened it.
 *
 * @property uidValidity with [uidNext], what makes a UID mean one message: when it changes, every
 *   UID the client kept for this mailbox names nothing (RFC 3501 §2.3.1.1).
 * @property highestModSeq the mailbox's `CONDSTORE` counter (RFC 7162), when the server keeps one.
 */
data class ImapSelected(
    val name: String,
    val exists: Long,
    val uidValidity: Long,
    val uidNext: Long?,
    val highestModSeq: Long?,
    /** Whether the server said how many messages there are; [exists] is 0 when it did not. */
    val existsReported: Boolean = true,
)

/**
 * What `UID FETCH` tells about a message without its bytes.
 *
 * @property flags the system flags (`\Seen`, `\Flagged`, `\Answered`, `\Deleted`, `\Draft`) and
 *   the server's keywords.
 * @property gmailMessageId Gmail's id for the message (`X-GM-MSGID`), the same in every label it
 *   is in; null on other servers.
 * @property gmailLabels Gmail's labels (`X-GM-LABELS`), modified UTF-7 like mailbox names; empty on
 *   other servers.
 */
data class ImapSummary(
    val uid: Long,
    val flags: Set<String>,
    val size: Long?,
    val internalDate: String?,
    val gmailMessageId: String?,
    val gmailLabels: List<String>,
) {
    val seen: Boolean get() = flags.any { it.equals("\\Seen", true) }
    val flagged: Boolean get() = flags.any { it.equals("\\Flagged", true) }

    /** When the server took the message ([internalDate]), as epoch milliseconds; null when unreadable. */
    val internalDateEpochMs: Long? get() = internalDate?.let(ImapDates::parse)
}

/** IMAP's `date-time` (RFC 3501 §9): `17-Jul-1996 02:44:25 -0700`, the day possibly space-padded. */
object ImapDates {
    private val DATE_TIME = Regex("""^\s?(\d{1,2})-([A-Za-z]{3})-(\d{4}) (\d{2}):(\d{2}):(\d{2}) ([+-])(\d{2})(\d{2})$""")
    private val MONTHS = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")

    fun parse(value: String): Long? {
        val match = DATE_TIME.find(value) ?: return null
        val g = match.groupValues
        val month = MONTHS.indexOf(g[2].lowercase()) + 1
        if (month == 0) return null
        val day = g[1].toInt()
        val hour = g[4].toInt()
        val minute = g[5].toInt()
        val second = g[6].toInt()
        if (day !in 1..31 || hour > 23 || minute > 59 || second > 60) return null
        val offset = (if (g[7] == "-") -1 else 1) * (g[8].toInt() * 60 + g[9].toInt())
        val days = daysFromCivil(g[3].toInt(), month, day)
        return ((days * 86_400L + hour * 3_600L + minute * 60L + second) - offset * 60L) * 1_000L
    }

    /** Days from 1970-01-01 to the given proleptic Gregorian date (Howard Hinnant's algorithm). */
    private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
        val y = (if (month <= 2) year - 1 else year).toLong()
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val mp = (month + 9) % 12
        val doy = (153 * mp + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097 + doe - 719_468
    }
}

/** Mailbox names in modified UTF-7 (RFC 3501 §5.1.3). */
object ImapMailboxNames {
    /**
     * The name a person reads. A malformed name is returned as the server sent it: it only shows,
     * and the server's own spelling is what commands use.
     */
    fun decode(name: String): String {
        if ('&' !in name) return name
        val out = StringBuilder()
        var i = 0
        while (i < name.length) {
            val c = name[i]
            if (c != '&') {
                out.append(c)
                i++
                continue
            }
            val end = name.indexOf('-', i + 1)
            if (end < 0) return name
            if (end == i + 1) {
                out.append('&')
            } else {
                out.append(decodeUtf16(name.substring(i + 1, end)) ?: return name)
            }
            i = end + 1
        }
        return out.toString()
    }

    /** The modified-base64 run between `&` and `-`: UTF-16BE, with `,` for `/` and no padding. */
    private fun decodeUtf16(run: String): String? {
        var bits = 0
        var bitCount = 0
        val units = StringBuilder()
        for (c in run) {
            val value = BASE64.indexOf(c)
            if (value < 0) return null
            bits = (bits shl 6) or value
            bitCount += 6
            if (bitCount >= 16) {
                bitCount -= 16
                units.append(((bits shr bitCount) and 0xFFFF).toChar())
            }
        }
        // What is left must be padding zeros shorter than one 6-bit group.
        if (bitCount >= 6 || (bits and ((1 shl bitCount) - 1)) != 0) return null
        return units.toString()
    }

    private const val BASE64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+,"
}
