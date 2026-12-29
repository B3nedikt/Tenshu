package app.tenshu.photos.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import app.tenshu.photos.model.MotionTurn
import app.tenshu.photos.ui.screens.feed.MotionTrace
import app.tenshu.windows.MfVideoFrameExtractor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The grid's player on Windows (`photos-video-support.md` §17.4): Media Foundation decodes the whole
 * clip once, off the UI thread, and the tile shows the frames by Compose's frame clock.
 *
 * ⚠ Decode-then-play rather than a live source reader or IMFMediaEngine: a `MOTION` clip is ≤ 96 KB,
 * ~36 frames at 256 px (≈ 5 MB of pixels) and silent, so there is no clock to sync and nothing worth
 * streaming — and decoding up front means **no COM object outlives the decode**: playback is bitmaps
 * and a clock, and a tile that leaves the screen has nothing native to tear down. The media engine
 * would add a DXGI/Direct3D presentation path and a callback interface for no gain at this size.
 *
 * ⚠ The decrypted clip stays in memory: the extractor reads it from an in-memory stream, never a
 * file (unlike the macOS branch, which hands AVFoundation a temp file).
 */
internal object WindowsMotionClips {

    /**
     * Windows with FFM — decided without loading Media Foundation, because the shell asks this while
     * composing. A PC whose Media Foundation then fails gets failed turns, which end after a nominal
     * turn (the contract), not a stalled grid.
     */
    val isSupported: Boolean by lazy {
        System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true) &&
            runCatching { Class.forName("java.lang.foreign.Arena") }.isSuccess
    }

    /**
     * One decoded frame, ready to draw, at [timestampUs] from the clip's start. ⚠ Holds native pixels:
     * [close] it once nothing draws it — the player does, at the end of the turn and on disposal.
     */
    class TimedFrame internal constructor(private val skia: Bitmap, val timestampUs: Long) {
        val bitmap: ImageBitmap = skia.asComposeImageBitmap()

        fun close() {
            if (!skia.isClosed) skia.close()
        }
    }

    /**
     * Every frame of [clip], or `null` for anything that is not a clip this PC plays (no codec, not a
     * video, past the extractor's caps, Media Foundation unavailable). ⚠ Blocking: call it off the UI
     * thread, interruptibly — an interrupt stops the decode between two samples.
     */
    fun decode(clip: ByteArray): List<TimedFrame>? = (decodeExplained(clip) as? Decoded.Frames)?.frames

    /** [decode]'s answer with the reason a clip did not play, for the motion log. */
    sealed interface Decoded {
        class Frames(val frames: List<TimedFrame>) : Decoded
        class Refused(val reason: String) : Decoded
    }

    /**
     * ⚠ Blocking and allocating: the player calls it on `Dispatchers.IO`, so running out of memory on
     * an oversized clip lands here, on a worker, as a [Decoded.Refused] — never on the UI thread.
     */
    fun decodeExplained(clip: ByteArray): Decoded {
        val made = ArrayList<TimedFrame>()
        return try {
            when (
                val outcome = MfVideoFrameExtractor.decodeClip(
                    clip, maxFrames = MAX_FRAMES, maxLongEdge = MAX_LONG_EDGE, maxPixels = MAX_PIXELS,
                )
            ) {
                is MfVideoFrameExtractor.Decode.Done -> {
                    val frames = outcome.value
                    if (frames.isEmpty()) {
                        Decoded.Refused("no frames")
                    } else {
                        val start = frames.first().timestampUs
                        for (frame in frames) made += TimedFrame(frame.toSkiaBitmap(), frame.timestampUs - start)
                        Decoded.Frames(made)
                    }
                }
                else -> Decoded.Refused(outcome.toString())
            }
        } catch (e: InterruptedException) {
            made.forEach { it.close() }
            throw e
        } catch (e: Throwable) {
            made.forEach { it.close() }
            // ⚠ Out of memory included: a clip from a peer is untrusted input, and a throw that escaped the
            // player would leave its turn without an `onFinished` — the whole grid stalled on one tile.
            if (e is VirtualMachineError && e !is OutOfMemoryError) throw e
            Decoded.Refused(e.toString())
        }
    }

    /**
     * ⚠⚠ The caps a clip must fit to be played, refused before any frame is copied. A clip is a peer's
     * bytes — untrusted — and a `MOTION` clip is 36 frames at 256 px (§12): these leave room for a
     * somewhat longer or sharper one and none for a real video. At most 4 MP in all is 16 MB of ARGB
     * (and the same again in Skia while it is copied), where the earlier 120 frames, 1024 px and
     * 64 MP allowed about half a gigabyte per turn.
     */
    internal const val MAX_FRAMES = 48
    internal const val MAX_LONG_EDGE = 512
    internal const val MAX_PIXELS: Long = 4L * 1024 * 1024

    /** Opaque ARGB ints as Skia's BGRA bytes: a little-endian `0xAARRGGBB` is B, G, R, A. */
    private fun MfVideoFrameExtractor.Frame.toSkiaBitmap(): Bitmap {
        val bytes = ByteBuffer.allocate(argb.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        bytes.asIntBuffer().put(argb)
        val info = ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
        val bitmap = Bitmap()
        try {
            bitmap.allocPixels(info)
            bitmap.installPixels(info, bytes.array(), width * 4)
            bitmap.setImmutable()
        } catch (e: Throwable) {
            bitmap.close()
            throw e
        }
        return bitmap
    }

    /** How long the last frame stays up: the clip's own frame pitch, or 1/12 s for a one-frame clip. */
    fun endUs(frames: List<TimedFrame>): Long {
        val last = frames.last().timestampUs
        val pitch = if (frames.size >= 2) last - frames[frames.size - 2].timestampUs else 1_000_000L / 12
        return last + pitch.coerceIn(1L, 1_000_000L)
    }
}

