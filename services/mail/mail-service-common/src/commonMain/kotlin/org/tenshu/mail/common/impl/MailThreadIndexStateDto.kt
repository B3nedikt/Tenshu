package org.tenshu.mail.common.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.mail.MailThreadIndexState

internal class MailThreadIndexStateDto(
    fieldValues: List<Data?>,
) : CompositeDto(fieldValues), MailThreadIndexState {

    override val schema: CompositeSchema
        get() = MailThreadIndexState.Schema
}
