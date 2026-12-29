package app.tenshu.mail.bench

import kotlin.random.Random

/**
 * A Takeout-sized mailbox for MR-0's measurement (`mail-mailbox-thread-index.md` §2.1): the shapes
 * a real one has, never a real one's content. Deterministic for a [seed], so a cloud run and a
 * device run seed the same mailbox.
 *
 * - **Threads, mostly short:** about half are one message, a few run to dozens, and one
 *   ([bigThreadId], [BIG_THREAD] messages) is the newest conversation in the Inbox: the "label on
 *   a thread with many messages" case, and on the first page.
 * - **Replies across folders:** a thread lives in its home folder (Inbox for the newest ~12 %,
 *   then Archive, three user folders, Spam, Trash), and the user's own replies sit in Sent: so an
 *   Inbox row borrows from Sent (rule 2) and orders by it (rule 3).
 * - **Unread mail**, dense in the newest Inbox threads; **labels** on ~12 % of threads and
 *   Starred on ~3 % of received messages; a few drafts; attachments on ~8 %.
 * - **Ids as long as real ones** (64 hex), and subjects and previews of realistic length: the
 *   index's rows are measured in bytes as well as in count.
 */
class MailboxShape private constructor(
    val messages: List<SeedMessage>,
    val bigThreadId: String,
) {
    /** The user's folders and labels: ids are what `MailLabel.isValidId` accepts. */
    val userFolders: List<String> = USER_FOLDERS
    val labels: List<String> = LABELS

    val threads: Int get() = messages.mapTo(HashSet()) { it.threadId }.size

    /** The messages of [threadId], oldest first. */
    fun thread(threadId: String): List<SeedMessage> = messages.filter { it.threadId == threadId }.sortedBy { it.atEpochMs }

    /** One line of what was seeded, for the report. */
    fun describe(): String {
        val byFolder = messages.groupingBy { it.folder }.eachCount().entries.sortedByDescending { it.value }
            .joinToString(" ") { "${it.key}=${it.value}" }
        return "messages=${messages.size} threads=$threads unread=${messages.count { !it.read }} " +
            "labelled=${messages.count { it.labels.isNotEmpty() }} big=${thread(bigThreadId).size} $byFolder"
    }

    companion object {
        const val OWN_ADDRESS = "me@bench.invalid"
        const val OWN_NAME = "Me"
        const val BIG_THREAD = 200
        val USER_FOLDERS = listOf("f-work", "f-receipts", "f-travel")
        val LABELS = listOf("l-family", "l-finance", "l-todo", "l-newsletters", "l-projects", "l-kids")
        const val STARRED = "STARRED"

        /** The newest message of the mailbox is dated here; ten years of mail end at it. */
        const val END_EPOCH_MS = 1_790_000_000_000L
        private const val SPAN_MS = 10L * 365 * 24 * 3_600_000L
        private const val HOUR_MS = 3_600_000L

        fun of(size: Int, seed: Int = 20261217): MailboxShape {
            val random = Random(seed)
            val big = minOf(BIG_THREAD, maxOf(2, size / 50))
            // Thread sizes first, oldest thread first, until the mailbox is full.
            val sizes = ArrayList<Int>()
            var left = size - big
            while (left > 0) {
                val roll = random.nextInt(100)
                val n = when {
                    roll < 55 -> 1
                    roll < 75 -> 2
                    roll < 85 -> 3
                    roll < 92 -> 4 + random.nextInt(3)
                    roll < 98 -> 7 + random.nextInt(9)
                    else -> 16 + random.nextInt(25)
                }.coerceAtMost(left)
                sizes += n
                left -= n
            }
            sizes += big // the newest thread
            val threadCount = sizes.size
            val step = SPAN_MS / threadCount
            val start = END_EPOCH_MS - SPAN_MS
            val messages = ArrayList<SeedMessage>(size)
            var messageNo = 0
            sizes.forEachIndexed { t, n ->
                val newest = t == threadCount - 1
                val threadId = hexId(random)
                val age = threadCount - 1 - t // 0 = newest
                val home = when {
                    newest || age < threadCount * 12 / 100 -> "INBOX"
                    else -> when (random.nextInt(100)) {
                        in 0..69 -> "ARCHIVE"
                        in 70..79 -> USER_FOLDERS[random.nextInt(USER_FOLDERS.size)]
                        // Spam is one message, never a conversation.
                        in 80..82 -> if (n == 1) "SPAM" else "ARCHIVE"
                        in 83..86 -> "TRASH"
                        else -> "ARCHIVE"
                    }
                }
                val spam = home == "SPAM"
                val count = n
                val correspondent = random.nextInt(CORRESPONDENTS)
                val subject = subjectOf(random, t)
                val label = if (!newest && random.nextInt(100) < 12) LABELS[random.nextInt(LABELS.size)] else null
                val drafted = !spam && !newest && random.nextInt(100) < 1
                var at = start + t * step + random.nextLong(step / 2 + 1)
                val ownStart = !spam && random.nextInt(100) < 15
                for (i in 0 until count) {
                    val own = !spam && if (i == 0) ownStart else random.nextBoolean()
                    val draft = own && drafted && i == count - 1
                    val folder = when {
                        draft -> "DRAFTS"
                        own -> "SENT"
                        else -> home
                    }
                    val unreadChance = when {
                        own -> 0
                        home == "INBOX" && age < 200 -> 30
                        home == "INBOX" -> 3
                        else -> 1
                    }
                    val labels = buildList {
                        if (label != null && (i == 0 || random.nextInt(3) == 0)) add(label)
                        if (!own && random.nextInt(100) < 3) add(STARRED)
                    }
                    // ⚠ A long thread that started near the end would run past it and above the
                    // big thread: everything but the big thread stays an hour before its newest.
                    val stamped = if (newest) at else minOf(at, END_EPOCH_MS - HOUR_MS - i * 60_000L)
                    messages += SeedMessage(
                        messageId = hexId(random),
                        threadId = threadId,
                        folder = folder,
                        atEpochMs = stamped,
                        own = own,
                        draft = draft,
                        read = random.nextInt(100) >= unreadChance,
                        correspondent = correspondent,
                        subject = if (i == 0) subject else "Re: $subject",
                        preview = previewOf(random),
                        attachments = if (random.nextInt(100) < 8) 1 + random.nextInt(3) else 0,
                        labels = labels,
                        gmailThread = (t + 1).toString(),
                        ordinal = messageNo++,
                    )
                    at += HOUR_MS + random.nextLong(48 * HOUR_MS)
                    if (newest) at = minOf(at, END_EPOCH_MS - (count - i) * 60_000L)
                }
            }
            return MailboxShape(messages, bigThreadId = messages.last().threadId)
        }

        private const val CORRESPONDENTS = 1_500
        private val WORDS = (
            "the a meeting invoice project update photos weekend trip flight hotel receipt order " +
                "shipped delivery family dinner plan review draft contract budget report question " +
                "thanks soon tomorrow monday friday notes school kids doctor appointment payment " +
                "account newsletter offer weekly summary team call agenda follow up minutes ticket"
            ).split(' ')

        private fun hexId(random: Random): String = buildString(64) {
            repeat(64) { append("0123456789abcdef"[random.nextInt(16)]) }
        }

        private fun words(random: Random, count: Int): String = (1..count).joinToString(" ") { WORDS[random.nextInt(WORDS.size)] }

        private fun subjectOf(random: Random, t: Int): String = "${words(random, 3 + random.nextInt(5))} #$t".replaceFirstChar { it.uppercase() }

        private fun previewOf(random: Random): String = words(random, 18 + random.nextInt(10)).take(160)

        fun addressOf(correspondent: Int): String = "p$correspondent@bench.invalid"

        fun nameOf(correspondent: Int): String = "Person $correspondent"
    }
}

