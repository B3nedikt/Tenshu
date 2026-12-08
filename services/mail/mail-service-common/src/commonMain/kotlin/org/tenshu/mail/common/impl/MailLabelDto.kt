package org.tenshu.mail.common.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.mail.MailLabel

internal class MailLabelDto(
    fieldValues: List<Data?>,
) : CompositeDto(fieldValues), MailLabel {

    override val schema: CompositeSchema
        get() = MailLabel.Schema
}
