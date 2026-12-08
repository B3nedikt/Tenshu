package org.tenshu.sync.common

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.sync.ShareAvailability

/** Wire DTO for [ShareAvailability]. */
internal class ShareAvailabilityDto(
    fieldValues: List<Data?>,
) : ShareAvailability, CompositeDto(fieldValues)
