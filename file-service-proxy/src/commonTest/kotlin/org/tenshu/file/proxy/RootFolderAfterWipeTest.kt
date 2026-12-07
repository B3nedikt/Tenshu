package org.tenshu.file.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.DataObserver
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.proxy.db.InMemoryObjectStore
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.File
import org.tenshu.core.file.system.CreateFolder
import org.tenshu.core.toTString
import org.tenshu.file.test.createFileTestRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A store wiped while the process runs — a device joining another realm — keeps a listable library.
 *
 * Found on a phone paired into another realm: the wipe took the root folder `/`, only a start seeds
 * it, and every listing failed with "Entity not found" for `/` until Control was restarted.
 */
class RootFolderAfterWipeTest {

    private fun TestProxy.rootId() =
        DataId.StringDataId.create(context = executionContext.context, type = File.ID, keyValue = "/")

    @Test
    fun aWipeTakesTheRootAndTheSeedPutsItBackSoAFolderCanBeMadeAgain() = runTest {
        val store = InMemoryObjectStore()
        val proxy = TestProxy(
            schemaRegistry = createFileTestRegistry(),
            coroutineScope = backgroundScope,
            objectStore = store,
            implementationFactoryOverride = { id, testProxy -> fileServiceProxyImplementationFactory(id, testProxy.fileDatabase) },
        ).apply { executionContext.initFileService() }
        val seed = RootFolderSeed().apply { bind(proxy.executionContext) }
        assertNotNull(proxy.database.getData(proxy.rootId()), "a start seeds the root")

        store.wipeAllObjects()
        // ⚠ The defect itself: without this guard the test below would pass for a store that never lost it.
        assertNull(proxy.database.getData(proxy.rootId()), "the wipe takes the root with every other row")

        val origins = mutableListOf<WriteOrigin>()
        proxy.executionContext.proxy.observerRegistry.add(object : DataObserver {
            override fun onDataSaved(data: Data, origin: WriteOrigin) { origins += origin }
            override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) = Unit
        })
        assertTrue(seed.reseed(), "the seed saves a root the wipe took")
        // ⚠⚠ Never broadcast: the wipe runs inside Forget this device, before the new identity.
        assertEquals(listOf(WriteOrigin.DERIVED), origins, "the re-seed is a local derivation, not news for the realm")
        assertNotNull(proxy.database.getData(proxy.rootId()))
        proxy.executionContext.executeAsync<Data>(
            operationId = CreateFolder.ID,
            caller = null,
            params = mapOf(CreateFolder.Params.PATH to "/after the wipe".toTString()),
        )
        assertNotNull(
            proxy.database.getData(DataId.StringDataId.create(context = proxy.executionContext.context, type = File.ID, keyValue = "/after the wipe")),
            "a folder under the root can be made once the root is back",
        )
        assertFalse(seed.reseed(), "a root that is there is left alone")
    }

    @Test
    fun anUnboundSeedDoesNothing() {
        assertFalse(RootFolderSeed().reseed())
    }
}
