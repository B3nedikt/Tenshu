package org.tenshu.file.proxy

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.collection.list.TList
import org.tenshu.core.common.FakeClock
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.OnDemandResolution
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.util.FileContentChunkSizeBytes
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.Data
import org.tenshu.core.file.File
import org.tenshu.core.file.sync.FileSyncPreferences
import org.tenshu.core.file.sync.PathSyncOverride
import org.tenshu.core.file.sync.SyncPolicy
import org.tenshu.core.file.system.MoveFile
import org.tenshu.core.file.system.OfflineKeeper
import org.tenshu.core.file.system.UploadFile
import org.tenshu.core.schema.propertyRef
import org.tenshu.core.toTByteArray
import org.tenshu.core.toTString
import org.tenshu.file.test.createFileProxy
import org.tenshu.preference.DeviceSetting
import org.tenshu.preference.StringListAdapter
import org.tenshu.sync.common.ContentResolvability
import org.tenshu.sync.common.FileContentSyncEmitter
import org.tenshu.sync.common.SyncBlockEmitterHolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which copies a device gives up after another device replaced the file, and above all which it keeps. */
class ReplacedCopiesTest {

    private class Emitter : FileContentSyncEmitter {
        val queued = mutableSetOf<String>()
        var asked = 0
        var relayHolds = ContentResolvability.RESOLVABLE
        var relayAsked = 0
        override suspend fun contentResolvability(targetEntityId: DataId, contentId: String) = relayHolds.also { relayAsked++ }
        override suspend fun emitFileContent(targetEntityId: DataId, propertyId: String, filePath: String) = true
        override suspend fun shareContentToRealm(contentId: String, targetRealmOwnerId: String, targetPropertyId: String) = true
        override suspend fun hasQueuedContentAt(filePath: String): Boolean = (filePath in queued).also { asked++ }
    }

    private val emitter = Emitter()
    private val holder = SyncBlockEmitterHolder().also { it.fileContentEmitter = emitter }

    private fun TestScope.device() = createFileProxy(backgroundScope, syncBlockEmitterHolder = holder)

    private fun TestProxy.copies(files: FileDatabase = fileDatabase, settleMs: Long = 0) =
        ReplacedCopies(sessionContext, files, holder, { "phone" }, settleMs)

    private suspend fun TestProxy.upload(name: String, text: String) {
        sessionContext.executeAsync<Data>(
            operationId = UploadFile.ID,
            caller = null,
            params = mapOf(
                UploadFile.Params.PARENT_PATH to "/".toTString(tContext),
                UploadFile.Params.FILE_NAME to name.toTString(tContext),
                UploadFile.Params.DATA to text.encodeToByteArray().toTByteArray(tContext),
            ),
        )
    }

    /** The row another device wrote for its own version of [name], as ingest saves it here. */
    private suspend fun TestScope.ingest(here: TestProxy, name: String, text: String) {
        here.sessionContext.saveData(rowOfAnotherDevice(name, text), origin = WriteOrigin.SYNC_INGEST)
    }

    /** As it was before anybody noted it. */
    private suspend fun TestScope.ingestQuietly(here: TestProxy, name: String, text: String) {
        here.sessionContext.saveData(rowOfAnotherDevice(name, text), origin = WriteOrigin.USER)
    }

    private suspend fun TestScope.rowOfAnotherDevice(name: String, text: String): Entity<*> {
        val there = createFileProxy(backgroundScope)
        there.upload(name, text)
        val id = DataId.StringDataId.create(there.tContext, File.ID, "/$name")
        return there.database.getData(id, asEntity = true) as Entity<*>
    }

    @Test
    fun aReplacedCopyGoes_whateverItsSize_andACurrentOneStays() = runTest {
        val here = device()
        for (name in listOf("longer", "same-size", "current")) here.upload(name, "version 1")
        ingest(here, "longer", "version 2, longer")
        ingest(here, "same-size", "version 2")
        ingest(here, "current", "version 1")
        val copies = here.copies()
        for (path in listOf("/longer", "/same-size", "/current")) assertTrue(copies.record(path))

        assertEquals(listOf("/longer", "/same-size"), copies.drain().dropped)

        assertNull(here.fileDatabase.fileSize("/longer"))
        assertNull(here.fileDatabase.fileSize("/same-size"))
        assertNotNull(here.fileDatabase.fileSize("/current"))
        assertFalse(copies.record("/longer"), "nothing here to check any more")
    }

