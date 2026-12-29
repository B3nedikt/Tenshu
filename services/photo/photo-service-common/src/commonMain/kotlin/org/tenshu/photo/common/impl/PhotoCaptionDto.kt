package org.tenshu.photo.common.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.photo.PhotoCaption

internal class PhotoCaptionDto(
    fieldValues: List<Data?>,
) : CompositeDto(fieldValues), PhotoCaption {

    override val schema: CompositeSchema
        get() = PhotoCaption.Schema
}
