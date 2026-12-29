package org.tenshu.mapregion.common.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.mapregion.PlaceSearchUnavailableError
import org.tenshu.core.schema.CompositeSchema

internal class PlaceSearchUnavailableErrorDto(
    fieldValues: List<Data?>,
) : CompositeDto(fieldValues), PlaceSearchUnavailableError {
    override val schema: CompositeSchema get() = PlaceSearchUnavailableError.Schema
}
