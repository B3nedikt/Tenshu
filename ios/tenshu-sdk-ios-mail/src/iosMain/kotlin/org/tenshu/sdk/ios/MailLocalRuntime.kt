package org.tenshu.sdk.ios

import org.tenshu.mail.MailService
import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.data.TenshuMailRepository
import app.tenshu.mail.data.mailControlReachability
import app.tenshu.mail.model.MailResult
import app.tenshu.reachability.ControlReachability
import app.tenshu.reachability.MutableSchemaSkewSource
import app.tenshu.reachability.RealmProbe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.map
import org.koin.core.Koin
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.delegate.SecureStorageDelegate
import org.tenshu.core.common.epc.RealmKeyMaterial
import org.tenshu.core.common.epc.RealmKeyMaterialBridge
import org.tenshu.sync.client.runtimeIdentity
import org.tenshu.sync.client.syncService
import org.tenshu.sync.common.SyncManager
import org.tenshu.sync.isControlHosted

/**
 * The route-1 **in-process** Mail runtime (`mail-private-email-service.md` §3.9 *The iOS app*), the
 * Mail twin of [ContactsLocalRuntime] / [CalendarLocalRuntime] over the [FirstPartyLocalRuntime]
 * substrate (`ios-first-party-route-1-migration.md`).
 *
 * It runs the production proxy graph in Mail's own process over the shared App-Group replica
 * Control writes. Like Calendar and Contacts, Mail is **born** on route 1: there is no EPC tier.
 *
 * ⚠ **No new service wiring.** `:mail-service` is already hosted by the route-1 graph
 * (`initMailService` and the mail mergers in the iOS `PlatformProxyModule`), and so are the
 * contact and preference services Mail reads names and settings from. That is what keeps this
 * file thin. ⚠ So is `MailSyncTick`: when a build sets a mail server, the graph's sync cycle
 * already runs `SyncMail` in whichever process is running it, this one included (§3.10 D15).
 *
 * ⚠⚠ **No notification presenter.** Mail posts nothing on iOS yet: per-folder notification
 * (`notify`) is stored and read by nothing (§3.9 *Owed*), so this runtime takes the graph's no-op
 * presenter, as Contacts does.
 *
 * Whole-blob key custody (migration proposal §4 → **C**): first-party apps are realm co-owners on
 * iOS route 1.
 */
object MailLocalRuntime {

    /** Mail's client id for the in-process `LocalClientConnection` (route-1, not Control's). */
    const val MAIL_CLIENT_ID: String = "app.tenshu.mail.ios"

    /** Mail's per-app Keychain bucket — the assembly's delegate and [deprovision] hit the same items. */
    private const val SECURE_STORAGE_SERVICE = "app.tenshu.mail.ios.secure-storage"

    /** The app-agnostic route-1 substrate (assembly + adopt + lifecycle), configured for Mail. */
    private val runtime = FirstPartyLocalRuntime(
        FirstPartyLocalRuntime.Config(
            clientId = MAIL_CLIENT_ID,
            secureStorageService = SECURE_STORAGE_SERVICE,
            heldServicesShown = listOf(MailService.ID),
        ),
    )

    /** One assembled runtime: the Koin graph plus the repository built over its client. */
    class Assembly internal constructor(
        internal val koin: Koin,
        val tenshuClient: TenshuClient,
        val mailRepository: MailRepository,
        internal val reachability: ControlReachability,
        internal val reachScope: CoroutineScope,
    )

    private var installed: Assembly? = null

    /** Whether [install] has run. */
    fun isInstalled(): Boolean = installed != null

    /**
     * The shipping gate probe: whether Control has provisioned the route-1 key material into the
     * shared Keychain. `MailIosApp` routes on it.
     */
    fun isProvisioned(): Boolean = runtime.isProvisioned()

    /**
     * `ios-standalone-first-launch.md` §4.4: set this phone's realm up in this app, with no Control.
     * Before [install].
     */
    suspend fun setUpStandalone(): StandaloneOutcome =
        StandaloneCustodian.production(runtime, relayBaseUrl = devRelayOverride()).setUp()

