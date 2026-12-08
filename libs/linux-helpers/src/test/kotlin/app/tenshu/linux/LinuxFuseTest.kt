package app.tenshu.linux

import org.junit.Assume.assumeTrue
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.readBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A real mount served by this JVM, read back through the kernel (`desktop-linux-file-manager.md` F0).
 * Skipped off Linux, and where the machine has no FUSE device or `fusermount3`.
 *
 * ⚠ On a Linux machine that has both, availability is asserted **hard**: a binding that failed to load
 * would otherwise skip every test here and read as green.
 */
class LinuxFuseTest {

    private val linux = System.getProperty("os.name").orEmpty().startsWith("Linux", ignoreCase = true)
    private val hasFuse = linux && Files.exists(Path.of("/dev/fuse")) &&
        listOf("/usr/bin/fusermount3", "/bin/fusermount3").any { Files.exists(Path.of(it)) }
    private val mounts = CopyOnWriteArrayList<LinuxFuseMount>()
    private val dirs = CopyOnWriteArrayList<Path>()
    /** What each mount's `onEnded` reported, completed on its loop thread. */
    private val endings = ConcurrentHashMap<Path, java.util.concurrent.CompletableFuture<Boolean>>()

    private fun ending(dir: Path) = endings.computeIfAbsent(dir) { java.util.concurrent.CompletableFuture() }

    @AfterTest
    fun cleanUp() {
        mounts.forEach { runCatching { it.close() } }
        // A killed child's mount, or one a failed test left, is cleared before its directory goes.
        dirs.forEach { runCatching { LinuxFuseMount.clearStale(it); Files.deleteIfExists(it) } }
    }

    /** A tree held in memory: inode 1 the root, files as byte arrays. */
    private open class Tree : FuseFileSystem {
        val nextInode = AtomicLong(2)
        val byInode = ConcurrentHashMap<Long, Pair<FuseAttributes, ByteArray?>>()
        val children = ConcurrentHashMap<Long, MutableMap<String, Long>>()
        val callers = CopyOnWriteArrayList<FuseCaller>()
        val reader = Executors.newSingleThreadExecutor { r -> Thread(r, "tree-reader").apply { isDaemon = true } }

        init {
            byInode[1] = FuseAttributes(1, true, 0, 0) to null
            children[1] = ConcurrentHashMap()
        }

        fun add(parent: Long, name: String, bytes: ByteArray?, modifiedAtMillis: Long = 1_700_000_000_123): Long {
            val inode = nextInode.getAndIncrement()
            byInode[inode] = FuseAttributes(inode, bytes == null, bytes?.size?.toLong() ?: 0, modifiedAtMillis) to bytes
            if (bytes == null) children[inode] = ConcurrentHashMap()
            children.getValue(parent)[name] = inode
            return inode
        }

        override fun lookup(parent: Long, name: String): FuseAttributes {
            val inode = children[parent]?.get(name) ?: throw FuseException(FuseErrno.ENOENT, name)
            return byInode.getValue(inode).first
        }

        override fun attributes(inode: Long) = byInode[inode]?.first ?: throw FuseException(FuseErrno.ENOENT, "$inode")

        override fun list(directory: Long) =
            (children[directory] ?: throw FuseException(FuseErrno.ENOTDIR, "$directory")).map { (name, inode) -> name to byInode.getValue(inode).first }

        override fun open(inode: Long, caller: FuseCaller): Long {
            callers.add(caller)
            if (byInode[inode]?.second == null) throw FuseException(FuseErrno.EISDIR, "$inode")
            return inode * 10
        }

        override fun statfs() = FuseStatfs(totalBytes = byInode.values.sumOf { it.first.size }, freeBytes = 0, files = byInode.size.toLong())

        /** When set, a directory open waits on it; each open is recorded first. */
        @Volatile var holdListings: java.util.concurrent.CompletableFuture<Unit>? = null
        val listingsOpened = java.util.concurrent.LinkedBlockingQueue<Long>()

        override fun listingOpened(directory: Long, caller: FuseCaller): java.util.concurrent.CompletionStage<*>? {
            listingsOpened.add(directory)
            return holdListings
        }

