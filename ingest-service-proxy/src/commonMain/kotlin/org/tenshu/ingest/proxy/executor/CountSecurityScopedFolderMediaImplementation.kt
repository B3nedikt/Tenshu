package org.tenshu.ingest.proxy.executor

import org.tenshu.core.Data
import org.tenshu.core.InvalidParameter
import org.tenshu.core.TString
import org.tenshu.core.TenshuException
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.read
import org.tenshu.core.ingest.CountSecurityScopedFolderMedia
import org.tenshu.core.number.toTInteger
import org.tenshu.ingest.proxy.SecurityScopedFolderMediaCounter

internal class CountSecurityScopedFolderMediaImplementation(
    private val counter: SecurityScopedFolderMediaCounter?,
) : AsyncOperationImplementation {
    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        executionContext: ExecutionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val grant: TString = params.read(CountSecurityScopedFolderMedia.Params.GRANT)
        // ⚠ Never 0 for "could not look": that is the false "0 items" this operation replaces.
        val count = counter?.count(grant.get()) ?: throw TenshuException(
            InvalidParameter.create(
                context = executionContext.context,
                name = CountSecurityScopedFolderMedia.Params.GRANT,
                reason = InvalidParameter.Reasons.GONE,
            ),
        )
        return count.toTInteger(executionContext.context) as T
    }
}
