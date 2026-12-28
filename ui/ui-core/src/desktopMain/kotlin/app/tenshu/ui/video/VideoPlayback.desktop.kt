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
) {
    val report by rememberUpdatedState(onStateChanged)

    val opening = remember(source) { DesktopSessionSlot() }
    DisposableEffect(opening) {
        when (source) {
            is VideoSource.File -> opening.offer(openDesktopSession(source.path))
            // ⚠ Off the UI thread: opening a stream reads the file's index, each read a round trip
            // to Control (`MacVideoPlayer.openStream`).
            is VideoSource.Stream -> thread(isDaemon = true, name = "tenshu-video-open") {
                opening.offer(runCatching { openDesktopStream(source) }.getOrNull())
            }
        }
        onDispose { opening.dispose() }
    }
    val session = opening.session

    var frame by remember(session) { mutableStateOf<ImageBitmap?>(null) }
    var playing by remember(session) { mutableStateOf(true) }
    var position by remember(session) { mutableStateOf(0.0) }
    var duration by remember(session) { mutableStateOf<Double?>(null) }
    // While the user drags, the slider shows the finger rather than the clock — otherwise each
    // frame's position write fights the drag and the handle jumps back under it.
    var scrubbing by remember(session) { mutableStateOf<Double?>(null) }

    LaunchedEffect(session, opening.settled) {
        if (session == null) {
            // Still opening: the screen keeps its spinner.
            if (opening.settled) report(VideoPlaybackState.Failed("desktop player: the video would not open"))
            return@LaunchedEffect
        }
        session.play()

        // Compose's own frame clock is the pump — see MacVideoPlayer's KDoc for why there is no
        // CADisplayLink. `nextFrame()` returns null whenever the video has nothing new for this
        // instant, which at 60 Hz is most ticks.
        var rendered = false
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
            if (session.isEnded && playing) playing = false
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
    override fun nextFrame(): ImageBitmap? = session.nextFrame()?.let { bgraToImageBitmap(it.width, it.height, it.bgra, it.width * 4) }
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

private fun bgraToImageBitmap(width: Int, height: Int, bgra: ByteArray, bytesPerRow: Int): ImageBitmap {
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
