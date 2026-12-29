package org.tenshu.mail.common.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.mail.MailView

internal class MailViewDto(
    fieldValues: List<Data?>,
) : CompositeDto(fieldValues), MailView {

    override val schema: CompositeSchema
        get() = MailView.Schema
}
