package org.tenshu.systemtest

import kotlinx.coroutines.runBlocking
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.collection.list.fields
import org.tenshu.core.collection.list.relations
import org.tenshu.core.collection.list.search
import org.tenshu.core.collection.list.select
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
import org.tenshu.sync.proxy.WireIdResolver
import org.tenshu.sync.relay.RelayConfig
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.seconds

/**
 * Two devices change one file without knowing of each other. One version stays the file, on both; the other is
 * kept beside it under a name that says whose it was, and both devices can open it.
 */
class ConflictCopySystemTest {
    @Test
    fun twoEditsOfOneFile_bothStay() = runBlocking {
        // The relay's clock: wall time plus whatever the test has advanced it by.
        val skew = AtomicLong(0)
        val system = TestSystem.builder().stepped()
            .durableContentPlane(Files.createTempDirectory("conflict-copy").toFile(), { System.currentTimeMillis() + skew.get() })
            .build()
        try {
            val a = system.client(deviceId = "a", role = TestClientRole.RealmHost)
            val b = system.client(deviceId = "b", role = TestClientRole.JoiningDevice)
            system.pair(host = a, joiner = b, hostName = "Laptop", joinerName = "Phone")
            assertTrue(a.files.uploadFile("/", "doc.txt", "version one".encodeToByteArray()))
            system.syncUntil("b has the row") { b.contentId(FILE) != null }
            val first = b.contentId(FILE)
            assertEquals("version one", b.open(FILE))

            // Neither has taken in the other's row when it writes its own.
            assertTrue(a.files.replaceFile("/", "doc.txt", "the laptop's edit".encodeToByteArray()))
            assertTrue(b.files.replaceFile("/", "doc.txt", "the phone's edit, written later".encodeToByteArray()))
            val lost = a.contentId(FILE)
            val kept = b.contentId(FILE)
            assertNotEquals(first, lost)

            system.syncUntil("both name the later edit") { a.contentId(FILE) == kept && b.contentId(FILE) == kept }
            system.advanceUntil(timeout = 120.seconds) {
                system.syncUntilQuiet()
                a.contentId(COPY) == lost && b.contentId(COPY) == lost
            }

            system.advanceUntil(timeout = 60.seconds) { a.fileDatabase.fileSize(FILE) == null }
            // ⚠⚠ The copy's row is what keeps the earlier edit's content at the relay: no other row names it.
            val ownerId = requireNotNull(a.syncManager.currentOwnerId)
            val copy = WireIdResolver(b.syncManager).of(DataId.StringDataId.create(b.sessionContext.context, File.ID, COPY))
            system.advanceUntil(timeout = 60.seconds) {
                system.syncUntilQuiet()
                system.contentEdges.holdersOf(ownerId, lost!!) == setOf(copy)
            }
            // ⚠⚠ The relay frees what no row names once its grace is over. The first version is such content, and the
            // earlier edit would be too without its copy.
            skew.addAndGet(RelayConfig.DEFAULT_CONTENT_GRACE_MS + 1)
            requireNotNull(system.contentSweep).runOnce()
            assertEquals(setOf(first), system.contentFreeing!!.freedAmong(ownerId, listOf(first!!, lost!!, kept!!)))
            for (device in listOf(a, b)) {
                assertEquals("the phone's edit, written later", device.open(FILE))
                assertEquals("the laptop's edit", device.open(COPY))
            }
        } finally {
            system.shutdown()
        }
    }

    private fun assertTrue(r: TResult<*>) = kotlin.test.assertTrue(r is TResult.Success<*>)

    private val TestClient.files get() = tenshuClient.fileService.defaultFileSystem

    private suspend fun TestClient.open(path: String): String? {
        files.root.files
            .select { fields(File.Field.PATH); relations(File.Data) }
            .search<File> { this.path equalTo path }
            .resolve()
        return fileDatabase.readBytes(path)?.get()?.decodeToString()
    }

    private fun TestClient.contentId(path: String): String? = sessionContext.database.getData(
        DataId.StringDataId.create(context = sessionContext.context, type = File.ID, keyValue = path),
    )?.let { (sessionContext.resolveProperty(it, propertyRef(File.ContentId.id)) as? TString)?.get() }

    private companion object {
        const val FILE = "/doc.txt"
        const val COPY = "/doc (conflict, Laptop).txt"
    }
}
