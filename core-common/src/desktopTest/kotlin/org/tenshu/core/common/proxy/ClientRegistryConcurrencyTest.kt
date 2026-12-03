package org.tenshu.core.common.proxy

import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.tenshu.core.collection.list.TList
import org.tenshu.core.Data
import org.tenshu.core.PureOperationRunner
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.createTestContext
import org.tenshu.core.entity.DataId
import org.tenshu.core.trait.traitResolver
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pins `ClientRegistry`'s session maps as safe under concurrent mutation:
 * `getExecutionContext` mutating the session map on a binder/socket thread while
 * `shutdownAndJoin` / `clear` snapshot `clients.values + deferredTeardown.values` on the
 * teardown thread. Plain `mutableMapOf`s throw `ArrayIndexOutOfBoundsException` from
 * inside `LinkedHashMap.valuesToArray` here (~1 run in N); the copy-on-write
 * `AtomicReference<immutable>` maps cannot.
 *
 * JVM-only (`desktopTest`): the race needs real OS threads; commonTest's JS target
 * is single-threaded and would never exercise it.
 */
class ClientRegistryConcurrencyTest {

    @Test
    fun concurrentGetExecutionContext_racesShutdown_withoutThrowing() = repeat(50) { iteration ->
        val registry = createRegistry()
        val failures = ConcurrentLinkedQueue<Throwable>()
        val start = CountDownLatch(1)

        // Writers: keep minting sessions on many threads.
        val writers = (0 until 8).map { w ->
            thread {
                start.await()
                try {
                    repeat(200) { i -> registry.getExecutionContext("client-$w-$i", "session") }
                } catch (t: Throwable) {
                    failures += t
                }
            }
        }

        // Teardown thread: snapshots the maps while the writers mutate them.
        val teardown = thread {
            start.await()
            try {
                repeat(20) {
                    // quiesceSessionsAndJoin (not shutdownAndJoin): the final
                    // shutdown CLOSES the registry against new sessions, so
                    // racing writers would (correctly) throw. The drain+snapshot
                    // shape under test is identical in both.
                    if (iteration % 2 == 0) runBlocking { registry.quiesceSessionsAndJoin() } else registry.clear()
                }
            } catch (t: Throwable) {
                failures += t
            }
        }

        start.countDown()
        writers.forEach { it.join() }
        teardown.join()

        assertTrue(
            failures.isEmpty(),
            "concurrent getExecutionContext vs teardown threw: ${failures.joinToString { it::class.simpleName + ": " + it.message }}"
        )
    }

    /**
     * Two concurrent FIRST calls for one clientId must be handed ONE session, and the call that
     * lost the mint race must have its connection destroyed and its scope cancelled.
     *
     * `getExecutionContext` is check-then-act with no lock, and the in-process client
     * (`SessionAwareLocalTaskExecutor`) calls it from whichever thread runs the op, so two first
     * ops on different threads both see no session and both mint. With a plain `put` the second
     * publish overwrites the first, and the orphan — the one that already ran the platform init
     * hook and therefore owns the sync scheduler and schedule drain loop — is reachable from
     * nothing: `shutdownAndJoin` quiesces only the published session, and the orphan's loops
     * outlive the Koin app, throwing on every tick until the JVM exits (`docs/tech-debt.md`,
     * "A session that lost the mint race kept the whole sync runtime alive").
     *
     * ⚠ Reverting `putIfAbsent` to `update` in `getExecutionContext` fails this on the FIRST
     * iteration with `expected:<1> but was:<8>`: a barrier releases eight threads into the same
     * first call at once, which is the production shape compressed into a point, and every one of
     * them mints.
     */
    @Test
    fun concurrentFirstCalls_forOneClientId_shareOneSession_andTheLoserIsTornDown() = repeat(200) { iteration ->
        val minted = AtomicInteger(0)
        val destroyed = AtomicInteger(0)
        val registry = createRegistry(
            onConnectionMinted = { minted.incrementAndGet() },
            onConnectionDestroyed = { destroyed.incrementAndGet() },
        )
        val threads = 8
        val ready = CyclicBarrier(threads)
        val contexts = ConcurrentLinkedQueue<ExecutionContext>()
        val failures = ConcurrentLinkedQueue<Throwable>()

        (0 until threads).map {
            thread {
                try {
                    ready.await()
                    contexts += registry.getExecutionContext("hub", null)
                } catch (t: Throwable) {
                    failures += t
                }
            }
        }.forEach { it.join() }

        assertTrue(failures.isEmpty(), "iteration $iteration threw: ${failures.joinToString { it::class.simpleName + ": " + it.message }}")
        val distinct = contexts.map { System.identityHashCode(it) }.toSet()
        assertEquals(
            1,
            distinct.size,
            "iteration $iteration: $threads concurrent first calls for one clientId were handed " +
                "${distinct.size} different sessions — every extra one owns background loops that " +
                "nothing will ever cancel",
        )
        // A loser may have minted a connection before it noticed it lost; every such connection is
        // destroyed again, so exactly one survives.
        assertEquals(
            minted.get() - 1,
            destroyed.get(),
            "iteration $iteration: ${minted.get()} connections minted, ${destroyed.get()} destroyed — " +
                "a losing mint must tear its connection down",
        )
        assertTrue(contexts.first().sessionScope.isActive, "the surviving session's scope must stay active")
        runBlocking { registry.shutdownAndJoin() }
    }

