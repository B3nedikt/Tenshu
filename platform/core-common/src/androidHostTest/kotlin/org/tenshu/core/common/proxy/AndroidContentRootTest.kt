package org.tenshu.core.common.proxy

import android.content.ContextWrapper
import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.tenshu.core.common.client.FileByteArrayDto

/** Moving content written by an earlier build out of `filesDir` and into its own root. */
class AndroidContentRootTest {

    private val dataDir: File = createTempDirectory("android-content-root").toFile()
    private val filesDir: File = File(dataDir, "files").apply { mkdirs() }
    private val content = File(dataDir, AndroidContentRoot.CONTENT_DIRECTORY)
    private val moving = File(dataDir, AndroidContentRoot.MOVING_NAME)

    @AfterTest
    fun cleanUp() {
        dataDir.deleteRecursively()
    }

    private fun contentRoot(
        rename: (File, File) -> Boolean = { from, to -> from.renameTo(to) },
        listEntries: (File) -> Array<String>? = { it.list() },
    ) = AndroidContentRoot({ filesDir }, { dataDir }, rename, listEntries)

    private fun seed(path: String, text: String = path): File =
        File(filesDir, path).apply {
            parentFile?.mkdirs()
            writeText(text)
        }

    private fun seedUpgradingDevice() {
        LEGACY_CONTENT.forEach { seed(it) }
        CONTROL_STATE.forEach { seed(it) }
    }

    /** Every regular file under [dir], relative path to content. */
    private fun tree(dir: File): Map<String, String> =
        dir.walkTopDown()
            .filter { it.isFile }
            .associate { it.relativeTo(dir).path to it.readText() }

    private fun assertMoved() {
        assertEquals(LEGACY_CONTENT.associateWith { it }, tree(content), "content after the move")
        assertEquals(CONTROL_STATE.associateWith { it }, tree(filesDir), "what stays in filesDir")
        assertFalse(moving.exists(), "the move directory was left behind")
    }

    @Test
    fun anUpgradeMovesContentAndLeavesControlsStateInPlace() {
        seedUpgradingDevice()

        contentRoot().ready()

        assertMoved()
    }

    @Test
    fun aRestartAfterTheMoveChangesNothing() {
        seedUpgradingDevice()
        contentRoot().ready()

        repeat(3) { contentRoot().ready() }

        assertMoved()
    }

    /** ⚠⚠ A user folder called `content` must not pass for the root and answer for other paths. */
    @Test
    fun aUserFolderNamedContentKeepsEveryFileAtItsOwnPath() {
        seed("report.pdf", "the root's report")
        seed("content/report.pdf", "the folder's report")

        val root = contentRoot().ready()

        assertEquals("the root's report", File(root, "report.pdf").readText())
        assertEquals("the folder's report", File(root, "content/report.pdf").readText())
    }

    @Test
    fun anEntryNamedLikeTheMoveDirectoryIsOrdinaryContent() {
        seed(AndroidContentRoot.MOVING_NAME, "named like the move")
        seed("photo.jpg")

        val root = contentRoot().ready()

        assertEquals("named like the move", File(root, AndroidContentRoot.MOVING_NAME).readText())
        assertEquals("photo.jpg", File(root, "photo.jpg").readText())
        assertFalse(moving.exists())
    }

    /** Killed before each rename in turn, then restarted: the same result every time. */
    @Test
    fun aMoveKilledAtAnyStepResumesToTheSameResult() {
        seedUpgradingDevice()
        var renames = 0
        contentRoot(rename = { from, to -> renames++; from.renameTo(to) }).ready()
        assertTrue(renames > LEGACY_TOP_LEVEL_ENTRIES, "the fixture must exercise the move")

        for (killedAt in 0 until renames) {
            content.deleteRecursively()
            moving.deleteRecursively()
            filesDir.deleteRecursively()
            filesDir.mkdirs()
            seedUpgradingDevice()
            var seen = 0
            val dying = contentRoot(rename = { from, to ->
                if (seen++ == killedAt) false else from.renameTo(to)
            })

            assertFailsWith<IOException>("rename $killedAt") { dying.ready() }

            contentRoot().ready()
            assertMoved()
        }
    }

