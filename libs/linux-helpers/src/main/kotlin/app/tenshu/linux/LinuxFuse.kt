package app.tenshu.linux

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** One entry of a FUSE file system, as the kernel is told about it. [inode] 1 is the root. */
data class FuseAttributes(
    val inode: Long,
    val isDirectory: Boolean,
    val size: Long,
    val modifiedAtMillis: Long,
)

/**
 * The process behind a request, as the kernel reports it (`fuse_req_ctx`).
 *
 * ⚠⚠ [pid] is the calling **thread's** id, not its process's: for a multi-threaded program (a JVM, any
 * GUI program) it names a thread, and `/proc/<pid>/status`'s `Tgid` is the process. [processId] reads
 * that, or answers `null` when the thread has gone.
 */
data class FuseCaller(val pid: Int, val uid: Int, val gid: Int) {
    fun processId(): Int? = runCatching {
        java.io.File("/proc/$pid/status").readLines().first { it.startsWith("Tgid:") }.substringAfter(':').trim().toInt()
    }.getOrNull()
}

/** The errno values this binding answers with; the same numbers on every Linux architecture it supports. */
object FuseErrno {
    const val EPERM = 1
    const val ENOENT = 2
    const val EIO = 5
    const val EACCES = 13
    const val ENOTDIR = 20
    const val EISDIR = 21
    const val EROFS = 30
    const val EEXIST = 17
    const val EXDEV = 18
    const val EINVAL = 22
    const val EFBIG = 27
    const val ENOSPC = 28
    const val ENOTEMPTY = 39
}

/**
 * What `df` and a file manager's free-space line show for the mount (`statfs`). A read-only mount has
 * nothing free: [freeBytes] 0 is the truth, not an error.
 */
data class FuseStatfs(val totalBytes: Long, val freeBytes: Long, val files: Long)

/** Thrown by a [FuseFileSystem] to answer a request with [errno]. Anything else thrown answers `EIO`. */
class FuseException(val errno: Int, message: String) : Exception(message)

/**
 * A read waiting for its bytes. Answer it exactly once, from any thread: [reply] or [fail]. The kernel and
 * the calling program wait until then, so a read must not be left unanswered.
 *
 * Constructed by the session for each kernel read. The constructor is public so that a [FuseFileSystem] can be
 * driven with no mount (its tests live in the module that implements it): [answer] gets the bytes, or null and the errno.
 */
class FuseRead(
    val inode: Long,
    val handle: Long,
    val offset: Long,
    val size: Int,
    val caller: FuseCaller,
    private val answer: (ByteArray?, Int) -> Unit,
) {
    private val answered = AtomicBoolean(false)

    /** [bytes] may be shorter than [size] only at the end of the file; empty means end of file. */
    fun reply(bytes: ByteArray) {
        if (answered.compareAndSet(false, true)) answer(bytes, 0)
    }

    fun fail(errno: Int) {
        if (answered.compareAndSet(false, true)) answer(null, errno)
    }
}

/**
 * What a read-only FUSE mount serves (`docs/proposals/desktop-linux-file-manager.md`, F0).
 *
 * ⚠⚠ Every call but [read] runs on the session's one loop thread and blocks every other request of every
 * program while it runs: answer from memory, never from the network. [read] is the exception: it may hand
 * the request to another thread and answer later.
 */
interface FuseFileSystem {
    fun lookup(parent: Long, name: String): FuseAttributes
    fun attributes(inode: Long): FuseAttributes
    fun list(directory: Long): List<Pair<String, FuseAttributes>>

    /** Opens [inode] for reading; the answer is the handle later [read]s and [release] carry. */
    fun open(inode: Long, caller: FuseCaller): Long
    fun read(request: FuseRead)
    fun release(inode: Long, handle: Long) {}

    /** The mount's size, from memory like every call but [read]. */
    fun statfs(): FuseStatfs = FuseStatfs(0, 0, 0)

    /**
     * A program opened [directory] to list it. A non-null answer holds that open until it completes, off the loop
     * thread, for at most [LinuxFuseMount.LISTING_WAIT_MILLIS]; the listing itself is the one [list] gave when the
     * open arrived. On the loop thread, like every call but [read]: start the work and return at once.
     */
    fun listingOpened(directory: Long, caller: FuseCaller): CompletionStage<*>? = null

    // --- changes: only asked of a mount whose options are not read-only ---------------------------------------
    // Each answers through its [FuseReply], now or later from another thread; on the loop thread it must return at
    // once. A [FuseException] thrown before answering is the answer. Unanswered, the program waits.

    /** Opens [inode] for writing, emptied first when [truncate]; the handle later [write]s and [release] carry. */
    fun openForWrite(inode: Long, caller: FuseCaller, truncate: Boolean): Long = throw FuseException(FuseErrno.EROFS, "read-only")

    /** A new empty file [name] in [parent], opened for writing: [FuseReply.created]. */
    fun create(parent: Long, name: String, caller: FuseCaller, reply: FuseReply) = reply.fail(FuseErrno.EROFS)

    /** [FuseReply.entry] of the new folder. */
    fun mkdir(parent: Long, name: String, caller: FuseCaller, reply: FuseReply) = reply.fail(FuseErrno.EROFS)

    fun unlink(parent: Long, name: String, caller: FuseCaller, reply: FuseReply) = reply.fail(FuseErrno.EROFS)

    fun rmdir(parent: Long, name: String, caller: FuseCaller, reply: FuseReply) = reply.fail(FuseErrno.EROFS)

    /** Moves [name] to [newName] in [newParent], replacing what is there unless [noReplace]. */
    fun rename(parent: Long, name: String, newParent: Long, newName: String, noReplace: Boolean, caller: FuseCaller, reply: FuseReply) =
        reply.fail(FuseErrno.EROFS)

    /** [bytes] at [offset] of the file open as [handle]: [FuseReply.written] with how many. */
    fun write(inode: Long, handle: Long, offset: Long, bytes: ByteArray, caller: FuseCaller, reply: FuseReply) = reply.fail(FuseErrno.EROFS)

    /**
     * A new [size] (truncate) and/or modification time; [handle] when the program named an open file. Answers
     * [FuseReply.attributes]. Mode and owner changes arrive as neither and are accepted without effect.
     */
    fun setAttributes(inode: Long, handle: Long?, size: Long?, modifiedAtMillis: Long?, caller: FuseCaller, reply: FuseReply) =
        reply.attributes(attributes(inode))

