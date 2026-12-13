package org.tenshu.mail

import org.tenshu.core.Composite
import org.tenshu.core.Operation
import org.tenshu.core.TBoolean
import org.tenshu.core.TByteArray
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.core.findOperation
import org.tenshu.core.entity.CompositeDataIdProvider
import org.tenshu.core.entity.Entity
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.core.number.TInteger
import org.tenshu.core.relation.Property
import org.tenshu.core.relation.dynamicProperty
import org.tenshu.core.relation.valueProperty
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.boolean
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.int
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.string
import org.tenshu.core.schema.stringDataId
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.ContentReferencing
import org.tenshu.core.trait.PrimaryContent
import org.tenshu.core.trait.SyncStrategy
import org.tenshu.core.trait.Syncable
import org.tenshu.core.trait.TerminalOperation

/**
 * One **content piece** of one version of a message's content
 * (`docs/proposals/mail-private-email-service.md` §3.8): an attachment, or, with [kind]
 * [Kind.BODY], the full body of a message whose body is too long or too rich for the row
 * (`MailMessage.bodyFormat`), or, with [Kind.SOURCE], the bytes an imported message was read from.
 *
 * Personal-realm `Syncable(Eager)`. The row is the piece's details and, while it is in transit,
 * where to fetch its bytes; the bytes themselves are not in the row. They are [Bytes], an
 * `OnDemand` property on the realm's content plane, addressed by [ContentRef].
 *
 * ## ⚠⚠ A message's attachments are the rows of its current `contentId`
 *
 * `MailMessageMerger` takes a message's content whole from one device, and `MailMessage.contentId`
 * is part of that content. So the pieces of a message are exactly the rows whose
 * [messageId] **and** [contentId] match the message row — never "every row naming the message".
 * Changing a draft's attachments mints a new `contentId` and writes the whole set again under it
 * (`AddMailAttachment`, `RemoveMailAttachment`); the rows of a superseded `contentId` stay until
 * the draft is sent or deleted, except those the minting device collects while it is open
 * (`removeOwnSupersededVersions` in the proxy). Two devices that change a draft's attachments at
 * once each leave a complete set, and the merge picks one of them whole.
 *
 * ## Where the bytes are
 *
 *  - **On this device**, under [localPathOf] `(`[blobId]`)` in the proxy's file store, once this
 *    device has them: it attached the file, it fetched it from the share, or it pulled it from
 *    the content plane.
 *  - **On the content plane of the user's realm**, the durable copy every device of the user can
 *    pull ([Bytes], keyed by [ContentRef] = [blobId]). A device that holds the bytes publishes
 *    them there; the relay frees them once no row references them.
 *  - **In transit**, as the share [shareId] sealed under [shareKey], from the moment the message
 *    is sent until [shareExpiresAtEpochMs]: how the bytes reach **another user**. ⚠ A delivery
 *    buffer, never the durable copy.
 */
interface MailAttachment : Composite {

    override val schema: CompositeSchema get() = Schema

    /** [idFor] of [contentId] and [position]: the row key. */
    val attachmentId: TString get() = getField(Field.ATTACHMENT_ID)

    val messageId: TString get() = getField(Field.MESSAGE_ID)

    /** The `MailMessage.contentId` this row belongs to. */
    val contentId: TString get() = getField(Field.CONTENT_ID)

    /** Its place among the message's attachments, from `0`; `0` for the body and source pieces. */
    val position: TInteger get() = getField(Field.POSITION)

