package app.tenshu.control.bridge

import app.tenshu.control.bridge.LinuxDriveWaits.Wait
import app.tenshu.control.integration.utils.UPLOAD_QUOTA
import app.tenshu.control.integration.utils.startAppIntegrationKoin
import app.tenshu.control.integration.utils.stopAppIntegrationKoin
import app.tenshu.linux.FuseAnswer
import app.tenshu.linux.FuseCaller
import app.tenshu.linux.FuseErrno
import app.tenshu.linux.FuseException
import app.tenshu.linux.FuseFileSystem
import app.tenshu.linux.FuseMountOptions
import app.tenshu.linux.FuseMountPointState
import app.tenshu.linux.FuseRead
import app.tenshu.linux.FuseReply
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.fail
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.koin.core.Koin
import org.koin.core.context.GlobalContext
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.module
import org.tenshu.core.collection.list.flow
import org.tenshu.core.collection.list.select
import org.tenshu.core.collection.list.toList
import org.tenshu.core.collection.list.traverse
import org.tenshu.core.common.proxy.BridgeException
import org.tenshu.core.file.files
import org.tenshu.core.file.system.FileSystem
import org.tenshu.core.fold
import org.tenshu.storage.proxy.StorageCapacityHolder
import org.tenshu.storage.proxy.StorageFigures

/**
 * [LinuxDriveMount] with no FUSE device (`docs/proposals/desktop-linux-file-manager.md` §15.3): the mount over the
 * real file-service of the integration graph, a kernel that only records what it is told ([Kernel]), and waits the
 * test ends itself ([Waits]). The test plays the kernel: it calls the mount's [FuseFileSystem] methods, by path here
 * for readability, and reads the answers and the realm.
 *
 * ⚠ This graph has no realm to sync with, so no content stream opens in it: a read of a realm file through the
 * mount is answered only from the cache, which [cached] fills as an earlier read would have.
 *
 * ⚠ What it cannot show is everything the kernel does between a program and those calls: which calls a program's
 * `open`/`rename` turns into, the page cache, the locks the kernel holds across a call (the reason for the mount's
 * notification rule). Those were only ever watched on a real mount (§12.3).
 */
