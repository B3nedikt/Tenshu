package org.tenshu.mail.proxy

import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TBoolean
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.entity.Entity
import org.tenshu.core.number.TInteger
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailLabelEntry
import org.tenshu.mail.MailLabelEntryValues
import org.tenshu.mail.MailLabelValues
import org.tenshu.sync.common.SemanticMerger

/**
 * Resolves two states of one [MailLabelEntry]: whether a message carries a label
 * (`docs/proposals/mail-private-email-service.md` §3.6, *Labels, starred and user folders*).
 *
 * ## ⚠⚠ The bug this exists for
 *
 * The phone collects a message and a filter labels it; the user takes the label off. The laptop,
 * which had not synced, collects the same message and its filter labels it too, in a later block.
 * Under last-writer-wins the label the user removed is back. So:
 *
 *  - **A user's choice beats an automatic one**, whatever the stamps.
 *  - Then **the later stamp** wins: two choices of the user's, or two automatic ones.
 *  - Then, for an exact tie, **applied** beats removed, so the order is total.
 *  - [MailLabelEntry.sortKey] is the greater of the two.
 *
 * Every rule is a maximum over values, never a preference for an argument, so two devices merging
 * in opposite order agree; `MailLabelMergersTest` runs each case both ways round.
 */
class MailLabelEntryMerger : SemanticMerger {
    override val typeId: String = MailLabelEntry.ID

    /** No rule prefers an argument, and the row has no collection. */
    override val mergesOlderStates: Boolean get() = true

    override fun merge(sessionContext: SessionContext, existing: Data, incoming: Data): Data {
        val a = existing.entryValues()
        val b = incoming.entryValues()
        val winner = maxOf(a, b, ENTRY_ORDER)
        return Entity.create<MailLabelEntry>(
            context = sessionContext.context,
            composite = MailLabelEntry.create(
                sessionContext.context,
                // The key halves are the same on both sides by construction.
                winner.copy(messageId = b.messageId, labelId = b.labelId, sortKey = maxOf(a.sortKey, b.sortKey)),
            ),
        )
    }

    private companion object {
        val ENTRY_ORDER: Comparator<MailLabelEntryValues> = compareBy<MailLabelEntryValues> { it.byUser }
            .thenBy { it.changedAtEpochMs }
            .thenBy { it.applied }
    }
}

/**
 * Resolves two states of one [MailLabel] register by register: the definition (name, colour,
 * notification switch) by [MailLabel.editedAtEpochMs], the place among its siblings by
 * [MailLabel.orderChangedAtEpochMs]. A rename on one device and a reorder on another both survive.
 *
 * Kind and parent are fixed at creation, so both sides carry the same; they are compared as values
 * all the same, so even a collision of two devices' ids converges.
 */
class MailLabelMerger : SemanticMerger {
    override val typeId: String = MailLabel.ID

    override val mergesOlderStates: Boolean get() = true

    override fun merge(sessionContext: SessionContext, existing: Data, incoming: Data): Data {
        val a = existing.labelValues()
        val b = incoming.labelValues()
        val fixed = maxOf(a, b, compareBy<MailLabelValues> { it.kind }.thenBy { it.parentId })
        val definition = maxOf(
            a, b,
            compareBy<MailLabelValues> { it.editedAtEpochMs }.thenBy { it.name }.thenBy { it.color }.thenBy { it.notify },
        )
        val place = maxOf(a, b, compareBy<MailLabelValues> { it.orderChangedAtEpochMs }.thenBy { it.order })
        return Entity.create<MailLabel>(
            context = sessionContext.context,
            composite = MailLabel.create(
                sessionContext.context,
                MailLabelValues(
                    labelId = b.labelId,
                    kind = fixed.kind,
                    parentId = fixed.parentId,
                    name = definition.name,
                    color = definition.color,
                    notify = definition.notify,
                    editedAtEpochMs = definition.editedAtEpochMs,
                    order = place.order,
                    orderChangedAtEpochMs = place.orderChangedAtEpochMs,
                ),
            ),
        )
    }
}

private fun Data.entryValues(): MailLabelEntryValues = MailLabelEntryValues(
    messageId = string(MailLabelEntry.Field.MESSAGE_ID),
    labelId = string(MailLabelEntry.Field.LABEL_ID),
    sortKey = long(MailLabelEntry.Field.SORT_KEY),
    applied = boolean(MailLabelEntry.Field.APPLIED),
    byUser = boolean(MailLabelEntry.Field.BY_USER),
    changedAtEpochMs = long(MailLabelEntry.Field.CHANGED_AT_EPOCH_MS),
)

private fun Data.labelValues(): MailLabelValues = MailLabelValues(
    labelId = string(MailLabel.Field.LABEL_ID),
    kind = string(MailLabel.Field.KIND),
    parentId = string(MailLabel.Field.PARENT_ID),
    name = string(MailLabel.Field.NAME),
    color = string(MailLabel.Field.COLOR),
    notify = boolean(MailLabel.Field.NOTIFY),
    editedAtEpochMs = long(MailLabel.Field.EDITED_AT_EPOCH_MS),
    order = long(MailLabel.Field.ORDER),
    orderChangedAtEpochMs = long(MailLabel.Field.ORDER_CHANGED_AT_EPOCH_MS),
)

// `Entity` or bare `Composite`: the local state and the incoming one arrive in different shapes
// (`MailMessageMerger` carries the same accessors for the same reason).

private fun Data.field(fieldId: String): Data? = when (this) {
    is Entity<*> -> getFieldValue<Data>(fieldId)
    is Composite -> getField<Data>(fieldId)
    else -> null
}

private fun Data.string(fieldId: String): String = (field(fieldId) as? TString)?.get().orEmpty()

private fun Data.boolean(fieldId: String): Boolean = (field(fieldId) as? TBoolean)?.get() ?: false

private fun Data.long(fieldId: String): Long = (field(fieldId) as? TInteger)?.get() ?: 0L