/** One seeded message: what a listing can show of it, and where it is filed. */
class SeedMessage(
    val messageId: String,
    val threadId: String,
    val folder: String,
    val atEpochMs: Long,
    val own: Boolean,
    /** An unsent draft: own, `sentAt` 0, dated by its edit. */
    val draft: Boolean,
    val read: Boolean,
    /** The other party, an index into the correspondents. */
    val correspondent: Int,
    val subject: String,
    val preview: String,
    val attachments: Int,
    /** User label ids and `STARRED`. */
    val labels: List<String>,
    /** The `X-GM-THRID` an export would carry, for [toGmailExport]. */
    val gmailThread: String,
    val ordinal: Int,
) {
    val fromAddress: String get() = if (own) MailboxShape.OWN_ADDRESS else MailboxShape.addressOf(correspondent)
    val fromName: String get() = if (own) MailboxShape.OWN_NAME else MailboxShape.nameOf(correspondent)
    val toAddress: String get() = if (own) MailboxShape.addressOf(correspondent) else MailboxShape.OWN_ADDRESS
    val toName: String get() = if (own) MailboxShape.nameOf(correspondent) else MailboxShape.OWN_NAME

    /**
     * This message as a Gmail Takeout mbox entry would carry it (for a seed through the real import
     * over Binder): Gmail's thread id, its system labels in English and the user's labels by name.
     * ⚠ The import files nothing in the Inbox (`ImportMailMessage`'s `Filing`), so a device run moves
     * the Inbox's share there afterwards; user folders arrive as labels, as Gmail has no folders.
     */
    fun toGmailExport(): ByteArray {
        val gmailLabels = buildList {
            add(if (read) "Opened" else "Unread")
            when (folder) {
                "INBOX" -> add("Inbox")
                "SENT" -> add("Sent")
                "SPAM" -> add("Spam")
                "TRASH" -> add("Trash")
                "DRAFTS" -> add("Drafts")
                "ARCHIVE" -> Unit
                else -> add(folder)
            }
            labels.forEach { add(if (it == MailboxShape.STARRED) "Starred" else it) }
        }
        val headers = buildString {
            append("X-GM-THRID: ").append(gmailThread).append("\r\n")
            append("X-Gmail-Labels: ").append(gmailLabels.joinToString(",")).append("\r\n")
            append("From: ").append(fromName).append(" <").append(fromAddress).append(">\r\n")
            append("To: ").append(toName).append(" <").append(toAddress).append(">\r\n")
            append("Subject: ").append(subject).append("\r\n")
            append("Date: ").append(rfc5322Date(atEpochMs)).append("\r\n")
            append("Message-ID: <").append(messageId).append("@bench.invalid>\r\n")
            append("MIME-Version: 1.0\r\nContent-Type: text/plain; charset=utf-8\r\n\r\n")
            append(preview).append("\r\n")
        }
        return headers.encodeToByteArray()
    }
}

/** `Thu, 01 Jan 2026 00:00:00 +0000` for [epochMs], UTC. Civil-from-days, so no platform clock API. */
internal fun rfc5322Date(epochMs: Long): String {
    val seconds = epochMs / 1000
    val days = seconds.floorDiv(86_400L)
    val secOfDay = seconds - days * 86_400L
    val z = days + 719_468
    val era = z.floorDiv(146_097L)
    val doe = z - era * 146_097
    val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146_096) / 365
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp = (5 * doy + 2) / 153
    val day = doy - (153 * mp + 2) / 5 + 1
    val month = if (mp < 10) mp + 3 else mp - 9
    val year = yoe + era * 400 + if (month <= 2) 1 else 0
    val weekday = ((days % 7 + 7 + 3) % 7).toInt() // 1970-01-01 was a Thursday, index 3
    val names = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
    val months = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
    fun two(n: Long) = n.toString().padStart(2, '0')
    return "${names[weekday]}, ${two(day)} ${months[(month - 1).toInt()]} $year " +
        "${two(secOfDay / 3600)}:${two(secOfDay / 60 % 60)}:${two(secOfDay % 60)} +0000"
}