    /**
     * Assemble a runtime without touching the global surface — the testable entry point.
     * [replicaDirectory] / [secureStorage] override the store and Keychain for hermetic tests.
     *
     * The **one** reachability engine is built here and shared (`fit-app.md` §9.14).
     */
    fun assemble(
        replicaDirectory: String? = null,
        secureStorage: SecureStorageDelegate? = null,
        handedOffMaterial: RealmKeyMaterial? = null,
        relayBaseUrl: String? = null,
    ): Assembly {
        val base = runtime.assembleBase(
            replicaDirectory = replicaDirectory,
            secureStorage = secureStorage,
            handedOffMaterial = handedOffMaterial,
            relayBaseUrl = relayBaseUrl,
            appOverrides = null,
        )
        val client = base.tenshuClient
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        base.stopsWithTestGraph(scope)
        // ⚠ This graph's own scope ends with the graph when the shared store's host stops it
        // (`ios-shared-store-sqlite.md` Appendix B.16).
        runtime.onCurrentGraphStop { scope.cancel() }
        // The fence and the host, as Contacts binds them: a fenced service is a reason to show,
        // and the host says which app to name (`core-schema-skew-surface.md`).
        val schemaAlerts = MutableSchemaSkewSource()
        schemaAlerts.bindHost(client.syncService.runtimeIdentity(base.hostAppId).map { it.isControlHosted() }, scope)
        schemaAlerts.bindFence(base.ownSchemaFence(), scope)
        schemaAlerts.bindHold(base.ownSchemaHold(listOf(MailService.ID)), scope)
        return Assembly(
            koin = base.koin,
            tenshuClient = client,
            mailRepository = TenshuMailRepository(client = client),
            reachability = mailControlReachability(
                client,
                probeScope = scope,
                schemaFence = schemaAlerts.fence,
                schemaHold = schemaAlerts.hold,
                proxyHost = schemaAlerts.host,
                controlHasRealm = RealmProbe.None("iOS route-1: provisioning is ControlProvisioning's, not this engine's"),
            ),
            reachScope = scope,
        )
    }

    /**
     * Production path: read the durable realm-key hand-off ([RealmKeyMaterialBridge]), assemble
     * over the shared replica, and install the real repository on [MailSurface]. Idempotent; the
     * runtime is process-lifetime.
     */
    fun install() {
        if (installed != null) return
        runtime.rebuildWith(::rebuildGraph)
        val assembly = assemble(
            handedOffMaterial = RealmKeyMaterialBridge.read(),
            relayBaseUrl = devRelayOverride(),
        )
        installed = assembly
        MailSurface.installRepository(assembly.mailRepository, assembly.reachability.state)
        // The graph is complete; only now the shared store's host takes it.
        runtime.graphReady()
    }

    /**
     * One background mail check (D15: *iOS polls only when the system allows*): the shell calls it
     * from its `BGAppRefreshTask`. Installs the runtime if the wake launched the process cold, runs
     * one `SyncMail` (deliver what the outbox owes, collect what arrived) under the shared store's
     * entry protection, then holds [settleSeconds] so what it wrote reaches the relay.
     *
     * ⚠⚠ Under `SharedReplicaEntries.withProtection`, as every background entry must be
     * (`ios-shared-store-sqlite.md` B.15): when the protected time runs out, the work is cancelled.
     *
     * Returns a line for the log, never for the user.
     */
    suspend fun runBackgroundCheck(settleSeconds: Int = 10): String {
        if (!isProvisioned()) return "mail-bg: not provisioned"
        install()
        val repository = installed?.mailRepository ?: return "mail-bg: no runtime"
        return SharedReplicaEntries.withProtection("mail-check") {
            val line = when (val result = repository.sync()) {
                is MailResult.Success -> result.value.let {
                    "mail-bg: received=${it.received} delivered=${it.delivered} pending=${it.pending} held=${it.held} " +
                        "send=${it.sendOutcome} collect=${it.collectOutcome}"
                }
                is MailResult.Failure -> "mail-bg: failed ${result.key.value}"
            }
            kotlinx.coroutines.delay(settleSeconds * 1000L)
            line
        } ?: "mail-bg: no protected time, or it expired (S0b B.15)"
    }

    /** How the shared store's host rebuilds this app's graph after a fence or a not-ready open (B.16). */
    private fun rebuildGraph() {
        installed = null
        install()
    }

    /**
     * Tear down Mail's side of the route-1 provisioning: seal the running graph, stop the
     * reachability probe, purge Mail's per-app custody copies, and restore the not-connected
     * surface. The shared replica is left alone (Control's store).
     */
    fun deprovision() {
        val assembly = installed
        installed = null
        MailSurface.installNotConnected()
        if (assembly != null) {
            assembly.reachScope.cancel()
            runCatching { assembly.koin.get<SyncManager>().lock() }
            runtime.purgeCustody(assembly.koin.get<SecureStorageDelegate>())
        } else {
            runtime.purgeCustody(runtime.standaloneDelegate())
        }
    }

    /** Whether Mail still holds adopted custody at rest (the joiner payload) — the deprovision trigger. */
    fun hasResidualCustody(): Boolean {
        installed?.let { return runtime.hasResidualCustody(it.koin.get<SecureStorageDelegate>()) }
        return runtime.hasResidualCustody(runtime.standaloneDelegate())
    }
}
