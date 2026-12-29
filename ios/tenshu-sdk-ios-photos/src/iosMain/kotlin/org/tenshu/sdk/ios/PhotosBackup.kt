package org.tenshu.sdk.ios

import app.tenshu.ingest.backup.BackupDrainer
import app.tenshu.ingest.backup.MediaAccess
import app.tenshu.ingest.backup.RealmBackupDataPlane
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.koin.core.Koin
import org.koin.core.module.Module
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.proxy.db.sharedReplicaDirectory

/**
 * Photos' half of the photo-library backup on an iPhone (`photos-ios-standalone-library.md` §6).
 *
 * The backup is **Drive's while Drive is installed** and Photos' while it is not. The engine, the
 * PhotoKit source and the cursors are the same ones (`:tenshu-sdk-ios-backup`); what this decides
 * is whether Photos builds the engine at all.
 *
 * ⚠⚠ Two things keep Photos off the library, and each alone is enough:
 * - **Drive is installed** ([driveProbe]). Until Swift has installed the probe the answer is "yes":
 *   an unknown is read as Drive's backup, never as Photos'.
 * - **The user has not answered the photo-library question.** PhotoKit asks it by itself at the
 *   first fetch, and the engine fetches as soon as it runs with backup on (a switch Drive may have
 *   left on). With no engine there is no fetch, so the question is asked only by the Settings
 *   switch.
 *
 * ⚠ Under both, the device's drain lease: an engine Photos built a moment before Drive was
 * installed is turned away at its next file ([BackupDrainLease], `mayDrain`).
 */
object PhotosBackup {

    /** Who runs the backup on this iPhone, as Photos' Settings says it. */
    enum class Runner {
        /** Drive is installed: Photos shows where the backup is and nothing else. */
        DRIVE,

        /** Photos would run it, and may not read the library yet. */
        PHOTOS_WITHOUT_ACCESS,

        /** Photos runs it. */
        PHOTOS,
    }

    private class Served(val client: TenshuClient, val koin: Koin, val scope: CoroutineScope)

    @kotlin.concurrent.Volatile
    private var driveInstalled: Boolean = true

    @kotlin.concurrent.Volatile
    private var driveProbe: (() -> Boolean)? = null

    @kotlin.concurrent.Volatile
    private var bridge: BackgroundUploadBridge? = null

    @kotlin.concurrent.Volatile
    private var served: Served? = null

    private val access = IosMediaAccessProvider()

    /** Test seam: the photo-library grant. */
    internal var libraryAccess: () -> MediaAccess = { access.current() }

    /** Test seam: the lease's store; production is the shared container's file. */
    internal var leaseStore: () -> app.tenshu.ingest.backup.DrainLeaseStore = { AppGroupDrainLeaseStore() }

    /** Test seam: where Drive stages its uploads, and where Photos does. */
    internal var driveStagingDir: () -> String = { sharedReplicaDirectory(DRIVE_UPLOAD_STAGING) }
    internal var photosStagingDir: () -> String = { sharedReplicaDirectory(PHOTOS_UPLOAD_STAGING) }

    /**
     * Completions the background session delivered while no graph served: iOS relaunches Photos
     * for the session's events with no runtime, and a completion dropped there has the next
     * foreground send every chunk that had already landed. Replayed at [attach], before the
     * resume. ⚠ In memory: a process iOS ends before Photos is opened loses them, and those
     * chunks are sent again (stored once).
     */
    private val unservedCompletions = kotlin.concurrent.AtomicReference(emptyList<Triple<String, Int, String?>>())

    private val runnerFlow = MutableStateFlow(Runner.DRIVE)

    /** Who runs the backup, as of the last [refresh]. */
    fun observeRunner(): StateFlow<Runner> = runnerFlow

    /** [observeRunner]'s value as a word for Swift: `drive`, `photos-without-access`, `photos`. */
    fun runnerName(): String = when (runnerFlow.value) {
        Runner.DRIVE -> "drive"
        Runner.PHOTOS_WITHOUT_ACCESS -> "photos-without-access"
        Runner.PHOTOS -> "photos"
    }

    private fun runnerNow(): Runner = when {
        driveInstalled -> Runner.DRIVE
        libraryAccess() == MediaAccess.DENIED -> Runner.PHOTOS_WITHOUT_ACCESS
        else -> Runner.PHOTOS
    }

    /**
     * What Photos' graph binds for the backup's uploads. ⚠ Bound in every Photos graph, whoever
     * runs the backup: a graph is assembled once and Drive can be removed later.
     */
    internal fun uploadModule(scope: CoroutineScope, nowMillis: () -> Long): Module = photoBackupUploadModule(
        stagingDir = { photosStagingDir() },
        bridge = { bridge },
        scope = scope,
        nowMillis = nowMillis,
    )

    /**
     * Swift's answer to "is Tenshu Drive on this iPhone" (`canOpenURL`, which needs the main
     * thread and an application). Installed once at launch, before the runtime.
     */
    fun installDriveProbe(probe: () -> Boolean) {
        driveProbe = probe
    }

