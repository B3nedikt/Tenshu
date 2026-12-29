package app.tenshu.macos.video

import org.junit.Assume.assumeTrue
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * AVFoundation plays a video it never sees as a file: every byte comes from a
 * [MacVideoByteSource], asked for by range (`drive-streaming-preview.md` S9).
 */
class MacVideoStreamTest {

    private class Read(val offset: Long, val length: Int)

    /** Serves [bytes], at most [mostPerRead] a read, and records what was asked. */
    private class ArraySource(
        private val bytes: ByteArray,
        private val mostPerRead: Int = Int.MAX_VALUE,
    ) : MacVideoByteSource {
        val reads: MutableList<Read> = Collections.synchronizedList(mutableListOf())
        val failing = AtomicBoolean(false)

        /** While closed, a read at or past [gateFrom] waits here, as one does on a slow connection. */
        val gate = CountDownLatch(1).also { it.countDown() }.let(::AtomicReference)
        @Volatile var gateFrom = Long.MAX_VALUE
        val waiting = CountDownLatch(1)

        override val totalSize: Long get() = bytes.size.toLong()
        override fun read(offset: Long, length: Int): ByteArray? {
            reads += Read(offset, length)
            if (offset >= gateFrom) {
                waiting.countDown()
                gate.get().await()
            }
            if (failing.get()) return null
            val from = offset.coerceAtMost(totalSize).toInt()
            return bytes.copyOfRange(from, minOf(bytes.size, from + minOf(length, mostPerRead)))
        }
    }

    /**
     * The fixture with [padding] bytes of nothing between its samples and its index, which is at the
     * end: a file too big for one piece, whose index is megabytes from its start. The sample offsets
     * the index holds stay true, because nothing before the samples moved.
     */
    private fun padded(padding: Int): ByteArray {
        val video = fixture()
        var offset = 0
        var index = -1
        while (offset < video.size) {
            val size = ByteBuffer.wrap(video, offset, 4).int
            if (String(video, offset + 4, 4, Charsets.US_ASCII) == "moov") index = offset
            offset += size
        }
        assertTrue(index > 0, "the fixture's index follows its samples")
        val free = ByteBuffer.allocate(8).putInt(padding).put("free".toByteArray(Charsets.US_ASCII)).array()
        return video.copyOfRange(0, index) + free + ByteArray(padding - 8) + video.copyOfRange(index, video.size)
    }

    private fun fixture(): ByteArray {
        assumeTrue("needs macOS: AVFoundation over FFM", MacVideoPlayer.isAvailable)
        val file = File("../windows-helpers/src/testFixtures/resources/app/tenshu/windows/poster-h264.mp4")
        assertTrue(file.isFile, "the shared video fixture at ${file.absolutePath}")
        return file.readBytes()
    }

    private fun MacVideoSession.awaitFrame(seconds: Int = 15) = run {
        var frame = nextFrame()
        val deadline = System.nanoTime() + seconds * 1_000_000_000L
        while (frame == null && !hasFailed && System.nanoTime() < deadline) {
            // wall-clock: AVFoundation decodes on its own threads and publishes no event to wait on
            Thread.sleep(20)
            frame = nextFrame()
        }
        frame
    }

    @Test
    fun aVideoServedByRange_playsAFrame() {
        val source = ArraySource(fixture())
        val session = assertNotNull(MacVideoPlayer.openStream(source, "clip.mp4"))
        try {
            session.play()
            val frame = assertNotNull(session.awaitFrame(), "a decoded frame from bytes served by range")
            assertEquals(64 to 40, frame.width to frame.height)
            assertEquals(2.0, session.durationSeconds)
            assertTrue(source.reads.isNotEmpty())
            assertTrue(source.reads.all { it.length <= MacVideoStreamLoader.RANGE_BYTES })
        } finally {
            session.close()
        }
    }

    @Test
    fun aFileOfManyPieces_whoseIndexIsFarFromItsStart_plays() {
        val source = ArraySource(padded(4 * 1024 * 1024))
        val session = assertNotNull(MacVideoPlayer.openStream(source, "clip.mp4"))
        try {
            session.play()
            assertNotNull(session.awaitFrame(), "a frame from a file read in more than one piece")
            assertEquals(2.0, session.durationSeconds)
            assertTrue(source.reads.all { it.length <= MacVideoStreamLoader.RANGE_BYTES })
            assertTrue(
                source.reads.any { it.offset >= MacVideoStreamLoader.RANGE_BYTES },
                "a piece beyond the first was read: ${source.reads.map { it.offset }.distinct().take(12)}",
            )
        } finally {
            session.close()
        }
    }

    @Test
    fun aSourceThatAnswersLessThanAsked_isAskedForTheRest() {
        // 100 bytes a read: the samples and the index each arrive over several reads, and a read
        // that did not continue exactly where the last one ended would hand AVFoundation a broken file.
        val source = ArraySource(padded(64 * 1024), mostPerRead = 100)
        val session = assertNotNull(MacVideoPlayer.openStream(source, "clip.mp4"))
        try {
            session.play()
            assertNotNull(session.awaitFrame(), "a frame from a source that answers in short reads")
        } finally {
            session.close()
        }
    }

