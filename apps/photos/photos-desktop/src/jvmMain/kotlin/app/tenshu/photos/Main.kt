package app.tenshu.photos

import app.tenshu.ui.feedback.UpgradedAppNotice
import app.tenshu.ui.window.LinuxWindowClass
import androidx.compose.runtime.CompositionLocalProvider
import app.tenshu.ui.map.LocalBasemapWindow
import androidx.compose.runtime.remember
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.savedstate.compose.LocalSavedStateRegistryOwner
import app.tenshu.photos.di.photosClientModule
import app.tenshu.photos.di.photosModules
import app.tenshu.photos.di.platformClientModule
import app.tenshu.photos.ui.App
import app.tenshu.ui.layout.TenshuWindowIcon
import app.tenshu.ui.layout.rememberPersistedWindowState
import app.tenshu.ui.theme.TenshuTheme
import org.koin.core.context.startKoin
import org.tenshu.core.common.storage.DesktopAppPaths
import org.tenshu.core.common.util.DesktopSavedStateRegistryOwner
import org.tenshu.core.common.util.DesktopViewModelStoreOwner
import app.tenshu.diagnostics.FileDiagnosticSink
import app.tenshu.diagnostics.LogLevel
import app.tenshu.photos.ui.screens.feed.MotionTrace
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Photos desktop entry point (`docs/proposals/photos-app.md` PH-1).
 *
 * Desktop has no Android ViewModelStore / SavedState infrastructure, so the shims go in manually —
 * the same ones `:contacts-desktop` and `:maps-desktop` use — before `TenshuTheme { App() }`.
 *
 * Requires Control-desktop to be running, like every other desktop shell here: the feed is a read
 * against its proxy. When it is not, the feed's `Unreachable` state says so rather than showing an
 * empty grid.
 */
fun main() {
    // ⚠⚠ First, and on this thread: it decides the window class on Linux (LinuxWindowClass).
    LinuxWindowClass.claim()
    // The viewer asks whether a video can play while its view model is built (`ViewerVideoSupport.canPlay`); on
    // Windows the first answer loads Media Foundation's DLLs. Start it now, off this thread.
    app.tenshu.ui.video.warmVideoPlaybackProbe()
    installMotionLog()
    // The map's own log, as Fit, Maps and Timeline keep (`desktop-basemap-renderer.md` §7): the engine's events and
    // why the places map did not draw (`photos-places-map.md` §6.1a), in `~/.tenshu/logs/<app>/diagnostics.log`.
    app.tenshu.ui.map.installDesktopDiagnostics()
    startKoin {
        modules(listOf(photosClientModule, platformClientModule) + photosModules())
    }

    application {
        // ⚠ Size and place survive a relaunch, as in Drive and Control. A photo grid is the app
        // where this matters most: the column count follows the window's width.
        val windowState = rememberPersistedWindowState(
            key = "photos",
            storageDir = DesktopAppPaths.root(),
        )
        Window(
            onCloseRequest = ::exitApplication,
            title = "Tenshu Photos",
            state = windowState,
        ) {
            TenshuWindowIcon()
            val viewModelStoreOwner = remember { DesktopViewModelStoreOwner() }
            val savedStateRegistryOwner = remember { DesktopSavedStateRegistryOwner() }
            CompositionLocalProvider(
                LocalViewModelStoreOwner provides viewModelStoreOwner,
                LocalSavedStateRegistryOwner provides savedStateRegistryOwner,
                LocalLifecycleOwner provides savedStateRegistryOwner,
                // The places map's live renderer presents into this window (`photos-places-map.md` PM-3).
                LocalBasemapWindow provides window,
            ) {
                TenshuTheme {
                    UpgradedAppNotice(onExit = ::exitApplication) {
                        val fixture = placesFixture()
                        if (fixture != null) {
                            app.tenshu.photos.ui.screens.places.PlacesMapFixture(
                                settings = remember { org.koin.core.context.GlobalContext.get().getOrNull<app.tenshu.photos.settings.PlacesAppleMapsSettings>() },
                                sheet = fixture == "sheet",
                            )
                        } else {
                            App()
                        }
                    }
                }
            }
        }
    }
}

/**
 * `TENSHU_PHOTOS_PLACES_FIXTURE=map` (or `sheet`) opens the places map on a fixed library instead of the
 * app (`PlacesMapFixture`), for looking at it with no Control running. ⚠ A dev run only: a packaged app
 * never sets `tenshu.release=false`, so it ignores the variable.
 */
private fun placesFixture(): String? =
    System.getenv("TENSHU_PHOTOS_PLACES_FIXTURE")?.takeIf { System.getProperty("tenshu.release") == "false" }

/**
 * The grid's motion log (`photos-video-support.md` §17.7): one line per step, from the clip asked for
 * to the turn handed over, in `diagnostics/motion.log` under Photos' own data directory — Control's
 * file of the same name carries the mint. ⚠ A packaged app has no console, so without this the
 * Photos half of "the tile does not move" left no evidence at all.
 */
private fun installMotionLog() {
    val file = File(DesktopAppPaths.dataDir(PHOTOS_PACKAGE_NAME), "diagnostics/motion.log")
    val sink = FileDiagnosticSink(file)
    // ⚠ Written on a thread of its own: most lines come from the UI thread (the rotation runs on
    // `Main.immediate`, the player in composition), and `FileDiagnosticSink` rewrites the whole file
    // per line to keep its cap. One thread keeps the lines in order.
    // ⚠⚠ Bounded, dropping when backed up: each line is a whole-file rewrite, so a burst (a fast scroll
    // past many videos) must cost a few lost diagnostics lines, never an unbounded queue in the heap.
    val writer = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(MOTION_LOG_QUEUE),
        { task -> Thread(task, "photos-motion-log").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardPolicy(),
    )
    MotionTrace.install { line -> writer.execute { sink.append(LogLevel.INFO, "motion", line, null) } }
    MotionTrace.line { "Photos started (${System.getProperty("java.version")}), motion log at ${file.absolutePath}" }
}

/** Lines the motion log holds back while it writes; past it new lines are dropped. */
private const val MOTION_LOG_QUEUE = 64

/** Photos' data directory name — the same one its outbox store uses (`PlatformClientModule`). */
private const val PHOTOS_PACKAGE_NAME = "app.tenshu.photos.desktop"
