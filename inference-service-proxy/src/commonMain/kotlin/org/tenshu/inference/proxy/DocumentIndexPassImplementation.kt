package org.tenshu.inference.proxy

import org.tenshu.core.Data
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.sync.ScheduledRunDeferred

/**
 * What the scheduled document pass needs, composed in Control's graph (`drive-content-search.md`
 * §14, §17): the ONE [DocumentPassRunner] — over the ONE [DocumentIndexer] `filesContaining`'s
 * index is filled by — that the Models screen's *Index now* also starts passes through.
 *
 * ⚠⚠ One runner, so a press and the schedule share one single flight: two would be none.
 */
class DocumentPassComponents(
    val runner: DocumentPassRunner,
)

/** [org.tenshu.inference.DocumentIndexPass]. */
internal class DocumentIndexPassImplementation(
    private val components: DocumentPassComponents,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        executionContext: ExecutionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        // ⚠ The image pass's bar, asked by the runner before anything is walked: idle and charging,
        // never on a platform that cannot tell (`IndexingConditions.Never`). A lighter bar for text
        // is CS-D7's to argue, with a measurement; until then a document pass is held to the same.
        // ⚠ `null` — nothing to do here (off, paused, no index) — is asked first: a device that
        // never switched this on must not be woken again in fifteen minutes to be told so.
        val result = components.runner.runScheduled(executionContext) ?: return null as T
        if (result.deferred) {
            throw ScheduledRunDeferred(
                MEDIA_INDEX_RETRY_MS,
                "DocumentIndexPass deferred: device not idle and charging, or a pressed pass took over",
            )
        }
        return null as T
    }
}