    /**
     * Two concurrent first calls for one clientId with DIFFERENT session identities must never be
     * handed one session. A session carries its transport connection: sharing the winner across
     * identities would answer an Android re-bind's or a replaced socket's requests on the other
     * channel. The sequential path replaces on an identity change; the racing path has to as well.
     *
     * ⚠ Making the loser reuse the winner regardless of identity fails this on the first iteration
     * with "shared one session across two identities".
     */
    @Test
    fun concurrentFirstCalls_withDifferentIdentities_neverShareASession() = repeat(200) { iteration ->
        val registry = createRegistry()
        val ready = CyclicBarrier(2)
        val results = ConcurrentLinkedQueue<Pair<String, ExecutionContext>>()
        val failures = ConcurrentLinkedQueue<Throwable>()

        listOf("identity-A", "identity-B").map { identity ->
            thread {
                try {
                    ready.await()
                    results += identity to registry.getExecutionContext("app", identity)
                } catch (t: Throwable) {
                    failures += t
                }
            }
        }.forEach { it.join() }

        assertTrue(failures.isEmpty(), "iteration $iteration threw: ${failures.joinToString { it::class.simpleName + ": " + it.message }}")
        val byIdentity = results.toMap()
        assertTrue(
            byIdentity.getValue("identity-A") !== byIdentity.getValue("identity-B"),
            "iteration $iteration: two transports with different identities shared one session " +
                "across two identities — one of them answers on the other's connection",
        )
        runBlocking { registry.shutdownAndJoin() }
    }

    /**
     * A caller that won the publish but was displaced by a DIFFERENT identity while its session
     * was still initialising must not be handed the torn-down session. Deterministic rather than
     * raced: the registry's initialisation hook parks the first mint until the other identity has
     * replaced it, exactly that window.
     *
     * The displaced caller goes round again and ends up with a live session; the displacer's is
     * the one torn down in turn, which is the sequential re-bind rule and is not asserted on.
     *
     * ⚠ Dropping the winner's post-init publication re-check in `getExecutionContext` fails this
     * with "was already cancelled when it was returned".
     */
    @Test
    fun aWinnerDisplacedByAnotherIdentityDuringInit_isNotHandedTheTornDownSession() {
        val firstMintPublished = CountDownLatch(1)
        val displaced = CountDownLatch(1)
        val initialisations = AtomicInteger(0)
        val registry = createRegistry(
            initialization = {
                // Only the very first mint parks; the re-mint after displacement must not.
                if (initialisations.getAndIncrement() == 0) {
                    firstMintPublished.countDown()
                    displaced.await()
                }
            },
        )

        var winnerContext: ExecutionContext? = null
        var winnerActiveAtReturn = false
        val winner = thread {
            val context = registry.getExecutionContext("app", "identity-A")
            winnerActiveAtReturn = context.sessionScope.isActive
            winnerContext = context
        }
        firstMintPublished.await()
        // The other identity arrives while A is still initialising: it finds A's session
        // published under a different identity and replaces it, as a sequential re-bind does.
        val displacer = registry.getExecutionContext("app", "identity-B")
        displaced.countDown()
        winner.join()

        assertTrue(
            winnerActiveAtReturn,
            "the session handed to identity-A was already cancelled when it was returned — displaced " +
                "by identity-B while it was still initialising, and handed over anyway",
        )
        assertTrue(assertNotNullContext(winnerContext) !== displacer, "the displaced winner must not be handed the displacer's session either")
        // Three initialisations, deterministically: A's parked first mint, B's mint, A's re-mint.
        assertEquals(3, initialisations.get(), "the displaced winner re-mints exactly once")
        runBlocking { registry.shutdownAndJoin() }
    }

