package org.tenshu.photo.common.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.photo.PreviewBackfillStatus

internal class PreviewBackfillStatusDto(
    fieldValues: List<Data?>,
) : CompositeDto(fieldValues), PreviewBackfillStatus {

    override val schema: CompositeSchema
        get() = PreviewBackfillStatus.Schema
}
