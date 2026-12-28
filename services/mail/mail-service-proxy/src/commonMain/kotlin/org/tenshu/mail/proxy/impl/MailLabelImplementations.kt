package org.tenshu.mail.proxy.impl

import org.tenshu.core.Data
import org.tenshu.core.InvalidParameter
import org.tenshu.core.TBoolean
import org.tenshu.core.TString
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.common.proxy.executor.read
import org.tenshu.core.common.relation.relationReference
import org.tenshu.core.entity.DataId
import org.tenshu.mail.ApplyMailLabel
import org.tenshu.mail.CreateMailLabel
import org.tenshu.mail.DeleteMailLabel
import org.tenshu.mail.MailAccountChange
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailLabelEntry
import org.tenshu.mail.MailLabelEntryValues
import org.tenshu.mail.MailLabelValues
import org.tenshu.mail.MailService
import org.tenshu.mail.RemoveMailLabel
import org.tenshu.mail.ReorderMailLabel
import org.tenshu.mail.UpdateMailLabel
import org.tenshu.mail.proxy.MailProxyComponents
import org.tenshu.mail.values
import org.tenshu.sync.common.TombstoneEmitter

/*
 * Labels, starred and user folders (`docs/proposals/mail-private-email-service.md` §3.6). Local
 * writes only. Every state change is stamped past the clock and past the stored stamp, and a change
 * that changes nothing writes nothing (the two writer rules of §3.6).
 */

// ── rows ─────────────────────────────────────────────────────────────────────

internal fun SessionContext.mailLabelDataId(labelId: String): DataId =
    DataId.StringDataId.create(context = context, type = MailLabel.ID, keyValue = labelId)

internal fun SessionContext.mailLabelById(labelId: String): MailLabel? =
    database.getData(mailLabelDataId(labelId)) as? MailLabel

/** Every label and user folder this device holds. */
internal fun SessionContext.mailLabelRows(): List<MailLabel> =
    (database.getArrayData(relationReference(MailService.Relations.LABELS))?.toList() ?: emptyList())
        .filterIsInstance<MailLabel>()

internal fun SessionContext.labelEntryDataId(messageId: String, labelId: String): DataId =
    DataId.StringDataId.create(context = context, type = MailLabelEntry.ID, keyValue = MailLabelEntry.keyOf(messageId, labelId))

internal fun SessionContext.labelEntry(messageId: String, labelId: String): MailLabelEntry? =
    database.getData(labelEntryDataId(messageId, labelId)) as? MailLabelEntry

/** Every membership row this device holds, applied or removed. */
internal fun SessionContext.labelEntryRows(): List<MailLabelEntry> =
    (database.getArrayData(relationReference(MailService.Relations.LABEL_ENTRIES))?.toList() ?: emptyList())
        .filterIsInstance<MailLabelEntry>()

/** Whether [folder] is a user folder that exists here: a [MailLabel] of kind `FOLDER`. */
internal fun SessionContext.isExistingUserFolder(folder: String): Boolean =
    mailLabelById(folder)?.kind?.get() == MailLabel.Kind.FOLDER

/**
 * Deletes [rows] here and, through one tombstone each, on every device. For the cascades only: a
 * message deleted for good, a label deleted. ⚠ Never for a user's removal of a label from a
 * message, which must stay a row (`MailLabelEntry`).
 */
internal fun SessionContext.deleteLabelEntries(rows: List<MailLabelEntry>, tombstoneEmitter: TombstoneEmitter?) {
    for (row in rows) {
        val dataId = labelEntryDataId(row.messageId.get(), row.labelId.get())
        deleteData(dataId)
        tombstoneEmitter?.emit(targetEntityId = dataId, targetEntityType = MailLabelEntry.ID)
    }
}

/** How deep [labelId] sits: `0` at the top level. A missing parent ends the walk, and so does a loop. */
private fun SessionContext.depthOf(labelId: String): Int {
    var depth = 0
    val seen = HashSet<String>()
    var current = mailLabelById(labelId)?.parentId?.get().orEmpty()
    while (current.isNotEmpty() && seen.add(current)) {
        val parent = mailLabelById(current) ?: break
        depth++
        current = parent.parentId.get()
    }
    return depth
}

