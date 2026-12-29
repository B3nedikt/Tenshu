package app.tenshu.maps

import app.tenshu.ui.feedback.UpgradedAppNotice
import app.tenshu.ui.window.LinuxWindowClass
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.savedstate.compose.LocalSavedStateRegistryOwner
import app.tenshu.maps.di.mapsClientModule
import app.tenshu.maps.di.mapsModules
import app.tenshu.maps.di.platformClientModule
import app.tenshu.maps.ui.App
import app.tenshu.ui.layout.TenshuWindowIcon
import app.tenshu.ui.layout.rememberPersistedWindowState
import app.tenshu.ui.map.LocalBasemapWindow
import app.tenshu.ui.map.installDesktopDiagnostics
import app.tenshu.ui.theme.TenshuTheme
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.tenshu.core.common.app.OpenTargetInbox
import org.tenshu.core.common.storage.DesktopAppPaths
import org.tenshu.core.common.util.DesktopSavedStateRegistryOwner
import org.tenshu.core.common.util.DesktopViewModelStoreOwner

// Maps desktop entry point (docs/proposals/maps-app.md §6 Ph0). Desktop has no Android
// ViewModelStore / SavedState infra, so we provide them manually (same shims as
// :timeline-desktop) before wrapping in TenshuTheme { App(openTargets = GlobalContext.get().get<OpenTargetInbox>().unhandledTargets) } — ready for the Ph3 VMs.
fun main() {
    // ⚠⚠ First, and on this thread: it decides the window class on Linux (LinuxWindowClass).
    LinuxWindowClass.claim()
    installDesktopDiagnostics()
    // The client graph (IPC to Control-desktop over UDS) + the app modules. Requires the Control
    // desktop app running (like Drive-desktop) so the region picker reaches the real service (D6).
    startKoin {
        modules(listOf(mapsClientModule, platformClientModule) + mapsModules())
    }

    application {
        // ⚠ The shared rule, not Compose's bare 800 × 600: a first launch sized to the screen, then
        // whatever the user sets, remembered — as every other Tenshu desktop app does.
        val windowState = rememberPersistedWindowState(
            key = "maps",
            storageDir = DesktopAppPaths.root(),
        )
        Window(
            onCloseRequest = ::exitApplication,
            title = "Tenshu Maps",
            state = windowState,
        ) {
            TenshuWindowIcon()
            val viewModelStoreOwner = remember { DesktopViewModelStoreOwner() }
            val savedStateRegistryOwner = remember { DesktopSavedStateRegistryOwner() }
            CompositionLocalProvider(
                LocalViewModelStoreOwner provides viewModelStoreOwner,
                LocalSavedStateRegistryOwner provides savedStateRegistryOwner,
                LocalLifecycleOwner provides savedStateRegistryOwner,
                LocalBasemapWindow provides window,
            ) {
                TenshuTheme {
                    UpgradedAppNotice(onExit = ::exitApplication) {
                        // ⚠⚠ The whole receiving half (`control-cross-app-open.md` §5n). ⚠ Not `targets`:
                        // App's collector restarts whenever a Control wall lifts, and a replayed target
                        // would replace the back stack it kept across the wall.
                        App(openTargets = GlobalContext.get().get<OpenTargetInbox>().unhandledTargets)
                    }
                }
            }
        }
    }
}