    @Test
    fun twoVideosOpenAtOnce_eachReadItsOwnSource() {
        val first = ArraySource(fixture())
        val second = ArraySource(padded(64 * 1024))
        val one = assertNotNull(MacVideoPlayer.openStream(first, "one.mp4"))
        val two = assertNotNull(MacVideoPlayer.openStream(second, "two.mp4"))
        try {
            one.play(); two.play()
            assertNotNull(one.awaitFrame())
            assertNotNull(two.awaitFrame())
            // Each loader is told its own length: the short video is never asked past its end.
            assertTrue(first.reads.all { it.offset + it.length <= first.totalSize })
            assertTrue(second.reads.any { it.offset + it.length > first.totalSize }, "the longer video's own bytes")
        } finally {
            one.close(); two.close()
        }
    }

    @Test
    fun closingWhileAReadWaits_endsQuietly_andNothingMoreIsAsked() {
        val source = ArraySource(padded(4 * 1024 * 1024))
        // Past the first piece every read waits, so opening (which needs the index at the end) cannot finish.
        source.gate.set(CountDownLatch(1))
        source.gateFrom = MacVideoStreamLoader.RANGE_BYTES.toLong()
        val opened = AtomicReference<MacVideoSession?>()
        val opener = thread { opened.set(MacVideoPlayer.openStream(source, "clip.mp4")) }
        assertTrue(source.waiting.await(15, TimeUnit.SECONDS), "a read is waiting on the source")

        // The reads fail from here, as they do once the view model has closed the stream.
        source.failing.set(true)
        source.gate.get().countDown()
        opener.join(15_000)
        assertTrue(!opener.isAlive, "opening returns once its reads have failed")
        val session = assertNotNull(opened.get())
        assertEquals(null, session.awaitFrame(2))
        session.close()
        val after = source.reads.size
        // wall-clock: proving that nothing arrives needs a window in which it could have
        Thread.sleep(300)
        assertEquals(after, source.reads.size, "a closed session asks for nothing")
    }

    @Test
    fun aSourceThatCannotRead_failsTheVideo_ratherThanWaitingForever() {
        val source = ArraySource(fixture()).apply { failing.set(true) }
        val session = assertNotNull(MacVideoPlayer.openStream(source, "clip.mp4"))
        try {
            session.play()
            assertEquals(null, session.awaitFrame())
            assertTrue(session.hasFailed, "the item reports the failure")
        } finally {
            session.close()
        }
    }

    @Test
    fun theContentType_comesFromTheExtension_andAnUnknownOneIsAMovie() {
        assumeTrue("needs macOS", MacVideoPlayer.isAvailable)
        assertEquals("public.mpeg-4", MacVideoStreamLoader.contentTypeOf("a.b.MP4"))
        assertEquals("com.apple.quicktime-movie", MacVideoStreamLoader.contentTypeOf("clip.mov"))
        assertEquals("public.movie", MacVideoStreamLoader.contentTypeOf("clip.zzzunknown"))
        assertEquals("public.movie", MacVideoStreamLoader.contentTypeOf("no extension"))
    }

    /**
     * Not part of the suite: point `TENSHU_BIG_VIDEO` at a large video to see how much of it
     * AVFoundation asks for while playing and after a seek.
     */
    @Test
    fun aLargeVideo_isReadInPieces_notWhole() {
        val path = System.getenv("TENSHU_BIG_VIDEO")
        assumeTrue("set TENSHU_BIG_VIDEO to a large video", path != null && MacVideoPlayer.isAvailable)
        val file = RandomAccessFile(path, "r")
        val served = AtomicLong()
        val reads = AtomicLong()
        val source = object : MacVideoByteSource {
            override val totalSize = file.length()
            override fun read(offset: Long, length: Int): ByteArray? = synchronized(file) {
                file.seek(offset)
                val buffer = ByteArray(minOf(length.toLong(), totalSize - offset).coerceAtLeast(0).toInt())
                file.readFully(buffer)
                served.addAndGet(buffer.size.toLong()); reads.incrementAndGet()
                buffer
            }
        }
        fun rss() = ProcessHandle.current().pid().let { pid ->
            ProcessBuilder("ps", "-o", "rss=", "-p", "$pid").start().inputStream.bufferedReader().readText().trim().toLong() / 1024
        }
        val started = System.nanoTime()
        val session = assertNotNull(MacVideoPlayer.openStream(source, "big.mp4"))
        println("BIG opened in ${(System.nanoTime() - started) / 1_000_000} ms, served=${served.get() shr 20} MiB of ${source.totalSize shr 20}, reads=${reads.get()}")
        try {
            session.play()
            assertNotNull(session.awaitFrame())
            println("BIG first frame after ${(System.nanoTime() - started) / 1_000_000} ms, served=${served.get() shr 20} MiB, rss=${rss()} MiB")
            repeat(15) {
                // wall-clock: watching what a playing video asks for over time
                Thread.sleep(1000); session.nextFrame()
                println("BIG t+${it + 1}s pos=${session.positionSeconds} served=${served.get() shr 20} MiB rss=${rss()} MiB")
            }
            session.seekTo(45.0)
            val before = served.get()
            repeat(3) {
                // wall-clock: as above, after a seek
                Thread.sleep(1000); session.nextFrame()
                println("BIG seek+${it + 1}s pos=${session.positionSeconds} served since seek=${(served.get() - before) shr 20} MiB rss=${rss()} MiB")
            }
        } finally {
            session.close()
            file.close()
        }
    }
}
