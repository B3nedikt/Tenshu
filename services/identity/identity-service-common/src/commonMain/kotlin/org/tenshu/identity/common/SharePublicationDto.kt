package org.tenshu.identity.common

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.identity.SharePublication

/** Wire DTO for [SharePublication]. */
class SharePublicationDto(
    fieldValues: List<Data?>,
) : SharePublication, CompositeDto(fieldValues)