/**
 * Puts [labelId] on [messageId] **automatically**: the seam a filter applied at collect uses.
 *
 * ⚠⚠ Writes only when there is no row for the pair at all, `byUser = false`, stamp `0`. A row the
 * user wrote, applied or removed, is never touched, and `MailLabelEntryMerger` makes a user's row
 * beat this one on every device whatever arrives later. Writes nothing for a folder or for a
 * label that is gone. Returns whether it wrote.
 */
fun SessionContext.applyMailLabelAutomatically(messageId: String, labelId: String): Boolean {
    val isLabel = labelId in MailLabel.SYSTEM || mailLabelById(labelId)?.kind?.get() == MailLabel.Kind.LABEL
    if (!isLabel || labelEntry(messageId, labelId) != null) return false
    val message = mailMessageById(messageId)
    saveData(
        MailLabelEntry.create(
            context,
            MailLabelEntryValues(
                messageId = messageId,
                labelId = labelId,
                sortKey = message?.let(MailLabelEntry::listingDateOf) ?: 0L,
                applied = true,
                byUser = false,
            ),
        )
    )
    return true
}

// ── labels and folders ───────────────────────────────────────────────────────

internal class CreateMailLabelImplementation(
    private val nowEpochMs: () -> Long,
) : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val labelId = params.read<TString>(CreateMailLabel.Params.LABEL_ID).get()
        val kind = params.read<TString>(CreateMailLabel.Params.KIND).get()
        val name = params.read<TString>(CreateMailLabel.Params.NAME).get()
        val color = params.read<TString>(CreateMailLabel.Params.COLOR).get()
        val parentId = (params?.get(CreateMailLabel.Params.PARENT_ID) as? TString)?.get().orEmpty()
        val notify = params.read<TBoolean>(CreateMailLabel.Params.NOTIFY).get()

        if (!MailLabel.isValidId(labelId)) {
            throw sessionContext.invalid(CreateMailLabel.Params.LABEL_ID, InvalidParameter.Reasons.BAD_FORMAT)
        }
        if (kind !in MailLabel.Kind.ALL) throw sessionContext.invalid(CreateMailLabel.Params.KIND, InvalidParameter.Reasons.BAD_FORMAT)
        if (!MailLabel.isValidName(name)) {
            val reason = if (name.isBlank()) InvalidParameter.Reasons.EMPTY else InvalidParameter.Reasons.BAD_FORMAT
            throw sessionContext.invalid(CreateMailLabel.Params.NAME, reason)
        }
        if (!MailLabel.isValidColor(color)) throw sessionContext.invalid(CreateMailLabel.Params.COLOR, InvalidParameter.Reasons.BAD_FORMAT)
        if (parentId.isNotEmpty()) {
            val parent = sessionContext.mailLabelById(parentId)
                ?: throw sessionContext.invalid(CreateMailLabel.Params.PARENT_ID, InvalidParameter.Reasons.GONE)
            if (parent.kind.get() != kind || sessionContext.depthOf(parentId) + 1 >= MailLabel.MAX_DEPTH) {
                throw sessionContext.invalid(CreateMailLabel.Params.PARENT_ID, InvalidParameter.Reasons.OUT_OF_RANGE)
            }
        }
        val existing = sessionContext.mailLabelById(labelId)
        if (existing != null) {
            // A retry of a create that was written but not acknowledged: nothing to do.
            if (existing.kind.get() == kind && existing.parentId.get() == parentId) return null as T
            throw sessionContext.invalid(CreateMailLabel.Params.LABEL_ID, InvalidParameter.Reasons.OUT_OF_RANGE)
        }

        val now = nowEpochMs()
        val last = sessionContext.mailLabelRows()
            .filter { it.kind.get() == kind && it.parentId.get() == parentId }
            .maxOfOrNull { it.order.get() } ?: 0L
        sessionContext.saveData(
            MailLabel.create(
                sessionContext.context,
                MailLabelValues(
                    labelId = labelId,
                    kind = kind,
                    parentId = parentId,
                    name = name,
                    color = color,
                    notify = notify,
                    editedAtEpochMs = now,
                    order = last + MailLabel.ORDER_STEP,
                    orderChangedAtEpochMs = now,
                ),
            )
        )
        return null as T
    }
}

