package org.tenshu.inference.common.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.inference.FileTextMatch

internal class FileTextMatchDto(
    fieldValues: List<Data?>,
) : CompositeDto(fieldValues), FileTextMatch {

    override val schema: CompositeSchema get() = FileTextMatch.Schema
}
