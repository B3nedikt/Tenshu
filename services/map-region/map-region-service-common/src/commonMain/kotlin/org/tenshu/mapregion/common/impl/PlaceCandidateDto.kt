package org.tenshu.mapregion.common.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.mapregion.PlaceCandidate
import org.tenshu.core.schema.CompositeSchema

internal class PlaceCandidateDto(
    fieldValues: List<Data?>,
) : CompositeDto(fieldValues), PlaceCandidate {
    override val schema: CompositeSchema get() = PlaceCandidate.Schema
}