    /** A `close` of one descriptor of [handle] (there may be others); [release] comes after the last. */
    fun flush(inode: Long, handle: Long, reply: FuseReply) = reply.ok()

    fun fsync(inode: Long, handle: Long, reply: FuseReply) = reply.ok()
}

/** What stands at a mount point before mounting ([LinuxFuseMount.inspect]). */
enum class FuseMountPointState { FREE, NOT_EMPTY, OURS_STALE, OURS_LIVE, OTHER_MOUNT, NOT_A_DIRECTORY }

/** How a mount is made. */
data class FuseMountOptions(
    /** Shown as the source in `/proc/mounts` and by `df`. */
    val fsName: String = "tenshu",
    /** The type is `fuse.<subtype>`. */
    val subtype: String = "tenshu-drive",
    /**
     * Ask `fusermount3` to unmount when this process dies. ⚠ Measured not to work with libfuse 3.14 (F0, §9):
     * after SIGKILL the helper exits and the dead mount stays, so [LinuxFuseMount.clearStale] at the next start
     * is what clears it.
     */
    val autoUnmount: Boolean = false,
    /** How long the kernel may keep an answer to lookup or getattr before asking again. */
    val cacheSeconds: Double = 1.0,
    /**
     * Mounted `ro`, files `0444` and folders `0555`, and every change refused by the kernel before it is asked.
     * Off, files are `0644`, folders `0755`, and the [FuseFileSystem] change calls are made.
     */
    val readOnly: Boolean = true,
)

/**
 * The answer to one request that changes the mount: exactly one of these, once, from any thread. A second is
 * ignored, as is one that comes after the mount ended (the kernel has failed the request by then).
 *
 * Constructed by the session for each kernel request; public, like [FuseRead]'s constructor and for the same reason:
 * [send] gets the one [FuseAnswer].
 */
class FuseReply(private val send: (FuseAnswer) -> Unit) {
    private val answered = AtomicBoolean(false)

    fun ok() = answer(FuseAnswer.Ok)
    fun entry(attributes: FuseAttributes) = answer(FuseAnswer.Entry(attributes))
    fun attributes(attributes: FuseAttributes) = answer(FuseAnswer.Attr(attributes))
    fun written(count: Int) = answer(FuseAnswer.Written(count))
    fun created(attributes: FuseAttributes, handle: Long) = answer(FuseAnswer.Created(attributes, handle))
    fun fail(errno: Int) = answer(FuseAnswer.Error(errno))

    private fun answer(a: FuseAnswer) {
        if (answered.compareAndSet(false, true)) send(a)
    }
}

/** What a [FuseReply] was answered with. */
sealed interface FuseAnswer {
    data object Ok : FuseAnswer
    data class Entry(val attributes: FuseAttributes) : FuseAnswer
    data class Attr(val attributes: FuseAttributes) : FuseAnswer
    data class Written(val count: Int) : FuseAnswer
    data class Created(val attributes: FuseAttributes, val handle: Long) : FuseAnswer
    data class Error(val errno: Int) : FuseAnswer
}

/**
 * A FUSE mount served by this process: libfuse3's low-level API over FFM.
 *
 * Read-only by construction (the mount is `ro`, no write operation is answered), so it serves nothing but
 * reads. Use [mount]; [close] unmounts.
 */
class LinuxFuseMount private constructor(private val session: Any, val mountPoint: Path) : AutoCloseable {

    /** Tell the kernel the name [name] in [parent] may have changed. Never from inside a [FuseFileSystem] call. */
    fun invalidateEntry(parent: Long, name: String): Int = (session as Session).invalidateEntry(parent, name)

    /** Tell the kernel [inode]'s attributes and cached content are stale. Never from inside a call. */
    fun invalidateInode(inode: Long): Int = (session as Session).invalidateInode(inode)

    /** Tell the kernel the name [name] in [parent], naming [child], is gone. Never from inside a call. */
    fun notifyDelete(parent: Long, child: Long, name: String): Int = (session as Session).notifyDelete(parent, child, name)

    /** Whether the kernel side is still there (it is gone after an external unmount or an eject). */
    val isMounted: Boolean get() = (session as Session).running

    override fun close() = (session as Session).close()