    /** ⚠⚠ The only copy of an edit that has not been sent: a peer's version must not cost it. */
    @Test
    fun whatIsStillToBeUploadedStays_untilItWas() = runTest {
        val here = device()
        here.upload("doc", "my edit")
        ingest(here, "doc", "their edit")
        emitter.queued += "/doc"
        val copies = here.copies()
        copies.record("/doc")

        assertTrue(copies.drain().waiting)
        assertNotNull(here.fileDatabase.fileSize("/doc"))

        holder.fileContentEmitter = null
        assertTrue(copies.drain().waiting, "without an emitter nothing is known to be sent")
        assertNotNull(here.fileDatabase.fileSize("/doc"))

        holder.fileContentEmitter = emitter
        emitter.queued.clear()
        assertEquals(listOf("/doc"), here.copies().drain().dropped, "the note outlives the process that wrote it")
    }

    /** ⚠⚠ An upload writes its bytes before anything says they are its own. */
    @Test
    fun aCopyBeingWrittenStays() = runTest {
        val here = device()
        here.upload("doc", "version 1")
        ingest(here, "doc", "version 2")
        val copies = here.copies()
        copies.record("/doc")
        val finish = CompletableDeferred<Unit>()
        val write = launch { LocalFileWrites.writing(here.fileDatabase, "/doc") { finish.await() } }
        runCurrent()

        assertTrue(copies.drain().waiting)
        assertNotNull(here.fileDatabase.fileSize("/doc"))

        finish.complete(Unit)
        write.join()
        assertEquals(listOf("/doc"), copies.drain().dropped)
    }

    @Test
    fun anUploadHoldsItsPath_whileItWrites() = runTest {
        val here = device()
        var seen: Boolean? = null
        val writes = object : FileContentSyncEmitter by emitter {
            override suspend fun emitFileContent(
                targetEntityId: DataId, propertyId: String, filePath: String, contentId: String, contentHash: String?,
            ): Boolean {
                if (filePath == "/doc") seen = LocalFileWrites.ifIdle(here.fileDatabase, "/doc") { true } == null
                return true
            }
            override suspend fun <T> withContentEmitOwnership(targetEntityId: DataId, propertyId: String, block: suspend () -> T): T = block()
        }
        holder.fileContentEmitter = writes
        here.upload("doc", "version 1")
        assertEquals(true, seen)
    }

    /** ⚠ On iOS another process writes the same files, and only the clock tells of it. */
    @Test
    fun aCopyWrittenMomentsAgoStays_untilItSettled() = runTest {
        val clock = FakeClock(initial = 1_000_000)
        val here = createFileProxy(backgroundScope, syncBlockEmitterHolder = holder, clock = clock)
        here.upload("doc", "version 1")
        ingest(here, "doc", "version 2")
        val stamped = object : FileDatabase by here.fileDatabase {
            override fun lastModifiedMs(filePath: String): Long = 1_000_000
        }
        val copies = here.copies(stamped, settleMs = 30_000)
        copies.record("/doc")

        assertTrue(copies.drain().waiting)
        clock.advance(30_000)
        assertEquals(listOf("/doc"), copies.drain().dropped)
    }

    @Test
    fun aCopyThatWasMoved_isCheckedWhereItWent() = runTest {
        val here = device()
        here.upload("doc", "version 1")
        ingest(here, "doc", "version 2")
        val copies = here.copies()
        copies.record("/doc")
        runCatching {
            LocalFileWrites.writing(here.fileDatabase, "/doc") {
                it.begins()
                here.fileDatabase.writeRawByteArray("/doc", "half of my edit".encodeToByteArray())
                error("the app was killed")
            }
        }

        here.sessionContext.executeAsync<Data>(
            operationId = MoveFile.ID,
            caller = null,
            params = mapOf(
                MoveFile.Params.SOURCE_PATH to "/doc".toTString(here.tContext),
                MoveFile.Params.TARGET_PATH to "/moved".toTString(here.tContext),
            ),
        )

        assertTrue(copies.drain().waiting, "what is known of the bytes went along")
        LocalFileWrites.writing(here.fileDatabase, "/moved") { it.begins() }
        assertEquals(listOf("/moved"), copies.drain().dropped)
    }

