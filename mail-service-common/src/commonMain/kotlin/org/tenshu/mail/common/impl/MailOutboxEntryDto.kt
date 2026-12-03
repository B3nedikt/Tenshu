package org.tenshu.mail.common.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.mail.MailOutboxEntry

internal class MailOutboxEntryDto(
    fieldValues: List<Data?>,
) : CompositeDto(fieldValues), MailOutboxEntry {

    override val schema: CompositeSchema
        get() = MailOutboxEntry.Schema
}
