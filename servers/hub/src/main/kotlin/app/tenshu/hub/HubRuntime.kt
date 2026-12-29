package app.tenshu.hub

import app.tenshu.control.data.DesktopMasterKeyStore
import app.tenshu.control.data.DesktopSecureStorageDelegate
import app.tenshu.control.di.buildPlatformProxyModule
import app.tenshu.control.di.buildProxyModule
import java.io.File
import java.util.Properties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.koin.core.Koin
import org.koin.core.KoinApplication
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.delegate.SecureStorageDelegate
import org.tenshu.core.common.proxy.ClientRegistry
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.JvmFileDatabase
import org.tenshu.core.common.proxy.ProxyGateway
import org.tenshu.core.common.proxy.db.ObjectStore
import org.tenshu.core.common.proxy.db.openSqliteObjectStore
import org.tenshu.file.proxy.OfflineKeeperReport
import org.tenshu.sync.proxy.RealmRegistryHolder
import org.tenshu.sync.proxy.SyncHealthHolder
import org.tenshu.sync.proxy.SyncManagerImpl
import org.tenshu.sync.proxy.relayUnreachableForFencing
import org.tenshu.core.common.schema.migration.StoreSchemaMigrations
import org.tenshu.core.file.sync.SyncPolicy
import org.tenshu.core.file.system.OfflineKeeper
import org.tenshu.file.client.fileSyncDefaultPolicyOrNull
import org.tenshu.file.client.setFileSyncDefaultPolicy
import org.tenshu.preference.client.preferenceService
import org.tenshu.sync.client.syncService
import org.tenshu.sync.common.SyncManager
import org.tenshu.sync.getSyncStatus
import java.util.concurrent.atomic.AtomicLong

/**
 * The headless Hub runtime (hub proposal §13 **H1**): the production proxy assembly of
 * `control-desktop` — `buildProxyModule()` + the desktop `buildPlatformProxyModule()` —
 * with a thin last-wins hub override module and **no Compose anywhere**. Same shape as
 * the route-1 `FirstPartyLocalRuntime`: fresh module instances per assembly (Koin caches
 * singletons on the module's factories), overrides loaded last.
 *
 * The hub overrides are deliberately minimal:
 *  - its own `platformPackageName` (`app.tenshu.hub`) so client-registry/session identity
 *    is the hub's, not Control-desktop's;
 *  - durable storage rooted at an explicit [dataRoot] (object store + secret bucket), with
 *    the secret bucket persisted via [FileWrappingKeyStore] — on Linux the inherited
 *    desktop wiring would fall back to in-memory secrets and re-pair on every restart;
 *  - a **durable, disk-backed [FileDatabase]** ([JvmFileDatabase], H3) rooted at the hub's
 *    own `<data-dir>/content/`, so content bytes survive restarts and relay loss. ⚠ This
 *    is no longer a *replacement* for the inherited desktop binding — desktop Control now
 *    binds the same class (2026-08-03); what stays hub-specific is only the root.
 *
 * Everything else — relay clients, JWT minting, sync scheduler, service inits, offer-flow
 * pairing ops — is the untouched production graph.
 *
 * H3 (hub proposal §12) additionally makes the paired hub the realm's **keep-everything
 * replica**: [startBackupLoop] periodically (a) pins this device's default sync policy to
 * [SyncPolicy.KEEP_OFFLINE] (a device-scoped `DeviceSetting` — it never alters any other
 * device's policy) and (b) drains the existing `HeadlessSafe` [OfflineKeeper] op, which
 * fetches every kept-offline file whose bytes are still missing. No new fetch pipeline —
 * the loop is only a JVM *driver* for the keeper (the desktop platform module wires
 * `NoOpPlatformScheduler`, and the in-process `ScheduleDrainLoop`'s keeper item ticks at
 * a fixed 6 h — too coarse for a device whose whole job is the replica). Eviction never
 * runs on the hub: the keeper evicts nothing that is kept offline, `EvictFileBytes` is a
 * client-invoked op no hub code calls, and the retention-model local-ceiling/LRU slice
 * (P2) is deliberately not wired here. A realm larger than the disk is therefore copied only
 * in part: the keeper fetches nothing that would leave less than the free-space floor, because
 * the command journal and the database are on the same disk.
 */
