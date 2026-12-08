package org.tenshu.mail

import org.tenshu.core.Data
import org.tenshu.core.Operation
import org.tenshu.core.TResult
import org.tenshu.core.asTaskInteractor
import org.tenshu.core.core.findOperation
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.boolean
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.string
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

/*
 * The label and user-folder operations (`docs/proposals/mail-private-email-service.md` §3.6,
 * *Labels, starred and user folders*). Local writes only; sync carries the rows.
 */

/**
 * Make a label or a user folder (`docs/proposals/mail-private-email-service.md` §3.6).
 *
 * [labelId] is minted by the caller, once, so a retry after a write that was not acknowledged does
 * not make a second label: creating an id that exists with the same kind and parent succeeds and
 * changes nothing. Fails with a typed `InvalidParameter` for an id that is malformed or shaped like
 * a system name, a [kind] that is not one of [MailLabel.Kind], a blank or overlong name, a colour
 * that is not `#RRGGBB`, a [parentId] that does not exist or is of the other kind, nesting deeper
 * than [MailLabel.MAX_DEPTH], or an id that exists as something else. The new label goes last among
 * its siblings.
 */
suspend fun MailService.createMailLabel(labelId: String, kind: String, name: String, color: String, parentId: String? = null, notify: Boolean = true): TResult<Data?> =
    findOperation<CreateMailLabel>(CreateMailLabel.ID)
        .createMailLabel(labelId, kind, name, color, parentId, notify)
        .asTaskInteractor<Data?>()
        .execute()

interface CreateMailLabel : Operation {

    override val schema: OperationSchema get() = Schema

    fun createMailLabel(labelId: String, kind: String, name: String, color: String, parentId: String?, notify: Boolean): RequestObject

    companion object {
        const val ID = "${MailService.ID}/createMailLabel"

        val Schema = operation(
            id = ID,
            receiver = MailService.Schema.toType(),
            params = {
                string(id = Params.LABEL_ID)
                string(id = Params.KIND)
                string(id = Params.NAME)
                string(id = Params.COLOR)
                string(id = Params.PARENT_ID, isOptional = true)
                boolean(id = Params.NOTIFY)
            },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val LABEL_ID = "$ID/labelId"
        const val KIND = "$ID/kind"
        const val NAME = "$ID/name"
        const val COLOR = "$ID/color"
        const val PARENT_ID = "$ID/parentId"
        const val NOTIFY = "$ID/notify"
    }
}

/**
 * Rename a label or folder, or change its colour or notification switch. A change that changes
 * nothing writes nothing. Fails for a label that does not exist (system labels have no row), a
 * blank or overlong name, or a malformed colour.
 */
suspend fun MailService.updateMailLabel(labelId: String, name: String, color: String, notify: Boolean): TResult<Data?> =
    findOperation<UpdateMailLabel>(UpdateMailLabel.ID)
        .updateMailLabel(labelId, name, color, notify)
        .asTaskInteractor<Data?>()
        .execute()

interface UpdateMailLabel : Operation {

    override val schema: OperationSchema get() = Schema

    fun updateMailLabel(labelId: String, name: String, color: String, notify: Boolean): RequestObject

    companion object {
        const val ID = "${MailService.ID}/updateMailLabel"

        val Schema = operation(
            id = ID,
            receiver = MailService.Schema.toType(),
            params = {
                string(id = Params.LABEL_ID)
                string(id = Params.NAME)
                string(id = Params.COLOR)
                boolean(id = Params.NOTIFY)
            },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val LABEL_ID = "$ID/labelId"
        const val NAME = "$ID/name"
        const val COLOR = "$ID/color"
        const val NOTIFY = "$ID/notify"
    }
}

/**
 * Delete a label or folder for good, on every device, with every `MailLabelEntry` of it.
 *
 * ⚠ A folder's mail is not moved: a listing shows mail in a folder that no longer exists under
 * Archive (`MailFolder.listedAs`). Labels and folders nested under it are shown at the top level.
 * Deleting one that does not exist succeeds; a system label cannot be deleted (`OUT_OF_RANGE`).
 */
suspend fun MailService.deleteMailLabel(labelId: String): TResult<Data?> =
    findOperation<DeleteMailLabel>(DeleteMailLabel.ID)
        .deleteMailLabel(labelId)
        .asTaskInteractor<Data?>()
        .execute()

interface DeleteMailLabel : Operation {

