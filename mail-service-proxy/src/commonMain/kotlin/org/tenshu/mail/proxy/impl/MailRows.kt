package org.tenshu.mail.proxy.impl

import org.tenshu.core.InvalidParameter
import org.tenshu.core.TenshuException
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.entity.DataId
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailMessageValues
import org.tenshu.mail.values

internal fun ExecutionContext.mailMessageDataId(messageId: String): DataId =
    DataId.StringDataId.create(context = context, type = MailMessage.ID, keyValue = messageId)

/** One message by id, or `null`. */
internal fun ExecutionContext.mailMessageById(messageId: String): MailMessage? =
    database.getData(mailMessageDataId(messageId)) as? MailMessage

/** One message by id, or a typed `gone` failure naming [paramId]. */
internal fun ExecutionContext.requireMailMessage(messageId: String, paramId: String): MailMessage =
    mailMessageById(messageId) ?: throw invalid(paramId, InvalidParameter.Reasons.GONE)

/** A typed failure. ⚠ Never a sentence: the app writes the copy (`docs/agent.md`, Errors). */
internal fun ExecutionContext.invalid(paramId: String, reason: String): TenshuException =
    TenshuException(InvalidParameter.create(context, name = paramId, reason = reason))

/**
 * A new stamp: past the clock **and** past [storedStamp].
 *
 * ⚠⚠ `MailMessageMerger` prefers the side with the greater stamp, register by register, so a
 * change stamped at or below what another device already holds would lose to it and quietly undo
 * what the user just did — on a device whose clock is slow, that is every change.
 */
internal fun advancedStamp(nowEpochMs: Long, storedStamp: Long): Long = maxOf(nowEpochMs, storedStamp + 1)

/**
 * The newest state stamp anywhere on the row. A state change is stamped past **this**, not just
 * past its own register's stamp: a device with a slow clock that has already seen a later change
 * to one register then still stamps its next change to another register after it.
 */
internal fun MailMessageValues.latestStateStamp(): Long =
    maxOf(folderChangedAtEpochMs, readChangedAtEpochMs, snoozeChangedAtEpochMs, categoryChangedAtEpochMs)

/** [existing] moved to [folder]; only the folder register changes. */
internal fun ExecutionContext.withFolder(existing: MailMessage, folder: String, nowEpochMs: Long): MailMessage {
    val values = existing.values()
    return MailMessage.create(
        context,
        values.copy(folder = folder, folderChangedAtEpochMs = advancedStamp(nowEpochMs, values.latestStateStamp())),
    )
}

/** [existing] marked [read] or unread; only the read register changes. */
internal fun ExecutionContext.withRead(existing: MailMessage, read: Boolean, nowEpochMs: Long): MailMessage {
    val values = existing.values()
    return MailMessage.create(
        context,
        values.copy(read = read, readChangedAtEpochMs = advancedStamp(nowEpochMs, values.latestStateStamp())),
    )
}
