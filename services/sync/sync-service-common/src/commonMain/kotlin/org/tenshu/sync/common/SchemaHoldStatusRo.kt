package org.tenshu.sync.common

import org.tenshu.core.common.impl.CompositeRo
import org.tenshu.core.core.TContext
import org.tenshu.core.request.RequestChain
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.sync.SchemaHoldStatus

/**
 * The client-side [SchemaHoldStatus]. Registered in `syncServiceCommonModule`, which the proxy
 * and every client load: an app reads the row through a chain, and a composite a client chain
 * projects needs its `roFactory` where the client resolves it.
 */
internal class SchemaHoldStatusRo(
    requestChain: RequestChain,
    context: TContext,
    schema: CompositeSchema,
) : CompositeRo(
    requestChain = requestChain,
    context = context,
    schema = schema,
), SchemaHoldStatus {
    override val schema: CompositeSchema = schema
}
