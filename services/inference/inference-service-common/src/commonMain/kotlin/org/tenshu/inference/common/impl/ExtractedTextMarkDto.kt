package org.tenshu.inference.common.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.inference.ExtractedTextMark

internal class ExtractedTextMarkDto(
    fieldValues: List<Data?>,
) : CompositeDto(fieldValues), ExtractedTextMark {

    override val schema: CompositeSchema get() = ExtractedTextMark.Schema
}
