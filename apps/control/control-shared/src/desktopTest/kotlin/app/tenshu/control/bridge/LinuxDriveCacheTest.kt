package app.tenshu.control.bridge

import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.isRegularFile
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The Linux mount's cache (`desktop-linux-file-manager.md` §3.5): what it keeps, and what it refuses to serve. */
class LinuxDriveCacheTest {

    private val dir: Path = Files.createTempDirectory("drive-cache")
    private val key = ByteArray(32) { it.toByte() }
    private val chunk = LinuxDriveCache.CHUNK.toInt()

    @AfterTest
    fun cleanUp() {
        Files.walk(dir).use { it.sorted(Comparator.reverseOrder()).toList() }.forEach { Files.deleteIfExists(it) }
    }

    /** A file's bytes behind a fetch that counts what it was asked for. */
    private class Source(val bytes: ByteArray) {
        val fetches = AtomicInteger()
        val fetch: suspend (Long, Int) -> ByteArray = { offset, length ->
            fetches.incrementAndGet()
            bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
        }
    }

    private fun cache(key: ByteArray = this.key, budget: Long = 1L shl 30) = LinuxDriveCache(dir, key, budget)

    private fun chunkFiles(): List<Path> = Files.walk(dir).use { s -> s.filter { it.isRegularFile() }.toList() }

    @Test
    fun aRangeAcrossChunksReadsBackAndIsNotFetchedTwice() = runBlocking {
        val source = Source(Random(1).nextBytes(chunk * 2 + 1000))
        val cache = cache()
        val offset = chunk - 10L
        val read = cache.read("c1", source.bytes.size.toLong(), offset, chunk + 20, source.fetch)
        assertContentEquals(source.bytes.copyOfRange(offset.toInt(), offset.toInt() + chunk + 20), read)
        assertEquals(3, source.fetches.get(), "the three chunks the range touches, each whole")
        cache.read("c1", source.bytes.size.toLong(), offset, chunk + 20, source.fetch)
        assertEquals(3, source.fetches.get(), "a second read is served from the cache")
    }

    @Test
    fun theLastChunkIsShortAndAReadPastTheEndIsEmpty() = runBlocking {
        val source = Source(Random(2).nextBytes(chunk + 7))
        val cache = cache()
        val size = source.bytes.size.toLong()
        assertContentEquals(source.bytes.copyOfRange(chunk, chunk + 7), cache.read("c", size, chunk.toLong(), 100, source.fetch))
        assertEquals(0, cache.read("c", size, size, 100, source.fetch).size)
    }

    @Test
    fun nothingOnDiskIsPlaintext() = runBlocking {
        val marker = "THIS-IS-A-REALM-FILE".encodeToByteArray()
        val bytes = ByteArray(chunk).also { b -> for (i in b.indices) b[i] = marker[i % marker.size] }
        cache().read("c", bytes.size.toLong(), 0, 100, Source(bytes).fetch)
        val stored = chunkFiles().single()
        val disk = Files.readAllBytes(stored)
        assertFalse(String(disk, Charsets.ISO_8859_1).contains("THIS-IS-A-REALM"))
        assertFalse(stored.toString().contains("/c/"), "the identity is not a file name")
    }

    @Test
    fun anEditedChunkIsDroppedAndFetchedAgain() = runBlocking {
        val source = Source(Random(3).nextBytes(chunk))
        cache().read("c", chunk.toLong(), 0, 10, source.fetch)
        val stored = chunkFiles().single()
        val blob = Files.readAllBytes(stored)
        blob[blob.size / 2] = (blob[blob.size / 2] + 1).toByte()
        Files.write(stored, blob)
        val again = cache()
        assertContentEquals(source.bytes.copyOfRange(0, 10), again.read("c", chunk.toLong(), 0, 10, source.fetch))
        assertEquals(2, source.fetches.get(), "the edited chunk was not served")
    }

