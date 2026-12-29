package org.tenshu.systemtest

import kotlinx.coroutines.runBlocking
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.collection.list.fields
import org.tenshu.core.collection.list.relations
import org.tenshu.core.collection.list.search
import org.tenshu.core.collection.list.select
import org.tenshu.core.collection.list.toList
import org.tenshu.core.entity.DataId
import org.tenshu.core.equalTo
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.Data
import org.tenshu.core.file.File
import org.tenshu.core.file.files
import org.tenshu.core.file.path
import org.tenshu.core.file.system.replaceFile
import org.tenshu.core.file.system.uploadFile
import org.tenshu.core.resolve
import org.tenshu.core.schema.propertyRef
import org.tenshu.file.client.fileService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

class ReplacedFileReachesOtherDeviceSystemTest {
    @Test
    fun aDeviceThatHoldsAFile_readsTheNewVersionAfterAnotherReplacedIt() = runBlocking {
        val system = TestSystem.builder().stepped().build()
        try {
            val a = system.client(deviceId = "a", role = TestClientRole.RealmHost)
            val b = system.client(deviceId = "b", role = TestClientRole.JoiningDevice)
            system.pair(host = a, joiner = b, hostName = "A", joinerName = "B")
            val fs = a.tenshuClient.fileService.defaultFileSystem
            assertTrue(fs.uploadFile("/", "doc.txt", "version one".encodeToByteArray()))
            system.syncUntil("b has the row") { b.contentId() != null }
            val first = b.contentId()
            assertEquals("version one", b.open())
            assertTrue(fs.replaceFile("/", "doc.txt", "version two, longer".encodeToByteArray()))
            system.syncUntil("b has the new row") { b.contentId() != first }
            system.advanceUntil(timeout = 30.seconds) { b.fileDatabase.fileSize("/doc.txt") == null }
            assertEquals("version two, longer", b.open())
        } finally {
            system.shutdown()
        }
    }

    private fun assertTrue(r: TResult<*>) = kotlin.test.assertTrue(r is TResult.Success<*>)

    private suspend fun TestClient.open(): String? {
        tenshuClient.fileService.defaultFileSystem.root.files
            .select { fields(File.Field.PATH); relations(File.Data) }
            .search<File> { this.path equalTo "/doc.txt" }
            .resolve()
        return fileDatabase.readBytes("/doc.txt")?.get()?.decodeToString()
    }

    private fun TestClient.contentId(): String? = sessionContext.database.getData(
        DataId.StringDataId.create(context = sessionContext.context, type = File.ID, keyValue = "/doc.txt"),
    )?.let { (sessionContext.resolveProperty(it, propertyRef(File.ContentId.id)) as? TString)?.get() }
}
