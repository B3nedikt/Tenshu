package app.tenshu.photos.ui.screens.viewer

import kotlinx.coroutines.Dispatchers
import org.tenshu.sync.StreamingContentHandle
import kotlin.coroutines.CoroutineContext

/** A private file being written for the player. [close] is idempotent; `false` means the bytes may not be there. */
interface ViewerVideoFile {
    val path: String
    fun write(bytes: ByteArray): Boolean
    fun close(): Boolean
}

/**
 * Where a video's decrypted bytes wait while a player that needs a real file plays them. App-private
 * and transient (threat model A5): the view model deletes the file when the video stops.
 */
interface ViewerVideoFiles {
    /** A new private file named after [fileName], or `null` if none can be made. */
    fun create(fileName: String): ViewerVideoFile?

    /** Remove a file [create] made. Best-effort, never throws. */
    fun delete(path: String)
}

/**
 * What this platform's player can do, decided by the shell (`photos-video-support.md` §18).
 *
 * ⚠ The default plays nothing, so a view model built without a shell (a test, the iOS surface, whose
 * viewer is SwiftUI) offers no play button.
 *
 * @property plays whether the platform has a player at all.
 * @property streams whether that player reads the open stream itself. Where it does not, the video
 *   is copied to a file from [files] first.
 * @property ioContext where the copy's file writes run.
 */
class ViewerVideoSupport(
    val plays: () -> Boolean = { false },
    val streams: Boolean = false,
    val files: ViewerVideoFiles? = null,
    val ioContext: CoroutineContext = Dispatchers.Default,
) {
    /** A player that neither streams nor has a file to play from can play nothing. */
    val canPlay: Boolean get() = plays() && (streams || files != null)
}

enum class ViewerVideoPhase { LOADING, READY, FAILED }

/**
 * The video the viewer is playing, or getting ready to play.
 *
 * ⚠ [path] names the photograph it belongs to. The pager composes a neighbour on each side, so a
 * page draws this only when the path is its own.
 *
 * @property stream set once [phase] is [ViewerVideoPhase.READY] on a platform whose player streams.
 * @property localPath set once it is READY on a platform whose player needs a file.
 * @property totalBytes the file's size while it is copied to [localPath]; `null` before it is known.
 */
data class ViewerVideo(
    val path: String,
    val phase: ViewerVideoPhase,
    val stream: StreamingContentHandle? = null,
    val localPath: String? = null,
    val bytesRead: Long = 0L,
    val totalBytes: Long? = null,
)

/** One range read while copying: small enough for the op to return its bytes inline. */
internal const val VIEWER_VIDEO_READ_BYTES = 256 * 1024

/**
 * Copy the whole stream to [file] in bounded reads. `false` unless exactly
 * [StreamingContentHandle.totalSize] bytes arrived and were written, so a short or failed stream
 * never passes as a playable file.
 */
internal suspend fun StreamingContentHandle.copyTo(file: ViewerVideoFile, onProgress: (bytesRead: Long) -> Unit): Boolean {
    var offset = 0L
    while (offset < totalSize) {
        val wanted = minOf(VIEWER_VIDEO_READ_BYTES.toLong(), totalSize - offset).toInt()
        val bytes = readRange(offset, wanted) ?: return false
        if (bytes.isEmpty() || bytes.size > wanted || !file.write(bytes)) return false
        offset += bytes.size
        onProgress(offset)
    }
    return true
}
