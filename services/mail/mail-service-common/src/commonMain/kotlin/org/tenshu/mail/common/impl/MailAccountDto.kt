package org.tenshu.mail.common.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.mail.MailAccount

internal class MailAccountDto(
    fieldValues: List<Data?>,
) : CompositeDto(fieldValues), MailAccount {

    override val schema: CompositeSchema
        get() = MailAccount.Schema
}
