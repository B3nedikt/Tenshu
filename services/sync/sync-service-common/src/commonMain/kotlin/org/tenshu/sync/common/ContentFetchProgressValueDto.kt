package org.tenshu.sync.common

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.sync.ContentFetchProgressValue

internal class ContentFetchProgressValueDto(
    fieldValues: List<Data?>
) : ContentFetchProgressValue, CompositeDto(fieldValues)