    /**
     * One of [Kind]. ⚠⚠ Only [Kind.ATTACHMENT] is an attachment: listed, counted by
     * `MailMessage.attachmentCount`, and sent. Every other kind, and any kind this version does not
     * know, is none of those.
     */
    val kind: TString get() = getField(Field.KIND)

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
            traits = listOf(
                MailAttachmentDataIdProvider.Schema,
                Syncable(SyncStrategy.Eager),
                // [Bytes] is content-plane content. Code-side schema metadata, never serialised.
                ContentReferencing.Schema,
            ),
            fields = {
                string(Field.ATTACHMENT_ID)
                string(Field.MESSAGE_ID)
                string(Field.CONTENT_ID)
                int(Field.POSITION)
                string(Field.KIND)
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

        /** The key of the body piece of [contentId]: one per content version. */
        fun bodyIdFor(contentId: String): String = "$contentId|body"

        /** The key of the source piece of [contentId]: one per content version. */
        fun sourceIdFor(contentId: String): String = "$contentId|source"

        /** The key of a piece with these values. */
        fun idFor(values: MailAttachmentValues): String = when (values.kind) {
            Kind.BODY -> bodyIdFor(values.contentId)
            Kind.SOURCE -> sourceIdFor(values.contentId)
            else -> idFor(values.contentId, values.position)
        }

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
                    idFor(values),
                    messageId,
                    contentId,
                    position.toLong(),
                    kind,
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
        const val KIND = "$ID/kind"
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

    /** What a content piece is. */
    object Kind {
        /** An attachment, counted by `MailMessage.attachmentCount`. */
        const val ATTACHMENT = ""

        /** The full body of a message whose `bodyFormat` is not inline; at most one per content version. */
        const val BODY = "BODY"

        /**
         * The bytes an imported message was read from, exactly as the file held them, so a later
         * `MailMime` can read it again (`ImportMailMessage`). At most one per content version.
         * ⚠⚠ Never listed, counted, sent or offered as an attachment.
         */
        const val SOURCE = "SOURCE"
    }
}

/** Every field of a [MailAttachment] but its derived key; the only input to [MailAttachment.create]. */
data class MailAttachmentValues(
    val messageId: String,
    val contentId: String,
    val position: Int,
    val kind: String = MailAttachment.Kind.ATTACHMENT,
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
    kind = kind.get(),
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

val Entity<out MailAttachment>.kind: TString get() = getFieldValue(MailAttachment.Field.KIND)

val Entity<out MailAttachment>.mimeType: TString get() = getFieldValue(MailAttachment.Field.MIME_TYPE)

val Entity<out MailAttachment>.sizeBytes: TInteger get() = getFieldValue(MailAttachment.Field.SIZE_BYTES)

val Entity<out MailAttachment>.unavailable: TBoolean get() = getFieldValue(MailAttachment.Field.UNAVAILABLE)

val Entity<out MailAttachment>.inlineCid: TString get() = getFieldValue(MailAttachment.Field.INLINE_CID)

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

/** True for the body piece. */
val MailAttachment.isBody: Boolean get() = kind.get() == MailAttachment.Kind.BODY

/** True for an attachment, the one kind that is listed, counted and sent. */
val MailAttachment.isAttachment: Boolean get() = kind.get() == MailAttachment.Kind.ATTACHMENT

/** True for the source piece of an imported message. */
val MailAttachment.isSource: Boolean get() = kind.get() == MailAttachment.Kind.SOURCE

private val mailAttachmentBytes: Property.Dynamic<TByteArray> = dynamicProperty<MailAttachment, TByteArray>(
    id = "${MailAttachment.ID}/bytes",
    receiver = MailAttachment.Schema,
    traits = listOf(Syncable(SyncStrategy.OnDemand), PrimaryContent()),
) { getBytes() }

/**
 * A content piece's bytes on the realm's **content plane**: CEK-sealed chunks every device of the
 * user can pull, the `Workout.Streams` shape. On a device they live in the file store under
 * [MailAttachment.localPathOf]; a device without them pulls them on demand
 * (`GetMailAttachmentData`).
 */
val MailAttachment.Companion.Bytes: Property.Dynamic<TByteArray> get() = mailAttachmentBytes

private val mailAttachmentContentRef: Property.Value<TString> =
    valueProperty(id = "${MailAttachment.ID}/contentRef", schema = TString.Schema)

/**
 * The content identity [Bytes] is addressed by: the row's [MailAttachment.blobId], in a named
 * slot bound to `ContentReferencing.CONTENT_ID`.
 *
 * ⚠⚠ **Set on every save, never left to a bare composite.** The slot lives in the row's property
 * map, and a payload without it declares no content: the relay would free bytes a row still names.
 * `saveMailAttachmentRow` in `:mail-service-proxy` is the one writer.
 *
 * Per blob, not per row: a draft's set written again under a new `contentId` names the same blobs,
 * so the bytes are uploaded once however often the set changes, and stay while any row names them.
 */
val MailAttachment.Companion.ContentRef: Property.Value<TString> get() = mailAttachmentContentRef

/** The on-demand resolver of [Bytes]: reads this device's copy, `null` when it has none. */
fun MailAttachment.getBytes(): TByteArray =
    findOperation<GetMailAttachmentBytes>(GetMailAttachmentBytes.ID).getBytes(this)

interface GetMailAttachmentBytes : Operation {

    override val schema: OperationSchema get() = Schema

    fun getBytes(attachment: MailAttachment): TByteArray

    companion object {
        const val ID = "${MailService.ID}/getMailAttachmentBytes"

        val Schema = operation(
            id = ID,
            receiver = MailAttachment.Schema.toType(),
            params = {
                composite(id = Params.ATTACHMENT, type = MailAttachment.Schema)
            },
            traits = listOf(TerminalOperation.Schema),
        )
    }

    object Params {
        const val ATTACHMENT = "$ID/attachment"
    }
}