internal class LinuxDriveMountHarness(
    /** The waits that are over only when the test says so ([Waits.end]); the others pass at once. */
    held: Set<Wait> = setOf(Wait.DELETE_QUIET, Wait.COMMIT_RETRY),
    additionalModules: List<Module> = emptyList(),
    private val uploadWatch: LinuxDriveUploadWatch? = null,
) : AutoCloseable {

    /** Ends a wait when the test says so. */
    class Waits(private val held: Set<Wait>) : LinuxDriveWaits {
        private val waiting = Wait.entries.associateWith { CopyOnWriteArrayList<CompletableDeferred<Unit>>() }

        override suspend fun pass(wait: Wait) {
            if (wait !in held) return
            val over = CompletableDeferred<Unit>()
            waiting.getValue(wait) += over
            try {
                over.await()
            } finally {
                waiting.getValue(wait) -= over
            }
        }

        fun waiting(wait: Wait): Int = waiting.getValue(wait).size

        /** Ends every [wait] under way, once there are [atLeast] of them: one that begins afterwards is held again. */
        fun end(wait: Wait, atLeast: Int = 1) {
            check(wait in held) { "$wait is not held in this harness" }
            eventually("$atLeast waiting for $wait") { waiting(wait) >= atLeast }
            waiting.getValue(wait).toList().forEach { it.complete(Unit) }
        }
    }

    /** Mounts nothing, and keeps what the kernel would have been told. */
    class Kernel : LinuxDriveKernel {
        val notes = CopyOnWriteArrayList<String>()
        @Volatile var mounted = false
        @Volatile var options: FuseMountOptions? = null

        override fun prepare(mountPoint: Path): FuseMountPointState? = null

        override fun mount(
            mountPoint: Path,
            fileSystem: FuseFileSystem,
            options: FuseMountOptions,
            log: (String) -> Unit,
            onEnded: (closedByUs: Boolean) -> Unit,
        ): LinuxDriveKernel.Mounted {
            mounted = true
            this.options = options
            return object : LinuxDriveKernel.Mounted {
                override fun invalidateEntry(parent: Long, name: String) { notes += "entry $parent/$name" }
                override fun invalidateInode(inode: Long) { notes += "inode $inode" }
                override fun notifyDelete(parent: Long, child: Long, name: String) { notes += "delete $parent/$name" }
                override fun close() { mounted = false }
            }
        }
    }

    val koin: Koin
    val waits = Waits(held)
    val kernel = Kernel()
    val log = CopyOnWriteArrayList<String>()
    private val dir: Path = Files.createTempDirectory("drive-mount")
    private val key = ByteArray(32) { (it * 7).toByte() }
    private val caller = FuseCaller(ProcessHandle.current().pid().toInt(), 1000, 1000)
    private val cache = LinuxDriveCache(dir.resolve("cache"), key, 64L shl 20)
    private var running: LinuxDriveMount? = null
    private val quota = StorageCapacityHolder()

    init {
        startAppIntegrationKoin(
            clientId = "app.tenshu.drive.test",
            additionalModules = additionalModules + module { single(named(UPLOAD_QUOTA)) { quota } },
        )
        koin = GlobalContext.get()
    }

    /** The realm, as any other client of the file-service sees it: what "another device" changes go through. */
    val realm: FileSystem get() = koin.fileSystem()

    val mount: LinuxDriveMount get() = running ?: error("the mount is not started")

    /** Starts a mount over what [dir] holds: a second start after [stop] is the next run of Control. */
    fun start(): LinuxDriveMount {
        check(running == null) { "already started" }
        val mount = LinuxDriveMount(
            koin = koin,
            mountPoint = dir.resolve("mount").also { Files.createDirectories(it) },
            cache = cache,
            thumbnails = null,
            log = { log += it },
            onEnded = {},
            staging = LinuxDriveStaging(dir.resolve("staging"), key),
            kernel = kernel,
            waits = waits,
            uploadWatch = uploadWatch,
        )
        assertNull(mount.start(), "nothing stands in the way of this mount")
        running = mount
        return mount
    }

    /** Waits for the stopped mount to be done, so that nothing of it runs into the next test's graph. */
    fun stop() {
        val mount = running ?: return
        running = null
        mount.stop()
        runBlocking { withTimeout(TIMEOUT_SECONDS * 1000) { mount.join() } }
    }

    override fun close() {
        runCatching { stop() }
        stopAppIntegrationKoin()
        Files.walk(dir).use { it.sorted(Comparator.reverseOrder()).toList() }.forEach { Files.deleteIfExists(it) }
    }

    // --- the kernel's calls, by path ----------------------------------------------------------------------

    /** The inode at [path] as the mount draws it now, or null: one `lookup` per segment, as the kernel walks. */
    fun inodeOrNull(path: String): Long? {
        var inode = ROOT
        for (segment in path.trim('/').split('/').filter { it.isNotEmpty() }) {
            inode = try {
                mount.lookup(inode, segment).inode
            } catch (e: FuseException) {
                if (e.errno == FuseErrno.ENOENT) return null else throw e
            }
        }
        return inode
    }

    fun inode(path: String): Long = inodeOrNull(path) ?: fail("the mount shows nothing at '$path'")

    fun shows(path: String): Boolean = inodeOrNull(path) != null

    fun sizeOf(path: String): Long = mount.attributes(inode(path)).size

    /** The names the mount lists in the folder at [path]. */
    fun names(path: String): Set<String> = mount.list(inode(path)).mapTo(HashSet()) { it.first }

    /** One changing call and its one answer; a [FuseException] thrown instead is the answer, as in the binding. */
    fun answer(call: (FuseReply) -> Unit): FuseAnswer {
        val answered = CompletableFuture<FuseAnswer>()
        try {
            call(FuseReply { answered.complete(it) })
        } catch (e: FuseException) {
            answered.complete(FuseAnswer.Error(e.errno))
        }
        return answered.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    /** `open(O_CREAT)`: the handle of the new, empty file. */
    fun create(path: String): Long =
        assertIs<FuseAnswer.Created>(answer { mount.create(inode(parentOf(path)), nameOf(path), caller, it) }).handle

    fun open(path: String): Long = mount.open(inode(path), caller)

    fun openForWrite(path: String, truncate: Boolean = false): Long = mount.openForWrite(inode(path), caller, truncate)

    fun write(path: String, handle: Long, offset: Long, bytes: ByteArray): FuseAnswer =
        answer { mount.write(inode(path), handle, offset, bytes, caller, it) }

    /** [size] bytes at [offset], or the errno. */
    fun readOrErrno(path: String, handle: Long, offset: Long = 0, size: Int = 1 shl 20): Result<ByteArray> {
        val answered = CompletableFuture<Result<ByteArray>>()
        val request = FuseRead(inode(path), handle, offset, size, caller) { bytes, errno ->
            answered.complete(if (bytes != null) Result.success(bytes) else Result.failure(FuseException(errno, "read")))
        }
        try {
            mount.read(request)
        } catch (e: FuseException) {
            answered.complete(Result.failure(e))
        }
        return answered.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    fun read(path: String, handle: Long, offset: Long = 0, size: Int = 1 shl 20): ByteArray =
        readOrErrno(path, handle, offset, size).getOrElse { fail("read of '$path' failed: $it\n${log.takeLast(5).joinToString("\n")}") }

    /** `close`: the flush every close sends, then the release of the last one. */
    fun close(path: String, handle: Long) {
        val inode = inodeOrNull(path) ?: 0L
        assertEquals(FuseAnswer.Ok, answer { mount.flush(inode, handle, it) })
        mount.release(inode, handle)
    }

    /** What `cp` or a shell redirect does to a new name: create, write, close. */
    fun writeNew(path: String, bytes: ByteArray) {
        val handle = create(path)
        assertEquals(FuseAnswer.Written(bytes.size), write(path, handle, 0, bytes))
        close(path, handle)
    }

    /** What a shell redirect does to an existing name: open emptied, write, close. */
    fun overwrite(path: String, bytes: ByteArray) {
        val handle = openForWrite(path, truncate = true)
        assertEquals(FuseAnswer.Written(bytes.size), write(path, handle, 0, bytes))
        close(path, handle)
    }

    fun mkdir(path: String): FuseAnswer = answer { mount.mkdir(inode(parentOf(path)), nameOf(path), caller, it) }

    fun unlink(path: String): FuseAnswer = answer { mount.unlink(inode(parentOf(path)), nameOf(path), caller, it) }

    fun rmdir(path: String): FuseAnswer = answer { mount.rmdir(inode(parentOf(path)), nameOf(path), caller, it) }

    fun rename(from: String, to: String, noReplace: Boolean = false): FuseAnswer = answer {
        mount.rename(inode(parentOf(from)), nameOf(from), inode(parentOf(to)), nameOf(to), noReplace, caller, it)
    }

    // --- the realm ----------------------------------------------------------------------------------------

    /** Every path in the realm now, folders included. */
    fun realmPaths(): Set<String> = runBlocking {
        realm.root.files.traverse().select { itemProjection() }.flow().first().fold(
            onSuccess = { list -> list.toList().mapTo(HashSet()) { ProjectedFile(it).path } },
            onFailure = { fail("the realm could not be listed: $it") },
        )
    }

    fun inRealm(path: String): Boolean = realmVersion(path) != null

    /** The content version the realm holds at [path], or null when nothing is there. */
    fun realmVersion(path: String): String? = runBlocking {
        try {
            realm.readEntityItem(path).contentVersion
        } catch (e: BridgeException) {
            if (e.code == "not_found") null else throw e
        }
    }

    fun realmBytes(path: String): ByteArray = runBlocking { realm.readBytes(path) }

    /** The files under `/Trash`, by path, with their bytes. */
    fun trashed(): Map<String, ByteArray> = realmPaths().filter { ExplorerLocalOps.isTrashed(it) }
        .mapNotNull { path -> runCatching { path to realmBytes(path) }.getOrNull() }.toMap()

    /**
     * The bytes the realm holds at [path] into the mount's cache, under the identity the mount reads them by: the
     * state a file read here before is in.
     */
    fun cached(path: String) = runBlocking {
        val row = realm.readEntityItem(path)
        val bytes = realm.readBytes(path)
        cache.read(LinuxDriveMount.identityOf(row), row.size, 0, bytes.size) { offset, length ->
            bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
        }
    }

    /** The plan's figures as Control holds them: what the file-service measures an upload against. */
    fun plan(limitBytes: Long, usedBytes: Long = 0) {
        val figures = StorageFigures(hasStorage = true, usedBytes = usedBytes, limitBytes = limitBytes)
        // The one the file-service refuses by, and the graph's own, which the mount reads.
        quota.figures = figures
        koin.get<StorageCapacityHolder>().figures = figures
    }

    /** How many files staging holds bytes for. */
    fun staged(): Int = Files.list(dir.resolve("staging")).use { all -> all.filter { Files.isDirectory(it) }.count().toInt() }

    /**
     * For a claim that something does **not** happen: gives work already set off time to start, then waits behind it
     * for the mount's realm-write lock with a write of its own, so everything that started has landed.
     */
    fun settle() {
        // wall-clock: a coroutine the mount launched has no happens-before a test can wait on until it takes a lock.
        Thread.sleep(SETTLE_MILLIS)
        val barrier = "/settled-${System.nanoTime()}"
        assertIs<FuseAnswer.Entry>(mkdir(barrier))
        eventually("'$barrier' in the realm") { inRealm(barrier) }
    }

    companion object {
        const val ROOT = 1L
        private const val TIMEOUT_SECONDS = 20L
        private const val SETTLE_MILLIS = 300L

        fun parentOf(path: String): String = path.substringBeforeLast('/').ifEmpty { "/" }
        fun nameOf(path: String): String = path.substringAfterLast('/')

        /** Polls until [condition], for what the mount does on its own threads after answering. */
        fun eventually(what: String, timeoutMillis: Long = TIMEOUT_SECONDS * 1000, condition: () -> Boolean) {
            val deadline = System.nanoTime() + timeoutMillis * 1_000_000
            while (true) {
                if (runCatching(condition).getOrDefault(false)) return
                if (System.nanoTime() > deadline) fail("not within $timeoutMillis ms: $what")
                // wall-clock: polls for what the mount does on its own threads, up to the deadline above.
                Thread.sleep(10)
            }
        }
    }
}
