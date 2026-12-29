package app.tenshu.drive.integration

import app.tenshu.control.bridge.FileProviderBridgeState
import app.tenshu.control.bridge.registerFileMethods
import app.tenshu.control.bridge.registerFileWriteMethods
import app.tenshu.drive.integration.utils.AppIntegrationKoin
import app.tenshu.drive.integration.utils.startAppIntegrationKoin
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.proxy.NativeBridgeServer
import org.tenshu.core.common.transport.StreamFramer
import org.tenshu.core.file.system.deleteFile
import org.tenshu.core.file.system.replaceFile
import org.tenshu.core.file.system.uploadFile
import org.tenshu.file.client.fileService
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * End-to-end coverage for the Phase 3 file-write bridge methods
 * (`createFolder` / `createFile` / `modifyContents` / `moveItem` / `deleteItem`)
 * over a real Unix-domain socket, backed by the in-process file-service. This is
 * the macOS Drive File Provider's write path exercised as the `.appex` will drive
 * it; reads (the Phase-2 methods, also registered) confirm each write actually
 * landed in the realm.
 */
class FileWriteBridgeRoundTripTest {

    // Short path — macOS Unix-domain sun_path caps at ~104 chars; see shortTempDirectory.
    private val tempDir = org.tenshu.core.common.shortTempDirectory("fw")

    private lateinit var appKoin: AppIntegrationKoin
    private val client: TenshuClient get() = appKoin.client

    @Before
    fun setup() {
        appKoin = startAppIntegrationKoin(clientId = "app.tenshu.drive.test")
    }

