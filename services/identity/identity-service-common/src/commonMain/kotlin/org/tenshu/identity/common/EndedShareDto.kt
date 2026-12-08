package org.tenshu.identity.common

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.identity.EndedShare

/** Wire DTO for [EndedShare]. */
class EndedShareDto(
    fieldValues: List<Data?>,
) : EndedShare, CompositeDto(fieldValues)
