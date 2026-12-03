package org.tenshu.inference.common.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.inference.DocumentFacts

internal class DocumentFactsDto(
    fieldValues: List<Data?>,
) : CompositeDto(fieldValues), DocumentFacts {

    override val schema: CompositeSchema get() = DocumentFacts.Schema
}
