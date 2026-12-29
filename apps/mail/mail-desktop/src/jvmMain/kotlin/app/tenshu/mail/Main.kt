package app.tenshu.mail

import app.tenshu.ui.feedback.UpgradedAppNotice
import app.tenshu.ui.window.LinuxWindowClass
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.savedstate.compose.LocalSavedStateRegistryOwner
import app.tenshu.mail.di.MAIL_RECEIVING_DOMAIN
import app.tenshu.mail.di.mailClientModule
import app.tenshu.mail.di.mailModules
import app.tenshu.mail.di.platformClientModule
import app.tenshu.mail.ui.App
import app.tenshu.ui.layout.TenshuWindowIcon
import app.tenshu.ui.layout.rememberPersistedWindowState
import app.tenshu.ui.theme.TenshuTheme
import org.koin.core.context.startKoin
import org.koin.core.qualifier.named
import org.koin.dsl.module
import org.tenshu.core.common.storage.DesktopAppPaths
import org.tenshu.core.common.util.DesktopSavedStateRegistryOwner
import org.tenshu.core.common.util.DesktopViewModelStoreOwner

// Mail desktop entry point (docs/proposals/mail-private-email-service.md §3.9). Desktop has no Android
// ViewModelStore / SavedState infra, so we provide them manually (same shims as
// :maps-desktop) before wrapping in TenshuTheme { App() }.
/**
 * The domain the receiving dialog offers, when a build or run names one: the local stack's mail
 * server hands out `tenshu.example` (`TENSHU_MAIL_DOMAIN`, or `-Dtenshu.mailDomain`). Unset: `tenshu.me`.
 */
private fun receivingDomainModule() = module {
    (System.getenv("TENSHU_MAIL_DOMAIN")?.takeIf { it.isNotBlank() } ?: System.getProperty("tenshu.mailDomain")?.takeIf { it.isNotBlank() })
        ?.let { domain -> single(named(MAIL_RECEIVING_DOMAIN)) { domain.trim().lowercase() } }
}

fun main() {
    // ⚠⚠ First, and on this thread: it decides the window class on Linux (LinuxWindowClass).
    LinuxWindowClass.claim()
    // The client graph (IPC to Control-desktop over UDS) + the app modules. Requires the
    // Control desktop app to be running, like Drive-desktop and Maps-desktop; when it is
    // not, the shell's reachability banner says so rather than showing an empty list.
    startKoin {
        modules(listOf(mailClientModule, platformClientModule) + mailModules() + receivingDomainModule())
    }

    application {
        // ⚠ The shared rule, not Compose's bare 800 × 600: a first launch sized to the screen, then
        // whatever the user sets, remembered — as every other Tenshu desktop app does.
        val windowState = rememberPersistedWindowState(
            key = "mail",
            storageDir = DesktopAppPaths.root(),
        )
        // ⚠ Closing the window asks the app first: an open composer saves what was written, and
        // the window stays if it cannot.
        var exitRequested by remember { mutableStateOf(false) }
        Window(
            onCloseRequest = { exitRequested = true },
            title = "Tenshu Mail",
            state = windowState,
        ) {
            TenshuWindowIcon()
            val viewModelStoreOwner = remember { DesktopViewModelStoreOwner() }
            val savedStateRegistryOwner = remember { DesktopSavedStateRegistryOwner() }
            CompositionLocalProvider(
                LocalViewModelStoreOwner provides viewModelStoreOwner,
                LocalSavedStateRegistryOwner provides savedStateRegistryOwner,
                LocalLifecycleOwner provides savedStateRegistryOwner,
            ) {
                TenshuTheme {
                    UpgradedAppNotice(onExit = { exitRequested = true }) {
                        App(
                            exitRequested = exitRequested,
                            onExit = ::exitApplication,
                            onExitRefused = { exitRequested = false },
                        )
                    }
                }
            }
        }
    }
}
