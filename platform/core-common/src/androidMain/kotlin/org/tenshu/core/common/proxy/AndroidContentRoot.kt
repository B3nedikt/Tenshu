package org.tenshu.core.common.proxy

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException

/**
 * The directory Android file content lives in: `<dataDir>/content`, beside `filesDir`.
 *
 * Logical file paths are user-influenced, and Control keeps its own state in `filesDir`, so content
 * rooted at `filesDir` could name that state. A separate root puts everything Control owns, present
 * or future, outside what a logical path can reach, with no list of reserved names to keep up to
 * date. It is also the layout desktop (`<data-dir>/content`) and iOS (a content subdirectory) have.
 *
 * ### The move
 *
 * Content written by an earlier build sits directly in `filesDir`. While the root does not exist,
 * [ready] renames every entry that is not Control's into [MOVING_NAME], then renames that to
 * `content`. Anything the move misses is fetched again like any file that is not downloaded.
 *
 * ⚠⚠ The root is beside `filesDir` and not inside it because no earlier path can already be there,
 * so its existence alone means the move is done. Inside, a user folder called `content` would pass
 * for the finished root and serve its files at the wrong paths.
 *
 * ⚠ It renames rather than deletes because it runs on the main thread at startup: a rename costs
 * one call per top-level entry, while deleting a library costs one per file.
 *
 * ⚠ [isControlState] is the inventory of what earlier builds kept in `filesDir`. It is frozen: once
 * the root exists the move never runs again, so state added later needs no entry.
 */
internal class AndroidContentRoot(
    private val filesDir: () -> File,
    private val dataDir: () -> File,
    private val rename: (from: File, to: File) -> Boolean = { from, to -> from.renameTo(to) },
    private val listEntries: (File) -> Array<String>? = { it.list() },
) {

    @Volatile
    private var prepared: File? = null

    /** Where the root is, whether or not the move has finished. Never touches the disk. */
    fun location(): File = File(dataDir(), CONTENT_DIRECTORY)

    /**
     * The content root, moved into place if this is the first use since the upgrade.
     *
     * @throws IOException if the move cannot finish. The next call resumes it.
     * Callers must not read this as "no such file": bytes that are only mid-move are not absent.
     */
    fun ready(): File {
        prepared?.let { return it }
        return synchronized(this) {
            prepared ?: prepare().also { prepared = it }
        }
    }

    private fun prepare(): File {
        val content = location()
        if (content.isDirectory) return content

        val moving = File(dataDir(), MOVING_NAME)
        if (!moving.isDirectory && !moving.mkdirs()) {
            throw IOException("Could not create the content move directory")
        }
        val base = filesDir()
        // ⚠ A null listing is a failed read, not an empty directory: committing it would leave the
        // whole library behind.
        val entries = listEntries(base) ?: throw IOException("Could not list the files directory")
        for (name in entries) {
            if (isControlState(name)) continue
            if (!rename(File(base, name), File(moving, name))) {
                throw IOException("Could not move an entry into the content directory")
            }
        }
        if (!rename(moving, content)) throw IOException("Could not move content into place")
        return content
    }

    companion object {
        internal const val CONTENT_DIRECTORY = "content"
        internal const val MOVING_NAME = ".content-moving"

        /** The object store and its sidecars, including the trace logs it writes beside itself. */
        private val OBJECT_STORE_FILE =
            Regex("""objects\.db(-wal|-shm|-journal|\.lock|\.log|\.contended-.*\.log)?""")

        private val CONTROL_ENTRIES = setOf(
            // `AndroidPreviewCache`.
            ".previews",
            // androidx.profileinstaller.
            "profileInstalled",
            "profileinstaller_profileWrittenFor_lastUpdateTime.dat",
        )

        internal fun isControlState(name: String): Boolean =
            name in CONTROL_ENTRIES || OBJECT_STORE_FILE.matches(name)

        internal fun of(context: Context): AndroidContentRoot = AndroidContentRoot(
            filesDir = { context.filesDir },
            dataDir = { context.dataDir },
        )
    }
}

/**
 * Moves content into its root at process start, before dependency injection can reach the file
 * store. A failure is logged rather than raised: the app must still start, and the file store
 * resumes the move on first use and reports it there if it still cannot finish.
 */
fun prepareAndroidContentRoot(context: Context) {
    try {
        AndroidContentRoot.of(context).ready()
    } catch (e: IOException) {
        Log.e("AndroidContentRoot", "Could not prepare the content root", e)
    }
}