        /** Answered from another thread, as the realm's content stream would be. */
        override fun read(request: FuseRead) {
            reader.execute {
                val bytes = byInode.getValue(request.inode).second!!
                check(request.handle == request.inode * 10)
                val from = request.offset.coerceAtMost(bytes.size.toLong()).toInt()
                val to = (request.offset + request.size).coerceAtMost(bytes.size.toLong()).toInt()
                request.reply(bytes.copyOfRange(from, to))
            }
        }
    }

    private fun mount(tree: Tree, options: FuseMountOptions = FuseMountOptions()): LinuxFuseMount {
        assumeTrue("needs Linux with /dev/fuse and fusermount3", hasFuse)
        assertTrue(LinuxFuseMount.isAvailable(), "FUSE binding did not load: ${LinuxFuseMount.unavailableReason()}")
        val dir = Files.createTempDirectory("tenshu-fuse")
        dirs.add(dir)
        return LinuxFuseMount.mount(dir, tree, options, ::println) { byUs -> ending(dir).complete(byUs) }.also { mounts.add(it) }
    }

    private fun mountTable(): List<String> = Files.readAllLines(Path.of("/proc/self/mounts"))

    @Test
    fun aMountedTreeReadsBackThroughTheKernel() {
        val tree = Tree()
        val big = ByteArray(3 * 1024 * 1024 + 17) { (it * 31 % 251).toByte() }
        tree.add(1, "hello.txt", "hello, realm\n".encodeToByteArray())
        val folder = tree.add(1, "Photos 2026", null)
        tree.add(folder, "big.bin", big)
        val m = mount(tree)
        val root = m.mountPoint

        assertTrue(mountTable().any { it.contains("fuse.tenshu-drive") && it.startsWith("tenshu ") }, "mount table: ${mountTable()}")
        assertEquals(setOf("hello.txt", "Photos 2026"), Files.list(root).use { s -> s.map { it.fileName.toString() }.toList().toSet() })
        assertContentEquals("hello, realm\n".encodeToByteArray(), root.resolve("hello.txt").readBytes())
        assertEquals(13L, Files.size(root.resolve("hello.txt")))
        assertEquals(1_700_000_000_123L, Files.getLastModifiedTime(root.resolve("hello.txt")).toMillis())
        assertTrue(Files.isDirectory(root.resolve("Photos 2026")))

        // Whole, and a range from the middle: the kernel asks in pieces, the answers come from another thread.
        assertContentEquals(big, root.resolve("Photos 2026/big.bin").readBytes())
        FileChannel.open(root.resolve("Photos 2026/big.bin")).use { ch ->
            val buf = ByteBuffer.allocate(1000)
            ch.position(2_000_001)
            while (buf.hasRemaining() && ch.read(buf) > 0) Unit
            assertContentEquals(big.copyOfRange(2_000_001, 2_001_001), buf.array())
        }

        assertFailsWith<NoSuchFileException> { Files.size(root.resolve("missing")) }
        assertFailsWith<FileSystemException> { Files.newOutputStream(root.resolve("hello.txt"), StandardOpenOption.WRITE).close() }
        assertFailsWith<FileSystemException> { Files.createFile(root.resolve("new.txt")) }
    }

    @Test
    fun theCallerIsAThreadAndItsProcessIsThisOne() {
        val tree = Tree()
        tree.add(1, "a", byteArrayOf(1))
        val m = mount(tree)
        m.mountPoint.resolve("a").readBytes()
        val caller = tree.callers.single()
        val own = ProcessHandle.current().pid().toInt()
        assertEquals(own, caller.processId())
        assertEquals(LinuxPeerSocket.ownUid(), caller.uid)
        // The kernel names the reading thread; on this JVM that is not the process's main thread.
        println("fuse caller pid=${caller.pid} process=${caller.processId()} own=$own")
    }

