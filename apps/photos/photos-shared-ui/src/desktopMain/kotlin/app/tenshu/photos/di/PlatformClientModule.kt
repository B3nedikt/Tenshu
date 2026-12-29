package app.tenshu.photos.di

import app.tenshu.outbox.FileOutboxStore
import app.tenshu.photos.ui.screens.collections.CollectionsSnapshotStore
import app.tenshu.photos.ui.screens.collections.JsonCollectionsSnapshotStore
import java.io.File
import org.koin.core.module.Module
import org.tenshu.core.common.storage.DesktopAppPaths
import org.koin.core.qualifier.named
import org.koin.dsl.module
import org.tenshu.core.StreamElement
import org.tenshu.core.StreamElementDispatcher
import org.tenshu.core.common.DefaultTenshuClient
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.module.ModuleConfiguration
import org.tenshu.core.common.request.RemoteTaskExecutor
import org.tenshu.core.common.transport.RemoteBinaryTaskExecutor
import org.tenshu.core.common.transport.TaskTransport
import app.tenshu.ui.ipc.ControlServerCheck

/**
 * Desktop platform half of Photos' client graph — connects to Control-desktop's UDS
 * (`UnixSocketTaskTransport`, the shared `SocketPathResolver` `ipc.sock`).
 *
 * Requires the Control desktop app to be running, like every other desktop shell here. When it is
 * not, the feed's `Unreachable` state is what says so — never an empty grid.
 */
val platformClientModule: Module = module {
    // Settings topics (control-settings-topics.md): where this platform routes them.
    includes(org.tenshu.core.common.app.settingsTopicOpenerModule)
    // Settings topics (control-settings-topics.md ST-2). ⚠ macOS only: Control on Windows routes no
    // topic yet, and a button that can only answer "open it yourself" is worse than none. Control
    // launches and raises itself on desktop, so there is never a ticket to fire.
    if (System.getProperty("os.name").orEmpty().startsWith("Mac", ignoreCase = true)) {
        single<app.tenshu.photos.ui.setup.ModelSetupOpener> {
            app.tenshu.photos.ui.setup.ModelSetupOpener.overControl(
                client = get(),
                performLaunch = org.tenshu.core.common.app.LaunchPerformer { false },
            )
        }
    }
    single<TaskTransport> {
        ControlServerCheck.transport(get())
    }

    single<RemoteTaskExecutor> {
        val executor = RemoteBinaryTaskExecutor(
            serializer = get(),
            parser = get(),
            transport = get(),
            context = get(),
        )
        executor.streamElementHandler = { element ->
            if (element is StreamElement<*>) {
                get<StreamElementDispatcher>().dispatchElement(element)
            }
        }
        executor
    }

    // The places map's regions (`photos-places-map.md` PM-3): desktop only, so the Android graph and APK
    // are unchanged until the phone layout (PM-4). Control hosts the map-region proxy and there is no
    // per-app service allowlist, so registering the client half meets a proxy that already knows it.
    single<List<ModuleConfiguration>>(named("platformSchemaConfigs")) {
        listOf(
            org.tenshu.mapregion.common.mapRegionServiceCommonModule,
            org.tenshu.mapregion.client.mapRegionServiceClientModule,
        )
    }

    // ⚠⚠ The stream half is asked only after the user moves the map (§5); the installed half reads
    // regions already on this device. ⚠⚠ No stager: an installed region is read in place through Control,
    // never copied into Photos (`maps-region-delivery.md` §7.2). A copy staged by an older build, under
    // `photos/map-regions`, is no longer read.
    single<app.tenshu.photos.ui.screens.places.PlacesMapTiles> {
        TerminusPlacesMapTiles(app.tenshu.mapregion.app.RegionTerminus(get<TenshuClient>(), stager = null))
    }

    // *Apple Maps* for the places map (`photos-feature-onboarding.md` §21, AP-2): macOS only, and only in a
    // build that carries the map bridge, so the row never promises a map this build cannot draw. Windows and
    // Linux never get it (AP-D2). ⚠⚠ Device-local, in this app's own Preferences node, never a Control
    // preference (D3). Binding it reads no native code: the bridge loads only when a map is created.
    if (placesAppleMapsHere(System.getProperty("os.name").orEmpty(), app.tenshu.ui.map.applePlacesMapAvailable())) {
        single<app.tenshu.photos.settings.PlacesAppleMapsSettings> { app.tenshu.photos.settings.MacPlacesAppleMaps() }
    }

    // §36 step 2: the last Collections tab drawn, kept in Photos' own data directory — never read
    // through Control, which is exactly what is slow when this is needed.
    single<CollectionsSnapshotStore> {
        JsonCollectionsSnapshotStore(
            FileOutboxStore(File(DesktopAppPaths.dataDir("app.tenshu.photos.desktop"), JsonCollectionsSnapshotStore.DIRECTORY)),
        )
    }

    single<TenshuClient>(named("platformTenshuClient")) {
        DefaultTenshuClient(get()).apply { init() }
    }
}

/** Whether this desktop offers Apple Maps for the places map: macOS with the map bridge in the build. */
internal fun placesAppleMapsHere(osName: String, bridgeInBuild: Boolean): Boolean =
    osName.startsWith("Mac", ignoreCase = true) && bridgeInBuild
