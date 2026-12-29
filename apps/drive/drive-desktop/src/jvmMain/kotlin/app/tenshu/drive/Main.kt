package app.tenshu.drive

import app.tenshu.ui.feedback.UpgradedAppNotice
import app.tenshu.ui.window.LinuxWindowClass
import app.tenshu.ui.image.warmImageCodecProbe
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.savedstate.compose.LocalSavedStateRegistryOwner
import app.tenshu.drive.di.domainModule
import app.tenshu.drive.di.filesRepositoryModule
import app.tenshu.drive.di.platformClientModule
import app.tenshu.drive.di.tenshuClientModule
import app.tenshu.drive.di.viewModelsModule
import app.tenshu.drive.ui.App
import app.tenshu.drive.ui.common.addfileactions.AddFileActionsViewModel
import app.tenshu.drive.data.BackupFolderGrants
import app.tenshu.drive.data.BackupFolderPickResult
import app.tenshu.ingest.backup.BackupPreferences
import app.tenshu.ingest.backup.SyncedFolderController
import app.tenshu.ui.layout.TenshuWindowIcon
import app.tenshu.ui.layout.rememberPersistedWindowState
import app.tenshu.ui.theme.TenshuTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.test.setMain
import org.koin.core.context.GlobalContext
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.context.startKoin
import org.tenshu.core.common.app.OpenTargetInbox
import org.tenshu.core.common.storage.DesktopAppPaths
import org.tenshu.core.common.util.DesktopSavedStateRegistryOwner
import org.tenshu.core.common.util.DesktopViewModelStoreOwner
import app.tenshu.windows.WindowsFolderPicker
import app.tenshu.windows.WindowsUploadStartDirectory
import kotlinx.coroutines.withContext
import java.awt.FileDialog
import javax.swing.JOptionPane
import kotlin.system.exitProcess

private const val REMOVE_FINDER_DOMAIN_FLAG = "--remove-finder-domain"

private val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
private val isLinux = System.getProperty("os.name").orEmpty().startsWith("Linux", ignoreCase = true)

/** The folder the image picker last returned from, so it reopens there this session. */
private var lastImageDirectory: String? = null

/** Linux: a folder dialog is open. Read and written on the event thread only. */
private var linuxFolderPickerOpen = false

