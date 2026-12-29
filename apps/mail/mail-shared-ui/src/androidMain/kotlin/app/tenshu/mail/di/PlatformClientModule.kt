package app.tenshu.mail.di

import android.app.Application
import app.tenshu.mail.ui.AndroidMailFiles
import app.tenshu.mail.ui.AndroidMailImages
import app.tenshu.mail.ui.MailFiles
import app.tenshu.mail.ui.MailImages
import app.tenshu.mail.ui.AndroidMailRecentSearches
import app.tenshu.mail.ui.MailRecentSearches
import org.koin.core.context.GlobalContext
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.module
import org.tenshu.core.StreamElementDispatcher
import org.tenshu.core.common.AndroidTenshuClient
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.app.OpenTargetInbox
import org.tenshu.core.common.app.wireClientPushDispatch
import org.tenshu.core.common.module.ModuleConfiguration
import org.tenshu.core.common.module.coreCommonAndroidModule
import org.tenshu.core.common.request.RemoteTaskExecutor
import org.tenshu.core.common.transport.BinderTaskTransport
import org.tenshu.core.common.transport.RemoteBinaryTaskExecutor
import org.tenshu.core.common.transport.TaskTransport
import org.tenshu.core.core.TComponent
import org.tenshu.files.util.ParcelFileDescriptorCache
import org.tenshu.files.util.SharedMemoryCache

/**
 * Android platform half of Mail's client graph: binds to Control's `IProxyInterface` over Binder
 * (`BinderTaskTransport`) and hosts `ClientCallbackService` for the reverse push channel (declared
 * in `:mail-android`'s manifest).
 *
 * ⚠⚠ `platformSchemaConfigs` carries the OOB byte-array carriers, and Mail is not optional about
 * them: a long or HTML body and every attachment are byte-carrying properties, which cross Binder
 * as a `FileByteArray` / `InMemoryByteArray`. A client that has not registered them parses none of
 * them: Fit shipped without them and every routed read came back absent, with no error anywhere.
 */
val platformClientModule: Module = module {
    // Settings topics (control-settings-topics.md): where this platform routes them.
    includes(org.tenshu.core.common.app.settingsTopicOpenerModule)
    single { ParcelFileDescriptorCache() }
    single { SharedMemoryCache() }
    single<TComponent>(named(ParcelFileDescriptorCache.ID)) { get<ParcelFileDescriptorCache>() }
    single<TComponent>(named(SharedMemoryCache.ID)) { get<SharedMemoryCache>() }

    single<TaskTransport> {
        val application = GlobalContext.get().get<Application>()
        BinderTaskTransport(application, get(), get())
    }

    single<RemoteTaskExecutor> {
        val executor = RemoteBinaryTaskExecutor(
            serializer = get(),
            parser = get(),
            transport = get(),
            context = get(),
        )
        // ⚠⚠ Not the inline form: a cross-app open is an UNSOLICITED composite (TT-3).
        // ⚠⚠ Providers, not instances: resolving the dispatcher here closes a DI cycle.
        executor.wireClientPushDispatch(
            streams = { get<StreamElementDispatcher>() },
            openTargets = { get<OpenTargetInbox>() },
        )
        executor
    }

    single<List<ModuleConfiguration>>(named("platformSchemaConfigs")) {
        listOf(coreCommonAndroidModule(fileDescriptorCache = get(), sharedMemoryCache = get()))
    }

    // ⚠ One instance behind both names: `MainActivity` attaches the activity it opens the system
    // pickers from to the same object the panes call.
    single { AndroidMailFiles(GlobalContext.get().get<Application>()) }
    single<MailFiles> { get<AndroidMailFiles>() }
    single<MailImages> { AndroidMailImages() }
    single<MailRecentSearches> { AndroidMailRecentSearches(GlobalContext.get().get<Application>()) }

    single<TenshuClient>(named("platformTenshuClient")) {
        AndroidTenshuClient(get()).apply { init() }
    }
}