    /**
     * The same displacement with work IN FLIGHT: the displacer then parks the winner's session in
     * `deferredTeardown` with its scope still active, so a liveness check would pass and hand the
     * caller a session that is no longer the published one — to be cancelled under it by
     * `drainDeferredTeardown`. The re-check has to be publication.
     *
     * Also pins that BOTH deferred sessions — the winner's displaced one and the displacer's,
     * which the winner's re-mint parks under the same in-flight probe — are retained until the
     * drain and torn down together then. A keyed overwrite leaves the first alive and reachable
     * from nothing; tearing it down on supersede pulls it out from under the detached task that
     * deferral exists to protect.
     *
     * ⚠ Replacing the publication re-check with `sessionScope.isActive` fails this with
     * "is not the published session"; destroying a superseded deferral early fails it with
     * "torn down before the client's in-flight work drained".
     */
    @Test
    fun aWinnerDisplacedWithWorkInFlight_isHandedThePublishedSession_andNothingIsOrphaned() {
        val firstMintPublished = CountDownLatch(1)
        val displaced = CountDownLatch(1)
        val initialisations = AtomicInteger(0)
        val minted = AtomicInteger(0)
        val destroyed = AtomicInteger(0)
        val registry = createRegistry(
            onConnectionMinted = { minted.incrementAndGet() },
            onConnectionDestroyed = { destroyed.incrementAndGet() },
            initialization = {
                if (initialisations.getAndIncrement() == 0) {
                    firstMintPublished.countDown()
                    displaced.await()
                }
            },
        )
        registry.inFlightProbe = { true }

        var winnerContext: ExecutionContext? = null
        val winner = thread { winnerContext = registry.getExecutionContext("app", "identity-A") }
        firstMintPublished.await()
        val displacer = registry.getExecutionContext("app", "identity-B")
        displaced.countDown()
        winner.join()

        val context = assertNotNullContext(winnerContext)
        assertTrue(
            registry.connectionFor("app") === context.clientConnection,
            "the session handed to identity-A is not the published session — it was parked for " +
                "deferred teardown by identity-B while still initialising, and handed over anyway",
        )
        assertTrue(context !== displacer, "the displaced winner must not be handed the displacer's session")
        assertTrue(context.sessionScope.isActive, "the published session must be live")

        // Both displaced sessions are parked, and neither is touched before the drain: the
        // earlier one may still be serving the detached task the probe reports.
        assertEquals(3, minted.get(), "winner, displacer, winner's re-mint")
        assertEquals(0, destroyed.get(), "a superseded deferred session was torn down before the client's in-flight work drained")
        assertTrue(displacer.sessionScope.isActive, "the displacer's deferred session must stay live until the drain")

        // Draining tears down every deferred session for the client and leaves the published one.
        registry.drainDeferredTeardown("app")
        assertTrue(context.sessionScope.isActive, "draining the deferred teardown tore down the published session")
        assertTrue(!displacer.sessionScope.isActive, "the displacer's session should have been drained")
        assertEquals(2, destroyed.get(), "every connection but the published one is destroyed by the drain — nothing stays parked alive and unreachable")
        runBlocking { registry.shutdownAndJoin() }
    }

