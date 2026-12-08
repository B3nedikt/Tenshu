package org.tenshu.inference.common.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.inference.ContentSearchUnavailable

internal class ContentSearchUnavailableDto(
    fieldValues: List<Data?>,
) : CompositeDto(fieldValues), ContentSearchUnavailable {

    override val schema: CompositeSchema get() = ContentSearchUnavailable.Schema
}
