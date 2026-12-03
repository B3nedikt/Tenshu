package org.tenshu.ingest.proxy.executor

import org.tenshu.core.Data
import org.tenshu.core.InvalidParameter
import org.tenshu.core.TenshuException
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.ingest.PickSecurityScopedFolder
import org.tenshu.core.toTString
import org.tenshu.ingest.proxy.SecurityScopedFolderPick
import org.tenshu.ingest.proxy.SecurityScopedFolderPicker

internal class PickSecurityScopedFolderImplementation(
    private val picker: SecurityScopedFolderPicker?,
) : AsyncOperationImplementation {
    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        executionContext: ExecutionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val grant = when (val pick = picker?.pick()) {
            is SecurityScopedFolderPick.Granted -> pick.grant
            SecurityScopedFolderPick.RefusedOwnDrive -> throw TenshuException(
                InvalidParameter.create(
                    context = executionContext.context,
                    name = PickSecurityScopedFolder.Refusal.FOLDER,
                    reason = PickSecurityScopedFolder.Refusal.OWN_DRIVE_LOCATION,
                ),
            )
            SecurityScopedFolderPick.Cancelled, null -> ""
        }
        return grant.toTString(executionContext.context) as T
    }
}
