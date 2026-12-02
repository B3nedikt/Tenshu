package org.tenshu.mail

import org.tenshu.core.Composite
import org.tenshu.core.TBoolean
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.entity.CompositeDataIdProvider
import org.tenshu.core.entity.Entity
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.core.number.TInteger
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.boolean
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.int
import org.tenshu.core.schema.string
import org.tenshu.core.schema.stringDataId
import org.tenshu.core.trait.SyncStrategy
import org.tenshu.core.trait.Syncable

/**
 * One attachment of one **version** of a message's content
 * (`docs/proposals/mail-private-email-service.md` §3.8).
 *
 * Personal-realm `Syncable(Eager)`. The row is the attachment's details and, while it is in
 * transit, where to fetch its bytes; the bytes themselves are not in the row.
 *
 * ## ⚠⚠ A message's attachments are the rows of its current `contentId`
 *
 * `MailMessageMerger` takes a message's content whole from one device, and `MailMessage.contentId`
 * is part of that content. So the attachments of a message are exactly the rows whose
 * [messageId] **and** [contentId] match the message row — never "every row naming the message".
 * Changing a draft's attachments mints a new `contentId` and writes the whole set again under it
 * (`AddMailAttachment`, `RemoveMailAttachment`); the rows of a superseded `contentId` are
 * tombstoned. Two devices that change a draft's attachments at once each leave a complete set,
 * and the merge picks one of them whole.
 *
 * ## Where the bytes are
 *
 *  - **On this device**, under [localPathOf] `(`[blobId]`)` in the proxy's file store, once this
 *    device has them: it attached the file, or it fetched it.
 *  - **In transit**, as the share [shareId] sealed under [shareKey], from the moment the message
 *    is sent until [shareExpiresAtEpochMs]. Any device that holds this row and not the bytes
 *    fetches them from there (`SyncMail`). ⚠ The share is a delivery buffer, not the durable copy.
 *
 * ⚠ **Not built: syncing the bytes between a user's own devices over the content plane.** Until
 * it is, a device that does not fetch within the transit window never gets the bytes
 * ([unavailable]).
 */
interface MailAttachment : Composite {

    override val schema: CompositeSchema get() = Schema

    /** [idFor] of [contentId] and [position]: the row key. */
    val attachmentId: TString get() = getField(Field.ATTACHMENT_ID)

    val messageId: TString get() = getField(Field.MESSAGE_ID)

    /** The `MailMessage.contentId` this row belongs to. */
    val contentId: TString get() = getField(Field.CONTENT_ID)

    /** Its place among the message's attachments, from `0`. */
    val position: TInteger get() = getField(Field.POSITION)

    /**
     * Names the bytes on a device ([localPathOf]). Carried across when a draft's set is written
     * again under a new `contentId`, so the bytes are stored once however often the set changes.
     */
    val blobId: TString get() = getField(Field.BLOB_ID)

    val fileName: TString get() = getField(Field.FILE_NAME)

    /** May be `""`: treat as `application/octet-stream`. */
    val mimeType: TString get() = getField(Field.MIME_TYPE)

    val sizeBytes: TInteger get() = getField(Field.SIZE_BYTES)

    /** The `Content-ID` an HTML body refers to it by, or `""` for an ordinary attachment. */
    val inlineCid: TString get() = getField(Field.INLINE_CID)

    /** The transit share, or `""` while the message is an unsent draft. */
    val shareId: TString get() = getField(Field.SHARE_ID)

    /** `K_share`, base64url without padding; `""` with [shareId]. Sealed with the row in the realm. */
    val shareKey: TString get() = getField(Field.SHARE_KEY)

    /**
     * When the sender set the transit share to stop being served; `0` if unknown. ⚠ For display
     * and for the sender's own re-upload: whether a share **is** gone is the relay's answer, never
     * this stamp against a device's clock.
     */
    val shareExpiresAtEpochMs: TInteger get() = getField(Field.SHARE_EXPIRES_AT_EPOCH_MS)

    /**
     * The transit share is gone, or served bytes that do not open: a device without the bytes
     * can no longer get them. ⚠ Says nothing about a device that already has them.
     */
    val unavailable: TBoolean get() = getField(Field.UNAVAILABLE)

    companion object {
        const val ID = "tenshu/mail/attachment"

        /** The most attachment bytes one message may carry (D11): Proton's and Gmail's figure. */
        const val MAX_BYTES_PER_MESSAGE: Long = 25L * 1024 * 1024

        /** The most attachments one message may carry. */
        const val MAX_PER_MESSAGE: Int = 100

        /** How long a sent attachment stays fetchable (D10). */
        const val TRANSIT_MS: Long = 30L * 24 * 60 * 60 * 1000

        const val MAX_NAME_LENGTH: Int = 255
        const val MAX_MIME_LENGTH: Int = 127

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            traits = listOf(MailAttachmentDataIdProvider.Schema, Syncable(SyncStrategy.Eager)),
            fields = {
                string(Field.ATTACHMENT_ID)
                string(Field.MESSAGE_ID)
                string(Field.CONTENT_ID)
                int(Field.POSITION)
                string(Field.BLOB_ID)
                string(Field.FILE_NAME)
                string(Field.MIME_TYPE)
                int(Field.SIZE_BYTES)
                string(Field.INLINE_CID)
                string(Field.SHARE_ID)
                string(Field.SHARE_KEY)
                int(Field.SHARE_EXPIRES_AT_EPOCH_MS)
                boolean(Field.UNAVAILABLE)
            }
        )

