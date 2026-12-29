package app.tenshu.control.di

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import app.tenshu.control.data.backgroundSyncConstraints
import app.tenshu.control.indexing.ManualIndexContextHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.Koin
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tenshu.calendar.proxy.CalendarReminderActionHolder
import org.tenshu.core.TResult
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.delegate.SecureStorageDelegate
import org.tenshu.core.common.proxy.ClientRegistry
import org.tenshu.core.common.proxy.ProxyGateway
import org.tenshu.core.common.proxy.db.InMemoryObjectStore
import org.tenshu.core.common.proxy.db.ObjectStore
import org.tenshu.preference.ControlPreferences
import org.tenshu.preference.client.preferenceService
import org.tenshu.preference.client.set
import org.tenshu.sync.ConstraintSpec
import org.tenshu.sync.DrainSync
import org.tenshu.sync.common.SyncRelay
import org.tenshu.sync.proxy.MockSyncRelay
import org.tenshu.sync.proxy.ScheduledOpDispatcherHolder
import org.tenshu.sync.proxy.SyncEngine
import org.tenshu.sync.proxy.SyncEngineHolder
import org.tenshu.sync.proxy.SyncSchedulerHolder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.koin.core.qualifier.named

/**
 * Android Control's **real** proxy graph (`platformProxyModule` + `proxyModule`, the two
 * `ControlApplication` starts) builds the sync engine on the proxy's caller, inside the proxy's
 * initialisation, and binds what the WorkManager workers read there
 * (`core-session-proxy-context.md`, "As built (SC3b)").
 *
 * The JVM twins of the two device checks of `sync-runtime-process-owner.md` §6, on Android's hooks:
 * with every app gone and `ProxyService` destroyed, (a) the scheduler `SyncPushWorker` reads is
 * the live runtime's and a by-hand drain runs a tick on it, and (b) an op dispatched the way
 * `TenshuOperationWorker` dispatches it completes instead of being deferred.
 *
 * ⚠ What stands in for the device: the store, the wrapping keys and the relay are in memory, an
 * app's session is minted straight on the registry instead of over Binder, and nothing runs a
 * WorkManager job. `ProxyService` itself is not started: its `onUnbind` and `onDestroy` are the
 * two registry calls made below, and `ProxyInitializationWiringTest` pins that `onDestroy` makes
 * the second one with these arguments.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidProxyInitializationWiringTest {

    private lateinit var context: Context
    private lateinit var koin: Koin

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
        koin = startKoin {
            allowOverride(true)
            androidContext(context)
            modules(
                platformProxyModule,
                proxyModule,
                module {
                    single<ObjectStore> { InMemoryObjectStore() }
                    // The platform one wraps its key in AndroidKeyStore, which the JVM has none of.
                    single<SecureStorageDelegate> { InMemorySecureStorageDelegate() }
                    single<SyncRelay> { MockSyncRelay(get()) }
                },
            )
        }.koin
    }

    @After
    fun tearDown() {
        runBlocking { koin.get<ProxyGateway>().shutdownAndJoin() }
        stopKoin()
    }

    /** The Android half of `NoLiveServerInTestsTest`: this graph builds the real content store on this address. */
    @Test
    fun theGraphNamesNoLiveRelay() {
        assertEquals("http://127.0.0.1:9", koin.get<String>(named("syncRelayUrl")))
    }

    private fun runtime(): SyncEngine = assertNotNull(koin.get<SyncEngineHolder>().engine, "no sync engine was built")

    @Test
    fun theRuntimeAndTheWorkersHolders_areOnTheProxysCaller_andOutliveEveryAppAndTheService(): Unit = runBlocking {
        val registry = koin.get<ClientRegistry>()
        val gateway = koin.get<ProxyGateway>()

        // Control's own in-process session (what `ControlApplication.onCreate` mints), then an app.
        val control = registry.getSessionContext(context.packageName)
        val drive = registry.getSessionContext(DRIVE, sessionIdentity = 1)
        val caller = registry.proxy.caller
        val first = runtime()
        assertEquals(ClientRegistry.SYSTEM_CLIENT_ID, first.builderClientId, "the runtime was built on an app's session")
        val observer = first.components.syncObserver
        for (session in listOf(control, drive)) {
            assertNotSame(observer.emitterFor(null), observer.emitterFor(session.session), "${session.clientId} did not attach")
        }
        val ticks = AtomicInteger(0)
        first.components.scheduler.addMaintenanceHook { ticks.incrementAndGet() }

        // `ProxyService.onUnbind`, then `onDestroy` with the process living on.
        gateway.unregisterClient(DRIVE)
        gateway.quiesceSessionsAndJoin(processClientId = context.packageName)

        assertSame(first, runtime(), "the service's teardown replaced the runtime")
        assertTrue(first.isAlive(), "the runtime ended with the service, and nothing rebuilds it on this host")
        assertTrue(caller.sessionScope.isActive, "the service's teardown ended the proxy")
        assertTrue(control.sessionScope.isActive, "Control's own session ended with the service")

        // (a) `SyncPushWorker`: the holder's scheduler, and one by-hand drain.
        val scheduler = assertNotNull(koin.get<SyncSchedulerHolder>().scheduler, "no scheduler for the push worker")
        assertSame(first.components.scheduler, scheduler, "the push worker would drain another scheduler than the runtime's")
        val before = ticks.get()
        withTimeout(TIMEOUT_MS) { scheduler.drainNowStalled() }
        // The runtime's own poll loop is running too, so more than one tick may land here.
        assertTrue(ticks.get() > before, "the by-hand drain ran no tick")

        // (b) `TenshuOperationWorker`: the head-less drain op, dispatched by id. It completes, and
        // it reached the scheduler through the op, so the op ran against the live runtime.
        val dispatch = assertNotNull(koin.get<ScheduledOpDispatcherHolder>().dispatch, "no dispatcher for the operation worker")
        val beforeOp = ticks.get()
        withTimeout(TIMEOUT_MS) { dispatch(DrainSync.ID) }
        assertTrue(ticks.get() > beforeOp, "the dispatched drain op completed without a tick")

        // The other two holders of the process work name the proxy's caller as well.
        assertSame(caller, koin.get<ManualIndexContextHolder>().sessionContext, "Index now would run on an app's session")
        assertNotNull(koin.get<CalendarReminderActionHolder>().handler, "a reminder's Snooze or Dismiss has nothing to write through")

        // A bind after `onDestroy` attaches to the runtime and builds nothing.
        val later = registry.getSessionContext(DRIVE, sessionIdentity = 2)
        assertSame(first, runtime(), "a bind after the service's teardown built a second runtime")
        assertNotSame(observer.emitterFor(null), observer.emitterFor(later.session), "the later bind did not attach")
    }

    /**
     * Why `onDestroy` keeps Control's own in-process session. The process work's constraint
     * gate and its background-sync registration collect exactly this flow, over the in-process
     * client, so their stream is open on Control's session. A stream opened in process is not
     * opened again when its session is replaced: with that session ended, a Wi-Fi-only switch
     * made afterwards (here, or on another device and synced in) would never reach a runtime
     * that keeps running.
     */
    @Test
    fun aPreferenceChangedAfterTheServiceIsDestroyed_stillReachesTheStreamTheGateReads(): Unit = runBlocking {
        val registry = koin.get<ClientRegistry>()
        val preferences = koin.get<TenshuClient>().preferenceService
        val network = MutableStateFlow<String?>(null)
        val collector = CoroutineScope(Dispatchers.Default).launch {
            preferences.backgroundSyncConstraints().collect { network.value = it.network.get() }
        }
        suspend fun awaitNetwork(expected: String, what: String) = assertNotNull(
            withTimeoutOrNull(TIMEOUT_MS) { network.first { it == expected } },
            "$what; the stream last said ${network.value}",
        )
        try {
            // A written value arriving shows the stream is open on Control's session, not only seeded.
            assertTrue(preferences.set(ControlPreferences.WifiOnly, value = false) is TResult.Success<*>)
            awaitNetwork(ConstraintSpec.NETWORK_ANY, "the preference stream never opened")
            registry.getSessionContext(DRIVE, sessionIdentity = 1)
            val first = runtime()

            koin.get<ProxyGateway>().unregisterClient(DRIVE)
            koin.get<ProxyGateway>().quiesceSessionsAndJoin(processClientId = context.packageName)

            assertTrue(first.isAlive())
            assertTrue(preferences.set(ControlPreferences.WifiOnly, value = true) is TResult.Success<*>)
            awaitNetwork(
                ConstraintSpec.NETWORK_UNMETERED,
                "a preference changed after the service's teardown never reached the stream opened before it",
            )
        } finally {
            collector.cancel()
        }
    }

    private companion object {
        const val DRIVE = "app.tenshu.drive"
        const val TIMEOUT_MS = 30_000L
    }
}
