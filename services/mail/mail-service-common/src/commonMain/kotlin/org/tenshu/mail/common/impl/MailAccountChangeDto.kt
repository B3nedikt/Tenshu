package org.tenshu.mail.common.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.mail.MailAccountChange

internal class MailAccountChangeDto(
    fieldValues: List<Data?>,
) : CompositeDto(fieldValues), MailAccountChange {

    override val schema: CompositeSchema
        get() = MailAccountChange.Schema
}