        /** ⚠ A `contentId` is an id this code minted or a hex hash, so it cannot contain the separator. */
        fun idFor(contentId: String, position: Int): String = "$contentId|$position"

        /** Where a device keeps the bytes named [blobId]. `/.mail/…` keeps them apart from files. */
        fun localPathOf(blobId: String): String = "/.mail/attachments/$blobId"

        /**
         * Whether [fileName] may name an attachment: not blank, at most [MAX_NAME_LENGTH]
         * characters, no control character and no path separator. ⚠ The one rule, used for a
         * name the user attaches and for a name a contact sends.
         */
        fun isValidFileName(fileName: String): Boolean =
            fileName.isNotBlank() && fileName.length <= MAX_NAME_LENGTH &&
                fileName.none { it.isISOControl() || it == '/' || it == '\\' }

        /** Whether [mimeType] may be stored: empty, or short with no whitespace or control character. */
        fun isValidMimeType(mimeType: String): Boolean =
            mimeType.length <= MAX_MIME_LENGTH && mimeType.none { it.isWhitespace() || it.isISOControl() }

        /** As [isValidMimeType], for a `Content-ID`. */
        fun isValidInlineCid(inlineCid: String): Boolean =
            inlineCid.length <= MAX_NAME_LENGTH && inlineCid.none { it.isWhitespace() || it.isISOControl() }

        fun create(context: TContext, values: MailAttachmentValues): MailAttachment = with(values) {
            context.create(
                type = ID,
                fields = listOf(
                    idFor(contentId, position),
                    messageId,
                    contentId,
                    position.toLong(),
                    blobId,
                    fileName,
                    mimeType,
                    sizeBytes,
                    inlineCid,
                    shareId,
                    shareKey,
                    shareExpiresAtEpochMs,
                    unavailable,
                ),
            )
        }
    }

    object Field {
        const val ATTACHMENT_ID = "$ID/attachmentId"
        const val MESSAGE_ID = "$ID/messageId"
        const val CONTENT_ID = "$ID/contentId"
        const val POSITION = "$ID/position"
        const val BLOB_ID = "$ID/blobId"
        const val FILE_NAME = "$ID/fileName"
        const val MIME_TYPE = "$ID/mimeType"
        const val SIZE_BYTES = "$ID/sizeBytes"
        const val INLINE_CID = "$ID/inlineCid"
        const val SHARE_ID = "$ID/shareId"
        const val SHARE_KEY = "$ID/shareKey"
        const val SHARE_EXPIRES_AT_EPOCH_MS = "$ID/shareExpiresAtEpochMs"
        const val UNAVAILABLE = "$ID/unavailable"
    }
}

/** Every field of a [MailAttachment] but its derived key; the only input to [MailAttachment.create]. */
data class MailAttachmentValues(
    val messageId: String,
    val contentId: String,
    val position: Int,
    val blobId: String,
    val fileName: String,
    val mimeType: String = "",
    val sizeBytes: Long,
    val inlineCid: String = "",
    val shareId: String = "",
    val shareKey: String = "",
    val shareExpiresAtEpochMs: Long = 0L,
    val unavailable: Boolean = false,
)

/** Every field of a stored row, for a replace-write: `existing.values().copy(…)`. */
fun MailAttachment.values(): MailAttachmentValues = MailAttachmentValues(
    messageId = messageId.get(),
    contentId = contentId.get(),
    position = position.get().toInt(),
    blobId = blobId.get(),
    fileName = fileName.get(),
    mimeType = mimeType.get(),
    sizeBytes = sizeBytes.get(),
    inlineCid = inlineCid.get(),
    shareId = shareId.get(),
    shareKey = shareKey.get(),
    shareExpiresAtEpochMs = shareExpiresAtEpochMs.get(),
    unavailable = unavailable.get(),
)

/** Field accessors for a projected [MailAttachment] row. */
val Entity<out MailAttachment>.attachmentId: TString get() = getFieldValue(MailAttachment.Field.ATTACHMENT_ID)

val Entity<out MailAttachment>.messageId: TString get() = getFieldValue(MailAttachment.Field.MESSAGE_ID)

val Entity<out MailAttachment>.contentId: TString get() = getFieldValue(MailAttachment.Field.CONTENT_ID)

val Entity<out MailAttachment>.fileName: TString get() = getFieldValue(MailAttachment.Field.FILE_NAME)

val Entity<out MailAttachment>.position: TInteger get() = getFieldValue(MailAttachment.Field.POSITION)

val Entity<out MailAttachment>.mimeType: TString get() = getFieldValue(MailAttachment.Field.MIME_TYPE)

val Entity<out MailAttachment>.sizeBytes: TInteger get() = getFieldValue(MailAttachment.Field.SIZE_BYTES)

val Entity<out MailAttachment>.unavailable: TBoolean get() = getFieldValue(MailAttachment.Field.UNAVAILABLE)

interface MailAttachmentDataIdProvider : CompositeDataIdProvider<MailAttachment> {

    override val schema: StringDataIdProviderSchema
        get() = Schema

    companion object {
        const val ID = "tenshu/mail/attachment/dataIdProvider"

        val Schema: StringDataIdProviderSchema = stringDataId(
            id = ID,
            fieldRef = MailAttachment.Field.ATTACHMENT_ID,
        )
    }
}
