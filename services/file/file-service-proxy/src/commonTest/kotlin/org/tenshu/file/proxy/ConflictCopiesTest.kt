package org.tenshu.file.proxy

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.common.FakeClock
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.util.HlcStamp
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.ContentHash
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.File
import org.tenshu.core.file.system.CreateFolder
import org.tenshu.core.file.system.DeleteFile
import org.tenshu.core.file.system.ReplaceFile
import org.tenshu.core.file.system.UploadFile
import org.tenshu.core.schema.propertyRef
import org.tenshu.core.toTByteArray
import org.tenshu.core.toTString
import org.tenshu.file.test.createFileProxy
import org.tenshu.identity.Device
import org.tenshu.identity.common.identityServiceCommonModule
import org.tenshu.sync.common.ContentResolvability
import org.tenshu.sync.common.FileContentSyncEmitter
import org.tenshu.sync.common.SyncBlockEmitterHolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which version that lost against an edit made here is kept beside the file, and when. */
class ConflictCopiesTest {

    private class Emitter : FileContentSyncEmitter {
        var relayHolds = ContentResolvability.RESOLVABLE
        val asked = mutableListOf<String>()
        override suspend fun contentResolvability(targetEntityId: DataId, contentId: String) = relayHolds.also { asked += contentId }
        override suspend fun emitFileContent(targetEntityId: DataId, propertyId: String, filePath: String) = true
        override suspend fun shareContentToRealm(contentId: String, targetRealmOwnerId: String, targetPropertyId: String) = true
    }

    private val emitter = Emitter()
    private val holder = SyncBlockEmitterHolder().also { it.fileContentEmitter = emitter }
    private val clock = FakeClock(initial = 1_000_000)

    private fun TestScope.device() = createFileProxy(backgroundScope, syncBlockEmitterHolder = holder, clock = clock)

    private fun TestProxy.copies() = ConflictCopies(sessionContext, fileDatabase, holder)

    private suspend fun TestProxy.upload(name: String, text: String, folder: String = "/") {
        sessionContext.executeAsync<Data>(
            operationId = UploadFile.ID,
            caller = null,
            params = mapOf(
                UploadFile.Params.PARENT_PATH to folder.toTString(tContext),
                UploadFile.Params.FILE_NAME to name.toTString(tContext),
                UploadFile.Params.DATA to text.encodeToByteArray().toTByteArray(tContext),
            ),
        )
    }

    private suspend fun TestProxy.replace(name: String, text: String) {
        sessionContext.executeAsync<Data>(
            operationId = ReplaceFile.ID,
            caller = null,
            params = mapOf(
                ReplaceFile.Params.PARENT_PATH to "/".toTString(tContext),
                ReplaceFile.Params.FILE_NAME to name.toTString(tContext),
                ReplaceFile.Params.DATA to text.encodeToByteArray().toTByteArray(tContext),
            ),
        )
    }

    private fun TestProxy.rowAt(path: String): Entity<*>? =
        database.getData(DataId.StringDataId.create(tContext, File.ID, path), asEntity = true) as? Entity<*>

    private fun TestProxy.text(path: String, propertyId: String): String? =
        rowAt(path)?.let { (sessionContext.resolveProperty(it, propertyRef(propertyId)) as? TString)?.get() }

    /** The row another device wrote for its own version of [name]. */
    private suspend fun TestScope.rowOfAnotherDevice(name: String, text: String, folder: String = "/"): Entity<*> {
        val there = createFileProxy(backgroundScope)
        if (folder != "/") {
            there.sessionContext.executeAsync<Data>(
                operationId = CreateFolder.ID,
                caller = null,
                params = mapOf(CreateFolder.Params.PATH to folder.toTString(there.tContext)),
            )
        }
        there.upload(name, text, folder)
        return there.rowAt("${folder.trimEnd('/')}/$name")!!
    }

    private fun TestProxy.note(lost: Entity<*>, deviceId: String = "laptop", writtenAtMs: Long = 1): Boolean {
        val kept = database.getData(sessionContext.getDataId(lost)!!)!!
        return copies().note(kept, lost, HlcStamp(writtenAtMs, 0, deviceId))
    }

    private fun contentOf(row: Entity<*>) = (row.properties.entries.first { it.key.get() == File.ContentId.id }.value as TString).get()