    /** ⚠ A video waits for days until the other phone is in Wi-Fi, and is asked about again and again. */
    @Test
    fun aCopyThatWaits_isReadOnlyOnce() = runTest {
        val here = device()
        here.upload("video", "version 1")
        ingest(here, "video", "version 2")
        var reads = 0
        val counting = object : FileDatabase by here.fileDatabase {
            override fun readBytesRange(filePath: String, offset: Long, length: Int): ByteArray? =
                here.fileDatabase.readBytesRange(filePath, offset, length).also { if (filePath == "/video") reads++ }
        }
        emitter.relayHolds = ContentResolvability.ABSENT
        val copies = here.copies(counting)
        copies.record("/video")

        repeat(3) { assertTrue(copies.drain().waiting) }
        assertEquals(1, reads)
    }

    /** ⚠⚠ A row is sent at once, its content when there is Wi-Fi. Until then the old copy may be the last one anywhere. */
    @Test
    fun aCopyStays_untilTheRelayHasTheNewContent() = runTest {
        val here = device()
        for (name in listOf("doc", "other")) {
            here.upload(name, "version 1")
            ingest(here, name, "version 2")
        }
        val copies = here.copies()
        copies.record("/doc")
        copies.record("/other")

        emitter.relayHolds = ContentResolvability.ABSENT
        assertTrue(copies.drain().waiting)
        emitter.relayHolds = ContentResolvability.UNKNOWN
        emitter.relayAsked = 0
        assertTrue(copies.drain().waiting)
        assertEquals(1, emitter.relayAsked, "a relay out of reach is not asked for every file")
        assertNotNull(here.fileDatabase.fileSize("/doc"))
        assertNotNull(here.fileDatabase.fileSize("/other"))

        emitter.relayHolds = ContentResolvability.RESOLVABLE
        assertEquals(listOf("/doc", "/other"), copies.drain().dropped)
    }

    /** ⚠⚠ The user's edit may be there and nowhere else, and the process that knew of it is gone. */
    @Test
    fun whatAWriteThatWasCutOffLeftStays_untilAWriteGetsThrough() = runTest {
        val here = device()
        here.upload("doc", "version 1")
        ingest(here, "doc", "version 2")
        val copies = here.copies()
        copies.record("/doc")
        runCatching {
            LocalFileWrites.writing(here.fileDatabase, "/doc") {
                it.begins()
                here.fileDatabase.writeRawByteArray("/doc", "half of my edit".encodeToByteArray())
                error("the app was killed")
            }
        }

        assertTrue(copies.drain().waiting)
        assertNotNull(here.fileDatabase.fileSize("/doc"))

        LocalFileWrites.moved(here.fileDatabase, "/doc", "/elsewhere")
        assertTrue(LocalFileWrites.isUnfinished(here.fileDatabase, "/elsewhere"), "it goes where the file goes")
        LocalFileWrites.moved(here.fileDatabase, "/elsewhere", "/doc")
        here.fileDatabase.writeRawByteArray("/other", byteArrayOf(1))
        LocalFileWrites.moved(here.fileDatabase, "/other", "/doc")
        assertFalse(LocalFileWrites.isUnfinished(here.fileDatabase, "/doc"), "other bytes are there now")
        assertEquals(listOf("/doc"), copies.drain().dropped)
    }

    /** ⚠⚠ A second attempt that gets nowhere says nothing about the edit the first one left. */
    @Test
    fun whatAWriteThatWasCutOffLeftStays_alsoWhenTheNextOneIsRefused() = runTest {
        val here = device()
        val stamped = object : FileDatabase by here.fileDatabase {
            override fun lastModifiedMs(filePath: String): Long = 1
        }
        runCatching {
            LocalFileWrites.writing(stamped, "/doc") {
                it.begins()
                stamped.writeRawByteArray("/doc", "my edit".encodeToByteArray())
                error("the app was killed")
            }
        }
        runCatching { LocalFileWrites.writing(stamped, "/doc") { error("cancelled while it waited") } }
        assertTrue(LocalFileWrites.isUnfinished(stamped, "/doc"))
        runCatching { LocalFileWrites.writing(stamped, "/doc") { it.begins(); error("the disk is full") } }
        assertTrue(LocalFileWrites.isUnfinished(stamped, "/doc"))
    }

