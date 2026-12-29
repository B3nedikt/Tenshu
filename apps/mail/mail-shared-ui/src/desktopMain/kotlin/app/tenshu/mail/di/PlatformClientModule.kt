package app.tenshu.mail.di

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
 * Desktop platform half of Mail's client graph: connects to Control-desktop's UDS
 * (`UnixSocketTaskTransport`, the shared `SocketPathResolver` `ipc.sock`). Requires the
 * Control desktop app to be running (like every desktop app); when it is not,
 * the reachability banner is what says so.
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

    single<app.tenshu.mail.ui.MailFiles> { app.tenshu.mail.ui.DesktopMailFiles() }
    single<app.tenshu.mail.ui.MailImages> { app.tenshu.mail.ui.DesktopMailImages() }
    single<app.tenshu.mail.ui.MailRecentSearches> { app.tenshu.mail.ui.DesktopMailRecentSearches() }

    single<TenshuClient>(named("platformTenshuClient")) {
        DefaultTenshuClient(get()).apply { init() }
    }
}
