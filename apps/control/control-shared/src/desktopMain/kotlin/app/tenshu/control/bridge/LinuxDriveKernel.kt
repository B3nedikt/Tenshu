package app.tenshu.control.bridge

import app.tenshu.linux.FuseFileSystem
import app.tenshu.linux.FuseMountOptions
import app.tenshu.linux.FuseMountPointState
import app.tenshu.linux.LinuxFuseMount
import kotlinx.coroutines.delay
import java.nio.file.Files
import java.nio.file.Path

/**
 * The kernel's side of [LinuxDriveMount]: the mount point, the mount, and what the kernel is told afterwards.
 * [Fuse] in the running app. A test passes its own, and then calls the mount's [FuseFileSystem] methods as the
 * kernel would: everything else in [LinuxDriveMount] runs as it does mounted
 * (`docs/proposals/desktop-linux-file-manager.md` §15.3).
 */
internal interface LinuxDriveKernel {

    /**
     * Makes [mountPoint] ready to mount on, and answers null; or answers what stands in the way. A mount of ours left
     * by a Control that died is cleared; anything else there is refused, never mounted over: a stand-in's mount, or
     * files a program wrote there while nothing was mounted (§3.8, §7 (b)).
     */
    fun prepare(mountPoint: Path): FuseMountPointState?

    fun mount(
        mountPoint: Path,
        fileSystem: FuseFileSystem,
        options: FuseMountOptions,
        log: (String) -> Unit,
        onEnded: (closedByUs: Boolean) -> Unit,
    ): Mounted

    /** A mount being served. ⚠ Nothing but [close] is called from inside a [FuseFileSystem] call. */
    interface Mounted : AutoCloseable {
        fun invalidateEntry(parent: Long, name: String)
        fun invalidateInode(inode: Long)
        fun notifyDelete(parent: Long, child: Long, name: String)
        override fun close()
    }

    /** libfuse, through [LinuxFuseMount]. */
    object Fuse : LinuxDriveKernel {
        override fun prepare(mountPoint: Path): FuseMountPointState? {
            val before = LinuxFuseMount.inspect(mountPoint)
            if (before == FuseMountPointState.NOT_A_DIRECTORY) {
                if (Files.exists(mountPoint) || runCatching { Files.createDirectories(mountPoint) }.isFailure) return before
            } else if (!LinuxFuseMount.clearStale(mountPoint)) {
                return LinuxFuseMount.inspect(mountPoint)
            }
            return null
        }

        override fun mount(
            mountPoint: Path,
            fileSystem: FuseFileSystem,
            options: FuseMountOptions,
            log: (String) -> Unit,
            onEnded: (closedByUs: Boolean) -> Unit,
        ): Mounted {
            val mount = LinuxFuseMount.mount(mountPoint, fileSystem, options, log, onEnded)
            return object : Mounted {
                override fun invalidateEntry(parent: Long, name: String) { mount.invalidateEntry(parent, name) }
                override fun invalidateInode(inode: Long) { mount.invalidateInode(inode) }
                override fun notifyDelete(parent: Long, child: Long, name: String) { mount.notifyDelete(parent, child, name) }
                override fun close() = mount.close()
            }
        }
    }
}

/**
 * The waits [LinuxDriveMount]'s write rules are made of (§3.6). [Timed] in the running app; a test decides itself when
 * each is over, so that "inside the hold" and "after it" are states it sets, not races it hopes to win.
 */
internal fun interface LinuxDriveWaits {

    /** Returns once [wait] is over. Cancellable, like [delay]. */
    suspend fun pass(wait: Wait)

    enum class Wait(val millis: Long) {
        /** After the last close, before the upload: a program that opens the file again at once writes into the same one. */
        COMMIT_SETTLE(1_000L),

        /** A failed upload that another try could mend is tried again after this; its bytes stay sealed meanwhile. */
        COMMIT_RETRY(30_000L),

        /** Windows' window (§7.10): deletes wait for the mount to be quiet this long. */
        DELETE_QUIET(3_000L),
    }

    companion object {
        val Timed = LinuxDriveWaits { delay(it.millis) }
    }
}

/**
 * Told of each upload's bytes while they are in the heap: [read] once they are, [released] once they are let go,
 * landed or not. Nothing in the running app; a test counts how many are held at once.
 */
internal interface LinuxDriveUploadWatch {
    suspend fun read(path: String, bytes: Int)
    fun released(path: String)
}
