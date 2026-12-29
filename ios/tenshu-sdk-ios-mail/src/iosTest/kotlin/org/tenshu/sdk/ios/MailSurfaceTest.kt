package org.tenshu.sdk.ios

import app.tenshu.error.ErrorCopyKey
import app.tenshu.mail.model.MailReading
import app.tenshu.mail.ui.MailAction
import app.tenshu.mail.ui.MailProblem
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import platform.Foundation.NSFileManager
import platform.Foundation.NSString
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.writeToFile
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The seam mail-ios calls (`mail-private-email-service.md` §3.9 *The iOS app*). */
class MailSurfaceTest {

    @Test
    fun theNotConnectedSurfaceSaysSo() = runTest {
        MailSurface.installNotConnected()
        assertEquals(false, MailSurface.controlReachable().first())
    }

    @Test
    fun aSavedAttachmentGetsAFileNameAFileCanHave() {
        assertEquals("_etc_passwd", MailSurface.safeFileName("/etc/passwd"))
        assertEquals("hidden", MailSurface.safeFileName(".hidden"))
        assertEquals("attachment", MailSurface.safeFileName("  "))
        assertEquals("a_b.pdf", MailSurface.safeFileName("a:b.pdf"))
    }

    @Test
    fun problemsAndFoldersReachSwiftAsPlainValues() {
        val problem = MailProblem.Failed(MailAction.SEND, ErrorCopyKey.CONTROL_NOT_RUNNING)
        assertEquals("SEND", MailSurface.problemSentence(problem))
        assertEquals(ErrorCopyKey.CONTROL_NOT_RUNNING, MailSurface.problemBecause(problem))
        assertEquals("INBOX", MailSurface.inbox)
        assertTrue(MailSurface.isSystemFolder(MailSurface.trash))
        assertFalse(MailSurface.isSystemFolder("l-0a1b"))
        assertFalse(MailSurface.isWebLink("mailto:a@b.test"))
        assertEquals("PARAGRAPH", MailSurface.blockKind(MailReading.fromPlainText("Hello").single()))
    }

    @Test
    fun searchFiltersReachSwiftByName() {
        assertEquals(listOf("UNREAD", "STARRED", "ATTACHMENT"), MailSurface.searchFilters)
        val search = MailSurface.searchViewModel()
        try {
            MailSurface.toggleSearchFilter(search, "STARRED")
            MailSurface.toggleSearchFilter(search, "NOT_A_FILTER")
            assertTrue(MailSurface.isSearchFilterOn(search.uiState.value, "STARRED"))
            assertFalse(MailSurface.isSearchFilterOn(search.uiState.value, "UNREAD"))
            MailSurface.toggleSearchFilter(search, "STARRED")
            assertFalse(MailSurface.isSearchFilterOn(search.uiState.value, "STARRED"))
        } finally {
            MailSurface.close(search)
        }
    }

    @Test
    @OptIn(kotlinx.cinterop.BetaInteropApi::class, kotlinx.cinterop.ExperimentalForeignApi::class)
    fun anImportFileIsReadWholeInChunks() = runTest {
        val path = NSTemporaryDirectory() + "mail-import-test-" + Random.nextLong().toString(16) + ".eml"
        val text = "From: a@example.org\r\nSubject: hi\r\n\r\n" + "x".repeat(3_000_000)
        assertTrue(NSString.create(string = text).writeToFile(path, atomically = true, encoding = NSUTF8StringEncoding, error = null))
        try {
            val read = StringBuilder()
            var chunks = 0
            FileMailImportSource(path).read { chunk, length ->
                chunks++
                read.append(chunk.decodeToString(0, length))
            }
            assertEquals(text, read.toString())
            assertTrue(chunks > 1, "read in pieces, never whole")
        } finally {
            NSFileManager.defaultManager.removeItemAtPath(path, null)
        }
    }
}
