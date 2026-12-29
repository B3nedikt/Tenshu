package app.tenshu.mail.data

import app.tenshu.mail.model.MailResult
import org.tenshu.mail.MailOwnAddresses
import org.tenshu.mail.mime.GmailUserLabels
import org.tenshu.mail.mime.MailMbox
import org.tenshu.mail.mime.MailMime
import org.tenshu.mail.mime.ThunderbirdIndex

/**
 * A file the user chose to import, read in chunks so that an export of many gigabytes is never
 * held whole. The shell binds it to its platform's files. ⚠ It may be read more than once: the
 * import reads the file once to ask about it, then to import it.
 */
interface MailImportSource {
    /** Calls [onChunk] with the file's bytes in order: the first [length] bytes of each array. */
    suspend fun read(onChunk: suspend (chunk: ByteArray, length: Int) -> Unit)

    /**
     * Thunderbird's index of the file (`Name.msf` beside a folder's file `Name`), or `null` when
     * there is none or it is larger than `ThunderbirdIndex.MAX_BYTES`. It says which messages
     * Thunderbird showed read (§3.9 *Importing mail*).
     */
    suspend fun readIndex(): ByteArray? = null

    /**
     * The file is Thunderbird's offline copy of a folder on an IMAP server, not a folder of its
     * own: a message its index no longer lists was deleted or moved on the server, and is left
     * out (`MailImportSummary.notOnServer`). Thunderbird keeps IMAP accounts under `ImapMail`.
     */
    val isServerCopy: Boolean get() = false
}

/** What an import did. */
data class MailImportSummary(
    /** Messages now in Mail, the ones that were already there included. */
    val imported: Int,
    /** Messages larger than a message may be, left out. */
    val tooLarge: Int,
    /** Messages Mail refused or could not store. */
    val failed: Int,
    /** Messages left out because the exporting program had marked them deleted. */
    val deleted: Int = 0,
    /**
     * Copies left out of an IMAP account's offline store because Thunderbird's index no longer
     * lists them: deleted or moved on the server (`MailImportSource.isServerCopy`).
     */
    val notOnServer: Int = 0,
)

/** What [MailImporter.scan] read from the start of a file, before importing it. */
data class MailImportScan(
    /**
     * The mailbox the file was most likely exported from: the address in `Delivered-To` (or
     * `X-Original-To`) of more than half of the scanned messages that name one, or `null`. Asked
     * of the user before importing (`docs/proposals/mail-private-email-service.md` §3.9 *The
     * user's own addresses*). ⚠ Servers write those headers, so this is a question to ask, never
     * an answer.
     */
    val likelyOwnAddress: String?,
    /**
     * Gmail wrote the file's labels in English (`GmailUserLabels.isEnglishExport`), so the labels
     * the user made can be told from Gmail's own and imported (§3.9 *Importing mail*). Decided
     * for the file: most of a message's labels may be the user's alone, showing no language.
     */
    val gmailLabelsInEnglish: Boolean,
    /** A scanned message carried Takeout's labels, in whatever language. */
    val gmailLabelsSeen: Boolean = gmailLabelsInEnglish,
)

/**
 * Imports a file of mail: an mbox export (it begins `From `), else one message (an `.eml`)
 * (`docs/proposals/mail-private-email-service.md` §3.9 *Importing mail*). Each message is handed
 * to Mail on its own, in order, as the file is read; one that fails does not stop the rest.
 *
 * [importMessage] gets each message with its flags in Thunderbird's index of the file, `null`
 * where the source has no index or the index has no row that is surely this message
 * (`ThunderbirdIndex.flagsOf`).
 */
class MailImporter(private val importMessage: suspend (ByteArray, thunderbirdFlags: Int?) -> MailResult<Boolean>) {

    /**
     * @param onProgress called after each message with the summary so far.
     */
    suspend fun import(source: MailImportSource, onProgress: (MailImportSummary) -> Unit = {}): MailImportSummary {
        var summary = MailImportSummary(0, 0, 0)
        // An index that cannot be read is no index: the messages import as if there were none.
        val index = source.readIndex()?.let(ThunderbirdIndex::read)
        // ⚠⚠ Only an index that lists messages leaves any out: an empty one, as Thunderbird
        // leaves while it rebuilds a folder's index, would leave out the whole folder.
        val leavesOut = source.isServerCopy && index != null && index.size > 0
        messagesOf(source) { message, offset ->
            val messageId = if (index != null && message != null) MailMime.readHeaders(message).messageId else ""
            // ⚠ Left out only when the index surely no longer describes it (`isGone`): never one
            // with no id, nor one the index names by id or place, nor one stored after the index.
            if (leavesOut && offset != null && index!!.isGone(offset, messageId)) {
                summary = summary.copy(notOnServer = summary.notOnServer + 1)
                onProgress(summary)
                return@messagesOf
            }
            val flags = if (index != null && message != null && offset != null) index.flagsOf(offset, messageId) else null
            val result = message?.let { importMessage(it, flags) }
            summary = when {
                message == null -> summary.copy(tooLarge = summary.tooLarge + 1)
                result is MailResult.Success && result.value -> summary.copy(imported = summary.imported + 1)
                result is MailResult.Success -> summary.copy(deleted = summary.deleted + 1)
                else -> summary.copy(failed = summary.failed + 1)
            }
            onProgress(summary)
        }
        return summary
    }