    override val schema: OperationSchema get() = Schema

    fun deleteMailLabel(labelId: String): RequestObject

    companion object {
        const val ID = "${MailService.ID}/deleteMailLabel"

        val Schema = operation(
            id = ID,
            receiver = MailService.Schema.toType(),
            params = {
                string(id = Params.LABEL_ID)
            },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val LABEL_ID = "$ID/labelId"
    }
}

/**
 * Move a label or folder among its siblings: just before [beforeLabelId], or last when it is
 * `null`. Usually one write; the siblings are renumbered only when there is no gap left. Fails for
 * a label that does not exist, or a [beforeLabelId] that is not a sibling of it.
 */
suspend fun MailService.reorderMailLabel(labelId: String, beforeLabelId: String? = null): TResult<Data?> =
    findOperation<ReorderMailLabel>(ReorderMailLabel.ID)
        .reorderMailLabel(labelId, beforeLabelId)
        .asTaskInteractor<Data?>()
        .execute()

interface ReorderMailLabel : Operation {

    override val schema: OperationSchema get() = Schema

    fun reorderMailLabel(labelId: String, beforeLabelId: String?): RequestObject

    companion object {
        const val ID = "${MailService.ID}/reorderMailLabel"

        val Schema = operation(
            id = ID,
            receiver = MailService.Schema.toType(),
            params = {
                string(id = Params.LABEL_ID)
                string(id = Params.BEFORE_LABEL_ID, isOptional = true)
            },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val LABEL_ID = "$ID/labelId"
        const val BEFORE_LABEL_ID = "$ID/beforeLabelId"
    }
}

/**
 * Put a label on a message, as the user. [labelId] is a label of kind `LABEL` that exists, or
 * [MailLabel.STARRED]. ⚠ Not for a folder: a message is moved into a folder ([moveMailMessage]).
 * Fails for a message that does not exist (`GONE`), a label that does not exist (`GONE`) or a
 * folder (`OUT_OF_RANGE`). Applying a label the user already applied writes nothing.
 */
suspend fun MailService.applyMailLabel(messageId: String, labelId: String): TResult<Data?> =
    findOperation<ApplyMailLabel>(ApplyMailLabel.ID)
        .applyMailLabel(messageId, labelId)
        .asTaskInteractor<Data?>()
        .execute()

interface ApplyMailLabel : Operation {

    override val schema: OperationSchema get() = Schema

    fun applyMailLabel(messageId: String, labelId: String): RequestObject

    companion object {
        const val ID = "${MailService.ID}/applyMailLabel"

        val Schema = operation(
            id = ID,
            receiver = MailService.Schema.toType(),
            params = {
                string(id = Params.MESSAGE_ID)
                string(id = Params.LABEL_ID)
            },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val MESSAGE_ID = "$ID/messageId"
        const val LABEL_ID = "$ID/labelId"
    }
}

/**
 * Take a label off a message, as the user. The removal is kept as a row (see `MailLabelEntry`), so
 * no device's automatic application brings the label back. Removing a label the message does not
 * carry writes nothing. Fails only for a malformed label id.
 */
suspend fun MailService.removeMailLabel(messageId: String, labelId: String): TResult<Data?> =
    findOperation<RemoveMailLabel>(RemoveMailLabel.ID)
        .removeMailLabel(messageId, labelId)
        .asTaskInteractor<Data?>()
        .execute()

interface RemoveMailLabel : Operation {

    override val schema: OperationSchema get() = Schema

    fun removeMailLabel(messageId: String, labelId: String): RequestObject

    companion object {
        const val ID = "${MailService.ID}/removeMailLabel"

        val Schema = operation(
            id = ID,
            receiver = MailService.Schema.toType(),
            params = {
                string(id = Params.MESSAGE_ID)
                string(id = Params.LABEL_ID)
            },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val MESSAGE_ID = "$ID/messageId"
        const val LABEL_ID = "$ID/labelId"
    }
}

/** Star a message: put the system label [MailLabel.STARRED] on it. */
suspend fun MailService.starMailMessage(messageId: String): TResult<Data?> = applyMailLabel(messageId, MailLabel.STARRED)

/** Take the star off a message. */
suspend fun MailService.unstarMailMessage(messageId: String): TResult<Data?> = removeMailLabel(messageId, MailLabel.STARRED)
