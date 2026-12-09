# Sync runtime: a process-lifetime owner

**Status:** Every phase built. P0 (§9); P1 (§10: the initialisation split and its
classification); P2a (§11: the system session is on for desktop Control and the Hub); P2b (§13: on
for Android Control); P2c (§14: on for Control on iOS, off in every route-1 app); P3 (§15: an
ended session's lanes and held saves are sealed by the engine; the held duties change is not
needed and was not built); P4 (§16: re-election by an app session, the strand claim and
`processScope` deleted; `SyncRuntime` renamed `SyncEngine`). **What is left:** the §12 split,
which needs a design doc of its own, and what each "not verified" section owes: above all the real
iPhone check of §14.9 before an iOS release, then the Android smoke gate and both Android device
checks (§13.8), the launch cost on a phone with history (§14.5 item 1) and the rest of §14.8 and
§15.5. Since P4 the code says `SyncEngine`, `SyncEngineHolder` and `SyncEngineLoops`; sections
before §16 use the names as they then were

⚠ **The system session is gone** (2026-12-06). [`core-session-proxy-context.md`](core-session-proxy-context.md)
§15 replaced it with the proxy's caller: every host's process work, the engine's build among it,
runs once per graph inside the proxy's initialisation, and each session attaches its part of the
engine. `mintSystemSession`, `systemContext()`, `SessionInitParts` and `ownsProcessWork` no longer
exist, and the tests this doc names for them were rewritten or deleted (that doc's §15 lists which).
What follows is the record of how the track got there.

**Date:** 2026-11-29
**Tracks:** `drive-upload-progress.md` §13 (P7, built and off); `docs/tech-debt.md`, *"One sync
runtime, one session per app: what is still done for one session only"*.

Paths are shortened: `SPI` = `services/sync/sync-service-proxy/src/commonMain/kotlin/org/tenshu/sync/proxy/SyncProxyInitialization.kt`,
`CR` = `platform/core-common/src/commonMain/kotlin/org/tenshu/core/common/proxy/ClientRegistry.kt`,
`PM` = `apps/control/control-shared-proxy/src/commonMain/kotlin/app/tenshu/control/di/ProxyModule.kt`,
`PPM(android|desktop|ios)` = `apps/control/control-shared-proxy/src/<host>Main/kotlin/app/tenshu/control/di/PlatformProxyModule.kt`,
`sync/` = `services/sync/sync-service-proxy/src/commonMain/kotlin/org/tenshu/sync/proxy/`. Line numbers are of
master on the date above. **Unverified** marks a claim made without reading the code.

## 0. Recommendation

Turn the system session on (`mintSystemSession = true`), per host, and build the runtime on it.
Do **not** pass a separate `processScope` from any host. A scope alone keeps the loops alive on a
context that is destroyed under them, and it removes re-election, so the breakage is permanent
instead of healed at the next bind (§2). The system session is the only option where the context,
the loops, the runtime observer's emit consumer and the process duties share one lifetime.

It needs three things first: the platform initialisation split (the measured blocker, §1.5), two
fixes inside `ClientRegistry` (§3.9, §3.10), and the poll-cadence input moved off the building
context (§3.8). The held change that installs process duties once per runtime turned out not to
be needed once the per-process part ran on the system session alone (§4, §15.1).

## 1. What owns the runtime today

**Conclusion: the first session whose initialisation reaches `initSyncService` builds the runtime
on its own context and its own `sessionScope`; everything process-wide dies with that session.**

### 1.1 Common mechanics (all hosts)

- `initSyncService` runs inside every session's initialisation hook (`PM:653`), as one election
  under the holder's lock (`SPI:369`, `sync/SyncRuntimeHolder.kt:97-98`). A live runtime is reused
  and only per-session observers are built (`SPI:377-406`); otherwise the caller builds everything
  with `executionContext = this` and publishes it (`SPI:888-892`).
- Scopes: `backgroundScope = coroutineScope ?: sessionScope` (`SPI:414`) and
  `runtimeScope = processScope ?: backgroundScope` (`SPI:418`). No Control host passes either
  (`PPMandroid:1043`, `PPMdesktop:1098`, `PPMios:798`; a repo-wide grep for `processScope` finds
  only `SPI:347,418`). So both are the builder's `sessionScope`.
- On `runtimeScope`: scheduler (`SPI:751`), schedule drain loop (`SPI:870`), lease sweep
  (`SPI:648`), status derivations (`SPI:659-673`), lane-journal replay (`SPI:641`), grant poll and
  shared-realm files (`SPI:850-851`).
- On `backgroundScope` instead: the runtime observer's emit consumer (`SPI:584`, `SPI:951`,
  `sync/SyncObserver.kt:417`), the join and self-bind observers (`SPI:966`, `SPI:991`) and the
  shared-realm restore (`SPI:1000-1003`). Today the two scopes are the same object.
- A session scope is a child of the registry's `serviceScope` (`CR:354-356`), itself a child of
  the graph's root job (`PM:631-636`). A session ends by `unregisterClient` (`CR:436-451`,
  deferred while a detached task runs) or by `quiesceSessionsAndJoin` for all clients
  (`CR:521-523`). `destroy()` clears its observer and stream registries
  (`ExecutionContext.kt:222-226`).
- After the builder ends, `SyncRuntime.isAlive()` is false (`sync/SyncRuntimeHolder.kt:121`) and
  the **next session initialisation** rebuilds (`SPI:373-377`). Sessions that outlive the builder
  keep their view of the dead scheduler and nothing rebuilds for them.

### 1.2 Android

This section describes Android before the system session was turned on there, with what P2b (§13)
changed marked on each bullet.

- Session end: `ProxyService.onUnbind` unregisters exactly the Binder clients it served
  (`apps/control/control/src/main/java/app/tenshu/control/android/server/ProxyService.kt`, `onUnbind`). Before
  P2b, `onDestroy` quiesced every session, Control's own in-process one included, and kept the
  registry open. Since P2b it ends the sessions the service served and leaves two running: the
  system session and Control's own in-process session (§13.3).
- Which session built: whichever called `getExecutionContext` first. Traced in P2b (§13.4): that
  is Control's own session, minted from `ControlApplication.onCreate` on a `Dispatchers.Default`
  worker, unless a Binder transaction gets there first. Since P2b the order no longer decides
  anything: every first call mints and initialises the system session before its own.
- What kept ticking a dead scheduler: before P2b every session overwrote
  `SyncSchedulerHolder.scheduler` with the shared scheduler. `SyncPushWorker` reads the holder
  and calls `drainNowStalled()`
  (`services/sync/sync-service-proxy/src/androidMain/kotlin/org/tenshu/sync/proxy/SyncPushWorker.kt`);
  `DrainSync` calls `drainNow()` (`sync/SyncImplementationFactory.kt:350`). Both entry points take
  the tick mutex and call `tickOnce()` with no check of the scheduler's scope
  (`sync/SyncScheduler.kt`; the body of `tickOnce` past its hooks was not read). Since P2b the
  holder is written once, from the system session, and names a scheduler that is alive.
- `TenshuOperationWorker` dispatches through `ScheduledOpDispatcherHolder`. Before P2b every
  session installed it, and an op whose installing session had ended was cancelled and answered
  as a 30 s deferral (`sync/ScheduledOpDispatcherHolder.kt`). Since P2b the system session
  installs it once, so that answer is no longer reachable from an app unbinding.

### 1.3 Desktop

- Session end: **a socket disconnect does not end the session.** The connection handler cancels
  its own scope and forgets the connection, and never calls `unregisterClient`
  (`platform/core-common/src/desktopMain/kotlin/org/tenshu/core/common/transport/UnixSocketServer.kt:364-366`).
  The session is replaced when the same client id returns on a new channel, because the channel is
  the session identity (`UnixSocketServer.kt:290,327`, `CR:279-285`). A grep for
  `unregisterClient` callers outside `ClientRegistry` finds only `ProxyService`.
- So on desktop the runtime dies when its building app **reconnects**, not when it leaves; if the
  builder is Control's own in-process session (identity `null`, `PM:713`) it lives until exit.
- Exit is `shutdownAndJoin` (`apps/control/control-desktop/src/jvmMain/kotlin/app/tenshu/control/Main.kt:509`).
- Nothing ticks a dead scheduler: `DrainSync` is dispatched by the schedule drain loop, which runs
  on the same dead scope (`SPI:870`). The Hub reuses this wiring (`servers/hub/.../HubRuntime.kt:288`).

### 1.4 iOS and JS

- Control on iOS uses the same holder, with the strand pass off (`PPMios:643-648`). Route 1 gives
  each first-party app its own in-process proxy over the shared store, one session per process
  (`PPMios:643-645`; `ios/tenshu-sdk-ios-core/.../FirstPartyLocalRuntime.kt:427`). The graph is closed
  and rebuilt at a fence, and the close cancels the root job
  (`FirstPartyLocalRuntime.kt:467-480`, `ProxyGraphJob.kt:27-33`). Since P2c Control's graph mints
  a system session and the route-1 apps' graphs do not (§14).
- "Rule P's loops" (`ControlSharedReplica.bindLoops`, and the same call in
  `FirstPartyLocalRuntime.assembleBase`), traced in P2c (§14.3): the published runtime's scheduler
  and its schedule drain loop, read through the holder each time, stopped when the app loses the
  store's protection and started again at the next foreground. The binding holds no session's
  context and no session's scope.
- `tenshu-sdk-js` passes no holder and `coroutineScope = runtime.serviceScope`
  (`tenshu-sdk-js/src/jsMain/kotlin/app/tenshu/sdk/internal/FirstPartyPlugins.kt:414-418`): one
  whole runtime per session. Out of scope here and unchanged by this design.

### 1.5 Why `mintSystemSession` is off

It is built and off because of a measurement, recorded at `PM:637-651` and
`drive-upload-progress.md` §13: with it on, Control's desktop integration suite failed about two
tests per run, different ones each run, and passed twice in a row with it off. The stated cause is
that the system session runs the full `initialization`, so every per-session subsystem exists
twice. The stated remedy is a split into a data-plane half the system session needs (ingest writes
fire relation maintainers registered per context) and a client-facing half it must not run. The
core default is off so each host opts in after checking (`CR:59-66`). A second, inert gap: a
caller that loses the system mint race gets the winner before its initialisation finished and can
win the runtime election itself (`CR:247-253`).

⚠ The tech-debt entry this doc answers says "`ClientRegistry` mints the system session first, so
the runtime and every ingest live on that one". With the flag off (`PM:651`, `CR:254`) that
sentence describes the target, not master.

## 2. The target, and the three ways to reach it

**Conclusion: option A. B is unsafe, C adds a second lifetime for no gain.**

Target: one runtime per proxy graph, built on the system session's context, with its scheduler,
loops, runtime `SyncObserver` consumer and process duties all on the system session's scope, which
ends only at `ClientRegistry.shutdown` (`CR:504-507`) or when the graph's root job is cancelled.

| | A: `mintSystemSession = true` | B: host passes `processScope` | C: both |
|---|---|---|---|
| Code | init split in three `PPM*` files; flag per host; `CR` fixes (§3.9, §3.10); holders bound once (§3.5) | one argument per host, a graph scope from `ProxyGraphJob.scope` | A plus B |
| Runtime context | system, never destroyed while the graph lives | the first **client's**, destroyed at its unbind | system |
| Loops and consumer | one scope (`SPI:414,418` collapse) | loops on process scope, consumer on the client scope (`SPI:584`) | two scopes again |
| Re-election | unreachable (§3.6) | **removed while broken**: `isAlive()` stays true | unreachable |
| Breaks | twice-run subsystems until the split; `activeStreamCount` (§3.8) | everything below | nothing A does not, but reopens §3.1 and §3.2 by construction |

Why B fails: after the building client unbinds, the scheduler keeps ticking on a context whose
`observerRegistry` was cleared (`ExecutionContext.kt:222-226`). Ingest writes then fire no
relation maintainer and no tombstone registry, the runtime's own saves emit no block, and its
cancelled consumer makes `awaitEmitIdle` return "sealed" for work nobody sealed (§3.1).
`ClientRegistry`'s KDoc reaches the same conclusion: the lifetime that has to differ is the
context's (`CR:211-218`).

Under A the `processScope` parameter has no production caller. Delete it in the last phase, and
meanwhile put the runtime observer's consumer on `runtimeScope` (§3.1) so it cannot diverge.
Deleted in P4 (§16.1 item 4).

**The initialisation split (the real work).** Three parts, not two:

1. **Per context** (system and every client): schema-level wiring whose observers are registered
   per context, that is every `init<X>Service()` that installs relation maintainers or mergers,
   and `initSyncService` itself (which builds the runtime on the system session and only the
   observers on a client).
2. **Per client** (never the system session): `initStorageService(sessionScope, …)` readers,
   `initEntitlementStorage`, notification publishers, app registration, anything that answers a
   UI. These are the copies §1.5 measured.
3. **Per process** (system session only): schedule registrations launched on `sessionScope`
   (`PPMdesktop:943-949` region), `BackgroundSyncScheduler` (`PPMandroid:1211-1217`),
   `SyncPushScheduler.start()` (`PPMandroid:1221`), the holders of §3.5 and the duties of §4.

Which bucket each of the roughly twenty init calls belongs to was **not** decided by reading
their bodies; that classification is phase P1's deliverable, and a wrong one fails silently
(`PM:646-650`).

## 3. Every assumption that becomes false, and its fix

**Conclusion: ten items. Two (§3.1, §3.2) stay unreachable under option A but must be made true by
construction; five are behaviour changes; three are `ClientRegistry` or scheduler defects that the
flip exposes.**

### 3.1 "A wait that returns means sealed" (background item 2)

- Today: `awaitConsumer` completes the ack when the consumer scope's Job completes
  (`sync/SyncObserver.kt:646-653`), so `awaitEmitIdle` (`:633-637`) and every lane event (`:1529`)
  return normally when the consumer is gone. `SharedRealmFiles` then records its edges
  (`sync/SharedRealmFiles.kt:403-408`, wired to the runtime observer at `:649,669`),
  `ShareReconciler` saves publications (`sync/ShareReconciler.kt:630-640`), and `TransitionTask`
  returns the terminal row after `closeSyncLane` (`sync/impl/TaskOpsImplementations.kt:98-102`).
- Failure once consumer and scheduler lifetimes differ (option B or C, or any future caller that
  passes `coroutineScope`): edges and publications are recorded for blocks never queued, and the
  share never re-sends them.
- Fix: (a) the runtime observer's consumer, the join and self-bind observers and the restore
  launch take `runtimeScope`, never `backgroundScope`, on the build path (`SPI:584`, `SPI:1000`);
  (b) the wait returns a result, `Sealed` or `ConsumerGone`; `SharedRealmFiles` and
  `ShareReconciler` record nothing on `ConsumerGone` and retry on a later pass; `closeSyncLane`
  reports it so `TransitionTask` can still return the row while the lane is handed to §3.4.
- This is already live for **client** observers, whose sessions end while the runtime runs:
  `RuntimeSyncBlockEmitter` filters by `isActive` before the wait, not during it
  (`sync/RuntimeSyncBlockEmitter.kt:39-42`).

### 3.2 `sealHeldSaves` under the tick lock (background item 3)

- Today: the runtime observer is awaited directly, and the KDoc says that is safe only because its
  consumer dies with the scheduler (`sync/SessionSyncObservers.kt:48-50,63`). Other sessions are
  joined on their own scope, bounded by the session's life and not by time (`:64-66`).
- Failure: under A the direct wait stays safe. The unbounded one gets worse in practice: a
  process-lifetime tick loop held by one stuck client consumer stops sync for every app, and no
  re-election clears it.
- Fix: bound every wait (the strand pass already uses a timeout for the same question,
  `sync/StrandApply.kt:335-343`). On a timeout the enable edge is **not** consumed: skip the
  content replay (`SPI:785`), leave the latch armed, retry next tick. Row before bytes is
  kept; a `ConsumerGone` session is dropped from the wait.

### 3.3 `claimStrandApply`: first runtime of the process only (background item 4)

- Today a rebuilt runtime never runs the pass, because sessions that outlived the old runtime
  keep the old tombstone registry and observer list (`sync/SyncRuntimeHolder.kt:60-73`, `SPI:855`).
  Under A there is one runtime per graph, so the hazard cannot arise. The flag was deleted with
  re-election in P4; each engine a holder publishes runs the pass if the host allows it (§16.1
  item 3). `strandApplyEnabled = false` on iOS has a different reason (`PPMios:646-648`) and
  stays.

### 3.4 Repairs that relied on "the next session rebuilds the runtime"

- Today the lane-journal replay runs at runtime build and on the unlock edge (`SPI:638-644`), and
  the tech-debt entry accepts that a task whose session ended with staged deltas waits "until the
  next unlock or restart". Re-election was an accidental third trigger.
- Failure: on Android a process-lifetime runtime can run for days; such deltas stay local for
  that long.
- Fix: when a client session leaves `sessionObservers` (`SPI:957-958`), the runtime seals that
  session's leftover lanes on the runtime observer. Built in P3 (§15.2). The journal records
  neither a session nor a lane: it is one array in the store, and the fix does not need it.
- Same class: saves a client held during a lock live in that observer's memory
  (`sync/SyncObserver.kt:681-686`) and are lost if the session ends before unlock. Confirmed by a
  test red on unfixed code and fixed in P3 (§15.2).

### 3.5 Holders that keep the last session's context (background item 5)

- `ScheduledOpDispatcherHolder.install(this)` (`PPMandroid:1202`), `ManualIndexContextHolder`
  (`PPMandroid:1203`, `apps/control/control-shared-proxy/src/androidMain/kotlin/app/tenshu/control/indexing/ManualIndexWorker.kt:120-123`)
  and `SharedRealmEntitlements.bind(this)` (`PPMandroid:885`, `PPMdesktop:902`, `PPMios:685`).
- Failure that exists today and that A must not keep: OS-woken work after the last app unbinds is
  deferred for ever (`sync/ScheduledOpDispatcherHolder.kt:57-62`), and `SharedRealmEntitlements`
  saves through a destroyed context, which emits no block (`sync/SharedRealmEntitlements.kt:363-364`).
- Fix: bind all three from the per-process part, on the system context, once. `dispatchScheduledOp`
  keeps its session-ended guard; it simply never fires for the system session.
- `SyncSchedulerHolder`, the emitter holders and `RealmRegistryHolder` are overwritten with the
  same shared object by every session (`PPMandroid:1188-1197`); set them once, same place.

### 3.6 Runtime re-election

- It becomes unreachable on every Control host: the system session is destroyed only by
  `shutdown`, which also closes the registry (`CR:491-510`), and on iOS a rebuilt graph has a new
  holder. Deleted in P4 with the strand claim flag (§16.1). ⚠ Not all of it: a dead engine the
  system session built is still replaced by the system session minted again after a store
  refusal (§14.4), and `isAlive` stays because that replacement and the reuse check read it.

### 3.7 Ticks into a dead scheduler (background item 1)

- Gone with A: there is no dead scheduler. ⚠ Do **not** add an "inactive scope, skip the tick"
  guard to `drainNow*` before the flip: today those by-hand ticks are the only thing pushing
  after the builder unbinds on Android.