    /** ⚠⚠ Every save is a block of its own, and each one made while this device was away loses here. */
    @Test
    fun ofManyVersionsOneDeviceSaved_onlyItsLastIsKept_howeverTheyArrive() = runTest {
        val here = device()
        here.upload("draft.txt", "my edit")
        val versions = (1..4).map { rowOfAnotherDevice("draft.txt", "their save $it") }
        // A pull that walks backwards hands the last one over first.
        assertTrue(here.note(versions[2], writtenAtMs = 30))
        assertTrue(here.note(versions[0], writtenAtMs = 10))
        assertTrue(here.note(versions[1], writtenAtMs = 20))
        assertTrue(here.note(rowOfAnotherDevice("draft.txt", "the tablet's save"), deviceId = "tablet", writtenAtMs = 5))

        assertTrue(here.copies().drain())

        assertEquals(contentOf(versions[2]), here.text("/draft (conflict).txt", File.ContentId.id), "what its device left the file as")
        assertNotNull(here.rowAt("/draft (conflict) 2.txt"), "and another device's version is another copy")
        assertNull(here.rowAt("/draft (conflict) 3.txt"))

        // The next page of the pull: a later save of the first device, and one of its earlier ones.
        here.fileDatabase.writeRawByteArray("/draft (conflict).txt", "their save 3, opened here".encodeToByteArray())
        assertTrue(here.note(versions[3], writtenAtMs = 40))
        assertTrue(here.note(versions[0], writtenAtMs = 10))
        assertTrue(here.copies().drain())
        assertTrue(here.note(versions[1], writtenAtMs = 20))
        assertTrue(here.copies().drain())

        assertEquals(contentOf(versions[3]), here.text("/draft (conflict).txt", File.ContentId.id), "its copy is brought up to it")
        assertNull(here.fileDatabase.fileSize("/draft (conflict).txt"), "and what was downloaded of the version before is not read as it")
        assertNull(here.rowAt("/draft (conflict) 3.txt"), "and is still the one copy")
    }

    /** ⚠ Renamed, edited or deleted, a copy is the user's file. */
    @Test
    fun aCopyTheUserChanged_isLeftAlone_andALaterVersionGetsItsOwn() = runTest {
        val here = device()
        here.upload("draft.txt", "my edit")
        assertTrue(here.note(rowOfAnotherDevice("draft.txt", "their save 1"), writtenAtMs = 10))
        assertTrue(here.copies().drain())
        here.replace("draft (conflict).txt", "what the user made of it")
        val users = here.text("/draft (conflict).txt", File.ContentId.id)
        val later = rowOfAnotherDevice("draft.txt", "their save 2")

        assertTrue(here.note(later, writtenAtMs = 20))
        assertTrue(here.copies().drain())

        assertEquals(users, here.text("/draft (conflict).txt", File.ContentId.id))
        assertEquals(contentOf(later), here.text("/draft (conflict) 2.txt", File.ContentId.id))
    }

    /** A device id is kept in a line of fields, and must not be able to shift them. */
    @Test
    fun aDeviceIdThatHoldsWhatSeparatesTheNotesFields_stillGetsItsCopy() = runTest {
        val here = device()
        here.upload("a.txt", "my edit")
        assertTrue(here.note(rowOfAnotherDevice("a.txt", "their edit"), deviceId = "lap\ttop\n"))

        assertTrue(here.copies().drain())

        assertNotNull(here.rowAt("/a (conflict).txt"))
    }

    /** ⚠ A name past what a disk takes saves as a row whose bytes can never be written. */
    @Test
    fun theCopysNameFitsOnEveryDisk() {
        val long = "ä".repeat(120) + "😀.txt"
        val name = ConflictCopies.conflictName(long, "PC: Office <1>|?*\"", 2)
        assertTrue(name.encodeToByteArray().size <= 255, "${name.encodeToByteArray().size} bytes")
        assertTrue(name.endsWith(" (conflict, PC Office 1) 2.txt"), name)
        assertTrue(name.startsWith("ää") && !name.contains('\uFFFD') && name.none { it.isSurrogate() }, "its own name gives way, by whole characters")
        val allExtension = ConflictCopies.conflictName("a." + "x".repeat(225), "Annas very long laptop name", 3)
        assertEquals(255, allExtension.encodeToByteArray().size, "then the device's name, and no more of it than needed")
        assertTrue(allExtension.startsWith("a (conflict, Annas very") && allExtension.contains(") 3.x"), allExtension)
        val nothingButExtension = ConflictCopies.conflictName("a." + "x".repeat(260), "Annas laptop", 1)
        assertTrue(nothingButExtension.startsWith("a (conflict).x") && nothingButExtension.encodeToByteArray().size == 255, nothingButExtension)
        assertEquals("a (conflict, " + "x".repeat(39) + ").txt", ConflictCopies.conflictName("a.txt", "x".repeat(39) + "😀"))
    }