    /** ⚠⚠ The journal owes the bytes from then on. A mark that stayed would keep the copy for good once it is outdated. */
    @Test
    fun anUploadIsUnmarkedOnceItIsJournalled_soThatAKillWhileItSendsLeavesNothing() = runTest {
        val here = device()
        val seen = mutableListOf<Pair<String, Boolean>>()
        holder.fileContentEmitter = object : FileContentSyncEmitter by emitter {
            override suspend fun journalFileContent(
                targetEntityId: DataId, propertyId: String, filePath: String, contentId: String, contentHash: String?,
            ) {
                seen += "journalled" to LocalFileWrites.isUnfinished(here.fileDatabase, filePath)
            }
            override suspend fun emitFileContent(
                targetEntityId: DataId, propertyId: String, filePath: String, contentId: String, contentHash: String?,
            ): Boolean = true.also { seen += "sending" to LocalFileWrites.isUnfinished(here.fileDatabase, filePath) }
            override suspend fun <T> withContentEmitOwnership(targetEntityId: DataId, propertyId: String, block: suspend () -> T): T = block()
        }
        here.upload("doc", "version 1")
        assertEquals(listOf("journalled" to true, "sending" to false), seen.take(2))
    }

    @Test
    fun aMarkOnACopyThatIsCurrentGoes() = runTest {
        val here = device()
        here.upload("doc", "version 1")
        LocalFileWrites.Write(here.fileDatabase, "/doc").begins()
        assertTrue(LocalFileWrites.isUnfinished(here.fileDatabase, "/doc"))
        val copies = here.copies()
        copies.record("/doc")
        copies.drain()
        assertFalse(LocalFileWrites.isUnfinished(here.fileDatabase, "/doc"))
    }

    /** ⚠⚠ Another device's row can arrive while an upload is under way. These bytes under its content id are refused by all. */
    @Test
    fun anUploadIsSentAsWhatItWrote_notAsWhatTheRowSaysByThen() = runTest {
        val here = device()
        val theirs = rowOfAnotherDevice("doc", "version 2")
        val sent = mutableListOf<String>()
        fun contentIdInTheRow() = runCatching {
            val row = here.database.getData(DataId.StringDataId.create(here.tContext, File.ID, "/doc"), asEntity = true)!!
            (here.sessionContext.resolveProperty(row, propertyRef(File.ContentId.id)) as TString).get()
        }.getOrNull()
        var mine: String? = null
        holder.fileContentEmitter = object : FileContentSyncEmitter by emitter {
            override suspend fun journalFileContent(
                targetEntityId: DataId, propertyId: String, filePath: String, contentId: String, contentHash: String?,
            ) {
                mine = contentIdInTheRow()
                sent += contentId
                here.sessionContext.saveData(theirs, origin = WriteOrigin.SYNC_INGEST)
            }
            override suspend fun emitFileContent(
                targetEntityId: DataId, propertyId: String, filePath: String, contentId: String, contentHash: String?,
            ): Boolean = true.also { if (propertyId == File.Data.id) sent += contentId }
            override suspend fun <T> withContentEmitOwnership(targetEntityId: DataId, propertyId: String, block: suspend () -> T): T = block()
        }
        here.upload("doc", "version 1")
        assertEquals(listOf(mine, mine), sent.toList<String?>())
        assertNotEquals(mine, contentIdInTheRow())
    }

    /** ⚠⚠ The version before this one marked no write: an edit it was cut off in looks like any copy nobody noted. */
    @Test
    fun theFirstSweepKeepsACopyYoungerThanItsRow() = runTest {
        val here = device()
        for (name in listOf("edited", "outdated")) {
            here.upload(name, "version 1")
            ingest(here, name, "version 2, longer")
        }
        val stamped = object : FileDatabase by here.fileDatabase {
            override fun lastModifiedMs(filePath: String): Long = if (filePath == "/edited") Long.MAX_VALUE else 1
        }
        val paths = listOf("/edited", "/outdated")
        repeat(3) { here.copies(stamped).sweep(paths) }
        assertNull(here.fileDatabase.fileSize("/outdated"))
        assertNotNull(here.fileDatabase.fileSize("/edited"))

        // ⚠ A suspicion only, and it would have lost against a later version as well. Kept for good, it would end a hub's backup.
        ingest(here, "edited", "version 3")
        here.copies(stamped).sweep(paths)
        assertNull(here.fileDatabase.fileSize("/edited"))
    }