    @Test
    fun anInvalidatedEntryIsAskedForAgainDespiteALongCache() {
        val tree = Tree()
        tree.add(1, "a", byteArrayOf(1))
        val m = mount(tree, FuseMountOptions(cacheSeconds = 3600.0))
        val root = m.mountPoint
        assertFalse(Files.exists(root.resolve("later.txt")))
        tree.add(1, "later.txt", byteArrayOf(2, 3))
        // A negative lookup is not cached by default, so a new name shows without help; a removal needs it.
        assertTrue(Files.exists(root.resolve("later.txt")))
        assertTrue(Files.exists(root.resolve("a")))
        val removed = tree.children.getValue(1).remove("a")!!
        assertTrue(Files.exists(root.resolve("a")), "the kernel still holds the entry: the cache works")
        assertEquals(0, m.notifyDelete(1, removed, "a"))
        assertFalse(Files.exists(root.resolve("a")))
    }

    @Test
    fun aMountPointIsReadFromTheMountTableAndTheDirectory() {
        val dir = Files.createTempDirectory("tenshu fuse inspect")
        dirs.add(dir)
        val table = Files.createTempFile("mounts", "")
        val escaped = dir.toString().replace(" ", "\\040")
        Files.writeString(table, "proc /proc proc rw 0 0\n")
        assertEquals(FuseMountPointState.FREE, LinuxFuseMount.inspect(dir, mounts = table))
        Files.writeString(table, "evil $escaped fuse.sshfs rw 0 0\n")
        assertEquals(FuseMountPointState.OTHER_MOUNT, LinuxFuseMount.inspect(dir, mounts = table))
        // Listed as ours, but the directory beneath answers: in this fixture nothing is mounted, so it reads as live.
        Files.writeString(table, "tenshu $escaped fuse.tenshu-drive ro 0 0\n")
        assertEquals(FuseMountPointState.OURS_LIVE, LinuxFuseMount.inspect(dir, mounts = table))
        Files.writeString(table, "")
        val planted = Files.createFile(dir.resolve("planted.txt"))
        assertEquals(FuseMountPointState.NOT_EMPTY, LinuxFuseMount.inspect(dir, mounts = table))
        Files.delete(planted)
        assertEquals(FuseMountPointState.NOT_A_DIRECTORY, LinuxFuseMount.inspect(dir.resolve("absent"), mounts = table))
        Files.delete(table)
    }

    @Test
    fun aLiveMountOfOursIsNotClearedAsStale() {
        val m = mount(Tree())
        assertEquals(FuseMountPointState.OURS_LIVE, LinuxFuseMount.inspect(m.mountPoint))
        assertFalse(LinuxFuseMount.clearStale(m.mountPoint))
        assertTrue(m.isMounted)
    }

    /** Starts [FuseMountProbe] in its own JVM, waits for its mount, and kills it with SIGKILL. */
    private fun mountInAChildAndKillIt(): Path {
        assumeTrue("needs Linux with /dev/fuse and fusermount3", hasFuse)
        val dir = Files.createTempDirectory("tenshu fuse crash")
        dirs.add(dir)
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val child = ProcessBuilder(
            java, "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"),
            FuseMountProbe::class.java.name, dir.toString(),
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        assertEquals("mounted", child.inputStream.bufferedReader().readLine())
        assertEquals(FuseMountPointState.OURS_LIVE, LinuxFuseMount.inspect(dir))
        child.destroyForcibly().waitFor()
        return dir
    }

    @Test
    fun aKilledServerLeavesADeadMountThatIsClearedAsStale() {
        val dir = mountInAChildAndKillIt()
        assertEquals(FuseMountPointState.OURS_STALE, LinuxFuseMount.inspect(dir))
        assertTrue(LinuxFuseMount.clearStale(dir))
        assertEquals(FuseMountPointState.FREE, LinuxFuseMount.inspect(dir))
    }

    @Test
    fun closingUnmounts() {
        val tree = Tree()
        val m = mount(tree)
        val where = m.mountPoint.toString()
        assertTrue(mountTable().any { it.split(' ')[1] == where })
        m.close()
        assertFalse(m.isMounted)
        assertFalse(mountTable().any { it.split(' ')[1] == where })
        assertEquals(true, ending(m.mountPoint).getNow(null), "a close is reported as ours")
    }