class HubRuntime private constructor(
    private val koinApp: KoinApplication,
    val dataRoot: File,
) {
    val koin: Koin get() = koinApp.koin
    val client: TenshuClient get() = koin.get()
    val syncManager: SyncManager get() = koin.get()

    /** Owns the H3 backup loop; cancelled (and joined) in [shutdown]. */
    private val runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var backupJob: Job? = null

    /** Epoch ms this runtime was assembled — the H4 status row's `startedAtEpochMs`. */
    val startedAtEpochMs: Long = System.currentTimeMillis()

    /**
     * Epoch ms of the last [runBackupPassNow] after which the hub held everything; `0` = none yet (H4 status). ⚠⚠ Not of one
     * that could not: the user reads it as "until then my files are safe at home".
     */
    @Volatile
    var lastBackupPassAtEpochMs: Long = 0L
        private set

    /**
     * Completed backup passes this process — the H4 tests' exactly-once probe. ⚠ An atomic, not a
     * `@Volatile` `+= 1`: the backup loop and a commanded `RUN_BACKUP_NOW` can finish a pass at
     * the same time, and a volatile increment loses one of them.
     */
    private val backupPasses = AtomicLong()
    val backupPassCount: Long get() = backupPasses.get()

    /**
     * H4 hook: invoked after every completed backup pass (periodic or
     * commanded) so the management agent can refresh the published
     * [org.tenshu.hub.management.HubStatus] row. Registered by
     * [HubManagementAgent.start]; `null` before H4 wiring.
     */
    @Volatile
    var onBackupPassCompleted: (suspend () -> Unit)? = null

    /** Realm-bound already? Decides whether `main()` enters the pairing CLI first. */
    fun isPaired(): Boolean = syncManager.currentOwnerId != null

    /**
     * Wakes the proxy. The production `AsyncTaskExecutor` builds + inits its
     * `SessionContext` lazily on the first op — which runs the whole platform
     * initialization hook (service inits, sync scheduler, relay wiring). A headless
     * process has no UI to fire that first op, so issue a benign local status read.
     */
    suspend fun start() {
        val status = client.syncService.getSyncStatus()
        check(status !is TResult.Failure) { "hub proxy failed to start: $status" }
    }

    /**
     * Start the H3 **backup loop**: every [intervalMs], if the hub is paired,
     * run one [runBackupPassNow] (keep-everything policy pin + keeper drain).
     * Idempotent — a second call while running is a no-op. Best-effort per pass:
     * one failed pass (relay unreachable) is logged and retried next tick.
     */
    fun startBackupLoop(intervalMs: Long = DEFAULT_BACKUP_INTERVAL_MS) {
        if (backupJob?.isActive == true) return
        backupJob = runtimeScope.launch {
            while (isActive) {
                try {
                    runBackupPassNow()
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    println("tenshu-hub: backup pass failed (will retry): $t")
                }
                delay(intervalMs)
            }
        }
    }

    /**
     * One synchronous backup pass — the unit the loop ticks and the system tests
     * drive deterministically. No-op while unpaired (the keeper would no-op anyway:
     * it bails without a device id).
     *
     * (a) **Keep-everything policy**: pins this device's `file.sync.defaultPolicy`
     * `DeviceSetting` to [SyncPolicy.KEEP_OFFLINE] at the root — the same
     * device-scoped preference row the offline keeper reads (longest-prefix
     * `SyncRuleSet`; no overrides needed when the default keeps everything). Only
     * written when the explicitly-set row differs, so a routine boot writes nothing.
     *
     * (b) **Keeper drain**: dispatches the existing `HeadlessSafe` [OfflineKeeper]
     * op by id on the hub's session `SessionContext` — exactly how the
     * `ScheduleDrainLoop` dispatches it, just at the hub's own cadence.
     *
     * @return whether the hub holds everything now ([OfflineKeeperReport.complete] and [hasAllRows]).
     */
    suspend fun runBackupPassNow(): Boolean {
        val deviceId = syncManager.currentDeviceId ?: return false
        if (!isPaired()) return false

        if (!keepEverythingEnsured) {
            val current = client.preferenceService.fileSyncDefaultPolicyOrNull(deviceId)
            if (current == SyncPolicy.KEEP_OFFLINE) {
                keepEverythingEnsured = true
            } else {
                val written = client.preferenceService
                    .setFileSyncDefaultPolicy(deviceId, SyncPolicy.KEEP_OFFLINE)
                check(written !is TResult.Failure) {
                    "failed to pin the hub's keep-everything sync policy: $written"
                }
                keepEverythingEnsured = true
                println("tenshu-hub: device sync policy pinned to keep-everything (KEEP_OFFLINE at /)")
            }
        }

        val startedAtEpochMs = System.currentTimeMillis()
        val hadAllRows = hasAllRows()
        val report = koin.get<OfflineKeeperReport>()
        val before = report.started
        koin.get<ClientRegistry>()
            .getSessionContext(PACKAGE_NAME)
            .executeAsync<Data>(operationId = OfflineKeeper.ID, caller = null, params = null)

        val isComplete = hadAllRows && report.complete > before
        // ⚠ When it started: what arrived meanwhile may not be here.
        if (isComplete) lastBackupPassAtEpochMs = startedAtEpochMs
        backupPasses.incrementAndGet()
        onBackupPassCompleted?.invoke()
        return isComplete
    }

    /**
     * Whether this hub knows of every file there is: a pull that left nothing behind, started after the relay was last out
     * of reach. ⚠⚠ Holding the content of every file it knows says nothing while a week of new files is still arriving.
     */
    private fun hasAllRows(): Boolean {
        val pulls = koin.get<RealmRegistryHolder>().realmRegistry?.personalPulls ?: return false
        if (koin.get<SyncHealthHolder>().current().relayUnreachableForFencing()) {
            pullsWhenOffline = pulls.observe()
            return false
        }
        return pulls.completeSince(pullsWhenOffline)
    }

    @Volatile
    private var pullsWhenOffline = NO_PULL_YET

    @Volatile
    private var keepEverythingEnsured = false

    /**
     * Quiesce the proxy — stop the backup loop, cancel and join the proxy's
     * background loops (sync scheduler, schedule drain, constraint gate) — then
     * close the Koin application. The same clean-exit contract `control-desktop`'s
     * `main()` honours.
     *
     * Those loops run on the proxy's scope: the Hub assembles the desktop platform module, whose
     * process initialisation builds them on the proxy caller (`core-session-proxy-context.md`
     * SC-D6); `shutdownAndJoin` joins that scope last.
     */
    suspend fun shutdown() {
        backupJob?.cancelAndJoin()
        backupJob = null
        runtimeScope.coroutineContext[Job]?.cancelAndJoin()
        koin.get<ProxyGateway>().shutdownAndJoin()
        koinApp.close()
    }

    companion object {
        /** The hub's client/package identity — also its subdirectory-free data-dir owner. */
        const val PACKAGE_NAME = "app.tenshu.hub"

        /**
         * Default backup-loop cadence (15 min). Deliberately much faster than the
         * inherited 6 h `ScheduleDrainLoop` keeper item: a fresh copy is the hub's
         * whole job, and each pass is cheap when nothing is missing (a metadata
         * walk; no relay traffic for files whose bytes are present).
         */
        const val DEFAULT_BACKUP_INTERVAL_MS = 15L * 60 * 1000

        /** Below every number a pull can have, so the first complete one counts. */
        private const val NO_PULL_YET = -1L

        /**
         * Assemble (but do not yet [start]) a hub runtime.
         *
         * @param dataRoot durable state directory (object store, secrets, wrap key).
         * @param syncIntervalMs sync-scheduler cadence; `null` keeps the 30s production
         *        default of the desktop init hook.
         * @param overrides extra last-wins Koin modules — the system tests bind the
         *        in-process relay's HttpClient + a fast cadence here.
         */
        fun assemble(
            dataRoot: File,
            syncIntervalMs: Long? = null,
            overrides: List<Module> = emptyList(),
        ): HubRuntime {
            dataRoot.mkdirs()
            val masterKeyStore = openMasterKeyStore(dataRoot)
            val hubModule = module {
                single(named("platformPackageName")) { PACKAGE_NAME }
                // ⚠ The lambda parameter is NAMED on purpose. Inside a Koin `single { }` the implicit
                // `it` is the definition's `ParametersHolder`, and `{ it }` here bound THAT under this
                // name — so the desktop hook's `getOrNull<Long>` found nothing and every hub, the
                // system tests and `--sync-interval-ms` alike, ran at the 30 s production cadence.
                // `HubRuntimeAssemblyTest` pins the resolved type. docs/tech-debt.md "The hub's sync
                // cadence override never reached its scheduler" (2026-09-13).
                syncIntervalMs?.let { interval ->
                    // A non-positive cadence makes `SyncScheduler.awaitOrTimeout` return at once and
                    // the loop spin; the CLI rejects it, and so does the programmatic seam.
                    require(interval > 0) { "syncIntervalMs must be > 0, got $interval" }
                    single(named("syncPollingIntervalMs")) { interval }
                }
                single { OfflineKeeperReport() }
                single<SecureStorageDelegate> {
                    DesktopSecureStorageDelegate(
                        storageDir = dataRoot,
                        masterKeyStore = masterKeyStore,
                    )
                }
                single<ObjectStore> {
                    runBlocking {
                        openSqliteObjectStore(
                            path = File(dataRoot, "objects.db").absolutePath,
                            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
                        migrations = StoreSchemaMigrations(
                            context = get(),
                            schemas = get(),
                            // §8.4 MigrationContext.deviceId — what a `derive` may consult.
                            // A store with rows old enough to migrate belongs to a device
                            // that has an identity; a fresh store stamps current and never
                            // reads this. Empty when identity does not exist yet.
                            deviceId = getOrNull<SecureStorageDelegate>()
                                ?.getString(SyncManagerImpl.Keys.DEVICE_ID) ?: "",
                        ),
                        )
                    }
                }
                // H3: durable content bytes under the hub's OWN data root. ⚠ Only the root is
                // hub-specific now — desktop Control binds this same `JvmFileDatabase` (2026-08-03)
                // rather than the in-memory one this override originally replaced, so this is a
                // last-wins re-root, not a different implementation. See the class KDoc.
                single<FileDatabase> { JvmFileDatabase(File(dataRoot, "content"), syncBeforeMove = { it.force(true) }) }
            }
            val koinApp = koinApplication {
                modules(
                    listOf(buildProxyModule(), buildPlatformProxyModule(), hubModule) + overrides,
                )
            }
            return HubRuntime(koinApp, dataRoot)
        }

        /**
         * The hub's keys, or [HubKeysUnusable] and nothing changed on disk.
         *
         * ⚠⚠ Never the in-memory store that a desktop without a keyring runs on. A hub has nobody in front of it: started on
         * keys of its own it would wait for a pairing that nobody expects, while the user believes their backup runs.
         */
        private fun openMasterKeyStore(dataRoot: File): DesktopMasterKeyStore {
            val secrets = File(dataRoot, "secrets.enc")
            val wrapKey = File(dataRoot, "wrap.key")
            // ⚠ An empty one is damage too: the store writes it in one step, and it never holds nothing.
            val isCutOff = secrets.exists() && secrets.length() == 0L
            // ⚠⚠ So is a missing one once the hub has an identity: its id is written after the key it follows from. The key
            // file's own rule (a new key where nothing is saved) would make it a device nobody knows.
            val isGone = !secrets.exists() && File(dataRoot, "local-store.properties").let { file ->
                // Not readable says nothing about a first start.
                file.exists() && (!file.canRead() ||
                    Properties().also { props -> file.inputStream().use(props::load) }.containsKey(SyncManagerImpl.Keys.DEVICE_ID))
            }
            val store = if (isCutOff || isGone) null else DesktopMasterKeyStore(dataRoot, FileWrappingKeyStore(wrapKey))
            return store?.takeIf { it.isPersistent() } ?: throw HubKeysUnusable(
                if (secrets.exists() || isGone) {
                    "This hub's keys in ${dataRoot.absolutePath} cannot be opened: ${wrapKey.name} or ${secrets.name} is " +
                        "damaged, missing, or not readable for this user. Nothing was changed. Restore both files from a " +
                        "backup. If there is none, move the whole folder aside, start the hub and pair it again."
                } else {
                    "This hub cannot write its key to ${wrapKey.absolutePath}. Check that the disk is mounted, has space and " +
                        "belongs to the user that the hub runs as."
                },
            )
        }
    }
}

/** The hub must not start: it would be a device that nobody knows. The message is for whoever reads the journal. */
class HubKeysUnusable(message: String) : IllegalStateException(message)