    /** ⚠ A mark that counted although nothing was written would keep every later version out. */
    @Test
    fun aWriteThatWasKilledBeforeItsFirstByte_protectsNothing_butAnEditThatWasThereStays() = runTest {
        val here = device()
        here.upload("doc", "version 1")
        ingest(here, "doc", "version 2")
        var time = 1L
        val stamped = object : FileDatabase by here.fileDatabase {
            override fun lastModifiedMs(filePath: String): Long = time
        }
        fun killed() = LocalFileWrites.Write(stamped, "/doc").begins()

        killed()
        assertFalse(LocalFileWrites.isUnfinished(stamped, "/doc"))
        time = 2
        assertTrue(LocalFileWrites.isUnfinished(stamped, "/doc"), "now it has written")
        killed()
        assertTrue(LocalFileWrites.isUnfinished(stamped, "/doc"), "and what it wrote is still there")
    }

    /** ⚠⚠ Drive keeps the files pinned one by one in a setting of its own. */
    @Test
    fun aFilePinnedByItself_isKeptUntilTheNewVersionIsHere() = runTest {
        val here = device()
        here.upload("pinned", "version 1")
        here.upload("loose", "version 1")
        here.sessionContext.saveData(
            Entity.create<DeviceSetting>(
                context = here.tContext,
                composite = DeviceSetting.create(
                    context = here.tContext,
                    deviceId = "phone",
                    preferenceId = "drive.offline.files",
                    value = StringListAdapter.toData(listOf("/pinned"), here.tContext),
                ),
            ),
        )
        val copies = here.copies()
        for (name in listOf("pinned", "loose")) {
            ingest(here, name, "version 2")
            copies.record("/$name")
        }
        val outcome = copies.drain()
        assertEquals(listOf("/loose"), outcome.dropped)
        assertEquals(setOf("/pinned"), outcome.stale)
    }

    /** ⚠ A store that was rebuilt notes every copy, and the app can be ended while they are read. */
    @Test
    fun manyNotes_areWorkedOffInPieces_andWhatIsDoneStaysDone() = runTest {
        val here = device()
        for (name in listOf("a", "b", "c")) {
            here.upload(name, "version 1")
            ingest(here, name, "version 2")
        }
        val copies = here.copies()
        for (path in listOf("/a", "/b", "/c")) copies.record(path)
        val first = copies.drain(budgetBytes = 1)
        assertEquals(listOf("/a"), first.dropped)
        assertTrue(first.isPartial)
        assertEquals(setOf("/b", "/c"), PendingCopyChecks(here.sessionContext, here.fileDatabase).noted())

        val notes = PendingCopyChecks(here.sessionContext, here.fileDatabase)
        repeat(500) { notes.add("/many/$it") }
        runCatching { notes.process { path -> if (path == "/many/450") error("the app was ended") else true } }
        assertTrue(notes.noted().size in 1..200, "${notes.noted().size} are left")
    }

    /** ⚠⚠ On a Mac an upload of "/Report" writes into the "/report" that is there already. */
    @Test
    fun aWriteIntoAFileOfAnotherSpelling_protectsItUnderBothNames() = runTest {
        val here = device()
        here.upload("report", "version 1")
        val oneForBoth = object : FileDatabase by here.fileDatabase {
            private fun name(filePath: String) = if (filePath == "/Report") "/report" else filePath
            override fun storedPath(filePath: String) = name(filePath)
            override fun fileSize(filePath: String) = here.fileDatabase.fileSize(name(filePath))
        }
        val write = LocalFileWrites.Write(oneForBoth, "/Report")
        write.begins()
        assertTrue(LocalFileWrites.isUnfinished(oneForBoth, "/report"))
        LocalFileWrites.writing(oneForBoth, "/Report") {
            assertNull(LocalFileWrites.ifIdle(oneForBoth, "/report") { true })
        }
        write.isOwed()
        assertFalse(LocalFileWrites.isUnfinished(oneForBoth, "/report"))
        assertFalse(LocalFileWrites.isUnfinished(oneForBoth, "/Report"))
    }

    /** A browser has no offline keeper, whose rounds find these copies elsewhere. */
    @Test
    fun withoutAKeeper_everyCopyIsLookedAtOnceAtTheStart() = runTest {
        val here = device()
        val stamped = object : FileDatabase by here.fileDatabase {
            override fun lastModifiedMs(filePath: String): Long = -60_000
        }
        here.upload("doc", "version 1")
        ingestQuietly(here, "doc", "version 2")
        here.sessionContext.initFileService(
            fileDatabase = stamped,
            replacedCopies = ReplacedCopiesWiring(holder, hasKeeper = false),
        )
        runCurrent()
        assertNull(here.fileDatabase.fileSize("/doc"))
    }

