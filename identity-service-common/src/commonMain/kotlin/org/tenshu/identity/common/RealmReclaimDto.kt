package org.tenshu.identity.common

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.identity.RealmReclaim

/** Wire DTO for [RealmReclaim]. */
class RealmReclaimDto(
    fieldValues: List<Data?>,
) : RealmReclaim, CompositeDto(fieldValues)
