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
 * One label or user folder the user made (`docs/proposals/mail-private-email-service.md` §3.6,
 * *Labels, starred and user folders*).
 *
 * Personal-realm `Syncable(Eager)`. A [Kind.LABEL] is put on messages by `MailLabelEntry` rows,
 * any number per message; a [Kind.FOLDER] is a value of `MailMessage.folder`, exactly one per
 * message. Both nest under a [parentId] of their own kind.
 *
 * ## Two registers, each with its own stamp
 *
 *  - **Definition**: [name], [color], [notify], stamped [editedAtEpochMs].
 *  - **Place**: [order], stamped [orderChangedAtEpochMs].
 *
 * `MailLabelMerger` takes each register from the side with the greater stamp, so a rename on one
 * device and a reorder on another both survive. [kind] and [parentId] are fixed at creation.
 *
 * ⚠⚠ [labelId] must never look like a system folder or label ([isValidId]): a user folder's id is
 * stored in `MailMessage.folder` beside `INBOX`, `ARCHIVE` and the folders a newer version adds.
 */
interface MailLabel : Composite {

    override val schema: CompositeSchema get() = Schema

    /** The row key, minted by the client ([isValidId]). For a folder, also the `folder` value. */
    val labelId: TString get() = getField(Field.LABEL_ID)

    /** One of [Kind]. Fixed at creation. */
    val kind: TString get() = getField(Field.KIND)

    /** The label or folder this one is nested under, or `""` for the top level. Fixed at creation. */
    val parentId: TString get() = getField(Field.PARENT_ID)

    val name: TString get() = getField(Field.NAME)

    /** `#RRGGBB`, or `""` for the default colour. */
    val color: TString get() = getField(Field.COLOR)

    /** Whether mail arriving in this folder notifies. Proton's per-folder switch; kept for labels too. */
    val notify: TBoolean get() = getField(Field.NOTIFY)

    /** When [name], [color] or [notify] last changed. */
    val editedAtEpochMs: TInteger get() = getField(Field.EDITED_AT_EPOCH_MS)

    /** Sort order among its siblings, ascending, [ORDER_STEP] apart when first written. */
    val order: TInteger get() = getField(Field.ORDER)

    /** When [order] last changed. */
    val orderChangedAtEpochMs: TInteger get() = getField(Field.ORDER_CHANGED_AT_EPOCH_MS)

    object Kind {
        const val LABEL = "LABEL"
        const val FOLDER = "FOLDER"

        val ALL: Set<String> = setOf(LABEL, FOLDER)
    }

    companion object {
        const val ID = "tenshu/mail/label"

        /**
         * The system label for starred mail: a `MailLabelEntry` with this label id, and no
         * `MailLabel` row. Shaped like a system name, so no user label can take it.
         */
        const val STARRED = "STARRED"

        /** The system labels. They have no row, cannot be renamed or deleted. */
        val SYSTEM: Set<String> = setOf(STARRED)

        const val MAX_NAME_LENGTH = 100

        /** How deep labels nest: a top-level one and two levels under it. */
        const val MAX_DEPTH = 3

        /** The gap left between adjacent [order] values, so a reorder is usually one write. */
        const val ORDER_STEP = 1_000L

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            // ⚠⚠ `ConflictStrategy.Merge`, or `MailLabelMerger` is never asked.
            traits = listOf(MailLabelDataIdProvider.Schema, Syncable(SyncStrategy.Eager, ConflictStrategy.Merge)),
            fields = {
                string(Field.LABEL_ID)
                string(Field.KIND)
                string(Field.PARENT_ID)
                string(Field.NAME)
                string(Field.COLOR)
                boolean(Field.NOTIFY)
                int(Field.EDITED_AT_EPOCH_MS)
                int(Field.ORDER)
                int(Field.ORDER_CHANGED_AT_EPOCH_MS)
            }
        )

