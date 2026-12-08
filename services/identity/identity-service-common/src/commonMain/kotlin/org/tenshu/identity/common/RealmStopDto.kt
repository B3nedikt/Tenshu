package org.tenshu.identity.common

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.identity.RealmStop

/** Wire DTO for [RealmStop]. */
class RealmStopDto(
    fieldValues: List<Data?>,
) : RealmStop, CompositeDto(fieldValues)
