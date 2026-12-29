package org.tenshu.mail.common.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.mail.MailListing

internal class MailListingDto(
    fieldValues: List<Data?>,
) : CompositeDto(fieldValues), MailListing {

    override val schema: CompositeSchema
        get() = MailListing.Schema
}