    /**
     * Sessions arriving at once on a host with a system session: **the first initialisation to
     * finish is always the system session's** (`sync-runtime-process-owner.md` §3.10).
     *
     * Process-scoped subsystems elect on whichever context's initialisation reaches them first,
     * and the sync engine's election is the last thing a host's hook does. A session is published
     * before its hook runs, so a thread that lost the system mint was handed the system session
     * while its hook was still running, minted its own client session and could finish that hook
     * first. The hook here models the election as its last statement, after a pause that stands
     * for the twenty-odd service initialisations in front of the real one.
     */
    @Test
    fun sessionsArrivingAtOnce_neverInitialiseBeforeTheSystemSession() = repeat(100) { iteration ->
        val elected = AtomicReference<String?>(null)
        val registry = createRegistry(
            mintSystemSession = true,
            initialization = {
                // Nothing can signal "a client would have run by now": with the lock none runs.
                // wall-clock: the pause IS the race window; the assertion holds for any length.
                if (clientId == ClientRegistry.SYSTEM_CLIENT_ID) Thread.sleep(2)
                elected.compareAndSet(null, clientId)
            },
        )
        val threads = 8
        val ready = CyclicBarrier(threads)
        val failures = ConcurrentLinkedQueue<Throwable>()
        (0 until threads).map { index ->
            thread {
                try {
                    ready.await()
                    registry.getExecutionContext("app-$index")
                } catch (t: Throwable) {
                    failures += t
                }
            }
        }.forEach { it.join() }

        assertTrue(failures.isEmpty(), "iteration $iteration: ${failures.joinToString()}")
        assertEquals(
            ClientRegistry.SYSTEM_CLIENT_ID,
            elected.get(),
            "iteration $iteration: a client session's initialisation finished before the system session's",
        )
        runBlocking { registry.shutdownAndJoin() }
    }

    /**
     * The hook re-enters the registry on its own thread and from work it starts on others. The
     * same thread must be answered at once with the session it is initialising (a wait would be a
     * deadlock); another thread must be held until that initialisation has returned.
     */
    @Test
    fun workStartedByTheSystemHook_onAnotherThread_isHeldUntilTheHookReturns() {
        val order = ConcurrentLinkedQueue<String>()
        val started = CountDownLatch(1)
        var registry: ClientRegistry? = null
        var sideThread: Thread? = null
        var sameThread: ExecutionContext? = null
        registry = createRegistry(
            mintSystemSession = true,
            initialization = {
                if (clientId == ClientRegistry.SYSTEM_CLIENT_ID) {
                    sameThread = registry!!.systemContext()
                    // What a collector launched by the hook does: reach the registry from elsewhere.
                    sideThread = thread {
                        started.countDown()
                        registry!!.getExecutionContext("control")
                    }
                    started.await()
                    // Time for the side thread to run the client's hook if nothing holds it.
                    // wall-clock: the pause IS the window; the order below holds for any length.
                    Thread.sleep(200)
                    order += "system hook returned"
                } else {
                    order += "client hook ran"
                }
            },
        )

        val system = registry.systemContext()
        sideThread!!.join()

        assertTrue(system === sameThread, "the hook's own thread was not handed the session it is initialising")
        assertEquals(listOf("system hook returned", "client hook ran"), order.toList())
        runBlocking { registry.shutdownAndJoin() }
    }

    /**
     * `shutdownAndJoin` is the exit path of desktop Control and of the Hub. The sync engine's
     * loops run on the system session's scope, so a join that stopped at the client sessions
     * returned with those loops still running into a closing DI graph
     * (`sync-runtime-process-owner.md` §3.9).
     */
    @Test
    fun shutdownAndJoin_returnsOnlyAfterTheSystemSessionsWorkHasCompleted_andTakesItLast() {
        val completed = ConcurrentLinkedQueue<String>()
        val running = CountDownLatch(2)
        val registry = createRegistry(
            mintSystemSession = true,
            initialization = {
                val id = clientId
                sessionScope.launch {
                    try {
                        running.countDown()
                        awaitCancellation()
                    } finally {
                        // A loop caught mid-tick: it takes a while to unwind after the cancel.
                        withContext(NonCancellable) { delay(if (id == ClientRegistry.SYSTEM_CLIENT_ID) 300 else 50) }
                        completed += id
                    }
                }
            },
        )
        registry.getExecutionContext("app")
        val system = assertNotNullContext(registry.systemContext())
        running.await()

        runBlocking { registry.shutdownAndJoin() }

        assertEquals(
            listOf("app", ClientRegistry.SYSTEM_CLIENT_ID),
            completed.toList(),
            "the join returned before the system session's work had unwound, or took the system session first",
        )
        assertTrue(system.sessionScope.coroutineContext[Job]!!.isCompleted, "the system session's scope is not complete")
        assertEquals(null, registry.systemContext(), "a shut-down registry handed out a system session")
    }

