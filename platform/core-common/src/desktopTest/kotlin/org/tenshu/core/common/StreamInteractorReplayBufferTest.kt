package org.tenshu.core.common

import kotlinx.coroutines.runBlocking
import org.tenshu.core.Data
import org.tenshu.core.StreamCallback
import org.tenshu.core.StreamElement
import org.tenshu.core.TError
import org.tenshu.core.TResult
import org.tenshu.core.common.impl.StreamElementRemovedDto
import org.tenshu.core.common.impl.StreamElementValueDto
import org.tenshu.core.core.TContext
import org.tenshu.core.collection.list.getDataIdHash
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.getDataIdHash
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The replay buffer of one `StreamInteractorImpl`, driven directly (`core-client-resubscription.md` R3 and
 * R6). Since stream ids are minted per subscription (§4.11) two collectors of one chain no longer share an
 * interactor, so the flow-level `StreamLateSubscriberTest` cannot reach the buffer any more; it still
 * replays to a first subscriber whose elements arrived before it registered, and to the joiner of one
 * request object subscribed twice.
 */
class StreamInteractorReplayBufferTest {

    private val context: TContext = createTestContext(createSyntheticTestRegistry())

    @Test
    fun aJoinersCatchUpCarriesTheRemovalOfARowDeletedBeforeItRegistered() = runBlocking {
        val interactor = seeded()
        interactor.dispatchElement(value("alpha", 1))
        interactor.dispatchElement(value("beta", 2))
        interactor.dispatchElement(StreamElementRemovedDto(STREAM_ID, idOf("alpha")))
        interactor.registerCallback(Recording())

        val joiner = Recording()
        interactor.registerCallback(joiner)

        assertEquals(setOf("beta"), joiner.live(), "the joiner's replay resurrected a deleted row: ${joiner.log}")
    }

    @Test
    fun theBufferIsBoundedByRowsNotByChanges() = runBlocking {
        val interactor = seeded()
        repeat(EDITS) { interactor.dispatchElement(value("beta", it.toLong())) }
        interactor.registerCallback(Recording())

        val joiner = Recording()
        interactor.registerCallback(joiner)

        assertTrue(joiner.log.size <= 1, "the buffer kept every edit of one row: ${joiner.log.size} entries")
        assertEquals(setOf("beta"), joiner.live())
    }

    private suspend fun seeded(): StreamInteractorImpl<Data> =
        StreamInteractorImpl<Data>(onEndStream = {}, onCleanup = {}, context = context).also {
            it.setInitialResult(TResult.Success.create(context, null))
        }

    private fun value(name: String, n: Long) = StreamElementValueDto(STREAM_ID, SyntheticTestData.Factory.create(context, name, n))

    private fun idOf(name: String) = DataId.StringDataId.create(context, SyntheticTestData.ID, name)

    /** The rows a consumer folding the elements would show, and every element it was handed. */
    private inner class Recording : StreamCallback<Data> {
        val log = mutableListOf<StreamElement<Data>>()
        private val rows = linkedMapOf<Long, String>()

        override fun start(error: TError?) {}
        override fun element(streamElement: StreamElement<Data>) {
            log += streamElement
            when (streamElement) {
                is StreamElement.Value -> (streamElement.payload as? SyntheticTestData)?.let { rows[idOf(it.name.get()).getDataIdHash()] = it.name.get() }
                is StreamElement.Removed -> rows.remove(streamElement.removedId.getDataIdHash())
                is StreamElement.End -> Unit
            }
        }
        override fun catchUp(elements: List<StreamElement<Data>>) = elements.forEach { element(it) }
        override fun end(error: TError?) {}

        fun live(): Set<String> = rows.values.toSet()
    }

    private companion object {
        const val STREAM_ID = 77L
        const val EDITS = 50
    }
}
