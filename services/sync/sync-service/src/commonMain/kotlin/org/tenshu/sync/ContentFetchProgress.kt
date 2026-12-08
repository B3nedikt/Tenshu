package org.tenshu.sync

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import org.tenshu.core.Operation
import org.tenshu.core.StreamCallback
import org.tenshu.core.StreamElement
import org.tenshu.core.TError
import org.tenshu.core.asStreamInteractor
import org.tenshu.core.core.findOperation
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.int
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.string
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.StreamOperation
import org.tenshu.core.trait.TerminalOperation

/**
 * A **push stream** of how far Control has got fetching the OnDemand byte property `(entityType, entityKey,
 * propertyId)` (`drive-content-preview.md` §2.2): one [ContentFetchProgressValue] per fetched chunk, ending when the
 * fetch does. Addressed by the same triple as [OpenContentStream]; a personal file is `(File.ID, path, File.Data.id)`.
 *
 * **It only observes.** The fetch is a read someone else started (the viewer's `getRemoteFile`); this stream starts
 * none. Subscribe just before that read and cancel right after it returns.
 *
 * The flow completes **empty** when there is nothing to report: the bytes were already on the device, no read
 * starts within a few seconds, or the Control answering predates this operation (it refuses it as unsupported, and
 * that refusal ends the stream). A caller treats empty as "no progress to show", never as a failure.
 */
fun SyncService.contentFetchProgress(
    entityType: String,
    entityKey: String,
    propertyId: String,
): Flow<ContentFetchProgressValue> = flow {
    val requestObject = findOperation<ContentFetchProgress>(ContentFetchProgress.ID)
        .contentFetchProgress(entityType, entityKey, propertyId)
    val interactor = requestObject.asStreamInteractor<ContentFetchProgressValue>()
    // Callbacks may fire on parallel coroutines and only `trySend`; this loop is the sole consumer.
    val signals = Channel<StreamElement<ContentFetchProgressValue>>(Channel.UNLIMITED)

    val listener = object : StreamCallback<ContentFetchProgressValue> {
        override fun start(error: TError?) {
            if (error != null) signals.close()
        }

        override fun element(streamElement: StreamElement<ContentFetchProgressValue>) {
            signals.trySend(streamElement)
        }

        override fun end(error: TError?) {
            signals.close()
        }
    }

    try {
        interactor.registerCallback(listener)
        for (element in signals) {
            when (element) {
                is StreamElement.Value -> emit(element.payload)
                is StreamElement.Removed -> Unit
                is StreamElement.End -> break
            }
        }
    } finally {
        withContext(NonCancellable) { interactor.endStream(listener) }
    }
}

interface ContentFetchProgress : Operation {

    override val schema: OperationSchema get() = Schema

    fun contentFetchProgress(entityType: String, entityKey: String, propertyId: String): RequestObject

    companion object {
        const val ID = "${SyncService.ID}/contentFetchProgress"

        val Schema = operation(
            id = ID,
            receiver = SyncService.Schema.toType(),
            params = {
                string(Params.ENTITY_TYPE)
                string(Params.ENTITY_KEY)
                string(Params.PROPERTY_ID)
                int(Params.STREAM_ID)
            },
            traits = listOf(TerminalOperation.Schema, StreamOperation.Schema)
        )
    }

    object Params {
        const val ENTITY_TYPE = "$ID/entityType"
        const val ENTITY_KEY = "$ID/entityKey"
        const val PROPERTY_ID = "$ID/propertyId"
        const val STREAM_ID = "$ID/streamId"
    }
}
