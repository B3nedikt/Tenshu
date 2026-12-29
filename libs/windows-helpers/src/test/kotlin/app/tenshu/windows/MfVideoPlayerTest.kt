package app.tenshu.windows

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [MfVideoPlayer] — the real media engine on this host — against [Mp4Fixtures]' H.264 clip: 64 × 40,
 * 2.0 s, a top half that is red for the first second and green for the second, a bottom half that is
 * blue. Skipped where the media engine is absent (off Windows, a Windows N without the Media Feature
 * Pack).
 */
class MfVideoPlayerTest {

    private val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
    private val files = ArrayList<File>()
    private val sessions = ArrayList<MfVideoSession>()

    private fun assumeEngine() = assumeTrue("needs Windows: the Media Foundation media engine", MfVideoPlayer.isAvailable)

    private fun clip(bytes: ByteArray = Mp4Fixtures.H264): File {
        val directory = Files.createTempDirectory("mf-video-player-test").toFile()
        return File(directory, "clip.mp4").apply { writeBytes(bytes) }.also(files::add)
    }

    private fun open(file: File = clip()): MfVideoSession =
        assertNotNull(MfVideoPlayer.open(file.absolutePath), "the engine is available").also(sessions::add)

    @After
    fun tearDown() {
        sessions.forEach { it.close() }
        sessions.forEach { it.awaitClosed(5_000) }
        files.forEach { it.delete(); it.parentFile.delete() }
    }

