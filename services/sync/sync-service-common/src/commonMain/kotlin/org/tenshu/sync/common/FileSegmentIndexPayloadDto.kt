package org.tenshu.sync.common

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.sync.FileSegmentIndexPayload
import org.tenshu.sync.FileSegmentRef

internal class FileSegmentRefDto(
    fieldValues: List<Data?>
) : FileSegmentRef, CompositeDto(fieldValues)

internal class FileSegmentIndexPayloadDto(
    fieldValues: List<Data?>
) : FileSegmentIndexPayload, CompositeDto(fieldValues)
