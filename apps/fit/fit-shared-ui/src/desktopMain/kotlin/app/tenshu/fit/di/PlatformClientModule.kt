package app.tenshu.fit.di

import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.module
import org.tenshu.core.common.app.OpenTargetInbox
import org.tenshu.core.common.app.wireClientPushDispatch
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
 * Desktop platform half of Fit's best-effort region client — connects to Control-desktop's UDS
 * (`UnixSocketTaskTransport`). Control-desktop must be running for real regions; when it isn't, the
 * socket connect fails silently (`bind()` swallows the `ConnectException`) and region ops return
 * failures → the workout route keeps the bundled demo (desktop renders the schematic route anyway).
 * Fit still launches standalone.
 */
val platformClientModule: Module = module {
    // Settings topics (control-settings-topics.md): where this platform routes them.
    includes(org.tenshu.core.common.app.settingsTopicOpenerModule)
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
        // ⚠⚠ Not the inline form: a cross-app open is an UNSOLICITED composite (TT-3).
        // ⚠⚠ Providers, not instances — resolving the dispatcher here closes a DI cycle.
        executor.wireClientPushDispatch(
            streams = { get<StreamElementDispatcher>() },
            openTargets = { get<OpenTargetInbox>() },
        )
        executor
    }

    single<List<ModuleConfiguration>>(named("platformSchemaConfigs")) { emptyList() }

    // ⚠⚠ No `RegionBundleStager` on the desktop: an installed region is read in place through Control,
    // never copied into the app (`maps-region-delivery.md` §7.2). A copy an older build staged under
    // `fit/map-regions` is no longer read.

    single<TenshuClient>(named("platformTenshuClient")) {
        DefaultTenshuClient(get()).apply { init() }
    }
}