@OptIn(ExperimentalCoroutinesApi::class)
fun main(args: Array<String>) {
    // ⚠⚠ First, and on this thread: it decides the window class on Linux (LinuxWindowClass).
    LinuxWindowClass.claim()
    // The HEIC preview gate (`isImagePreviewSupported`) blocks on WIC's first probe; start it now, off this thread,
    // so the first HEIC opened finds the answer cached.
    warmImageCodecProbe()
    // The same for the video player's probe (Media Foundation's DLLs on Windows); the preview also asks it on its IO
    // context, so this only makes the first video open sooner.
    app.tenshu.ui.video.warmVideoPlaybackProbe()
    // A local reset's way in (scripts/reset-local-device-state.sh): the domain can only be
    // removed by a process this bundle is responsible for, so the script cannot do it itself.
    if (REMOVE_FINDER_DOMAIN_FLAG in args) {
        exitProcess(if (FinderIntegration.removeDomains()) 0 else 1)
    }
    Dispatchers.setMain(Dispatchers.Swing)
    val koin = startKoin {
        modules(
            platformClientModule,
            tenshuClientModule,
            domainModule,
            filesRepositoryModule(),
            viewModelsModule()
        )
    }.koin

    // Synced Folders on desktop: the resident Control daemon hosts the ingest
    // watcher itself (drive-synced-folders-phase2.md §4.2), so Drive-desktop only
    // *registers* its source (so Control knows which directories to watch) — it
    // must NOT run its own in-process drain, or it would double-scan alongside
    // Control's `FolderWatcher`. (Android keeps the full `start()`.)
    koin.get<SyncedFolderController>().startRegistrationOnly()
    // A removed share's decrypted temp files go even if the user never opens Shared again.
    koin.get<app.tenshu.drive.data.EndedSharesMonitor>().start()

    FinderIntegration.registerDomain()

    application {
        val windowState = rememberPersistedWindowState(
            key = "drive",
            storageDir = DesktopAppPaths.root()
        )
        Window(
            onCloseRequest = ::exitApplication,
            title = "Tenshu Drive",
            state = windowState
        ) {
            TenshuWindowIcon()
            // Linux: a file opened from the file manager (*Open in Tenshu Drive*, desktop-linux-file-manager.md §5.6)
            // arrives as a push, and nothing else can raise this window there: Control has no `open -b` to call.
            if (isLinux) {
                LaunchedEffect(Unit) {
                    GlobalContext.get().get<OpenTargetInbox>().targets.collect {
                        window.isVisible = true
                        window.toFront()
                    }
                }
            }
            val viewModelStoreOwner = remember { DesktopViewModelStoreOwner() }
            val savedStateRegistryOwner = remember { DesktopSavedStateRegistryOwner() }
            val scope = rememberCoroutineScope()
            CompositionLocalProvider(
                LocalViewModelStoreOwner provides viewModelStoreOwner,
                LocalSavedStateRegistryOwner provides savedStateRegistryOwner,
                LocalLifecycleOwner provides savedStateRegistryOwner,
            ) {
                val addFileActionsViewModel: AddFileActionsViewModel = koinViewModel()

                TenshuTheme {
                    UpgradedAppNotice(onExit = ::exitApplication) {
                        App(
                            // ⚠ Not `targets`: App's collector restarts whenever a Control wall lifts, and a
                            // replayed target would replace the back stack it kept across the wall.
                            openTargets = GlobalContext.get().get<OpenTargetInbox>().unhandledTargets,
                            fabViewModel = addFileActionsViewModel,
                            onUploadFile = { parentPath ->
                                val dialog =
                                    FileDialog(window, "Select Files to Upload", FileDialog.LOAD)
                                dialog.isMultipleMode = true
                                dialog.isVisible = true
                                // `files` is empty on cancel; each pick is its own upload.
                                dialog.files.forEach { picked ->
                                    scope.launch {
                                        addFileActionsViewModel.uploadFile(picked.absolutePath, parentPath)
                                    }
                                }
                            },
                            onUploadFolder = onUploadFolder@{ parentPath ->
                                if (isWindows) {
                                    scope.launch {
                                        val outcome = withContext(Dispatchers.IO) {
                                            WindowsFolderPicker.pickFolder(
                                                ownerWindowHandle = window.windowHandle,
                                                title = "Select Folder to Upload",
                                            )
                                        }
                                        when (outcome) {
                                            is WindowsFolderPicker.Outcome.Picked ->
                                                addFileActionsViewModel.uploadFolder(outcome.path, parentPath)
                                            WindowsFolderPicker.Outcome.Cancelled -> Unit
                                            WindowsFolderPicker.Outcome.Failed -> JOptionPane.showMessageDialog(
                                                window,
                                                "The folder picker could not be opened.",
                                                "Tenshu Drive",
                                                JOptionPane.ERROR_MESSAGE,
                                            )
                                        }
                                    }
                                    return@onUploadFolder
                                }
                                // ⚠ Linux: FileDialog has no folder mode there (see LinuxFolderPicker), so ask the
                                // portal, and fall back to Swing's directory chooser where there is none.
                                if (isLinux) {
                                    // ⚠ The portal's dialog is not modal to this window, so a second click
                                    // would open a second dialog and upload twice.
                                    if (linuxFolderPickerOpen) return@onUploadFolder
                                    linuxFolderPickerOpen = true
                                    scope.launch {
                                        try {
                                            val outcome = runInterruptible(Dispatchers.IO) {
                                                LinuxFolderPicker.pickFolder(title = "Select Folder to Upload")
                                            }
                                            val picked = when (outcome) {
                                                is LinuxFolderPicker.Outcome.Picked -> outcome.path
                                                LinuxFolderPicker.Outcome.Cancelled -> null
                                                // Nothing was shown: Swing's chooser is the only dialog.
                                                LinuxFolderPicker.Outcome.Unavailable -> pickFolderWithSwing(window)
                                                // The desktop's dialog was shown and failed: say so, never a second dialog.
                                                LinuxFolderPicker.Outcome.Failed -> {
                                                    JOptionPane.showMessageDialog(
                                                        window,
                                                        "The folder picker could not be opened.",
                                                        "Tenshu Drive",
                                                        JOptionPane.ERROR_MESSAGE,
                                                    )
                                                    null
                                                }
                                            }
                                            picked?.let { addFileActionsViewModel.uploadFolder(it, parentPath) }
                                        } finally {
                                            linuxFolderPickerOpen = false
                                        }
                                    }
                                    return@onUploadFolder
                                }
                                System.setProperty("apple.awt.fileDialogForDirectories", "true")
                                val dialog =
                                    FileDialog(window, "Select Folder to Upload", FileDialog.LOAD)
                                dialog.isVisible = true
                                val folder = dialog.file
                                val directory = dialog.directory
                                System.setProperty("apple.awt.fileDialogForDirectories", "false")

                                if (folder != null && directory != null) {
                                    val fullPath = java.io.File(directory, folder).absolutePath
                                    scope.launch {
                                        addFileActionsViewModel.uploadFolder(fullPath, parentPath)
                                    }
                                }
                            },
                            onAddBackupFolder = { report ->
                                scope.launch {
                                    when (val result = koin.get<BackupFolderGrants>().pick()) {
                                        is BackupFolderPickResult.Added -> {
                                            koin.get<BackupPreferences>().addGrantedBucketAndSelect(result.id)
                                            report(result)
                                        }
                                        BackupFolderPickResult.Cancelled,
                                        BackupFolderPickResult.Unavailable,
                                        BackupFolderPickResult.RefusedOwnDrive,
                                        BackupFolderPickResult.Failed -> report(result)
                                    }
                                }
                            },
                            onUploadImages = { parentPath ->
                                val dialog =
                                    FileDialog(window, "Select Images to Upload", FileDialog.LOAD)
                                if (isWindows) {
                                    dialog.directory = WindowsUploadStartDirectory.resolve(
                                        lastUsed = lastImageDirectory,
                                        home = System.getProperty("user.home"),
                                    )
                                }
                                dialog.setFilenameFilter { _, name ->
                                    val lower = name.lowercase()
                                    lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(
                                        ".png"
                                    ) || lower.endsWith(
                                        ".webp"
                                    ) || lower.endsWith(".heic")
                                }
                                dialog.isMultipleMode = true
                                dialog.isVisible = true
                                if (dialog.files.isNotEmpty()) lastImageDirectory = dialog.directory
                                dialog.files.forEach { picked ->
                                    scope.launch {
                                        addFileActionsViewModel.uploadFile(picked.absolutePath, parentPath)
                                    }
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}

/**
 * Swing's directory chooser: Linux's fallback where the portal cannot pick a folder
 * ([LinuxFolderPicker.Outcome.Unavailable] or [LinuxFolderPicker.Outcome.Failed]). Not the desktop's own
 * dialog, but it returns a folder, which AWT's FileDialog on Linux never does. On the event thread.
 */
private fun pickFolderWithSwing(owner: java.awt.Component): String? {
    val chooser = javax.swing.JFileChooser(System.getProperty("user.home")).apply {
        dialogTitle = "Select Folder to Upload"
        fileSelectionMode = javax.swing.JFileChooser.DIRECTORIES_ONLY
        isAcceptAllFileFilterUsed = false
    }
    return if (chooser.showOpenDialog(owner) == javax.swing.JFileChooser.APPROVE_OPTION) {
        chooser.selectedFile?.absolutePath
    } else {
        null
    }
}
