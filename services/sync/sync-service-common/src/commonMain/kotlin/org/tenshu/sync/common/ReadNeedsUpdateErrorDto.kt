package org.tenshu.sync.common

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.sync.ReadNeedsUpdateError

internal class ReadNeedsUpdateErrorDto(fieldValues: List<Data?>) : ReadNeedsUpdateError, CompositeDto(fieldValues) {

    /** ⚠ Diagnostics only: a renderer maps the type to copy, never this string. */
    override fun toString(): String = "Read refused: ${serviceIds.get()} is ahead of this build and waits for an update"
}