    /** ⚠⚠ A hub's backup counts as complete on this answer. */
    @Test
    fun copiesNobodyLookedAtYet_areNotCalledCurrent() = runTest {
        val here = device()
        for (name in listOf("a", "b")) here.upload(name, "version 1")
        val copies = here.copies()
        assertFalse(copies.areAllCurrent(), "an older version of this app may have left outdated ones")
        copies.sweep(listOf("/a", "/b"))
        assertTrue(copies.areAllCurrent())

        for (path in listOf("/a", "/b")) here.copies().record(path)
        assertFalse(here.copies().areAllCurrent(budgetBytes = 1), "only the first was looked at")
        assertTrue(here.copies().areAllCurrent())
    }

    /** ⚠ A copy can be fetched after the other device's edit and before its row: the note is what tells. */
    @Test
    fun whatIsNotedAndWaits_isNotTakenForAnEditByTheFirstSweep() = runTest {
        val here = device()
        here.upload("doc", "version 1")
        ingest(here, "doc", "version 2, longer")
        val stamped = object : FileDatabase by here.fileDatabase {
            override fun lastModifiedMs(filePath: String): Long = Long.MAX_VALUE
        }
        val copies = here.copies(stamped)
        copies.record("/doc")
        emitter.relayHolds = ContentResolvability.ABSENT
        copies.sweep(listOf("/doc"))
        emitter.relayHolds = ContentResolvability.RESOLVABLE
        assertEquals(listOf("/doc"), copies.drain().dropped)
    }

    /** ⚠ An upload that was refused before it wrote anything must not keep an outdated copy for good. */
    @Test
    fun aWriteThatFailedBeforeItWrote_leavesNoMark() = runTest {
        val here = device()
        runCatching { LocalFileWrites.writing(here.fileDatabase, "/new") { error("refused") } }
        assertFalse(LocalFileWrites.isUnfinished(here.fileDatabase, "/new"))

        val stamped = object : FileDatabase by here.fileDatabase {
            override fun lastModifiedMs(filePath: String): Long = 1
        }
        here.fileDatabase.writeRawByteArray("/old", byteArrayOf(1))
        runCatching { LocalFileWrites.writing(stamped, "/old") { error("refused") } }
        assertFalse(LocalFileWrites.isUnfinished(stamped, "/old"))
    }

    /** ⚠⚠ On a Mac "/Report" and "/report" are one file: a peer's row must not cost the user theirs. */
    @Test
    fun bytesThatBelongToAnotherNameStay() = runTest {
        val here = device()
        here.upload("DOC", "my own file")
        here.upload("doc", "my own file")
        ingest(here, "doc", "theirs")
        val oneForBoth = object : FileDatabase by here.fileDatabase {
            override fun storedPath(filePath: String) = "/DOC"
        }
        val copies = here.copies(oneForBoth)
        copies.record("/doc")

        assertEquals(emptyList(), copies.drain().dropped)
        assertNotNull(here.fileDatabase.fileSize("/doc"))
    }

    /** ⚠ After a folder's case was changed elsewhere, its old name stays on this disk, and nothing else has it. */
    @Test
    fun bytesUnderAnOldSpellingOfTheirOwnNameAreLikeAnyOther() = runTest {
        val here = device()
        here.upload("doc", "version 1")
        ingest(here, "doc", "version 2")
        val oldSpelling = object : FileDatabase by here.fileDatabase {
            override fun storedPath(filePath: String) = "/DOC"
        }
        val copies = here.copies(oldSpelling)
        copies.record("/doc")
        assertEquals(listOf("/doc"), copies.drain().dropped)
    }

    /** ⚠ Windows keeps a file that somebody is reading, and says nothing. */
    @Test
    fun aCopyThatCouldNotBeDeletedIsNotForgotten() = runTest {
        val here = device()
        here.upload("doc", "version 1")
        ingest(here, "doc", "version 2")
        var open = true
        val windows = object : FileDatabase by here.fileDatabase {
            override fun deleteFile(filePath: String) {
                if (!(open && filePath == "/doc")) here.fileDatabase.deleteFile(filePath)
            }
        }
        val copies = here.copies(windows)
        copies.record("/doc")
        assertTrue(copies.drain().waiting)
        open = false
        assertEquals(listOf("/doc"), copies.drain().dropped)
    }