internal class UpdateMailLabelImplementation(
    private val nowEpochMs: () -> Long,
) : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val labelId = params.read<TString>(UpdateMailLabel.Params.LABEL_ID).get()
        val name = params.read<TString>(UpdateMailLabel.Params.NAME).get()
        val color = params.read<TString>(UpdateMailLabel.Params.COLOR).get()
        val notify = params.read<TBoolean>(UpdateMailLabel.Params.NOTIFY).get()

        if (labelId in MailLabel.SYSTEM) throw sessionContext.invalid(UpdateMailLabel.Params.LABEL_ID, InvalidParameter.Reasons.OUT_OF_RANGE)
        if (!MailLabel.isValidName(name)) {
            val reason = if (name.isBlank()) InvalidParameter.Reasons.EMPTY else InvalidParameter.Reasons.BAD_FORMAT
            throw sessionContext.invalid(UpdateMailLabel.Params.NAME, reason)
        }
        if (!MailLabel.isValidColor(color)) throw sessionContext.invalid(UpdateMailLabel.Params.COLOR, InvalidParameter.Reasons.BAD_FORMAT)
        val existing = sessionContext.mailLabelById(labelId)
            ?: throw sessionContext.invalid(UpdateMailLabel.Params.LABEL_ID, InvalidParameter.Reasons.GONE)
        val values = existing.values()
        if (values.name == name && values.color == color && values.notify == notify) return null as T
        sessionContext.saveData(
            MailLabel.create(
                sessionContext.context,
                values.copy(name = name, color = color, notify = notify, editedAtEpochMs = advancedStamp(nowEpochMs(), values.editedAtEpochMs)),
            )
        )
        return null as T
    }
}

/**
 * Deletes the label row and every membership row of it, each with its tombstone. ⚠ Emitted even
 * when this device holds no such row: another device may hold one this one has not pulled yet.
 */
internal class DeleteMailLabelImplementation(
    private val components: MailProxyComponents,
) : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val labelId = params.read<TString>(DeleteMailLabel.Params.LABEL_ID).get()
        if (labelId in MailLabel.SYSTEM) throw sessionContext.invalid(DeleteMailLabel.Params.LABEL_ID, InvalidParameter.Reasons.OUT_OF_RANGE)
        if (!MailLabel.isValidId(labelId)) throw sessionContext.invalid(DeleteMailLabel.Params.LABEL_ID, InvalidParameter.Reasons.BAD_FORMAT)

        val dataId = sessionContext.mailLabelDataId(labelId)
        sessionContext.deleteData(dataId)
        components.tombstoneEmitter?.emit(targetEntityId = dataId, targetEntityType = MailLabel.ID)
        sessionContext.deleteLabelEntries(
            sessionContext.labelEntryRows().filter { it.labelId.get() == labelId },
            components.tombstoneEmitter,
        )
        return null as T
    }
}

internal class ReorderMailLabelImplementation(
    private val nowEpochMs: () -> Long,
) : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val labelId = params.read<TString>(ReorderMailLabel.Params.LABEL_ID).get()
        val beforeId = (params?.get(ReorderMailLabel.Params.BEFORE_LABEL_ID) as? TString)?.get()?.takeIf { it.isNotEmpty() }

        val label = sessionContext.mailLabelById(labelId)
            ?: throw sessionContext.invalid(ReorderMailLabel.Params.LABEL_ID, InvalidParameter.Reasons.GONE)
        val siblings = sessionContext.mailLabelRows()
            .filter { it.kind.get() == label.kind.get() && it.parentId.get() == label.parentId.get() }
            .sortedWith(compareBy<MailLabel> { it.order.get() }.thenBy { it.labelId.get() })
        val others = siblings.filter { it.labelId.get() != labelId }
        val at = if (beforeId == null) {
            others.size
        } else {
            others.indexOfFirst { it.labelId.get() == beforeId }
                .takeIf { it >= 0 } ?: throw sessionContext.invalid(ReorderMailLabel.Params.BEFORE_LABEL_ID, InvalidParameter.Reasons.OUT_OF_RANGE)
        }
        val wanted = others.toMutableList().apply { add(at, label) }
        // Already there: a no-op stamped "now" would undo another device's real reorder.
        if (wanted.map { it.labelId.get() } == siblings.map { it.labelId.get() }) return null as T

        val now = nowEpochMs()
        val lower = wanted.getOrNull(at - 1)?.order?.get()
        val upper = wanted.getOrNull(at + 1)?.order?.get()
        val between = when {
            lower == null && upper == null -> MailLabel.ORDER_STEP
            lower == null -> upper!! - MailLabel.ORDER_STEP
            upper == null -> lower + MailLabel.ORDER_STEP
            upper - lower >= 2 -> lower + (upper - lower) / 2
            else -> null
        }
        val writes: Map<MailLabel, Long> = if (between != null) {
            mapOf(label to between)
        } else {
            // No gap left: renumber the siblings, writing only the rows whose order moves.
            wanted.withIndex()
                .associate { (index, row) -> row to (index + 1) * MailLabel.ORDER_STEP }
                .filter { (row, order) -> row.order.get() != order }
        }
        for ((row, order) in writes) {
            val values = row.values()
            sessionContext.saveData(
                MailLabel.create(
                    sessionContext.context,
                    values.copy(order = order, orderChangedAtEpochMs = advancedStamp(now, values.orderChangedAtEpochMs)),
                )
            )
        }
        return null as T
    }
}