    companion object {
        /**
         * The longest a directory open waits on [FuseFileSystem.listingOpened]: a file manager's window stays empty
         * while it waits, so past this it gets its listing whatever the work has not finished.
         */
        const val LISTING_WAIT_MILLIS = 5_000L

        private val isLinux = System.getProperty("os.name").orEmpty().startsWith("Linux", ignoreCase = true)
        private val natives: FuseNatives? by lazy { if (!isLinux) null else runCatching { FuseNatives.load() }.getOrNull() }

        /**
         * [mountPoint] as `/proc/self/mounts` spells it: absolute, normalised, with space, tab, newline and
         * backslash octal-escaped. ⚠ Not `toRealPath`, which fails on the very dead mount it would be used to find.
         */
        internal fun mountTableName(mountPoint: Path): String = mountPoint.toAbsolutePath().normalize().toString()
            .replace("\\", "\\134").replace(" ", "\\040").replace("\t", "\\011").replace("\n", "\\012")

        /** Whether libfuse3 loaded and this architecture's layouts are known. */
        fun isAvailable(): Boolean = natives != null

        /** Why [isAvailable] is false, for a log line. */
        fun unavailableReason(): String? = if (natives != null) null else
            if (!isLinux) "not Linux" else runCatching { FuseNatives.load(); null }.getOrElse { "${it::class.simpleName}: ${it.message}" }

        /**
         * Reads what is at [mountPoint] from the mount table and the directory. A mount of type
         * `fuse.<subtype>` is ours; one that no longer answers is stale (its process died).
         */
        fun inspect(mountPoint: Path, subtype: String = FuseMountOptions().subtype, mounts: Path = Path.of("/proc/self/mounts")): FuseMountPointState {
            val escaped = mountTableName(mountPoint)
            val entry = runCatching { java.nio.file.Files.readAllLines(mounts) }.getOrDefault(emptyList())
                .map { it.split(' ') }.lastOrNull { it.getOrNull(1) == escaped }
            if (entry != null) {
                if (entry.getOrNull(2) != "fuse.$subtype") return FuseMountPointState.OTHER_MOUNT
                // ⚠ A listing, not a stat: the kernel answers a stat of a dead mount's root from its attribute cache
                // for up to its timeout (measured: "live" 0.5 s after SIGKILL), while opening a directory always
                // reaches the server, and fails with ENOTCONN when it has gone.
                val answers = runCatching { java.nio.file.Files.newDirectoryStream(mountPoint).close() }.isSuccess
                return if (answers) FuseMountPointState.OURS_LIVE else FuseMountPointState.OURS_STALE
            }
            if (!java.nio.file.Files.isDirectory(mountPoint)) return FuseMountPointState.NOT_A_DIRECTORY
            val empty = java.nio.file.Files.list(mountPoint).use { !it.findAny().isPresent }
            return if (empty) FuseMountPointState.FREE else FuseMountPointState.NOT_EMPTY
        }

        /**
         * Unmounts a stale mount of ours at [mountPoint] (lazily, `fusermount3 -uz`). Never touches a mount of
         * any other type. Answers whether the mount point is [FuseMountPointState.FREE] afterwards.
         */
        fun clearStale(mountPoint: Path, subtype: String = FuseMountOptions().subtype): Boolean {
            if (inspect(mountPoint, subtype) == FuseMountPointState.OURS_STALE) {
                runCatching { ProcessBuilder("fusermount3", "-uz", mountPoint.toString()).start().waitFor(10, TimeUnit.SECONDS) }
            }
            return inspect(mountPoint, subtype) == FuseMountPointState.FREE
        }

        /**
         * Mounts [fileSystem] at [mountPoint], an existing directory, and starts serving it on its own thread.
         * Throws when libfuse is missing or the mount is refused.
         *
         * [onEnded] runs on the loop thread once the session is over, with whether [close] asked for it: `false`
         * is an unmount from outside, such as the file manager's eject button or `fusermount3 -u`.
         */
        fun mount(
            mountPoint: Path,
            fileSystem: FuseFileSystem,
            options: FuseMountOptions = FuseMountOptions(),
            log: (String) -> Unit = {},
            onEnded: (closedByUs: Boolean) -> Unit = {},
        ): LinuxFuseMount {
            val n = natives ?: throw IllegalStateException("FUSE unavailable: ${unavailableReason()}")
            return LinuxFuseMount(Session(n, mountPoint, fileSystem, options, log, onEnded), mountPoint)
        }
    }
}

/** The C layouts this binding writes, measured with a C probe (`desktop-linux-file-manager.md` §9.1). */
private class Layouts(
    val statSize: Long,
    val stIno: Long,
    val stMode: Long,
    val stNlink: Long,
    val stNlinkIsLong: Boolean,
    val stUid: Long,
    val stGid: Long,
    val stSize: Long,
    val stBlksize: Long,
    val stBlksizeIsLong: Boolean,
    val stBlocks: Long,
    val stAtim: Long,
    val stMtim: Long,
    val stCtim: Long,
) {
    val entrySize get() = 16 + statSize + 16
    val entryAttr = 16L
    val entryAttrTimeout get() = 16 + statSize
    val entryEntryTimeout get() = 16 + statSize + 8

    companion object {
        /** aarch64: measured on Ubuntu 24.04, glibc 2.39, libfuse 3.14. */
        val AARCH64 = Layouts(
            statSize = 128, stIno = 8, stMode = 16, stNlink = 20, stNlinkIsLong = false, stUid = 24, stGid = 28,
            stSize = 48, stBlksize = 56, stBlksizeIsLong = false, stBlocks = 64, stAtim = 72, stMtim = 88, stCtim = 104,
        )

        /** x86-64: glibc's `struct stat` for that ABI. ⚠ Not measured on a machine (no x86-64 VM yet). */
        val X86_64 = Layouts(
            statSize = 144, stIno = 8, stMode = 24, stNlink = 16, stNlinkIsLong = true, stUid = 28, stGid = 32,
            stSize = 48, stBlksize = 56, stBlksizeIsLong = true, stBlocks = 64, stAtim = 72, stMtim = 88, stCtim = 104,
        )

        fun forThisMachine(): Layouts? = when (System.getProperty("os.arch")) {
            "aarch64" -> AARCH64
            "amd64", "x86_64" -> X86_64
            else -> null
        }
    }
}

private object Ops {
    // Slot of each operation in `struct fuse_lowlevel_ops` (libfuse 3.14: 44 pointers, 352 bytes).
    const val LOOKUP = 2
    const val GETATTR = 4
    const val OPEN = 14
    const val READ = 15
    const val RELEASE = 18
    const val OPENDIR = 20
    const val READDIR = 21
    const val RELEASEDIR = 22
    const val STATFS = 24
    const val SETATTR = 5
    const val MKDIR = 8
    const val UNLINK = 9
    const val RMDIR = 10
    const val SYMLINK = 11
    const val RENAME = 12
    const val LINK = 13
    const val WRITE = 16
    const val FLUSH = 17
    const val FSYNC = 19
    const val CREATE = 30
    const val SIZE_BYTES = 352L

    // `struct statvfs`, glibc on both 64-bit targets: eleven 8-byte fields, then spare ints (measured, aarch64).
    const val STATVFS_SIZE = 112L
    const val SV_BSIZE = 0L
    const val SV_FRSIZE = 8L
    const val SV_BLOCKS = 16L
    const val SV_BFREE = 24L
    const val SV_BAVAIL = 32L
    const val SV_FILES = 40L
    const val SV_FFREE = 48L
    const val SV_FAVAIL = 56L
    const val SV_FLAG = 72L
    const val SV_NAMEMAX = 80L
    const val ST_RDONLY = 1L
    const val BLOCK = 4096L

    // `struct fuse_file_info`: `fh` and the byte holding `keep_cache` (measured).
    const val FI_SIZE = 40L
    const val FI_FH = 16L
    const val FI_FLAGS = 0L

    // `struct fuse_ctx`.
    const val CTX_UID = 0L
    const val CTX_GID = 4L
    const val CTX_PID = 8L

    const val ROOT = 1L
    const val S_IFDIR = 0x4000
    const val S_IFREG = 0x8000
    const val O_ACCMODE = 3
    const val O_TRUNC = 0x200
    /** `FUSE_SET_ATTR_*` bits of setattr's `to_set`. */
    const val SET_SIZE = 8
    const val SET_MTIME = 32
    const val SET_MTIME_NOW = 256
    const val RENAME_NOREPLACE = 1
    const val RENAME_EXCHANGE = 2
}