    /** A failed move is an error and not an empty library, and the same instance can retry it. */
    @Test
    fun aFailedMoveIsRaisedAndRetried() {
        seedUpgradingDevice()
        var failing = true
        val root = contentRoot(rename = { from, to -> !failing && from.renameTo(to) })

        assertFailsWith<IOException> { root.ready() }
        failing = false
        root.ready()

        assertMoved()
    }

    /** ⚠ A listing that failed is not an empty directory, and must not finish the move. */
    @Test
    fun aFailedListingFinishesNothing() {
        seedUpgradingDevice()

        assertFailsWith<IOException> { contentRoot(listEntries = { null }).ready() }

        assertFalse(content.exists(), "a failed listing must not create the root")
        contentRoot().ready()
        assertMoved()
    }

    /** ⚠⚠ Once the root exists nothing moves again, so later state is never swept into it. */
    @Test
    fun aFinishedMoveNeverSweepsLaterStateIntoContent() {
        seedUpgradingDevice()
        contentRoot().ready()
        seed("datastore/settings.pb")

        contentRoot().ready()

        assertEquals("datastore/settings.pb", File(filesDir, "datastore/settings.pb").readText())
        assertFalse(File(content, "datastore").exists())
    }

    @Test
    fun theStoreInventoryIsExactNotAPrefix() {
        CONTROL_STATE.map { it.substringBefore('/') }
            .forEach { assertTrue(AndroidContentRoot.isControlState(it), it) }
        listOf("objects.db.txt", "objects.dbx", "my objects.db", "objects.db-backup", "Photos")
            .forEach { assertFalse(AndroidContentRoot.isControlState(it), "$it is user content") }
    }

    private fun database(data: File = dataDir, files: File = filesDir) = AndroidFileDatabaseImpl(
        object : ContextWrapper(null) {
            override fun getFilesDir(): File = files
            override fun getDataDir(): File = data
        }
    )

    /** The requirement end to end: bytes from before the upgrade, read through the new store. */
    @Test
    fun bytesFromBeforeTheUpgradeStayReadable() {
        seedUpgradingDevice()
        val db = database()

        for (path in LEGACY_CONTENT) {
            val logical = "/$path"
            assertEquals(path.length.toLong(), db.fileSize(logical), logical)
            val bytes = assertNotNull(db.readBytes(logical), logical)
            assertContentEquals(path.toByteArray(), bytes.get(), logical)

            // The host path a reply is tokenized from has to pass the same store's own check.
            val handle = assertNotNull(bytes as? FileByteArrayDto, logical)
            val reopened = assertNotNull(db.getFile(String(handle.fileId)), logical)
            assertEquals(path, reopened.readText())
        }
    }

    /** ⚠ Dependency wiring reads the location, so a stuck move must not fail unrelated operations. */
    @Test
    fun aStuckMoveLeavesTheLocationReadableAndTheStoreRaising() {
        // A directory that cannot exist, because a regular file sits where its parent must go.
        val unusable = File(seed("not-a-directory"), "data")
        val db = database(unusable, File(unusable, "files"))

        assertEquals(File(unusable, AndroidContentRoot.CONTENT_DIRECTORY), db.contentRootLocation())
        assertFailsWith<IOException> { db.fileSize("/loose-file.pdf") }
    }

    private companion object {
        val LEGACY_CONTENT = listOf(
            "Dolomites 2026/day one/IMG_0001.jpg",
            "Sintra/palace.heic",
            "loose-file.pdf",
            "content/a folder the user named content/notes.txt",
            ".thumbnails/content-id/list",
            ".shared/realm/file",
            ".health/streams/workout",
            "inference/models/model.onnx",
            "objects.db.txt",
        )

        const val LEGACY_TOP_LEVEL_ENTRIES = 9

        val CONTROL_STATE = listOf(
            "objects.db",
            "objects.db-wal",
            "objects.db-shm",
            "objects.db-journal",
            "objects.db.lock",
            "objects.db.log",
            "objects.db.contended-1763850000000-12345.log",
            ".previews/abc__256x256",
            "profileInstalled",
            "profileinstaller_profileWrittenFor_lastUpdateTime.dat",
        )
    }
}