    /** The Swift background session's transport, registered once at launch. */
    fun installBackgroundUploadBridge(uploadBridge: BackgroundUploadBridge) {
        bridge = uploadBridge
        served?.koin?.get<BackgroundUploadManager>()?.resumeIncomplete()
    }

    /** The background session's completion for one chunk. */
    fun onBackgroundUploadCompleted(ref: String, statusCode: Int, errorMessage: String?) {
        val manager = served?.koin?.get<BackgroundUploadManager>()
        if (manager != null) {
            manager.onCompleted(ref, statusCode, errorMessage)
            return
        }
        // The session's delegate queue and the main thread both come here.
        while (true) {
            val before = unservedCompletions.value
            if (before.size >= MAX_UNSERVED_COMPLETIONS) return
            if (unservedCompletions.compareAndSet(before, before + Triple(ref, statusCode, errorMessage))) break
        }
        // ⚠ A graph may have been attached between the look above and the append: its replay has
        // then already run without this one. Whoever takes the list takes it whole, once.
        served?.koin?.get<BackgroundUploadManager>()?.let { late ->
            val waiting = unservedCompletions.getAndSet(emptyList())
            if (waiting.isNotEmpty()) late.settleThenResume(waiting)
        }
    }

    /** The graph that serves now, from the runtime's install. On the main thread. */
    internal fun attach(client: TenshuClient, koin: Koin, scope: CoroutineScope) {
        served = Served(client, koin, scope)
        val manager = koin.get<BackgroundUploadManager>()
        // ⚠ One call, so that what landed is settled before the resume looks for what is left
        // to send: two calls would each launch, in no order.
        manager.settleThenResume(unservedCompletions.getAndSet(emptyList()))
        refresh()
    }

    /** [client]'s graph was stopped: its engine goes with it. */
    internal fun detach(client: TenshuClient) {
        if (served?.client === client) served = null
        PhotoBackupSurface.detachIfOver(client)
    }

    /**
     * Looks again at who runs the backup, and builds or ends Photos' engine to match. **On the
     * main thread**: at install, each time Photos comes to the front, at a background wake, and
     * after the photo-library question was answered.
     */
    fun refresh() {
        driveInstalled = driveProbe?.let { probe -> runCatching(probe).getOrDefault(true) } ?: true
        val runner: Runner = runnerNow()
        runnerFlow.value = runner
        val graph: Served = served ?: return
        // ⚠⚠ Whenever Drive is not installed, whether or not Photos backs up or may read the
        // library: what Drive staged is sealed blobs of rows that are already synced (its manual
        // uploads too), and sending them touches no photo. ⚠ Never while Drive is installed: its
        // journal is its process's file.
        if (!driveInstalled) adoptDrivesStagedUploads(graph)
        if (runner != Runner.PHOTOS) {
            // The settings rows alone: the switch and the status read them; nothing reads the library.
            PhotoBackupSurface.startSettingsOnly(graph.client)
            return
        }
        PhotoBackupSurface.start(
            graph.client,
            RealmBackupDataPlane(graph.client, IosBackupUploadSource),
            // ⚠ A new lease per engine: its token is that engine's hold.
            drainRight = appGroupDrainLease(BackupDrainer.PHOTOS, mayDrain = { runnerNow() == Runner.PHOTOS }, store = leaseStore()),
        )
    }

    private var adoption: kotlinx.coroutines.Job? = null

    /** One at a time: [refresh] runs at every foreground. Test seam: [adoptionJob]. */
    private fun adoptDrivesStagedUploads(graph: Served) {
        if (adoption?.isActive == true) return
        adoption = graph.scope.launch {
            val taken: Int = runCatching {
                adoptStagedUploads(fromDir = driveStagingDir(), intoDir = photosStagingDir(), journal = graph.koin.get())
            }.getOrDefault(0)
            if (taken > 0) {
                println("[photos-backup] took over $taken staged upload(s) of a removed Drive")
                graph.koin.get<BackgroundUploadManager>().resumeIncomplete()
            }
        }
    }

    /** Test seam: the staging hand-over that is running, if one is. */
    internal fun adoptionJob(): kotlinx.coroutines.Job? = adoption

    private const val MAX_UNSERVED_COMPLETIONS = 4096

    /** Test seam: back to a process that was told nothing. */
    internal fun resetForTests() {
        served?.client?.let(PhotoBackupSurface::detachIfOver)
        served = null
        driveProbe = null
        bridge = null
        driveInstalled = true
        runnerFlow.value = Runner.DRIVE
        libraryAccess = { access.current() }
        leaseStore = { AppGroupDrainLeaseStore() }
        driveStagingDir = { sharedReplicaDirectory(DRIVE_UPLOAD_STAGING) }
        photosStagingDir = { sharedReplicaDirectory(PHOTOS_UPLOAD_STAGING) }
        adoption = null
        unservedCompletions.value = emptyList()
    }
}