// ── membership ───────────────────────────────────────────────────────────────

internal class ApplyMailLabelImplementation(
    private val nowEpochMs: () -> Long,
) : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val messageId = params.read<TString>(ApplyMailLabel.Params.MESSAGE_ID).get()
        val labelId = params.read<TString>(ApplyMailLabel.Params.LABEL_ID).get()

        if (labelId !in MailLabel.SYSTEM) {
            val label = sessionContext.mailLabelById(labelId)
                ?: throw sessionContext.invalid(ApplyMailLabel.Params.LABEL_ID, InvalidParameter.Reasons.GONE)
            // A folder is a place, not a label: a message is moved into it.
            if (label.kind.get() != MailLabel.Kind.LABEL) {
                throw sessionContext.invalid(ApplyMailLabel.Params.LABEL_ID, InvalidParameter.Reasons.OUT_OF_RANGE)
            }
        }
        val message = sessionContext.requireMailMessage(messageId, ApplyMailLabel.Params.MESSAGE_ID)
        val existing = sessionContext.labelEntry(messageId, labelId)
        // An automatic row is written over as the user's, so the user's choice is what a concurrent removal is weighed against.
        if (existing != null && existing.applied.get() && existing.byUser.get()) return null as T
        // Starred is the server's `\Flagged` on an account's message (§3.11 *Mail's changes on the server*).
        if (labelId == MailLabel.STARRED && existing?.applied?.get() != true) {
            sessionContext.queueAccountChange(listOf(message), MailAccountChange.Kind.STAR, nowEpochMs())
        }
        sessionContext.saveData(
            MailLabelEntry.create(
                sessionContext.context,
                MailLabelEntryValues(
                    messageId = messageId,
                    labelId = labelId,
                    sortKey = MailLabelEntry.listingDateOf(message),
                    applied = true,
                    byUser = true,
                    changedAtEpochMs = advancedStamp(nowEpochMs(), existing?.changedAtEpochMs?.get() ?: 0L),
                ),
            )
        )
        return null as T
    }
}

/**
 * ⚠⚠ Keeps the removal as a row (`applied = false`, `byUser = true`) rather than deleting it: a
 * deleted row is brought back by any later automatic write from another device (`MailLabelEntry`).
 */
internal class RemoveMailLabelImplementation(
    private val nowEpochMs: () -> Long,
) : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val messageId = params.read<TString>(RemoveMailLabel.Params.MESSAGE_ID).get()
        val labelId = params.read<TString>(RemoveMailLabel.Params.LABEL_ID).get()

        if (labelId !in MailLabel.SYSTEM && !MailLabel.isValidId(labelId)) {
            throw sessionContext.invalid(RemoveMailLabel.Params.LABEL_ID, InvalidParameter.Reasons.BAD_FORMAT)
        }
        val existing = sessionContext.labelEntry(messageId, labelId) ?: return null as T
        if (!existing.applied.get()) return null as T
        if (labelId == MailLabel.STARRED) {
            sessionContext.mailMessageById(messageId)?.let { sessionContext.queueAccountChange(listOf(it), MailAccountChange.Kind.UNSTAR, nowEpochMs()) }
        }
        val values = existing.values()
        sessionContext.saveData(
            MailLabelEntry.create(
                sessionContext.context,
                values.copy(applied = false, byUser = true, changedAtEpochMs = advancedStamp(nowEpochMs(), values.changedAtEpochMs)),
            )
        )
        return null as T
    }
}
