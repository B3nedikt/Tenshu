package org.tenshu.inference.common.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.inference.ModelDownloadUnderWay

internal class ModelDownloadUnderWayDto(
    fieldValues: List<Data?>,
) : CompositeDto(fieldValues), ModelDownloadUnderWay {

    override val schema: CompositeSchema get() = ModelDownloadUnderWay.Schema
}