    /**
     * ⚠⚠ The relay frees content no row names within minutes, uploaded or not, and the lost version's holder went when
     * the edit that stays reached it. A copy that waited for the upload would wait for content that is freed first.
     */
    @Test
    fun theLostVersionIsAddedBesideTheFile_beforeItsDeviceHasSentIt() = runTest {
        val here = device()
        here.upload("report.txt", "my edit")
        val theirs = rowOfAnotherDevice("report.txt", "their edit")
        val theirContent = contentOf(theirs)
        emitter.relayHolds = ContentResolvability.ABSENT
        assertTrue(here.note(theirs))

        assertTrue(here.copies().drain(), "the note outlives the process that wrote it")

        assertEquals(theirContent, here.text("/report (conflict).txt", File.ContentId.id))
        assertEquals(
            (theirs.properties.entries.first { it.key.get() == File.ContentHash.id }.value as TString).get(),
            here.text("/report (conflict).txt", File.ContentHash.id),
        )
        assertEquals(emptyList(), emitter.asked, "the relay is not asked: the row is what makes it keep the content")
        assertNull(here.fileDatabase.fileSize("/report (conflict).txt"), "no bytes are copied: the content is fetched like any other")
        assertNotNull(here.rowAt("/report.txt"), "the file itself stays as it is")

        assertTrue(here.copies().drain())
        assertNull(here.rowAt("/report (conflict) 2.txt"), "the note is gone, so it is added once")
    }

    @Test
    fun theCopyIsNamedAfterTheDeviceThatMadeIt() = runTest {
        val here = device()
        here.schemaRegistry.registerConfig(identityServiceCommonModule)
        here.sessionContext.saveData(
            Entity.create<Device>(
                context = here.tContext,
                composite = Device.create(
                    context = here.tContext,
                    deviceId = "laptop",
                    name = "Anna's / Laptop\n",
                    publicKey = ByteArray(32),
                    isAuthorized = true,
                ),
                properties = emptyMap(),
            ),
        )
        here.upload("notes", "my edit")
        assertTrue(here.note(rowOfAnotherDevice("notes", "their edit")))

        assertTrue(here.copies().drain())

        assertNotNull(here.rowAt("/notes (conflict, Anna's  Laptop)"), "a name without an extension, and without what a file name cannot hold")
    }

    @Test
    fun aTakenNameIsNumbered_andACopyThatIsThereAlreadyIsNotAddedAgain() = runTest {
        val here = device()
        here.upload("a.txt", "my edit")
        here.upload("a (conflict).txt", "a file of that name")
        val theirs = rowOfAnotherDevice("a.txt", "their edit")
        assertTrue(here.note(theirs))
        assertTrue(here.copies().drain())
        assertNotNull(here.rowAt("/a (conflict) 2.txt"))

        // The same block served again, or the app ended between the save and the note's removal.
        assertTrue(here.note(theirs))
        assertTrue(here.copies().drain())

        assertNull(here.rowAt("/a (conflict) 3.txt"))
    }

    @Test
    fun whatIsNoConflictIsNotNoted() = runTest {
        val here = device()
        here.upload("same", "one text")
        assertFalse(here.note(rowOfAnotherDevice("same", "one text")), "the same content on both devices")
        val unhashed = Entity.create<File>(context = here.tContext, composite = File.create(here.tContext, "/same")) {
            set(File.ContentId, here.text("/same", File.ContentId.id)!!)
        }
        assertFalse(here.note(unhashed), "the content that is stored, in a row that does not say its hash")
        val unhashedEdit = Entity.create<File>(context = here.tContext, composite = File.create(here.tContext, "/same")) {
            set(File.ContentId, "other content")
        }
        assertTrue(here.note(unhashedEdit), "other content in such a row: what it does not say is not read from the stored row")

        here.schemaRegistry.registerConfig(identityServiceCommonModule)
        fun deviceRow(content: String) = Entity.create<Device>(
            context = here.tContext,
            composite = Device.create(context = here.tContext, deviceId = "/same", name = "Laptop", publicKey = ByteArray(32)),
        ) { set(File.ContentId, content) }
        here.sessionContext.saveData(deviceRow("some content"))
        val newer = deviceRow("other content")
        assertFalse(here.note(newer), "a row of another kind, whatever it carries")

        here.upload("doc", "version 1")
        val before = here.text("/doc", File.ContentId.id)!!
        here.replace("doc", "version 2")
        // ⚠ Twice: the device that sends the first version again was away for both.
        here.replace("doc", "version 3")
        assertTrue(here.note(rowOfAnotherDevice("doc", "another edit")), "sanity: an edit nobody had seen is one")
        val replaced = Entity.create<File>(context = here.tContext, composite = File.create(here.tContext, "/doc")) {
            set(File.ContentId, before)
            set(File.ContentHash, "another hash")
        }
        assertFalse(here.note(replaced), "the version this device's edit replaced, sent again by a device that changed something else")

    }

