package org.tenshu.identity.common

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.identity.ReceivedLeave

/** Wire DTO for [ReceivedLeave]. */
class ReceivedLeaveDto(
    fieldValues: List<Data?>,
) : ReceivedLeave, CompositeDto(fieldValues)