    /**
     * A system hook that throws must not leave a half-built session to be handed out: an app's
     * second request would be served by a session with no sync observer, and say nothing.
     */
    @Test
    fun aSystemInitialisationThatThrows_isTornDown_andEveryLaterRequestThrows() {
        val hookRuns = AtomicInteger()
        val systemScope = AtomicReference<kotlinx.coroutines.CoroutineScope?>(null)
        val registry = createRegistry(
            mintSystemSession = true,
            initialization = {
                if (clientId == ClientRegistry.SYSTEM_CLIENT_ID) {
                    hookRuns.incrementAndGet()
                    systemScope.set(sessionScope)
                    error("the store would not open")
                }
            },
        )

        repeat(3) { attempt ->
            val thrown = runCatching { registry.getExecutionContext("app") }.exceptionOrNull()
            assertTrue(thrown is IllegalStateException, "request $attempt was served a session after the system hook threw: $thrown")
            assertEquals("the store would not open", thrown.cause?.message, "request $attempt lost the cause")
        }
        assertTrue(runCatching { registry.systemContext() }.isFailure, "the half-built system session was handed out")
        assertEquals(1, hookRuns.get(), "the failed initialisation was run again")
        assertTrue(!systemScope.get()!!.isActive, "the half-built system session's scope was left running")
    }

    /**
     * iOS's shape (`sync-runtime-process-owner.md`, "As built (P2c)"): a worker inside the system
     * initialisation is parked at a gate that only the thread now asking for a session can
     * reopen. [gate] stands for the shared store's gate, and reopening it for the main thread's
     * request for the store's protection.
     */
    private class ParkedHook {
        val parked = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val initialization: ExecutionContext.() -> Unit = {
            if (clientId == ClientRegistry.SYSTEM_CLIENT_ID) {
                parked.countDown()
                gate.await()
            }
        }
    }

    @Test
    fun aCallerThatMustReopenTheGateForAParkedSystemInitialisation_isNotBlockedOnTheMint() {
        val hook = ParkedHook()
        val registry = createRegistry(
            mintSystemSession = true,
            initialization = hook.initialization,
            // The waiting thread's step: what the main thread does on iOS, then a pause.
            systemMintWait = {
                hook.gate.countDown()
                Thread.yield()
            },
        )
        val worker = thread(isDaemon = true) { registry.getExecutionContext("app") }
        val served = AtomicReference<ExecutionContext?>(null)
        val main = thread(isDaemon = true) { served.set(registry.getExecutionContext("app")) }
        val mainServed = try {
            assertTrue(hook.parked.await(10, TimeUnit.SECONDS), "the system initialisation never started")
            main.join(10_000)
            !main.isAlive
        } finally {
            // Whatever the outcome, no thread is left parked on the gate.
            hook.gate.countDown()
        }

        assertTrue(mainServed, "the caller that reopens the gate is blocked on the mint: nothing can reopen it")
        worker.join(10_000)
        assertEquals(ClientRegistry.SYSTEM_CLIENT_ID, registry.systemContext()?.clientId)
        assertTrue(served.get() != null)
    }

    /** A refusal of the store that may lift (iOS: an admission deferred at a background launch). */
    private class NotNow : RuntimeException("the access was deferred"), org.tenshu.core.common.proxy.db.RetryableStoreRefusal