    /** Its device was lost or reset: a copy nobody can ever open is not left lying around for good. */
    @Test
    fun aCopyWhoseContentNeverCame_isRemovedInTheEnd_andOneThatCameStays() = runTest {
        val here = device()
        here.upload("late", "my edit")
        here.upload("came", "my edit")
        here.upload("mine", "my edit")
        assertTrue(here.note(rowOfAnotherDevice("late", "their edit")))
        assertTrue(here.note(rowOfAnotherDevice("mine", "their edit")))
        assertTrue(here.copies().drain())
        here.replace("mine (conflict)", "the user wrote into it")
        clock.advance(1)
        assertTrue(here.note(rowOfAnotherDevice("came", "their edit")))
        assertTrue(here.copies().drain())
        emitter.relayHolds = ContentResolvability.ABSENT

        clock.advance(ConflictCopies.KEEP_MS - 1)
        assertTrue(here.copies().drain())
        assertNotNull(here.rowAt("/late (conflict)"), "still within the time its device may take")
        assertEquals(emptyList(), emitter.asked, "and nobody is asked before the answer is used")

        emitter.relayHolds = ContentResolvability.UNKNOWN
        clock.advance(1)
        assertFalse(here.copies().drain(), "and is asked again")
        assertNotNull(here.rowAt("/late (conflict)"), "a relay out of reach has not said that it is not there")

        emitter.relayHolds = ContentResolvability.ABSENT
        assertTrue(here.copies().drain())
        assertNull(here.rowAt("/late (conflict)"))
        assertNotNull(here.rowAt("/mine (conflict)"), "what the user made of a copy is theirs")
        assertNotNull(here.rowAt("/came (conflict)"), "sanity: not yet as old")

        emitter.relayHolds = ContentResolvability.RESOLVABLE
        clock.advance(1)
        assertTrue(here.copies().drain())
        emitter.relayHolds = ContentResolvability.ABSENT
        assertTrue(here.copies().drain())
        assertNotNull(here.rowAt("/came (conflict)"), "it came, and is not asked about again")
    }

    @Test
    fun aNoteIsDropped_whenThereIsNothingLeftToAddTo() = runTest {
        val here = device()
        here.sessionContext.executeAsync<Data>(
            operationId = CreateFolder.ID,
            caller = null,
            params = mapOf(CreateFolder.Params.PATH to "/trip".toTString(here.tContext)),
        )
        here.upload("plan", "my edit", "/trip")
        here.upload("taken-in", "my edit")
        val theirs = rowOfAnotherDevice("taken-in", "their edit")
        assertTrue(here.note(rowOfAnotherDevice("plan", "their edit", "/trip")))
        assertTrue(here.note(theirs))

        here.sessionContext.executeAsync<Data>(
            operationId = DeleteFile.ID,
            caller = null,
            params = mapOf(DeleteFile.Params.PATH to "/trip".toTString(here.tContext)),
        )
        // A later row of its device, which names the same content, won after all.
        here.sessionContext.saveData(theirs, origin = WriteOrigin.SYNC_INGEST)

        assertTrue(here.copies().drain())
        assertNull(here.rowAt("/trip/plan (conflict)"), "its folder was deleted")
        assertNull(here.rowAt("/taken-in (conflict)"), "it is the file's version now")
        assertEquals(emptyList(), emitter.asked, "and the relay is not asked about either")
    }

    /** As production wires it: ingest tells the store's observers, and the copy is added without anybody asking. */
    @Test
    fun aVersionIngestReportsAsLost_getsItsCopy() = runTest {
        val here = device()
        here.sessionContext.initFileService(fileDatabase = here.fileDatabase, replacedCopies = ReplacedCopiesWiring(holder))
        here.upload("report.txt", "my edit")
        val theirs = rowOfAnotherDevice("report.txt", "their edit")
        emitter.relayHolds = ContentResolvability.ABSENT

        here.sessionContext.proxy.observerRegistry.onIncomingWriteLost(here.rowAt("/report.txt")!!, theirs, HlcStamp(1, 0, "laptop"))
        runCurrent()

        assertNotNull(here.rowAt("/report (conflict).txt"), "at once: its row is what keeps the content at the relay")
    }
}