    @Test
    fun aCopyThatCannotBeRead_doesNotKeepTheOthersFromBeingChecked() = runTest {
        val here = device()
        for (name in listOf("damaged", "doc")) {
            here.upload(name, "version 1")
            ingest(here, name, "version 2")
        }
        var answersNothing = false
        val damaged = object : FileDatabase by here.fileDatabase {
            override fun readBytesRange(filePath: String, offset: Long, length: Int): ByteArray? {
                if (filePath == "/damaged") return if (answersNothing) null else error("bad sector")
                return here.fileDatabase.readBytesRange(filePath, offset, length)
            }
        }
        val copies = here.copies(damaged)
        copies.record("/damaged")
        copies.record("/doc")
        assertEquals(listOf("/doc"), copies.drain().dropped)
        assertNotNull(here.fileDatabase.fileSize("/damaged"))

        answersNothing = true
        assertTrue(copies.drain().waiting, "what cannot be read is not taken for the content of the row")
        assertNotNull(here.fileDatabase.fileSize("/damaged"))
    }

    /** The row can be replaced again while the old copy is being read. */
    @Test
    fun aCopyThatChangedWhileItWasChecked_isLookedAtAgain() = runTest {
        val here = device()
        here.upload("doc", "the first version")
        ingest(here, "doc", "version 2")
        val copies = here.copies()
        copies.record("/doc")
        holder.fileContentEmitter = object : FileContentSyncEmitter by emitter {
            override suspend fun contentResolvability(targetEntityId: DataId, contentId: String): ContentResolvability {
                here.fileDatabase.writeRawByteArray("/doc", "version 2".encodeToByteArray())
                return ContentResolvability.RESOLVABLE
            }
        }
        assertTrue(copies.drain().waiting)
        assertNotNull(here.fileDatabase.fileSize("/doc"))
        holder.fileContentEmitter = emitter
        assertEquals(emptyList(), copies.drain().dropped, "it is the current version by now")
        assertNotNull(here.fileDatabase.fileSize("/doc"))
    }

    /** Larger than one chunk: the hash is taken piece by piece, and a wrong one would cost every large file. */
    @Test
    fun aLargeCurrentCopyStays() = runTest {
        val here = device()
        val large = "x".repeat(FileContentChunkSizeBytes + 10)
        here.upload("video", large)
        ingest(here, "video", large)
        val copies = here.copies()
        copies.record("/video")
        val outcome = copies.drain()
        assertEquals(emptyList(), outcome.dropped)
        assertFalse(outcome.waiting)
    }

    /** ⚠⚠ What is pinned for a flight, and everything on a hub, is readable at every moment: old, and then new. */
    @Test
    fun whatIsKeptOfflineIsReplacedInOneStep_andNeverMissing() = runTest {
        var published = false
        val asked = mutableListOf<String>()
        lateinit var here: TestProxy
        val relay = object : OnDemandResolution {
            override suspend fun resolve(sessionContext: SessionContext, entityId: DataId, propertyId: String, params: TList<Data>?): TResult<Data?> {
                val path = (entityId as DataId.StringDataId).keyValue.get()
                asked += path
                if (published) here.fileDatabase.writeRawByteArray(path, "version 2".encodeToByteArray())
                return TResult.Success.create(sessionContext.context, null)
            }
        }
        here = createFileProxy(backgroundScope, deviceId = "phone", syncBlockEmitterHolder = holder, onDemandResolution = relay)
        here.sessionContext.initFileService(
            fileDatabase = here.fileDatabase,
            replacedCopies = ReplacedCopiesWiring(holder) { "phone" },
        )
        here.upload("pinned", "version 1")
        here.upload("loose", "version 1")
        here.sessionContext.saveData(
            Entity.create<DeviceSetting>(
                context = here.tContext,
                composite = DeviceSetting.create(
                    context = here.tContext,
                    deviceId = "phone",
                    preferenceId = FileSyncPreferences.Overrides.id,
                    value = FileSyncPreferences.Overrides.adapter.toData(
                        listOf(PathSyncOverride("/pinned", SyncPolicy.KEEP_OFFLINE)), here.tContext,
                    ),
                ),
            ),
        )

        // ⚠ Fetched before the first is saved: the test clock runs on while an upload does.
        val rows = listOf(rowOfAnotherDevice("pinned", "version 2"), rowOfAnotherDevice("loose", "version 2"))
        rows.forEach { here.sessionContext.saveData(it, origin = WriteOrigin.SYNC_INGEST) }
        runCurrent()
        assertNull(here.fileDatabase.fileSize("/loose"))
        assertEquals("version 1", here.fileDatabase.readBytes("/pinned")?.get()?.decodeToString())
        repeat(20) {
            rows.forEach { row -> here.sessionContext.saveData(row, origin = WriteOrigin.SYNC_INGEST) }
            runCurrent()
        }
        assertEquals(listOf("/pinned"), asked, "not again with every row that arrives")

        advanceTimeBy(7 * 24 * 3_600_000L)
        runCurrent()
        assertEquals("version 1", here.fileDatabase.readBytes("/pinned")?.get()?.decodeToString())
        assertTrue(asked.size in 5..10, "damaged content is downloaded whole each time: ${asked.size}")

        published = true
        here.sessionContext.executeAsync<Data>(operationId = OfflineKeeper.ID, caller = null, params = null)
        runCurrent()
        assertEquals("version 2", here.fileDatabase.readBytes("/pinned")?.get()?.decodeToString())
        asked.clear()
        advanceTimeBy(7_200_000)
        runCurrent()
        assertEquals(emptyList(), asked, "and then it is left alone")
    }