- After the flip, `ProxyService.onDestroy` no longer stops the scheduler
  (`quiesceSessionsAndJoin` cannot reach the system session, `CR:521-523`). That is the goal, but
  the service's liveness driver is cancelled there (`ProxyService.kt:208`), so a backlog raised
  afterwards relies on `SyncPushScheduler` alone. Device check, §6.

### 3.8 The poll cadence reads the building context's streams

- `activeStreamCount = streamRegistry.activeStreamCount` of the builder (`SPI:758`) selects the
  fast interval (`sync/SyncScheduler.kt:762-767`). Today only the builder's streams count.
- Failure under A: the system context has no client streams, so the fast interval is never used.
- Fix: `ClientRegistry` exposes the sum over live client sessions; the host passes that.

### 3.9 `shutdownAndJoin` does not stop the system session

- `shutdown()` cancels and destroys it last (`CR:504-507`); `shutdownAndJoin()` only quiesces
  client sessions (`CR:534-540`). Desktop and the Hub exit through `shutdownAndJoin`
  (`apps/control/control-desktop/.../Main.kt:509`, `servers/hub/.../HubRuntime.kt:208`), so the runtime's loops would
  run into a closing Koin graph, the failure `CR:397-402` describes.
- Fix: quiesce the system session last in `shutdownAndJoin`. `ClientRegistryTest` pins "survives
  quiesce but not shutdown" (`ClientRegistryTest.kt:272`); whether it covers the join path is
  **unverified**.

### 3.10 The system mint race

- `CR:247-253`: a loser can reach the election before the system session's initialisation does.
- Fix: serialise `systemContext()`'s mint and initialisation under a reentrant lock (the same
  thread re-enters from the hook, `CR:325-330`); `kotlinx.atomicfu.locks` is already used in this
  module (`StreamRegistry.kt`). And belt and braces: when the host opted in, `initSyncService`
  refuses to build a runtime on a context whose client id is not `SYSTEM_CLIENT_ID` (`CR:73`).

## 4. The held pull request (process duties once per runtime)

**Conclusion: correct as written once the system session builds the runtime; wrong before that;
land it after the flip with two small adjustments.** ⚠ Superseded by P3 (§15.1): after P1 and P2
the per-process part already installs the duties once, on a context that outlives every app, and
the owner the adjustments name ends exactly when the scheduler does. Not built.

- What it does (from its description and `SPI:891` on its branch; the rest of its diff was not
  read): `processDuties` is non-null only for the building session, hosts install invite pickup,
  mail tick, orphaned-file sweeper and entitlement renewal through it, and each hook is skipped
  and removed when its owner, the builder's `sessionScope`, ends.
- Before the flip the review finding holds: on master every session installs its own copy on the
  shared scheduler (`PPMandroid:1147-1185`), so after the builder unbinds the by-hand ticks of
  §1.2 still run the surviving sessions' copies. With one copy owned by the builder, all four stop.
- After the flip: the four duties capture the system context and `MailSyncTick`'s
  `scope = sessionScope` (`PPMandroid:1153`) is the system session's. Owner never ends while the
  graph lives. Nothing to change in the mechanism.
