package app.tenshu.macos

import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * One frame of a video on a Mac, through AVFoundation in the bundled `image-decode-helper`
 * (its `--video-frame` mode): the JVM ships no video decoder.
 *
 * ⚠ The video is named by its **path** and read there by the helper. Nothing of it passes
 * through this process, so its size does not matter, and nothing is copied: only the file the
 * caller already has on disk is read.
 *
 * ⚠ A child process on purpose: a decoder that crashes or hangs on a hostile file takes the
 * helper with it, never the caller, and [TIMEOUT_SECONDS] bounds the wait.
 */
object MacVideoFrame {

    /** A frame decode is well under a second; this bounds a decoder that never answers. */
    private const val TIMEOUT_SECONDS = 20L

    private const val EXIT_UNREADABLE = 2

    sealed interface Result {
        /** The upright frame as a PNG, its longest edge at most what was asked, never upscaled. */
        class Frame(val png: ByteArray) : Result

        /** The file is not a video: no video track, or not a container AVFoundation can parse. */
        data object Unreadable : Result

        /** No frame this time: worth another try. ⚠ A failed decode too, which a sandbox can cause for a sound file. */
        data object NotNow : Result
    }

    /** Whether this machine can take a frame: macOS with the helper present. */
    fun isAvailable(): Boolean = MacImageDecoder.helper != null

    /**
     * The frame of the video at [path] at `min(offsetCapUs, duration / 2)`, scaled down to
     * [maxEdge] on its longest edge.
     *
     * Blocking (spawns a process). An interrupt ends the wait and the helper, and is rethrown.
     */
    @Throws(InterruptedException::class)
    fun extract(path: String, offsetCapUs: Long, maxEdge: Int): Result {
        val bin = MacImageDecoder.helper ?: return Result.NotNow
        val process = try {
            ProcessBuilder(bin.absolutePath, "--video-frame", path, offsetCapUs.toString(), maxEdge.toString())
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        } catch (e: java.io.IOException) {
            return Result.NotNow
        }
        try {
            process.outputStream.close()
            // Read beside the wait: a frame larger than the pipe's buffer would otherwise block the helper.
            // ⚠ On a thread of its own: a shared pool with no thread free would never start the read.
            val output = FutureTask { runCatching { process.inputStream.readBytes() }.getOrNull() }
            Thread(output, "mac-video-frame-read").apply { isDaemon = true }.start()
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) return Result.NotNow
            return when (process.exitValue()) {
                0 -> output.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)?.takeIf { it.isNotEmpty() }?.let(Result::Frame) ?: Result.NotNow
                EXIT_UNREADABLE -> Result.Unreadable
                else -> Result.NotNow
            }
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            return Result.NotNow
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }
}
