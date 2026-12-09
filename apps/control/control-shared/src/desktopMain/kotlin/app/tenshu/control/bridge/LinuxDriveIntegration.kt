package app.tenshu.control.bridge

import app.tenshu.control.lifecycle.DesktopControlSettings
import app.tenshu.linux.FuseMountPointState
import app.tenshu.linux.LinuxFuseMount
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.koin.core.Koin
import org.tenshu.core.app.OpenTargetRequest
import org.tenshu.core.common.delegate.SecureStorageDelegate
import org.tenshu.core.common.storage.DesktopAppPaths
import org.tenshu.core.common.transport.SocketPathResolver
import org.tenshu.core.common.transport.UnixSocketClientConnection
import org.tenshu.core.common.transport.UnixSocketServer
import org.tenshu.core.core.TContext
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.File
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** What the Linux mount is doing, for the line under its Settings switch. */
data class LinuxDriveStatus(val state: State, val mountPoint: String, val blockedBy: Blocker? = null) {
    enum class State { OFF, STARTING, ON, EJECTED, BLOCKED }

    /** Why nothing could be mounted at the mount point; each is the user's to clear, and the start is retried. */
    enum class Blocker { NOT_EMPTY, OTHER_MOUNT, ALREADY_SHOWN, NOT_A_FOLDER }
}

/**
 * Drive in the Linux file manager, behind Control's Settings switch (`desktop-linux-file-manager.md` F-D3, F1).
 * `Main.kt` [install]s it once the proxy is up; the Settings screen flips it with [setEnabled].
 *
 * - **On** is the user's choice and stays on: a start that cannot happen yet (no realm before onboarding, or a mount
 *   point in the way) is retried, and the status line says why. Windows leaves its switch off on a refused start;
 *   here the reasons are the user's to fix (a folder with files in it), so the switch must not hide them.
 * - **Eject** (the file manager's button, or `fusermount3 -u`) is the user switching it off for this session
 *   (§3.2): nothing remounts until Control's next start, or until the switch is turned off and on.
 * - **Off** unmounts, deletes the cache and the thumbnails, and removes the mount point if it is empty (§7 (a)).
 *   Edits not uploaded yet stay in staging, encrypted, for the next start (§3.8). What was kept on this device is
 *   forgotten with the cache (F4).
 * - While mounted, the Nautilus extension's socket is up ([LinuxDriveExtensionSocket], §5.6, F4).
 *
 * ⚠ Every call does file work and may wait on a listing: call from a background thread.
 */