private class FuseNatives(
    val layouts: Layouts,
    val sessionNew: MethodHandle,
    val sessionMount: MethodHandle,
    val sessionLoop: MethodHandle,
    val sessionUnmount: MethodHandle,
    val sessionDestroy: MethodHandle,
    val replyEntry: MethodHandle,
    val replyAttr: MethodHandle,
    val replyErr: MethodHandle,
    val replyOpen: MethodHandle,
    val replyBuf: MethodHandle,
    val replyStatfs: MethodHandle,
    val replyWrite: MethodHandle,
    val replyCreate: MethodHandle,
    val addDirentry: MethodHandle,
    val reqCtx: MethodHandle,
    val notifyInvalEntry: MethodHandle,
    val notifyInvalInode: MethodHandle,
    val notifyDelete: MethodHandle,
) {
    companion object {
        /** libfuse 3.17 moved the soname to `.4`; both are tried. ⚠ Only `.3` is measured. */
        private val SONAMES = listOf("libfuse3.so.3", "libfuse3.so.4")

        fun load(): FuseNatives {
            val layouts = Layouts.forThisMachine() ?: error("no FUSE layouts for ${System.getProperty("os.arch")}")
            val lookup = SONAMES.firstNotNullOfOrNull { name ->
                runCatching { SymbolLookup.libraryLookup(name, Arena.global()) }.getOrNull()
            } ?: error("libfuse3 not found (${SONAMES.joinToString()})")
            val linker = Linker.nativeLinker()
            val a = ValueLayout.ADDRESS
            val i = ValueLayout.JAVA_INT
            val l = ValueLayout.JAVA_LONG
            val d = ValueLayout.JAVA_DOUBLE
            fun h(name: String, fd: FunctionDescriptor): MethodHandle =
                linker.downcallHandle(lookup.find(name).orElseThrow { IllegalStateException("libfuse3 has no $name") }, fd)
            return FuseNatives(
                layouts = layouts,
                sessionNew = h("fuse_session_new", FunctionDescriptor.of(a, a, a, l, a)),
                sessionMount = h("fuse_session_mount", FunctionDescriptor.of(i, a, a)),
                sessionLoop = h("fuse_session_loop", FunctionDescriptor.of(i, a)),
                sessionUnmount = h("fuse_session_unmount", FunctionDescriptor.ofVoid(a)),
                sessionDestroy = h("fuse_session_destroy", FunctionDescriptor.ofVoid(a)),
                replyEntry = h("fuse_reply_entry", FunctionDescriptor.of(i, a, a)),
                replyAttr = h("fuse_reply_attr", FunctionDescriptor.of(i, a, a, d)),
                replyErr = h("fuse_reply_err", FunctionDescriptor.of(i, a, i)),
                replyOpen = h("fuse_reply_open", FunctionDescriptor.of(i, a, a)),
                replyBuf = h("fuse_reply_buf", FunctionDescriptor.of(i, a, a, l)),
                replyStatfs = h("fuse_reply_statfs", FunctionDescriptor.of(i, a, a)),
                replyWrite = h("fuse_reply_write", FunctionDescriptor.of(i, a, l)),
                replyCreate = h("fuse_reply_create", FunctionDescriptor.of(i, a, a, a)),
                addDirentry = h("fuse_add_direntry", FunctionDescriptor.of(l, a, a, l, a, a, l)),
                reqCtx = h("fuse_req_ctx", FunctionDescriptor.of(a, a)),
                notifyInvalEntry = h("fuse_lowlevel_notify_inval_entry", FunctionDescriptor.of(i, a, l, a, l)),
                notifyInvalInode = h("fuse_lowlevel_notify_inval_inode", FunctionDescriptor.of(i, a, l, l, l)),
                notifyDelete = h("fuse_lowlevel_notify_delete", FunctionDescriptor.of(i, a, l, l, a, l)),
            )
        }
    }
}

/**
 * One mounted session. The loop runs `fuse_session_loop` on its own thread; the kernel's requests arrive
 * there as upcalls into the methods below. ⚠⚠ An exception escaping an upcall kills the JVM, so every one
 * catches everything and answers `EIO`.
 */