    @Test
    fun aChunkMovedToAnotherPlaceDoesNotOpenThere() = runBlocking {
        val source = Source(Random(4).nextBytes(chunk * 2))
        val cache = cache()
        cache.read("c", source.bytes.size.toLong(), 0, 1, source.fetch)
        cache.read("c", source.bytes.size.toLong(), chunk.toLong(), 1, source.fetch)
        val (first, second) = chunkFiles().sortedBy { it.fileName.toString() }
        Files.copy(first, second, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        val again = cache()
        assertContentEquals(source.bytes.copyOfRange(chunk, chunk + 16), again.read("c", source.bytes.size.toLong(), chunk.toLong(), 16, source.fetch))
        assertEquals(3, source.fetches.get(), "chunk 0's bytes are refused as chunk 1")
    }

    @Test
    fun anotherKeyOpensNothing() = runBlocking {
        val source = Source(Random(5).nextBytes(chunk))
        cache().read("c", chunk.toLong(), 0, 10, source.fetch)
        cache(key = ByteArray(32) { 7 }).read("c", chunk.toLong(), 0, 10, source.fetch)
        assertEquals(2, source.fetches.get())
    }

    @Test
    fun theBudgetEvictsTheLeastRecentlyUsed() = runBlocking {
        val cache = cache(budget = chunk * 3L)
        val sources = (0 until 5).map { Source(Random(10 + it).nextBytes(chunk)) }
        sources.forEachIndexed { i, s -> cache.read("c$i", chunk.toLong(), 0, 1, s.fetch) }
        assertTrue(cache.usedBytes <= chunk * 3L, "used ${cache.usedBytes}")
        cache.read("c4", chunk.toLong(), 0, 1, sources[4].fetch)
        assertEquals(1, sources[4].fetches.get(), "the newest stays")
        cache.read("c0", chunk.toLong(), 0, 1, sources[0].fetch)
        assertEquals(2, sources[0].fetches.get(), "the oldest went")
    }

    @Test
    fun oneIdentityAtTwoSizesNeverServesTheOthersChunk() = runBlocking {
        // Two files the caller keyed alike: the shorter one's chunk, kept in memory, must not answer the longer one,
        // where it would stop the read loop short and leave the reading program waiting forever.
        val short = Source(Random(7).nextBytes(100))
        val long = Source(Random(8).nextBytes(200))
        val cache = cache()
        cache.read("same", 100, 0, 100, short.fetch)
        assertContentEquals(long.bytes, cache.read("same", 200, 0, 200, long.fetch))
        assertEquals(1, long.fetches.get())
    }

    @Test
    fun keptContentIsNeverEvictedAndTheRestIs() = runBlocking {
        val cache = cache(budget = chunk * 3L)
        val sources = (0 until 6).map { Source(Random(20 + it).nextBytes(chunk)) }
        cache.keep(setOf("c0", "c1"))
        sources.forEachIndexed { i, s -> cache.read("c$i", chunk.toLong(), 0, 1, s.fetch) }
        assertEquals(LinuxDriveCache.Holding.WHOLE, cache.holds("c0", chunk.toLong()), "kept, though the oldest")
        assertEquals(LinuxDriveCache.Holding.WHOLE, cache.holds("c1", chunk.toLong()))
        assertEquals(LinuxDriveCache.Holding.NONE, cache.holds("c2", chunk.toLong()), "not kept: evicted")
        assertEquals(LinuxDriveCache.Holding.WHOLE, cache.holds("c5", chunk.toLong()), "the rest has the budget beside what is kept")
        assertEquals(LinuxDriveCache.Holding.WHOLE, cache.holds("c4", chunk.toLong()))
        cache.keep(emptySet())
        repeat(3) { i -> cache.read("d$i", chunk.toLong(), 0, 1, Source(Random(40 + i).nextBytes(chunk)).fetch) }
        assertEquals(LinuxDriveCache.Holding.NONE, cache.holds("c0", chunk.toLong()), "no longer kept: evicted like the rest")
    }

    @Test
    fun holdsTellsNoneSomeAndAll() = runBlocking {
        val source = Source(Random(9).nextBytes(chunk * 2 + 5))
        val size = source.bytes.size.toLong()
        val cache = cache()
        assertEquals(LinuxDriveCache.Holding.NONE, cache.holds("c", size))
        cache.read("c", size, 0, 10, source.fetch)
        assertEquals(LinuxDriveCache.Holding.PART, cache.holds("c", size))
        cache.read("c", size, 0, size.toInt(), source.fetch)
        assertEquals(LinuxDriveCache.Holding.WHOLE, cache.holds("c", size))
        assertEquals(LinuxDriveCache.Holding.WHOLE, cache.holds("empty", 0), "an empty file is always all here")
        // A restart counts what is on disk.
        assertEquals(LinuxDriveCache.Holding.WHOLE, cache().holds("c", size))
    }

    @Test
    fun aDroppedIdentityIsFetchedAgain() = runBlocking {
        val source = Source(Random(6).nextBytes(chunk))
        val cache = cache()
        cache.read("c", chunk.toLong(), 0, 10, source.fetch)
        cache.drop("c")
        assertEquals(0L, cache.usedBytes)
        assertTrue(chunkFiles().isEmpty())
        cache.read("c", chunk.toLong(), 0, 10, source.fetch)
        assertEquals(2, source.fetches.get())
    }
}