        /**
         * Whether [labelId] may name a label: a well-formed folder value
         * ([MailFolder.isWellFormed]), shaped unlike a system name ([MailFolder.isSystemShaped]),
         * and without the `|` that separates the two halves of a `MailLabelEntry` key.
         *
         * ⚠ Unlike a system name in **any** case: `spam` would become a respelling of a `SPAM` a
         * later version adds, and that version would then refuse the folder its mail is in. So an
         * id needs a character no system name has (the app's are `l-` and hex).
         */
        fun isValidId(labelId: String): Boolean =
            MailFolder.isWellFormed(labelId) && !MailFolder.isSystemShaped(labelId.uppercase()) && '|' !in labelId

        /** Not blank, at most [MAX_NAME_LENGTH] characters, no control character. */
        fun isValidName(name: String): Boolean =
            name.isNotBlank() && name.length <= MAX_NAME_LENGTH && name.none { it.isISOControl() }

        /** `""` or `#RRGGBB`. */
        fun isValidColor(color: String): Boolean =
            color.isEmpty() || (color.length == 7 && color[0] == '#' && color.drop(1).all { it in "0123456789abcdefABCDEF" })

        fun create(context: TContext, values: MailLabelValues): MailLabel = with(values) {
            context.create(
                type = ID,
                fields = listOf(
                    labelId, kind, parentId, name, color, notify, editedAtEpochMs, order, orderChangedAtEpochMs,
                ),
            )
        }
    }

    object Field {
        const val LABEL_ID = "$ID/labelId"
        const val KIND = "$ID/kind"
        const val PARENT_ID = "$ID/parentId"
        const val NAME = "$ID/name"
        const val COLOR = "$ID/color"
        const val NOTIFY = "$ID/notify"
        const val EDITED_AT_EPOCH_MS = "$ID/editedAtEpochMs"
        const val ORDER = "$ID/order"
        const val ORDER_CHANGED_AT_EPOCH_MS = "$ID/orderChangedAtEpochMs"
    }
}

/** Every field of a [MailLabel]; the only input to [MailLabel.create]. */
data class MailLabelValues(
    val labelId: String,
    val kind: String,
    val parentId: String = "",
    val name: String,
    val color: String = "",
    val notify: Boolean = true,
    val editedAtEpochMs: Long = 0L,
    val order: Long = 0L,
    val orderChangedAtEpochMs: Long = 0L,
)

/** Every field of a stored row, for a replace-write: `existing.values().copy(…)`. */
fun MailLabel.values(): MailLabelValues = MailLabelValues(
    labelId = labelId.get(),
    kind = kind.get(),
    parentId = parentId.get(),
    name = name.get(),
    color = color.get(),
    notify = notify.get(),
    editedAtEpochMs = editedAtEpochMs.get(),
    order = order.get(),
    orderChangedAtEpochMs = orderChangedAtEpochMs.get(),
)

/** Field accessors for a projected [MailLabel] row. */
val Entity<out MailLabel>.labelId: TString get() = getFieldValue(MailLabel.Field.LABEL_ID)

val Entity<out MailLabel>.kind: TString get() = getFieldValue(MailLabel.Field.KIND)

val Entity<out MailLabel>.parentId: TString get() = getFieldValue(MailLabel.Field.PARENT_ID)

val Entity<out MailLabel>.name: TString get() = getFieldValue(MailLabel.Field.NAME)

val Entity<out MailLabel>.color: TString get() = getFieldValue(MailLabel.Field.COLOR)

val Entity<out MailLabel>.notify: TBoolean get() = getFieldValue(MailLabel.Field.NOTIFY)

val Entity<out MailLabel>.order: TInteger get() = getFieldValue(MailLabel.Field.ORDER)

interface MailLabelDataIdProvider : CompositeDataIdProvider<MailLabel> {

    override val schema: StringDataIdProviderSchema
        get() = Schema

    companion object {
        const val ID = "tenshu/mail/label/dataIdProvider"

        val Schema: StringDataIdProviderSchema = stringDataId(
            id = ID,
            fieldRef = MailLabel.Field.LABEL_ID,
        )
    }
}
