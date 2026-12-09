package org.tenshu.mail.client.impl

import org.tenshu.core.common.impl.OperationRo
import org.tenshu.core.core.TContext
import org.tenshu.core.request.RequestChain
import org.tenshu.core.request.RequestObject
import org.tenshu.core.toTBoolean
import org.tenshu.core.toTString
import org.tenshu.mail.CreateMailLabel
import org.tenshu.mail.UpdateMailLabel
import org.tenshu.mail.DeleteMailLabel
import org.tenshu.mail.ReorderMailLabel
import org.tenshu.mail.ApplyMailLabel
import org.tenshu.mail.RemoveMailLabel

/*
 * Client ROs for the label operations. ⚠⚠ Each MUST also be registered in `mailServiceClientModule`.
 */

internal class CreateMailLabelRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), CreateMailLabel {

    override fun createMailLabel(labelId: String, kind: String, name: String, color: String, parentId: String?, notify: Boolean): RequestObject = send(
        buildMap {
            put(CreateMailLabel.Params.LABEL_ID, labelId.toTString(context))
            put(CreateMailLabel.Params.KIND, kind.toTString(context))
            put(CreateMailLabel.Params.NAME, name.toTString(context))
            put(CreateMailLabel.Params.COLOR, color.toTString(context))
            if (parentId != null) put(CreateMailLabel.Params.PARENT_ID, parentId.toTString(context))
            put(CreateMailLabel.Params.NOTIFY, notify.toTBoolean(context))
        }
    )
}

internal class UpdateMailLabelRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), UpdateMailLabel {

    override fun updateMailLabel(labelId: String, name: String, color: String, notify: Boolean): RequestObject = send(
        buildMap {
            put(UpdateMailLabel.Params.LABEL_ID, labelId.toTString(context))
            put(UpdateMailLabel.Params.NAME, name.toTString(context))
            put(UpdateMailLabel.Params.COLOR, color.toTString(context))
            put(UpdateMailLabel.Params.NOTIFY, notify.toTBoolean(context))
        }
    )
}

internal class DeleteMailLabelRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), DeleteMailLabel {

    override fun deleteMailLabel(labelId: String): RequestObject = send(
        buildMap {
            put(DeleteMailLabel.Params.LABEL_ID, labelId.toTString(context))
        }
    )
}

internal class ReorderMailLabelRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), ReorderMailLabel {

    override fun reorderMailLabel(labelId: String, beforeLabelId: String?): RequestObject = send(
        buildMap {
            put(ReorderMailLabel.Params.LABEL_ID, labelId.toTString(context))
            if (beforeLabelId != null) put(ReorderMailLabel.Params.BEFORE_LABEL_ID, beforeLabelId.toTString(context))
        }
    )
}

internal class ApplyMailLabelRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), ApplyMailLabel {

    override fun applyMailLabel(messageId: String, labelId: String): RequestObject = send(
        buildMap {
            put(ApplyMailLabel.Params.MESSAGE_ID, messageId.toTString(context))
            put(ApplyMailLabel.Params.LABEL_ID, labelId.toTString(context))
        }
    )
}

internal class RemoveMailLabelRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), RemoveMailLabel {

    override fun removeMailLabel(messageId: String, labelId: String): RequestObject = send(
        buildMap {
            put(RemoveMailLabel.Params.MESSAGE_ID, messageId.toTString(context))
            put(RemoveMailLabel.Params.LABEL_ID, labelId.toTString(context))
        }
    )
}
