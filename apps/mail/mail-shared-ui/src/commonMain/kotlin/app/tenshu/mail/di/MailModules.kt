package app.tenshu.mail.di

import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.data.TenshuMailRepository
import app.tenshu.mail.data.mailControlReachability
import app.tenshu.mail.ui.ComposeViewModel
import app.tenshu.mail.ui.ConversationViewModel
import app.tenshu.mail.ui.MailReply
import app.tenshu.mail.ui.InMemoryMailRecentSearches
import app.tenshu.mail.ui.MailRecentSearches
import app.tenshu.mail.ui.MailSearchViewModel
import app.tenshu.mail.ui.MailboxViewModel
import app.tenshu.reachability.MutableSchemaSkewSource
import app.tenshu.reachability.RealmProbe
import app.tenshu.reachability.realmPresence
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.koin.core.module.Module
import org.koin.core.module.dsl.viewModel
import org.koin.core.qualifier.named
import org.koin.dsl.module
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.get
import org.tenshu.mail.common.MailAddressRules
import org.tenshu.sync.client.syncService
import org.tenshu.sync.getSyncStatus
import org.tenshu.sync.getUnlockStatus

fun mailModules(): List<Module> = listOf(mailRepositoryModule(), mailViewModelsModule())

fun mailRepositoryModule(): Module = module {
    single { CoroutineScope(SupervisorJob() + Dispatchers.Default) }

    single { MutableSchemaSkewSource() }

    single {
        mailControlReachability(
            get<TenshuClient>(),
            probeScope = get(),
            schemaSkew = get<MutableSchemaSkewSource>().flow,
            schemaFence = get<MutableSchemaSkewSource>().fence,
            schemaHold = get<MutableSchemaSkewSource>().hold,
            proxyHost = get<MutableSchemaSkewSource>().host,
            controlHasRealm = RealmProbe.Wired(get<TenshuClient>().let { client ->
                {
                    realmPresence(
                        isLocked = client.syncService.getUnlockStatus().get().isLocked.get(),
                        ownerId = client.syncService.getSyncStatus().get().ownerId?.get(),
                    )
                }
            }),
        )
    }

    // The receiving domain is `tenshu.me` unless the shell binds MAIL_RECEIVING_DOMAIN (a local-stack build).
    single<MailRepository> {
        TenshuMailRepository(
            client = get(),
            receivingDomain = getOrNull<String>(named(MAIL_RECEIVING_DOMAIN)) ?: MailAddressRules.DEFAULT_DOMAIN,
        )
    }
}

/** The Koin name a shell binds another receiving domain under; see `TenshuMailRepository.receivingDomain`. */
const val MAIL_RECEIVING_DOMAIN = "mailReceivingDomain"

fun mailViewModelsModule(): Module = module {
    viewModel { MailboxViewModel(repository = get()) }

    // A platform's store keeps them on this device; without one they last for the run.
    viewModel { MailSearchViewModel(repository = get(), recent = getOrNull<MailRecentSearches>() ?: InMemoryMailRecentSearches()) }

    viewModel { (threadId: String, folder: String, label: String?) ->
        ConversationViewModel(repository = get(), threadId = threadId, folder = folder, label = label)
    }

    viewModel { (draftId: String?, reply: MailReply?) -> ComposeViewModel(repository = get(), draftId = draftId, reply = reply) }
}
