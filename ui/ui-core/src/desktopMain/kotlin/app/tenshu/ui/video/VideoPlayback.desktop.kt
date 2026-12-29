package app.tenshu.ui.video

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import app.tenshu.macos.ffi.BgraFrame
import app.tenshu.macos.video.MacVideoByteSource
import app.tenshu.macos.video.MacVideoPlayer
import app.tenshu.macos.video.MacVideoSession
import app.tenshu.windows.MfVideoPlayer
import app.tenshu.windows.MfVideoSession
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/**
 * Desktop playback exists on **macOS**, through AVFoundation over the Panama/FFM Objective-C bridge
 * (`MacVideoPlayer`, `drive-content-preview.md` §5.1), and on **Windows**, through Media Foundation's
 * media engine in frame-server mode over FFM (`MfVideoPlayer`, `photos-video-support.md` §18.6).
 * Linux has nothing equivalent and reports `false`.
 *
 * ⚠ On Windows the answer is the media engine's presence, not just the OS: a Windows N edition
 * without the Media Feature Pack has no Media Foundation, and there the screens must offer no player.
 *
 * ⚠⚠ **The players are not unit-testable from this module.** `:ui-core` is on `jvmToolchain(17)`
 * and `java.lang.foreign` arrived in 22, so reaching either bridge in a `desktopTest` throws
 * `NoClassDefFoundError: java/lang/foreign/Arena`; the packaged apps embed a JDK 25 runtime
 * (`FFM_JDK` in each desktop app's build file). The FFM halves are covered in `:macos-helpers`
 * (`CoreMediaTest`) and `:windows-helpers` (`MfVideoPlayerTest`), which run on 25. ⚠ That error is
 * why the answer below is `false` rather than a throw on a JVM without the bridge: a screen asks this
 * while it is being built.
 */
actual fun isVideoPlaybackSupported(): Boolean = desktopVideoBackend() != DesktopVideoBackend.NONE

/** Which in-process player this desktop has. */
internal enum class DesktopVideoBackend { MAC, WINDOWS, NONE }

/**
 * The player to use: AVFoundation where it is reachable, else Media Foundation's media engine, else
 * none. Each probe is fenced on its own, so a JVM without FFM — or a bridge that throws — reads as
 * "absent" rather than as an error while a screen is built.
 */
internal fun desktopVideoBackend(
    mac: () -> Boolean = { MacVideoPlayer.isAvailable },
    windows: () -> Boolean = { MfVideoPlayer.isAvailable },
): DesktopVideoBackend = when {
    runCatching(mac).getOrDefault(false) -> DesktopVideoBackend.MAC
    runCatching(windows).getOrDefault(false) -> DesktopVideoBackend.WINDOWS
    else -> DesktopVideoBackend.NONE
}

@Composable
actual fun VideoPlayer(
    source: VideoSource,
    modifier: Modifier,
    onStateChanged: (VideoPlaybackState) -> Unit,
) = DesktopVideoPlayer(source, modifier, onStateChanged, openFile = ::openDesktopSession, openStream = ::openDesktopStream)