    @After
    fun tearDown() {
        // Cancel-and-join the proxy's background loops (ScheduleDrainLoop etc.)
        // before dropping the container — see AppIntegrationKoin.stop's docs for why a
        // bare close() leaves a loop NPE-ing against the torn-down DataFactory
        // and polluting the next runTest-based test.
        Files.walk(tempDir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        appKoin.stop()
    }

    @Test
    fun createModifyMoveDeleteRoundTrip() {
        val socketPath = tempDir.resolve("bridge.sock").toString()
        NativeBridgeServer(socketPath).apply {
            val state = FileProviderBridgeState()
            registerFileMethods(appKoin.koin, state)
            registerFileWriteMethods(appKoin.koin, state)
            start()
        }

        connect(socketPath).use { ch ->
            // createFolder → folder item.
            val folder = call(ch, "fileProvider.v2.createFolder", """{"parentId":"root","name":"docs"}""")
            assertTrue(folder.contains("\"isFolder\":true"), "createFolder flag: $folder")
            val docsId = idOf(folder, "docs")

            // createFile (base64 payload) → file item with the real size.
            val hello = "hello".encodeToByteArray()
            val created = call(ch, "fileProvider.v2.createFile", write(docsId, "note.txt", hello))
            assertTrue(created.contains("\"size\":${hello.size}"), "createFile size: $created")
            assertTrue(created.contains("\"parentId\":\"$docsId\""), "createFile parent: $created")
            val noteId = idOf(created, "note.txt")
            assertBytes(ch, noteId, hello)

            // modifyContents overwrites the bytes; the content version moves, the id does not.
            val updated = "hello world!".encodeToByteArray()
            val modified = call(ch, "fileProvider.v2.modifyContents", """{"id":"$noteId","data":"${b64(updated)}"}""")
            assertEquals(noteId, idOf(modified, "note.txt"))
            assertTrue(modified.contains("\"size\":${updated.size}"), "modify size: $modified")
            assertTrue(
                extractString(modified, "contentVersion") != extractString(created, "contentVersion"),
                "an overwrite must change the content version",
            )
            assertBytes(ch, noteId, updated)

            // A rename keeps the identifier — the whole point of the id map.
            val renamed = call(ch, "fileProvider.v2.moveItem", """{"id":"$noteId","parentId":"$docsId","name":"renamed.txt"}""")
            assertEquals(noteId, idOf(renamed, "renamed.txt"))
            assertBytes(ch, noteId, updated)
            assertTrue(!call(ch, "fileProvider.v2.listFolder", """{"id":"$docsId"}""").contains("\"name\":\"note.txt\""))

            // Renaming the FOLDER keeps its id and its child's, and the child still names it.
            val movedFolder = call(ch, "fileProvider.v2.moveItem", """{"id":"$docsId","parentId":"root","name":"papers"}""")
            assertEquals(docsId, idOf(movedFolder, "papers"))
            val child = call(ch, "fileProvider.v2.itemMetadata", """{"id":"$noteId"}""")
            assertEquals(noteId, idOf(child, "renamed.txt"))
            assertTrue(child.contains("\"parentId\":\"$docsId\""), "child after folder move: $child")
            assertBytes(ch, noteId, updated)

            // A no-op move is answered, not attempted.
            assertEquals(noteId, idOf(call(ch, "fileProvider.v2.moveItem", """{"id":"$noteId","parentId":"$docsId","name":"renamed.txt"}"""), "renamed.txt"))

            // A name is one path component.
            assertTrue(call(ch, "fileProvider.v2.createFolder", """{"parentId":"root","name":"a/b"}""").contains("invalid_request"))
            assertTrue(call(ch, "fileProvider.v2.moveItem", """{"id":"$noteId","parentId":"root","name":".."}""").contains("invalid_request"))

            // deleteItem removes it, and the identifier dies with it.
            assertTrue(call(ch, "fileProvider.v2.deleteItem", """{"id":"$noteId"}""").contains("\"ok\":true"))
            assertTrue(call(ch, "fileProvider.v2.itemMetadata", """{"id":"$noteId"}""").contains("not_found"))

            // A colliding folder create surfaces already_exists.
            assertTrue(
                call(ch, "fileProvider.v2.createFolder", """{"parentId":"root","name":"papers"}""").contains("already_exists"),
                "duplicate folder should conflict",
            )
        }
    }

    /**
     * A change-feed refresh lists the realm, prunes identifiers whose path is gone and mints
     * the rest. Racing a rename, an unserialised refresh prunes the identifier the rename just
     * re-pointed — so renames and refreshes are hammered against each other here and the
     * identifier must come through every one of them.
     */
    @Test
    fun anIdentifierSurvivesRenamesRacingFeedRefreshes() {
        val socketPath = tempDir.resolve("race.sock").toString()
        NativeBridgeServer(socketPath).apply {
            val state = FileProviderBridgeState()
            registerFileMethods(appKoin.koin, state)
            registerFileWriteMethods(appKoin.koin, state)
            start()
        }
        val noteId = connect(socketPath).use { ch ->
            idOf(call(ch, "fileProvider.v2.createFile", write("root", "a.txt", byteArrayOf(1))), "a.txt")
        }

        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val refresher = kotlin.concurrent.thread {
            connect(socketPath).use { ch ->
                while (!stop.get()) call(ch, "fileProvider.v2.currentAnchor")
            }
        }
        try {
            connect(socketPath).use { ch ->
                repeat(30) { round ->
                    val name = if (round % 2 == 0) "b.txt" else "a.txt"
                    val moved = call(ch, "fileProvider.v2.moveItem", """{"id":"$noteId","parentId":"root","name":"$name"}""")
                    assertEquals(noteId, idOf(moved, name), "round $round: the rename changed the identifier")
                    val after = call(ch, "fileProvider.v2.itemMetadata", """{"id":"$noteId"}""")
                    assertEquals(noteId, idOf(after, name), "round $round: the identifier died after the rename: $after")
                }
            }
        } finally {
            stop.set(true)
            refresher.join(10_000)
        }
    }

    /**
     * Contents by hand-off: only a file NAME crosses the bridge, the bytes cross in the staging
     * directory. Sized past one ranged read, so a chunked path that dropped or repeated a chunk
     * would show.
     */
    @Test
    fun contentsCrossInTheStagingDirectory_notInTheReply() {
        // Staging fails closed without POSIX permissions (Windows) — pinned in
        // FileProviderStagingTest.stagingFailsClosedWithoutPosixPermissions; the Windows
        // design needs no staging (desktop-windows-port.md §7.2).
        assumeTrue(
            "staging needs POSIX permissions",
            "posix" in java.nio.file.FileSystems.getDefault().supportedFileAttributeViews(),
        )
        val staging = tempDir.resolve("staging").toFile()
        val socketPath = tempDir.resolve("staged.sock").toString()
        NativeBridgeServer(socketPath).apply {
            val state = FileProviderBridgeState(stagingDir = staging)
            registerFileMethods(appKoin.koin, state)
            registerFileWriteMethods(appKoin.koin, state)
            start()
        }
        val payload = ByteArray(700_000) { (it * 31 % 251).toByte() }

        connect(socketPath).use { ch ->
            // Upload: the extension stages the bytes, then names them.
            java.io.File(staging, "upload-0001").writeBytes(payload)
            val created = call(ch, "fileProvider.v2.createFileFrom", """{"parentId":"root","name":"clip.bin","staged":"upload-0001"}""")
            val id = idOf(created, "clip.bin")
            assertTrue(created.contains("\"size\":${payload.size}"), "createFileFrom size: $created")
            assertTrue(!java.io.File(staging, "upload-0001").exists(), "a consumed upload must not linger as plaintext")

            // Download: the reply carries a name and a size, and no bytes.
            val fetched = call(ch, "fileProvider.v2.fetchContents", """{"id":"$id","staged":"download-0001"}""")
            assertTrue(fetched.contains("\"size\":${payload.size}"), "fetchContents size: $fetched")
            assertTrue(!fetched.contains("\"data\""), "no bytes may ride in the reply: $fetched")
            assertTrue(payload.contentEquals(java.io.File(staging, "download-0001").readBytes()), "staged bytes differ")

            // Overwrite by hand-off, read back by hand-off.
            val replacement = ByteArray(300_000) { (it % 7).toByte() }
            java.io.File(staging, "upload-0002").writeBytes(replacement)
            val modified = call(ch, "fileProvider.v2.modifyContentsFrom", """{"id":"$id","staged":"upload-0002"}""")
            assertEquals(id, idOf(modified, "clip.bin"))
            call(ch, "fileProvider.v2.fetchContents", """{"id":"$id","staged":"download-0002"}""")
            assertTrue(replacement.contentEquals(java.io.File(staging, "download-0002").readBytes()))

            // A name is a token: nothing that could address a file outside the directory.
            val outside = tempDir.resolve("outside.txt").toFile().apply { writeText("not yours") }
            val hostile = call(ch, "fileProvider.v2.createFileFrom", """{"parentId":"root","name":"x.txt","staged":"../outside.txt"}""")
            assertTrue(hostile.contains("invalid_request"), "a path as a staging name must be refused: $hostile")
            assertTrue(outside.exists(), "and must not be consumed")
            assertTrue(call(ch, "fileProvider.v2.fetchContents", """{"id":"$id","staged":"../leak"}""").contains("invalid_request"))

            // Nothing staged under that name, and an unknown id, fail without leaving a file.
            assertTrue(call(ch, "fileProvider.v2.createFileFrom", """{"parentId":"root","name":"y.txt","staged":"missing-0001"}""").contains("invalid_request"))
            assertTrue(call(ch, "fileProvider.v2.fetchContents", """{"id":"never-issued","staged":"download-0003"}""").contains("not_found"))
            assertTrue(!java.io.File(staging, "download-0003").exists())
        }
    }

    /**
     * Finder's *Keep Downloaded*: the chosen folder and everything under it say they are kept, the
     * change feed reports each of them (that is how Finder learns to download them), and the undo
     * takes it all back.
     */
    @Test
    fun keepingAFolderMarksEverythingUnderIt_throughTheChangeFeed() {
        val socketPath = tempDir.resolve("bridge.sock").toString()
        NativeBridgeServer(socketPath).apply {
            val state = FileProviderBridgeState()
            registerFileMethods(appKoin.koin, state)
            registerFileWriteMethods(appKoin.koin, state)
            start()
        }

        connect(socketPath).use { ch ->
            val tripId = idOf(call(ch, "fileProvider.v2.createFolder", """{"parentId":"root","name":"trip"}"""), "trip")
            val photoId = idOf(call(ch, "fileProvider.v2.createFile", write(tripId, "a.jpg", byteArrayOf(1))), "a.jpg")
            val otherId = idOf(call(ch, "fileProvider.v2.createFile", write("root", "other.txt", byteArrayOf(2))), "other.txt")
            val before = extractString(call(ch, "fileProvider.v2.currentAnchor"), "anchor")

            val keptFolder = call(ch, "fileProvider.v2.setKept", """{"id":"$tripId","kept":"1"}""")
            assertTrue(keptFolder.contains("\"kept\":\"self\""), "the chosen folder: $keptFolder")
            val photo = call(ch, "fileProvider.v2.itemMetadata", """{"id":"$photoId"}""")
            assertTrue(photo.contains("\"kept\":\"folder\""), "a file under it: $photo")
            assertTrue(!call(ch, "fileProvider.v2.itemMetadata", """{"id":"$otherId"}""").contains("\"kept\""))

            val changes = call(ch, "fileProvider.v2.changesSince", """{"anchor":"$before"}""")
            assertTrue(changes.contains(tripId) && changes.contains(photoId), "both must be reported: $changes")
            assertTrue(!changes.contains(otherId), "an item nothing keeps did not change: $changes")

            // A file that arrives in the kept folder later is kept from its first listing.
            val later = call(ch, "fileProvider.v2.createFile", write(tripId, "b.jpg", byteArrayOf(3)))
            assertTrue(later.contains("\"kept\":\"folder\""), "a later arrival: $later")

            // Moved out of the kept folder in Finder, a file is no longer kept.
            val movedOut = call(ch, "fileProvider.v2.moveItem", """{"id":"$photoId","parentId":"root","name":"a.jpg"}""")
            assertTrue(!movedOut.contains("\"kept\""), "moved out: $movedOut")

            val released = call(ch, "fileProvider.v2.setKept", """{"id":"$tripId","kept":"0"}""")
            assertTrue(!released.contains("\"kept\""), "the undo: $released")
            assertTrue(!call(ch, "fileProvider.v2.listFolder", """{"id":"$tripId"}""").contains("\"kept\""))

            assertTrue(call(ch, "fileProvider.v2.setKept", """{"id":"root","kept":"1"}""").contains("invalid_request"))
            assertTrue(call(ch, "fileProvider.v2.setKept", """{"id":"no-such-id","kept":"1"}""").contains("not_found"))
        }
    }

    /**
     * "Date Modified" in Finder is the file's own date. A file dragged in keeps the date its
     * template carried, a rename leaves it alone, and it is never the moment of the upload —
     * which is what made a library backed up in a day read as modified that day.
     */
    @Test
    fun aCreatedFileKeepsItsOwnModifiedDate_andARenameDoesNotMoveIt() {
        val socketPath = tempDir.resolve("bridge.sock").toString()
        NativeBridgeServer(socketPath).apply {
            val state = FileProviderBridgeState()
            registerFileMethods(appKoin.koin, state)
            registerFileWriteMethods(appKoin.koin, state)
            start()
        }

        connect(socketPath).use { ch ->
            val year2011 = 1_300_000_000_000L
            val before = System.currentTimeMillis()
            val old = call(
                ch, "fileProvider.v2.createFile",
                """{"parentId":"root","name":"old.jpg","data":"${b64(byteArrayOf(1, 2))}","modified":"$year2011"}""",
            )
            assertEquals(year2011, extractLong(old, "modified"), "the template's date must survive: $old")

            val renamed = call(
                ch, "fileProvider.v2.moveItem",
                """{"id":"${idOf(old, "old.jpg")}","parentId":"root","name":"older.jpg"}""",
            )
            assertEquals(year2011, extractLong(renamed, "modified"), "a rename is not a modification: $renamed")

            // No date on the template: the content really was written just now.
            val fresh = call(ch, "fileProvider.v2.createFile", write("root", "new.txt", byteArrayOf(3)))
            assertTrue(extractLong(fresh, "modified") >= before, "an undated create is modified now: $fresh")
        }
    }

    /**
     * A write the engine refuses for a reason that will not change must say which one. As
     * `internal` the extension retries it, and a write into a folder that is gone would be
     * staged, refused and retried without end.
     */
    @Test
    fun aWriteIntoAFolderThatIsGone_isAbsence_notAnInternalError() {
        val socketPath = tempDir.resolve("gone.sock").toString()
        NativeBridgeServer(socketPath).apply {
            val state = FileProviderBridgeState()
            registerFileMethods(appKoin.koin, state)
            registerFileWriteMethods(appKoin.koin, state)
            start()
        }
        connect(socketPath).use { ch ->
            val goneId = idOf(call(ch, "fileProvider.v2.createFolder", """{"parentId":"root","name":"gone"}"""), "gone")
            // Deleted behind the bridge, as another device would: the identifier still resolves.
            runBlocking { client.fileService.defaultFileSystem.deleteFile("/gone") }

            val file = call(ch, "fileProvider.v2.createFile", write(goneId, "a.txt", byteArrayOf(1)))
            assertTrue(file.contains("\"code\":\"not_found\""), "createFile under a missing folder: $file")
            val folder = call(ch, "fileProvider.v2.createFolder", """{"parentId":"$goneId","name":"sub"}""")
            assertTrue(folder.contains("\"code\":\"not_found\""), "createFolder under a missing folder: $folder")
            // And the folder itself lists as gone — the one failure Finder may act on.
            val listing = call(ch, "fileProvider.v2.listFolder", """{"id":"$goneId"}""")
            assertTrue(listing.contains("\"code\":\"not_found\""), "listing a deleted folder: $listing")
        }
    }

    /**
     * An edit saved in Finder names the version it started from. When another device has replaced the
     * file since, the edit must land beside it — never over it — and the answer is the file as it is now.
     */
    @Test
    fun aSaveOverANewerVersion_becomesAConflictCopy_andTheNewerVersionStays() {
        val socketPath = tempDir.resolve("base.sock").toString()
        NativeBridgeServer(socketPath).apply {
            val state = FileProviderBridgeState()
            registerFileMethods(appKoin.koin, state)
            registerFileWriteMethods(appKoin.koin, state)
            start()
        }
        connect(socketPath).use { ch ->
            val v1 = call(ch, "fileProvider.v2.createFile", write("root", "note.txt", "one".encodeToByteArray()))
            val noteId = idOf(v1, "note.txt")
            val base = digest(extractString(v1, "contentVersion"))

            // Another device replaces it.
            runBlocking {
                client.fileService.defaultFileSystem.replaceFile("/", "note.txt", "from the phone".encodeToByteArray())
            }

            val mine = "from this Mac".encodeToByteArray()
            val answer = call(ch, "fileProvider.v2.modifyContents", """{"id":"$noteId","data":"${b64(mine)}","base":"$base"}""")
            assertEquals(noteId, idOf(answer, "note.txt"))
            assertTrue(digest(extractString(answer, "contentVersion")) != base, "the answer is the newer version: $answer")
            // ⚠ What makes Finder fetch that version instead of keeping its own bytes under it.
            assertTrue(answer.contains("\"conflict\":true"), "and says it is not what was saved: $answer")
            assertBytes(ch, noteId, "from the phone".encodeToByteArray())

            val listing = call(ch, "fileProvider.v2.listFolder", """{"id":"root"}""")
            val copy = Regex(""""name":"(note \(conflict, [^"]*\)\.txt)"""").find(listing)?.groupValues?.get(1)
                ?: throw AssertionError("no conflict copy beside note.txt: $listing")
            assertBytes(ch, idOf(listing, copy), mine)

            // From the version it now has, a save goes over the file, and no second copy appears.
            val current = digest(extractString(answer, "contentVersion"))
            val saved = call(ch, "fileProvider.v2.modifyContents", """{"id":"$noteId","data":"${b64(mine)}","base":"$current"}""")
            assertEquals(noteId, idOf(saved, "note.txt"))
            assertTrue(!saved.contains("\"conflict\""), "an ordinary save is not a conflict: $saved")
            assertBytes(ch, noteId, mine)
            val after = call(ch, "fileProvider.v2.listFolder", """{"id":"root"}""")
            assertEquals(1, Regex("""\(conflict, """).findAll(after).count(), "one conflict copy only: $after")
        }
    }

    /**
     * The system asks again when a reply never reached it, with what it sent the first time. The write is already in
     * the realm, so by version alone a save conflicts with itself and a create collides with itself (§6f); a
     * re-import of a file the system forgot it had is the same question. The bytes answer it.
     */
    @Test
    fun aWriteAskedAgain_isTheSameWrite_notAConflictNorACollision() {
        val socketPath = tempDir.resolve("again.sock").toString()
        NativeBridgeServer(socketPath).apply {
            val state = FileProviderBridgeState()
            registerFileMethods(appKoin.koin, state)
            registerFileWriteMethods(appKoin.koin, state)
            start()
        }
        connect(socketPath).use { ch ->
            val one = "one".encodeToByteArray()
            val created = call(ch, "fileProvider.v2.createFile", write("root", "doc.txt", one))
            val docId = idOf(created, "doc.txt")
            val base = digest(extractString(created, "contentVersion"))

            // The create again, same bytes: the item that is there.
            assertEquals(docId, idOf(call(ch, "fileProvider.v2.createFile", write("root", "doc.txt", one)), "doc.txt"))
            // Other bytes under the name, the same length included: a collision, as before.
            val other = call(ch, "fileProvider.v2.createFile", write("root", "doc.txt", "two".encodeToByteArray()))
            assertTrue(other.contains("\"code\":\"already_exists\""), "a different file of the same size is not this one: $other")

            // A save lands, its reply is lost, and it is asked again from the version it started with.
            val two = "second draft".encodeToByteArray()
            val save = """{"id":"$docId","data":"${b64(two)}","base":"$base"}"""
            call(ch, "fileProvider.v2.modifyContents", save)
            val again = call(ch, "fileProvider.v2.modifyContents", save)
            assertEquals(docId, idOf(again, "doc.txt"))
            assertTrue(!again.contains("\"conflict\""), "its own upload is not another device's edit: $again")
            assertBytes(ch, docId, two)
            val listing = call(ch, "fileProvider.v2.listFolder", """{"id":"root"}""")
            assertTrue(!listing.contains("(conflict, "), "no copy of what is already there: $listing")
        }
    }

    /**
     * The same two answers for contents handed over by name: the staged file is hashed where it
     * lies to tell a write asked again from another device's edit, and a conflict copy is
     * uploaded from it. ⚠ No test above stages its contents, and the two paths share only the
     * comparison.
     */
    @Test
    fun aStagedSaveAskedAgain_isTheSameWrite_andOverANewerVersion_aConflictCopy() {
        org.junit.Assume.assumeTrue(
            "staging needs POSIX permissions",
            java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
        val staging = tempDir.resolve("staging-again").toFile()
        val socketPath = tempDir.resolve("sa.sock").toString()
        NativeBridgeServer(socketPath).apply {
            val state = FileProviderBridgeState(stagingDir = staging)
            registerFileMethods(appKoin.koin, state)
            registerFileWriteMethods(appKoin.koin, state)
            start()
        }
        fun stage(name: String, bytes: ByteArray) = java.io.File(staging, name).writeBytes(bytes)
        connect(socketPath).use { ch ->
            val one = ByteArray(300_000) { (it % 97).toByte() }
            stage("upload-0001", one)
            val created = call(ch, "fileProvider.v2.createFileFrom", """{"parentId":"root","name":"film.bin","staged":"upload-0001"}""")
            val id = idOf(created, "film.bin")
            val base = digest(extractString(created, "contentVersion"))

            // The create again, same contents: the item that is there. Other contents of the same length: a collision.
            stage("upload-0002", one)
            assertEquals(id, idOf(call(ch, "fileProvider.v2.createFileFrom", """{"parentId":"root","name":"film.bin","staged":"upload-0002"}"""), "film.bin"))
            stage("upload-0003", ByteArray(300_000) { (it % 89).toByte() })
            val other = call(ch, "fileProvider.v2.createFileFrom", """{"parentId":"root","name":"film.bin","staged":"upload-0003"}""")
            assertTrue(other.contains("\"code\":\"already_exists\""), "a different file of the same size is not this one: $other")

            // A save lands, its reply is lost, and it is asked again from the version it started with.
            val two = ByteArray(400_000) { (it % 83).toByte() }
            stage("upload-0004", two)
            call(ch, "fileProvider.v2.modifyContentsFrom", """{"id":"$id","staged":"upload-0004","base":"$base"}""")
            stage("upload-0005", two)
            val again = call(ch, "fileProvider.v2.modifyContentsFrom", """{"id":"$id","staged":"upload-0005","base":"$base"}""")
            assertTrue(!again.contains("\"conflict\""), "its own upload is not another device's edit: $again")
            assertBytes(ch, id, two)

            // Another device's edit in between: the save becomes a copy beside it, uploaded from the staged file.
            val mine = ByteArray(350_000) { (it % 79).toByte() }
            stage("upload-0006", mine)
            val conflict = call(ch, "fileProvider.v2.modifyContentsFrom", """{"id":"$id","staged":"upload-0006","base":"$base"}""")
            assertTrue(conflict.contains("\"conflict\":true"), "the realm moved on to other contents: $conflict")
            assertBytes(ch, id, two)
            val listing = call(ch, "fileProvider.v2.listFolder", """{"id":"root"}""")
            val copy = Regex(""""name":"(film \(conflict, [^"]*\)\.bin)"""").find(listing)?.groupValues?.get(1)
                ?: throw AssertionError("no conflict copy beside film.bin: $listing")
            assertBytes(ch, idOf(listing, copy), mine)
            assertEquals(emptyList<String>(), staging.list().orEmpty().toList(), "every staged upload is consumed")
        }
    }

    /**
     * A delete is refused when it would remove something Finder had not been shown: a file that changed
     * since the version named, a non-empty folder asked for non-recursively, and a folder that gained
     * a file since the extension was last handed the realm.
     */
    @Test
    fun aDeleteOfWhatFinderHasNotSeen_isRefused_untilItHas() {
        val socketPath = tempDir.resolve("del.sock").toString()
        NativeBridgeServer(socketPath).apply {
            val state = FileProviderBridgeState()
            registerFileMethods(appKoin.koin, state)
            registerFileWriteMethods(appKoin.koin, state)
            start()
        }
        val fileSystem = client.fileService.defaultFileSystem
        connect(socketPath).use { ch ->
            // A file, changed behind the bridge.
            val v1 = call(ch, "fileProvider.v2.createFile", write("root", "a.txt", byteArrayOf(1)))
            val aId = idOf(v1, "a.txt")
            val stale = digest(extractString(v1, "contentVersion"))
            runBlocking { fileSystem.replaceFile("/", "a.txt", byteArrayOf(2, 2)) }
            val refused = call(ch, "fileProvider.v2.deleteItem", """{"id":"$aId","base":"$stale","recursive":"0"}""")
            assertTrue(refused.contains("\"code\":\"stale\""), "a changed file is not deleted: $refused")
            assertBytes(ch, aId, byteArrayOf(2, 2))
            val now = digest(extractString(call(ch, "fileProvider.v2.itemMetadata", """{"id":"$aId"}"""), "contentVersion"))
            assertTrue(call(ch, "fileProvider.v2.deleteItem", """{"id":"$aId","base":"$now","recursive":"0"}""").contains("\"ok\":true"))

            // A folder with something in it.
            val docsId = idOf(call(ch, "fileProvider.v2.createFolder", """{"parentId":"root","name":"docs"}"""), "docs")
            call(ch, "fileProvider.v2.createFile", write(docsId, "seen.txt", byteArrayOf(1)))
            val flat = call(ch, "fileProvider.v2.deleteItem", """{"id":"$docsId","recursive":"0"}""")
            assertTrue(flat.contains("\"code\":\"not_empty\""), "non-recursive on a non-empty folder: $flat")

            // The extension is handed the realm; then another device adds a file to the folder.
            call(ch, "fileProvider.v2.listAll")
            runBlocking { fileSystem.uploadFile(parentPath = "/docs", fileName = "unseen.txt", data = byteArrayOf(9)) }
            val blind = call(ch, "fileProvider.v2.deleteItem", """{"id":"$docsId","recursive":"1"}""")
            assertTrue(blind.contains("\"code\":\"stale\""), "a folder with an unseen file is not deleted: $blind")
            assertTrue(call(ch, "fileProvider.v2.listFolder", """{"id":"$docsId"}""").contains("\"name\":\"unseen.txt\""))

            // That listing showed it. Now the delete is the user's, with everything in view.
            assertTrue(call(ch, "fileProvider.v2.deleteItem", """{"id":"$docsId","recursive":"1"}""").contains("\"ok\":true"))
            assertTrue(call(ch, "fileProvider.v2.itemMetadata", """{"id":"$docsId"}""").contains("not_found"))

            // An extension from before this sends neither parameter and is not checked.
            val oldId = idOf(call(ch, "fileProvider.v2.createFolder", """{"parentId":"root","name":"old"}"""), "old")
            runBlocking { fileSystem.uploadFile(parentPath = "/old", fileName = "x.txt", data = byteArrayOf(1)) }
            assertTrue(call(ch, "fileProvider.v2.deleteItem", """{"id":"$oldId"}""").contains("\"ok\":true"))
        }
    }

    /**
     * A listing that would remove most of what Finder was shown is not believed the first time (§6e): the identifiers
     * it would retire are not put back by the next, whole, listing, and Finder drops every downloaded copy with them.
     */
    @Test
    fun aListingThatWouldRemoveMostOfTheRealm_isHeldBack_untilItSaysSoAgain() {
        val socketPath = tempDir.resolve("guard.sock").toString()
        val now = java.util.concurrent.atomic.AtomicLong(1_000)
        NativeBridgeServer(socketPath).apply {
            val state = FileProviderBridgeState(clock = { now.get() })
            registerFileMethods(appKoin.koin, state)
            registerFileWriteMethods(appKoin.koin, state)
            start()
        }
        val fileSystem = client.fileService.defaultFileSystem
        val names = (1..12).map { "f$it.txt" }
        connect(socketPath).use { ch ->
            val manyId = idOf(call(ch, "fileProvider.v2.createFolder", """{"parentId":"root","name":"many"}"""), "many")
            names.forEach { call(ch, "fileProvider.v2.createFile", write(manyId, it, byteArrayOf(1))) }
            val firstId = idOf(call(ch, "fileProvider.v2.listAll"), "f1.txt")

            // The files are gone from the listing, as after a reset or on a cold store.
            runBlocking { names.forEach { fileSystem.deleteFile("/many/$it") } }
            val held = call(ch, "fileProvider.v2.listAll")
            assertTrue(held.contains("\"code\":\"unavailable\""), "the whole-realm listing is held back: $held")
            val heldFolder = call(ch, "fileProvider.v2.listFolder", """{"id":"$manyId"}""")
            assertTrue(heldFolder.contains("\"code\":\"unavailable\""), "and so is the folder's own: $heldFolder")
            assertTrue(call(ch, "fileProvider.v2.currentAnchor").contains("\"code\":\"unavailable\""))

            // They are back: the same items, under the identifiers Finder already holds.
            runBlocking { names.forEach { fileSystem.uploadFile(parentPath = "/many", fileName = it, data = byteArrayOf(1)) } }
            assertEquals(firstId, idOf(call(ch, "fileProvider.v2.listAll"), "f1.txt"), "no identifier was retired meanwhile")

            // Gone again, and still gone after the wait: that is what the realm holds.
            runBlocking { names.forEach { fileSystem.deleteFile("/many/$it") } }
            assertTrue(call(ch, "fileProvider.v2.listAll").contains("\"code\":\"unavailable\""))
            assertTrue(call(ch, "fileProvider.v2.listFolder", """{"id":"$manyId"}""").contains("\"code\":\"unavailable\""))
            now.addAndGet(20_000)
            val emptied = call(ch, "fileProvider.v2.listFolder", """{"id":"$manyId"}""")
            assertTrue(emptied.contains("\"items\":[]"), "believed the second time: $emptied")
            val all = call(ch, "fileProvider.v2.listAll")
            assertTrue(all.contains("\"name\":\"many\"") && !all.contains("f1.txt"), "the realm too: $all")
        }
    }

    /** A content version as the extension sends it back: hex of its SHA-256. */
    private fun digest(contentVersion: String): String =
        java.util.HexFormat.of().formatHex(
            java.security.MessageDigest.getInstance("SHA-256").digest(contentVersion.encodeToByteArray())
        )

    private fun extractLong(json: String, key: String): Long {
        val marker = "\"$key\":"
        val start = json.indexOf(marker).also { assertTrue(it >= 0, "no '$key' in: $json") } + marker.length
        return json.substring(start).takeWhile { it.isDigit() }.toLong()
    }

    private fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun write(parentId: String, name: String, bytes: ByteArray): String =
        """{"parentId":"$parentId","name":"$name","data":"${b64(bytes)}"}"""

    private fun assertBytes(ch: SocketChannel, id: String, expected: ByteArray) {
        val reply = call(ch, "fileProvider.v2.readContents", """{"id":"$id"}""")
        val decoded = Base64.getDecoder().decode(extractString(reply, "data"))
        assertTrue(expected.contentEquals(decoded), "bytes for $id differ: '${decoded.decodeToString()}'")
    }

    /** The `id` of the item named [name] in a reply; item objects are flat, so a brace scan is safe. */
    private fun idOf(reply: String, name: String): String {
        val item = Regex("""\{[^{}]*"name":"${Regex.escape(name)}"[^{}]*\}""").find(reply)?.value
            ?: throw AssertionError("no item named '$name' in: $reply")
        return extractString(item, "id")
    }

    private fun extractString(json: String, key: String): String {
        val marker = "\"$key\":\""
        val start = json.indexOf(marker).also { assertTrue(it >= 0, "no '$key' in: $json") } + marker.length
        return json.substring(start, json.indexOf('"', start))
    }

    private fun call(ch: SocketChannel, method: String, params: String = "{}"): String {
        val req = """{"v":1,"id":"t","method":"$method","params":$params}""".encodeToByteArray()
        ch.write(ByteBuffer.wrap(StreamFramer.frame(req)))
        return readFrame(ch)
    }

    private fun connect(socketPath: String): SocketChannel {
        val address = UnixDomainSocketAddress.of(socketPath)
        val deadline = System.currentTimeMillis() + 2000
        while (System.currentTimeMillis() < deadline) {
            val ch = SocketChannel.open(StandardProtocolFamily.UNIX)
            try {
                ch.connect(address); return ch
            } catch (e: Exception) {
                ch.close(); Thread.sleep(20)
            }
        }
        throw AssertionError("could not connect to bridge socket")
    }

    private fun readFrame(ch: SocketChannel): String {
        val header = ByteBuffer.allocate(4); readFully(ch, header); header.flip()
        val length = header.getInt()
        readFully(ch, ByteBuffer.allocate(1))
        val payload = ByteBuffer.allocate(length); readFully(ch, payload)
        return payload.array().decodeToString()
    }

    private fun readFully(ch: SocketChannel, buf: ByteBuffer) {
        while (buf.hasRemaining()) if (ch.read(buf) == -1) error("eof")
    }
}