    /**
     * The system initialisation leaves a waiter of its own: a collector it launched reads through
     * the in-process client and is waiting for the mint when the attempt is refused. If that
     * waiter minted, the initialisation would run again with no request behind it, and leave the
     * next waiter. It is thrown the attempt's refusal instead; a caller that arrives afterwards
     * is the one that tries again.
     */
    @Test
    fun aWaiterThatBeganBeforeARefusedAttempt_isThrownItsRefusal_andDoesNotRunTheInitialisationAgain() {
        val hookRuns = AtomicInteger()
        val inHook = CountDownLatch(1)
        val waiting = CountDownLatch(1)
        val refuseNow = CountDownLatch(1)
        val registry = createRegistry(
            mintSystemSession = true,
            initialization = {
                if (clientId == ClientRegistry.SYSTEM_CLIENT_ID) {
                    if (hookRuns.incrementAndGet() == 1) {
                        inHook.countDown()
                        refuseNow.await()
                    }
                    throw NotNow()
                }
            },
            // A step runs only while its caller waits for the mint: it tells the test so.
            systemMintWait = {
                waiting.countDown()
                Thread.yield()
            },
        )
        val first = AtomicReference<Throwable?>(null)
        val stale = AtomicReference<Throwable?>(null)
        val minter = thread(isDaemon = true) { first.set(runCatching { registry.getExecutionContext("app") }.exceptionOrNull()) }
        try {
            assertTrue(inHook.await(10, TimeUnit.SECONDS), "the system initialisation never started")
            val waiter = thread(isDaemon = true) { stale.set(runCatching { registry.getExecutionContext("app") }.exceptionOrNull()) }
            assertTrue(waiting.await(10, TimeUnit.SECONDS), "the second caller never waited for the mint")
            refuseNow.countDown()
            minter.join(10_000)
            waiter.join(10_000)
            assertTrue(!minter.isAlive && !waiter.isAlive)
        } finally {
            refuseNow.countDown()
        }

        assertTrue(first.get() is NotNow, "the minting caller was not thrown the refusal: ${first.get()}")
        assertTrue(stale.get() is NotNow, "the waiter was not thrown the attempt's refusal: ${stale.get()}")
        assertEquals(1, hookRuns.get(), "the waiter ran the system initialisation again")

        // A caller that arrives after the failed attempt is a request, and tries once.
        assertTrue(runCatching { registry.getExecutionContext("app") }.exceptionOrNull() is NotNow)
        assertEquals(2, hookRuns.get())
    }

    /** The same two threads on a host that binds no step: the waiter blocks, which is the hang. */
    @Test
    fun withNoWaitStep_thatCallerBlocksOnTheMint_untilSomethingElseReopensTheGate() {
        val hook = ParkedHook()
        val registry = createRegistry(mintSystemSession = true, initialization = hook.initialization)
        val worker = thread(isDaemon = true) { registry.getExecutionContext("app") }
        val main = thread(isDaemon = true) { registry.getExecutionContext("app") }
        val blocked = try {
            assertTrue(hook.parked.await(10, TimeUnit.SECONDS), "the system initialisation never started")
            main.join(500)
            main.isAlive
        } finally {
            hook.gate.countDown()
        }
        main.join(10_000)
        worker.join(10_000)
        assertTrue(blocked, "the waiter did not block on the mint; the test no longer shows the hang")
        assertTrue(!main.isAlive && !worker.isAlive)
    }

    /** Quit is bounded by its caller's timeout, which can end a suspension and not a parked thread. */
    @Test
    fun shutdownAndJoin_waitingForAStuckSystemInitialisation_endsWithItsCallersTimeout() {
        val inHook = CountDownLatch(1)
        val release = CountDownLatch(1)
        val registry = createRegistry(
            mintSystemSession = true,
            initialization = {
                if (clientId == ClientRegistry.SYSTEM_CLIENT_ID) {
                    inHook.countDown()
                    release.await()
                }
            },
        )
        val minter = thread { runCatching { registry.systemContext() } }
        inHook.await()
        try {
            val finished = runBlocking { kotlinx.coroutines.withTimeoutOrNull(500) { registry.shutdownAndJoin() } }
            assertEquals(null, finished, "shutdown did not wait for the running initialisation")
        } finally {
            release.countDown()
            minter.join()
        }
    }

