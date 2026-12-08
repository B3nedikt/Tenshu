package org.tenshu.mail.common.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.mail.MailLabelEntry

internal class MailLabelEntryDto(
    fieldValues: List<Data?>,
) : CompositeDto(fieldValues), MailLabelEntry {

    override val schema: CompositeSchema
        get() = MailLabelEntry.Schema
}