/** [VideoPlayer] with its openers passed in, so a test can open a fake session the way each platform does. */
@Composable
internal fun DesktopVideoPlayer(
    source: VideoSource,
    modifier: Modifier,
    onStateChanged: (VideoPlaybackState) -> Unit,
    openFile: (path: String) -> DesktopVideoSession?,
    openStream: (VideoSource.Stream) -> DesktopVideoSession?,
) {
    val report by rememberUpdatedState(onStateChanged)

    // ⚠⚠ The session is opened in the effect, never in composition: a composition that is abandoned (thrown
    // away before it is applied) runs no effect, so it opens nothing and has nothing to leak. Opened in
    // `remember` instead, an abandoned one would leave a player decoding and making sound.
    val opening = remember(source) { DesktopSessionSlot() }
    DisposableEffect(opening) {
        when (source) {
            is VideoSource.File -> opening.offer(
                runCatching { openFile(source.path) }.onFailure { opening.why = it.toString() }.getOrNull(),
            )
            // ⚠ Off the UI thread: opening a stream reads the file's index, each read a round trip
            // to Control (`MacVideoPlayer.openStream`).
            is VideoSource.Stream -> thread(isDaemon = true, name = "tenshu-video-open") {
                opening.offer(runCatching { openStream(source) }.onFailure { opening.why = it.toString() }.getOrNull())
            }
        }
        onDispose { opening.dispose() }
    }
    // ⚠⚠ Both read here, in one composition, and never inside the effect: a file opens synchronously in the
    // `DisposableEffect` above, which runs before the `LaunchedEffect` below starts. Read live there, `settled`
    // is already true while the captured `session` is still this composition's null, and a video that opened
    // fine is reported as one that would not (`DesktopVideoPlayerTest`).
    val session = opening.session
    val settled = opening.settled

    var frame by remember(session) { mutableStateOf<ImageBitmap?>(null) }
    var playing by remember(session) { mutableStateOf(true) }
    var position by remember(session) { mutableStateOf(0.0) }
    var duration by remember(session) { mutableStateOf<Double?>(null) }
    // While the user drags, the slider shows the finger rather than the clock — otherwise each
    // frame's position write fights the drag and the handle jumps back under it.
    var scrubbing by remember(session) { mutableStateOf<Double?>(null) }

    LaunchedEffect(session, settled) {
        if (session == null) {
            // Still opening: the screen keeps its spinner.
            if (settled) {
                val kind = if (source is VideoSource.File) "file" else "stream"
                report(VideoPlaybackState.Failed("desktop player: the video would not open ($kind, ${opening.why ?: openDiagnostic()})"))
            }
            return@LaunchedEffect
        }
        session.play()

        // Compose's own frame clock is the pump — see MacVideoPlayer's KDoc for why there is no
        // CADisplayLink. `nextFrame()` returns null whenever the video has nothing new for this
        // instant, which at 60 Hz is most ticks.
        var rendered = false
        val endOfStream = EndOfStreamEdge()
        while (true) {
            withFrameNanos { }
            session.failure?.let {
                report(VideoPlaybackState.Failed(it))
                return@LaunchedEffect
            }
            session.nextFrame()?.let { new ->
                frame = new
                if (!rendered) {
                    rendered = true
                    report(VideoPlaybackState.Rendering)
                }
            }
            session.positionSeconds?.let { position = it }
            session.durationSeconds?.let { if (it > 0.0) duration = it }
            // At the end the button offers Play again; a play after the end starts from the top.
            // ⚠ On the edge only: the restart is asynchronous, so the session still reads ended for a few
            // frames after that Play, and a level check would flip the button straight back.
            if (endOfStream.reached(session.isEnded)) playing = false
        }
    }

    Column(modifier) {
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            frame?.let {
                Image(
                    bitmap = it,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        // The transport is ours because the picture is: the platform hands over pixels, not a view,
        // so there are no platform controls to inherit. Audio still comes from the platform player.
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            IconButton(
                onClick = {
                    playing = !playing
                    if (playing) session?.play() else session?.pause()
                },
            ) {
                Icon(
                    imageVector = Icons.Default.PlayArrow,
                    contentDescription = if (playing) "Pause" else "Play",
                )
            }

            Text(formatTime(scrubbing ?: position))

            val total = duration
            Slider(
                value = ((scrubbing ?: position) / (total ?: 1.0)).toFloat().coerceIn(0f, 1f),
                onValueChange = { fraction ->
                    total?.let { scrubbing = fraction * it }
                },
                onValueChangeFinished = {
                    scrubbing?.let { session?.seekTo(it) }
                    scrubbing = null
                },
                enabled = total != null,
                modifier = Modifier.weight(1f),
            )

            Text(total?.let(::formatTime) ?: "--:--")
        }
    }
}

/**
 * What the composable needs of a platform session — the two bridges differ in where their state comes
 * from (AVFoundation is asked on the frame clock; the media engine's own thread publishes it), not in
 * what the screen does with it.
 */
internal interface DesktopVideoSession {
    /** A diagnostic once the platform gave up, else `null`. ⚠ Never rendered. */
    val failure: String?
    val positionSeconds: Double?
    val durationSeconds: Double?
    val isEnded: Boolean
    fun nextFrame(): ImageBitmap?
    fun play()
    fun pause()
    fun seekTo(seconds: Double)
    fun close()
}

/**
 * The session a player is opened into. A stream opens on another thread, so the session can arrive
 * after the screen is gone, and is then closed here instead of leaking a player that still makes sound.
 */
internal class DesktopSessionSlot {
    private class Opened(val session: DesktopVideoSession?)

    /** One state, so a screen never sees a session that is not yet settled. */
    private var opened: Opened? by mutableStateOf(null)
    private var disposed = false

    /** Why the open threw, for the failure's diagnostic; `null` when it returned no session without throwing. */
    @Volatile var why: String? = null

    val session: DesktopVideoSession? get() = opened?.session

    /** Whether the open has finished, with a session or without one. */
    val settled: Boolean get() = opened != null

    @Synchronized
    fun offer(opened: DesktopVideoSession?) {
        if (disposed) {
            opened?.close()
            return
        }
        this.opened = Opened(opened)
    }

    @Synchronized
    fun dispose() {
        if (disposed) return
        disposed = true
        opened?.session?.close()
        opened = opened?.let { Opened(null) }
    }
}

/**
 * The end of the stream as an event: [reached] answers `true` once per false→true change of `isEnded`, so a
 * Play pressed at the end is not undone while the session still reads ended. A session that never ends
 * (the Mac's reads `false` throughout) never fires it.
 */
internal class EndOfStreamEdge {
    private var wasEnded = false

    fun reached(isEnded: Boolean): Boolean {
        val edge = isEnded && !wasEnded
        wasEnded = isEnded
        return edge
    }
}

/**
 * Starts the Windows player probe on a background thread, so the first screen that asks
 * ([isVideoPlaybackSupported], while its view model is built) finds the answer cached instead of loading
 * `mfplat.dll` / `mfmediaengine.dll` on the UI thread. Call once at startup.
 *
 * ⚠ Windows only: elsewhere it does nothing, so a Mac starts exactly as it did without it — its probe
 * caches nothing to warm, and loads AVFoundation where it always has.
 */
fun warmVideoPlaybackProbe() {
    if (!System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) return
    Thread({ runCatching { isVideoPlaybackSupported() } }, "video-playback-probe").apply { isDaemon = true }.start()
}

/**
 * A session over an open stream: macOS only, where AVFoundation asks for byte ranges and each is a
 * ranged read of [VideoSource.Stream.handle]. Nothing is written to disk.
 *
 * ⚠ The handle stays the view model's, as on Android: closing the session does not close it.
 * ⚠ `runBlocking` because AVFoundation's loader is answered from plain threads the bridge owns.
 */
private fun openDesktopStream(source: VideoSource.Stream): DesktopVideoSession? {
    if (!isStreamingPreviewSupported()) return null
    val handle = source.handle
    val bytes = object : MacVideoByteSource {
        override val totalSize: Long get() = handle.totalSize
        override fun read(offset: Long, length: Int): ByteArray? = runBlocking { handle.readRange(offset, length) }
    }
    return MacVideoPlayer.openStream(bytes, source.fileName)?.let(::MacDesktopSession)
}

/** What decided a refused open, for the failure's diagnostic (never shown to the user). */
private fun openDiagnostic(): String =
    "backend=${desktopVideoBackend()}, mf=${runCatching { MfVideoPlayer.isAvailable }.getOrElse { it.toString() }}"

private fun openDesktopSession(path: String): DesktopVideoSession? = when (desktopVideoBackend()) {
    DesktopVideoBackend.MAC -> MacVideoPlayer.open(path)?.let(::MacDesktopSession)
    DesktopVideoBackend.WINDOWS -> MfVideoPlayer.open(path)?.let(::WindowsDesktopSession)
    DesktopVideoBackend.NONE -> null
}

private class MacDesktopSession(private val session: MacVideoSession) : DesktopVideoSession {
    override val failure: String? get() = if (session.hasFailed) "AVPlayerItemStatusFailed" else null
    override val positionSeconds: Double? get() = session.positionSeconds
    override val durationSeconds: Double? get() = session.durationSeconds
    override val isEnded: Boolean get() = false
    override fun nextFrame(): ImageBitmap? = session.nextFrame()?.toImageBitmap()
    override fun play() = session.play()
    override fun pause() = session.pause()
    override fun seekTo(seconds: Double) = session.seekTo(seconds)
    override fun close() = session.close()
}

/**
 * ⚠ [close] returns at once: the media engine is shut down and released on the session's own thread,
 * which ends after it (`MfVideoSession.close`) — disposal on the UI thread never waits for COM.
 */
private class WindowsDesktopSession(private val session: MfVideoSession) : DesktopVideoSession {
    override val failure: String? get() = session.failure
    override val positionSeconds: Double? get() = session.positionSeconds
    override val durationSeconds: Double? get() = session.durationSeconds
    override val isEnded: Boolean get() = session.isEnded
    /**
     * ⚠ The bytes go back to the session once Skia has its own copy ([bgraToImageBitmap] copies into a
     * native allocation), so the pump fills the same buffer next time rather than a new 8 MB one per 1080p
     * frame. `DesktopVideoAdapterTest.theBitmapIsACopy_soTheBufferCanBeReused` pins that copy.
     */
    override fun nextFrame(): ImageBitmap? = session.nextFrame()?.let { frame ->
        bgraToImageBitmap(frame.width, frame.height, frame.bgra, frame.width * 4).also { session.recycle(frame) }
    }
    override fun play() = session.play()
    override fun pause() = session.pause()
    override fun seekTo(seconds: Double) = session.seekTo(seconds)
    override fun close() = session.close()
}

/**
 * BGRA bytes → a Compose bitmap.
 *
 * ⚠ [BgraFrame.bytesPerRow] rather than `width * 4`: CoreVideo pads rows for alignment, so a
 * frame whose width is not a multiple of the alignment skews diagonally when read at the
 * narrower stride.
 */
private fun BgraFrame.toImageBitmap(): ImageBitmap = bgraToImageBitmap(width, height, bgra, bytesPerRow)

internal fun bgraToImageBitmap(width: Int, height: Int, bgra: ByteArray, bytesPerRow: Int): ImageBitmap {
    val info = ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
    val bitmap = Bitmap()
    bitmap.allocPixels(info)
    bitmap.installPixels(info, bgra, bytesPerRow)
    // Frames are handed straight to Compose and never written again; marking the bitmap
    // immutable lets Skia hand out the pixels without a defensive copy per frame.
    bitmap.setImmutable()
    return bitmap.asComposeImageBitmap()
}

private fun formatTime(seconds: Double): String {
    val total = seconds.roundToInt().coerceAtLeast(0)
    val minutes = total / 60
    val remainder = total % 60
    return "$minutes:${remainder.toString().padStart(2, '0')}"
}