private class Session(
    private val n: FuseNatives,
    private val mountPoint: Path,
    private val fs: FuseFileSystem,
    private val options: FuseMountOptions,
    private val log: (String) -> Unit,
    private val onEnded: (Boolean) -> Unit,
) {
    private val arena = Arena.ofShared()
    @Volatile private var closeRequested = false
    private val layouts = n.layouts
    private val se: MemorySegment
    private val loop: Thread
    @Volatile var running = true
        private set
    /**
     * ⚠⚠ Guards every use of [se] off the loop thread (read replies, notifications): each runs under the read
     * lock and only while [destroyed] is false, and [finish] frees the session under the write lock. A reply
     * that comes after is dropped; the kernel has already failed that request with the unmount.
     */
    private val sessionLock = ReentrantReadWriteLock()
    private var destroyed = false
    private val closing = AtomicBoolean(false)
    private val nextDirHandle = AtomicLong(1)
    private val dirSnapshots = ConcurrentHashMap<Long, List<Pair<String, FuseAttributes>>>()

    init {
        val opts = buildString {
            if (options.readOnly) append("ro,")
            append("default_permissions,fsname=").append(options.fsName).append(",subtype=").append(options.subtype)
            if (options.autoUnmount) append(",auto_unmount")
        }
        val argv = listOf("tenshu-fuse", "-o", opts)
        val argvSeg = arena.allocate(ValueLayout.ADDRESS, argv.size.toLong() + 1)
        argv.forEachIndexed { idx, s -> argvSeg.setAtIndex(ValueLayout.ADDRESS, idx.toLong(), arena.allocateFrom(s)) }
        val args = arena.allocate(24, 8)
        args.set(ValueLayout.JAVA_INT, 0, argv.size)
        args.set(ValueLayout.ADDRESS, 8, argvSeg)
        args.set(ValueLayout.JAVA_INT, 16, 0)

        val ops = arena.allocate(Ops.SIZE_BYTES, 8)
        val lookup = MethodHandles.lookup()
        val a = ValueLayout.ADDRESS
        val l = ValueLayout.JAVA_LONG
        fun stub(slot: Int, name: String, vararg params: Class<*>) {
            val type = MethodType.methodType(Void.TYPE, params.toList())
            val handle = lookup.findVirtual(Session::class.java, name, type).bindTo(this)
            val descriptor = FunctionDescriptor.ofVoid(
                *params.map {
                    when (it) {
                        Long::class.javaPrimitiveType -> l
                        Int::class.javaPrimitiveType -> ValueLayout.JAVA_INT
                        else -> a
                    }
                }.toTypedArray(),
            )
            ops.set(ValueLayout.ADDRESS, slot * 8L, Linker.nativeLinker().upcallStub(handle, descriptor, arena))
        }
        val seg = MemorySegment::class.java
        val long = Long::class.javaPrimitiveType!!
        stub(Ops.LOOKUP, "onLookup", seg, long, seg)
        stub(Ops.GETATTR, "onGetattr", seg, long, seg)
        stub(Ops.OPEN, "onOpen", seg, long, seg)
        stub(Ops.READ, "onRead", seg, long, long, long, seg)
        stub(Ops.RELEASE, "onRelease", seg, long, seg)
        stub(Ops.OPENDIR, "onOpendir", seg, long, seg)
        stub(Ops.READDIR, "onReaddir", seg, long, long, long, seg)
        stub(Ops.RELEASEDIR, "onReleasedir", seg, long, seg)
        stub(Ops.STATFS, "onStatfs", seg, long)
        if (!options.readOnly) {
            val int = Int::class.javaPrimitiveType!!
            stub(Ops.SETATTR, "onSetattr", seg, long, seg, int, seg)
            stub(Ops.MKDIR, "onMkdir", seg, long, seg, int)
            stub(Ops.UNLINK, "onUnlink", seg, long, seg)
            stub(Ops.RMDIR, "onRmdir", seg, long, seg)
            stub(Ops.SYMLINK, "onSymlink", seg, seg, long, seg)
            stub(Ops.RENAME, "onRename", seg, long, seg, long, seg, int)
            stub(Ops.LINK, "onLink", seg, long, long, seg)
            stub(Ops.WRITE, "onWrite", seg, long, seg, long, long, seg)
            stub(Ops.FLUSH, "onFlush", seg, long, seg)
            stub(Ops.FSYNC, "onFsync", seg, long, int, seg)
            stub(Ops.CREATE, "onCreate", seg, long, seg, int, seg)
        }

        se = n.sessionNew.invoke(args, ops, Ops.SIZE_BYTES, MemorySegment.NULL) as MemorySegment
        if (se == MemorySegment.NULL) {
            arena.close()
            throw IllegalStateException("fuse_session_new refused the options '$opts'")
        }
        val mounted = n.sessionMount.invoke(se, arena.allocateFrom(mountPoint.toString())) as Int
        if (mounted != 0) {
            n.sessionDestroy.invoke(se)
            arena.close()
            throw IllegalStateException("fuse_session_mount('$mountPoint') failed ($mounted)")
        }
        loop = Thread({
            val result = runCatching { n.sessionLoop.invoke(se) as Int }
            running = false
            log("fuse: loop ended ($result)")
            finish()
            runCatching { onEnded(closeRequested) }.onFailure { log("fuse: onEnded failed: $it") }
        }, "fuse-loop").apply { isDaemon = true; start() }
    }

    // --- operations --------------------------------------------------------------------------------------

    @Suppress("unused")
    fun onLookup(req: MemorySegment, parent: Long, name: MemorySegment) = answer(req) {
        val attributes = fs.lookup(parent, name.reinterpret(Long.MAX_VALUE).getString(0))
        Arena.ofConfined().use { local -> n.replyEntry.invoke(req, entryOf(local, attributes)) as Int }
    }

    private fun entryOf(local: Arena, attributes: FuseAttributes): MemorySegment {
        val entry = local.allocate(layouts.entrySize, 8)
        entry.set(ValueLayout.JAVA_LONG, 0, attributes.inode)
        entry.set(ValueLayout.JAVA_LONG, 8, 0)
        writeStat(entry.asSlice(layouts.entryAttr, layouts.statSize), attributes)
        entry.set(ValueLayout.JAVA_DOUBLE, layouts.entryAttrTimeout, options.cacheSeconds)
        entry.set(ValueLayout.JAVA_DOUBLE, layouts.entryEntryTimeout, options.cacheSeconds)
        return entry
    }

    // --- changes -----------------------------------------------------------------------------------------

    /**
     * A [FuseReply] for [req], answered from any thread. ⚠ `fi` is libfuse's, on its stack for this upcall only:
     * a reply that needs it (create) carries a copy, freed with the reply.
     */
    private fun replyFor(req: MemorySegment, fi: MemorySegment?): FuseReply {
        val address = req.address()
        val held = Arena.ofShared()
        val fiCopy = fi?.takeIf { it != MemorySegment.NULL }?.let { held.allocate(Ops.FI_SIZE, 8).copyFrom(it.reinterpret(Ops.FI_SIZE)) }
        return FuseReply { answer ->
            try {
                withSession {
                    val r = MemorySegment.ofAddress(address)
                    when (answer) {
                        is FuseAnswer.Error -> n.replyErr.invoke(r, answer.errno)
                        FuseAnswer.Ok -> n.replyErr.invoke(r, 0)
                        is FuseAnswer.Written -> n.replyWrite.invoke(r, answer.count.toLong())
                        is FuseAnswer.Entry -> Arena.ofConfined().use { local -> n.replyEntry.invoke(r, entryOf(local, answer.attributes)) }
                        is FuseAnswer.Attr -> Arena.ofConfined().use { local ->
                            val stat = local.allocate(layouts.statSize, 8)
                            writeStat(stat, answer.attributes)
                            n.replyAttr.invoke(r, stat, options.cacheSeconds)
                        }
                        is FuseAnswer.Created -> {
                            val info = checkNotNull(fiCopy) { "create without its file info" }
                            info.set(ValueLayout.JAVA_LONG, Ops.FI_FH, answer.handle)
                            Arena.ofConfined().use { local -> n.replyCreate.invoke(r, entryOf(local, answer.attributes), info) }
                        }
                    }
                }
            } catch (t: Throwable) {
                log("fuse: reply failed: $t")
            } finally {
                held.close()
            }
        }
    }

    /** Runs [block] with a reply for [req]; whatever it throws before answering becomes the answer. */
    private inline fun changing(req: MemorySegment, fi: MemorySegment?, op: String, block: (FuseReply) -> Unit) {
        val reply = try {
            replyFor(req, fi)
        } catch (t: Throwable) {
            log("fuse: $op upcall failed: $t")
            runCatching { n.replyErr.invoke(req, FuseErrno.EIO) }
            return
        }
        try {
            block(reply)
        } catch (e: FuseException) {
            reply.fail(e.errno)
        } catch (t: Throwable) {
            log("fuse: $op failed: $t")
            reply.fail(FuseErrno.EIO)
        }
    }

    private fun nameOf(name: MemorySegment) = name.reinterpret(Long.MAX_VALUE).getString(0)

    private fun handleOf(fi: MemorySegment): Long? =
        if (fi == MemorySegment.NULL) null else fi.reinterpret(Ops.FI_SIZE).get(ValueLayout.JAVA_LONG, Ops.FI_FH)

    @Suppress("unused")
    fun onSetattr(req: MemorySegment, inode: Long, attr: MemorySegment, toSet: Int, fi: MemorySegment) = changing(req, null, "setattr") { reply ->
        val stat = attr.reinterpret(layouts.statSize)
        val size = if (toSet and Ops.SET_SIZE != 0) stat.get(ValueLayout.JAVA_LONG, layouts.stSize) else null
        val modified = when {
            toSet and Ops.SET_MTIME_NOW != 0 -> System.currentTimeMillis()
            toSet and Ops.SET_MTIME != 0 ->
                stat.get(ValueLayout.JAVA_LONG, layouts.stMtim) * 1000 + stat.get(ValueLayout.JAVA_LONG, layouts.stMtim + 8) / 1_000_000
            else -> null
        }
        fs.setAttributes(inode, handleOf(fi), size, modified, callerOf(req), reply)
    }

    @Suppress("unused")
    fun onMkdir(req: MemorySegment, parent: Long, name: MemorySegment, mode: Int) = changing(req, null, "mkdir") { reply ->
        fs.mkdir(parent, nameOf(name), callerOf(req), reply)
    }

    @Suppress("unused")
    fun onUnlink(req: MemorySegment, parent: Long, name: MemorySegment) = changing(req, null, "unlink") { reply ->
        fs.unlink(parent, nameOf(name), callerOf(req), reply)
    }

    @Suppress("unused")
    fun onRmdir(req: MemorySegment, parent: Long, name: MemorySegment) = changing(req, null, "rmdir") { reply ->
        fs.rmdir(parent, nameOf(name), callerOf(req), reply)
    }

    /** The realm has no links of either kind. */
    @Suppress("unused")
    fun onSymlink(req: MemorySegment, link: MemorySegment, parent: Long, name: MemorySegment) = answer(req) {
        n.replyErr.invoke(req, FuseErrno.EPERM) as Int
    }

    @Suppress("unused")
    fun onLink(req: MemorySegment, inode: Long, newParent: Long, newName: MemorySegment) = answer(req) {
        n.replyErr.invoke(req, FuseErrno.EPERM) as Int
    }

    @Suppress("unused")
    fun onRename(req: MemorySegment, parent: Long, name: MemorySegment, newParent: Long, newName: MemorySegment, flags: Int) =
        changing(req, null, "rename") { reply ->
            if (flags and Ops.RENAME_EXCHANGE != 0) throw FuseException(FuseErrno.EINVAL, "exchange is not supported")
            fs.rename(parent, nameOf(name), newParent, nameOf(newName), flags and Ops.RENAME_NOREPLACE != 0, callerOf(req), reply)
        }

    @Suppress("unused")
    fun onWrite(req: MemorySegment, inode: Long, buf: MemorySegment, size: Long, offset: Long, fi: MemorySegment) =
        changing(req, null, "write") { reply ->
            // ⚠ The buffer is libfuse's, for this upcall only: copied before anything is handed on.
            val bytes = buf.reinterpret(size).toArray(ValueLayout.JAVA_BYTE)
            fs.write(inode, handleOf(fi) ?: throw FuseException(FuseErrno.EIO, "write without a handle"), offset, bytes, callerOf(req), reply)
        }

    @Suppress("unused")
    fun onFlush(req: MemorySegment, inode: Long, fi: MemorySegment) = changing(req, null, "flush") { reply ->
        fs.flush(inode, handleOf(fi) ?: 0, reply)
    }

    @Suppress("unused")
    fun onFsync(req: MemorySegment, inode: Long, datasync: Int, fi: MemorySegment) = changing(req, null, "fsync") { reply ->
        fs.fsync(inode, handleOf(fi) ?: 0, reply)
    }

    @Suppress("unused")
    fun onCreate(req: MemorySegment, parent: Long, name: MemorySegment, mode: Int, fi: MemorySegment) = changing(req, fi, "create") { reply ->
        fs.create(parent, nameOf(name), callerOf(req), reply)
    }

    @Suppress("unused")
    fun onStatfs(req: MemorySegment, inode: Long) = answer(req) {
        val stats = fs.statfs()
        Arena.ofConfined().use { local ->
            val sv = local.allocate(Ops.STATVFS_SIZE, 8)
            val blocks = (stats.totalBytes + Ops.BLOCK - 1) / Ops.BLOCK
            val free = stats.freeBytes / Ops.BLOCK
            sv.set(ValueLayout.JAVA_LONG, Ops.SV_BSIZE, Ops.BLOCK)
            sv.set(ValueLayout.JAVA_LONG, Ops.SV_FRSIZE, Ops.BLOCK)
            sv.set(ValueLayout.JAVA_LONG, Ops.SV_BLOCKS, blocks)
            sv.set(ValueLayout.JAVA_LONG, Ops.SV_BFREE, free)
            sv.set(ValueLayout.JAVA_LONG, Ops.SV_BAVAIL, free)
            sv.set(ValueLayout.JAVA_LONG, Ops.SV_FILES, stats.files)
            sv.set(ValueLayout.JAVA_LONG, Ops.SV_FFREE, 0L)
            sv.set(ValueLayout.JAVA_LONG, Ops.SV_FAVAIL, 0L)
            sv.set(ValueLayout.JAVA_LONG, Ops.SV_FLAG, if (options.readOnly) Ops.ST_RDONLY else 0L)
            sv.set(ValueLayout.JAVA_LONG, Ops.SV_NAMEMAX, 255L)
            n.replyStatfs.invoke(req, sv) as Int
        }
    }

    @Suppress("unused")
    fun onGetattr(req: MemorySegment, inode: Long, fi: MemorySegment) = answer(req) {
        val attributes = fs.attributes(inode)
        Arena.ofConfined().use { local ->
            val stat = local.allocate(layouts.statSize, 8)
            writeStat(stat, attributes)
            n.replyAttr.invoke(req, stat, options.cacheSeconds) as Int
        }
    }

    @Suppress("unused")
    fun onOpen(req: MemorySegment, inode: Long, fi: MemorySegment) = answer(req) {
        val info = fi.reinterpret(Ops.FI_SIZE)
        val flags = info.get(ValueLayout.JAVA_INT, Ops.FI_FLAGS)
        val handle = if (flags and Ops.O_ACCMODE == 0) fs.open(inode, callerOf(req))
        else if (options.readOnly) throw FuseException(FuseErrno.EROFS, "read-only")
        else fs.openForWrite(inode, callerOf(req), truncate = flags and Ops.O_TRUNC != 0)
        info.set(ValueLayout.JAVA_LONG, Ops.FI_FH, handle)
        n.replyOpen.invoke(req, info) as Int
    }

    @Suppress("unused")
    fun onRead(req: MemorySegment, inode: Long, size: Long, offset: Long, fi: MemorySegment) {
        try {
            val handle = fi.reinterpret(Ops.FI_SIZE).get(ValueLayout.JAVA_LONG, Ops.FI_FH)
            val address = req.address()
            val request = FuseRead(inode, handle, offset, size.toInt().coerceAtLeast(0), callerOf(req)) { bytes, errno ->
                try {
                    withSession {
                        val r = MemorySegment.ofAddress(address)
                        if (bytes == null) n.replyErr.invoke(r, errno) else Arena.ofConfined().use { local ->
                            val buf = if (bytes.isEmpty()) MemorySegment.NULL else local.allocateFrom(ValueLayout.JAVA_BYTE, *bytes)
                            n.replyBuf.invoke(r, buf, bytes.size.toLong())
                        }
                    }
                } catch (t: Throwable) {
                    log("fuse: read reply failed: $t")
                }
            }
            try {
                fs.read(request)
            } catch (e: FuseException) {
                request.fail(e.errno)
            } catch (t: Throwable) {
                log("fuse: read of $inode failed: $t")
                request.fail(FuseErrno.EIO)
            }
        } catch (t: Throwable) {
            log("fuse: read upcall failed: $t")
            runCatching { n.replyErr.invoke(req, FuseErrno.EIO) }
        }
    }

    @Suppress("unused")
    fun onRelease(req: MemorySegment, inode: Long, fi: MemorySegment) = answer(req) {
        runCatching { fs.release(inode, fi.reinterpret(Ops.FI_SIZE).get(ValueLayout.JAVA_LONG, Ops.FI_FH)) }
            .onFailure { log("fuse: release of $inode failed: $it") }
        n.replyErr.invoke(req, 0) as Int
    }

    @Suppress("unused")
    fun onOpendir(req: MemorySegment, inode: Long, fi: MemorySegment) = answer(req) {
        val listing = fs.list(inode)
        val handle = nextDirHandle.getAndIncrement()
        dirSnapshots[handle] = listing
        val info = fi.reinterpret(Ops.FI_SIZE)
        info.set(ValueLayout.JAVA_LONG, Ops.FI_FH, handle)
        val wait = runCatching { fs.listingOpened(inode, callerOf(req)) }
            .onFailure { log("fuse: listingOpened($inode) failed: $it") }.getOrNull()
        if (wait == null) return@answer n.replyOpen.invoke(req, info) as Int
        // ⚠ `fi` is libfuse's, on its stack for this upcall only: the later reply carries a copy.
        val held = Arena.ofShared()
        try {
            val copy = held.allocate(Ops.FI_SIZE, 8).copyFrom(info)
            val address = req.address()
            val limit = CompletableFuture<Any?>().completeOnTimeout(null, LinuxFuseMount.LISTING_WAIT_MILLIS, TimeUnit.MILLISECONDS)
            CompletableFuture.anyOf(wait.toCompletableFuture(), limit).whenComplete { _, _ ->
                try {
                    val sent = withSession { n.replyOpen.invoke(MemorySegment.ofAddress(address), copy) as Int }
                    // The program gave up (a signal), or the session is gone: no releasedir will come for this handle.
                    if (sent != 0) dirSnapshots.remove(handle)
                } catch (t: Throwable) {
                    dirSnapshots.remove(handle)
                    log("fuse: opendir reply failed: $t")
                } finally {
                    held.close()
                }
            }
        } catch (t: Throwable) {
            held.close()
            dirSnapshots.remove(handle)
            throw t
        }
        0
    }

    /**
     * The whole listing is laid out as one buffer of `fuse_dirent`s and the slice the kernel asks for is
     * returned; each entry's offset is where the next one starts. libfuse's own examples do the same.
     */
    @Suppress("unused")
    fun onReaddir(req: MemorySegment, inode: Long, size: Long, offset: Long, fi: MemorySegment) = answer(req) {
        val handle = fi.reinterpret(Ops.FI_SIZE).get(ValueLayout.JAVA_LONG, Ops.FI_FH)
        val listing = dirSnapshots[handle] ?: fs.list(inode)
        val parentAttributes = FuseAttributes(Ops.ROOT, true, 0, 0)
        val entries = listOf("." to fs.attributes(inode), ".." to parentAttributes) + listing
        Arena.ofConfined().use { local ->
            val stat = local.allocate(layouts.statSize, 8)
            val names = entries.map { local.allocateFrom(it.first) }
            val sizes = entries.indices.map { n.addDirentry.invoke(req, MemorySegment.NULL, 0L, names[it], MemorySegment.NULL, 0L) as Long }
            val total = sizes.sum()
            val buf = local.allocate(maxOf(total, 1), 8)
            var at = 0L
            entries.forEachIndexed { idx, (_, attributes) ->
                stat.fill(0)
                writeStat(stat, attributes)
                val next = at + sizes[idx]
                n.addDirentry.invoke(req, buf.asSlice(at), sizes[idx], names[idx], stat, next) as Long
                at = next
            }
            if (offset >= total) n.replyBuf.invoke(req, MemorySegment.NULL, 0L) as Int
            else {
                // Whole entries only: stop before the first that would not fit.
                var end = offset
                var cursor = 0L
                for (s in sizes) {
                    val entryEnd = cursor + s
                    if (cursor >= offset) {
                        if (entryEnd - offset > size) break
                        end = entryEnd
                    }
                    cursor = entryEnd
                }
                n.replyBuf.invoke(req, buf.asSlice(offset), end - offset) as Int
            }
        }
    }

    @Suppress("unused")
    fun onReleasedir(req: MemorySegment, inode: Long, fi: MemorySegment) = answer(req) {
        dirSnapshots.remove(fi.reinterpret(Ops.FI_SIZE).get(ValueLayout.JAVA_LONG, Ops.FI_FH))
        n.replyErr.invoke(req, 0) as Int
    }

    // --- notifications -----------------------------------------------------------------------------------

    fun invalidateEntry(parent: Long, name: String): Int = withSession {
        Arena.ofConfined().use { local ->
            val bytes = name.encodeToByteArray()
            n.notifyInvalEntry.invoke(se, parent, local.allocateFrom(name), bytes.size.toLong()) as Int
        }
    } ?: -1

    fun invalidateInode(inode: Long): Int = withSession { n.notifyInvalInode.invoke(se, inode, 0L, 0L) as Int } ?: -1

    fun notifyDelete(parent: Long, child: Long, name: String): Int = withSession {
        Arena.ofConfined().use { local ->
            val bytes = name.encodeToByteArray()
            n.notifyDelete.invoke(se, parent, child, local.allocateFrom(name), bytes.size.toLong()) as Int
        }
    } ?: -1

    /** Runs [block] while the session is alive and not being freed; null once it is. */
    private inline fun <T> withSession(block: () -> T): T? = sessionLock.read { if (destroyed || !running) null else block() }

    // --- teardown ----------------------------------------------------------------------------------------

    /**
     * Unmounts with `fusermount3 -u` (lazily, `-uz`, if a program still holds a file open there), which ends
     * the loop; the loop thread then frees the session. A read answered after that is dropped ([sessionLock]).
     */
    fun close() {
        closeRequested = true
        if (running) {
            val plain = runCatching { ProcessBuilder("fusermount3", "-u", mountPoint.toString()).start().waitFor(10, TimeUnit.SECONDS) }
            if (!(plain.getOrNull() ?: false) || isStillMounted()) {
                runCatching { ProcessBuilder("fusermount3", "-uz", mountPoint.toString()).start().waitFor(10, TimeUnit.SECONDS) }
            }
        }
        loop.join(10_000)
    }

    private fun isStillMounted(): Boolean = runCatching {
        java.io.File("/proc/self/mounts").readLines().any { it.split(' ').getOrNull(1) == LinuxFuseMount.mountTableName(mountPoint) }
    }.getOrDefault(false)

    private fun finish() {
        if (!closing.compareAndSet(false, true)) return
        sessionLock.write {
            destroyed = true
            runCatching { n.sessionUnmount.invoke(se) }
            runCatching { n.sessionDestroy.invoke(se) }
        }
        // ⚠ The upcall stubs live in this arena: it is closed only after the session that calls them is gone.
        runCatching { arena.close() }
    }

    // --- helpers -----------------------------------------------------------------------------------------

    private inline fun answer(req: MemorySegment, block: () -> Int) {
        try {
            block()
        } catch (e: FuseException) {
            runCatching { n.replyErr.invoke(req, e.errno) }
        } catch (t: Throwable) {
            log("fuse: request failed: $t")
            runCatching { n.replyErr.invoke(req, FuseErrno.EIO) }
        }
    }

    private fun callerOf(req: MemorySegment): FuseCaller {
        val ctx = (n.reqCtx.invoke(req) as MemorySegment).reinterpret(16)
        return FuseCaller(
            pid = ctx.get(ValueLayout.JAVA_INT, Ops.CTX_PID),
            uid = ctx.get(ValueLayout.JAVA_INT, Ops.CTX_UID),
            gid = ctx.get(ValueLayout.JAVA_INT, Ops.CTX_GID),
        )
    }

    private fun writeStat(stat: MemorySegment, attributes: FuseAttributes) {
        val mode = when {
            attributes.isDirectory -> Ops.S_IFDIR or (if (options.readOnly) 0b101_101_101 else 0b111_101_101)
            else -> Ops.S_IFREG or (if (options.readOnly) 0b100_100_100 else 0b110_100_100)
        }
        stat.set(ValueLayout.JAVA_LONG, layouts.stIno, attributes.inode)
        stat.set(ValueLayout.JAVA_INT, layouts.stMode, mode)
        if (layouts.stNlinkIsLong) stat.set(ValueLayout.JAVA_LONG, layouts.stNlink, if (attributes.isDirectory) 2 else 1)
        else stat.set(ValueLayout.JAVA_INT, layouts.stNlink, if (attributes.isDirectory) 2 else 1)
        stat.set(ValueLayout.JAVA_INT, layouts.stUid, OWN_UID)
        stat.set(ValueLayout.JAVA_INT, layouts.stGid, OWN_GID)
        stat.set(ValueLayout.JAVA_LONG, layouts.stSize, if (attributes.isDirectory) 0 else attributes.size)
        if (layouts.stBlksizeIsLong) stat.set(ValueLayout.JAVA_LONG, layouts.stBlksize, 4096) else stat.set(ValueLayout.JAVA_INT, layouts.stBlksize, 4096)
        stat.set(ValueLayout.JAVA_LONG, layouts.stBlocks, (attributes.size + 511) / 512)
        val seconds = Math.floorDiv(attributes.modifiedAtMillis, 1000L)
        val nanos = Math.floorMod(attributes.modifiedAtMillis, 1000L) * 1_000_000L
        for (at in listOf(layouts.stAtim, layouts.stMtim, layouts.stCtim)) {
            stat.set(ValueLayout.JAVA_LONG, at, seconds)
            stat.set(ValueLayout.JAVA_LONG, at + 8, nanos)
        }
    }

    private companion object {
        val OWN_UID: Int = LinuxPeerSocket.ownUid() ?: 0
        val OWN_GID: Int = runCatching {
            java.io.File("/proc/self/status").readLines().first { it.startsWith("Gid:") }.split(Regex("\\s+"))[2].toInt()
        }.getOrDefault(0)
    }
}