    @Test
    fun theMountsSizeIsWhatTheFileSystemSaysAndNothingIsFree() {
        val tree = Tree()
        tree.add(1, "a", ByteArray(10_000))
        tree.add(1, "b", ByteArray(5_000))
        val m = mount(tree)
        val store = Files.getFileStore(m.mountPoint)
        // Whole 4 KiB blocks: 15,000 bytes round up to four.
        assertEquals(4L * 4096, store.totalSpace)
        assertEquals(0L, store.usableSpace)
        assertTrue(store.isReadOnly)
    }

    @Test
    fun anExternalUnmountEndsTheSession() {
        val tree = Tree()
        val m = mount(tree)
        // ⚠ Measured: right after a mount appears, the desktop session holds it briefly, and `fusermount3 -u` fails with
        // EBUSY. So the eject is retried, as a user would.
        val ejectBy = System.currentTimeMillis() + 5000
        var ejected = false
        while (!ejected && System.currentTimeMillis() < ejectBy) {
            ejected = ProcessBuilder("fusermount3", "-u", m.mountPoint.toString()).inheritIO().start().waitFor() == 0
            // wall-clock: the desktop session's hold on a new mount is outside this process and has no event to wait on.
            if (!ejected) Thread.sleep(200)
        }
        assertTrue(ejected, "fusermount3 -u kept failing")
        // The loop thread reports the end after it has freed the session, so the mount reads as ended by then.
        assertEquals(false, ending(m.mountPoint).get(5, java.util.concurrent.TimeUnit.SECONDS), "an eject is reported as not ours")
        assertFalse(m.isMounted, "an eject must read as the end of the mount")
    }

    @Test
    fun aDirectoryOpenWaitsForWhatItsListingStarted() {
        val tree = Tree()
        val folder = tree.add(1, "photos", null)
        tree.add(folder, "a.png", "a".encodeToByteArray())
        val hold = java.util.concurrent.CompletableFuture<Unit>()
        tree.holdListings = hold
        val m = mount(tree)
        val lister = java.util.concurrent.CompletableFuture.supplyAsync {
            Files.list(m.mountPoint.resolve("photos")).use { s -> s.map { it.fileName.toString() }.toList() }
        }
        // The desktop's volume monitor may list the root first; that open is held too, and freed with this one.
        val opened = generateSequence { tree.listingsOpened.poll(5, java.util.concurrent.TimeUnit.SECONDS) }.firstOrNull { it == folder }
        assertEquals(folder, opened, "the open reached the file system")
        // The open is held: nothing has answered it, so the listing cannot have arrived.
        assertFalse(lister.isDone, "the listing came before its open was answered")
        hold.complete(Unit)
        assertEquals(listOf("a.png"), lister.get(5, java.util.concurrent.TimeUnit.SECONDS))
        tree.holdListings = null
        assertEquals(listOf("a.png"), Files.list(m.mountPoint.resolve("photos")).use { s -> s.map { it.fileName.toString() }.toList() })
    }

    @Test
    fun aDirectoryCannotBeOpenedAsAFile() {
        val tree = Tree()
        tree.add(1, "d", null)
        val m = mount(tree)
        assertFailsWith<FileSystemException> { m.mountPoint.resolve("d/x").readBytes() }
        assertTrue(runCatching { Files.newByteChannel(m.mountPoint.resolve("d")).use { it.read(ByteBuffer.allocate(1)) } }.isFailure)
    }

    /**
     * [Tree] that takes changes: answered from another thread, as the realm's operations would be, and recorded in
     * the order they came.
     */
    private class WritableTree : Tree() {
        val changes = CopyOnWriteArrayList<String>()
        val changer = Executors.newSingleThreadExecutor { r -> Thread(r, "tree-changer").apply { isDaemon = true } }

        private fun later(block: () -> Unit) = changer.execute(block)

        private fun put(inode: Long, bytes: ByteArray, modified: Long = byInode.getValue(inode).first.modifiedAtMillis) {
            byInode[inode] = FuseAttributes(inode, false, bytes.size.toLong(), modified) to bytes
        }

        override fun openForWrite(inode: Long, caller: FuseCaller, truncate: Boolean): Long {
            changes.add("open-write $inode truncate=$truncate")
            if (truncate) put(inode, ByteArray(0))
            return inode * 10
        }

