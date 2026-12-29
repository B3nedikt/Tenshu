package org.tenshu.mail.proxy.imap

import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * One session with an IMAP server (RFC 3501, IMAP4rev1): log in, list the mailboxes, open one
 * read-only, and fetch what its messages are and their bytes
 * (`docs/proposals/mail-private-email-service.md` §3.11 *The IMAP client*); and, for the changes
 * the user made in Mail, open one to change it, set flags, move and delete
 * (§3.11 *Mail's changes on the server*).
 *
 * ⚠⚠ **Never on a Tenshu server**: it runs where the user's login is, on their device (§3.11
 * *On the user's devices*). It keeps no credential: [login] uses the password and forgets it.
 * ⚠ Reading never changes the server: mailboxes are read after `EXAMINE` and messages with
 * `BODY.PEEK[]`. Only [select] and the commands after it ([storeFlags], [storeGmailLabels], [move],
 * [expunge]) change anything.
 * ⚠ One command at a time: a session is not safe for concurrent calls.
 */
class ImapClient private constructor(
    private val transport: ImapTransport,
    private val limits: ImapLimits,
) {
    private var reader = ImapReader(transport, limits)
    private var tagNumber = 0
    private var closed = false

    /** What the server said it supports, refreshed after TLS and after login. */
    var capabilities: Set<String> = emptySet()
        private set

    /** Whether the server greeted with `PREAUTH`: already logged in, [login] has nothing to do. */
    var authenticated: Boolean = false
        private set

    fun has(capability: String): Boolean = capabilities.any { it.equals(capability, ignoreCase = true) }

    /**
     * Logs in as [user] with [password]: `AUTHENTICATE PLAIN` where the server offers it, `LOGIN`
     * where it does not. Throws [ImapException] with [ImapException.Reason.AUTH_FAILED] when the
     * server refuses them.
     */
    @OptIn(ExperimentalEncodingApi::class)
    suspend fun login(user: String, password: String) {
        if (authenticated) return
        if (listOf(user, password).any { value -> value.any { it == '\r' || it == '\n' || it == '\u0000' } }) {
            throw ImapException(ImapException.Reason.AUTH_FAILED, "A user name or password cannot hold a line break")
        }
        if (has("LOGINDISABLED")) {
            throw ImapException(ImapException.Reason.INSECURE, "The server does not allow a login on this connection")
        }
        val outcome = if (has("AUTH=PLAIN")) {
            val initial = Base64.encode("\u0000$user\u0000$password".encodeToByteArray())
            if (has("SASL-IR")) {
                command("AUTHENTICATE PLAIN $initial")
            } else {
                command("AUTHENTICATE PLAIN", continuation = initial.encodeToByteArray())
            }
        } else {
            command("LOGIN ${astring(user)} ${astring(password)}")
        }
        if (outcome.status != "OK") {
            throw ImapException(ImapException.Reason.AUTH_FAILED, outcome.text.ifBlank { "The server refused the login" })
        }
        authenticated = true
        capabilities = capabilityCode(outcome.code) ?: queryCapabilities()
    }

    /** Every mailbox on the server, with its special use (RFC 6154) where the server says it. */
    suspend fun listMailboxes(): List<ImapMailbox> {
        val command = if (has("SPECIAL-USE")) "LIST \"\" \"*\" RETURN (SPECIAL-USE)" else "LIST \"\" \"*\""
        val mailboxes = mutableListOf<ImapMailbox>()
        expectOk(command(command) { data ->
            if (data.first().equalsWord("LIST") && data.size >= 4) {
                val attributes = (data[1] as? ImapValue.Items)?.values.orEmpty().mapNotNull { it.string }.toSet()
                val name = data[3].string ?: return@command
                mailboxes += ImapMailbox(name, data[2].string, attributes)
            }
        })
        return mailboxes
    }

    /** Opens [mailbox] read-only (`EXAMINE`). Throws [ImapException] with `NO` when it does not exist. */
    suspend fun examine(mailbox: String): ImapSelected = open("EXAMINE", mailbox)

    /**
     * Adds [message] to [mailbox] with [flags] (`APPEND`, RFC 3501 §6.3.11), and answers its UID
     * there when the server names it (`APPENDUID`, RFC 4315), else `null`.
     *
     * @param message the whole message with CRLF line endings, as a literal: the server asks for it
     *   (`+`) before a byte is sent.
     */
    suspend fun append(mailbox: String, flags: List<String>, message: ByteArray): Long? {
        require(flags.all { flag -> flag.startsWith("\\") && flag.drop(1).all { it.isLetter() } }) { "system flags only" }
        val status = command("APPEND ${astring(mailbox)} (${flags.joinToString(" ")}) {${message.size}}", continuation = message)
        expectOk(status)
        val words = status.code?.split(' ')?.filter { it.isNotEmpty() }.orEmpty()
        if (words.size != 3 || !words[0].equals("APPENDUID", ignoreCase = true)) return null
        return words[2].toLongOrNull()?.takeIf { it in UID_RANGE }
    }

    /** Opens [mailbox] to change it (`SELECT`). Throws [ImapException] with `NO` when it does not exist. */
    suspend fun select(mailbox: String): ImapSelected = open("SELECT", mailbox)

    /**
     * Adds ([add]) or removes system [flags] such as `\Seen` on the open mailbox's [uids], without
     * the server echoing them back. A UID no longer there is passed over by the server.
     */
    suspend fun storeFlags(uids: Collection<Long>, add: Boolean, flags: List<String>) {
        require(flags.all { flag -> flag.startsWith("\\") && flag.drop(1).all { it.isLetter() } }) { "system flags only" }
        for (set in uidSets(uids)) expectOk(command("UID STORE $set ${if (add) "+" else "-"}FLAGS.SILENT (${flags.joinToString(" ")})"))
    }

    /** Adds or removes Gmail [labels] (`X-GM-LABELS`, such as `\Inbox`) on the open mailbox's [uids]. */
    suspend fun storeGmailLabels(uids: Collection<Long>, add: Boolean, labels: List<String>) {
        require(labels.all { label -> label.startsWith("\\") && label.drop(1).all { it.isLetter() } }) { "Gmail's system labels only" }
        for (set in uidSets(uids)) expectOk(command("UID STORE $set ${if (add) "+" else "-"}X-GM-LABELS (${labels.joinToString(" ")})"))
    }

    /** Whether [move] can move messages here: `MOVE` (RFC 6851), or `UIDPLUS` to copy and expunge. */
    val canMove: Boolean get() = has("MOVE") || has("UIDPLUS")

    /** Whether [expunge] can delete only the messages it names (`UIDPLUS`, RFC 4315). */
    val canExpunge: Boolean get() = has("UIDPLUS")

    /**
     * Moves the open mailbox's [uids] to [destination]: `UID MOVE`, or where the server has none
     * `UID COPY` then [expunge]. Returns the UIDs the server gave them there, by their UIDs here,
     * where it said (`COPYUID`, RFC 4315); empty when it did not.
     *
     * ⚠ Without `MOVE` or `UIDPLUS` ([canMove]) it refuses with [ImapException.Reason.NO]: a plain
     * `EXPUNGE` would also delete what another app marked deleted.
     */
    suspend fun move(uids: Collection<Long>, destination: String): Moved {
        if (!canMove) throw ImapException(ImapException.Reason.NO, "The server can neither move nor delete one message")
        var validity: Long? = null
        val placed = mutableMapOf<Long, Long>()
        val onCode = { code: String? ->
            parseCopyUid(code)?.let { (v, pairs) ->
                validity = v
                placed += pairs
            }
        }
        for (set in uidSets(uids)) {
            if (has("MOVE")) {
                val outcome = command("UID MOVE $set ${quote(destination)}", onStatus = { onCode(it.code) })
                expectOk(outcome)
                onCode(outcome.code)
            } else {
                val outcome = command("UID COPY $set ${quote(destination)}")
                expectOk(outcome)
                onCode(outcome.code)
                expungeSet(set)
            }
        }
        return Moved(validity, placed)
    }

    /**
     * Deletes the open mailbox's [uids] for good: `\Deleted`, then `UID EXPUNGE` of those alone.
     * ⚠ Refuses with [ImapException.Reason.NO] without `UIDPLUS` ([canExpunge]).
     */
    suspend fun expunge(uids: Collection<Long>) {
        if (!canExpunge) throw ImapException(ImapException.Reason.NO, "The server cannot delete one message alone")
        for (set in uidSets(uids)) expungeSet(set)
    }

    private suspend fun expungeSet(set: String) {
        expectOk(command("UID STORE $set +FLAGS.SILENT (\\Deleted)"))
        expectOk(command("UID EXPUNGE $set"))
    }

    /** Where [move] put messages: their new UIDs by their old ones, under [uidValidity] there. */
    data class Moved(val uidValidity: Long?, val uids: Map<Long, Long>)

    private suspend fun open(verb: String, mailbox: String): ImapSelected {
        var exists: Long? = null
        var uidValidity: Long? = null
        var uidNext: Long? = null
        var highestModSeq: Long? = null
        val outcome = command("$verb ${quote(mailbox)}", onStatus = { status ->
            val (key, value) = status.code?.split(' ', limit = 2)?.let { it[0].uppercase() to it.getOrNull(1) }
                ?: return@command
            when (key) {
                "UIDVALIDITY" -> uidValidity = value?.toLongOrNull()
                "UIDNEXT" -> uidNext = value?.toLongOrNull()?.takeIf { it in UID_RANGE }
                "HIGHESTMODSEQ" -> highestModSeq = value?.toLongOrNull()
            }
        }) { data ->
            if (data.size >= 2 && data[1].equalsWord("EXISTS")) exists = data[0].string?.toLongOrNull()?.takeIf { it >= 0 } ?: exists
        }
        expectOk(outcome)
        val validity = uidValidity
            ?: throw ImapException(ImapException.Reason.PROTOCOL, "The server gave no UIDVALIDITY for $mailbox")
        return ImapSelected(mailbox, exists ?: 0L, validity, uidNext, highestModSeq, existsReported = exists != null)
    }

    /**
     * What the open mailbox's messages with UIDs from [fromUid] to [toUid] are, without their bytes.
     * With [toUid] null, to the newest.
     *
     * ⚠ `n:*` always names the newest message, even when its UID is below `n` (RFC 3501 §6.4.8):
     * those are left out here, so a caller asking for what is new gets only what is new.
     */
    suspend fun fetchSummaries(fromUid: Long, toUid: Long? = null): List<ImapSummary> {
        require(fromUid >= 1 && (toUid == null || toUid >= fromUid)) { "UIDs start at 1, and a range at its first" }
        val range = "$fromUid:${toUid ?: "*"}"
        val gmail = has("X-GM-EXT-1")
        val items = "UID FLAGS RFC822.SIZE INTERNALDATE" + if (gmail) " X-GM-MSGID X-GM-LABELS" else ""
        val summaries = mutableMapOf<Long, ImapSummary>()
        expectOk(command("UID FETCH $range ($items)") { data ->
            val fields = fetchFields(data) ?: return@command
            val uid = fields["UID"]?.string?.toLongOrNull() ?: return@command
            // A UID is 32 bits unsigned (RFC 3501 §2.3.1.1); anything else would poison what the caller keeps.
            if (uid !in UID_RANGE) throw ImapException(ImapException.Reason.PROTOCOL, "The server sent a UID out of range")
            if (uid < fromUid || (toUid != null && uid > toUid)) return@command
            // A server may also report a change on its own, with fewer items: what it adds is kept.
            val earlier = summaries[uid]
            summaries[uid] = ImapSummary(
                uid = uid,
                flags = (fields["FLAGS"] as? ImapValue.Items)?.values?.mapNotNull { it.string }?.toSet()
                    ?: earlier?.flags.orEmpty(),
                size = fields["RFC822.SIZE"]?.string?.toLongOrNull() ?: earlier?.size,
                internalDate = fields["INTERNALDATE"]?.string ?: earlier?.internalDate,
                gmailMessageId = fields["X-GM-MSGID"]?.string ?: earlier?.gmailMessageId,
                gmailLabels = (fields["X-GM-LABELS"] as? ImapValue.Items)?.values?.mapNotNull { it.string }
                    ?: earlier?.gmailLabels.orEmpty(),
            )
        })
        return summaries.values.sortedBy { it.uid }
    }

    /**
     * The UIDs of the open mailbox's messages from [fromUid] to the newest, and nothing else about
     * them: what a check for messages gone from the server compares. One small reply per message,
     * so a large mailbox stays within [ImapLimits.maxValuesPerResponse], which a `SEARCH` would not.
     */
    suspend fun fetchUids(fromUid: Long = 1): Set<Long> {
        require(fromUid >= 1) { "UIDs start at 1" }
        val uids = HashSet<Long>()
        expectOk(command("UID FETCH $fromUid:* (UID)") { data ->
            val fields = fetchFields(data) ?: return@command
            val uid = fields["UID"]?.string?.toLongOrNull() ?: return@command
            if (uid !in UID_RANGE) throw ImapException(ImapException.Reason.PROTOCOL, "The server sent a UID out of range")
            // `n:*` names the newest message even when its UID is below `n` (RFC 3501 §6.4.8).
            if (uid >= fromUid) uids += uid
        })
        return uids
    }

    /**
     * The bytes of the open mailbox's message [uid], as the server keeps them (RFC 5322); null when
     * there is no such message. `BODY.PEEK[]` leaves it unread on the server.
     *
     * ⚠ A message over [ImapLimits.maxMessageBytes] throws [ImapException.Reason.TOO_LARGE] and ends
     * the session: check [ImapSummary.size] first.
     */
    suspend fun fetchMessage(uid: Long): ByteArray? {
        require(uid >= 1) { "UIDs start at 1" }
        var bytes: ByteArray? = null
        expectOk(command("UID FETCH $uid (UID BODY.PEEK[])") { data ->
            val fields = fetchFields(data) ?: return@command
            if (fields["UID"]?.string?.toLongOrNull() != uid) return@command
            bytes = (fields["BODY[]"] as? ImapValue.Str)?.bytes ?: bytes
        })
        return bytes
    }

    /** Says goodbye and closes the connection; safe to call more than once. */
    suspend fun logout() {
        if (closed) return
        try {
            command("LOGOUT")
        } catch (_: ImapException) {
            // Closing anyway: a server that hung up first has nothing left to say.
        } finally {
            close()
        }
    }

    fun close() {
        if (closed) return
        closed = true
        transport.close()
    }

    private suspend fun greet() {
        val greeting = reader.read() as? ImapResponse.Status
            ?: throw ImapException(ImapException.Reason.PROTOCOL, "The server did not greet")
        if (greeting.tag != null) throw ImapException(ImapException.Reason.PROTOCOL, "The server did not greet")
        when (greeting.status) {
            "OK" -> {}
            "PREAUTH" -> authenticated = true
            else -> throw ImapException(ImapException.Reason.CLOSED, greeting.text.ifBlank { "The server refused the connection" })
        }
        capabilities = capabilityCode(greeting.code) ?: queryCapabilities()
    }

    private suspend fun startTls() {
        if (!has("STARTTLS")) {
            throw ImapException(ImapException.Reason.INSECURE, "The server does not offer STARTTLS")
        }
        expectOk(command("STARTTLS"))
        if (reader.hasBufferedBytes) {
            throw ImapException(ImapException.Reason.INSECURE, "The server sent more before TLS began")
        }
        try {
            transport.startTls()
        } catch (e: ImapException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ImapException(ImapException.Reason.TLS, e.message ?: "TLS failed")
        }
        reader = ImapReader(transport, limits)
        // What the server said before TLS may have been changed on the way: ask again.
        capabilities = queryCapabilities()
    }

    private suspend fun queryCapabilities(): Set<String> {
        val found = mutableSetOf<String>()
        expectOk(command("CAPABILITY") { data ->
            if (data.first().equalsWord("CAPABILITY")) found += data.drop(1).mapNotNull { it.string }
        })
        return found
    }

    /**
     * Sends [text] tagged, hands each untagged response to [onData] or [onStatus], and returns the
     * tagged status that ends it. With [continuation], the line sent when the server answers `+`.
     */
    private suspend fun command(
        text: String,
        continuation: ByteArray? = null,
        onStatus: (ImapResponse.Status) -> Unit = {},
        onData: (List<ImapValue>) -> Unit = {},
    ): ImapResponse.Status {
        if (closed) throw ImapException(ImapException.Reason.CLOSED, "The session is closed")
        try {
            return exchange(text, continuation, onStatus, onData)
        } catch (e: Throwable) {
            // Past a limit, a timeout or anything else mid-response the reader is in the middle of the
            // stream: what follows could be a message's own bytes read as replies. Never read on.
            close()
            throw e
        }
    }

    private suspend fun exchange(
        text: String,
        continuation: ByteArray?,
        onStatus: (ImapResponse.Status) -> Unit,
        onData: (List<ImapValue>) -> Unit,
    ): ImapResponse.Status {
        val tag = "T${++tagNumber}"
        transport.write("$tag $text\r\n".encodeToByteArray())
        var continued = false
        var commandBytes = 0L
        while (true) {
            val response = reader.read()
            commandBytes += reader.lastResponseBytes
            if (commandBytes > limits.maxCommandBytes) {
                throw ImapException(ImapException.Reason.PROTOCOL, "More replies to one command than the client reads")
            }
            when (response) {
                is ImapResponse.Continuation -> {
                    if (continuation == null || continued) {
                        throw ImapException(ImapException.Reason.PROTOCOL, "The server asked for more than the command has")
                    }
                    continued = true
                    transport.write(continuation + CRLF)
                }
                is ImapResponse.Data -> onData(response.values)
                is ImapResponse.Status -> when {
                    response.tag == tag -> return response
                    response.tag != null -> throw ImapException(ImapException.Reason.PROTOCOL, "A reply to a command not sent")
                    response.status == "BYE" -> {
                        close()
                        throw ImapException(ImapException.Reason.CLOSED, response.text.ifBlank { "The server said goodbye" })
                    }
                    else -> onStatus(response)
                }
            }
        }
    }

    private fun expectOk(status: ImapResponse.Status) {
        when (status.status) {
            "OK" -> return
            "NO" -> throw ImapException(ImapException.Reason.NO, status.text)
            else -> throw ImapException(ImapException.Reason.BAD, status.text)
        }
    }

    private fun capabilityCode(code: String?): Set<String>? {
        val words = code?.split(' ')?.filter { it.isNotEmpty() } ?: return null
        if (words.firstOrNull()?.equals("CAPABILITY", ignoreCase = true) != true) return null
        return words.drop(1).toSet()
    }

    /** The items of `n FETCH (KEY value …)`, keys upper-cased; null for any other response. */
    private fun fetchFields(data: List<ImapValue>): Map<String, ImapValue>? {
        if (data.size < 3 || !data[1].equalsWord("FETCH")) return null
        val items = (data[2] as? ImapValue.Items)?.values ?: return null
        val fields = mutableMapOf<String, ImapValue>()
        var i = 0
        while (i + 1 < items.size) {
            val key = (items[i] as? ImapValue.Atom)?.text?.uppercase() ?: return fields
            // BODY.PEEK[] is answered as BODY[]; a partial fetch would add <origin>.
            fields[key.substringBefore('<')] = items[i + 1]
            i += 2
        }
        return fields
    }

    /**
     * [value] quoted, or, when it is not ASCII and the server takes them, as a non-synchronising
     * literal (RFC 7888): quoted strings are 7-bit, and a strict server refuses UTF-8 in one.
     */
    private fun astring(value: String): String {
        val ascii = value.all { it.code < 0x80 }
        if (ascii || !(has("LITERAL+") || has("LITERAL-"))) return quote(value)
        quote(value) // refuses a line break or NUL as for any value
        val bytes = value.encodeToByteArray()
        return "{${bytes.size}+}\r\n$value"
    }

    private fun ImapValue.equalsWord(word: String): Boolean = (this as? ImapValue.Atom)?.text?.equals(word, true) == true

    companion object {
        /**
         * Connects to [host] on [port] with [security] and reads the greeting; after `STARTTLS` too,
         * when that is the [security]. The session is ready for [login].
         */
        suspend fun connect(
            connector: ImapConnector,
            host: String,
            port: Int,
            security: ImapSecurity,
            limits: ImapLimits = ImapLimits(),
        ): ImapClient {
            val transport = connector.connect(host, port, security)
            val client = ImapClient(transport, limits)
            try {
                client.greet()
                if (security == ImapSecurity.STARTTLS) {
                    // Logged in before TLS: nothing after could be trusted to come from the server.
                    if (client.authenticated) {
                        throw ImapException(ImapException.Reason.INSECURE, "The server logged in before TLS began")
                    }
                    client.startTls()
                }
            } catch (e: Throwable) {
                client.close()
                throw e
            }
            return client
        }

        /**
         * [value] as an IMAP quoted string. ⚠ A line break cannot be quoted, and would end the
         * command early: refused rather than sent.
         */
        internal fun quote(value: String): String {
            if ('\r' in value || '\n' in value || '\u0000' in value) {
                throw ImapException(ImapException.Reason.BAD, "A line break or NUL cannot be sent quoted")
            }
            return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        }
    }
}

private val CRLF = "\r\n".encodeToByteArray()

/** What a UID can be: 32 bits unsigned, never 0 (RFC 3501 §2.3.1.1). */
internal val UID_RANGE = 1L..0xFFFF_FFFFL

/** The most UIDs one command names, so a command line stays short. */
private const val UIDS_PER_COMMAND = 500

/** [uids] as IMAP sequence sets (`1:3,7`), at most [UIDS_PER_COMMAND] UIDs each. */
internal fun uidSets(uids: Collection<Long>): List<String> {
    require(uids.all { it in UID_RANGE }) { "a UID out of range" }
    return uids.distinct().sorted().chunked(UIDS_PER_COMMAND).map { chunk ->
        val ranges = mutableListOf<LongRange>()
        for (uid in chunk) {
            val last = ranges.lastOrNull()
            if (last != null && last.last + 1 == uid) ranges[ranges.size - 1] = last.first..uid else ranges += uid..uid
        }
        ranges.joinToString(",") { if (it.first == it.last) "${it.first}" else "${it.first}:${it.last}" }
    }
}

/**
 * The `COPYUID` response code (RFC 4315 §3): the destination's `UIDVALIDITY` and each source UID's
 * new UID there; null for any other code, or one whose two sets do not pair up.
 */
internal fun parseCopyUid(code: String?): Pair<Long, Map<Long, Long>>? {
    val words = code?.split(' ')?.filter { it.isNotEmpty() } ?: return null
    if (words.size != 4 || !words[0].equals("COPYUID", ignoreCase = true)) return null
    val validity = words[1].toLongOrNull() ?: return null
    val from = expandUidSet(words[2]) ?: return null
    val to = expandUidSet(words[3]) ?: return null
    if (from.size != to.size) return null
    return validity to from.zip(to).toMap()
}

/** A UID set's UIDs in order; null when it is malformed or names more than one command could. */
private fun expandUidSet(set: String): List<Long>? {
    val uids = mutableListOf<Long>()
    for (part in set.split(',')) {
        val first = part.substringBefore(':').toLongOrNull()?.takeIf { it in UID_RANGE } ?: return null
        val last = part.substringAfter(':', part).toLongOrNull()?.takeIf { it in UID_RANGE } ?: return null
        val range = if (first <= last) first..last else (first downTo last)
        if (uids.size + (kotlin.math.abs(last - first) + 1) > UIDS_PER_COMMAND) return null
        uids += range
    }
    return uids
}
