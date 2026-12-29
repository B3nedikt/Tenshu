package org.tenshu.mail.edge

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.mime.MailMime

/**
 * Whether a message carries more attachments than a device takes in ([MailAttachment.MAX_PER_MESSAGE]).
 *
 * ⚠⚠ A device leaves such a message on the server, unacked, until it expires. Accepted here, it would be lost to the
 * user without a word to the sender, and a few dozen of them would keep an inbox full for a month however often it is
 * read (threat model T-ML-16). So its parts are counted with the device's own reader, and it is refused while the sender still listens.
 *
 * ⚠⚠ Counted, never read: reading decodes every part and splits a `format=flowed` body into its lines, twenty times
 * the message's size at worst. ⚠ One message at a time all the same, for what the headers of a crafted one take
 * ([EdgeConfig.messageMemoryBytes] says what the heap needs). A message without enough delimiter lines for that many
 * parts, which is nearly all mail, is never looked at here.
 */
class AttachmentCheck {
    private val reading = Mutex()

    suspend fun hasTooMany(raw: ByteArray): Boolean {
        if (!mayHaveTooMany(raw)) return false
        return reading.withLock { MailMime.attachmentCount(raw) > MailAttachment.MAX_PER_MESSAGE }
    }

    internal companion object {
        /** Every part of a multipart starts after a line that begins with `--`. */
        fun mayHaveTooMany(raw: ByteArray): Boolean {
            var delimiters = 0
            for (i in 0 until raw.size - 1) {
                if (raw[i] != DASH || raw[i + 1] != DASH) continue
                if (i > 0 && raw[i - 1] != LF) continue
                if (++delimiters > MailAttachment.MAX_PER_MESSAGE) return true
            }
            return false
        }

        private const val DASH: Byte = '-'.code.toByte()
        private const val LF: Byte = '\n'.code.toByte()
    }
}
