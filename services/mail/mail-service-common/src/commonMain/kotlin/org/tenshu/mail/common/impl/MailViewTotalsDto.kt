package org.tenshu.mail.common.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.mail.MailViewTotals

internal class MailViewTotalsDto(
    fieldValues: List<Data?>,
) : CompositeDto(fieldValues), MailViewTotals {

    override val schema: CompositeSchema
        get() = MailViewTotals.Schema
}
