package app.tenshu.control.bridge

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Source-text audit over `ExplorerSyncRoot`: **an upload from the Explorer folder is never read whole**
 * (`file-streaming-upload.md` §6m). The write path needs the Cloud Files API and runs on Windows alone, so no test here
 * drives it; this one fails if it goes back to an array.
 *
 * ⚠⚠ What it guards: the upload was `readAll` into a `ByteArrayOutputStream`, hashed with `wholeFileHashOf` and sent
 * with the bytes overloads, which capped Explorer at one array (2 GiB): a larger file could be opened and edited in
 * Explorer and the edit was never uploaded.
 */
class ExplorerUploadIsStreamedTest {

    private val text: String by lazy {
        val source = File("src/desktopMain/kotlin/app/tenshu/control/bridge/ExplorerSyncRoot.kt")
        assertTrue(source.isFile, "ExplorerSyncRoot.kt moved; this test is no longer guarding.")
        source.readText()
    }

    @Test
    fun `the upload is staged, hashed on the way and handed over by name`() {
        assertTrue("uploadStaging.stage {" in text, "the write path no longer stages a copy")
        assertTrue("uploadStaging.upload(" in text, "a new file no longer goes up by name")
        assertTrue("uploadStaging.replace(" in text, "an edit no longer goes up by name")
        assertTrue("ExplorerUploadStaging.admits(" in text, "the size gate is no longer the desktop's LargestUpload")
    }

    @Test
    fun `nothing in it reads an upload whole`() {
        for (banned in BANNED) assertTrue(banned !in text, "ExplorerSyncRoot.kt uses '$banned' again: an upload read whole")
    }

    private companion object {
        val BANNED = listOf(
            "readAll(",
            "ByteArrayOutputStream",
            "wholeFileHashOf(",
            ".uploadFile(",
            ".replaceFile(",
            "MAX_UPLOAD_BYTES = LargestArrayBytes",
        )
    }
}