    private fun <T : Any> waitFor(what: String, timeoutMs: Long = 10_000, probe: () -> T?): T {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            probe()?.let { return it }
            // The media engine plays on the real clock and publishes from its own thread, so this polls; the
            // wall-clock: deadline is a hang guard ten seconds from a 2 s clip, not a bound on the code.
            Thread.sleep(5)
        }
        throw AssertionError("timed out waiting for $what")
    }

    private enum class Colour { RED, GREEN, BLUE }

    private fun MfVideoPlayer.Frame.colourAt(x: Int, y: Int): Colour {
        val at = (y * width + x) * 4
        val b = bgra[at].toInt() and 0xFF
        val g = bgra[at + 1].toInt() and 0xFF
        val r = bgra[at + 2].toInt() and 0xFF
        return when (maxOf(r, g, b)) {
            r -> Colour.RED
            g -> Colour.GREEN
            else -> Colour.BLUE
        }
    }

    private fun MfVideoPlayer.Frame.topAndBottom() = colourAt(width / 2, height / 4) to colourAt(width / 2, height * 3 / 4)

    @Test
    fun theMediaEngineIsThereOnEveryWindowsHostWithMediaFoundation() {
        assumeTrue("needs Windows with Media Foundation", isWindows && MfVideoFrameExtractor.isAvailable())
        assertTrue(MfVideoPlayer.isAvailable)
    }

    @Test
    fun offWindowsThereIsNoPlayer() {
        assumeTrue("off Windows only", !isWindows)
        assertFalse(MfVideoPlayer.isAvailable)
        assertNull(MfVideoPlayer.open("clip.mp4"))
    }

    @Test
    fun theDurationIsKnownOnceTheClipLoads() {
        assumeEngine()
        val session = open()
        val duration = waitFor("a duration") { session.durationSeconds }
        assertEquals(2.0, duration, 0.15)
        assertNull(session.failure)
    }

    @Test
    fun theFirstFrameIsTheClipsFirstPictureUpright() {
        assumeEngine()
        val session = open()
        session.play()
        val frame = waitFor("a frame") { session.nextFrame() }
        assertEquals(Mp4Fixtures.WIDTH, frame.width)
        assertEquals(Mp4Fixtures.HEIGHT, frame.height)
        assertEquals(frame.width * frame.height * 4, frame.bgra.size)
        assertEquals(Colour.RED to Colour.BLUE, frame.topAndBottom())
    }

    /** The pump copies the next picture into a buffer handed back, rather than allocating one per frame. */
    @Test
    fun aHandedBackBufferCarriesTheNextPicture() {
        assumeEngine()
        val session = open()
        session.play()
        val first = waitFor("a frame") { session.nextFrame() }
        val bytes = first.bgra
        session.recycle(first)
        // Every frame is handed back, so the one buffer goes round and round.
        val later = waitFor("a frame from the second second in the same buffer") {
            val frame = session.nextFrame() ?: return@waitFor null
            if (frame.bgra === bytes && (session.positionSeconds ?: 0.0) >= 1.2) {
                frame
            } else {
                session.recycle(frame)
                null
            }
        }
        assertEquals(Colour.GREEN to Colour.BLUE, later.topAndBottom(), "the new picture, not the old one")
    }

    @Test
    fun aSeekLandsInTheSecondSecond() {
        assumeEngine()
        val session = open()
        waitFor("a duration") { session.durationSeconds }
        session.seekTo(1.5)
        session.play()
        // ⚠ Not the first frame once the clock passes 1.0 s: a picture decoded before the seek can still be
        // waiting untaken then, and is red. The first green one is the second second's.
        val (frame, at) = waitFor("a frame from the second second") {
            session.nextFrame()?.takeIf { it.topAndBottom().first == Colour.GREEN }?.let { it to session.positionSeconds }
        }
        assertEquals(Colour.GREEN to Colour.BLUE, frame.topAndBottom())
        // Plain playback from 0 also turns green, at 1.0 s; only the seek puts the first green at 1.5 s.
        assertTrue(assertNotNull(at) >= 1.4, "the first green picture came at $at s, not after the seek to 1.5 s")
    }

    @Test
    fun playbackReachesTheEndAndAPlayAfterItStartsAgain() {
        assumeEngine()
        val session = open()
        session.play()
        waitFor("the end of the stream") { session.isEnded.takeIf { it } }
        assertEquals(2.0, assertNotNull(session.positionSeconds), 0.2)
        assertNull(session.failure)

        session.play()
        waitFor("playback from the start again") { (!session.isEnded && (session.positionSeconds ?: 9.0) < 1.0).takeIf { it } }
    }

    @Test
    fun pauseHoldsThePosition() {
        assumeEngine()
        val session = open()
        session.play()
        waitFor("playback to move") { (session.positionSeconds ?: 0.0).takeIf { it > 0.3 } }
        session.pause()
        waitFor("the pause") { session.isPaused.takeIf { it } }
        val held = assertNotNull(session.positionSeconds)
        // The media clock is the subject: a playing engine moves 0.3 s in this wait, six times the 0.05 s
        // wall-clock: the assertion allows, so the bound is far from the alternative it rules out (still playing).
        Thread.sleep(300)
        assertEquals(held, assertNotNull(session.positionSeconds), 0.05)
    }

    @Test
    fun aPortraitPhoneClipIsDeliveredUpright() {
        assumeEngine()
        // A 90° display matrix, as an iPhone writes for portrait: the stored 64 × 40 shows as 40 × 64.
        val session = open(clip(Mp4Fixtures.withRotation(Mp4Fixtures.H264, 90)))
        session.play()
        val frame = waitFor("a frame") { session.nextFrame() }
        assertEquals(Mp4Fixtures.HEIGHT to Mp4Fixtures.WIDTH, frame.width to frame.height, "turned to portrait")
        // Turned clockwise, the stored top (red) is now on the right and the bottom (blue) on the left.
        assertEquals(Colour.BLUE, frame.colourAt(frame.width / 4, frame.height / 2))
        assertEquals(Colour.RED, frame.colourAt(frame.width * 3 / 4, frame.height / 2))
    }

    @Test
    fun aFileThatIsNotAVideoFailsWithADiagnostic() {
        assumeEngine()
        val session = open(clip(ByteArray(4096) { (it * 31).toByte() }))
        session.play()
        val failure = waitFor("a failure") { session.failure }
        assertTrue(failure.startsWith("MF_MEDIA_ENGINE_ERR"), failure)
        assertNull(session.nextFrame())
    }

    @Test
    fun closeShutsTheEngineDownAndEndsItsThread() {
        assumeEngine()
        val session = open()
        session.play()
        waitFor("a frame") { session.nextFrame() }
        session.close()
        assertTrue(session.awaitClosed(5_000), "the session thread ended")
        assertTrue(session.notifyReleased, "the engine let go of its callback: nothing of it is left")
        assertNull(session.nextFrame())
        // Idempotent, and commands after it are ignored rather than queued to a dead thread.
        session.close()
        session.play()
    }

    /**
     * ⚠⚠ The plaintext's cleanup depends on this. The view models delete the private file in the same
     * call that stops the video, and the player is closed later, when the composable leaves — on its
     * own thread after that. Windows refuses to delete a file opened without `FILE_SHARE_DELETE`, so
     * if the engine ever opened it that way the delete would fail silently and the decrypted video
     * would wait for the hour-old sweep.
     */
    @Test
    fun theFileCanBeDeletedWhileTheEngineStillHasItOpen() {
        assumeEngine()
        val file = clip()
        val session = open(file)
        session.play()
        waitFor("a frame") { session.nextFrame() }
        assertTrue(file.delete(), "deleted while the session is open")
        assertFalse(file.exists())
        session.close()
        assertTrue(session.awaitClosed(5_000))
    }

    /**
     * The engine is given a URL, so every character a URL treats specially has to arrive as part of the
     * name: `#` (a fragment), `%` (an escape), a space, and non-ASCII letters in the name and in the folder
     * above it — a Windows user name is often the latter.
     */
    @Test
    fun aFileWithAnAwkwardNameInANonAsciiFolderPlays() {
        assumeEngine()
        val directory = Files.createTempDirectory("mf-vidéo-Jürgen-日本").toFile()
        val file = File(directory, "Trip #3 ü 100%.mp4").apply { writeBytes(Mp4Fixtures.H264) }.also(files::add)
        val session = open(file)
        session.play()
        val frame = waitFor("a frame") {
            session.failure?.let { throw AssertionError("the engine refused '${file.name}': $it") }
            session.nextFrame()
        }
        assertEquals(Colour.RED to Colour.BLUE, frame.topAndBottom())
    }

    @Test
    fun aBigVideoIsScaledToTheLongEdgeKeepingItsShape() {
        assertEquals(1920 to 1080, MfEngineBindings.fit(3840, 2160, 1920))
        assertEquals(1080 to 1920, MfEngineBindings.fit(2160, 3840, 1920))
        assertEquals(64 to 40, MfEngineBindings.fit(64, 40, 1920))
    }
}
