package org.tenshu.identity.common

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.identity.OutboundLeave

/** Wire DTO for [OutboundLeave]. */
class OutboundLeaveDto(
    fieldValues: List<Data?>,
) : OutboundLeave, CompositeDto(fieldValues)