        override fun create(parent: Long, name: String, caller: FuseCaller, reply: FuseReply) = later {
            changes.add("create $name")
            val inode = add(parent, name, ByteArray(0))
            reply.created(byInode.getValue(inode).first, inode * 10)
        }

        override fun mkdir(parent: Long, name: String, caller: FuseCaller, reply: FuseReply) = later {
            if (children.getValue(parent).containsKey(name)) return@later reply.fail(FuseErrno.EEXIST)
            changes.add("mkdir $name")
            reply.entry(byInode.getValue(add(parent, name, null)).first)
        }

        override fun unlink(parent: Long, name: String, caller: FuseCaller, reply: FuseReply) = later {
            changes.add("unlink $name")
            if (children.getValue(parent).remove(name) == null) reply.fail(FuseErrno.ENOENT) else reply.ok()
        }

        override fun rmdir(parent: Long, name: String, caller: FuseCaller, reply: FuseReply) = later {
            val inode = children.getValue(parent)[name] ?: return@later reply.fail(FuseErrno.ENOENT)
            if (children.getValue(inode).isNotEmpty()) return@later reply.fail(FuseErrno.ENOTEMPTY)
            changes.add("rmdir $name")
            children.getValue(parent).remove(name)
            reply.ok()
        }

        override fun rename(parent: Long, name: String, newParent: Long, newName: String, noReplace: Boolean, caller: FuseCaller, reply: FuseReply) =
            later {
                val inode = children.getValue(parent)[name] ?: return@later reply.fail(FuseErrno.ENOENT)
                if (noReplace && children.getValue(newParent).containsKey(newName)) return@later reply.fail(FuseErrno.EEXIST)
                changes.add("rename $name -> $newName")
                children.getValue(parent).remove(name)
                children.getValue(newParent)[newName] = inode
                reply.ok()
            }

        override fun write(inode: Long, handle: Long, offset: Long, bytes: ByteArray, caller: FuseCaller, reply: FuseReply) = later {
            check(handle == inode * 10)
            val old = byInode.getValue(inode).second!!
            val next = old.copyOf(maxOf(old.size, (offset + bytes.size).toInt()))
            bytes.copyInto(next, offset.toInt())
            put(inode, next)
            reply.written(bytes.size)
        }

        override fun setAttributes(inode: Long, handle: Long?, size: Long?, modifiedAtMillis: Long?, caller: FuseCaller, reply: FuseReply) =
            later {
                changes.add("setattr $inode size=$size modified=$modifiedAtMillis")
                val bytes = byInode.getValue(inode).second
                if (bytes != null && size != null) put(inode, bytes.copyOf(size.toInt()))
                if (modifiedAtMillis != null) {
                    val (attrs, now) = byInode.getValue(inode)
                    byInode[inode] = attrs.copy(modifiedAtMillis = modifiedAtMillis) to now
                }
                reply.attributes(byInode.getValue(inode).first)
            }

        override fun fsync(inode: Long, handle: Long, reply: FuseReply) = later {
            changes.add("fsync $inode")
            reply.ok()
        }

        override fun release(inode: Long, handle: Long) {
            changes.add("release $inode")
        }
    }

    private fun writable(tree: WritableTree) = mount(tree, FuseMountOptions(readOnly = false))

    private fun names(dir: Path) = Files.list(dir).use { st -> st.map { it.fileName.toString() }.toList().sorted() }

