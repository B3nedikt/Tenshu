package app.tenshu.sdk.internal

import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.file.proxy.ExtractedTextSlot
import org.tenshu.file.proxy.FileBytesPropertyWriter
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * CS6-D1 (`drive-content-search.md` §27.6): the browser's cache of published text holds it sealed,
 * never in the clear, and only text paths are touched.
 */
class SealedTextFileDatabaseTest {

    private val crypto = JsRuntime.syncCryptoManager
    private val words = "the marmalade order, invoice 2024-113".encodeToByteArray()

    private fun sealed(inner: InMemoryFileDatabase = InMemoryFileDatabase(), key: () -> ByteArray? = { KEY }) =
        inner to SealedTextFileDatabase(inner, crypto, key)

    private fun ByteArray.contains(needle: ByteArray): Boolean =
        (0..size - needle.size).any { start -> needle.indices.all { this[start + it] == needle[it] } }

    @Test
    fun aTextSlotIsStoredSealed_andReadsBackOpened() {
        val (inner, files) = sealed()
        val path = FileBytesPropertyWriter.textPath("content-1", "layer")
        files.writeRawByteArray(path, words)

        val atRest = assertNotNull(inner.readBytes(path)).get()
        assertFalse(atRest.contains("marmalade".encodeToByteArray()), "the words must not be at rest in the clear")
        assertContentEquals(words, files.readBytes(path)?.get())
        assertEquals(words.size.toLong(), files.fileSize(path))
    }

    /** ⚠ Both roots the slot writes to: a withdrawn blob waits outside the text tree (`ExtractedTextSlot.withdraw`). */
    @Test
    fun theRootsAreTheSlotsOwnPaths() {
        val roots = SealedTextFileDatabase.TEXT_ROOTS
        assertTrue(roots.any { FileBytesPropertyWriter.textPath("c", "layer").startsWith("$it/") })
        assertTrue(roots.any { FileBytesPropertyWriter.textPath("c", "ocr").startsWith("$it/") })
        assertTrue(roots.any { ExtractedTextSlot.withdrawnPath("c", "layer").startsWith("$it/") })
        assertEquals(ExtractedTextSlot.TEXT_ROOT, roots.first())
    }

    @Test
    fun anyOtherPathPassesThroughUntouched() {
        val (inner, files) = sealed()
        files.writeRawByteArray("/Documents/letter.txt", words)
        assertContentEquals(words, inner.readBytes("/Documents/letter.txt")?.get())
        // ⚠ A sibling whose name only starts like the root is not under it.
        files.writeRawByteArray("/.textual/notes.txt", words)
        assertContentEquals(words, inner.readBytes("/.textual/notes.txt")?.get())
    }

    /** ⚠⚠ No key, no write: the realm is not unlocked, so nothing may land in the clear. */
    @Test
    fun withoutTheRealmKeyNothingIsWritten_andNothingReads() {
        var key: ByteArray? = null
        val (inner, files) = sealed(key = { key })
        val path = FileBytesPropertyWriter.textPath("content-2", "layer")
        files.writeRawByteArray(path, words)
        assertNull(inner.readBytes(path), "a text written without the key must not be stored")

        key = KEY
        files.writeRawByteArray(path, words)
        key = null
        assertNull(files.readBytes(path), "a sealed text does not open without the key")
        assertNull(files.fileSize(path), "an unopenable text reads as not fetched")
    }

    @Test
    fun anotherRealmsKeyDoesNotOpenIt() {
        var key: ByteArray? = KEY
        val (_, files) = sealed(key = { key })
        val path = FileBytesPropertyWriter.textPath("content-3", "layer")
        files.writeRawByteArray(path, words)
        key = Random.nextBytes(32)
        assertNull(files.readBytes(path))
    }

    /** The path is bound in: a blob copied under another content's path does not open there. */
    @Test
    fun aBlobCopiedToAnotherPathDoesNotOpen() {
        val (inner, files) = sealed()
        val a = FileBytesPropertyWriter.textPath("content-a", "layer")
        val b = FileBytesPropertyWriter.textPath("content-b", "layer")
        files.writeRawByteArray(a, words)
        inner.writeRawByteArray(b, assertNotNull(inner.readBytes(a)).get())
        assertNull(files.readBytes(b))
    }

    /** The resolver's shape: chunks into a partial sibling, then a promote by move. */
    @Test
    fun aRangedWriteThenAMoveLandsSealedAtTheFinalPath() {
        val (inner, files) = sealed()
        val final = FileBytesPropertyWriter.textPath("content-4", "layer")
        val partial = "$final.tenshu-partial"
        files.writeBytesRange(partial, 0, words.copyOfRange(0, 10))
        files.writeBytesRange(partial, 10, words.copyOfRange(10, words.size))
        files.moveFile(partial, final)

        assertNull(inner.readBytes(partial))
        assertFalse(assertNotNull(inner.readBytes(final)).get().contains("marmalade".encodeToByteArray()))
        assertContentEquals(words, files.readBytes(final)?.get())
        assertContentEquals(words.copyOfRange(4, 14), files.readBytesRange(final, 4, 10))
    }

    @Test
    fun deleteTreeDropsTheCache() {
        val (inner, files) = sealed()
        val path = FileBytesPropertyWriter.textPath("content-5", "layer")
        files.writeRawByteArray(path, words)
        assertTrue(files.deleteTree(ExtractedTextSlot.TEXT_ROOT))
        assertNull(inner.readBytes(path))
    }

    private companion object {
        val KEY = ByteArray(32) { it.toByte() }
    }
}
