package org.tenshu.file.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.proxy.LocalTaskExecutor
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.FileService
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.system.listSharedFolder
import org.tenshu.file.test.createFileProxy
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A shared folder lists a row only under its **current** parent (`shared-realm-lifecycle.md` §4.1).
 *
 * The children relation adds a row to its parent's array and never removes it, so a row moved to another
 * folder, or soft-deleted to [SharedFile.REMOVED_PARENT], stays in the old array. Without the filter a move
 * lists the file in both folders and a delete removes nothing a member can see.
 */
class ListSharedFolderCurrentParentTest {

    private val realm = "realm-owner-1"

    private fun env(proxy: TestProxy): FileService {
        val executor = LocalTaskExecutor(proxy.executionContext)
        return TenshuEnvironment(
            taskExecutor = executor,
            schemaRegistry = proxy.schemaRegistry,
            requestChainFactory = { context -> LocalRequestChain(executor, context) },
            tContext = proxy.tContext,
        ).getService(FileService.ID)
    }

    private fun TestProxy.save(fileId: String, parent: String, name: String, isFolder: Boolean = false) {
        executionContext.saveData(
            Entity.create<SharedFile>(
                context = tContext,
                composite = SharedFile.create(
                    context = tContext,
                    realmId = realm,
                    fileId = fileId,
                    parentFileId = parent,
                    name = name,
                    isFolder = isFolder,
                    contentId = if (isFolder) "" else "content-$fileId",
                ),
            ),
        )
    }

    private suspend fun FileService.names(parent: String): List<String> =
        (defaultFileSystem.listSharedFolder(realm, parent) as TResult.Success).value?.toList().orEmpty()
            .map { it.text(SharedFile.Field.NAME) }

    private fun Data.text(id: String): String = when (this) {
        is Entity<*> -> getFieldValue<TString>(id).get()
        is Composite -> getField<TString>(id).get()
        else -> error("unexpected shape: $this")
    }

    @Test
    fun aMovedFile_isListedOnlyUnderItsNewParent() = runTest {
        val proxy = createFileProxy(backgroundScope, deviceId = "device-A")
        val files = env(proxy)
        proxy.save("root", SharedFile.ROOT_PARENT, "trip", isFolder = true)
        proxy.save("a", "root", "a", isFolder = true)
        proxy.save("b", "root", "b", isFolder = true)
        proxy.save("doc", "a", "doc.bin")
        assertEquals(listOf("doc.bin"), files.names("a"))

        proxy.save("doc", "b", "doc.bin")

        assertEquals(emptyList(), files.names("a"), "the old folder no longer lists a moved file")
        assertEquals(listOf("doc.bin"), files.names("b"))
    }

    @Test
    fun aSoftDeletedFile_isListedNowhere() = runTest {
        val proxy = createFileProxy(backgroundScope, deviceId = "device-A")
        val files = env(proxy)
        proxy.save("root", SharedFile.ROOT_PARENT, "trip", isFolder = true)
        proxy.save("doc", "root", "doc.bin")
        proxy.save("keep", "root", "keep.bin")

        proxy.save("doc", SharedFile.REMOVED_PARENT, "doc.bin")

        assertEquals(listOf("keep.bin"), files.names("root"))
        assertEquals(emptyList(), files.names(SharedFile.REMOVED_PARENT), "deleted rows are never a listing")
    }

    @Test
    fun aFileMovedAwayAndBack_isListedOnce() = runTest {
        val proxy = createFileProxy(backgroundScope, deviceId = "device-A")
        val files = env(proxy)
        proxy.save("root", SharedFile.ROOT_PARENT, "trip", isFolder = true)
        proxy.save("other", "root", "other", isFolder = true)
        proxy.save("doc", "root", "doc.bin")
        proxy.save("doc", "other", "doc.bin")
        proxy.save("doc", "root", "doc.bin")

        assertEquals(listOf("other", "doc.bin").sorted(), files.names("root").sorted())
    }
}
