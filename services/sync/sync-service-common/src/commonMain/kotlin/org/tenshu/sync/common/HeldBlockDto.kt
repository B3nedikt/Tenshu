package org.tenshu.sync.common

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto

class HeldBlockDto(fieldValues: List<Data?>) : HeldBlock, CompositeDto(fieldValues)