    companion object {
        /** How many messages [scan] reads at most: enough to see whose mailbox it was. */
        const val SCAN_LIMIT = 1000

        /**
         * What the first [SCAN_LIMIT] messages of [source] tell before anything is imported, from
         * their headers alone ([MailImportScan]).
         */
        suspend fun scan(source: MailImportSource): MailImportScan {
            val counts = HashMap<String, Int>()
            var naming = 0
            var read = 0
            var english = false
            var seen = false
            try {
                messagesOf(source) { message, _ ->
                    if (message != null) {
                        val headers = MailMime.readHeaders(message)
                        val addresses = headers.deliveredTo
                        if (addresses.isNotEmpty()) naming++
                        // Only an address the list could hold: one it refuses could never be added.
                        for (a in addresses.mapNotNull(MailOwnAddresses::normalize)) counts[a] = (counts[a] ?: 0) + 1
                        if (headers.gmailLabels.isNotEmpty()) seen = true
                        if (GmailUserLabels.isEnglishExport(headers.gmailLabels)) english = true
                    }
                    if (++read >= SCAN_LIMIT) throw Enough()
                }
            } catch (e: Enough) {
                // Read enough.
            }
            val likely = counts.maxByOrNull { it.value }?.takeIf { (_, count) -> count * 2 > naming }?.key
            return MailImportScan(likelyOwnAddress = likely, gmailLabelsInEnglish = english, gmailLabelsSeen = seen)
        }

        private class Enough : RuntimeException()

        /**
         * Hands [onMessage] each message of [source] in order, `null` for one too large to keep,
         * with where it starts in the file: an mbox message's separator line, `null` for an `.eml`.
         */
        private suspend fun messagesOf(source: MailImportSource, onMessage: suspend (ByteArray?, Long?) -> Unit) {
            // The messages the splitter hands over while a chunk is fed, imported once it returns:
            // the splitter's callback cannot suspend.
            val ready = ArrayList<Pair<ByteArray?, Long?>>()
            var mbox: MailMbox? = null
            var single: SingleMessage? = null
            // The file's first bytes, until there are enough to tell an mbox: a source may hand over
            // chunks of any size, the first one included.
            var head = ByteArray(0)

            fun feed(chunk: ByteArray, length: Int) {
                mbox?.feed(chunk, length)
                single?.feed(chunk, length)
            }

            fun decide() {
                // A byte order mark is not part of the first line, but is part of every offset.
                val start = if (head.size >= BOM.size && BOM.indices.all { head[it] == BOM[it] }) BOM.size else 0
                val isMbox = head.size - start >= FROM.size && FROM.indices.all { head[start + it] == FROM[it] }
                if (isMbox) {
                    lateinit var splitter: MailMbox
                    splitter = MailMbox { ready += it to splitter.offset + start }
                    mbox = splitter
                } else {
                    single = SingleMessage()
                }
                val rest = head.copyOfRange(start, head.size)
                head = ByteArray(0)
                feed(rest, rest.size)
            }

            source.read { chunk, length ->
                if (mbox == null && single == null) {
                    head += chunk.copyOf(length)
                    if (head.size >= BOM.size + FROM.size) decide()
                } else {
                    feed(chunk, length)
                }
                for ((message, offset) in ready) onMessage(message, offset)
                ready.clear()
            }
            if (mbox == null && single == null) decide()
            mbox?.finish()
            single?.let { s -> s.result().forEach { ready += it to null } }
            for ((message, offset) in ready) onMessage(message, offset)
        }

        private val FROM = "From ".encodeToByteArray()
        private val BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
    }

    /** One message, kept only while it is no larger than a message may be. */
    private class SingleMessage {
        private var bytes = ByteArray(0)
        private var size = 0
        private var tooLarge = false

        fun feed(chunk: ByteArray, length: Int) {
            if (tooLarge) return
            if (size + length > MailMime.MAX_BYTES) {
                tooLarge = true
                bytes = ByteArray(0)
                return
            }
            if (size + length > bytes.size) bytes = bytes.copyOf(maxOf(size + length, bytes.size * 2))
            chunk.copyInto(bytes, size, 0, length)
            size += length
        }

        /** The message, `null` when too large, nothing at all for an empty file. */
        fun result(): List<ByteArray?> = when {
            tooLarge -> listOf(null)
            size == 0 -> emptyList()
            else -> listOf(bytes.copyOf(size))
        }
    }

}
