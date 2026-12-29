package app.tenshu.mail.di

import org.tenshu.mail.MailService
import app.tenshu.reachability.MutableSchemaSkewSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import org.koin.core.qualifier.named
import org.koin.dsl.module
import org.tenshu.contact.client.contactServiceClientModule
import org.tenshu.contact.common.contactServiceCommonModule
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.app.OpenTargetInbox
import org.tenshu.core.common.app.wireSchemaAnnounce
import org.tenshu.core.common.createRemoteTenshuEnvironment
import org.tenshu.core.common.di.coreCommonModule
import org.tenshu.core.common.module.ModuleConfiguration
import org.tenshu.core.common.proxy.SchemaRegistry
import org.tenshu.core.common.request.RemoteTaskExecutor
import org.tenshu.core.common.request.TaskExecutor
import org.tenshu.mail.client.mailServiceClientModule
import org.tenshu.mail.common.mailServiceCommonModule
import org.tenshu.sync.client.runtimeIdentity
import org.tenshu.sync.client.heldServices
import org.tenshu.sync.client.schemaFence
import org.tenshu.sync.client.syncService
import org.tenshu.sync.client.syncServiceClientModule
import org.tenshu.sync.common.syncServiceCommonModule
import org.tenshu.sync.fencedServices
import org.tenshu.sync.isControlHosted

/** The app id Mail announces itself to Control under; `BundledAppManifestSource.MAIL_APP_ID`. */
const val MAIL_APP_ID = "app.tenshu.mail"

/**
 * Every schema Mail speaks. ⚠ This list is what Mail **announces** to Control, so a service read
 * here and missing from it is a service Control refuses to serve (`MailClientGraphTest`).
 */
val mailSchemaConfigs: List<ModuleConfiguration> = listOf(
    mailServiceCommonModule,
    mailServiceClientModule,
    // Mail is addressed to contacts, and shows their names.
    contactServiceCommonModule,
    contactServiceClientModule,
    syncServiceCommonModule,
    syncServiceClientModule,
    org.tenshu.storage.common.storageServiceCommonModule,
    org.tenshu.storage.client.storageServiceClientModule,
    // Which contacts' remote images load without asking (`MailPreferences`).
    org.tenshu.preference.common.preferenceServiceCommonModule,
    org.tenshu.preference.client.preferenceServiceClientModule,
)

val mailClientModule = module {

    single { OpenTargetInbox() }

    includes(coreCommonModule())

    single<List<ModuleConfiguration>>(named("coreSchemaConfigs")) {
        mailSchemaConfigs + (getOrNull<List<ModuleConfiguration>>(named("platformSchemaConfigs")) ?: emptyList())
    }

    single<TaskExecutor> { get<RemoteTaskExecutor>() }

    single {
        createRemoteTenshuEnvironment(
            tContext = get(),
            remoteTaskExecutor = get<RemoteTaskExecutor>(),
            schemaRegistry = get(),
        )
    }

    single<TenshuClient> {
        get<TenshuClient>(named("platformTenshuClient")).also { client ->
            val announcer = wireSchemaAnnounce(
                client = client,
                executor = get<RemoteTaskExecutor>(),
                appId = MAIL_APP_ID,
                tContext = get(),
                schemaProvider = get<SchemaRegistry>(),
                launchScope = CoroutineScope(Dispatchers.Default),
            )
            get<MutableSchemaSkewSource>().bind(announcer, get<CoroutineScope>())
            get<MutableSchemaSkewSource>().bindHost(
                client.syncService.runtimeIdentity().map { it.isControlHosted() },
                get<CoroutineScope>(),
            )
            get<MutableSchemaSkewSource>().bindFence(
                client.syncService.schemaFence().map { it?.fencedServices() ?: emptyList() },
                get<CoroutineScope>(),
            )
            get<MutableSchemaSkewSource>().bindHold(
                // The services this app's banner speaks for, not every one it reads.
                client.syncService.heldServices(listOf(MailService.ID)),
                get<CoroutineScope>(),
            )
        }
    }
}
