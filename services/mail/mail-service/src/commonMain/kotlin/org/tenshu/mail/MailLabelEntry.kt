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
import org.tenshu.core.trait.ConflictStrategy
import org.tenshu.core.trait.SyncStrategy
import org.tenshu.core.trait.Syncable

/**
 * Whether one message carries one label (`docs/proposals/mail-private-email-service.md` §3.6,
 * *Labels, starred and user folders*). Keyed `"$messageId|$labelId"`, the `AlbumEntry` precedent.
 *
 * Personal-realm `Syncable(Eager)`. A label on `MailMessage` itself would be a set field, which
 * merges as a union with no removal; one row per pair lets a removal win.
 *
 * ## ⚠⚠ A user's removal is a row, not a delete
 *
 * A message carries the label while its row is [applied]. When the **user** takes a label off,
 * the row stays, with `applied = false` and `byUser = true`. It is not deleted: sync accepts a
 * write made after a tombstone as a recreate (`docs/sync/design.md` §2.6), so a second device
 * applying the label automatically (a filter, at collect) after the user's delete would bring it
 * back. A row that says "removed, by the user" outranks any automatic row in `MailLabelEntryMerger`
 * whatever the stamps.
 *
 * The rows **are** deleted, each with its tombstone, when the message is deleted for good or the
 * label is deleted: then nothing is left to show the row on.
 *
 * ## The rules for writers
 *
 *  - A user's change is `byUser = true`, stamped past the clock and past the stored stamp.
 *  - An automatic application writes **only when no row exists**, `byUser = false`, stamp `0`.
 *    So two devices that apply the same label to the same collected message write the same row.
 *  - A change that changes nothing writes nothing.
 */
interface MailLabelEntry : Composite {

    override val schema: CompositeSchema get() = Schema

    /** [keyOf] `(`[messageId]`, `[labelId]`)`: the row key. */
    val key: TString get() = getField(Field.KEY)

    val messageId: TString get() = getField(Field.MESSAGE_ID)

    /** A `MailLabel.labelId` of kind `LABEL`, or a system label ([MailLabel.STARRED]). */
    val labelId: TString get() = getField(Field.LABEL_ID)

    /**
     * The message's listing date ([listingDateOf]) when the row was written, so a label view can
     * page newest first without reading the messages. ⚠ Denormalised: a draft's date moves with
     * every edit and the row keeps the one it was written with.
     */
    val sortKey: TInteger get() = getField(Field.SORT_KEY)

    /** Whether the message carries the label. `false` only for a removal the user made. */
    val applied: TBoolean get() = getField(Field.APPLIED)

    /** ⚠ Whether the user set [applied]. A user's choice beats an automatic one, whatever the stamps. */
    val byUser: TBoolean get() = getField(Field.BY_USER)

    /** When [applied] was last set; `0` for an automatic application. */
    val changedAtEpochMs: TInteger get() = getField(Field.CHANGED_AT_EPOCH_MS)

    companion object {
        const val ID = "tenshu/mail/labelEntry"

        /**
         * ⚠ A label id never contains `|` ([MailLabel.isValidId]), so the key splits at its last
         * `|` whatever the message id holds.
         */
        fun keyOf(messageId: String, labelId: String): String = "$messageId|$labelId"

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            // ⚠⚠ `ConflictStrategy.Merge`, or `MailLabelEntryMerger` is never asked and a later
            // automatic block replaces a user's removal.
            traits = listOf(MailLabelEntryDataIdProvider.Schema, Syncable(SyncStrategy.Eager, ConflictStrategy.Merge)),
            fields = {
                string(Field.KEY)
                string(Field.MESSAGE_ID)
                string(Field.LABEL_ID)
                int(Field.SORT_KEY)
                boolean(Field.APPLIED)
                boolean(Field.BY_USER)
                int(Field.CHANGED_AT_EPOCH_MS)
            }
        )

        fun create(context: TContext, values: MailLabelEntryValues): MailLabelEntry = with(values) {
            context.create(
                type = ID,
                fields = listOf(keyOf(messageId, labelId), messageId, labelId, sortKey, applied, byUser, changedAtEpochMs),
            )
        }

        /** When to sort a message by: received for received mail, sent for sent mail, last edit for a draft. */
        fun listingDateOf(message: MailMessage): Long {
            val sent = message.sentAtEpochMs.get()
            return when {
                !message.isOwn -> message.receivedAtEpochMs.get().takeIf { it > 0L } ?: sent
                sent > 0L -> sent
                else -> message.editedAtEpochMs.get()
            }
        }
    }

    object Field {
        const val KEY = "$ID/key"
        const val MESSAGE_ID = "$ID/messageId"
        const val LABEL_ID = "$ID/labelId"
        const val SORT_KEY = "$ID/sortKey"
        const val APPLIED = "$ID/applied"
        const val BY_USER = "$ID/byUser"
        const val CHANGED_AT_EPOCH_MS = "$ID/changedAtEpochMs"
    }
}

/** Every field of a [MailLabelEntry] but its derived key; the only input to [MailLabelEntry.create]. */
data class MailLabelEntryValues(
    val messageId: String,
    val labelId: String,
    val sortKey: Long = 0L,
    val applied: Boolean,
    val byUser: Boolean,
    val changedAtEpochMs: Long = 0L,
)

fun MailLabelEntry.values(): MailLabelEntryValues = MailLabelEntryValues(
    messageId = messageId.get(),
    labelId = labelId.get(),
    sortKey = sortKey.get(),
    applied = applied.get(),
    byUser = byUser.get(),
    changedAtEpochMs = changedAtEpochMs.get(),
)

/** Field accessors for a projected [MailLabelEntry] row. */
val Entity<out MailLabelEntry>.messageId: TString get() = getFieldValue(MailLabelEntry.Field.MESSAGE_ID)

val Entity<out MailLabelEntry>.labelId: TString get() = getFieldValue(MailLabelEntry.Field.LABEL_ID)

val Entity<out MailLabelEntry>.applied: TBoolean get() = getFieldValue(MailLabelEntry.Field.APPLIED)

val Entity<out MailLabelEntry>.sortKey: TInteger get() = getFieldValue(MailLabelEntry.Field.SORT_KEY)

interface MailLabelEntryDataIdProvider : CompositeDataIdProvider<MailLabelEntry> {

    override val schema: StringDataIdProviderSchema
        get() = Schema

    companion object {
        const val ID = "tenshu/mail/labelEntry/dataIdProvider"

        val Schema: StringDataIdProviderSchema = stringDataId(
            id = ID,
            fieldRef = MailLabelEntry.Field.KEY,
        )
    }
}
