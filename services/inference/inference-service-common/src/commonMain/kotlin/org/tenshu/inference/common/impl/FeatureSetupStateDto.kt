package org.tenshu.inference.common.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.inference.FeatureSetupState

internal class FeatureSetupStateDto(
    fieldValues: List<Data?>,
) : CompositeDto(fieldValues), FeatureSetupState {

    override val schema: CompositeSchema get() = FeatureSetupState.Schema
}
