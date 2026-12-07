package org.tenshu.sync.proxy.impl

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.withTimeoutOrNull
import org.tenshu.core.Data
import org.tenshu.core.StreamElement
import org.tenshu.core.TString
import org.tenshu.core.common.impl.StreamElementValueDto
import org.tenshu.core.common.proxy.ContentFetchProgressSnapshot
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.read
import org.tenshu.core.common.proxy.onDemandResolution
import org.tenshu.core.core.TContext
import org.tenshu.core.core.dataFactory
import org.tenshu.core.number.TInteger
import org.tenshu.sync.ContentFetchProgress
import org.tenshu.sync.ContentFetchProgressValue

/**
 * Serves the [ContentFetchProgress] **stream** op (`drive-content-preview.md` §2.2): pushes a
 * [ContentFetchProgressValue] on every change the resolver reports for one OnDemand fetch, and `End` when that fetch
 * finishes. Its source is the resolver's in-memory holder, never the synced store.
 *
 * ⚠⚠ It ends when the fetch it watched finishes, and after [registrationGraceMs] when no fetch ever starts (the bytes
 * were already here, or the read failed before reaching the relay). The grace covers only the ordering race: the client
 * subscribes just before its read, which navigates and searches before it fetches. The collector is the stream's own
 * job ([SessionContext.launchStreamJob]), so the client's `EndStream`, a resubscribe of its id, or the session's end
 * also cancels it: a viewer that closes mid-download stops the pushes at once.
 */
internal class ContentFetchProgressImplementation(
    private val registrationGraceMs: Long = REGISTRATION_GRACE_MS,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val entityType = params.read<TString>(ContentFetchProgress.Params.ENTITY_TYPE).get()
        val entityKey = params.read<TString>(ContentFetchProgress.Params.ENTITY_KEY).get()
        val propertyId = params.read<TString>(ContentFetchProgress.Params.PROPERTY_ID).get()
        val streamId = params.read<TInteger>(ContentFetchProgress.Params.STREAM_ID).get()

        val context = sessionContext.context
        val connection = sessionContext.clientConnection
        val progress = context.onDemandResolution()?.contentFetchProgress(entityType, entityKey, propertyId)

        sessionContext.launchStreamJob(streamId) {
            if (progress == null || !awaitFetch(progress)) {
                connection.send(endElement(context, streamId))
                return@launchStreamJob
            }
            // `null` once the fetch is gone: sent as End, and the collection stops.
            progress
                .transformWhile { snapshot ->
                    emit(snapshot)
                    snapshot != null
                }
                .collect { snapshot ->
                    if (snapshot != null) {
                        connection.send(StreamElementValueDto(streamId, snapshot.toWire(context)))
                    } else {
                        connection.send(endElement(context, streamId))
                    }
                }
        }

        return null as T
    }

    private suspend fun awaitFetch(progress: Flow<ContentFetchProgressSnapshot?>): Boolean =
        withTimeoutOrNull(registrationGraceMs) { progress.filterNotNull().first() } != null

    companion object {
        /** How long a subscriber waits for its read to start fetching. */
        const val REGISTRATION_GRACE_MS = 10_000L
    }
}

private fun ContentFetchProgressSnapshot.toWire(context: TContext): ContentFetchProgressValue =
    ContentFetchProgressValue.create(context, writtenBytes, totalBytes)

/** A no-error `StreamElement.End` for [streamId]: normal stream completion. Mirrors StreamRegistry. */
private fun endElement(context: TContext, streamId: Long): Data =
    context.dataFactory().createComposite<StreamElement<*>>(
        type = StreamElement.End.ID,
        fields = listOf<Data?>(
            context.dataFactory().createValue("tenshu/core/number/integer", streamId),
        ),
    )
