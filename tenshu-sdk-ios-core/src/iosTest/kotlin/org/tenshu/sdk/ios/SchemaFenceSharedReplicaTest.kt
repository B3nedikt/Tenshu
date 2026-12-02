package org.tenshu.sdk.ios

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.koin.core.qualifier.named
import org.tenshu.core.collection.list.TList
import org.tenshu.core.common.proxy.ClientRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.entity.DataId
import org.tenshu.sync.SchemaFenceStatus
import org.tenshu.sync.SyncService
import org.tenshu.sync.client.schemaFence
import org.tenshu.sync.client.syncService
import org.tenshu.sync.proxy.SyncHealthHolder
import platform.Foundation.NSTemporaryDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Each route-1 app's "update to keep syncing" banner reads ITS OWN pull-fence verdict
 * ([FirstPartyLocalRuntime.Base.ownSchemaFence]), over one replica several apps open at once.
 *
 * ⚠⚠ The `SchemaFenceStatus` row is a singleton every app's runtime writes, each judged against
 * its own declared versions, so it holds whichever sibling wrote last (`mia-query-layer.md`
 * §26.1). Here the two processes disagree and the row sides with Control, so a banner that read
 * the row would be wrong for Fit in one direction and for Control in the other.
 */
class SchemaFenceSharedReplicaTest {

    /** Stops the graphs this class assembled (`TestGraphs`, `docs/testing-flakes.md`). */
    @AfterTest
    fun stopTestGraphs() = TestGraphs.stopAll()

    private class Process(clientId: String, directory: String) {
        private val runtime = FirstPartyLocalRuntime(
            FirstPartyLocalRuntime.Config(clientId = clientId, secureStorageService = "test.$clientId"),
        )
        val base = runtime.assembleBase(
            replicaDirectory = directory,
            secureStorage = InMemorySecureStorageDelegate(),
        )

        /** What this process's `SchemaPullFence` hands its holder after a tick. */
        fun fenceEvaluated(services: List<String>) =
            base.koin.get<SyncHealthHolder>().onSchemaFence(services)

        /** The verdict this app's banner is fed: exactly the call the app runtimes make. */
        suspend fun banner(): List<String> = withTimeout(30_000) { base.ownSchemaFence().first() }

        /** The shared row, as every banner read it before. */
        suspend fun sharedRow(): Boolean? =
            withTimeout(30_000) { base.tenshuClient.syncService.schemaFence().first() }?.fenced?.get()

        /**
         * Upserts the shared row as `SchemaPullFence` publishes it. ⚠ `ExecutionContext` is not a
         * Koin singleton; it is minted per client, as `ControlSurface` resolves it.
         */
        fun publishRow(fenced: Boolean, services: List<String>) {
            val execution = base.koin.get<ClientRegistry>()
                .getExecutionContext(base.koin.get<String>(named("platformPackageName")))
            val context = execution.context
            val status = ArrayDatabaseReference(
                arrayId = DataId.RelationDataId.create(
                    context = context,
                    type = TList.ID,
                    relationId = SyncService.Relations.SCHEMA_FENCE,
                ),
                isEntity = false,
                elementSchemaId = SchemaFenceStatus.ID,
            )
            val row = DataId.StringDataId.create(
                context = context,
                type = SchemaFenceStatus.ID,
                keyValue = SchemaFenceStatus.SINGLETON_KEY,
            )
            execution.database.transaction {
                execution.database.removeFromArray(status, row)
                execution.database.addToArray(status, SchemaFenceStatus.create(context, fenced, services))
            }
        }
    }

    private fun directory() =
        NSTemporaryDirectory() + "schema-fence-shared-replica-" + Random.nextLong().toString(16)

    /**
     * The iPhone of §26: Control updated, Fit still the old build. Control's runtime wrote "not
     * fenced" last, and Fit must still say it is behind; Control must not say so on Fit's behalf.
     */
    @Test
    fun anOutdatedApp_besideAnUpdatedControl_seesItsOwnFence_andControlDoesNot() = runBlocking {
        val dir = directory()
        val fit = Process(FIT, dir)
        val control = Process(CONTROL, dir)

        fit.fenceEvaluated(listOf(INFERENCE))
        control.fenceEvaluated(emptyList())
        control.publishRow(fenced = false, services = emptyList())

        assertEquals(false, fit.sharedRow(), "the precondition: the shared row is Control's verdict")
        assertEquals(listOf(INFERENCE), fit.banner(), "Fit is behind whatever Control wrote")
        assertEquals(emptyList(), control.banner(), "Control is current")
    }

    /** The reverse: an outdated sibling's row must not tell a current app to update. */
    @Test
    fun aCurrentApp_besideAnOutdatedSibling_isNotToldToUpdate() = runBlocking {
        val dir = directory()
        val fit = Process(FIT, dir)
        val maps = Process(MAPS, dir)

        fit.fenceEvaluated(emptyList())
        maps.fenceEvaluated(listOf(INFERENCE))
        maps.publishRow(fenced = true, services = listOf(INFERENCE))

        assertEquals(true, fit.sharedRow(), "the precondition: the shared row is Maps' verdict")
        assertEquals(emptyList(), fit.banner(), "Fit is current")
        assertEquals(listOf(INFERENCE), maps.banner())
    }

    /** No tick yet: unknown, which a banner reads as nothing to say. */
    @Test
    fun beforeTheFirstTick_theBannerSaysNothing() = runBlocking {
        assertEquals(emptyList(), Process(FIT, directory()).banner())
    }

    private companion object {
        const val FIT = "app.tenshu.fit.ios"
        const val MAPS = "app.tenshu.maps.ios"
        const val CONTROL = "app.tenshu.control.ios"
        const val INFERENCE = "tenshu/inference/service"
    }
}
