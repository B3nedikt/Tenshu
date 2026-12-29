package org.tenshu.sync.common

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.sync.SchemaHoldStatus

internal class SchemaHoldStatusDto(
    fieldValues: List<Data?>,
) : CompositeDto(fieldValues), SchemaHoldStatus {

    override val schema: CompositeSchema
        get() = SchemaHoldStatus.Schema
}