object LinuxDriveIntegration {
    private var koin: Koin? = null
    private var log: (String) -> Unit = ::println
    @Volatile private var running: LinuxDriveMount? = null
    @Volatile private var extension: LinuxDriveExtensionSocket? = null
    @Volatile private var ejected = false
    private val settings = DesktopControlSettings()
    private val retries = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "drive-mount").apply { isDaemon = true } }
    private var retry: ScheduledFuture<*>? = null

    /** `~/Tenshu Drive`, or `TENSHU_DRIVE_MOUNT` for a second Control on one machine (development). */
    val mountPoint: Path by lazy {
        System.getenv("TENSHU_DRIVE_MOUNT")?.takeIf { it.isNotBlank() }?.let(Path::of)
            ?: Path.of(System.getProperty("user.home"), "Tenshu Drive")
    }

    private val _status = MutableStateFlow(LinuxDriveStatus(LinuxDriveStatus.State.OFF, mountPoint.toString()))
    val status: StateFlow<LinuxDriveStatus> = _status.asStateFlow()

    /** Linux with libfuse3 and a known architecture; false elsewhere, where the switch is not shown. */
    val supported: Boolean by lazy {
        System.getProperty("os.name").orEmpty().startsWith("Linux", ignoreCase = true) && LinuxFuseMount.isAvailable()
    }

    fun isEnabled(): Boolean = settings.linuxDriveMount()

    @Synchronized
    fun install(koin: Koin, log: (String) -> Unit) {
        this.koin = koin
        this.log = log
        if (!supported) {
            if (System.getProperty("os.name").orEmpty().startsWith("Linux", ignoreCase = true)) {
                log("drive-mount: not offered: ${LinuxFuseMount.unavailableReason()}")
            }
            return
        }
        if (isEnabled()) startOrRetry()
        // Off, but an earlier run was killed before it could delete the cache and the thumbnails.
        else {
            deleteCache()
            deleteThumbnails()
        }
    }

    /** Turns it on or off; answers whether it is now switched on. Before [install] it can be turned off, not on. */
    @Synchronized
    fun setEnabled(enabled: Boolean): Boolean {
        if (!supported) return false
        if (enabled) {
            if (koin == null) return false
            settings.setLinuxDriveMount(true)
            ejected = false
            if (running == null) startOrRetry()
        } else {
            settings.setLinuxDriveMount(false)
            stopRetry()
            stopRunning()
            deleteCache()
            deleteThumbnails()
            // The empty folder left behind would read as Drive with nothing in it.
            if (LinuxFuseMount.inspect(mountPoint) == FuseMountPointState.FREE) runCatching { Files.deleteIfExists(mountPoint) }
            setStatus(LinuxDriveStatus.State.OFF)
        }
        return isEnabled()
    }

    /** Control quitting: unmount, keep the cache and the switch. */
    @Synchronized
    fun shutdown() {
        stopRetry()
        stopRunning()
    }

    private fun stopRunning() {
        extension?.close()
        extension = null
        running?.stop()
        running = null
    }

    private fun startOrRetry() {
        if (!tryStart()) scheduleRetry()
    }

    private fun tryStart(): Boolean {
        val koin = koin ?: return false
        if (_status.value.state != LinuxDriveStatus.State.BLOCKED) setStatus(LinuxDriveStatus.State.STARTING)
        val (cache, staging) = runCatching { openStores(koin) }.getOrElse {
            log("drive-mount: the cache could not be opened: $it")
            return false
        }
        val mount = LinuxDriveMount(koin, mountPoint, cache, LinuxThumbnails(LinuxThumbnails.defaultRoot()), log, ::onEnded, staging)
        val blocked = runCatching { mount.start() }.getOrElse {
            log("drive-mount: start failed: $it")
            setStatus(LinuxDriveStatus.State.STARTING)
            return false
        }
        if (blocked != null) {
            log("drive-mount: not mounting: $mountPoint is $blocked")
            setStatus(LinuxDriveStatus.State.BLOCKED, blockerOf(blocked))
            return false
        }
        running = mount
        extension = runCatching { LinuxDriveExtensionSocket(extensionSocketPath(), ExtensionHandler(koin, mount), log) }
            .onFailure { log("drive-mount: the file manager extension's socket could not be opened: $it") }
            .getOrNull()
        setStatus(LinuxDriveStatus.State.ON)
        return true
    }

    /** On the mount's loop thread: hand off, since stopping joins that thread. */
    private fun onEnded(closedByUs: Boolean) {
        if (closedByUs) return
        retries.execute {
            synchronized(this) {
                if (running == null) return@synchronized
                stopRunning()
                ejected = true
                stopRetry()
                setStatus(LinuxDriveStatus.State.EJECTED)
                log("drive-mount: ejected; stays unmounted until Control restarts or the switch is turned off and on")
            }
        }
    }

    private fun scheduleRetry() {
        if (retry != null) return
        retry = retries.scheduleWithFixedDelay({
            synchronized(this) {
                if (!isEnabled() || running != null || ejected) stopRetry()
                else runCatching { if (tryStart()) stopRetry() }.onFailure { log("drive-mount: start retry failed: $it") }
            }
        }, RETRY_SECONDS, RETRY_SECONDS, TimeUnit.SECONDS)
    }

    private fun stopRetry() {
        retry?.cancel(false)
        retry = null
    }

    private fun setStatus(state: LinuxDriveStatus.State, blocker: LinuxDriveStatus.Blocker? = null) {
        _status.value = LinuxDriveStatus(state, mountPoint.toString(), blocker)
    }

    private fun blockerOf(state: FuseMountPointState): LinuxDriveStatus.Blocker = when (state) {
        FuseMountPointState.NOT_EMPTY -> LinuxDriveStatus.Blocker.NOT_EMPTY
        FuseMountPointState.OURS_LIVE -> LinuxDriveStatus.Blocker.ALREADY_SHOWN
        FuseMountPointState.OTHER_MOUNT, FuseMountPointState.OURS_STALE -> LinuxDriveStatus.Blocker.OTHER_MOUNT
        FuseMountPointState.NOT_A_DIRECTORY, FuseMountPointState.FREE -> LinuxDriveStatus.Blocker.NOT_A_FOLDER
    }

    // --- the extension (F4) -------------------------------------------------------------------------------

    /** Next to Control's other sockets, in its private directory; the extension finds it there (§5.6). */
    private fun extensionSocketPath(): Path = Path.of(SocketPathResolver.resolveDir(), LinuxDriveExtensionSocket.SOCKET_NAME)

    private class ExtensionHandler(private val koin: Koin, private val mount: LinuxDriveMount) : LinuxDriveExtensionSocket.Handler {
        override val mountPoint: Path get() = LinuxDriveIntegration.mountPoint

        override fun status(path: String) = mount.statusWord(path)

        override fun keep(paths: List<String>) = mount.keep(paths).map {
            when (it) {
                LinuxDriveMount.KeepOutcome.KEPT -> "ok"
                LinuxDriveMount.KeepOutcome.NOT_FOUND -> "not-found"
                LinuxDriveMount.KeepOutcome.NOT_OFFERED -> "not-offered"
            }
        }

        override fun unplace(path: String) = mount.unplace(path)

        override fun free(paths: List<String>) = mount.free(paths).map {
            when (it) {
                LinuxDriveMount.FreeOutcome.FREED -> "ok"
                LinuxDriveMount.FreeOutcome.NOT_FOUND -> "not-found"
                LinuxDriveMount.FreeOutcome.KEPT_BY_FOLDER -> "kept-by-folder"
            }
        }

        override fun driveRunning() = driveConnection() != null

        /**
         * Hands Drive the file to show, as any cross-app open does (`control-cross-app-open.md`): a push of the file's
         * `DataId`, which Drive opens in its viewer. A Drive not running yet is the extension's to start (it can, with
         * the activation the desktop gives a click); this waits [OPEN_WAIT_MILLIS] for it to connect.
         */
        override fun open(path: String): String {
            if (!mount.isRealmFile(path)) return "not-a-file"
            val connection = runBlocking {
                var waited = 0L
                var found = driveConnection()
                while (found == null && waited < OPEN_WAIT_MILLIS) {
                    delay(OPEN_POLL_MILLIS)
                    waited += OPEN_POLL_MILLIS
                    found = driveConnection()
                }
                found
            } ?: return "not-running"
            val context = koin.get<TContext>()
            connection.send(OpenTargetRequest.create(context, DataId.StringDataId.create(context, File.ID, path)))
            return "ok"
        }

        /**
         * Drive's connection to Control, and only an attested one (on Linux, its install directory, `/opt/tenshu/drive`):
         * the open is the one effect the extension's unattested peer has beyond the mount (threat model T-C-21, Linux (d)).
         */
        private fun driveConnection(): UnixSocketClientConnection? {
            val server = koin.getOrNull<UnixSocketServer>() ?: return null
            if (!server.isAttested(DRIVE_CLIENT_ID)) return null
            return server.getRemoteConnection(DRIVE_CLIENT_ID)
        }
    }

    // --- the cache ----------------------------------------------------------------------------------------

    private fun cacheDir(): Path = DesktopAppPaths.sharedFile(CACHE_DIR).toPath()

    private fun stagingDir(): Path = DesktopAppPaths.sharedFile(STAGING_DIR).toPath()

    /**
     * The cache and the staging, under the key kept in the device's secret store (A21). A key made now means what is
     * on disk was made under one that is gone (the store keeps nothing across restarts without a keyring): it is
     * deleted rather than left to fail one by one. ⚠ For staging that is an edit not yet uploaded, lost with its key.
     */
    private fun openStores(koin: Koin): Pair<LinuxDriveCache, LinuxDriveStaging> {
        val storage = koin.getOrNull<SecureStorageDelegate>()
        val saved = storage?.getSecret(KEY_SECRET)?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }?.takeIf { it.size == 32 }
        val key = saved ?: ByteArray(32).also { SecureRandom().nextBytes(it) }
        if (saved == null) {
            deleteCache()
            deleteTree(stagingDir(), "staging")
            storage?.storeSecret(KEY_SECRET, Base64.getEncoder().encodeToString(key))
        }
        val dir = cacheDir()
        return LinuxDriveCache(dir, key, LinuxDriveCache.defaultBudget(dir), log) to LinuxDriveStaging(stagingDir(), key, log)
    }

    /**
     * Every freedesktop thumbnail of a file under the mount, Control's and any a thumbnailer wrote before F2: plaintext
     * pictures of realm files that must not outlive the switch (§7 (a)).
     */
    private fun deleteThumbnails() {
        runCatching { LinuxThumbnails(LinuxThumbnails.defaultRoot()).removeUnder(mountPoint) }
            .onSuccess { if (it > 0) log("drive-mount: deleted $it thumbnails") }
            .onFailure { log("drive-mount: the thumbnails could not be deleted: $it") }
    }

    /**
     * The cache goes with the switch. ⚠ Staging does not: what it holds is an edit the realm does not have yet, uploaded
     * at the next start (§3.8). It is encrypted like the cache, so nothing of it is readable meanwhile.
     */
    private fun deleteCache() {
        deleteTree(cacheDir(), "cache")
        // What was kept goes with the cache: switched on again, nothing downloads before the user asks.
        runCatching { Files.deleteIfExists(stagingDir().resolve(LinuxDriveStaging.PINS)) }
    }

    private fun deleteTree(dir: Path, what: String) {
        if (!Files.exists(dir)) return
        runCatching {
            Files.walk(dir).use { it.sorted(Comparator.reverseOrder()).toList() }.forEach { Files.deleteIfExists(it) }
        }.onFailure { log("drive-mount: the $what could not be deleted: $it") }
    }

    private const val CACHE_DIR = "drive-mount-cache"
    private const val STAGING_DIR = "drive-mount-staging"
    private const val KEY_SECRET = "LINUX_DRIVE_CACHE_KEY"
    private const val RETRY_SECONDS = 30L
    private const val DRIVE_CLIENT_ID = "drive"
    private const val OPEN_WAIT_MILLIS = 20_000L
    private const val OPEN_POLL_MILLIS = 250L
}