/**
 * [MotionTilePlayer] on Windows. ⚠⚠ The contract (§15.4, D20, D23): [onFinished] **exactly once per
 * turn, always** — after the clip played, after a clip that could not be decoded (once a nominal
 * [MOTION_FAILED_TURN_MS] has passed since the turn began), and when the turn reaches
 * [MOTION_TURN_CEILING_MS] whatever the player is doing. A turn disposed by the rotation (a hand-over,
 * the tile scrolling away, the window hidden) is cancelled instead, which interrupts a decode still in
 * flight and reports nothing — the rotation has already moved on.
 */
@Composable
internal fun WindowsMotionTilePlayer(
    turn: MotionTurn,
    onFinished: () -> Unit,
    modifier: Modifier,
) {
    val finished by rememberUpdatedState(onFinished)
    var frame by remember(turn) { mutableStateOf<ImageBitmap?>(null) }
    // ⚠ The turn's native frames. Closed when the turn's composition goes (a new turn, the tile gone) —
    // by then nothing draws them; at the end of the turn every frame but the one still up is closed.
    val held = remember(turn) { HeldFrames() }
    DisposableEffect(held) { onDispose { held.closeAll() } }

    LaunchedEffect(turn) {
        val startedAt = System.nanoTime()
        val name = MotionTrace.name(turn.path)
        var drawn = 0
        MotionTrace.line { "player started: $name turn ${turn.serial}" }
        val played = try { withTimeoutOrNull(MOTION_TURN_CEILING_MS) {
            val decoded = runInterruptible(Dispatchers.IO) { WindowsMotionClips.decodeExplained(turn.clip) }
            val decodeMs = (System.nanoTime() - startedAt) / 1_000_000
            if (decoded !is WindowsMotionClips.Decoded.Frames) {
                MotionTrace.line { "decode failed: $name turn ${turn.serial}: ${(decoded as WindowsMotionClips.Decoded.Refused).reason} ($decodeMs ms)" }
                // Could not play: hold the slot for a nominal turn, then hand over (the contract).
                delay((MOTION_FAILED_TURN_MS - decodeMs).coerceAtLeast(0L))
                return@withTimeoutOrNull
            }
            val frames = decoded.frames
            held.frames = frames
            MotionTrace.line { "decode ok: $name turn ${turn.serial}: ${frames.size} frames in $decodeMs ms" }
            val endUs = WindowsMotionClips.endUs(frames)
            val firstNanos = withFrameNanos { it }
            var shown = -1
            while (true) {
                val elapsedUs = (withFrameNanos { it } - firstNanos) / 1_000
                if (elapsedUs >= endUs) break
                val due = frames.indexOfLast { it.timestampUs <= elapsedUs }.coerceAtLeast(0)
                if (due != shown) {
                    shown = due
                    drawn++
                    frame = frames[due].bitmap
                }
            }
        } } catch (e: CancellationException) {
            // The rotation took the turn away (a hand-over, the tile scrolled off): nothing to report.
            MotionTrace.line { "turn taken away: $name turn ${turn.serial} after $drawn frame(s)" }
            throw e
        }
        MotionTrace.line {
            "frames shown: $name turn ${turn.serial}: $drawn" + if (played == null) " — stopped at the turn ceiling" else ""
        }
        // The turn is over: free every frame but the one on screen, which the tile still draws.
        held.closeAllBut(frame)
        finished()
    }

    frame?.let {
        Image(
            bitmap = it,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = modifier.fillMaxSize().testTag(WINDOWS_MOTION_FRAME_TAG),
        )
    }
}

/**
 * A turn's decoded frames, for closing. ⚠ Touched only on the UI thread: the effect that fills it and
 * the disposal that empties it both run there.
 */
internal class HeldFrames {
    var frames: List<WindowsMotionClips.TimedFrame> = emptyList()

    fun closeAllBut(shown: ImageBitmap?) {
        frames.forEach { if (it.bitmap !== shown) it.close() }
    }

    fun closeAll() {
        frames.forEach { it.close() }
        frames = emptyList()
    }
}

/** Test handle for the frame the Windows player is showing — present once the first frame is up. */
internal const val WINDOWS_MOTION_FRAME_TAG = "windowsMotionFrame"
