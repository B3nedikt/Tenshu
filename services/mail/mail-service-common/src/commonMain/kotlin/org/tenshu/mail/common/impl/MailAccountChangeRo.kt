package org.tenshu.mail.common.impl

import org.tenshu.core.common.impl.CompositeRo
import org.tenshu.core.core.TContext
import org.tenshu.core.request.RequestChain
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.mail.MailAccountChange

/** Typed RO that implements [MailAccountChange] so chain DSL predicates see a typed receiver. */
internal class MailAccountChangeRo(
    requestChain: RequestChain,
    context: TContext,
    schema: CompositeSchema,
) : CompositeRo(
    requestChain = requestChain,
    context = context,
    schema = schema,
), MailAccountChange {
    override val schema: CompositeSchema = schema
}
