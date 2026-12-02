package org.tenshu.identity.common

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.identity.RealmRewrap

/** Wire DTO for [RealmRewrap] (SL-3 re-seal pass). */
class RealmRewrapDto(
    fieldValues: List<Data?>,
) : RealmRewrap, CompositeDto(fieldValues)
