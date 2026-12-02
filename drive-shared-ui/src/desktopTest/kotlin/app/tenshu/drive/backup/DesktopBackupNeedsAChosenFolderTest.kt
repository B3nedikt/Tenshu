package app.tenshu.drive.backup

import app.tenshu.drive.backup.BucketReselectResetsCursorTest.RecordingPrefs
import app.tenshu.drive.data.DesktopMediaSourceProvider
import app.tenshu.drive.data.NoopBackupFolderGrants
import app.tenshu.drive.ui.FakeFilesRepository
import app.tenshu.drive.ui.screens.settings.SyncedFoldersViewModel
import app.tenshu.ingest.backup.BackupEnvironment
import app.tenshu.ingest.backup.BackupNetworkStatus
import app.tenshu.ingest.backup.BackupPreferences
import app.tenshu.ingest.backup.BackupState
import app.tenshu.ingest.backup.HostedBackup
import app.tenshu.ingest.backup.HostedBackupProblem
import app.tenshu.ingest.backup.HostedBackupStatus
import app.tenshu.ingest.backup.MediaSourceProvider
import app.tenshu.ingest.backup.StorageStatusModel
import app.tenshu.ingest.backup.SyncedFolderController
import app.tenshu.ingest.backup.galleryBackupSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.tenshu.core.ingest.SecurityScopedFolderGrant
import org.tenshu.viewmodel.test.OwnedViewModels
import org.tenshu.viewmodel.test.vmTest
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * On desktop a bucket is a real directory, so "every bucket" is the user's whole Pictures
 * folder. Turning Synced Folders on must select nothing there (`drive-synced-folders.md` §3.7).
 *
 * Runs the real [DesktopMediaSourceProvider] over a temp root, never the home directory.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DesktopBackupNeedsAChosenFolderTest {

    private lateinit var root: File

    @BeforeTest
    fun setUp() {
        root = Files.createTempDirectory("synced-folders-default").toFile()
        listOf("Holiday/a.jpg", "Family/b.jpg").forEach { relative ->
            File(root, relative).apply { parentFile.mkdirs() }.writeText("x")
        }
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        root.deleteRecursively()
    }

    private class Harness(
        val vm: SyncedFoldersViewModel,
        val controller: SyncedFolderController,
        val files: FakeFilesRepository,
    )

    private fun OwnedViewModels.harness(
        prefs: RecordingPrefs,
        media: MediaSourceProvider,
        viewModelPrefs: BackupPreferences = prefs,
        hostedStatus: HostedBackupStatus? = null,
    ): Harness {
        val files = FakeFilesRepository(storageStatusResult = StorageStatusModel(true, 0, 100))
        val controller = SyncedFolderController(
            preferences = prefs,
            sources = listOf(galleryBackupSource(media, prefs)),
            dataPlane = files,
            environment = object : BackupEnvironment {
                override fun network() = BackupNetworkStatus.UNMETERED
                override fun isCharging() = true
                override fun changes() = emptyFlow<Unit>()
            },
        )
        val vm = own(
            SyncedFoldersViewModel(
                controller = controller,
                preferences = viewModelPrefs,
                mediaSource = media,
                filesRepository = files,
                backupFolderGrants = NoopBackupFolderGrants,
                hostedStatus = hostedStatus,
            ),
        )
        return Harness(vm, controller, files)
    }

    // Desktop Drive only registers its source; Control's FolderWatcher uploads. The footer read
    // Drive's own idle controller and said "Up to date" through a whole backup.
    @Test
    fun whereControlRunsTheBackup_theFooterShowsControlsProgress() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val running = BackupState.BackingUp(completed = 40, total = 120, currentFileName = "")
        val h = vms.harness(
            RecordingPrefs(),
            DesktopMediaSourceProvider(roots = emptyList()),
            hostedStatus = HostedBackupStatus { flowOf(HostedBackup(running)) },
        )
        h.controller.startRegistrationOnly()
        advanceUntilIdle()

        assertEquals(running, h.vm.uiState.value.backupState)
        assertEquals(null, h.vm.uiState.value.hostedProblem)
    }

    @Test
    fun aFolderControlCannotOpen_reachesTheFooter() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val h = vms.harness(
            RecordingPrefs(),
            DesktopMediaSourceProvider(roots = emptyList()),
            hostedStatus = HostedBackupStatus {
                flowOf(HostedBackup(BackupState.UpToDate, HostedBackupProblem.FolderUnreadable))
            },
        )
        advanceUntilIdle()

        assertEquals(HostedBackupProblem.FolderUnreadable, h.vm.uiState.value.hostedProblem)
    }

    @Test
    fun turningBackupOnSelectsNothing_andUploadsNothing() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val prefs = RecordingPrefs()
        val h = vms.harness(prefs, DesktopMediaSourceProvider(roots = listOf(root.absolutePath)))
        advanceUntilIdle()

        h.vm.setEnabled(true)
        advanceUntilIdle()
        h.controller.ingestAndAwait()
        advanceUntilIdle()

        assertEquals(emptyList(), prefs.readSelectedBuckets())
        assertTrue(h.files.backupUploadCalls.isEmpty(), "Uploaded: ${h.files.backupUploadCalls}")
    }

    @Test
    fun turningBackupOnDoesNotReselectAnUncheckedFolderGrant() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val prefs = RecordingPrefs()
        prefs.grantedBuckets += SecurityScopedFolderGrant.encode(
            grantId = "0123456789abcdef0123456789abcdef",
            displayName = "Archive",
        )
        val h = vms.harness(prefs, DesktopMediaSourceProvider(roots = emptyList(), preferences = prefs))
        advanceUntilIdle()

        h.vm.setEnabled(true)
        advanceUntilIdle()

        assertEquals(emptyList(), prefs.readSelectedBuckets())
    }

    @Test
    fun onlyTheFolderTheUserChoseIsUploaded() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val prefs = RecordingPrefs()
        val h = vms.harness(prefs, DesktopMediaSourceProvider(roots = listOf(root.absolutePath)))
        advanceUntilIdle()
        h.vm.setEnabled(true)
        advanceUntilIdle()

        h.vm.setBucketSelected(File(root, "Holiday").absolutePath, selected = true)
        advanceUntilIdle()
        h.controller.ingestAndAwait()
        advanceUntilIdle()

        assertEquals(listOf("a.jpg"), h.files.backupUploadCalls.map { it.second })
    }

    @Test
    fun theScreenAsksForAFolderUntilOneIsChosen() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val h = vms.harness(
            RecordingPrefs(),
            DesktopMediaSourceProvider(roots = listOf(root.absolutePath)),
        )
        advanceUntilIdle()
        h.vm.setEnabled(true)
        advanceUntilIdle()
        assertTrue(h.vm.uiState.value.needsFolderChoice)

        h.vm.setBucketSelected(File(root, "Holiday").absolutePath, selected = true)
        advanceUntilIdle()
        assertFalse(h.vm.uiState.value.needsFolderChoice)
    }

    /** Production's selection flow emits an empty seed before the stored row arrives. */
    @Test
    fun theSeededEmptySelectionDoesNotAskSomeoneWhoHasAFolder() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val stored = RecordingPrefs()
        stored.setSelectedBuckets(listOf(File(root, "Holiday").absolutePath))
        val storedRowArrives = CompletableDeferred<Unit>()
        val seeded = object : BackupPreferences by stored {
            override fun observeSelectedBuckets() = flow {
                emit(emptyList<String>())
                storedRowArrives.await()
                emitAll(stored.observeSelectedBuckets())
            }
        }
        val h = vms.harness(
            stored,
            DesktopMediaSourceProvider(roots = listOf(root.absolutePath)),
            viewModelPrefs = seeded,
        )
        advanceUntilIdle()

        assertTrue(h.vm.uiState.value.enabled)
        assertFalse(h.vm.uiState.value.needsFolderChoice)
        storedRowArrives.complete(Unit)
        advanceUntilIdle()
        assertFalse(h.vm.uiState.value.needsFolderChoice)
    }

    @Test
    fun aGalleryStillDefaultsEveryBucketOn() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val prefs = RecordingPrefs()
        val desktop = DesktopMediaSourceProvider(roots = listOf(root.absolutePath))
        val gallery = object : MediaSourceProvider by desktop {
            override val selectsAllBucketsByDefault = true
        }
        val h = vms.harness(prefs, gallery)
        advanceUntilIdle()

        h.vm.setEnabled(true)
        advanceUntilIdle()

        assertEquals(
            setOf("Holiday", "Family").map { File(root, it).absolutePath }.toSet(),
            prefs.readSelectedBuckets().toSet(),
        )
        assertFalse(h.vm.uiState.value.needsFolderChoice)
    }
}
