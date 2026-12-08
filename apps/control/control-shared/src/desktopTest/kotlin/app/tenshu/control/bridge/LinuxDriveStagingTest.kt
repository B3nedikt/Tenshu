package app.tenshu.control.bridge

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Linux mount's staging (`desktop-linux-file-manager.md` §3.6, F3): what a program writes, kept until the realm
 * has it, and what it refuses to hand back for upload (§7 (b)).
 */
class LinuxDriveStagingTest {

    private val dir: Path = Files.createTempDirectory("drive-staging")
    private val key = ByteArray(32) { it.toByte() }
    private val chunk = LinuxDriveStaging.CHUNK.toInt()

    @AfterTest
    fun cleanUp() {
        Files.walk(dir).use { it.sorted(Comparator.reverseOrder()).toList() }.forEach { Files.deleteIfExists(it) }
    }

    private fun staging(key: ByteArray = this.key) = LinuxDriveStaging(dir, key)

    private fun record(path: String, size: Long, base: String? = "v1") = LinuxDriveStaging.Record(path, base, 1_700_000_000_000, size)

    @Test
    fun writesAnywhereReadBackAsTheFileWouldBe() {
        val staged = staging().create()
        val model = ByteArray(0).toMutableList()
        fun write(offset: Long, bytes: ByteArray) {
            staged.write(offset, bytes)
            while (model.size < offset + bytes.size) model.add(0)
            bytes.forEachIndexed { i, b -> model[(offset + i).toInt()] = b }
        }
        val random = Random(7)
        // Sequential 128 KiB pieces across a chunk boundary, then one far past the end (a hole of zeros), then overwrites.
        repeat(10) { write(it * 131_072L, random.nextBytes(131_072)) }
        write(3L * chunk + 5, random.nextBytes(1000))
        write(chunk - 3L, random.nextBytes(10))
        write(17, random.nextBytes(3))
        staged.flush()
        assertEquals(model.size.toLong(), staged.size)
        assertContentEquals(model.toByteArray(), staged.readAll())
        assertContentEquals(model.subList(chunk - 10, chunk + 10).toByteArray(), staged.read(chunk - 10L, 20))
        assertEquals(0, staged.read(staged.size, 10).size)
    }

    @Test
    fun truncatesDownAndUp() {
        val staged = staging().create()
        val bytes = Random(1).nextBytes(2 * chunk + 100)
        staged.write(0, bytes)
        staged.truncate(chunk + 10L)
        assertContentEquals(bytes.copyOf(chunk + 10), staged.readAll())
        staged.truncate(chunk + 20L)
        assertContentEquals(bytes.copyOf(chunk + 10) + ByteArray(10), staged.readAll())
        staged.truncate(0)
        assertEquals(0, staged.readAll().size)
        staged.write(5, byteArrayOf(9))
        assertContentEquals(byteArrayOf(0, 0, 0, 0, 0, 9), staged.readAll())
    }

    @Test
    fun aSealedFileComesBackAfterARestartAndAnUnsealedOneDoesNot() {
        val first = staging()
        val sealed = first.create()
        val bytes = Random(2).nextBytes(chunk + 77)
        sealed.write(0, bytes)
        sealed.seal(record("/Docs/a.txt", bytes.size.toLong()))
        val cut = first.create()
        cut.write(0, byteArrayOf(1, 2, 3))
        cut.flush()

        val recovered = staging().recover()
        val (staged, rec) = recovered.single()
        assertEquals(record("/Docs/a.txt", bytes.size.toLong()), rec)
        assertContentEquals(bytes, staged.readAll())
        assertFalse(dir.resolve(cut.id).isDirectory(), "a file never sealed was cut off mid-write and is dropped")
    }

    @Test
    fun aNewFileKeepsNoBase() {
        val staged = staging().create()
        staged.write(0, byteArrayOf(1))
        staged.seal(record("/new.txt", 1, base = null))
        assertNull(staging().recover().single().second.base)
    }

