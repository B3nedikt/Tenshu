package org.tenshu.inference.proxy

import org.tenshu.core.Data
import org.tenshu.core.TenshuException
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.inference.IndexPassRefused

/**
 * [org.tenshu.inference.StartDocumentIndexPass] — *Index now* for documents
 * (`drive-content-search.md` §17): start a pass through the ONE [DocumentPassRunner], or say why not.
 *
 * ⚠⚠ The refusals are the runner's, asked before anything runs ([DocumentPassRunner.start]); this
 * only turns each into [IndexPassRefused], so a screen hears "paused" or "switched off" at the tap
 * rather than a success over a pass that walks nothing.
 */
internal class StartDocumentIndexPassImplementation(
    private val runner: DocumentPassRunner,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        executionContext: ExecutionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        when (runner.start(executionContext)) {
            DocumentPassStart.STARTED -> Unit
            DocumentPassStart.NO_INDEX ->
                refuse(executionContext, IndexPassRefused.Reasons.NO_INDEX, "This device has no full-text index.")
            DocumentPassStart.PAUSED ->
                refuse(executionContext, IndexPassRefused.Reasons.PAUSED, "Indexing is paused on this device.")
            DocumentPassStart.NO_CONSENT ->
                refuse(
                    executionContext,
                    IndexPassRefused.Reasons.NO_CONSENT,
                    "Searching inside documents is switched off for this realm or this device.",
                )
            DocumentPassStart.NOT_READY ->
                refuse(
                    executionContext,
                    IndexPassRefused.Reasons.NOT_READY,
                    "This device is not in a state to index documents right now.",
                )
        }
        return null as T
    }

    private fun refuse(executionContext: ExecutionContext, reason: String, message: String): Nothing =
        throw TenshuException(IndexPassRefused.create(context = executionContext.context, reason = reason, message = message))
}