    /**
     * The scheduler's fast poll interval follows "is any app watching". On a host with a system
     * session the scheduler lives on a context no app streams through, so the registry sums the
     * client sessions for it (`sync-runtime-process-owner.md` §3.8).
     */
    @Test
    fun clientStreamCount_sumsEveryClientSession_andDropsASessionThatEnds() = runBlocking {
        val registry = createRegistry(mintSystemSession = true)
        val drive = registry.getExecutionContext("drive")
        val photos = registry.getExecutionContext("photos")
        val system = assertNotNullContext(registry.systemContext())
        suspend fun awaitCount(expected: Int) = withTimeout(10_000) { registry.clientStreamCount.first { it == expected } }
        fun ref(path: String) = ArrayDatabaseReference(
            arrayId = DataId.EntityFieldDataId.create(
                type = TList.ID,
                parentEntity = DataId.StringDataId.create(type = "tenshu/file", keyValue = path),
                fieldRef = "tenshu/file/files",
            ),
            isEntity = false,
        )
        assertEquals(0, registry.clientStreamCount.value)

        drive.streamRegistry.setDatabaseListener(drive, streamId = 1L, ref("/a"), emptyList())
        awaitCount(1)
        photos.streamRegistry.setDatabaseListener(photos, streamId = 2L, ref("/b"), emptyList())
        photos.streamRegistry.setDatabaseListener(photos, streamId = 3L, ref("/c"), emptyList())
        awaitCount(3)
        assertEquals(0, system.streamRegistry.activeStreamCount.value, "the system context has no client's stream")

        drive.streamRegistry.removeDatabaseListener(drive, streamId = 1L)
        awaitCount(2)
        // A session that ends takes its streams out of the sum, whatever it had open.
        registry.unregisterClient("photos")
        awaitCount(0)
        registry.shutdownAndJoin()
    }

    private fun assertNotNullContext(context: ExecutionContext?): ExecutionContext {
        assertTrue(context != null, "the winner thread never returned a context")
        return context!!
    }

    private fun createRegistry(
        onConnectionMinted: () -> Unit = {},
        onConnectionDestroyed: () -> Unit = {},
        initialization: ExecutionContext.() -> Unit = {},
        mintSystemSession: Boolean = false,
        systemMintWait: (() -> Unit)? = null,
    ): ClientRegistry {
        val schemaRegistry = createCoreTestRegistry()
        val tContext = createTestContext(schemaRegistry)
        return ClientRegistry(
            database = object : Database {
                override fun getData(dataId: DataId, asEntity: Boolean, projection: Projection?) = null
                override fun saveData(data: Data) {}
                override fun deleteData(dataId: DataId) {}
                override fun getArrayData(reference: ArrayDatabaseReference, projection: Projection?) = emptySequence<Data>()
                override fun getComposite(reference: CompositeDatabaseReference): Data? = null
                override fun addToArray(reference: ArrayDatabaseReference, value: Data, origin: WriteOrigin) {}
                override fun removeFromArray(reference: ArrayDatabaseReference, dataId: DataId, origin: WriteOrigin) {}
                override fun setArrayListener(
                    reference: ArrayDatabaseReference,
                    onAdded: (Data, WriteOrigin) -> Unit,
                    onRemoved: (DataId, WriteOrigin) -> Unit
                ): Long = 0L

                override fun removeArrayListener(handle: Long) {}
                override fun <R> transaction(block: () -> R): R = block()
            },
            traitResolver = tContext.traitResolver(),
            implementationFactory = { null },
            clientConnectionFactory = {
                onConnectionMinted()
                object : ClientConnection {
                    override fun init() {}
                    override fun send(data: Data) {}
                    override fun destroy() = onConnectionDestroyed()
                }
            },
            materializer = CallstackMaterializer(schemaRegistry, tContext),
            pureOperationRunner = tContext.components[PureOperationRunner.ID] as PureOperationRunner,
            baseContext = tContext,
            initialization = initialization,
            mintSystemSession = mintSystemSession,
            systemMintWait = systemMintWait,
        )
    }
}