    @Test
    fun nothingIsWrittenInTheClear() {
        val staged = staging().create()
        val marker = "a very recognisable sentence in a staged document".encodeToByteArray()
        staged.write(0, marker)
        staged.seal(record("/secret-name.txt", marker.size.toLong()))
        val everything = Files.walk(dir).use { s -> s.filter { it.isRegularFile() }.toList() }.map { Files.readAllBytes(it) }
        for (blob in everything) {
            assertFalse(String(blob, Charsets.ISO_8859_1).contains("recognisable"), "content in the clear")
            assertFalse(String(blob, Charsets.ISO_8859_1).contains("secret-name"), "the path in the clear")
        }
    }

    @Test
    fun aChunkSwappedForAnOlderOneOfTheSameFileIsRefused() {
        val staged = staging().create()
        staged.write(0, ByteArray(chunk) { 1 })
        staged.write(chunk.toLong(), byteArrayOf(5))
        staged.flush()
        val chunkFile = dir.resolve(staged.id).resolve("0")
        val older = Files.readAllBytes(chunkFile)
        staged.write(0, ByteArray(10) { 2 })
        // Moved on to the next chunk, so the first is read from disk again.
        staged.write(chunk.toLong(), byteArrayOf(6))
        staged.flush()
        // A same-user process puts back the earlier chunk: well formed, under the right key and the right index.
        Files.write(chunkFile, older)
        assertFailsWith<IllegalStateException> { staged.readAll() }
    }

    @Test
    fun aSealedFileWithAReplacedOrMissingChunkIsDroppedAtRecovery() {
        val first = staging()
        val a = first.create()
        a.write(0, ByteArray(chunk + 1) { 3 })
        a.seal(record("/a", chunk + 1L))
        val b = first.create()
        b.write(0, ByteArray(10) { 4 })
        b.seal(record("/b", 10))
        // a's second chunk is deleted; b's only chunk becomes a's first, re-encrypted under nothing it knows.
        Files.delete(dir.resolve(a.id).resolve("1"))
        Files.write(dir.resolve(b.id).resolve("0"), Files.readAllBytes(dir.resolve(b.id).resolve("0")).also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() })

        // Both are dropped at recovery: a missing chunk, and one that fails to open, are found before any upload.
        assertEquals(emptyList(), staging().recover().map { it.second.path })
    }

    @Test
    fun aSealedFileWrittenAgainIsNoLongerSealed() {
        val store = staging()
        val staged = store.create()
        staged.write(0, byteArrayOf(1, 2, 3))
        staged.seal(record("/x", 3))
        staged.unseal()
        staged.write(0, byteArrayOf(9))
        staged.flush()
        // A crash now drops the half-made edit, rather than finding its record naming chunks it no longer has.
        assertTrue(staging().recover().isEmpty())
    }

    @Test
    fun anotherKeyOpensNothing() {
        val staged = staging().create()
        staged.write(0, byteArrayOf(1, 2))
        staged.seal(record("/x", 2))
        assertTrue(staging(ByteArray(32) { 9 }).recover().isEmpty())
    }

    @Test
    fun theServedVersionsRoundTripAndABadFileReadsAsNone() {
        staging().saveServed(linkedMapOf("/a.txt" to "hash:1", "/b/c.odt" to "id:2"))
        assertEquals(mapOf("/a.txt" to "hash:1", "/b/c.odt" to "id:2"), staging().loadServed())
        Files.write(dir.resolve("served"), byteArrayOf(1, 2, 3))
        assertEquals(emptyMap(), staging().loadServed())
    }

    @Test
    fun aDiscardedFileLeavesNothing() {
        val store = staging()
        val staged = store.create()
        staged.write(0, byteArrayOf(1))
        staged.seal(record("/x", 1))
        staged.discard()
        staged.seal(record("/x", 1))
        assertFalse(dir.resolve(staged.id).isDirectory())
        assertTrue(store.recover().isEmpty())
    }
}