- Adjustments: (1) pass `runtimeScope` as the owner instead of `sessionScope`, so the duty
  lifetime is the runtime's by name; identical under A. (2) Install duties from the per-process
  part of §2 rather than guarded by a null check at four call sites, once that part exists. Its
  own open review points (the how-to and the wiring test's regex) are independent of this doc.

**Order:** P0 hardening (§3.1, §3.2), P1 init split, P2 flip with the `ClientRegistry` fixes and
§3.5 and §3.8, then the held change, then P4 deletions.

## 5. iOS route 1

**Conclusion: "process lifetime" there means "graph lifetime", and the system session already has
it. Do not turn the system session on for route-1 apps without a reason, and unify nothing across
app processes.**

- The owner must die at a fence rebuild: the old graph is closed, its root job cancelled, a new
  one built (`FirstPartyLocalRuntime.kt:467-480`). The system session's scope is a child of
  `serviceScope` (`CR:354-356`, `PM:631-636`), so it does. A process-global scope would keep an
  old runtime writing through a released handle. Never use one.
- A route-1 process has one session and no unbind (verified in P2c by reading, §14.3: nothing on
  iOS calls `unregisterClient` or a quiesce), so A buys nothing there and costs a second
  initialisation pass. The flag must therefore be a host choice, not the constant at `PM:651`.
  Control on iOS can host several sessions (`PPMios:643-645`) and opted in with P2c (§14).
  ⚠ Control and the route-1 apps assemble the same iOS platform module, so the choice is bound in
  Control's own module and never in that one.
- Must stay per process: the runtime itself, `strandApplyEnabled = false` (`PPMios:646-648`), the
  per-writer catch-up row keyed by host app id and its heartbeat (`SPI:670-673`, `SPI:309-316`),
  and `bindLoops` reading the holder lazily (`FirstPartyLocalRuntime.kt:449`).

## 6. Tests the build must have

Behaviours, one per §3 item, all in `:sync-service-proxy` or `:core-common` unless noted:

1. A wait on an observer whose consumer ended reports `ConsumerGone`; `SharedRealmFiles` and
   `ShareReconciler` record nothing for it and do so on the next pass (§3.1).
2. A runtime built with distinct `coroutineScope` and `processScope` still seals a save after the
   former is cancelled (§3.1a).
3. An unlock tick with a client consumer that never answers ends within the bound, publishes no
   held content, and completes on a later tick (§3.2).
4. With a system session, the strand pass runs once and no second runtime is built while N
   clients connect and unbind (§3.3, §3.6).
5. A client session that ends with deltas staged has them sealed without an unlock (§3.4).
6. With every client unregistered, a scheduled op dispatched through the holder completes and an
   entitlement renewal's save produces a pending block (§3.5).
7. `drainNowStalled()` after all clients unbind runs the process duties (§3.7, §4).
8. A stream opened on a client session selects the fast poll interval (§3.8).
9. `shutdownAndJoin` returns only after the runtime's loops completed (§3.9).
10. Two threads racing the first `getExecutionContext`: the runtime is always built on the system
    context (§3.10), in the shape of `SyncRuntimeElectionConcurrencyTest`.
11. Flag on: the desktop integration suite passes three times in a row (the §1.5 A/B).
12. A source audit, like `SyncSchedulerHolderWiringTest`, that no host's per-client part is
    reachable from the system session's initialisation.

Device or macOS only: (a) Android, two apps bound, kill the first-bound, wait for
`ProxyService.onDestroy`, enqueue a push: `SyncPushWorker` drains and the invite pickup and
sweeper lines still appear; (b) Android, an OS-woken `TenshuOperationWorker` op with no app bound
runs instead of deferring; (c) the Android smoke gate (House Rule 8); (d) iOS:
`compileTestKotlinIosSimulatorArm64`, `iosTestCheck`, a fence rebuild with the flag on in Control,
and `scripts/ios-smoke.sh` for one route-1 app with the flag off.

## 7. Phases

| Phase | Ships | Exit criterion |
|---|---|---|
| P0 | §3.1 (result type, consumer on `runtimeScope`), §3.2 bound. No host wiring change; two behaviour changes on today's hosts (§9). | Tests 1 to 3 green; `scripts/run-gate.sh` green. |
| P1 (built, §10) | Initialisation split into per-context, per-client, per-process parts on all three hosts, flag still off (clients run all three). Pure refactor. | Gate green; test 12; desktop suite passes three times in a row. |
| P2a (built, §11) | Flag on for desktop and the Hub; §3.5, §3.8, §3.9, §3.10. | Tests 4, 6, 8 to 11. |
| P2b (built, §13) | Flag on for Android; §3.8 for Android; `ProxyService.onDestroy` keeps the process's own two sessions. | Smoke gate; both Android device checks. ⚠ All three owed (§13.8): they need an emulator or a device. |
| P2c (built, §14) | Flag on for Control on iOS, bound in Control's own module; §3.8 for iOS; a system initialisation the store refused is not final. | iOS checks above. ⚠ Not run on a phone (§14.8). |
| P3 (built, §15) | §3.4. The held duties change was re-derived against P1 and P2 and is not needed (§15.1). | Tests 5 and 7. |
| P4 (built, §16) | Delete re-election, the strand claim flag and `processScope`; correct the tech-debt entry and `drive-upload-progress.md` §13; the `SyncEngine` rename (§12.4). | Test 4 still green with the fallback removed. Green (§16.4). |

No stored-row or wire shape changes, so no version bump (House Rule 9); no key, relay data shape
or protocol is touched, so no threat-model amendment.

## 8. Open questions for the maintainer

1. **Route-1 apps: flag off (recommended).** One session, no unbind, nothing to gain; keeps the
   iOS blast radius to Control. Alternative: on everywhere for one code path.
2. **Hub: flip with desktop in P2a (recommended)**, since it shares the wiring and the exit path.
   Alternative: its own phase.
3. **A desktop socket disconnect never unregisters the session (§1.3). Leave it out of this track
   (recommended)**: with the system session it stops mattering to sync. Is it intended?
4. **The §3.10 lock blocks a binder thread for one system initialisation at cold start. Accept it
   (recommended)**: `electing` already blocks those threads for the build
   (`sync/SyncRuntimeHolder.kt:85-88`). Alternative: mint eagerly at graph start, which
   `CR:222-224` warns against.

## 9. As built (P0)

**Conclusion: §3.1 and §3.2 are in, with no host wiring changed. One thing in the code was not as
§3.2 assumed (item 6), and it adds an open question (item 8).**

⚠⚠ **P0 does change behaviour on today's hosts, in two ways**, both at the unlock edge, which is
also the first tick of every process:

- **The unlock wait is bounded and retried.** The edge used to wait for every session's held saves
  once, for as long as it took. It now waits 1 s per tick and, when that runs out, is taken again
  on the next tick (item 6).
- **The tick's content-journal drain waits for the edge.** Step 1c of the tick is skipped until
  the edge is consumed, and so is the user's one-shot "upload over cellular" override, which stays
  set for the tick that drains (item 6).

What a tick that does not consume the edge leaves undone: the held-content replay, the other
sessions' replay, the own-device-row repair, the hardware publish, the owed-tombstone resume and
that drain. The remaining exposure is item 8.

Decisions the design left open, in the order of §3:

1. **The result.** `EmitWaitResult` (`Sealed`, `ConsumerGone`) in `:sync-service-common`, in
   process only. `SyncBlockEmitter` gains `awaitEmitIdleResult()` and `closeSyncLaneResult()`,
   both with a default that calls the old method and answers `Sealed`, so an emitter without an
   async consumer needs no change. `awaitEmitIdle()` and `closeSyncLane()` are unchanged for
   callers and delegate. `SyncBlockEmitterHolder.awaitEmitIdleResult(executionContext)` is the
   same for an operation. No operation interface and no schema changed.
2. **What `Sealed` means.** The consumer reached the wait and its scope was still active once the
   ack was in. A consumer cancelled inside an event acks it on its way out, so "the ack arrived"
   alone is not enough. A scope that ends just after an honest ack reads as `ConsumerGone`: the
   cost is one retry. A save the consumer refused (no realm) is still its own logged line, as
   before; the result does not carry it.
3. **Several consumers.** `Sealed` only when every one asked says so
   (`RuntimeSyncBlockEmitter`, the holder, a task with several lane emitters). The holder's
   emitter does not know which session the caller means, so one that left during the wait leaves
   the answer open.
4. **Each caller on `ConsumerGone`.**

   | Caller | Does |
   |---|---|
   | `SharedRealmFiles.pushEdges` | records no edge as sent, re-emits the rows on a later pass, and so does not move the realm to `COMPLETE` |
   | `ShareReconciler.pass` | saves no publication and returns "run again"; the next pass adopts the unpublished rows and sends them |
   | `TransitionTask` | returns the terminal row and logs that the lane was not sealed; its deltas stay in the lane journal until §3.4 |
   | `ShareFolderIntoRealm` | succeeds, as before P0, and logs that its rows were not sealed (see below) |
   | `UploadFile`, `ContactPhotoStorage` | as on their existing timeout: the journal records the intent and the bytes go; logged |
   | `RecordWorkout` | sends the streams (there is no row order left to keep) and logs |
   | `SharedRealmGrantManager.drainOwnEmitters` | "not drained", so a re-seal pass is not recorded as complete |
   | `StrandApply.everySessionIsIdle` | "not idle", as a cancelled wait already was |

   The last two are not in §3.1; they act on "sealed" too. The operations that carry on
   leave the §3.4 defect as it was: a row whose session ended before its block was sealed reaches
   peers at its next save.

   ⚠⚠ **`ShareFolderIntoRealm` must not fail at that wait.** Its rows are saved by then, and the
   wrapper's `fileId` is generated per call, so a failure reports a stored share as not made and
   the retry mints a second wrapper tree. It also fails a share that did go out whenever the
   answer is a false `ConsumerGone` (item 2). The reconciler covers only part of the unsealed
   rows: its next pass adopts each one (none has a publication) and saves again only a file's row,
   and only in a realm whose rows push content edges, because an adopted row counts as unedged. A
   folder's row, the wrapper's included, matches as it stands and is not saved again.
   **Owed before P2:** make the share idempotent (a wrapper id derived from the realm and the
   folder, as the reconciler derives its row ids), after which failing and retrying is safe and
   the unsealed rows can be re-sent by the retry.
   **Done 2026-11-30** ([`drive-shared-realm-file-model.md`](drive-shared-realm-file-model.md) §6
   item 3, *As built*): a second run addresses the first run's rows and saves each again. The op
   still succeeds at that wait; whether it should now fail there is open.
5. **§3.1a.** `initSyncService` passes `runtimeScope` where the build path passed
   `backgroundScope`. The runtime observer's consumer, its entry in `SessionSyncObservers`, the
   join and self-bind observers and the restore launch all take that one parameter, so they moved
   together. No host passes `processScope`, so on every host this is the scope it was.
6. **§3.2, the bound.** `SessionSyncObservers.sealHeldSaves` has one deadline for the whole seal,
   `SEAL_HELD_SAVES_BOUND_MS` = 1 s, the strand pass's figure for the same question under the
   same lock. Short on purpose: running out loses nothing (a held save is handed to its consumer
   once and stays there), while a process with one wedged session pays the bound on every tick.
   A session that is gone, or cancelled during the wait, is dropped from it. Waits the bound cut
   short are cancelled, so none stays parked on its session. The scheduler's `onEnabled` now
   answers whether the edge was consumed; `false` leaves the latch armed.
   ⚠⚠ **The barrier is placed once per edge and kept across ticks.** A wait that queued its own
   barrier on every tick put it behind everything saved since the last one, so a session that kept
   saving with a consumer slower than the bound (a bulk import, a photo backup) never satisfied
   the edge for as long as the load lasted. `sealHeldSaves` hands an observer's held saves over,
   places one barrier right behind them (`SyncObserver.placeEmitBarrier`) and keeps it; later
   ticks wait on that one (`awaitEmitBarrier`) and queue nothing. Once it is reached the observer
   is done for this edge, whatever is queued behind it. The runtime's own observer is treated the
   same. The kept barriers are a list on `SessionSyncObservers`, at most one per observer, under
   its lock: cleared when the edge is consumed, dropped with a session that ends or stops
   answering, and discarded by a tick that sees the realm locked. A lock and unlock that no tick
   saw is covered too: an observer that hands over a save on a later call gets a new barrier
   behind it, since the kept one is ahead of that save (`UnlockReplayOrderTest`).
   ⚠⚠ **Not as the design read it:** a content held under the lock is also in the durable content
   journal (`SyncObserver.emitFileContentOwned` journals first, always), and the tick's own
   content drain (`SyncScheduler` step 1c) publishes it in the same tick whatever the edge did.
   Skipping the edge's replay alone did not keep row before bytes. The tick therefore skips that
   drain too while the edge is unconsumed. The one-shot forced drain is consumed only by a tick
   whose edge is consumed, so an override asked for meanwhile is not used up by a tick that
   drained nothing. ⚠ A tick that skips the drain for a storage backoff still consumes it, as
   before P0; that was left alone.
7. **Reproduced or pinned.** Tests 2 and 3 of §6 and both halves of test 1's "record nothing"
   failed on the code before P0 (`LaterSessionRuntimeDutiesTest`, `UnlockReplayOrderTest`,
   `ShareReconcilerTest`). The result type itself is a pin of the new contract
   (`SessionEmittersTest`): before P0 there was nothing to assert against. Test 2 passes a
   `processScope` in the test only.
8. **Open, new.** A session that is slow or busy is waited out (item 6). What is left is a
   session that is alive and can **never** answer: the unlock edge is then never consumed, every
   tick pays the bound, and neither the held content nor the content journal uploads, for any
   app, until that session ends. Before P0 the same session stopped every tick outright, so this
   is strictly less, but it has no end.
   A candidate for such a session: the emit consumer rethrows every `CancellationException` out of
   its loop, and a coroutine that ends that way ends alone, without cancelling its scope. The
   wait watches the scope's Job, not the consumer's, so it reads that consumer as alive. Confirmed
   by reading as far as the mechanism goes (`SyncObserver`'s consumer loop and `awaitConsumer`).
   **Not confirmed:** that anything inside an event throws one while the scope is active.
   `SyncObserver.kt` itself has no `withTimeout` and no wait on a foreign Job on that path; what
   the events call into (store, crypto, registries) was not read for it.
   Give up on a session after N unanswered ticks, and have the wait watch the consumer's own Job
   (recommended, with P2, when the loop becomes process-lifetime), or leave it.
9. **Unchanged on purpose.** A wait on a scope that is cancelled and not yet complete still
   returns only when the Job completes; every caller that could be held by it waits on the
   session's own scope or under a bound. `claimStrandApply`, re-election and every holder are
   untouched (P2 to P4).

No stored row, wire shape, key or relay behaviour changed, so no version bump and no threat-model
amendment, as §7 said.

## 10. P1 as built: the classification

**Conclusion: every statement of the three hosts' hooks now sits in one of three blocks, in the
order it always ran, and no behaviour changed. By reading, nothing in today's hooks is per client:
what §2 listed there is per process, or per context and per process once split (§10.3). The split
alone does not make the flip safe; §10.6 lists what P2 still owes.**

Line numbers in this section are of the files as this phase left them.

### 10.1 The shape

- `SessionInitParts` (`apps/control/control-shared-proxy/src/commonMain/kotlin/app/tenshu/control/di/SessionInitParts.kt`)
  has three inline blocks. `perContext { }` always runs. `perClient { }` runs unless the context is
  the system session (`clientId == ClientRegistry.SYSTEM_CLIENT_ID`). `perProcess { }` always runs
  in P1: a client session therefore runs all three exactly as before, and "once per process" is
  P2's change to that one function.
- A host's hook starts with `val parts = sessionInitParts()`. After it, every top-level statement
  is one of the three blocks or a bare DI lookup (`val x = get<T>()`).
- **The blocks are interleaved, not three functions run one after another.** Three functions in
  the order context, client, process would have moved, on every host: the five schedule launches
  and two holder binds to after `initSyncService`, and `initStorageService` and the entitlement
  writers to after it as well. Observers fire in registration order and a launch placed before
  `initSyncService` races it differently from one placed after, so none of that could be shown
  harmless by reading. The order was kept and the membership is expressed by the block instead.
- The three hosts differ in order (Android registers the subscription refresh before
  `initStorageService` and `initAppService` before the error recorder) and in content, so the
  hooks stay per host. Only the three blocks and the entitlement split are shared, in `commonMain`.
- One evaluation moved: `initEntitlementStorage` is called as its two halves (§10.4), so the
  writer's arguments (`publisherClient.account`, the host's mint-client factory,
  `publisherClient.redeemedEntitlements`) are now evaluated after the reader has run instead of
  before. The three factories read configuration and construct an object; the two properties are
  getters. `get<PublisherClient>()` itself stays where it was.
- With the flag on, as it could be set on master, the system session ran the whole hook. It still
  does, minus `perClient`, which is empty (§10.3). So P1 changes nothing under either setting.

### 10.2 The table

Parts: **C** per context, **P** per process. Lines are desktop / Android / iOS; `-` means the host
has no such call. **UNSURE** marks a claim not established by reading; every such call sits in the
block that keeps today's behaviour, which for an unsure call is `perContext` (runs everywhere).

| Call | Lines | Part | What it does, who needs it, what breaks |
|---|---|---|---|
| `SharedRealmEntitlements.bind(this)` | 925 / 888 / 688 | P | Stores the context renewals read and save entitlement records through (§3.5). A singleton, so one bind is enough, from a context that outlives every app: the system one. Today the last session wins and its context is destroyed under the holder. |
| `OrphanedBytesSweep(…)` | 938 / - / - | C | Construction only, no side effect. It is an argument of `initSyncService` (used by the session that builds the runtime) and the switch for the recorder below. |
| `initFileService(…)`, with `orphanedBytesRecorderFactory` on desktop | 954 / 900 / 699 | C | Seeds `/` if absent, installs the history cap and cascade observer, the deleted-folder reaper, the sync-settings fold and the ingested-delete recorder, spends the one-shot sweep repair (guarded by a stored version). A context without it: a folder tombstone from a peer deletes the folder row and leaves every descendant and its bytes; on a client context the same for a local delete. **Two jobs:** it also constructs the `OrphanedFileSweeper`, a process duty, which it returns and the process part installs. Not split: that is the file service's signature, and construction does nothing but log a line. |
| `RootFolderSeed.bind(this)` | 969 / 903 / - | P | Holder of the context a store wipe reseeds `/` through. Same class as §3.5 and missing from its list. Once, from the system context. |
| `sessionScope.launch { register…Schedule() }` (offline keeper, thumbnail backfill, media index, document index (`drive-content-search.md` §14; Android and desktop only, right after media index), contact photo sweep, subscription refresh) | 972, 975, 978, 1012, 1074 / 907, 910, 913, 952, 972 / 708, 737, 788 | P | Each runs `Schedule` with a dedup key, so one registration per process is enough and N are N no-op writes. Safe from the system context because the op runs through a context that has the context part. **UNSURE:** whether the row `Schedule` saves must reach this context's `SyncObserver`; every one of these launches precedes `initSyncService` today and races it, and that race was kept. |
| `installNewArrivalsIndexing(…)` | 987 / 920 / - | C | `NewArrivalsObserver` queues an image path from a file-modification save of any origin. On the ingesting context it sees photographs that sync in, on a client's it sees uploads; a context without it leaves its arrivals to the scheduled pass. **Two jobs:** the argument constructs a debouncer per context on `sessionScope` over the one `ArrivalQueue`, and on desktop the batch runs through the context that built it. **UNSURE:** what several debouncers over one queue cost beyond an empty batch. Not split: one debouncer for the process is a new `single`, which is not a move. |
| `initIdentityService`, `initIngestService`, `initPreferenceService`, `initHubManagementService`, `initHomeDeviceService`, `initRoutineService`, `initMailService`, `initPhotoService`, `initAppService` | 993 to 1007, 1018, 1097 / 929 to 947, 958, 1023 / 714 to 732, 743, 798 | C | Each is `installRelationMaintainer()` and nothing else. `ClientRegistry.mintSession` already installs it on every context before publishing, the system one included (`CR:388`), so these are no-ops today and stay as each service's declaration. |
| `initNotificationService(…)` | 994 / 930 / 715 | C | The maintainer, and `NotificationRetention`, which prunes after local notification saves (it skips ingested ones) on `sessionScope`. Needed wherever a notification is saved, which includes the runtime's own notices on the ingesting context. |
| `initTimelineService(mergerRegistry)` | 995 / 931 / 716 | C | Registers the moment and trip mergers on the process registry (before the first ingest merge), installs the reconciliation and place-role observers, runs `inferNow()` once. Without it on the ingesting context synced moments are never reconciled. **Two jobs:** the start pass runs once per context. Not split: it is inside the service's function. **UNSURE:** that a second `inferNow()` costs only time. |
| `initHealthService()` | 996 / 932 / 717 | C | Import-run retention, latest-sample and workout-rollup observers; two start passes, each guarded (`backfillIfEmpty`, `deriveIfStale`). Without it on the ingesting context synced samples never reach the derived relations. |
| `initPlaceService(…)` | 1000 / 936 / 721 | C | `PlaceReconciler` plus `reconcileAll()` once per context, and four mergers. As the timeline row. |
| `initContactService { … }` | 1006 / 946 / 731 | C | The superseded-photo recorder, an observer on contact saves. |
| `initCalendarService(…)` | 1024 / 962 / 747 | C | `ReminderRearmObserver`: a calendar save or delete on this context re-plans reminders. Without it on the ingesting context a synced event arms no reminder. **Three jobs:** desktop's `planRemindersOnStart = true` plans once per context at start, and Android's `actionHandler` argument points the process's `CalendarReminderActionHolder` at this context (last session wins, a §3.5 holder missing from §3.5). Not split in P1: both are arguments of the calendar service's function. **Owed in P2** (§10.6). |
| `initStorageService(sessionScope, …)` | 1029 / 975 / 750 | P | One collector of the storage provider's figures, writing `StorageCapacityHolder.figures` and the `StorageStatus` singleton row straight to the store. **§2 lists it as per client; by reading it is per process.** `StorageSyncGate.shouldSync` reads that holder and `null` blocks (`apps/control/control-shared-proxy/src/commonMain/kotlin/app/tenshu/control/data/StorageSyncGate.kt:60,75`), so a process whose only collectors belong to clients stops syncing the personal realm when no app is bound, which is the case the flip exists for. Safe once: provider, holder and row are all singletons. N of them are the "storage readers" of §1.5. |
| `initEntitlementStorageReading(…)` | 1037 / 983 / 754 | C | Sets the trusted issuers, then an observer and a seed that derive the provider's figures from the stored entitlement and feed the record-credential fallback. An observer sees only saves made through its own context, so without it on the ingesting context an entitlement that syncs in moves no figure until restart; on a client's context the same for one an op saves there. |
| `initEntitlementStorageWriting(…)` | 1053 / 999 / 770 | P | Three coroutines per call (mint on account change, mint when the owner resolves, the renewal loop) and the redeemed-grant collector. N calls mint N times: the "entitlement collectors" of §1.5. Once, from the system context, whose reader then sees the save. **§2 lists the unsplit call as per client.** |
| `errorEventRecorder = loggingServiceProxyImplementationFactory(this, …)` | 1085 / 1027 / 791 | C | Fills this context's recorder slot and installs the logging maintainer. Without it an error thrown by an op that ran on this context (every scheduled op, on the system one) is recorded nowhere. |
| `ConstraintSyncGate(…)`, the pause gate (desktop), `StorageSyncGate(…)`, `RealmRegistrar(…)`, `grantedRelayFactory` | 1104 to 1136 / 1036 to 1056 / 802 to 811 | C | Arguments of `initSyncService`. The constraint gate is also the content gate of this session's own `SyncObserver` and collects on `sessionScope`, so it lives and dies with the session. **UNSURE:** on the system session `get<TenshuClient>().preferenceService` resolves the in-process client, whose first use mints Control's own client session from inside the system session's initialisation. `CR:325-330` says publish-before-initialise makes that re-entry safe; nothing exercises it. |
| `initSyncService(…)` | 1148 / 1068 / 823 | C | Builds the runtime on the first context and the per-session observers on every later one (§1.1). |
| Tick hooks: invite pickup, mail tick, orphaned-file sweeper with its `historyPulled`, entitlement renewal | 1247 to 1287 / 1173 to 1213 / 917 to 957 | P | The duties of §4. Each captures this context; one copy, on the builder, is the target. Today one copy per session piles up on the shared scheduler, and P1 leaves that as it is. |
| `EntitlementRecordCredentialProvider.onRecordUsable = { … }` | 1281 / 1207 / 951 | P | A singleton's callback, overwritten by every session with a lambda over the same shared scheduler. |
| `components.realmRegistry.sharedRealmEntitlements = get()` | 1285 / 1211 / 955 | P | The same singleton onto the shared registry, every time. |
| The emitter holders, `RealmRegistryHolder`, `SyncSchedulerHolder` | 1289 to 1295 / 1215 to 1224 / 959 to 963 | P | §3.5: the same shared objects each time. ⚠ With the flag off these writes are also what moves the holders to a re-elected runtime, which is why the process part cannot run once before re-election is unreachable. |
| `ScheduledOpDispatcherHolder.install(this)`, `ManualIndexContextHolder.executionContext = this` | - / 1229, 1230 / - | P | §3.5. |
| `BackgroundSyncScheduler(…).start()` | - / 1238 / - | P | One collector that re-registers `DrainSync` under a dedup key when the constraint preference changes. |
| `SyncPushScheduler.start()` | - / 1248 / - | P | A process single, idempotent. |

### 10.3 Where this differs from §2

- **The per-client part is empty on all three hosts.** §2 put `initStorageService`,
  `initEntitlementStorage`, notification publishers and app registration there. App registration
  is `onSessionEstablished` in `ClientRegistry`, which already skips the system session. No
  notification publisher is started by a host's hook. The other two are in the table: per process,
  and per context plus per process. Nothing else in the hooks answers a UI.
- The block exists, is skipped on the system session (a behavioural test) and is audited, so the
  first call that only an app's session needs has a place and cannot be reached from the system
  session.
- **For the maintainer to rule on:** if `initStorageService` or the entitlement writers were meant
  to be per client for a reason reading did not show, moving a statement between blocks is a
  one-line change per host plus its line in the audit's list.

### 10.4 Calls with two jobs

- **Split:** `initEntitlementStorage` into `initEntitlementStorageReading` (per context) and
  `initEntitlementStorageWriting` (per process), in
  `apps/control/control-shared-proxy/src/commonMain/kotlin/app/tenshu/control/data/EntitlementStorageInitialization.kt`.
  The old function stays as the two in sequence, for its tests.
- **Not split, and why:** `initFileService` (returns the sweeper), `initTimelineService`,
  `initHealthService`, `initPlaceService` (a start pass each), `initCalendarService` (start plan,
  action holder) and `installNewArrivalsIndexing` (its debouncer). Each second job is inside
  another module's function or needs a new binding. A pure refactor could not take them apart.

### 10.5 Test 12 as built

`SessionInitPartsWiringTest` (`:control-shared-proxy`, `desktopTest`), three tests:

1. **The audit.** For each host it blanks comments and literals, splits the hook into top-level
   statements and requires each to be one of the three blocks or a bare `get<T>()` lookup. A
   statement outside the blocks, a block with something chained onto it, a block nested in
   another and a host that constructs `SessionInitParts` itself all fail. Inside the blocks it
   compares the statements, in order, with a pinned list per host of `part | first line`. So it
   checks which block a call is in, never the name of a receiver, and a new call fails until it is
   classified. The same lists pin the order the split had to keep.
2. **Reachability.** `SessionInitParts` built for `SYSTEM_CLIENT_ID` runs `perContext` and
   `perProcess` and not `perClient`; for an app id or none it runs all three. With (1) this is
   "no host's per-client part is reachable from the system session".
3. **The scanner** on a snippet with a brace in a string, a template, a commented-out block and a
   stray call.

⚠ What the audit does not see: a call added INSIDE a pinned multi-line statement (the body of
an `if`, of a `?.let { }`, an argument of `initSyncService(`, something chained on a closing
line), a branch on `parts.isSystemSession` inside a block, and a side effect of creating a Koin
single in a top-level `get<T>()`. It pins which block a statement is in, not everything a
statement does.

⚠ It names a statement by its first line, so a change that rewrites a statement's first line also
edits the lists; the failure message prints the lists as they should read. (The held duties
change would have rewritten four per host; it was not built, §15.1.)

Not built: a context that runs only the per-context part and shows an ingest-origin save reaching
its observers. The relation maintainer half holds by construction (`CR:388`). The half that
matters is the policy observers on a system session, and there is no seam to mint one in the
desktop harness while the flag is a constant. **For P2a**, with the flag a host choice: mint the
system context, delete a `Folder` and save a calendar `Event` through it with origin
`SYNC_INGEST`, and assert the descendants are reaped and a re-plan is signalled.

### 10.6 What the flip still owes on top of the split

1. `perProcess` runs only on the system session when the host minted one, and on every session
   when it did not (route-1 apps, §5). That is the one place the flag has to reach.
2. The holders bound in the process part move with it for free. `CalendarReminderActionHolder`
   does not: pass `actionHandler` only from the context that runs the process part.
3. Desktop's `planRemindersOnStart`, the three services' start passes and the arrival debouncer
   still run once per context. Whether that residue alone tips the desktop suite is what test 11
   measures.
4. The holders are written once, so re-election must be unreachable first (§3.6), or a rebuilt
   runtime is never published to them.
5. The two UNSURE rows about ordering and re-entry (schedule launches, the constraint gate) are
   exercised for the first time by the flip.
   ⚠⚠ **For the constraint gate the open risk is the election, not the re-entry.** Found by
   review, by reading: `ConstraintSyncGate` launches a collection on `sessionScope` that reads
   preferences through the in-process `TenshuClient`, whose session provider mints Control's own
   CLIENT session. On a system session that happens a few statements before the system session's
   own `initSyncService`. The client session's hook can then run through to `initSyncService` on
   another thread and win the `SyncRuntimeHolder` election, and the runtime sits on a client
   context, which is what the flip exists to prevent. It is timing-dependent, so it fits the
   measurement of §1.5 ("about two tests per run, different ones each run") at least as well as
   the recorded cause does. Not confirmed: the dispatcher of `sessionScope` was not traced.
   Android's `BackgroundSyncScheduler` reads the same client, after `initSyncService`.
   **So P2 does not assume that running the process part once fixes the suite**: test 11 has to
   tell the two causes apart (assert which context holds the runtime after a system-session
   start, with and without the gate's collection), and the gate is built after `initSyncService`
   or reads preferences without minting a client if the race is real.
6. `SystemTestPlatformModule` has its own hook and was not split; it mints no system session.

## 11. As built (P2a)

**Conclusion: desktop Control and the Hub mint a system session, the sync runtime and every
process duty of the desktop hook live on it, and nothing changed on Android, on iOS or in a route-1
app, where the flag is still off. The election race of §10.6 item 5 is real, and it is wider than
the constraint gate: moving the gate would not have closed it. §3.10's lock closes it (§11.2).**

File names in this section are of the files as this phase left them.

### 11.1 What was built, by section

1. **The flag is a host choice.** `ClientRegistry.mintSystemSession` is public and is taken from a
   Koin `Boolean` named `MINT_SYSTEM_SESSION` (`SessionInitParts.kt`); a host that binds nothing
   gets `false`. Desktop's `PlatformProxyModule` binds `true`. The Hub assembles that module
   (`HubRuntime.assemble`), so it has the session without a line of its own; `HubRuntimeAssemblyTest`
   pins that the Hub's runtime is on the system context and stops with the Hub. Android's and iOS's
   modules bind nothing, which `SessionInitPartsWiringTest` pins.
2. **Every context carries the choice.** `ExecutionContext.hostMintsSystemSession` is set by the
   registry that minted the context, and `ExecutionContext.ownsProcessWork` is the one question
   everything else asks: true on the system session of a host that mints one, and on every session
   of a host that does not. It lives on the context, not in a second Koin lookup, so it cannot
   disagree with the registry that the context came from.
3. **§10.6 item 1.** `SessionInitParts.perProcess` runs where `ownsProcessWork` is true. The hook's
   first line is unchanged, so no pinned first line of `SessionInitPartsWiringTest` moved.
4. **§10.6 item 2.** Android passes `actionHandler` to `initCalendarService` only where
   `parts.runsProcessPart`. With the flag off there every session still passes it, so Android's
   behaviour is what it was; the argument is in place for P2b.
5. **§3.5.** On desktop the per-process part holds `SharedRealmEntitlements.bind`,
   `RootFolderSeed.bind`, the emitter holders, `RealmRegistryHolder`, `SyncSchedulerHolder`, the
   storage collector, the entitlement writers, the five schedule registrations and the four tick
   hooks. All of them now run once, from the system context. `ScheduledOpDispatcherHolder` and
   `ManualIndexContextHolder` are bound only by Android's hook; they sit in its per-process part and
   move with P2b. Test 6 exercises the dispatcher and the entitlement binding against a hook of
   the same shape in `:sync-service-proxy`, not against Android's.
6. **§3.8.** `ClientRegistry.clientStreamCount` is the sum of the open streams of every live client
   session, kept by one collector per session on that session's scope (so it settles a dispatch
   after the registries it sums, and a session that ends takes its streams out). `initSyncService`
   has a new `activeStreamCount` parameter, default the building context's own count; desktop
   passes the sum. Android and iOS pass nothing, so their input is what it was.
7. **§3.9.** `shutdownAndJoin` quiesces the system session after the client sessions. Teardown
   takes the system session under the mint lock, so a mint whose hook is still running on another
   thread finishes and is then torn down.
8. **§3.10, the lock.** `ClientRegistry.systemContext` holds a reentrant lock for the mint and the
   whole of its initialisation. A caller on another thread is handed the system session only when
   its hook has returned; the hook's own thread re-enters and gets the session it is initialising.
   After that the path is one atomic read.
9. **§3.10, the refusal, and §3.6.** With a `SyncRuntimeHolder`, `initSyncService` on a context
   that does not own the process's work throws `IllegalStateException` instead of building: both
   when no runtime is published and when the published one is dead. So on a host with the flag on
   re-election is unreachable, and the holders, which are now written once, cannot be left naming
   a runtime that was replaced (§10.6 item 4). On a host with the flag off the rebuild is kept and
   logs one line that names both sessions. `SyncRuntime.builderClientId` records the context a
   runtime was built on; the tests assert on it.

### 11.2 The election race: what was measured

Desktop Control's real wiring in the integration harness (`startAppIntegrationKoin`), a fresh graph
per start, counting which context `SyncRuntimeHolder.runtime` was built on. "Held" stops the
system session's hook for 300 ms between the gate's construction and `initSyncService`, by making
the first resolution of `SyncPauseState` sleep. "Lock off" is a temporary build with the lock of
§11.1 item 8 and the refusal of item 9 both bypassed; it was not committed.

| Lock | Gate's collection | Start | Starts | Runtime on the system context | On Control's client session |
|---|---|---|---|---|---|
| off | on | plain | 200 | 195 | 5 |
| off | on | held | 20 | 0 | 20 |
| off | off | plain | 200 | 199 | 1 |
| off | off | held | 20 | 0 | 20 |
| on | on | plain | 200 | 200 | 0 |
| on | on | held | 20 | 20 | 0 |

- **The race is real.** Without the lock a plain start put the runtime on Control's client session
  5 times in 200. Each of those is a process whose runtime sits on an app's context while every
  holder and duty is bound from the system one.
- **The gate is not the only minter.** With the gate's collection turned off the client session
  still won, once in 200 plain starts and every time when held. A stack trace taken at each client
  mint that happened before the system hook returned shows two callers: the gate's preference read,
  and the in-process schema announce that `get<TenshuClient>()` starts the first time the client
  single is created, which the hook itself does. Building the gate after `initSyncService`, or
  reading preferences without a client, would have left the second.
- **So the fix is the lock, for every minter at once**, and the gate was left where it is. With the
  lock, no start of either kind put the runtime anywhere but the system context.
- ⚠ The lock does not hold back the hook's own thread. A hook statement that mints a client
  session synchronously, on the thread that is running the system hook, runs that client's whole
  hook inside the system one and reaches `initSyncService` first; the refusal then throws out of
  it. Nothing in the desktop hook does that today (the suite would fail on every start).
- ⚠ This does not show that the two failures per run of §1.5 were this race. It shows a cause that
  fits them and that is now closed; §11.4 is the suite itself.

### 11.3 Tests

| §6 | Where | What it shows |
|---|---|---|
| 4 | `SystemSessionRuntimeOwnerTest` (`:sync-service-proxy`, `jvmTest`); `SystemSessionRuntimeOwnerIntegrationTest` (`:control-shared`, `desktopTest`) | Apps connect, reconnect under a new identity and leave: one runtime, one scheduler, the strand pass claimed once. On the real desktop wiring too. |
| 6 | `SystemSessionRuntimeOwnerTest` | With every client unregistered, an op dispatched through `ScheduledOpDispatcherHolder` runs on the system context, and a renewal's save through `SharedRealmEntitlements` queues a block. Without a system session the same dispatch is refused. |
| 8 | `SystemSessionRuntimeOwnerTest`; `ClientRegistryConcurrencyTest` (`:core-common`, `desktopTest`) | A stream on a client session puts a scheduler whose slow interval is an hour on the fast one; fed the system context's own count, it never ticks. The sum itself. |
| 9 | `ClientRegistryConcurrencyTest`; the integration test; `HubRuntimeAssemblyTest` | `shutdownAndJoin` returns after the system session's work has unwound, and takes it last. |
| 10 | `ClientRegistryConcurrencyTest`; `SystemSessionRuntimeOwnerTest` | Eight threads on the first `getExecutionContext`: the system session's initialisation always finishes first, and the runtime is always built there. |
| 11 | §11.4 | |
| 12 (P1) | `SessionInitPartsWiringTest` | Extended: the per-process part by host choice, the calendar argument, and which host binds the flag. |

Also built, from §10.5's "not built" note: an ingested folder delete through the system context of
the real wiring reaps the folder's descendants (the integration test). ⚠ Only that half. The
calendar re-plan on an ingested `Event` has no test: the signal is internal to
`ReminderRearmObserver`.

The refusal has its own test (no runtime, and a dead one), and so does the unchanged path of a
host with the flag off (first app builds; a dead runtime is rebuilt).

### 11.4 Test 11

`./gradlew :control-shared:desktopTest :control-shared-proxy:desktopTest`, with
`cleanDesktopTest` for both before each run and the build cache off so no result could be restored,
flag on, in a Linux cloud container:

| Run | `:control-shared` | `:control-shared-proxy` |
|---|---|---|
| 1 | 779 tests, 0 failed, 1 skipped | 279 tests, 0 failed, 11 skipped |
| 2 | 779 tests, 0 failed, 1 skipped | 279 tests, 0 failed, 11 skipped |
| 3 | 779 tests, 0 failed, 1 skipped | 279 tests, 0 failed, 11 skipped |

The same three runs before the last test-only edits were also clean, so six in a row. The counts
come from the result files, and each run's log shows both `desktopTest` tasks executed.

⚠ What this does not say. §1.5's two failures per run were measured on another machine, with the
whole hook running twice. Two things changed between that measurement and this one, the
per-process part running once and the lock, and they were not measured apart: the suite was not
run with the flag on and only one of the two in place. The residue of §10.6 item 3 is still there
and does not fail the suite on this machine.

### 11.5 Decisions the design left open

1. **The refusal throws**, and it is the second line of defence, not the first. It applies only
   when a `SyncRuntimeHolder` is passed: a wiring without one builds a whole runtime per call
   and elects nothing. ⚠ By itself it is loud once and then silent: a session is published
   before its hook runs, so an app whose first request hit the refusal would have its second
   served by that half-built session, with no sync observer and saves that are never sealed.
   Found by review. The only way to reach the refusal is a system hook that threw before it
   built the runtime, so that is where it is closed:
   **a system initialisation that throws is final for the process.** The half-built system
   session is unpublished and torn down, and `systemContext()` and so every
   `getExecutionContext` throws from then on, with the first failure as the cause
   (`aSystemInitialisationThatThrows_isTornDown_andEveryLaterRequestThrows`). It is not tried
   again: work the failed hook started on other threads waits on the mint lock and would each
   run the hook once more. ⚠ This removes an accidental repair. With the flag off, a hook that
   failed once at cold start was run again by the next app's session; on desktop and the Hub a
   failed start now needs a restart, and says so on every request.
2. **The lock is held for one whole hook and blocks.** §8 question 4, taken as recommended. On
   desktop that is the cold start of the first session; the threads that wait are the ones that
   used to wait on the election lock a few statements later.
3. **`clientStreamCount` counts a session parked for deferred teardown.** Its streams are still
   open.
4. **The gate stays per context and stays where it is** (§11.2).
5. ⚠ **The lock adds a lock order, and it was not audited.** The system hook resolves Koin
   singles while it holds the lock. A single whose definition runs an operation through the
   in-process client while it is being created on another thread would wait for the lock, and the
   hook would wait for that single. None was seen: the desktop suite starts the graph several
   hundred times per run. The desktop module's definitions were not read for it one by one.

6. **`shutdownAndJoin` waits for a running system initialisation by suspending.** It polls the
   mint lock with `tryLock` instead of blocking on it, so desktop's bounded quit
   (`withTimeoutOrNull` around the join) still ends when the hook is stuck on a store or an App
   Group refusal, and Control does not keep its instance lock
   (`shutdownAndJoin_waitingForAStuckSystemInitialisation_endsWithItsCallersTimeout`). The
   non-suspending `shutdown()` still blocks.
7. **A lock-order audit by a reviewer, by reading, found no inversion** for item 5: Koin locks
   per single, and no single in the desktop module, `ProxyModule`, `:control-desktop` or the Hub
   calls `getExecutionContext` or blocks on a coroutine that does. It read the factories, not
   every constructor they reach. `InProcessProxy.executionContext by lazy` would invert and is
   in no graph that turns the flag on.

### 11.6 Found on the way

- ⚠ **Desktop's scheduler is on the fast interval whenever the gate is collecting.** After a start
  with no UI the client sum is 1 and the system context's own count is 0: the gate reads
  preferences through the in-process client, and that read is a stream on Control's client session.
  Before this phase the same stream counted whenever Control's own session built the runtime, by
  construction (not measured with the flag off). So passing the sum keeps desktop's cadence as it
  was; leaving the default would have dropped it to the slow interval for good. Whether a host's
  own gate should count as "an app is watching" is open.
- **The system session's gate reads through Control's client session.** That session is minted by
  the system hook on every start, UI or not, on the Hub as well. It ends only at shutdown on
  desktop, where the system session follows it, so the collector is not left reading a dead stream
  there. ⚠ On Android `ProxyService.onDestroy` ended every client session and kept the system one,
  which left the gate reading a dead stream. Decided in P2b: §13.3.

### 11.7 Not verified, and what P2a leaves owed

`scripts/run-gate.sh`, once, in the cloud session that built this: 183 test tasks executed, 2566
test classes with fresh results, the JS compile lane green. It ended red on three things, none of
them a test of this change that ran and failed:

- The commerce Postgres suites: no Docker in the container.
- Five Robolectric classes in `testAndroidHostTest` (`:control-shared-proxy`: `ManualIndexWorkerTest`,
  `NewArrivalsIndexWorkerTest`, `ProductionSchedulesOnWorkManagerTest`; `:inference-service-proxy`:
  `MediaPipeFaceAnimalVetoTest`, `MediaPipeFaceResampleGoldenTest`): each failed in class setup
  fetching `org.robolectric:android-all-instrumented`, so none of their tests ran. ⚠ The first
  three exercise Android's hook and its workers.
- **Every `jsTest`**: `kotlinNpmInstall` could not fetch its packages. So the JS test line is not
  verified either, only the JS compile.

Not run in the cloud session that built this:

- The iOS lane: `compileTestKotlinIosSimulatorArm64`, `iosTestCheck`, `iosKotlinCheck`, any Swift.
  `ClientRegistry` and `ExecutionContext` are `commonMain`; the lock is the `kotlinx.atomicfu.locks`
  one `StreamRegistry` already uses.
- Desktop Control with its UI, a packaged desktop build, a second desktop app connecting and
  reconnecting over the socket, and the Hub on its hardware.
- The Android smoke gate and an emulator. Android's hook changed by one argument (§11.1 item 4).

Owed, and not built here:

- **A session minted while the registry shuts down.** A thread past the `closed` check and
  waiting for the system hook can publish a client session after `shutdownAndJoin` drained the
  map, and nothing tears it down. Narrow, and the same shape existed without a system session.
- **Suites outside the three-run measurement.** Any suite that assembles the desktop module
  (`:drive-shared-ui`'s `desktopTest`, for one) now runs with the flag on; only the gate ran
  them, once.
- **§9 item 8, the session that can never answer.** Recommended "with P2, when the loop becomes
  process-lifetime". On desktop and the Hub it now is, and the wait still watches the scope's Job
  and never gives up on a session.
- **§10.6 item 3.** `planRemindersOnStart`, the timeline, health and place start passes and the
  arrival debouncer still run once per context, the system one included.
- **§10.2's UNSURE rows.** The schedule launches still race `initSyncService`, now on the system
  context. Whether the row `Schedule` saves there must reach the system session's `SyncObserver`
  was not established.
- `SystemTestPlatformModule` still has its own unsplit hook and mints no system session
  (§10.6 item 6), so the system tests do not exercise any of this.
- `drive-upload-progress.md` §13 still describes the flag as off everywhere; its correction is
  P4's, with the deletion of re-election, `isAlive`, the strand claim flag and `processScope`.

## 12. The end state: a session context and a proxy context

Decided with the maintainer on 2026-11-30. **Nothing here is built except the rename of §12.4's
last item (P4, §16.3), and nothing in P2b to P4 depends on it.** It is written down so that P4 does not read as the final shape: the system
session is a step, not the destination.

### 12.1 Why the system session is the second-best shape

The usual answer to "one thing per process that must outlive its users" is a component owned by
the process's lifetime, with no session involved: nothing to elect, nothing that dies with a
client. That was not cheaply available, because the sync machinery can do nothing without an
`ExecutionContext`: a save goes through a context's observer registry, relation maintainers are
installed per context, and an ingest write has to fire them. A context exists only as part of a
session. So the process was given a session of its own.

That is a known pattern (a database's background workers run as backends of their own; a
platform's own services run as a system user), and its known cost is the one P1 paid: everything
written as "per session" has to be sorted into what the internal session does and does not do.
The system session is, in effect, a hand-built process-level context wearing a session's clothes.

### 12.2 The split

`ExecutionContext` carries two lifetimes in one object. The end state separates them, **by whose
behalf the work is on, not by how long it runs**:

| | `SessionContext` | `ProxyContext` |
|---|---|---|
| Works for | one app, with that app's identity and permissions | no app |
| Lives | as long as the app's session (and its detached tasks) | as long as the proxy process |
| Holds | the client's identity and connection, its open streams, its scope, its tasks in flight | the database, the schema registry, relation maintainers, every observer that must see *any* save, the sync engine |
| Runs | the app's requests, including its `BackgroundOperation`s | sync, entitlement renewal, schedule registrations, and a scheduled `HeadlessSafe` op that fires with no app connected |

⚠ **The name is `ProxyContext`, not `ApplicationContext`.** In this codebase an "app" is a client
(Drive, Fit), so the second name reads as "Drive's context", the opposite of what it is.

### 12.3 Three lifetimes, and where `BackgroundOperation` sits

| Lifetime | On whose behalf | Name |
|---|---|---|
| One request | the calling app | a plain operation, `IoOperation` |
| Beyond the request, within the app's session | the calling app | `BackgroundOperation` |
| The proxy process | nobody | `ProxyContext` (today: the system session) |

⚠ **A `BackgroundOperation` does not run on the proxy context.** The trait says an operation
"may outlive the individual request": it is detached from the *request*, not from the app. It
runs with the caller's identity, and its upper bound is that client's session, plus the deferred
teardown that lets a detached task drain after the binding ends. The word "background" invites
the other reading, because the proxy context is where work for nobody lives. The rule in §12.2
settles it: on behalf of an app means the session context.

`HeadlessSafe` already draws this line in its own KDoc: `BackgroundOperation` is *how* an
operation runs when invoked, `HeadlessSafe` is *whether* it may be invoked with no user. The
trait is not renamed. A more exact name exists (detached), but its id
`tenshu/core/operation/background` is in every schema, so a rename is a wire change bought for
clarity alone.

### 12.4 What moves, and what makes it more than a rename

- **The observer registry is the piece that matters.** It is per session today, so a save fires
  only its own session's observers. Most of this track's defects came from that one fact: a
  tombstone lost for a row an app wrote, the tombstone registry and `ShareReconciler` installed on
  every session, `SessionSyncObservers`, the per-session emitters. With store-wide observers on
  the proxy context each of those is one registration, and the class of defect cannot recur. That
  is the payoff, more than where the engine object sits.
- **A save still has to say which session made it.** Held saves are sealed per session at the
  unlock edge, and a wait reports per session whether its consumer is gone (`EmitWaitResult`).
  So the proxy-level observers receive the originating session with the save. This is a change
  to the save path in `:core-common` that every service passes through.
- **The system session shrinks or goes.** Once the store-wide observers and the engine live on
  the proxy context, what is left for the system session is what §10.2 classified as per process;
  if that moves too, `mintSystemSession` and `SYSTEM_CLIENT_ID` have no reader.
- **`SyncRuntimeHolder` becomes `SyncEngine`'s holder.** "Runtime" usually names an execution
  environment; what the holder holds (scheduler, ingest, block emitter) is what other systems call
  a sync engine, and it sits beside `SyncManager` and `SyncScheduler`. Done in P4 (§16.3):
  `SyncEngine`, `SyncEngineHolder`, `SyncEngineLoops`.

### 12.5 Order

P2b, P2c, P3 and P4 first, on the system session: that gets every host to one runtime with one
owner and deletes the fallbacks. The split is then a contained follow-up with its own design
doc, starting from the observer registry.

That design doc is [`core-session-proxy-context.md`](core-session-proxy-context.md).

## 13. As built (P2b)

**Conclusion: Android Control mints a system session. The sync runtime, the holders the
WorkManager workers read and every process duty of the Android hook live on it and outlive every
app's unbind and `ProxyService.onDestroy`. Nothing in the hook had to move: P1 had already put
every holder in the per-process part. Two things did not come with the flag and were fixed here:
the scheduler's "is an app watching" input (§3.8, which P2a built for desktop only), and
`onDestroy`, which ended the session the system session's constraint gate reads through
(§13.3). Nothing changed on desktop, on the Hub, on iOS or in a route-1 app. The smoke gate and
both device checks of §6 are owed (§13.8).**

File names in this section are of the files as this phase left them.

### 13.1 What was built, by section

1. **The flag.** Android's `PlatformProxyModule` binds `MINT_SYSTEM_SESSION` to `true`, as
   desktop's does. `SessionInitPartsWiringTest` pins the binding per host (desktop and Android
   on, iOS nothing).
2. **§3.8 on Android.** The Android hook passes `activeStreamCount =
   get<ClientRegistry>().clientStreamCount` to `initSyncService`. Without it the input is the
   building context's own count, which on the system context is always 0, so the scheduler would
   never have used the fast interval again. The argument sits inside a statement the wiring
   audit names only by its first line, so the audit has an assertion of its own for it, for both
   hosts that mint a system session.
3. **`ProxyService.onDestroy`.** `ClientRegistry.quiesceSessionsAndJoin` and the gateway method
   in front of it take `processClientId`, the id of the host's own in-process client. On a host
   that mints a system session, the session under that id is left running; on a host that does
   not, the argument is ignored and every session ends as before. `onDestroy` passes
   `packageName`. The reasoning is §13.3.
4. **Nothing else.** The hook's statements and their blocks are what P1 and P2a left;
   `SessionInitPartsWiringTest`'s pinned Android list did not change by a line.

### 13.2 The audit of Android's hook against §10.2, with the flag on

Each row of §10.2 that exists on Android, read again for "the per-process part runs on the
system session alone, and the per-client part never runs there".

| Row of §10.2 | With the flag on | Changed here |
|---|---|---|
| `SharedRealmEntitlements.bind`, `RootFolderSeed.bind` | Bound once, from the system context. In the process part since P1. | No |
| The five schedule registrations | Launched once, on the system session's scope. The registration reaches WorkManager through `WorkManagerScheduler`, a process single, so no session is involved after the launch. The UNSURE of §10.2 (the launches race `initSyncService`) stands. | No |
| `installNewArrivalsIndexing` | Per context, so the system context has an observer and a debouncer of its own: a photograph that syncs in with no app bound arms the WorkManager job. `NewArrivalsIndexWorker` reads its context from `ManualIndexContextHolder`. | No |
| `initCalendarService`, `actionHandler` | `takeIf { parts.runsProcessPart }` has been in place since P2a and now takes effect: only the system context fills `CalendarReminderActionHolder`. A session that passes `null` leaves the holder alone (`actionHandler?.handler = …`), so a later app session cannot clear it. | No |
| `initStorageService`, `initEntitlementStorageWriting` | One collector and one set of writers, on the system scope. | No |
| `ConstraintSyncGate` | Per context. The system session's gate collects the realm's preferences through the in-process client, that is through Control's own client session. The election race this could open is closed by the mint lock (§13.5 item 1). What `onDestroy` did to that stream is §13.3. | `onDestroy` |
| `initSyncService` | Builds the runtime on the system context and refuses to on any other (§11.1 item 9). Its stream-count input was the builder's own. | Yes, item 2 above |
| The four tick hooks, `onRecordUsable`, `sharedRealmEntitlements` | One copy, installed by the system session. A host without a system session installs one per session; no production host runs more than one (§15.1). | No |
| The emitter holders, `RealmRegistryHolder`, `SyncSchedulerHolder` | Written once, from the system session. **Confirmed, not assumed:** all were in the process part already, by reading the hook and by the pinned list. | No |
| `ScheduledOpDispatcherHolder.install`, `ManualIndexContextHolder` | The same. §11.1 item 5 said they "move with P2b"; they do, with nothing to edit. | No |
| `BackgroundSyncScheduler` | One collector on the system scope, started after `initSyncService`. It reads the same preference flow as the gate, through the same client session, so §13.3 covers it too. | `onDestroy` |
| `SyncPushScheduler.start()` | A process single with a scope of its own, started once. It reads the scheduler through the holder each time. | No |

Android-only holders of a context or a scope outside the hook, each read for what it keeps:

- `SyncPushWorker`, `TenshuOperationWorker`, `ManualIndexWorker`, `NewArrivalsIndexWorker` read
  only the three holders above. By a repo-wide grep for the holder types, the only other
  readers are `ProxyService` and operation implementations that read `SyncSchedulerHolder`
  (`DrainSync`, the two pairing approvals, the freed-content resolver), which now always find
  the live scheduler. The two "my session ended under me" answers (`dispatchScheduledOp`'s
  deferral, `ManualIndexWorker`'s retry) stay and are no longer reachable from an app unbinding.
- `ProxyService` holds no context. Its `livenessScope` is its own; it reads
  `SyncSchedulerHolder` at call time.
- `AlertActionReceiver` reaches `CalendarReminderActionHolder` through Koin.
- `PendingRequestPostDrainHook` and `ControlApplication`'s notifier read through the in-process
  client, like Control's UI.
- The EPC pairing host mints sessions under its own client ids through the gateway. `onDestroy`
  ends them, as it did: they are not the process's own.

### 13.3 `ProxyService.onDestroy`: what it must leave running

The process can live on after `onDestroy` (Control's UI, a WorkManager job), and a later bind
must find a working runtime. With the flag on a dead runtime is not rebuilt, `initSyncService`
throws. So:

1. **The system session is not ended.** Nothing had to be written for that: the registry keeps
   it out of the map `quiesceSessionsAndJoin` drains, and only `shutdown` and `shutdownAndJoin`
   take it. `onDestroy` must never call either, which the wiring audit now asserts. A bind
   after `onDestroy` mints a client session whose own `initSyncService` finds the runtime and
   builds nothing.
2. **Control's own in-process session is not ended either. This is the change.** Before it,
   `onDestroy` ended that session with the rest. The system session's gate and its
   `BackgroundSyncScheduler` collect `backgroundSyncConstraints()` over the in-process client, so
   their stream is registered on Control's client session. An in-process executor is not a
   `ReconnectingTaskExecutor`: a stream opened through it is never opened again when its session
   is replaced, and it is not told that it ended. And, by reading, the in-process client
   shares one stream per callstack among its collectors, so while the system session's collector
   holds it, a gate built later (by an app that binds after `onDestroy`) joins the same dead
   stream instead of opening a fresh one. The outcome would have been: after the first `onDestroy`, a Wi-Fi-only
   switch made on this device or synced in from another never reaches the runtime, for the rest
   of the process, and the periodic drain keeps the WorkManager constraint it was last given.
   **Measured, not only read:** with `processClientId` ignored, the Robolectric test's second
   case times out with the stream still on its old value (§13.6).
3. Before this phase the same teardown was harmless for the gate, because every gate died with
   its session and the next session built a new one over a fresh stream.

Alternatives not taken: making the in-process executor resubscribe (it would change every
in-process runtime, iOS route 1 and the web one included, and nothing replays until an op
happens to adopt a new session); reading preferences on the proxy side from the system context
(a per-context observer does not see an app's save); a collector that reopens its flow when the
session under it ends (it would mint Control's session from inside a flow, on every teardown).

⚠⚠ **The constraint this leaves, which a later change could break silently:** on a host with a
system session, the host's own in-process session must live as long as the system session.
Anything that ends it alone (a new teardown path, `clear()`, a Binder identity under Control's
own package name) freezes the gate where it stands and fails no test but
`AndroidSystemSessionWiringTest`'s second case. §12's proxy context is where this goes away.

### 13.4 The first mint on Android, traced

§1.2 left this unverified. `ControlApplication.onCreate` resolves `PendingRequestsRepository`
on the main thread. Its construction creates the `TenshuClient` single, which launches the
schema announce, and three coroutines of its own (the invite stream, the dismissal stream, the
grant poll), all on graph scopes over `Dispatchers.Default`. The first operation of whichever
runs first goes through `SessionAwareLocalTaskExecutor` to
`ClientRegistry.getExecutionContext(packageName)`. So Control's own session is minted at every
process start, UI or not, from a `Dispatchers.Default` worker and never from the main thread,
and before P2b it was normally the session that built the runtime. A Binder transaction can
only arrive after `onCreate` returned, so it rarely got there first.

With the flag on the order decides nothing: the first caller mints and initialises the system
session under the mint lock, on its own thread, and the others wait. That also covers a
WorkManager wake with no app bound: `onCreate` still runs, so the holders are filled, and
`awaitDispatch` and the two index workers' ten-second waits still bridge the gap.

### 13.5 Decisions the design left open

1. **Android's election ordering is covered by the same lock, with no fix of its own.** The
   lock is in `ClientRegistry`, so every caller on another thread waits for the system hook
   whatever the host. What is host-specific is the ⚠ of §11.2: a hook statement that mints a
   client session synchronously on the hook's own thread. By reading, Android's module touches
   the in-process client in two places, the gate and `BackgroundSyncScheduler`, and both launch
   on the session scope (`Dispatchers.Default`, dispatched). `AndroidSystemSessionWiringTest`
   starts the real graph and finds the runtime on the system context. ⚠ The table of §11.2 was
   not repeated for Android: one start per test, not 200, and no held-open window.
2. **`onDestroy` keeps two sessions** (§13.3).
3. **The sum is passed, so Android's cadence is what it was while the service is up.** Measured
   on Android's wiring with no app bound: the client sum is 1 and the system context's own count
   is 0 (the gate's preference stream on Control's session). Before this phase that stream
   counted whenever Control's own session built the runtime, which §13.4 says was the normal
   case. So the scheduler is on its fast interval whenever the gate is collecting, as on desktop
   (§11.6), and the open question there (should a host's own gate count as "an app is watching")
   applies here with more weight: see item 4.
4. ⚠ **The poll loop now runs after `onDestroy`, for as long as the process does.** That is the
   goal of §3.7, and before this phase the loop died with the session that built it. It runs on
   the fast interval (item 3). What that costs on a cached process, and how the cached-apps
   freezer treats it, was not measured. For the maintainer to rule on with device check (a).
5. **A system initialisation that throws is final for the process on Android too** (§11.5
   item 1). Every `getExecutionContext` then throws, so every Binder call from every app fails
   until Control's process is restarted. Before this phase a hook that threw once at cold start
   was run again by the next app's session.
6. **The lock is held for one hook and parks `Dispatchers.Default` workers.** At a cold start the
   callers of §13.4 and the hook's own two collectors wait on the mint lock from
   `Dispatchers.Default` workers, whose pool is the core count. The hook itself waits on nothing
   that needs one (the SQLite store's writer has a thread of its own, for this reason), so this
   is a delay for other work on that dispatcher and not a deadlock, by reading. Not measured on
   a device with few cores.

### 13.6 Tests

| What | Where | What it shows |
|---|---|---|
| §6 test 6 and device check (b), on Android's wiring | `AndroidSystemSessionWiringTest` (`:control-shared-proxy`, `testAndroidHostTest`, Robolectric) | The real `platformProxyModule` and `proxyModule`. After an app's unbind and the service's teardown, `DrainSync` dispatched through `ScheduledOpDispatcherHolder` completes and ticks the scheduler. |
| Device check (a), on Android's wiring | the same test | `SyncSchedulerHolder.scheduler` is the live runtime's scheduler and `drainNowStalled()` runs a tick on it. `ManualIndexContextHolder` names the system context and the calendar action holder is filled. |
| `onDestroy` | the same class, both cases; `ClientRegistryTest`; `SystemSessionRuntimeOwnerTest` | The runtime survives the teardown and a later bind is served by it; the system session and the host's own session stay and an app's session ends; a preference changed after the teardown reaches the stream the gate reads. Without a system session nothing is kept. |
| The same events on a hook of Android's shape | `SystemSessionRuntimeOwnerTest` (`:sync-service-proxy`, `jvmTest`) | Runs without Robolectric, and has the twin for a host without a system session: the runtime the holders name is dead and the op is not run. |
| The bindings | `SessionInitPartsWiringTest` | The flag per host, the stream count per host that mints a system session, and what `onDestroy` calls. |

Each guard was removed once and the tests run again:

| Removed | Red |
|---|---|
| Android's `MINT_SYSTEM_SESSION` binding | Both cases of `AndroidSystemSessionWiringTest`; the binding test of `SessionInitPartsWiringTest` |
| `processClientId` honoured by the registry | Both cases of `AndroidSystemSessionWiringTest` (the session ended; the stream stayed on its old value); the new `ClientRegistryTest` case |
| `perProcess` limited to the context that owns the process's work | `AndroidSystemSessionWiringTest`, at the dispatch: the dispatcher was the last app's |
| The system session kept out of the service's teardown | `ClientRegistryTest`; `SystemSessionRuntimeOwnerTest` (the runtime ended) |
| `activeStreamCount` on Android | The stream-count assertion of `SessionInitPartsWiringTest` |
| `processClientId = packageName` in `onDestroy` | The `onDestroy` assertion of `SessionInitPartsWiringTest` |

⚠ What the Robolectric test stands in for: the store, the wrapping keys and the relay are in
memory; an app's session is minted on the registry, not over Binder; no WorkManager job runs;
`ProxyService` is not started, and its two callbacks are the two registry calls the test makes.
The audit pins that `onDestroy` makes the second one with those arguments, by source text.

### 13.7 Found on the way

- **§3.8 was owed for Android and listed nowhere as owed.** §11.1 item 6 recorded "Android and
  iOS pass nothing, so their input is what it was", which stops being true the moment the
  builder is the system context. P2c owes the same line for iOS.
- **Control's own streams died at every `onDestroy` before this phase.** By reading: the
  `PendingRequestsRepository` streams are collected on a graph scope that no teardown cancels,
  through a session that `onDestroy` ended, and nothing reopened them. Keeping the session
  closes that on Android as a side effect. Not confirmed on a device.
- **Robolectric runs in the cloud container after all.** Earlier phases recorded that
  `android-all-instrumented` could not be fetched. The refusal is a 429 from Maven Central's
  own host; the mirror the build already uses serves the jar. It was fetched from there into
  the local Maven repository by hand, its SHA-512 checked against the published one, and the
  Robolectric classes then ran. Nothing in the repository was changed for it.

### 13.8 Not verified, and what P2b leaves owed

`scripts/run-gate.sh`, once, in the cloud session that built this: 172 test tasks executed, 2575
test classes with fresh results, the test line all green, the JS compile lane green. The five
Robolectric classes §11.7 lists as not run did run this time, with
`AndroidSystemSessionWiringTest` beside them (§13.7). The gate still ended red, on two things
that are not tests of this change:

- The commerce Postgres suites: no Docker in the container.
- **Every `jsTest`**: `kotlinNpmInstall` could not fetch its packages. So the JS test line is not
  verified, only the JS compile.

And it printed the iOS lane as not verified: Kotlin/Native cannot cross-compile an Apple target
on Linux.

Run afterwards on macOS, on the branch merged with master, with the fixes of an independent
review in it: `scripts/run-gate.sh` once (147 test tasks executed, 2575 test classes with fresh
results, the JS test line and both compile lanes green; red only on the commerce Postgres suites,
no Docker running), and on an API 37 emulator:

- **The Android smoke gate** (`scripts/android-smoke.sh`, House Rule 8): passed.
- **`ProxyService.onDestroy` with the process living on.** Every first-party app stopped, the
  service gone from `dumpsys activity services`, Control's process the same pid. Apps that bound
  again were answered `reusing this process's sync runtime`, and a cold start logged the runtime
  as elected by `tenshu/proxy/system`.
- **Device check (b)**: in that state, with no app bound, two `TenshuOperationWorker` jobs forced
  through JobScheduler (`writeSliceSnapshots`, `backfillContentDeclarations`) ran their ops and
  ended `SUCCESS`, not as a deferral. A cold start with four overdue jobs ran all four the same
  way. ⚠ No realm on that emulator, so each op ran and found nothing to do.
- **The poll loop after `onDestroy`** (§13.5 item 4): the cached-apps freezer froze Control
  (`cgroup.freeze` 1, zero CPU over 30 s), and did so even while cached clients still held a
  binding. So where the freezer exists (API 30 and later) the fast interval costs nothing once
  Control is cached. ⚠ Not measured below API 30, where nothing stops the loop while the CPU is
  awake, and not measured with a realm, where each tick is a relay request.

Not run, and not claimed:

- **Device check (a)** of §6: a push enqueued after `onDestroy`, drained by `SyncPushWorker`,
  with the invite pickup and sweeper lines. It needs a registered realm with a pushable backlog.
  Its Robolectric twin (§13.6) is what stands for it.
- Everything §13.6's ⚠ lists as stood in for, except what the lines above name: the SQLite
  store under load, a real push job.
- A device with few cores (§13.5 item 6), and any phone.

Owed, and not built here:

- **The election measurement for Android** (§13.5 item 1).
- **Whether the host's own gate should count as an app watching** (§13.5 items 3 and 4).
- **A failed system initialisation is printed and nothing else** (§13.5 item 5). No trigger
  was found by reading: nothing runs before first unlock, the keystore key needs no user
  authentication, and the store and keys are opened outside the hook. What is left is a
  transient throw inside it. Whether Android should end the process then, so that the next
  bind starts clean, is undecided.
- **A Binder caller from Control's own uid** is admitted under Control's package name, the id of
  the kept session, and would replace it. Nothing in Control binds its own service today.
- **§9 item 8, the session that can never answer.** The tick loop is now process-lifetime on
  Android as well, and the wait still never gives up on a session.
- **§10.6 item 3 and §10.2's UNSURE rows**, as §11.7 left them, now for Android's system
  session too.
- **A session minted while the registry shuts down** (§11.7), unchanged.
- P2c owes iOS the stream count (§13.7) and its own reading of what ends Control's session.

No stored row, wire shape, key or relay behaviour changed, so no version bump and no threat-model
amendment, as §7 said.

## 14. As built (P2c)

**Conclusion: Control on iOS mints a system session, and its sync runtime and every process duty
of the iOS hook live on it, for as long as the graph does. No route-1 app does, and nothing in a
route-1 graph changed. Nothing in the hook had to move. Four things did not come with the flag:
where it is bound (Control and the route-1 apps assemble one platform module, §14.1), the
scheduler's "is an app watching" input (§3.8), the rule that a failed system initialisation is
final, which on iOS has two expected exceptions, a fenced store and a refusal that may lift
(§14.4), and the mint lock, which a worker parked at the store's gate would have held against
the one thread that can reopen the gate (§14.9). The last two were found by review. Nothing
changed on desktop, on the Hub or on Android. Not run on a phone (§14.8).**

File names in this section are of the files as this phase left them.

### 14.1 What was built, by section

1. **The flag, in Control's own module.** `ControlSurface.controlOnlyModule()`
   (`tenshu-sdk-ios-control`) binds `MINT_SYSTEM_SESSION` to `true`. It is not in the iOS
   `PlatformProxyModule`: `FirstPartyLocalRuntime.assembleBase` builds every route-1 graph from
   `buildProxyModule()` and that same `buildPlatformProxyModule()`, so a binding there would turn
   the session on in all ten apps. `controlOnlyModule()` is the module that already holds what
   Control binds and no route-1 app may (the Face ID unlock), and only
   `ControlSurface.runtimeModules()` assembles it.
2. **§3.8 on iOS.** The hook passes
   `activeStreamCount = get<ClientRegistry>().clientStreamCount.takeIf { hostMintsSystemSession }`.
   The hook is shared, so the argument is conditional: Control's runtime is built on the system
   context and gets the client sessions' sum, a route-1 app passes `null` and keeps the building
   session's own count, as before.
3. **A system initialisation the store refused is not final** (`ClientRegistry.systemContext`,
   §14.4): a fence turns the registry into a host without a system session, a refusal that may
   lift is thrown to that caller and the next call mints again. Common code, reachable only on
   iOS: the two types it reads (`StoreHandleFenced`, `RetryableStoreRefusal`) are thrown by the
   shared store alone. With it, `SessionAwareLocalTaskExecutor` answers a lookup refused for now
   as a typed failure.
4. **No thread blocks on the system mint in Control** (§14.9). `ClientRegistry.systemMintWait`,
   a host's step, bound by Control's own module to
   `ControlSharedReplica.systemMintWaitStep`; a host that binds nothing blocks as before.
5. **Nothing else.** The hook's statements and their blocks are what P1 left;
   `SessionInitPartsWiringTest`'s pinned iOS list did not change by a line.

### 14.2 The audit of iOS's hook against §10.2, with the flag on

Each row of §10.2 that exists on iOS, read for Control's graph with the flag on. A route-1 graph
runs every row on its one session, as before.

| Row of §10.2 | With the flag on, in Control's graph | Changed here |
|---|---|---|
| `SharedRealmEntitlements.bind` | Bound once, from the system context. iOS has no `RootFolderSeed.bind`. | No |
| The schedule registrations | Three on iOS (offline keeper, contact photo sweep, subscription refresh; no media index, by design), launched once on the system session's scope. The UNSURE of §10.2 (they race `initSyncService`) stands. | No |
| `initFileService`, the nine maintainers, notification, timeline, health, place, contact, photo | Per context. iOS has no `installNewArrivalsIndexing` and passes no orphaned-bytes recorder. ⚠ The start passes of timeline, place and health are synchronous inside the hook and now run once more per launch of Control (§14.5 item 1). | No |
| `initCalendarService` | Per context, and on iOS it is the re-arm observer alone: iOS passes no `actionHandler` and no `planRemindersOnStart`, so §10.6 item 2 has nothing to do here. | No |
| `initStorageService`, `initEntitlementStorageWriting` | One collector and one set of writers, on the system scope. Before, one set per session: Control's own and one per EPC-paired app. | No |
| `initEntitlementStorageReading`, the error recorder | Per context. | No |
| `ConstraintSyncGate` | Per context. The system session's gate reads the realm's preferences through the in-process client, that is through Control's own session (§14.3). `IosNetworkStateProvider` is a constant, so two gates cost two preference collectors and nothing else. | No |
| `initSyncService` | Builds the runtime on the system context and refuses to on any other. `strandApplyEnabled = false` is set on the `SyncRuntimeHolder` single in the platform module and read once at the build: the flip does not touch it, and a test reads it off Control's graph. The per-writer catch-up row, its heartbeat and `hostAppId` are arguments, not properties of the building context. | Yes, the stream count |
| The four tick hooks, `onRecordUsable`, `sharedRealmEntitlements`, the emitter holders, `RealmRegistryHolder`, `SyncSchedulerHolder` | One copy, installed by the system session. All were in the process part since P1. | No |

iOS has none of Android's process-part rows: no `ScheduledOpDispatcherHolder`, no
`ManualIndexContextHolder`, no `BackgroundSyncScheduler`, no `SyncPushScheduler`, and its
`platformScheduler` is `NoOpPlatformScheduler`.

Holders of a context or a scope outside the hook, each read for what it keeps:

- **Rule P's loops** (`SharedReplicaBinding.bindLoops`, §1.4's untraced item). `SyncRuntimeLoops`
  holds a lambda that reads `SyncRuntimeHolder.runtime.components` when it is asked, and from it
  the scheduler's and the schedule drain loop's `start`, `stop` and `stopAndAwait`. No context and
  no session scope. Its own scope only runs the joins of a stop. A `start()` after a stop launches
  on the scope the scheduler was built with, which is now the system session's.
- `ControlSurface.executionContextOrNull` asks the registry for Control's own context per call,
  for the forget's outbound-queue purge. The purge walks the database, not the context.
- `TenshuPendingRequestsRepository`, `HostPairingMonitor`, the request alerts and the storage and
  activity surfaces read through the in-process client, on scopes of the graph's root job.
- `PhotosOnDeviceAi.kt` resolves the app's own context per call. Photos is a route-1 app.

Nothing iOS-only runs twice that did not before, beyond the per-context rows running on one more
context. Nothing stops running: every per-process statement runs on the system session, and none
of them needs an app's context.

### 14.3 What ends a session and a graph on iOS

- **Control's own in-process session: nothing ends it alone.** By a grep of `iosMain` and the
  `tenshu-sdk-ios-*` modules, nothing calls `unregisterClient`, `clear`, a quiesce or a shutdown
  of the registry, and the in-process client always asks with the same identity, so it is never
  replaced. It ends when the graph's root job is cancelled, with the system session.
  ⚠⚠ So §13.3's constraint holds on iOS by the absence of a teardown, not by a guard: the system
  session's gate reads through Control's own session
  (`theSystemSessionsGateStreamsThroughControlsOwnSession…` shows the stream on it), and
  anything that later ends that session alone freezes the gate.
- **EPC-paired apps.** Each pairing session is a client `epc:<sessionId>`, minted at its first op
  and never unregistered; the id cannot be Control's. Before this phase each of them ran the
  process part again: a second set of tick hooks on the shared scheduler, a second storage
  collector and set of entitlement writers, and the holders overwritten. Now they run the
  per-context part alone.
- **Backgrounding.** No session ends. Rule P stops the two loops and starts them at the next
  foreground (§14.2). ⚠ It stops those two only: the runtime's other coroutines (lease sweep,
  status derivations, grant poll) were never rule P's, before or after.
- **The fence rebuild.** The host's stop locks the `SyncManager`, stops pairing and unbinds the
  loops; the graph, its sessions and the system session stay, because a stopped graph still
  serves. The rebuild (`ControlSurface.rebuildRealRuntime`) calls `closeProxyGraph`, which cancels
  the root job and with it `serviceScope` and every session scope, the system one included (§5),
  then closes Koin, then `installRealRuntime` builds a new graph: a new `ClientRegistry`, a new
  `SyncRuntimeHolder`, and at the first request a new system session with the runtime on it.
  The registry's state (`systemInitFailure`, the store-refusal mark, the mint lock) is the old
  instance's and goes with it. The forget's rebuild is the same call.
- ⚠ The old registry is never shut down, only cancelled, as before this phase: its contexts are
  not destroyed and it is not `closed`. A caller that reaches it after the cancel is handed its
  cancelled sessions. Before, a late first mint there would have built a runtime on a cancelled
  scope; now it is refused.

### 14.4 The store's refusals: which failure of the system initialisation is final

P2a's rule (§11.5 item 1) is that a system initialisation that throws is final for the registry.
It was decided for hosts whose graph is the process and whose store does not refuse. iOS's shared
store refuses in two ways that are ordinary states, and `ClientRegistry.systemContext` tells
them apart by type, following the cause chain. Everything else stays final.

**A fence** (`StoreHandleFenced`: the not-ready stand-in, a fenced handle). The store is
protected before first unlock, a migration or a wipe is running, a sibling replaced it. Reads
answer absent and writes throw, so the hook's first save (`initFileService` seeds `/`) throws,
out of whichever call mints the session (`ios-shared-store-sqlite.md`, "the stand-in install no
longer aborts"). Without a system session that costs one throw: the first caller sees it, the
session stays published, and every later caller is served by it until the host rebuilds the
graph. The first callers were hardened for exactly one throw. With P2a's rule unchanged, every
`getExecutionContext` of that graph would throw until the rebuild, and for the life of the
process on an abandoned graph (a `SKEW` or `CORRUPT` store), in a process where an uncaught
Kotlin throw on a scope with no handler is an abort. So:

1. the half-built system session is unpublished and torn down, as for any failure;
2. the registry marks itself, and **from then on it is a host without a system session in every
   respect**: `systemContext()` answers `null`, no system session is minted again, every context
   minted afterwards carries `hostMintsSystemSession = false`, and `quiesceSessionsAndJoin`
   keeps no session;
3. `getExecutionContext` goes on to the client session, whose own hook meets the same refusal:
   the first caller sees the store's throw and the session stays published for the callers after
   it.

⚠⚠ **The invariant: a fence is for good for this registry's store.** It holds by the store's
contract (a fenced handle never serves again, the stand-in is a fixed object). The contexts are
minted with the flag off so that the invariant is not load-bearing: if a store did serve again,
a client's hook would run to its end and build the runtime on that client's session, which is
what a host without a system session does. With the flag left on, that hook would have been
refused the runtime by `initSyncService` and left a published session with no sync observer.
`afterAFence_aClientSessionIsMintedAsOnAHostWithoutASystemSession` pins exactly that case.

**A refusal that may lift** (`RetryableStoreRefusal`, a marker in `:core-common` borne by the
store's `StoreUnavailable` and `ReplicaAccessFailed`: an admission deferred for want of
background time, an unverified `-wal` reset, a closed gate, protected data, a statement that
failed). Found by review. Nothing is fenced, so **no rebuild follows**: with the failure final,
a Control cold-launched by a background refresh whose first write was deferred would have
refused every request for the life of the process. So:

1. the half-built system session is torn down;
2. **that call throws the store's own refusal**, as the first caller's did before the flag;
3. nothing is recorded, and **the next call mints the system session again**, on a new context.

No client session is minted while there is no system session: its hook could not be given a
runtime. ⚠ So every session lookup throws until an attempt succeeds or meets a fence, where
before the flag only the first did and the rest ran on a session that was never fully
initialised (`docs/tech-debt.md`, "A session whose initialisation threw stays published"). An
access that failed has fenced its handle, so its next attempt meets the fence and takes the
first path.

Two things a second review added to the retry:

- ⚠⚠ **Only a caller that arrives after the failed attempt tries again.** The hook leaves a
  waiter of its own: `ConstraintSyncGate`'s collector reads through the in-process client, so it
  is waiting for the mint, in a loop cancellation does not reach, when a later statement of the
  hook is refused. Had it minted, the hook would have run again with no request behind it and
  left the next waiter, back to back for as long as the refusal lasted. So a caller notes the
  last refused attempt before it waits, and if another attempt was refused meanwhile it is
  thrown that attempt's refusal and mints nothing. There is no time-based backoff: one request
  that arrives afterwards costs one attempt, up to the access that is refused.
- **An op does not throw for it.** `SessionAwareLocalTaskExecutor` answers a session lookup that
  failed with a `RetryableStoreRefusal` as a typed `TResult.Failure` (an internal error, what the
  op would have answered had the access been refused inside it), built in a context the host
  passes (`failureContext`, the proxy module's). An op's contract is a result; a throw out of
  the lookup would have reached every caller of Control for as long as the store refused, and a
  Kotlin throw that crosses into Swift through a call not bridged as throwing ends the process.
  ⚠ **What the same seam still lets escape, as before this phase:** a fence's throw (once per
  session mint, to that session's first caller, which is what the first callers were hardened
  for) and a system initialisation that failed for good (every call, on every host that mints a
  system session). Callers that ask the registry directly (`ControlSurface.executionContextOrNull`,
  the gateway for an EPC app) still get the throw; both already catch.

What a second attempt finds left over from the first, by reading and by test:

- Per-context state is gone with the context: its observers and streams are cleared and its
  scope is cancelled, with every collector the hook launched on it (the storage collector, the
  entitlement writers, the schedule launches, the gate).
- The singletons the per-process part fills (`SharedRealmEntitlements`, `onRecordUsable`, the
  emitter holders, `RealmRegistryHolder`, `SyncSchedulerHolder`) name the torn-down context or
  the dead runtime until the next attempt fills them again. Nothing reads them in between that
  the failed request did not already fail.
- The merger registry is the process's and is registered into again, as every session's hook
  always did.
- **A runtime the first attempt built and published** is dead with its scope. The next attempt's
  `initSyncService` runs on a context that owns the process's work, finds the published runtime
  dead and replaces it. ⚠⚠ That is the re-election path of §3.6, which P4 plans to delete as
  unreachable: **on iOS it is reachable through this retry and P4 must keep it for the context
  that owns the process's work.**
- On an empty store the hook makes 23 store accesses on its own thread, 5 of them writes, and
  all before the runtime is published. So a store refusal after the publish needs a store with
  rows in it; the test for that case throws from a dependency the per-process part resolves
  later.

Alternatives not taken, for the fence: asking the store whether it serves before minting (the
registry would need the shared replica's types, and a fence that lands mid-hook would still
throw); making `SessionAwareLocalTaskExecutor` turn a failed lookup into a typed failure (it
changes the first throw on every host, and a stream's start has no result to carry it). For the
retry: a host-supplied predicate over the store's own types instead of a common marker (one more
binding to get wrong per host); serving client sessions meanwhile, as after a fence (their hooks
would run through once the refusal lifted and be given no runtime).

### 14.5 Decisions the design left open

1. ⚠ **Control's launch runs two hooks, and the three start passes twice.** `inferNow()`,
   `reconcileAll()` and the two health passes are synchronous inside the hook (§10.6 item 3), on
   the system session and again on Control's own. A caller on another thread, the main thread
   included, waits on the mint lock for the first of them, where before it was handed the
   published session at once. On the simulator with an empty in-memory store it does not show:
   the four graphs of `ControlSystemSessionTest` start and stop in under half a second together.
   **Not measured on a phone with a large timeline or health history**, which is where it could
   matter to the launch watchdog. For the maintainer to rule on with a device.
2. **A failure that is not the store's is final for the graph on iOS too.** Every request of
   Control then throws until the graph is rebuilt or the app relaunched. On iOS that is harsher
   than on desktop: a throw that reaches Swift through a call not bridged as throwing aborts.
   ⚠ This item first said "no trigger was found by reading". That was wrong: the store's
   refusals that fence nothing are triggers, and a review found them (§14.4). What is left final
   is a throw that is neither kind of refusal, for which no trigger is known. Whether Control on
   iOS should then abandon the graph and say so on screen is undecided.
3. **The election ordering is covered by the same lock** (§13.5 item 1). The host-specific half
   is a hook statement that mints a client session on the hook's own thread: iOS touches the
   in-process client in the gate alone, which launches on the session scope
   (`Dispatchers.Default`). ⚠ The table of §11.2 was not repeated for iOS: a handful of starts
   per test run, no held-open window.
4. **The lock order of §11.5 item 5, for iOS** (the mint lock against the store's gate is
   §14.9). `installRealRuntime` resolves singles on the main thread while a worker may be inside
   the system hook. The store is resolved first (creating the
   `TenshuClient` resolves the database), before any coroutine that can mint is launched, so the
   hook does not wait on the main thread for the store's open. The other singles the main thread
   creates there were not read one by one; a simulator launch of the real app did not hang
   (§14.8).
5. **The sum is passed, so Control's cadence is what it was.** Measured on Control's graph with
   no UI: the client sum reaches 1 and the system context's own count is 0. Before, that stream
   counted on Control's own session, which built the runtime. Rule P stops the loop in the
   background, so the open question of §11.6 costs less here than on Android.

### 14.6 Tests

| What | Where | What it shows |
|---|---|---|
| The flag, per app | `assertSystemSessionChoice`, called by `assertDeclaresPinnedServiceVersions` in every app's `DeclaredServiceVersionsTest` (ten modules, simulator) | Each app's graph, assembled the way the app assembles it: Control's registry mints a system session, the nine route-1 apps' do not. A new app is covered the day it has the guard. |
| Control's graph | `ControlSystemSessionTest` (`:tenshu-sdk-ios-control`, simulator), over `ControlSurface.runtimeModules()` | The runtime is built on the system context, Control's own session does not own the process's work, `SyncSchedulerHolder` names the runtime's scheduler, the strand pass is off. The gate's stream is on a client session and the system context's own count is 0. |
| §6 (d), the fence rebuild | the same class | The old graph closed as the rebuild closes it: its runtime is dead, its system session's scope is cancelled, and every coroutine of its root job has ended. The new graph's runtime is another one, on the new graph's system context, alive. |
| The stand-in | the same class; `ClientRegistryTest` (`:core-common`, `commonTest`, so JVM and simulator) | Over a store that refuses writes the first request throws the store's refusal, the next is served, no system session and no runtime exist, and the rebuild over a store that serves has both. A fence wrapped in another throw is recognised; any other failure stays final; the system hook is not tried again. After a fence a client's context is one that owns the process's work, and the service's teardown keeps no session. |
| A refusal that may lift | `ClientRegistryTest`; `ControlSystemSessionTest`; `StoreRefusalKindsTest` (`:core-common`, simulator) | The call throws the refusal, no client session is minted, the next call runs the system hook again on a new context, and a fence on the second attempt ends in the fallback. On Control's real hook: each of the first 30 store accesses refused in turn, and one refusal placed after the runtime's publish, and the next request ends with a live runtime on the system session (a new one where the first attempt's was dead). The store's own types: which carry the marker, and that a fence does not. |
| The mint and the gate (§14.9) | `ClientRegistryConcurrencyTest` (`:core-common`, `desktopTest`); `MintWaitStepTest` (`:tenshu-sdk-ios-core`, simulator); `ReplicaProtectionTest` (`:core-common`, simulator) | Two threads: the system hook parked on a gate that only the second caller's wait step opens. With the step the caller is served; with none it blocks until something else opens the gate. The step itself: the main thread asks for the protection, pauses longer when refused, and any other thread only pauses. **The real gate:** a thread parked in `gate.park` under a real `ReplicaProtection` while latched stays parked when another thread asks for the implicit token, and runs on when the main thread asks. |
| The retry's two limits (§14.4) | `ClientRegistryConcurrencyTest`; `SessionAwareLocalTaskExecutorTest` (`:core-common`, `commonTest`); `ControlSystemSessionTest` | A caller that was waiting while an attempt was refused is thrown that refusal and the hook has run once; the caller after it runs it once more. The executor answers the refused lookup as a failure from each of its entry points, asks again on the next call, and lets a fence or any other throw escape. On Control's real graph: an op through the in-process client while the store refuses comes back as a failure with no session minted, and succeeds once the refusal lifts. |
| A route-1 graph | `RouteOneHasNoSystemSessionTest` (`:tenshu-sdk-ios-core`, simulator), over `FirstPartyLocalRuntime.assembleBase` | No system context; the runtime is built on the app's own session, which owns the process's work. |
| The bindings | `SessionInitPartsWiringTest` | The iOS platform module binds nothing and Control's own module binds `true`, once; the iOS stream-count argument and its condition; `rebuildRealRuntime` closes the old graph before it installs the new one. |

Each guard was removed once and the tests run again. All twenty-four went red (nine before the
first review, ten after it, five after the second, each on the code as it then stood):

| Removed | Red |
|---|---|
| Control's `MINT_SYSTEM_SESSION` binding | All four of `ControlSystemSessionTest`; Control's `DeclaredServiceVersionsTest`; the binding test of `SessionInitPartsWiringTest` |
| The binding moved into the iOS platform module | `RouteOneHasNoSystemSessionTest`; Fit's `DeclaredServiceVersionsTest` (the only route-1 guard run for it); the binding test |
| `activeStreamCount` on iOS | The stream-count test of `SessionInitPartsWiringTest` |
| Its `takeIf { hostMintsSystemSession }` | The same test |
| The store refusal recognised at all | Two of `ClientRegistryTest`; the stand-in case of `ControlSystemSessionTest` |
| The cause chain followed | `aStoreRefusalWrappedInAnotherThrow_isStillRecognised` |
| The registry's mark read before a mint (the system hook tried again) | `aSystemInitialisationTheStoreRefused_isNotFinal…` |
| `serviceScope` made a child of the graph's root job | The fence rebuild case |
| `rebuildRealRuntime` closing before installing | The rebuild test of `SessionInitPartsWiringTest` |
| The wait step used (a waiter blocks on the mint) | `aCallerThatMustReopenTheGateForAParkedSystemInitialisation_isNotBlockedOnTheMint` |
| `RetryableStoreRefusal` recognised | Two of `ClientRegistryTest`; the 30-access sweep of `ControlSystemSessionTest` |
| The refusal thrown to its caller (answered `null`, so a client is minted) | Two of `ClientRegistryTest` |
| The refusal not recorded (stored as the final failure) | Two of `ClientRegistryTest`; the sweep |
| Contexts minted with the flag off after a fence | `afterAFence_aClientSessionIsMintedAsOnAHostWithoutASystemSession` |
| The teardown keeping no session after a fence | `afterAFence_theServicesTeardownEndsTheProcesssOwnSessionToo` |
| Control's `SYSTEM_MINT_WAIT` binding | The first case of `ControlSystemSessionTest` |
| The main thread's request for the protection in the step | Two of `MintWaitStepTest` |
| The marker on `StoreUnavailable` | `StoreRefusalKindsTest`, first case |
| The marker on `ReplicaAccessFailed` | `StoreRefusalKindsTest`, second case |
| A waiter thrown the refused attempt's refusal | `aWaiterThatBeganBeforeARefusedAttempt…` (the hook ran twice) |
| The executor's answer to a refused lookup | One of `SessionAwareLocalTaskExecutorTest`; the op case of `ControlSystemSessionTest` |
| The proxy module passing `failureContext` | The op case of `ControlSystemSessionTest` |
| A fence winning over a refusal for now in the executor | `aFenceOrAnyOtherThrowOfTheSessionLookup_stillEscapes` |
| The implicit token reopening the gates (`ReplicaProtection.begin`) | `aThreadParkedWhileLatched_isUnparkedByTheMainThreadsRequestForTheImplicitToken` |

⚠ What the simulator tests stand in for: the store and the Keychain are in memory, not the
SQLite shared replica; the rebuild is `closeProxyGraph` and a second assembly, not
`SharedReplicaHost` driving `rebuildRealRuntime` (the audit pins that the two are the same two
calls, by source text); the stores that refuse are fakes of the stand-in's and of a deferred
access's contract, not `NotReadyReplicaStore` or the SQLite store's admission.
⚠ The fence-rebuild test **joins** the old graph's root job before it builds the next graph, to
be able to assert that the old loops ended. Production's `closeProxyGraph` cancels and never
joins (the rebuild is on the main thread), so there the old graph's cancelled coroutines and the
new graph's can overlap until each old one reaches its next suspension. That overlap is as it
was before this phase (the old runtime was on a client session of the same root job) and the
test does not cover it. The stream-count argument is
pinned by source text alone: the scheduler's input cannot be read from outside it.

### 14.7 Found on the way

- **The flag could not go where desktop and Android have it.** Bound in the iOS platform
  module, it is on for every route-1 app.
- **§11.5 item 1 and the stand-in contradict each other on iOS**, and nothing recorded it:
  "a system initialisation that throws is final" was decided for hosts whose graph is the
  process, and iOS is the one host where the hook throwing is an expected state.
- **`docs/tech-debt.md`, "A session whose initialisation threw stays published"**, proposes to
  unpublish and destroy such a session so the next caller mints again. On iOS's stand-in that
  would make every caller pay a hook and a throw. §14.4 keeps today's behaviour there on purpose;
  that entry's fix has to keep the stand-in case apart too.
- **An EPC-paired app's session used to install the process's work a second time** (§14.3). Not
  observed, by reading.

### 14.8 Not verified, and what P2c leaves owed

Run on macOS, in the session that built this, on the code as committed (this section and
the tech-debt note were written after the runs):

- `./gradlew compileTestKotlinIosSimulatorArm64 --continue`: green.
- `./gradlew iosTestCheck`: all 21 modules' simulator suites executed (none up to date), 4272
  tests, 0 failed, 2 skipped. That includes the ten `DeclaredServiceVersionsTest` guards with the
  new assertion, `ControlSystemSessionTest` and `RouteOneHasNoSystemSessionTest`.
- `scripts/ios-smoke.sh --build-only control fit`: both compile, Swift included.
- **Control, the real app, on a simulator** (its own device, iOS 27.2, the SQLite shared store):
  a launch logs `sync runtime elected by session 'tenshu/proxy/system'` and then Control's own
  session `reusing this process's sync runtime`. **A fence rebuild in that running process:** a
  realm made with `-genesisAutoComplete`, then "Start fresh on this device" from the reinstall
  gate. The host logged the graph held, fenced and stopped, then `rebuilding the graph
  (EXPLICIT)`, and the rebuilt graph's runtime was again elected by `tenshu/proxy/system`, in
  the same process, with the forget's queue purge (5 items) served by Control's own session.
- **Fit, the real app, on the same simulator**: launched and stayed alive. ⚠ It assembled no
  runtime: no realm was provisioned to it there, and why was not pursued. A route-1 graph with
  the flag off is covered by the simulator tests, not by this launch.
- `scripts/run-gate.sh`, once: 148 test tasks executed, 2575 test classes with fresh results, the
  JS test line green (29 modules), both compile lanes green. It ended red on two things:
  - The commerce Postgres suites: no Docker running.
  - `FetchEntityBlocksByWireIdSystemTest` (`:system-test-utils`), once. It compares two reads of
    a live relay mailbox taken one after the other, and a second block for the same entity
    landed between them. Run alone afterwards it was green six times of six. That module's
    wiring mints no system session, where this phase's registry change is not reachable. Not
    fixed here.
- Master gained two commits after the gate (Drive content search, Linux packaging; neither
  touches a file of this phase). Merged, and on the merged tree: the whole simulator suites of
  `:tenshu-sdk-ios-drive` (124), `:tenshu-sdk-ios-control` (30) and `:tenshu-sdk-ios-core` (214),
  the two `ClientRegistry` test classes and `SessionInitPartsWiringTest`, all green. ⚠ The full
  gate was not run again on the merged tree.

After the review, on the code as then committed:

- The whole `:core-common` `desktopTest` (1120 tests, 0 failed, 5 skipped) and simulator suite
  (1389, 0 failed), the whole `:tenshu-sdk-ios-control` (32) and `:tenshu-sdk-ios-core` (217, 2
  skipped) simulator suites, `SessionInitPartsWiringTest` (7), Android's
  `AndroidSystemSessionWiringTest` (2), `SystemSessionRuntimeOwnerTest` (10) and
  `SystemSessionRuntimeOwnerIntegrationTest` (6): all green.
- `compileTestKotlinIosSimulatorArm64 --continue` and `:core-common:compileTestKotlinJs`: green.
  `scripts/ios-smoke.sh --build-only control`: compiles.
- Control, that build, on a simulator of its own: launched, runtime elected by
  `tenshu/proxy/system`, then 45 s in the background and back to the foreground in the same
  process. ⚠ That is an ordinary round trip. It does not put the loss of protection inside the
  system hook.
- ⚠ **Not run again after the review: `scripts/run-gate.sh`, `iosTestCheck` as a whole, and the
  fence rebuild in the real app.** The Mac's disk filled during this round; the build outputs
  of this worktree were deleted to finish it.

After the second review, on the code as then committed: the same list again, all green. The
whole `:core-common` `desktopTest` (1124, 5 skipped) and simulator suite (1393), the whole
`:tenshu-sdk-ios-control` (33) and `:tenshu-sdk-ios-core` (217, 2 skipped) simulator suites,
`SessionInitPartsWiringTest` (7), `AndroidSystemSessionWiringTest` (2),
`SystemSessionRuntimeOwnerTest` (10), `SystemSessionRuntimeOwnerIntegrationTest` (6),
`compileTestKotlinIosSimulatorArm64 --continue`, `:core-common:compileTestKotlinJs` and
`scripts/ios-smoke.sh --build-only control`. ⚠ Still not run again since the first review:
`scripts/run-gate.sh`, `iosTestCheck` as a whole, and the real app on a simulator with this
round's code.

Not run, and not claimed:

- **A phone.** No real iPhone, so no signed build, no App Group container under data protection,
  no launch before first unlock, no background refresh, no launch watchdog (§14.5 item 1).
- **The hang of §14.9, end to end.** It is shown in two halves: the lock half with two threads
  and a latch standing for the gate (JVM), and the gate half with a real `ReplicaProtection` and
  a thread really parked in `gate.park` (simulator). Not shown as one: a running app that loses
  its protection in the middle of the system hook while its main thread asks for a session.
  `SharedReplicaBinding.systemMintWaitStep`, the few lines that join the halves (the installed
  adapter's `protectNow`), ran in no test.
- **A real deferred admission.** `ReplicaAdmissionDeferred` and `WalResetPending` thrown by the
  SQLite store into Control's hook at a background launch: the tests throw a stand-in type that
  carries the same marker.
- **The stand-in in the real app.** `NotReadyReplicaStore` under Control's real graph with the
  flag on: the simulator test uses a fake of its contract (§14.6). The existing
  `SharedReplicaHostTest` case over the stand-in assembles a route-1 graph, where the flag is
  off.
- **`SharedReplicaHost` driving a rebuild after a fence that was not a forget** (a sibling's
  migration or wipe), in the real app.
- **An EPC-paired app** connecting to Control with the flag on.
- The election measurement of §11.2 for iOS (§14.5 item 3).

Owed, and not built here:

- **Launch cost on a phone with history** (§14.5 item 1), and whether the start passes should
  run on the system session alone (§10.6 item 3, now for three hosts).
- **What Control on iOS should do when the system initialisation fails for a reason that is not
  the store** (§14.5 item 2).
- **Callers that meet a refusal more than once.** While the store refuses for now, every op
  through the in-process client answers a failure (§14.4). Whether every screen of Control
  reads such a failure sensibly was not audited.
- **P4 must keep the dead-runtime replacement for the context that owns the process's work**
  (§14.4): the retry reaches it.
- **§13.3's constraint has no guard on iOS** (§14.3): a test that ends Control's own session and
  watches the gate would be Android's second case, on the simulator.
- **§9 item 8, §10.2's UNSURE rows and the session minted during a shutdown**, as §13.8 left
  them, now for iOS's system session too.
- `drive-upload-progress.md` §13 and the tech-debt entry this doc answers still describe the
  flag as off; their correction is P4's.

No stored row, wire shape, key or relay behaviour changed, so no version bump and no threat-model
amendment, as §7 said.

### 14.9 The mint lock and the store's gate

Found by review. `ClientRegistry.systemContext` holds the mint lock for the whole system hook,
and every `getExecutionContext` passes through it (§11.1 item 8). On desktop and Android the
hook waits on no other thread. On iOS it can: an access made off the main thread while the
process has no protection **parks at the shared store's gate** (`ReplicaProtection`,
`awaitAdmission`), and the gate is reopened by the foreground notification, which is delivered
on the main thread. The store's rule is that a parked thread holds nothing and the main thread
is never parked.

The hang: a `Dispatchers.Default` coroutine (the announcer, the grant poll, the background
refresh's read) is first to mint; the protection lapses in the middle of the hook; the worker
parks holding the mint lock; at the next foreground the main thread's first request blocks on
that lock, so the notification that would reopen the gate is never delivered. Before this phase
`systemContext()` returned at once on iOS and a client session was published before its hook,
so the main thread never waited for a hook.

What was built: `ClientRegistry.systemMintWait`, a host's step. With it set, no caller blocks on
the mint: each tries the lock and runs the step until it gets it. Control binds
`ControlSharedReplica.systemMintWaitStep` (`mintWaitStep` in `:tenshu-sdk-ios-core`): on the
main thread it asks for the store's implicit token (`SharedReplicaLifecycle.protectNow`), which
reopens the gates, and pauses 10 ms; refused the token it pauses 250 ms, the gate's own
main-thread retry interval, and asks again; on any other thread it only pauses. That is what the
main thread's own access does when it is refused at the gate, so the wait on the mint is the
same kind of wait as the one the store already defines for the main thread.

Options not taken: minting the system session on the main thread in `installRealRuntime` (the
whole hook, and its start passes, on the main thread at every launch and every rebuild, and a
retry after a refusal that may lift, §14.4, would be minted by whichever thread asks next, off
the main thread again); the mint under a protection token (a token expires, and the access
after its expiry parks all the same).

⚠ What this does not change: the main thread still waits for the hook when a worker is inside
it (§14.5 item 1). It now waits without stopping the hook.
⚠ `shutdown()`, the non-suspending teardown, still blocks on the lock. Nothing on iOS calls it.

⚠⚠ **Not closed, from the second review. A real iPhone check has to cover all four before an
iOS release:**

1. **The same shape on other locks.** A worker parked at the gate inside the hook also holds
   `SyncRuntimeHolder.electionLock` (when it parks inside `initSyncService`) and the lock of any
   Koin single it is resolving. A main thread that waits on one of those is blocked as it would
   have been on the mint, and nothing reopens the gate. Before this phase the same worker held
   the same two locks inside a client session's hook, so this is not new with the flag, and it
   is not fixed here.
2. **The step helps only when the main thread is itself the waiter.** A main thread blocked in
   `runBlocking` on a worker that waits for the mint runs no step: the worker's step only
   pauses, since a thread that is not the main one may not take the implicit token while the
   process is latched.
3. **The main thread now waits in 10 ms steps** for the rest of a hook a worker started, where
   before the flag it was handed the published session at once (§14.5 item 1).
4. **Admissions while it waits may judge by a stale `backgroundTimeRemaining`.** Reported by
   the review; not confirmed by reading in this phase.

## 15. As built (P3)

**Conclusion: the held duties change is not needed any more and was not built. P1 put the four
host duties in the per-process part, P2 runs that part on the system session alone on every
Control host, and a route-1 graph has one session, so no production host piles them up or runs
one against a destroyed context. §3.4 was built: when a client session ends, the runtime's
observer seals the deltas its lanes had staged and takes over the saves it held during a lock.
Both were red on unfixed code. No stored row or wire shape changed.**

File names in this section are of the files as this phase left them.

### 15.1 The held change, re-derived

Every hook registration on a `SyncScheduler` in the repository, by a grep for
`addSyncCycleHook`, `addMaintenanceHook` and `onTickSettled` outside tests, read against master
with P2c in it. The scheduler has no other list a caller can add to.

| # | Hook | Installed where | Piles up? | Runs against a destroyed context? |
|---|---|---|---|---|
| 1 | Invite pickup (cycle) | The hosts' hooks, per-process part (desktop, Android, iOS) | No. With a system session, only the system session runs the part (`SessionInitParts.runsProcessPart`, `ExecutionContext.ownsProcessWork`). A route-1 graph has one session. | No. The system context is destroyed only by `shutdown` or the graph's cancel, which end the scheduler with it. |
| 2 | Mail tick (cycle), its `scope` | the same | No, as 1 | No. Its scope is the system session's. |
| 3 | Orphaned-file sweeper (maintenance) | the same; the sweeper is built by `initFileService`, per context | No, as 1. Every client context still builds a sweeper it never installs. | No, as 1 |
| 4 | `renewDue` (cycle) | the same | No, as 1 | No: a singleton bound from the system context |
| 5 | Join tracker, share stopper, grant poll | `installBackgroundGrantPoll`, on the build path | No: once per scheduler | No: the runtime's own context and scope |
| 6 | Shared-realm files, share reconciler | `installSharedRealmFiles`, the build path | No | No |
| 7 | Tombstone index backfill | the build path | No | No |
| 8 | Strand pass | the build path, first runtime only | No | No |
| 9 | `onTickSettled`, the orphaned-bytes sweep | the scheduler's constructor | No | No |
| 10 | `discardHeldSeals` (maintenance) | the build path (P0) | No | No |
| 11 | Invite pickup, `renewDue` | `SystemTestPlatformModule` | No: no `SyncRuntimeHolder`, each session has a scheduler of its own | No: they end with their scheduler |
| 12 | Invite pickup, contact-photo sweep, thumbnail pass | `tenshu-sdk-js` | No: one runtime per session | No |

The paths that differ from those rows, each read for the same two questions:

- **A system initialisation the store refused for now** (Control on iOS, §14.4). If the refusal
  lands after the duties were installed, they stay on the first attempt's scheduler, which is
  dead with the torn-down session's scope. The next attempt builds a new scheduler and installs
  one copy on it. The old copies run only if something ticks the dead scheduler by hand, and the
  one way to (`DrainSync` or `SyncNow` through `SyncSchedulerHolder`, which names it until the
  next attempt fills the holder again) is an op that needs a session, and none is minted while
  the refusal lasts. iOS has no `SyncPushWorker`. Not reachable.
- **Control on iOS after a fence** becomes a host without a system session, so every client
  session runs the per-process part. Each of their hooks throws at its first write
  (`initFileService` seeds `/`, §14.4), before the duties, and the host rebuilds the graph.
- **A host without a system session that runs several sessions over one holder** installs one
  copy per session. No production host does; `withoutASystemSession_eachSessionInstallsTheDutiesOnTheOneScheduler`
  pins the shape.

So, against the two parts of the held change:

1. **`SyncProxyComponents.processDuties` is redundant with `perProcess`.** Its once-guard was the
   runtime election. The per-process part's guard is the registry's decision of which context
   owns the process's work, made when the context is minted, and on every Control host that is
   the system session that builds the runtime. Not built, and §4's adjustment 2 ("install from
   the per-process part") is already what the hooks do.
2. **An owner-scoped hook buys nothing with §4's owner.** With the owner `runtimeScope`, the
   owner ends exactly when the scheduler's loop does, so the guard would only skip a by-hand tick
   of a dead scheduler, which the list above finds unreachable. Not built. ⚠ If a later change
   makes a dead scheduler reachable by hand (P4 keeps the replacement path, §14.4), the guard
   belongs in `drainNow*` for the whole tick (§3.7), not per hook: the build path's own hooks
   (rows 5 to 10) would run there too.

### 15.2 §3.4: what an ended session leaves, and who seals it

A client session's observer holds two things the runtime's observer never sees:

- **Its lanes.** Each lane-tagged save is appended to the lane journal before it is staged, and
  the journal rows go when a checkpoint, a close or a replay seals them. The journal is one array
  in the store (`PENDING_LANE_DELTAS`, `SyncDelta` rows), and **it records neither a session nor
  a lane.** The replay (`replaySyncLaneJournal`) is therefore across lanes and sessions by
  design, and the unlock edge's replay, on the runtime's observer, already sealed what an ended
  session left. Without an unlock nothing did: on a process-lifetime runtime that is until the
  next lock and unlock or the next restart.
- **Its held saves**, made while the realm was locked: in that observer's memory only. The unlock
  edge hands over the held saves of the sessions answering (`SessionSyncObservers.sealHeldSaves`,
  by `isActive`), so an ended session's, and a cancelled one's whose Job a `NonCancellable` child
  still holds open, never got a block. The row reached peers at its next save. §3.4 called this an
  existing defect by reading; the test below was red on unfixed code.
- **Saves already handed to its emit channel.** The session's cancel stops the consumer. A save
  given to the consumer waiting at the channel is dropped by the prompt cancellation guarantee,
  and the ones queued behind it are never received. That includes held saves the unlock edge had
  just moved onto that channel.

What was built:

1. **At the session's end**, `SyncObserver.adoptLeftoversOf(ended)` on the observer of the runtime
   alive at that moment, read from `SyncRuntimeHolder` in the completion handler of each client
   session's scope (`registerSessionObservers`, which takes the holder on the reuse path and
   nothing on the build path). It takes:
   - the lanes: if the ended observer has a lane with deltas journalled since its last checkpoint,
     or a lane that spilled, a journal replay is queued on the runtime's consumer. While the realm
     is locked the replay is a no-op and the unlock edge's own replay seals them, as before;
   - its saves (`handOverSavesTo`): the ones the channel dropped undelivered (kept by the channel's
     `onUndeliveredElement`), the ones still queued on it, then the held ones, in that order. Each
     becomes the runtime observer's own save: queued for sealing while the realm is enabled, held
     there while it is not. A lane tag is dropped, so it is sealed alone.
2. **At the unlock edge**, for a session that is listed and cancelled: once its consumer has
   stopped, its saves are handed to the runtime's observer ahead of that observer's barrier, so
   the edge seals the row before any held content goes. While its consumer still runs the edge is
   not taken and the next tick asks again.
3. **No live runtime, no adoption.** The holder is read with `isAlive()`, and an observer whose
   own consumer is gone refuses (`adoptLeftoversOf` answers `null`); the session's end is then
   logged as not adopted. The two read the same scope (the runtime observer's consumer is on
   `runtimeScope`, also with a `processScope`), so the first is the second's shortcut.
4. **A save held as the realm unlocks** is looked at twice: after the hold, if the realm is enabled
   by then, it is handed on at once rather than left for the next lock and unlock.

Decisions the design left open:

- **No session field in the journal.** Recording one would reshape `SyncDelta`, a type that also
  travels inside `DeltaBatchPayload`, so House Rule 9 would apply. The ended observer's memory
  answers the one question the fix needs (did it leave anything), and the replay needs no more.
- **The cost of not recording one:** the replay also seals deltas other sessions' open lanes
  have staged, and their own checkpoint seals them again. A receiver skips a delta at an HLC it
  holds, so this is a duplicate block, the cost the unlock replay already has. It runs only when
  the ended session left lane deltas, so an app that unbinds with nothing staged leaves another
  app's task alone (`aSessionThatEndsWithNothingStaged_leavesAnotherSessionsLaneAlone`).
- **When:** the lanes at the Job's completion, because they are the emit consumer's own state. The
  saves as soon as the consumer has stopped, which the unlock edge checks, because a save taken
  from under a consumer still draining its queue would be sealed out of order. So a session whose
  Job stays incomplete behind a `NonCancellable` child has its saves sealed by the next unlock
  edge and its lanes at completion. ⚠ On an enabled realm with no edge coming, its saves wait
  for completion too: only the edge looks at cancelled sessions.
- **The target is read when the session ends**, not when it started: on a host without a system
  session the runtime it started with may have died with its builder and been rebuilt by another
  session.
- **Order:** the replay is queued before the saves, so on an enabled realm lane deltas journalled
  earlier are sealed before saves held during a later lock.
- **The building session** has no one to adopt from it. On a host with a system session that is
  the system session, which ends only with the runtime. On a host without one its lanes are
  sealed by the next build's journal replay and its saves are lost, as before.

Not verified, by reading or test:

- **That every merger is idempotent on a re-applied delta.** The duplicates the whole-journal
  replay can cause rely on it. Last-writer-wins and tombstones were checked; the `Merge`-strategy
  mergers were not, one by one.
- **That a save's `Data` never needs the ended client's context.** An adopted save is sealed
  through the runtime's context, after the client's was destroyed. A lazy composite that
  materialises through its own context would not; none was found, and none was looked for
  type by type.

### 15.3 Tests

| What | Where | What it shows |
|---|---|---|
| §6 test 5 | `EndedSessionLeftoversTest.aSessionThatEndsWithDeltasStaged_hasThemSealedWithoutAnUnlock` (`:sync-service-proxy`, `commonTest`, run on the JVM only, §15.5) | Two staged deltas of an app's lane are journalled; the app's session ends; with no unlock edge, the journal is empty and a block is queued. Red on unfixed code (`expected:<0> but was:<2>`). |
| The held save | `…aSaveHeldDuringALock_isSealedAtTheUnlock_whenItsSessionEndedBeforeIt` | A save made through an app's session while locked; the session ends; the runtime's consumer runs while still locked; at the unlock edge a block carrying that row is queued. Red on unfixed code. |
| A spilled lane | `…aSessionThatEndsLockedWithDeltasStaged_hasThemSealedAtTheUnlock` | Green on unfixed code too: the unlock edge's replay reads the one journal. Pins that the store-wide journal is what makes the replay enough. |
| The gate | `…aSessionThatEndsWithNothingStaged_leavesAnotherSessionsLaneAlone` | Another app's open lane keeps its journalled delta when an app with nothing staged ends. |
| §6 test 7 | `SystemSessionRuntimeOwnerTest.afterEveryClientUnbinds_aByHandDrainRunsEachProcessDutyOnce` (`jvmTest`) | Three app sessions come and go; with none left, `drainNowStalled()` runs the cycle duty and the maintenance duty once each. Green on unfixed code: P2 made it true. |
| The twin | `…withoutASystemSession_eachSessionInstallsTheDutiesOnTheOneScheduler` | Two sessions, two copies, on a host without a system session (§15.1). |
| A cancelled session at the unlock | `…aSaveHeldByASessionCancelledButNotYetComplete_isSealedByTheUnlockEdge` | An upload in a `NonCancellable` span holds the app's Job open after its cancel; the unlock edge seals its held row, and its completion does not seal it again. Red on the first fix. |
| Saves on the channel | `…savesHandedToASessionsChannel_areSealedWhenItIsCancelledBeforeItsConsumerRuns` | Two saves, then the cancel before the consumer runs: the first given to the waiting consumer, the second queued. Both are sealed. Red on the first fix. |
| The edge and a running consumer | `…theUnlockEdgeWaitsForACancelledSessionsConsumerToStop` | The edge is refused while a cancelled session's consumer has not stopped, and taken once it has. |
| A rebuilt runtime | `…aSessionEndingAfterTheRuntimeWasRebuilt_handsItsLeftoversToTheLiveRuntime` | Host without a system session: the builder ends, another session rebuilds, then an app that outlived the first runtime ends with a held save; the new runtime seals it. Red on the first fix (the save went to the dead runtime's observer). |
| The refusal | `…anObserverWhoseConsumerIsGone_refusesTheLeftovers` | An observer with a cancelled consumer takes nothing; a live one then takes the save. Red on the first fix. |
| The second look | `…aSaveAdoptedAsTheRealmUnlocks_isNotLeftHeld` | The realm reads locked at the first look and enabled at the second: the save is sealed with no unlock edge. |
| An existing case | `SessionEmittersTest.finishingATaskOnAnEndedSessionStillReturnsTheTerminalRow` | It asserted that the ended session's lane stayed unsealed. It now asserts that the lane is sealed exactly once, by the runtime. |

Test 7 runs on a hook of the hosts' shape in `:sync-service-proxy`, with stand-in counters for
the four duties. The hosts' own placement of the duties in the per-process part is pinned by
`SessionInitPartsWiringTest`'s lists.

Each guard was removed once and the tests run again:

| Removed | Red |
|---|---|
| The adoption at session end | Test 5; the held save |
| The runtime's observer passed on the reuse path | Test 5; the held save |
| The lane replay | Test 5 |
| The replay's gate (replay on every session end) | The gate case |
| The held saves handed over | The held save |
| Held saves queued for sealing while locked, instead of held | The held save. ⚠ It first survived: the test let the runtime's consumer run only after the unlock and counted all queued blocks, which the epoch bump also fills. The test now runs the consumer under the lock and counts the row's own blocks. |
| `ExecutionContext.ownsProcessWork` answering `true` for every session | Test 7, and five other cases of `SystemSessionRuntimeOwnerTest` |
| The unlock edge's hand-over of a cancelled session's saves | The cancelled-session case |
| The edge waiting for that session's consumer to stop (`continue` instead) | The edge-and-consumer case |
| The channel's undelivered saves kept | The channel case, first save |
| The channel's queued saves handed over | The channel case, second save |
| The refusal of an observer whose consumer is gone | The refusal case |
| The second look after a hold | The second-look case |
| `isAlive()` on the holder's runtime | ⚠ Nothing: the refusal backs it, reading the same scope (item 3 above). Kept as the shortcut. |

### 15.4 Found on the way

- **Saves on an ended session's emit channel were lost** (§15.2), found by reading in the first
  round and fixed in the second by the channel's undelivered-element handler and a drain once
  the consumer has stopped. Neither `ClientRegistry` nor the teardown changed.
- **Content an app's observer holds while locked** is not adopted. By reading, nothing reaches
  it: every content producer emits through the runtime's observer
  (`SyncProxyComponents.fileContentEmitter`).

### 15.5 Not verified, and what P3 leaves owed

Run on macOS, in the session that built this, on the code as committed:

- `:sync-service-proxy:jvmTest`, the whole module: 1739 tests, 0 failed. ⚠ That module's
  `commonTest` runs on the JVM only: its JS test compile is disabled and it is not in
  `iosTestCheck`, so `EndedSessionLeftoversTest` has not run on JS or the simulator.
- `SystemSessionRuntimeOwnerIntegrationTest` (`:control-shared`, desktop): 6, green.
- `./gradlew compileTestKotlinIosSimulatorArm64 --continue`: green. The simulator suites of
  `:tenshu-sdk-ios-control` (33) and `:tenshu-sdk-ios-core` (217, 2 skipped): green. No `iosMain`
  changed, so `scripts/ios-smoke.sh` was not run.
- `scripts/run-gate.sh`, once: 148 test tasks executed, 2602 test classes with fresh results, all
  green, the JS test line green (29 modules), both compile lanes green. It ended red on two
  things this change does not touch: the commerce Postgres suites (no Docker running), and the
  harness-hygiene check, which counts new real-time sleeps in `ClientRegistryConcurrencyTest` and
  `ReplicaProtectionTest` (both P2c's files, unchanged on this branch).

After a review round (the hand-over from the cancel, the live-runtime target, the refusal and
the second look, §15.2 items 2 to 4), on the branch merged with master: `:sync-service-proxy:jvmTest`,
the whole module, 1745 tests, 0 failed; `SystemSessionRuntimeOwnerIntegrationTest`, 6, green;
`compileTestKotlinIosSimulatorArm64 --continue`, green. ⚠ Not run again after that round:
`scripts/run-gate.sh` and the two iOS simulator suites.

Not run, and not claimed:

- **The Android smoke gate and any device.** Only `:sync-service-proxy` common code changed, which
  every host runs; no `androidMain` changed. The maintainer's side runs the smoke gate before merge.
- **An ended session's leftovers under real IPC**: a Binder unbind or a socket replacement while
  an app has a lane open or saves held. The tests end the session through the registry.
- **`iosTestCheck` as a whole.**

Owed, and not built here:

- **A cancelled session's saves on an enabled realm** wait for its Job's completion (§15.2,
  "When"). Bounded by its uncancellable child.
- **The whole-journal replay's duplicate blocks** (§15.2). Narrowing it to the ended session's
  own deltas needs either their ids carried out of the observer (a non-spilled lane has them in
  memory, a spilled one does not) or a session field in the journal (House Rule 9).
- §14.8's list, unchanged.

No stored row, wire shape, key or relay behaviour changed, so no version bump and no threat-model
amendment.

## 16. As built (P4)

**Conclusion: an app's session never builds or replaces the engine on any host. One replacement
is kept: a dead engine that a system session built is replaced by a context that owns the
process's work, which is how iOS Control's retry after a store refusal ends (§14.4). The strand
claim flag and `processScope` are gone; `isAlive` and the election lock stay, each for a reason
below. `SyncRuntime`, `SyncRuntimeHolder` and `SyncRuntimeLoops` are now `SyncEngine`,
`SyncEngineHolder` and `SyncEngineLoops`. No stored row or wire shape changed.**

File and type names in this section are the new ones.

### 16.1 What was deleted, and why nothing on a production host reaches it

The hosts that pass a holder, read for who reaches `initSyncService`'s build:

| Host | Who builds | Can a built engine die while the holder lives? |
|---|---|---|
| Control on desktop, the Hub, Control on Android | The system session; an app's session is refused (`check(ownsProcessWork)`, P2a) | No: the system session ends only with `shutdown` or the graph's cancel, which end the holder's use with it |
| Control on iOS | The system session | Yes, once: a store refusal during the system initialisation tears that session down with any engine it published, and the next request mints it again (§14.4). No client session is minted meanwhile. |
| Control on iOS after a fence | A client context, minted with the flag off so that it owns the process's work (§14.4) | Only if the store served again, against its contract. The first engine to die is then the system session's and is replaced; one a client built after that is refused, not rebuilt, and that client's successor is left with no sync observer, so the fence being for good is load-bearing here |
| A route-1 app | Its one session | No: nothing on iOS calls `unregisterClient` or a quiesce (§14.3); the session ends with the graph's cancel, and the rebuild makes a new graph with a new holder |

`SystemTestPlatformModule` and `tenshu-sdk-js` pass no holder, so they never reach the
election; every call builds an engine of its own, as before.

1. **Re-election by an app session.** What was left of it after P2a was the dead-engine rebuild on
   a host where every session owns the process's work: the builder ended, and the next session to
   initialise built another engine. By the table, no production host reaches it. Now
   `SyncEngineHolder.checkMayBuild` decides, under the election lock, with no live engine
   published: the caller must own the process's work, and an engine already published (so dead)
   must have been built by `ClientRegistry.SYSTEM_CLIENT_ID`. Anything else throws.
   - **Why the builder and not the caller decides.** A rule of "only the system session replaces"
     would refuse the post-fence client in the table, and §14.4 minted those contexts with the
     flag off precisely so that the fence invariant is not load-bearing. The builder rule keeps
     that case and refuses exactly the one that is unsafe.
   - **Why the system session's dead engine is safe to replace and an app's is not.** §3.3's
     hazard: sessions that outlived a dead engine keep its tombstone registry and its session
     list, so a new engine's strand pass cannot ask them about a save under way, and their
     enqueues wake the dead scheduler. A system session is torn down while its graph lives only
     inside its own initialisation, before any client exists, so nothing outlived its engine. An
     app's engine dying while the graph lives means other sessions may have.
2. **`isAlive()`.** Kept where the kept path reads it: the reuse check (a dead engine is never
   handed to a session) and, through it, the build that replaces one. Deleted from the adoption at
   a session's end (§15.2 item 3): there it only shortened a refusal that
   `SyncObserver.adoptLeftoversOf` already makes for an observer whose consumer is gone, and §15.3
   measured it as changing nothing. Tests still read it as an assertion.
3. **The strand claim flag (`claimStrandApply`).** It let only the first engine of a holder run
   the pass, because of §3.3's hazard. A second engine on one holder is now built only by the kept
   replacement, where no session outlived the first, so the claim guards nothing. Nothing
   replaces it: the build passes `strandApplyEnabled` as read at that build. Two things checked
   first:
   - iOS's `strandApplyEnabled = false` is untouched and still read at every build;
     `ControlSystemSessionTest` reads it off Control's graph.
   - **The P2c retry.** With the claim, a first attempt that reached the build consumed it, so on
     a host with the pass on the retried engine would have run without the pass for the life of
     the process. Only iOS retries, and the pass is off there, so this was latent. Without the
     claim the retried engine runs the pass when the host allows it.
4. **`processScope`.** No production caller, by a repository-wide grep. The engine's loops, its
   observer's emit consumer and the build path's observers now share `coroutineScope ?:
   sessionScope`: the system session's scope on every Control host, the one session's on a route-1
   app, and the runtime's service scope on JS, which passes `coroutineScope`.

**Kept, and why:**

- **The election lock** (`SyncEngineHolder.electionLock`, `electing`). On a host that mints a
  system session the registry's mint lock already serialises the build, and every client's hook
  reads the engine after it. A host without one has only this lock against several sessions'
  hooks reaching the build at once (`SyncEngineElectionConcurrencyTest`), and it is what makes the
  published engine visible to them. ⚠ §14.9 item 1's hazard (a worker parked at the store's gate
  holding this lock) stands, unchanged: on iOS Control that worker holds the mint lock too.
- **`builderClientId`**, now read by the replacement rule as well as by tests.

### 16.2 Tests

| What | Where | Change |
|---|---|---|
| §6 test 4 | `SystemSessionRuntimeOwnerTest.clientsConnectingAndUnbinding_neverGetASecondRuntime` | Its strand claim assertion went with the claim; with one build, the pass is installed once. Green with the fallback removed: the exit criterion. |
| An app's dead engine | `…withoutASystemSession_theFirstAppBuilds_andADeadRuntimeIsNotReplacedByAnotherApp` | Was `…andADeadRuntimeIsRebuilt`, which pinned re-election. Now the next app is refused and the holder keeps the dead engine. |
| The kept replacement | `…aDeadRuntimeTheSystemSessionBuilt_isReplacedByTheSystemSession` (new, JVM) | The system session's own dead engine is replaced by it. The whole path, store refusal included, is `ControlSystemSessionTest.aRefusalAfterTheRuntimeWasPublished_leavesADeadRuntime_whichTheNextRequestReplaces` (simulator). |
| §3.1a in the system session's shape | `LaterSessionRuntimeDutiesTest.theRuntimesObserverSealsAfterEveryAppSessionEnded` | Was `theRuntimesObserverSealsAfterTheBuildingSessionsScopeEnded`, which passed a `processScope`. Now the engine is built on the system session, an app's session ends, and a save through the system context is still sealed. |
| Deleted | `EndedSessionLeftoversTest.aSessionEndingAfterTheRuntimeWasRebuilt_handsItsLeftoversToTheLiveRuntime` | Its setup was re-election itself (an app's engine dies, the next app rebuilds); the case cannot arise any more. |
| Deleted | `StrandApplyTest.onlyTheFirstRuntimeOfAProcessMayRunThePass` | Tested the claim. The kill switch keeps its own test, `theKillSwitch_keepsThePassFromEverRunning`. |
| Renamed | `SyncRuntimeElectionTest`, `SyncRuntimeElectionConcurrencyTest`, `HubRuntimeAssemblyTest.theSyncRuntime_…` | Now `SyncEngine…`. Bodies unchanged. |

Each guard was removed once and the tests run again:

| Removed | Red |
|---|---|
| The builder rule (an app's dead engine replaced by another app) | `…andADeadRuntimeIsNotReplacedByAnotherApp` |
| Every replacement (`check(false)` in place of the builder rule) | `…aDeadRuntimeTheSystemSessionBuilt_isReplacedByTheSystemSession`; on the simulator, `ControlSystemSessionTest.aRefusalAfterTheRuntimeWasPublished_…` |
| The owner rule (an app's session allowed to build) | Four of `SystemSessionRuntimeOwnerTest`: the arrival race, test 4, the app refusal and the Android teardown case |
| `strandApplyEnabled` ignored (pass installed on every build with a holder) | `StrandApplyTest.theKillSwitch_keepsThePassFromEverRunning` |
| The pass never installed | Three of `StrandApplyTest` |

Not mutated: the removed `isAlive` shortcut (§15.3 already showed removing it changes nothing),
and the reworked §3.1a test, which tests what the deletion left rather than a guard of its own.

### 16.3 The rename

`SyncRuntime` → `SyncEngine`, `SyncRuntimeHolder` → `SyncEngineHolder` (file too),
`SyncRuntimeLoops` → `SyncEngineLoops` (iOS), the holder's `runtime` property → `engine`,
`initSyncService`'s and `registerSessionObservers`' `runtimeHolder` parameter → `engineHolder`, the
two election test classes and the Hub test above. "sync runtime" → "sync engine" in comments, test
messages and five log lines:

| Before | After |
|---|---|
| `SyncProxy -> sync runtime elected by session '…' (one scheduler per process)` | `… sync engine elected by session …` |
| `SyncProxy -> reusing this process's sync runtime for a new client session` | `… sync engine …` |
| `SyncProxy -> the sync runtime built on session '…' is dead; rebuilding it on session '…'` | `… sync engine …` |
| `SyncProxy -> session '…' ended and no live sync runtime took over what it left unsealed` | `… sync engine …` |
| `[replica-binding] resolving the sync runtime threw: …` | `… sync engine …` |

No script, Swift source or test greps any of them (searched `scripts/`, every `.swift`, every
test). §13.8 and §14.8 quote the old lines as they were logged then.

Not renamed: `BackgroundOperation` (its id is in every schema, §12.3), `RuntimeIdentity` (a synced
relation), `RuntimeSyncBlockEmitter`, `runtimeScope` and the many uses of "runtime" alone in
comments, where the word also names a route-1 app's whole runtime (`FirstPartyLocalRuntime`) and
the JS SDK's. Doc headings and the quotes of them keep their words.

### 16.4 What ran

Run on macOS, in the session that built this:

- `:sync-service-proxy:jvmTest`, the whole module: 1744 tests, 0 failed (after the deletions, and
  again after the rename). `:core-common:desktopTest` 1127 (5 skipped), `:hub:test` 103,
  `:control-shared-proxy:desktopTest` 327 (10 skipped), `:control-shared-proxy:testAndroidHostTest`
  114 and `SystemSessionRuntimeOwnerIntegrationTest` 6, all green on the renamed tree.
- `./gradlew compileTestKotlinIosSimulatorArm64 --continue`: green. The simulator suites of
  `:tenshu-sdk-ios-control` (33, `ControlSystemSessionTest` among them) and
  `:tenshu-sdk-ios-core` (217, 2 skipped): green. `scripts/ios-smoke.sh --build-only control`:
  compiles, Swift included (the rename reached `iosMain`).
- The mutations of §16.2, each run against the test class named there.
- `scripts/run-gate.sh`, once: 147 test tasks executed (9 up to date), 2610 test classes with
  fresh results, all green; the JS test line green (29 modules); both compile lanes green; the
  harness-hygiene checks clean. It ended red on the commerce Postgres suites alone (no Docker
  running), which this phase does not touch.

Not run: `iosTestCheck` as a whole (only the two suites above), the Android smoke gate, any
emulator, device or real app, and `SystemTestPlatformModule`'s suites beyond what the gate runs.

### 16.5 Not verified, and what is left

- **No device and no emulator.** No `androidMain`, `:control` or `:drive-android` code changed
  except renamed identifiers; the Android smoke gate (House Rule 8) was not run here, for want of
  disk. The maintainer's side runs it before merge.
- **The post-fence replacement** (a client replacing the system session's dead engine after a
  fence, if the store served again) is kept by reading and by the JVM test of the builder rule;
  no test drives it end to end, as none did before.
- Left by the track, unchanged by this phase: §14.8's and §14.9's real-iPhone list, §13.8's
  Android smoke gate and two device checks, §15.5's owed items, and the §12 split, which needs a
  design doc of its own.

No stored row, wire shape, key or relay behaviour changed, so no version bump and no threat-model
amendment.
