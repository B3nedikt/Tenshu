package org.tenshu.sync.common

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.sync.ServiceHeldError

internal class ServiceHeldErrorDto(fieldValues: List<Data?>) : ServiceHeldError, CompositeDto(fieldValues) {

    /** ⚠ Diagnostics only: a renderer maps the type to copy, never this string. */
    override fun toString(): String = "Write refused: ${serviceId.get()} waits for an update on this device"
}
