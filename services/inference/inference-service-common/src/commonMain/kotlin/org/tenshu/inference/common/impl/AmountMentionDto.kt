package org.tenshu.inference.common.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.inference.AmountMention

internal class AmountMentionDto(
    fieldValues: List<Data?>,
) : CompositeDto(fieldValues), AmountMention {

    override val schema: CompositeSchema get() = AmountMention.Schema
}
