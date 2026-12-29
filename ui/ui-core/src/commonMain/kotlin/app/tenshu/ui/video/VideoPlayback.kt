package app.tenshu.ui.video

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import org.tenshu.sync.StreamingContentHandle

/**
 * Whether this platform can play video in-app (`docs/proposals/drive-content-preview.md` §5).
 * Android plays through the platform `VideoView`, macOS through AVFoundation (§5.1). Windows and
 * Linux have no player and report `false`, and so does iOS, whose apps play video from SwiftUI.
 *
 * ⚠ **A screen decides what to offer from this, before any byte loads.** Drive's
 * `FilePreviewViewModel` (through `FilePreviewSupport.playVideo`) treats a video as a file with no
 * viewer where playback does not exist, and Photos' viewer offers no play button. So [VideoPlayer]
 * has no "unsupported" state to render.
 */
expect fun isVideoPlaybackSupported(): Boolean

/**
 * What the platform player is doing, reported out of [VideoPlayer] so the screen can keep a
 * spinner up until there is something to look at.
 *
 * ⚠⚠ **The gap this closes.** Byte *delivery* being ready is not playback being ready. The
 * view model has an open stream as
 * soon as the streaming session opens — which is fast, it is one op — but the player then
 * has to pull the container header (and, for a moov-at-tail MP4, the file's *tail*) through
 * the proxy fd, each read a round trip to the relay. Handing the viewer a black `VideoView`
 * for those seconds with no spinner is what makes a working player look like a broken one.
 */
sealed interface VideoPlaybackState {

    /** Opening / seeking / re-filling: nothing to see yet, so the screen shows a spinner. */
    data object Buffering : VideoPlaybackState

    /** Frames are on screen. */
    data object Rendering : VideoPlaybackState

    /**
     * The platform player gave up on this file.
     *
     * ⚠⚠ [diagnostic] is **never rendered**. `core-error-copy-catalogue.md` §5.0 — a screen shows a
     * catalogue sentence, never an error's own message (such as `RepositoryError.toString()`). The
     * screen resolves its own catalogue key instead; the field is named so that
     * putting it in a `Text` looks as wrong as it is.
     *
     * @property diagnostic platform failure codes (Android's `what`/`extra`) kept for a bug report.
     */
    data class Failed(val diagnostic: String) : VideoPlaybackState
}

/**
 * What the [VideoPlayer] plays — the two byte-delivery paths from
 * `docs/proposals/drive-streaming-preview.md` (§5 of `drive-content-preview.md`):
 *
 *  - [File] is the **D2a** path: the whole file decrypted to a private temp file the screen's view
 *    model owns; the player seeks against a local path. Used where streaming is unavailable
 *    (API < 26 / Windows) or the stream can't be opened.
 *  - [Stream] is the **D2b** streaming path: an open [StreamingContentHandle] the player reads by
 *    range (Android through a seekable proxy fd, macOS through AVFoundation's resource loader),
 *    decrypting only the chunks each read touches — the whole-file plaintext never lands on disk
 *    (threat-model A5 streaming amendment). Android and macOS.
 */
sealed interface VideoSource {
    /** A seekable local path to the decrypted temp file (D2a). */
    data class File(val path: String) : VideoSource

    /**
     * An open streaming session (D2b). [fileName] carries the extension so the Android consumer
     * can derive a MIME hint for the player; the proxy-side session is released when the screen
     * leaves the back stack, since a rotation rebuilds the player over the same handle.
     */
    data class Stream(val handle: StreamingContentHandle, val fileName: String) : VideoSource
}

/**
 * Plays [source] — a decrypted temp file ([VideoSource.File]) or an on-demand streaming session
 * ([VideoSource.Stream]). Android embeds a `VideoView` + `MediaController`, feeding the streaming
 * session through a `content://` proxy fd; the desktop actual draws the platform player's frames
 * (macOS from either source, Windows from a file) and reports [VideoPlaybackState.Failed] elsewhere (not reached where the caller gates on
 * [isVideoPlaybackSupported]).
 *
 * [onStateChanged] reports [VideoPlaybackState] as the player moves through it. An implementation
 * MUST emit [VideoPlaybackState.Rendering] once there are frames and [VideoPlaybackState.Failed]
 * instead of letting the platform show its own error UI — the screen owns both, so a player that
 * stays silent leaves a spinner up forever.
 */
@Composable
expect fun VideoPlayer(
    source: VideoSource,
    modifier: Modifier,
    onStateChanged: (VideoPlaybackState) -> Unit,
)
