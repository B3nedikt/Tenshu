package org.tenshu.mail.common.impl

import org.tenshu.core.common.impl.CompositeRo
import org.tenshu.core.core.TContext
import org.tenshu.core.request.RequestChain
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.mail.MailLabelEntry

/** Typed RO that implements [MailLabelEntry] so chain DSL predicates see a typed receiver. */
internal class MailLabelEntryRo(
    requestChain: RequestChain,
    context: TContext,
    schema: CompositeSchema,
) : CompositeRo(
    requestChain = requestChain,
    context = context,
    schema = schema,
), MailLabelEntry {
    override val schema: CompositeSchema = schema
}