    /** The app was closed before it had looked. */
    @Test
    fun whatWasNotedBeforeAStart_isCheckedAfterIt() = runTest {
        val here = device()
        here.upload("doc", "version 1")
        ingest(here, "doc", "version 2")
        here.copies().record("/doc")

        here.sessionContext.initFileService(fileDatabase = here.fileDatabase, replacedCopies = ReplacedCopiesWiring(holder))
        runCurrent()

        assertNull(here.fileDatabase.fileSize("/doc"))
    }

    /** What an older version of the app left behind: no note, so every copy is read once. */
    @Test
    fun theSweepFindsCopiesNobodyNoted_aLittleAtATime_andOnlyOnce() = runTest {
        val here = device()
        for (name in listOf("a", "b", "c")) here.upload(name, "version 1")
        ingest(here, "a", "version 2")
        ingest(here, "c", "version 2")
        val paths = listOf("/a", "/b", "/c")
        val stamped = object : FileDatabase by here.fileDatabase {
            override fun lastModifiedMs(filePath: String): Long = -1
        }

        here.copies(stamped).sweep(paths, budgetBytes = 1)
        assertNull(here.fileDatabase.fileSize("/a"))
        assertNotNull(here.fileDatabase.fileSize("/c"), "not its turn yet")

        here.copies(stamped).sweep(paths, budgetBytes = 1_000)
        assertNull(here.fileDatabase.fileSize("/c"))
        assertNotNull(here.fileDatabase.fileSize("/b"))

        val reads = mutableListOf<String>()
        val counted = object : FileDatabase by here.fileDatabase {
            override fun readBytesRange(filePath: String, offset: Long, length: Int): ByteArray? {
                reads += filePath
                return here.fileDatabase.readBytesRange(filePath, offset, length)
            }
        }
        here.copies(counted).sweep(paths, budgetBytes = 1_000)
        assertEquals(emptyList(), reads.filterNot { "/." in it }, "every copy was read once, and that is enough")
        assertEquals(2, emitter.asked / 2, "the journal is read for what is outdated, not for every file")
    }

    @Test
    fun theSweepAlwaysFindsACopyOfAnotherSize() = runTest {
        val here = device()
        here.copies().sweep(emptyList())
        here.upload("doc", "version 1")
        ingest(here, "doc", "version 2, longer")

        here.copies().sweep(listOf("/doc"))

        assertNull(here.fileDatabase.fileSize("/doc"))
    }

    @Test
    fun namesWithLineBreaksAndPercentSignsAreKeptApart() = runTest {
        val here = device()
        val notes = PendingCopyChecks(here.sessionContext, here.fileDatabase)
        val names = listOf("/a\nb", "/a%0Ab", "/100%", "/plain")
        names.forEach(notes::add)
        val seen = mutableListOf<String>()
        notes.process { path ->
            if (path == "/plain") notes.add("/added meanwhile")
            seen += path
            path != "/100%"
        }
        assertEquals(names, seen)
        seen.clear()
        notes.process { seen.add(it) }
        assertEquals(listOf("/100%", "/added meanwhile"), seen)
    }
}