    @Test
    fun aWritableMountTakesTheEditorsSave() {
        val tree = WritableTree()
        val doc = tree.add(1, "notes.txt", "draft one\n".encodeToByteArray())
        val root = writable(tree).mountPoint

        assertFalse(Files.getFileStore(root).isReadOnly)
        val options = mountTable().first { it.contains("fuse.tenshu-drive") && it.contains(root.fileName.toString()) }.split(" ")[3].split(",")
        assertFalse("ro" in options, "$options")
        assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(root.resolve("notes.txt"))))

        // gedit's pattern: a new file beside the target, written, synced, renamed over it.
        val temp = root.resolve(".goutputstream-ABC123")
        FileChannel.open(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { ch ->
            ch.write(ByteBuffer.wrap("draft two, longer\n".encodeToByteArray()))
            ch.force(true)
        }
        Files.move(temp, root.resolve("notes.txt"), StandardCopyOption.REPLACE_EXISTING)
        assertContentEquals("draft two, longer\n".encodeToByteArray(), root.resolve("notes.txt").readBytes())
        assertEquals(listOf("notes.txt"), names(root))
        assertTrue(tree.changes.containsAll(listOf("create .goutputstream-ABC123", "rename .goutputstream-ABC123 -> notes.txt")), "${tree.changes}")
        assertTrue(tree.changes.any { it.startsWith("fsync ") }, "${tree.changes}")
        assertFalse(tree.changes.any { it.startsWith("open-write $doc ") }, "the old file was never opened: ${tree.changes}")
    }

    @Test
    fun aWritableMountWritesInPlaceTruncatesAndTakesTimes() {
        val tree = WritableTree()
        val doc = tree.add(1, "a.txt", "0123456789".encodeToByteArray())
        val root = writable(tree).mountPoint
        val file = root.resolve("a.txt")

        FileChannel.open(file, StandardOpenOption.WRITE).use { ch -> ch.write(ByteBuffer.wrap("ab".encodeToByteArray()), 4) }
        assertContentEquals("0123ab6789".encodeToByteArray(), tree.byInode.getValue(doc).second)
        assertTrue(tree.changes.contains("open-write $doc truncate=false"), "${tree.changes}")

        FileChannel.open(file, StandardOpenOption.WRITE).use { ch -> ch.truncate(3) }
        assertContentEquals("012".encodeToByteArray(), file.readBytes())

        // `>` empties the file first: at the open (atomic O_TRUNC) or by a size change straight after it.
        Files.write(file, "new".encodeToByteArray())
        assertContentEquals("new".encodeToByteArray(), file.readBytes())

        Files.setLastModifiedTime(file, FileTime.fromMillis(1_600_000_000_500))
        assertTrue(tree.changes.any { it.startsWith("setattr $doc ") && it.endsWith("modified=1600000000500") }, "${tree.changes}")
        // A mode change is accepted, and kept nowhere.
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
        assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
    }

    @Test
    fun aWritableMountMakesAndRemovesFoldersAndRefusesLinks() {
        val tree = WritableTree()
        tree.add(1, "a.txt", byteArrayOf(1))
        val root = writable(tree).mountPoint

        Files.createDirectory(root.resolve("New folder"))
        assertTrue(Files.isDirectory(root.resolve("New folder")))
        assertFailsWith<FileAlreadyExistsException> { Files.createDirectory(root.resolve("New folder")) }
        Files.move(root.resolve("a.txt"), root.resolve("New folder/b.txt"))
        assertFailsWith<DirectoryNotEmptyException> { Files.delete(root.resolve("New folder")) }
        Files.delete(root.resolve("New folder/b.txt"))
        Files.delete(root.resolve("New folder"))
        assertEquals(emptyList(), names(root))

        tree.add(1, "c.txt", byteArrayOf(2))
        assertFailsWith<FileSystemException> { Files.createSymbolicLink(root.resolve("link"), root.resolve("c.txt")) }
        assertFailsWith<FileSystemException> { Files.createLink(root.resolve("hard"), root.resolve("c.txt")) }
        assertEquals(
            listOf("mkdir New folder", "rename a.txt -> b.txt", "unlink b.txt", "rmdir New folder"),
            tree.changes.filter { !it.startsWith("release") },
        )
    }

    @Test
    fun aReadOnlyMountNeverAsksTheFileSystemToChange() {
        val tree = WritableTree()
        tree.add(1, "a.txt", byteArrayOf(1))
        val root = mount(tree).mountPoint
        assertFailsWith<FileSystemException> { Files.createDirectory(root.resolve("d")) }
        assertFailsWith<FileSystemException> { Files.delete(root.resolve("a.txt")) }
        assertFailsWith<FileSystemException> { Files.write(root.resolve("a.txt"), byteArrayOf(2)) }
        assertEquals(emptyList(), tree.changes)
    }
}
