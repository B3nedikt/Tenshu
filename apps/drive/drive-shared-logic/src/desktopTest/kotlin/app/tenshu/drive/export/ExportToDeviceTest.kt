package app.tenshu.drive.export

import app.tenshu.drive.data.SHARED_FILE_READ_BYTES
import kotlinx.coroutines.test.runTest
import org.tenshu.sync.StreamingContentHandle
import app.tenshu.drive.data.ExportStamp
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExportToDeviceTest {

    private class Source(
        val files: Map<String, ByteArray>,
        val dates: Map<String, Long> = emptyMap(),
        /** Paths whose stream ends early: every read past [SHARED_FILE_READ_BYTES] fails. */
        val broken: Set<String> = emptySet(),
        /** Paths that open no stream and are only readable whole. */
        val streamless: Map<String, ByteArray> = emptyMap(),
        /** Folders whose listing fails. */
        val unlistable: Set<String> = emptySet(),
        /** The size a row states, where it differs from the bytes there are. */
        val sizes: Map<String, Long> = emptyMap(),
    ) : ExportSource {
        val readWhole = mutableListOf<String>()

        override suspend fun readWhole(path: String): ByteArray? {
            readWhole += path
            return streamless[path]
        }

        val opened = mutableListOf<String>()
        var closed = 0
        var largestRead = 0

        override suspend fun filesUnder(folderPath: String): List<String>? =
            if (folderPath in unlistable) null else files.keys.filter { it.startsWith("$folderPath/") }

        override suspend fun open(path: String): StreamingContentHandle? {
            val bytes = files[path] ?: return null
            opened += path
            return StreamingContentHandle(
                handle = path,
                totalSize = bytes.size.toLong(),
                readRangeFn = { _, offset, length ->
                    largestRead = maxOf(largestRead, length)
                    if (path in broken && offset > 0) null
                    else bytes.copyOfRange(offset.toInt(), minOf(bytes.size, offset.toInt() + length))
                },
                closeFn = { closed++ },
            )
        }

        override suspend fun stamp(path: String): ExportStamp? {
            val size = sizes[path] ?: (files[path] ?: streamless[path])?.size?.toLong()
            return ExportStamp(dates[path], size)
        }
    }

    private class Device(val commitAnswer: Boolean? = true, override val available: Boolean = true) : DeviceExports {
        val kept = mutableMapOf<String, ByteArray>()
        val dates = mutableMapOf<String, Long?>()
        var aborted = 0
        var began = 0
        var discarded = 0

        override fun begin(): DeviceExportBatch {
            began++
            return object : DeviceExportBatch {
                override fun create(relativePath: String, modifiedAtMs: Long?) = object : DeviceExportWriter {
                    var bytes = ByteArray(0)
                    override fun write(bytes: ByteArray): Boolean { this.bytes += bytes; return true }
                    override fun finish(): Boolean { kept[relativePath] = bytes; dates[relativePath] = modifiedAtMs; return true }
                    override fun abort() { aborted++ }
                }
                override suspend fun commit(): Boolean? = commitAnswer
                override fun discard() { discarded++ }
            }
        }
    }

    @Test
    fun aFileArrivesWholeUnderItsNameAndItsOwnDate() = runTest {
        val bytes = ByteArray(SHARED_FILE_READ_BYTES * 2 + 17) { it.toByte() }
        val source = Source(mapOf("/Docs/report.pdf" to bytes), dates = mapOf("/Docs/report.pdf" to 1_700_000_000_000))
        val device = Device()

        val outcome = ExportToDevice(source, device).export(listOf(ExportItem("/Docs/report.pdf", isFolder = false)))

        assertEquals(ExportOutcome(saved = 1, failed = 0), outcome)
        assertContentEquals(bytes, device.kept["report.pdf"])
        assertEquals(1_700_000_000_000, device.dates["report.pdf"])
        assertEquals(SHARED_FILE_READ_BYTES, source.largestRead, "never read whole")
        assertEquals(1, source.closed)
        assertEquals(1, device.discarded)
    }

    @Test
    fun aFolderKeepsItsShape() = runTest {
        val source = Source(
            mapOf(
                "/Trip/a.jpg" to byteArrayOf(1),
                "/Trip/day1/b.jpg" to byteArrayOf(2),
                "/Trip/day1/raw/c.dng" to byteArrayOf(3),
                "/Tripwire/d.txt" to byteArrayOf(4),
            ),
        )
        val device = Device()

        val outcome = ExportToDevice(source, device).export(listOf(ExportItem("/Trip", isFolder = true)))

        assertEquals(ExportOutcome(saved = 3, failed = 0), outcome)
        assertEquals(setOf("Trip/a.jpg", "Trip/day1/b.jpg", "Trip/day1/raw/c.dng"), device.kept.keys)
    }

    @Test
    fun aShortStreamLeavesNoFileAndTheRestStillSave() = runTest {
        val big = ByteArray(SHARED_FILE_READ_BYTES + 5)
        val source = Source(mapOf("/F/broken.mov" to big, "/F/fine.txt" to byteArrayOf(7)), broken = setOf("/F/broken.mov"))
        val device = Device()

        val outcome = ExportToDevice(source, device).export(listOf(ExportItem("/F", isFolder = true)))

        assertEquals(ExportOutcome(saved = 1, failed = 1), outcome)
        assertEquals(setOf("F/fine.txt"), device.kept.keys)
        assertEquals(1, device.aborted)
        assertEquals(2, source.closed, "a failed stream is closed too")
    }

    @Test
    fun aFileWithNoStreamIsReadWhole_andAStreamedOneNeverIs() = runTest {
        val source = Source(
            files = mapOf("/streamed.bin" to byteArrayOf(1, 2)),
            streamless = mapOf("/local.txt" to byteArrayOf(9, 9, 9)),
            dates = mapOf("/local.txt" to 42L),
        )
        val device = Device()

        val outcome = ExportToDevice(source, device).export(
            listOf(ExportItem("/streamed.bin", isFolder = false), ExportItem("/local.txt", isFolder = false)),
        )

        assertEquals(ExportOutcome(saved = 2, failed = 0), outcome)
        assertContentEquals(byteArrayOf(9, 9, 9), device.kept["local.txt"])
        assertEquals(42L, device.dates["local.txt"])
        assertEquals(listOf("/local.txt"), source.readWhole)
    }

    @Test
    fun aFolderThatCannotBeListedIsAFailure_neverAnEmptyFolder() = runTest {
        val source = Source(mapOf("/a.txt" to byteArrayOf(1), "/Trip/x.jpg" to byteArrayOf(2)), unlistable = setOf("/Trip"))
        val device = Device()

        val outcome = ExportToDevice(source, device).export(
            listOf(ExportItem("/a.txt", isFolder = false), ExportItem("/Trip", isFolder = true)),
        )

        assertEquals(ExportOutcome(saved = 1, failed = 1), outcome)
        assertFalse(ExportToDevice(source, Device()).export(listOf(ExportItem("/Trip", isFolder = true))).nothingToSave)
    }

    @Test
    fun namesThatReduceToOneSafeNameEachGetAPathOfTheirOwn() = runTest {
        val source = Source(
            mapOf(
                "/F/a:b.txt" to byteArrayOf(1),
                "/F/ab.txt" to byteArrayOf(2),
                "/F/AB.txt" to byteArrayOf(3),
                "/Other/ab.txt" to byteArrayOf(4),
            ),
        )
        val device = Device()

        val outcome = ExportToDevice(source, device).export(
            listOf(ExportItem("/F", isFolder = true), ExportItem("/Other/ab.txt", isFolder = false)),
        )

        assertEquals(ExportOutcome(saved = 4, failed = 0), outcome)
        assertEquals(4, device.kept.size)
        assertEquals(4, device.kept.keys.map { it.lowercase() }.toSet().size)
        assertTrue(device.kept.keys.all { it == "ab.txt" || it.startsWith("F/") })
    }

    @Test
    fun aWholeReadIsRefusedForALargeFile_andForOneThatIsNotItsStatedSize() = runTest {
        val source = Source(
            files = emptyMap(),
            streamless = mapOf("/big.mov" to byteArrayOf(1), "/short.txt" to byteArrayOf(1, 2)),
            sizes = mapOf("/big.mov" to WHOLE_READ_MAX_BYTES + 1, "/short.txt" to 3L),
        )
        val device = Device()

        val outcome = ExportToDevice(source, device).export(
            listOf(ExportItem("/big.mov", isFolder = false), ExportItem("/short.txt", isFolder = false)),
        )

        assertEquals(ExportOutcome(saved = 0, failed = 2), outcome)
        assertTrue(device.kept.isEmpty())
        // ⚠ The large one is never read at all: the refusal is what bounds the memory.
        assertEquals(listOf("/short.txt"), source.readWhole)
    }

    @Test
    fun aMissingFileIsAFailureNotACrash() = runTest {
        val device = Device()
        val outcome = ExportToDevice(Source(emptyMap()), device).export(listOf(ExportItem("/gone.txt", isFolder = false)))
        assertEquals(ExportOutcome(saved = 0, failed = 1), outcome)
        assertTrue(device.kept.isEmpty())
    }

    @Test
    fun aDeclinedPickerIsNeitherSavedNorFailed() = runTest {
        val device = Device(commitAnswer = null)
        val outcome = ExportToDevice(Source(mapOf("/a.txt" to byteArrayOf(1))), device)
            .export(listOf(ExportItem("/a.txt", isFolder = false)))
        assertEquals(ExportOutcome(saved = 0, failed = 0, declined = true), outcome)
        assertEquals(1, device.discarded)
    }

    @Test
    fun aFailedHandoverCountsEveryFileAsFailed() = runTest {
        val outcome = ExportToDevice(Source(mapOf("/a.txt" to byteArrayOf(1))), Device(commitAnswer = false))
            .export(listOf(ExportItem("/a.txt", isFolder = false)))
        assertEquals(ExportOutcome(saved = 0, failed = 1), outcome)
    }

    @Test
    fun anEmptyFolderSavesNothingAndSaysSo() = runTest {
        val outcome = ExportToDevice(Source(emptyMap()), Device()).export(listOf(ExportItem("/Empty", isFolder = true)))
        assertTrue(outcome.nothingToSave)
    }

    @Test
    fun withNowhereToSaveNothingIsRead() = runTest {
        val source = Source(mapOf("/a.txt" to byteArrayOf(1)))
        val device = Device(available = false)
        val export = ExportToDevice(source, device)

        assertFalse(export.available)
        assertEquals(ExportOutcome(saved = 0, failed = 1), export.export(listOf(ExportItem("/a.txt", isFolder = false))))
        assertTrue(source.opened.isEmpty())
        assertEquals(0, device.began)
    }

    @Test
    fun aNameThatWouldLeaveTheFolderIsReducedToASafeSegment() = runTest {
        val source = Source(mapOf("/F/..\\evil:name?.txt" to byteArrayOf(1)))
        val device = Device()
        ExportToDevice(source, device).export(listOf(ExportItem("/F", isFolder = true)))
        val only = device.kept.keys.single()
        assertEquals("F", only.substringBefore('/'))
        assertNull(Regex("""[\\:?]|\.\./""").find(only))
    }
}
