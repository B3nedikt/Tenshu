package org.tenshu.mail.common.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.mail.MailSyncResult

internal class MailSyncResultDto(
    fieldValues: List<Data?>,
) : CompositeDto(fieldValues), MailSyncResult {

    override val schema: CompositeSchema
        get() = MailSyncResult.Schema
}
