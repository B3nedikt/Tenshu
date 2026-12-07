# A session context and a proxy context

**Status:** SC0 built (2026-12-02; §9 is the as-built record). SC1a built (2026-12-02; §10).
SC1b built (2026-12-02; §11), with four group C observers left per session for SC2. SC2a built
(2026-12-05; §12): one `SyncObserver` on the proxy, a part per session inside it. SC2b built
(2026-12-05; §13): every observer on the proxy, the session registry deleted. SC3a built
(2026-12-06; §14): the proxy's initialisation is an attempt thrown away whole when it fails. SC3b
built (2026-12-06; §15): every host's process work runs there on the proxy's caller, each session
attaches its part of the engine, and the system session is deleted. SC4 built (2026-12-07; §16): `ExecutionContext` is `SessionContext`. This doc is the follow-up that
[`sync-runtime-process-owner.md`](sync-runtime-process-owner.md) §12 decided on and left for a
design doc of its own: that track got every host to one sync engine owned by a process-lifetime
*system session*; this doc replaces the system session with what it stands in for. Reviewed once
against the code (2026-12-02); the corrections are folded in.

**Scope:** `ExecutionContext` (`SessionContext` since SC4; the sections before §16 use the old name) in `:core-common` and what it is split into; the observer registry
and the save path; the per-session state inside `SyncObserver`; where the process's own work
runs (the sync engine, the holders an OS-woken worker reads, scheduled `HeadlessSafe` ops); the
host initialisation hooks (`SessionInitParts` until SC3b) and the `init*Service` functions they call. **Not**
in scope: permissions ([`core-semantic-permissions.md`](core-semantic-permissions.md); §6 says
where the two meet), async observer dispatch
([`core-observer-async-dispatch.md`](core-observer-async-dispatch.md)), several processes sharing
one store on iOS (§8).

**Wire format and stored shape:** unchanged in every phase. No version bump (House Rule 9), no
relay change. `docs/sync/threat-model.md` names no system session, so no amendment is expected.

⚠⚠ **Read §2 before §4.** The split looks like moving fields between two classes. The work is in
the observer registry: today each save reaches exactly one copy of every observer, and the
design has to keep that true while the copies collapse into one.

⚠⚠ **And read SC-D6 before touching iOS.** The system session is fallible on iOS Control (the
shared store can refuse its initialisation), and its recovery relies on throwing a whole context
away. That property has to survive the move.

---

## 0. Decisions at a glance

| | Decision |
|---|---|
| SC-D1 | Two objects: one `ProxyContext` per proxy graph, owned by `ClientRegistry`; a `SessionContext` per app session that holds a reference to it. Composition, not inheritance. A stable `Session` handle is shared by a session and its per-request contexts. |
| SC-D2 | The observer registry moves to the `ProxyContext`. A save reaches every store-wide observer once, whoever made it. |
| SC-D3 | A save carries its originating `Session` (or none) through the whole observer contract: prepare, lane admission, dispatch. |
| SC-D4 | `SyncObserver` becomes one store-wide observer with a per-session part inside it, keyed by `Session`, keeping today's two-step end of a session (cancelled, then complete). |
| SC-D5 | The `ProxyContext` has a scope of its own, the graph's lifetime, quiesced last. Work for no app runs there. |
| SC-D6 | Process work is initialised on the `ProxyContext`, once per graph, by an attempt that can fail and be thrown away whole; the system session, `mintSystemSession`, `ownsProcessWork` and `SessionInitParts` are deleted. |
| SC-D7 | Operations still execute on a session context. Work for no app executes on the *proxy caller*: today's system session minus its initialisation hook. |
| SC-D8 | `ExecutionContext` is renamed `SessionContext` last, in one mechanical commit. |

Phases in §5: SC0 (the objects, the once-per-graph install point and the proxy caller; a
refactor), SC1 (store-wide observers, the payoff), SC2 (the save's session and one
`SyncObserver`, the hard one), SC3 (process work; deleting the system session), SC4 (the rename).

---

## 1. Why: what the system session stands in for

`ExecutionContext` carries two lifetimes in one object. Most of what it holds is the proxy's: the
database, the base `TContext`, the trait resolver, the operation factory, the materializer. All of
these are single per graph and passed in by `ClientRegistry`. A few things are one app's: the
attested `clientId`, the client connection, the stream registry, the schema-announce state, the
session scope.

The sync machinery needed something with the proxy's lifetime that could still save data, and a
save could only be made through a context. A context existed only as part of a session. So the
runtime-owner track gave the process a session of its own (its §12.1: "a hand-built process-level
context wearing a session's clothes"), after `drive-upload-progress.md` (its P7) had first built
the mechanism, and spent P1 sorting every line of every host's initialisation hook into
per-context, per-client and per-process parts so the system session would run the right ones.

That worked, and it left three costs this doc removes:

1. **Every observer exists once per session.** The registry is a constructor default on
   `ExecutionContext`, so each session, the system session included, has its own. A save fires
   only the registry of the context it was made through, and sync ingest only that of the context
   that built the engine. Every store-wide observer is therefore installed per context, so each
   copy sees its own session's saves. The track's defect list is mostly this one fact:
   - the tombstone for a row an app saved deleted nothing, because `TombstoneRegistry` observed
     only the builder's session (fixed by registering it on every session);
   - `ShareReconciler` observed one session (same fix);
   - the unlock edge replayed only one session's held saves (fixed by `SessionSyncObservers`);
   - an ended session's lanes and held saves were lost (P3, `adoptLeftoversOf`);
   - `docs/tech-debt.md`'s 2026-11-26 audit, "a save fires only its own session's observers",
     lists the rest, among them "Storage refusal and plane backoff are one flag per observer",
     "The scheduler reads the building session's observer for content state" and "Every
     session's unlock replay reads the one lane journal".

   Each fix added a mechanism. A store-wide registry makes the class of defect impossible.
2. **The system session is a session that is not one.** It has a `SystemClientConnection` that
   connects nothing, an id that is not an app, a mint lock, a failure mode of its own (P2c's store
   refusals, §14.4 there) and a flag every context consults (`ownsProcessWork`). Each host's hook
   is split three ways to feed it.
3. **On hosts without a system session the process's work runs on whichever session there is.**
   iOS route-1 apps, the JS runtime, `InProcessProxy` and the system tests answer
   `ownsProcessWork = true` for every session. Each mints one session per graph today, so this is
   correct by count rather than by construction; a second session on any of them would install
   the process's work twice.

---

## 2. ⚠⚠ The observer registry today, and the invariant the design keeps

**Shape.** `ObserverRegistry` is a copy-on-write list of `DataObserver`s with snapshot-then-iterate
dispatch (ADR 0008, "`ExecutionContext` decomposition"). `ExecutionContext.saveData`:

1. asks lane-aware observers to prepare and decides the save's lane (`prepareSave`, `laneFor`),
   before the write, because a lane-aware observer may refuse the lane for the row the save
   replaces;
2. writes, through `saveDataReportingChange` if any observer wants the outcome
   (`wantsSaveOutcome`);
3. dispatches `onDataSaved` synchronously on the caller's thread with the DB lock released.

`deleteData` runs `beforeDataDeleted`, the delete and `onDataDeleted` in one transaction (the
observers complete the delete: `TombstoneRegistry` stamps the tombstone there).
`drainDeleteCascade` finds its cascades with `observerRegistry.ofType<StagedDeleteCascade>()`.
An observer receives `(data, origin)` and, by opt-in interface, a lane id and prepared token
(`LaneAwareDataObserver`) or whether the save was redundant (`SaveOutcomeAwareDataObserver`).
**It does not receive the context or session that saved.** Each observer captured the context it
was constructed with.

**Lifetime.** One registry per session; `withEvaluationScope` shares it with that session's
per-request contexts (ADR 0008 decision 3), never across sessions. `destroy()` clears it.

**Already store-wide:** array writes. `addToArray` / `removeFromArray` are `Database` methods that
fire listeners on the one shared `DatabaseImpl`, which is why every session's stream registry
already sees every array change. The observer registry is the odd one out.

**Who registers, grouped** (from the hosts' `perContext` blocks, the `init*Service` functions
they call, and `registerSessionObservers` in `SyncProxyInitialization.kt`). All run once per
context today, except `SharedRealmRestorer`, installed by the first session only:

| Group | Observers | Needs |
|---|---|---|
| A. Relation maintenance | `RelationMaintainer` (installed by `ClientRegistry.mintSession` before a session is published, and re-asked, idempotently, by about thirty `init*Service` call sites), `FileSyncSettingsRelationMaintainer`, `LatestSampleMaintainer`, `WorkoutActivityRollupMaintainer` | every save, ingest included |
| B. Sync core, store-wide | `TombstoneRegistry` and `ShareReconciler` (one shared instance each, added to every session, and each registers itself on its building context in its constructor), `DeviceRecordObserver`, `MembershipRecordObserver`, `SharedRealmJoinObserver`, `AdmissionMigrationObserver`, `MemberSelfBindObserver`, `SharedRealmEndObserver` (one per session) | every save |
| B'. Sync core, per session | `SyncObserver` (one per session) | its own session's saves, and to know which session (§3) |
| C. Feature policy | `FileHistoryPolicyObserver`, `DeletedFolderSubtreeReaper`, `IngestedDeleteRecorder`, `NotificationRetention`, `ImportRunRetentionObserver`, `MomentReconciliationPass`, `PlaceRoleInferencePass`, `PlaceReconciler`, `ReminderRearmObserver`, `ContactPhotoSupersededRecorder`, the entitlement reader, `NewArrivalsObserver`; on JS, `WorkoutChanges` | every save (several filter on `origin`) |

⚠⚠ **The invariant: today each save reaches exactly one copy of each observer.** Since SC2b it
holds by construction: the proxy's registry is the only one, and it refuses a second `add` of an
instance (§13). A save through
app session X reaches X's copy; an ingest write reaches the builder's copy. Group A, B and C
observers are correct only because of it: register them store-wide while the per-context copies
stay, and every save fires N copies. So in SC1 an observer moves **off** the per-context
registration in the same commit that puts it on the proxy registry, never one without the other.

⚠ **Registration order is dispatch order.** `RelationMaintainer` is first today because
`mintSession` installs it before the hook runs; the rest follow the hook's order, and a delete's
observers complete the delete inside one transaction. SC1 pins the order the proxy registry
dispatches in (relation maintenance, then sync core, then policy) with a test, rather than
inheriting whatever order the moves land in.

⚠ **What changes for an observer that moves.** Several capture their session's context for the
writes they make, or launch on their session's scope: `PlaceReconciler`, `PlaceRoleInferencePass`,
`MomentReconciliationPass`, `ReminderRearmObserver`, `NotificationRetention`, the entitlement
reader, `NewArrivalsObserver`'s debouncer, `SharedRealmJoinObserver` and `MemberSelfBindObserver`
(both on the session's `backgroundScope`). Moved, they write through the proxy caller (SC-D7) and
launch on the proxy scope (SC-D5): their work no longer dies with the app whose save started it.
That is the intended behaviour (the track's defects were work dying with a session), but it is a
change per observer, and each move states it. The converse cost, from `docs/tech-debt.md`
"Fire-and-forget launches in proxy init": a collector that dies on the proxy scope is dead for the
rest of the process, not only for one session.

⚠ **Per-instance state.** `DeletedFolderSubtreeReaper` keeps a `drains` map pairing a
`drainAhead` with the later `onDataDeleted` of the same path. Its KDoc says it is touched only
under the database lock; `onDataSaved` mutates it outside that lock, and one app's requests
already arrive on several threads, so the lock (or a concurrent map) is **owed today**, not
created by the move. SC1 audits every moved observer for state of this kind.

---

## 3. What in `SyncObserver` is genuinely per session

Three things need to know which session a save came from, and all three get it today from which
`SyncObserver` instance the save reached:

1. **Held saves.** While the realm is locked, a save is held in its observer's `pendingSaves`; at
   the unlock edge `SessionSyncObservers.sealHeldSaves` replays each answering session's held
   saves, waits for each session's consumer on that session's scope, and hands a cancelled
   session's to the engine's observer (P3). Each session's held content is replayed on its own
   scope (`replayHeldContent`).
2. **Emit waits.** `awaitEmitIdleResult` reports `ConsumerGone` when the consumer's scope ended.
   An operation finds its own session's emitters with `observerRegistry.ofType<SyncBlockEmitter>()`
   (`SessionEmitters`); upload, share, contact photo, workout and grant code wait on them.
   `RuntimeSyncBlockEmitter` fans out to every answering session when the session is unknown.
3. **Task lanes.** `RegisterTask` opens a lane on the executing session's observer; a save stages
   into it only if the lane is open on the observer the save reaches (`requestSyncLaneId`, set by
   `ProxyGateway.call` from the task id). The lease sweep closes a lane by task id on every
   answering session. The lane journal itself is store-wide and records no session.

Other consumers of the per-session set: `StrandApply.everySessionIsIdle` asks every listed
session, cancelled ones included.

**A session ends in two steps**, and the code relies on both: its scope is cancelled (it stops
answering: waits skip it), and later its Job completes (its consumer has stopped for good, so its
lanes and queued saves can be adopted). Between the two, an uncancellable child (an upload) can
keep the Job open; `sealHeldSaves` hands over a cancelled session's saves in that window once its
consumer has finished.

Per observer but not per session: held content (`pendingContent`), the storage-refusal and plane
backoff flag, and the content counters the scheduler reads from the building observer. These
belong to the engine and become single in SC2.

---

## 4. The design

### SC-D1. Two objects, by composition, and a stable session handle

```kotlin
class ProxyContext(              // one per proxy graph; built and owned by ClientRegistry
    val context: TContext, val database: Database, val traitResolver: TraitResolver,
    val implementationFactory: OperationImplementationFactory,
    val pureOperationRunner: PureOperationRunner, val materializer: CallstackMaterializer,
    val scope: CoroutineScope,                    // SC-D5
    val errorEventRecorder: ErrorEventRecorder?,  // one process-wide sink (today set per context)
) {
    val observerRegistry = ObserverRegistry()     // SC-D2
    val relationRegistry: RelationRegistry        // per schema generation, see below
    val storedContentReferences: StoredContentReferences
    val caller: SessionContext                    // the proxy caller, SC-D7
    fun saveData(data: Data, origin: WriteOrigin, lane: String?, source: Session?)
    fun deleteData(dataId: DataId, origin: WriteOrigin, source: Session?)
}

class Session(val clientId: String)              // one per app session; shared, like streamRegistry,
                                                 // by every per-request context of that session

class SessionContext(            // today's ExecutionContext, renamed in SC4
    val proxy: ProxyContext, val session: Session?,   // null for the proxy caller
    val clientConnection: ClientConnection, val sessionScope: CoroutineScope,
    val streamRegistry: StreamRegistry, val sessionAnnouncement: SessionAnnouncement, …request fields…
) {
    val database get() = proxy.database          // forwarding: see below
    val context get() = proxy.context
    fun saveData(data: Data, origin: WriteOrigin = USER, syncLaneId: String? = null) =
        proxy.saveData(data, origin, syncLaneId ?: requestSyncLaneId, source = session)
}
```

⚠⚠ **The key is the `Session`, never the `SessionContext`.** An operation runs on a per-request
context from `withEvaluationScope`, a new object per request. Keying anything per session by that
object would make one queue per request. `Session` is created with the session and passed on by
`withEvaluationScope`, like the stream registry is today.

⚠ **`relationRegistry` is per schema generation, not per graph.** It is rebuilt per context, and
per request, today. Cached once per graph it would miss schemas registered later
(`SchemaRegistry.registerConfig` bumps a generation; the JS runtime's `augment` registers a
plugin's schemas late). Keyed on the generation, as `ContentDeclarationsCache` does.

⚠ **The session keeps forwarding accessors** for everything that moves (`database`, `context`,
`schemaProvider`, `relationRegistry`, `getDataId`, `saveData`, `deleteData`, `drainDeleteCascade`).
Production code uses `.context` about 880 times and `.database` about 450 times through a
context, in about 510 files; 239 operation implementations take one. Only about a dozen sites
touch the connection, streams, announce state or `clientId`, so most implementations could take a
`ProxyContext`, but that is churn with no behaviour behind it: done opportunistically, not as a
phase.

Composition, not a superclass: a session *uses* the proxy; making `SessionContext` a
`ProxyContext` would let a session be passed where proxy-lifetime work is meant, which is the
confusion this doc exists to end.

### SC-D2. The observer registry on the proxy

`ProxyContext.observerRegistry` is the only registry at the end. `SessionContext.saveData`
forwards to the proxy, so a save through any session, and an ingest write, reaches each observer
once. ADR 0008 decision 3 ("`withEvaluationScope` shares collaborator instances") becomes trivially
true for the registry.

**During SC1 both registries exist**, and every registry operation of a save spans both, not only
the dispatch:

- `prepareSave` / `laneFor` run over both, and the lane is decided **once** for the save
  (`TombstoneRegistry` and `ContactPhotoSupersededRecorder` are lane-aware and move in SC1 while
  `SyncObserver` stays on the session until SC2);
- `wantsSaveOutcome` is asked of both;
- dispatch fires the proxy's observers, then the session's, in §2's pinned order;
- `drainDeleteCascade` / `drainDeleteCascadeSlice` look up `StagedDeleteCascade`s on both (else
  moving `DeletedFolderSubtreeReaper` turns a big folder delete back into one transaction, the iOS
  replica fence the drain exists to avoid);
- the idempotence and lookup sites switch to the proxy registry with their observer:
  `installRelationMaintainer`, the `PlaceReconciler` / `MomentReconciliationPass` /
  `PlaceRoleInferencePass` install guards, `SharedRealmGrantManager`'s emitter lookup, the JS
  `HealthPlugin`'s, and the self-registration in `TombstoneRegistry`'s and `ShareReconciler`'s
  constructors.

An observer is registered on exactly one registry at any time (§2's invariant). The session
registry is deleted when it is empty, at the end of SC2.

**Ended in SC2b (§13).** The session registry is gone, and these interim rules with it.

### SC-D3. A save says which session made it, through the whole contract

`LaneAwareDataObserver`'s `prepareSave`, `admitsToLane` and `onDataSaved` gain the `Session?`
(`null` for a write no app made: ingest, and the proxy's own work through the proxy caller). It is
added to the lane-aware contract rather than as a parallel interface because `ObserverRegistry`
dispatches each observer through one branch by subtype, and `SyncObserver` needs the session, the
lane and the prepared token together. Plain and save-outcome-aware observers keep their
signatures; only `SyncObserver` reads the session today. `SharedRealmEndObserver`, which passes
"its" session into `onPersonalRowDeleted`, writes through the proxy caller instead.

**Ingest saves through the proxy caller**, so its source is `null`, as is any other write the
engine makes. That replaces "saves through the context that built the engine".

### SC-D4. One `SyncObserver`, a per-session part inside it

The engine owns one `SyncObserver`, registered once on the proxy. Inside it, one per-session part
per live `Session` (its name settled in SC2) holds what §3 lists: an emit queue, a consumer
launched **on that session's scope**, held saves, open task lanes. A save with `source == null`
goes to the engine's own part, on the proxy scope. The per-observer state that is not per session
(held content, the refusal and backoff flag, the content counters) is the engine part's.

The part keeps §3's two-step end: it stops answering waits when the session's scope is
cancelled, and its leftovers (staged lanes, held saves, queued and undelivered saves) are handed
to the engine's part when the session's Job completes and its consumer has finished, with the
cancelled-but-incomplete window handled as `sealHeldSaves` handles it today. P3's
`adoptLeftoversOf` / `handOverSavesTo` logic is kept, now internal.

What SC2 rewrites or deletes, so nobody finds one late: `SessionSyncObservers` (deleted);
`registerSessionObservers`' per-session path (deleted); `RuntimeSyncBlockEmitter`'s fan-out
(becomes a call to the observer); `SessionEmitters` (looks a session's part up by `Session`);
`sealHeldSaves`' loop and the per-session `replayHeldContent` launches (inside the observer);
the lease sweep's close-by-task-id (needs the task's `Session`, from the `TaskRegistry`, since
lanes are keyed by session and lane id); `StrandApply.everySessionIsIdle` (asks the observer).

Kept on purpose: a consumer per session. One consumer for all sessions would be simpler, but a
slow session's saves would delay every other's, and a dead session would no longer be
distinguishable from a busy one.

### SC-D5. A proxy scope, quiesced last

`ProxyContext.scope` is a child of the registry's `serviceScope`, the parent every session scope
has today (on Control's hosts that is itself a child of the graph's root job, `ProxyGraphJob`).
Where no `serviceScope` is passed (sessions then get an orphan `SupervisorJob`), the registry owns
a fallback for the proxy scope and cancels it in `shutdown`, as it does `fallbackDetachScope`. Like
the system session's scope today, it is quiesced last in `shutdown` / `shutdownAndJoin`, after
every session. The engine's loops, the schedule drain loop and the moved observers' launches run
on it. `BackgroundScopeProvider`, which every context overrides to its session scope, stays
session-scoped: it serves operations, which run for an app.

### SC-D6. Process work on the proxy, by an attempt that can be thrown away

The host hook becomes two:

```kotlin
proxyInitialization: ProxyContext.() -> Unit     // today's perProcess, plus SC1's store-wide installs
sessionInitialization: SessionContext.() -> Unit // what is left per session (SC1 says what)
```

Today's `perContext` block is not empty: it is most of the hook (every `init*Service`, the error
recorder, the sync gates). SC1 empties it observer by observer; `perClient` is the one that is
empty on every host already.

⚠⚠ **The attempt is a unit.** On iOS Control the shared store can refuse the system session's
initialisation, for good (a fence) or for now (a retryable refusal), and the retry works today
because a failed attempt is a whole session: its scope is cancelled, its registry cleared, and the
next attempt mints a new one (the track's §14.4: "per-context state is gone with the context").
One long-lived `ProxyContext` initialised in place would have none of that: a failed attempt's
launches could not be cancelled, and a re-run would register every non-idempotent observer twice.
So:

- each attempt builds a **fresh `ProxyContext`** (registry, scope as a child of the proxy's
  parent, proxy caller) and runs `proxyInitialization` on it; on failure it is cancelled and
  dropped, exactly as the failed system session is today. This is safe because no session is
  served until an attempt succeeds, which is today's rule too;
- `RelationMaintainer` is installed at the `ProxyContext`'s install point (from SC1), before any
  session is published, as `mintSession` guarantees today (`ContactsLocalRuntimeTest` guards it);
- the engine a failed attempt built and published is dead with that attempt's scope, and the
  next attempt replaces it: `SyncEngineHolder`'s replace-a-dead-engine path stays, for an engine
  the proxy built, as P4 kept it for the system session;
- the wait step that never blocks the main thread on the mint, and the check that a waiter from a
  refused attempt does not start another (§14.4, §14.9 of the track), move with the lock, with
  their tests rewritten against the new shape and not simplified on the way.

⚠⚠ **After a fence.** Today the registry then mints client contexts with the flag off, and each
runs the whole hook (and fails at its first write, since the store refuses writes for good).
After SC3, a session runs only `sessionInitialization`; nothing installs the process's work again,
and the graph serves reads until its host rebuilds it. That is coherent only while a fence is for
good, which the store guarantees. P4 had already made the fence invariant load-bearing for the
case where a client-built engine dies (the track's §16.1); after SC3 it is load-bearing for the
whole graph, and the doc of the store's contract should say so.

Deleted in SC3: `mintSystemSession` and `MINT_SYSTEM_SESSION`, `systemContext()`,
`ownsProcessWork` / `hostMintsSystemSession`, `SessionInitParts`, `checkMayBuild`'s owner rule.

⚠ **Not deleted: Android's service teardown sparing Control's own in-process session** (the
track's §13.3). The constraint gate and the background-sync registration read preferences through
that session; they move to the proxy but still read through the in-process client. Re-check in
SC3 whether they can read the preference store directly instead.

**The `init*Service` functions are split, not only moved.** Each mixes observer registration with
other work: `initFileService` seeds `/`, builds the orphaned-file sweeper and registers four
observers; the sync gates (`ConstraintSyncGate`, `StorageSyncGate`), `RealmRegistrar` and the
relay factory are built per context and become each session's `SyncObserver` inputs;
`installNewArrivalsIndexing`'s scheduler and `initEntitlementStorageReading` run on the session
scope. SC1 splits each into its proxy part and its session part. The JS runtime has its own path
(`JsRuntimePlugin.initialize`, and `augment` running a late plugin against the existing context);
SC3 splits that too.

**What holds a context, bound once from `proxyInitialization`** to the proxy caller:
`SharedRealmEntitlements`, `RootFolderSeed`, `ManualIndexContextHolder`,
`ScheduledOpDispatcherHolder` (its dispatch closure), `CalendarReminderActionHolder` (its handler);
`SyncProcessorHolder`'s processor captures the context that built it. Process consumers that are
not holders capture one too: `BackgroundSyncScheduler`, `InviteResponsePickup`, `MailSyncTick`.
The holders that hold no context (`SyncSchedulerHolder`, `RealmRegistryHolder`, the emitter
holders, the progress and health holders) are bound from the same place.

**The poll cadence** is fed `ClientRegistry.clientStreamCount` on every host. iOS passes it only
when the host mints a system session today; with the engine on the proxy, a route-1 app would
otherwise read the proxy caller's stream count, which is always zero.

**Hosts without a system session** build one `ProxyContext` per graph like every other host, and
their process work runs there instead of on their one session. Nothing measurable changes for
them (each mints one session per graph today); what changes is that the code no longer depends on
that count.

### SC-D7. Operations for no app run on the proxy caller

Operations execute on a session context: 239 implementations take one, and the dispatch path
(`LocalTaskExecutor`, `execute`, `executeAsync`, `dispatchScheduledOp`) is built around a
session's scope. The proxy's own operations (the schedule drain loop's `HeadlessSafe` ops, an
OS-woken `TenshuOperationWorker`, ingest's writes) need one too.

The proxy caller is **today's system session minus its initialisation hook**: `clientId` the
proxy's identity (`SYSTEM_CLIENT_ID`), a connection that connects nothing, `sessionScope` = the
proxy scope, not listed among clients and not counted, no observers of its own. In the dispatch
path it behaves as the system session does: `execute`'s dead-session guard and a
`BackgroundOperation`'s launch read its scope, which ends with the graph; `dispatchScheduledOp`
defers only when the graph ends. It reads the process-wide `errorEventRecorder` from the proxy
(today each context is assigned one in the hook), so a failing scheduled op is still recorded.

This is the `Proxy` principal of `core-semantic-permissions.md` SP-D7, which the `RequestGuard`
does not check. When SP-D7 is built, the proxy caller is one place `Principal.Proxy` is set; SP-D7
also gives iOS route-1 sessions that principal, which this doc does not change.

**A choice, stated:** the Hub calls `OfflineKeeper` through its own `app.tenshu.hub` session
today, not the system session. Moving it to the proxy caller changes the identity it runs as;
SC3 decides per call site, and keeps the Hub's identity where it is meaningful.

Rejected: executing operations on the `ProxyContext` directly. It would need a second dispatch
path or a signature change in every implementation, to remove a context that owns nothing.

### SC-D8. The rename, last

`ExecutionContext` → `SessionContext` in one commit, mechanical, after SC3, so the review of every
earlier phase reads the code by its current name. `BackgroundOperation` keeps its name and id
(the track's §12.3: it is detached from the request, not from the app, and its id is in every
schema).

---

## 5. Phases

| Phase | Ships | Exit criterion |
|---|---|---|
| SC0 | `ProxyContext` (shared members, scope with its fallback, `relationRegistry` per schema generation, `storedContentReferences`, the process-wide error recorder), `Session`, the proxy caller, and a once-per-graph install point that runs before the first session is published, bound by no host. `ExecutionContext` holds `proxy` and `session` and forwards. No observer moves, `RelationMaintainer` included: a save still dispatches only its own session's registry (§2), so one copy installed on the proxy would see no session's saves, and it stays installed per `mintSession` until SC1. The system session stays and keeps running its hook. | Gate green, iOS lane, no behaviour test changes; `ContactsLocalRuntimeTest` green. |
| SC1a | The proxy registry beside the session one, with SC-D2's interim rules and §2's pinned order; `RelationMaintainer` moves to the install point, off `mintSession`, in the commit that makes the proxy registry dispatch; then the rest of group A, `TombstoneRegistry` and `ShareReconciler`, one per commit, each off its per-context registration in the same commit, each stating what changes for it (§2). The per-session `TombstoneRegistry` / `ShareReconciler` adds deleted. SC-Q1 settled. | Per moved observer: a save through two different app sessions and an ingest write each reach the one copy exactly once (red before the move for the ingest or the second session, or for the double fire if the old registration is left); the lane decided once across both registries; a large folder delete still drains in slices across both; the dispatch-order test; a relation registered after install is maintained. |
| SC1b | The rest of group B and all of group C, one per commit as in SC1a; each `init*Service` split into its proxy and session parts. The `drains` lock (§2), with `DeletedFolderSubtreeReaper`'s move. As built (§11): four observers that write rows a `SyncObserver` must see stay per session for SC2. | As SC1a, per moved observer. |
| SC2a | The session through the lane-aware contract; one `SyncObserver` on the proxy with per-session parts; everything SC-D4 lists rewritten or deleted. SC-Q2, SC-Q3, SC-Q4 settled. As built: §12. | Rewritten to the new shape and green in meaning: `EndedSessionLeftoversTest`, `UnlockReplayOrderTest`, `SessionEmittersTest`, `LaterSessionRuntimeDutiesTest`, `TombstoneForALaterSessionsRowTest`; a save through two requests of one session lands in one part (ordering); `SyncObserverSessionPartsTest`. |
| SC2b | The four group C observers §11 left per session move to the proxy; group B's and `ShareReconciler`'s writes switch to the proxy caller; the session registry deleted. As built (§13): the other-proxy fallback became a `check`; SC2a's open lane-reset question was a gap, fixed in SC2a's review. | Per moved observer as SC1a; the proxy caller's writes of each are emitted (sealed by the engine's part); Android smoke gate. |
| SC3a | The install point as the attempt of SC-D6, in `ClientRegistry` only, bound by no host: a failed attempt's `ProxyContext` cancelled, destroyed and replaced; a fence serves sessions without the proxy's work; a refusal that may lift is retried by the next caller, a waiter from the refused attempt starts nothing; anything else final; waiters use the host's wait step. As built: §14. | The P2c rules ported to the install point and red without their guards (§14); the registry suites green; no host behaviour changes. |
| SC3b | As built: §15. `proxyInitialization` / `sessionInitialization` bound by every host on SC3a's attempt, holders and process consumers bound to the proxy caller, `clientStreamCount` on every host, the JS init path split; the system session, `SessionInitParts` and `ownsProcessWork` deleted. | Rewritten for the proxy attempt and green: the P2c cases of `ControlSystemSessionTest`, `ClientRegistryConcurrencyTest` and `ClientRegistryTest` (a refusal for now is retried on a fresh attempt; a fence leaves a graph that serves reads and installs nothing; no thread blocks on the attempt; a stale waiter starts nothing). Deleted or rewritten with their subject: `SessionInitPartsWiringTest`, `AndroidSystemSessionWiringTest`, `SystemSessionRuntimeOwnerTest`, `ClientRegistryTest`'s `afterAFence…` case. iOS simulator suites; Android smoke gate and the two Android device checks of the track's §6. |
| SC4 | The rename. As built: §16. | Gate green; `scripts/check-agents-md-size.py` if a row names the type. |

**Why this order.** SC0 front-loads everything later phases would otherwise need from SC3 (the
install point, the proxy caller, the scope), so SC1 has somewhere to put an observer and someone
to write as. SC1 delivers the payoff for most observers with no change to the save path's
arguments, and it is reversible one observer at a time. SC2 is the one phase that changes how sync
seals, so it lands on a registry that is otherwise already store-wide. SC3 deletes the system
session only once nothing reads it.

---

## 6. Where this meets other work

- **Permissions** (`core-semantic-permissions.md`, SP-D7, decided, not built): its `Principal`
  rides on the session context, which is where this doc leaves identity. The proxy caller is a
  `Proxy` principal. Neither doc blocks the other.
- **Threat model.** Identity attestation at the transport is unchanged, the proxy caller's
  identity exists today as `SYSTEM_CLIENT_ID`, and `docs/sync/threat-model.md` names no system
  session.
- **Async observer dispatch** (`core-observer-async-dispatch.md`, not started): dispatch stays
  synchronous on the saving thread here. That doc's options assume a per-session `sessionScope`
  and per-session sizing, which become stale after SC1; one registry makes its per-observer
  policies easier to apply, since each observer exists once.
- **Stranded-row recovery** (`sync-stranded-row-recovery.md` §1.2): the pass assumes an ingested
  save runs on the system session and asks the sessions whether a write is under way. After SC2
  and SC3 it asks the one `SyncObserver`, and ingest runs on the proxy caller.
- **`docs/tech-debt.md` "A session whose initialisation threw stays published"** constrains the
  system session's throw handling today; SC-D6's attempt-as-a-unit is that rule for the proxy.
- **ADR 0008** extracted the registry from `ExecutionContext` and kept it per session on
  purpose; this doc changes its owner, not its shape.
- **The runtime-owner track** (`sync-runtime-process-owner.md`): its §12 is this doc's origin; its
  "not verified" items (the real-iPhone check of §14.9 above all) stay owed. SC3 moves the code
  §14.9 is about, so that check is best done after SC3 rather than twice.

---

## 7. Open questions

1. **SC-Q1. Where a moved observer writes.** Settled in SC1a (§10): through the proxy caller, one
   identity for all work no app asked for. Until SC2, an observer whose writes the sync engine
   must seal (`ShareReconciler`) keeps writing through the context that built the engine, because
   the engine's `SyncObserver` is on that context's own registry and not on the proxy caller's.
   That exception ended in SC2b (§13): group B and `ShareReconciler` write through the proxy caller.
2. **SC-Q2. Naming the per-session part of `SyncObserver`** (SC-D4). Settled in SC2a (§12):
   `SyncObserver.SessionEmitter`, an inner class; the engine's own is `enginePart`.
3. **SC-Q3. A session that saves after its scope ended.** Today such a save reaches a session
   registry that `destroy()` cleared, so it fires nothing. Store-wide, it fires the proxy's
   observers with a `Session` whose part has stopped answering. Settled in SC2a (§12): the
   observer routes it to the engine's part, as session-end leftovers are, and the engine's part
   seals it.
4. **SC-Q4. Ordering across sessions.** Each session's blocks stay in its save order; there is no
   order between sessions today either (separate consumers). Settled in SC2a (§12): unchanged.
   One part per session, one consumer per part, no order between parts.

---

## 8. Not addressed

- **Several processes over one store** (iOS route-1: each first-party app is its own process over
  the shared replica). Observers in one process never see another process's saves; a store-wide
  registry is store-wide per process. Unchanged by this doc.
- **Narrowing operation signatures** to `ProxyContext` (SC-D1): opportunistic, not a phase.
- **`TContext.components`**: `BackgroundScopeProvider` stays session-scoped (SC-D5); the rest of
  ADR 0008's "TContext A vs B" audit is untouched.

---

## 9. As built (SC0)

SC0 is a refactor: no observer moved, no host binds anything new, the system session is
untouched, and no stored or wire shape changed. One read changed behaviour, on purpose: see
decision 6. All of it is in `:core-common`,
`org.tenshu.core.common.proxy`.

**What was built.**

- `ProxyContext`: the six members that are single per graph (`context`, `database`,
  `traitResolver`, `implementationFactory`, `pureOperationRunner`, `materializer`), a `scope`, the
  process-wide `errorEventRecorder`, `schemaProvider`, `relationRegistry`, `storedContentReferences`
  and the proxy caller (`caller`). `ClientRegistry.proxy` builds one per registry, at construction.
- `Session`: a handle holding the `clientId`, compared by identity.
- `ExecutionContext` takes `proxy` and `session` and forwards `context`, `database`,
  `traitResolver`, `implementationFactory`, `pureOperationRunner`, `materializer`, `schemaProvider`,
  `relationRegistry` and `storedContentReferences` to the proxy. `withEvaluationScope` passes both
  on, so every per-request context of a session shares its proxy and its `Session`.
- `ClientRegistry`'s `proxyInitialization: ProxyContext.() -> Unit`, the install point. It runs
  first thing in `mintSession`, once per registry, so it has returned before any session is built,
  the system session included. No host passes it.
- `ProxyContextTest` pins all of the above (21 cases).

**Decisions it took.**

1. **No observer registry on the `ProxyContext` yet.** SC1 needs one, but a registry that accepts
   observers and fires none is a trap: an observer registered on it in the meantime would look
   installed and never run. SC1 adds it in the commit that makes a save dispatch to it.
2. **Constructor shape.** The primary constructor takes `proxy` and `session`; a secondary one keeps
   every old parameter, for the eight test sites that build a context directly (and no production
   site: `ClientRegistry` and `withEvaluationScope` are the only ones, and both use the primary).
   Such a context gets a private `ProxyContext` whose scope is its own `sessionScope`, the only
   lifetime it has, and a `Session` only when it is given a `clientId`. A context's `Session` must
   belong to its `clientId` (`require`).
3. **Who has a `Session`.** Every session a registry mints, the system session included: it is a
   session until SC3. The proxy caller has none.
4. **The proxy caller shares `SYSTEM_CLIENT_ID` with the system session.** Every reader of that id
   today runs inside an initialisation hook (`SessionInitParts.isSystemSession`, and
   `ownsProcessWork` through `SyncEngineHolder.checkMayBuild`), and no hook ever runs on the proxy
   caller, so none can confuse the two. The two are told apart by `session` (`null` for the caller),
   which the caller's KDoc and `theProxyCaller_isNoAppsSession_andNotTheSystemSession` pin.
5. **The proxy scope.** A child of `serviceScope` when there is one, else an orphan the registry
   owns; one mechanism either way, since `shutdown` cancels it and `shutdownAndJoin` cancels and
   joins it, after the system session. `quiesceSessionsAndJoin` and `unregisterClient` never touch
   it. The proxy caller is disposed with it.
6. **`relationRegistry` is cached per schema provider and generation**, racy and harmless like
   `ContentDeclarationsCache` (`SchemaRegistry.generation` is a plain field, so a stale read on
   another thread only delays a rebuild). `storedContentReferences` is one per proxy, because it
   reads through a `ContentDeclarationsCache` already.
   ⚠ **Not strictly behaviour-preserving.** A long-lived session context's `relationRegistry` was a
   `by lazy` that froze at its first read; session-level readers (`SyncProcessor`,
   `FileServiceProxyInitialization`, `relationReference` called on a session context) now follow the
   schema generation, as per-request contexts already did. `RelationMaintainer` still holds the
   snapshot it was built with, so for a module registered after install the readers and the
   maintainer can disagree (below). Benign today: it changes only what a late module's relations
   read as, and those were already read through per-request contexts.
7. **The install point refuses a re-entry** (minting a session from inside it throws), and a throw
   is not remembered: the lookup that ran it fails having published nothing, and the next lookup
   runs it again. ⚠ On a host with a system session that needs `systemContext()` to run it first,
   before it takes the system mint's lock and outside its catch: reached only through `mintSession`
   there, its throw was caught as the system session's own failure and latched for good, so no
   later lookup ran it again. `mintSession` still calls it (a no-op once it has run), so it precedes
   every session either way, and its own lock keeps two threads from running it at once. A store
   refusal from it is the install point's too: neither a fence nor a refusal that may lift is read
   as the system session's (a fence there would have dropped the system session for good, and the
   engine could then have landed on a client's session). It is not `systemMintWait`-aware.
   ⚠⚠ **A failed run is not yet a unit**, which is owed before any host binds a hook (SC-D6). The
   proxy scope is the registry's, not the run's, so what a failed run launched survives and the
   next run installs on top; and there is no stale-waiter rule like the system mint's
   `lastRefusedAttempt`, so a thread that waited while the hook threw runs it again at once, and
   leftovers that re-enter the registry would drive run after run. The KDoc forbids launching on
   `proxy.scope` from the hook until then.
8. **The proxy caller** is built lazily, once per proxy: `clientId` `SYSTEM_CLIENT_ID`, a
   `SystemClientConnection`, `sessionScope` the proxy scope, no `Session`, no initialisation hook,
   not in the registry's client map and not counted in `clientStreamCount`, and the proxy's
   `errorEventRecorder`. ⚠ That recorder is `null` on every production host until SC3 binds one:
   `ProxyModule`, `JsRuntime` and `InProcessProxy` pass none to `ClientRegistry`, and each host
   assigns its recorder per context inside the session hook. So SC-D7's "a failing scheduled op is
   still recorded" holds only once a host passes one. Its dead-session guard reads the proxy scope, so an operation on it fails
   loudly once the graph has ended and not when an app's session does.

**What SC1 finds in place.** `ClientRegistry.proxy`; the install point to register store-wide
observers on (`proxyInitialization`, which hosts would start passing); the proxy caller to write
as (SC-Q1); the proxy scope to launch on; `Session` to key per-session state on.

**What SC1 must still decide or do.**

- Add `ProxyContext.observerRegistry` and SC-D2's interim dispatch, then move `RelationMaintainer`
  to the install point in the same commit.
- ⚠ `RelationMaintainer` keeps the `RelationRegistry` it was built with, so a relation registered
  after it was installed (the JS runtime's late plugins) is never maintained by it. That is true
  today per session and is not changed here; a single store-wide copy should read
  `proxy.relationRegistry` per save instead, or it carries the gap for the whole graph.
- ⚠ Saves through the proxy caller fire no observers in SC0: it has its own, empty session
  registry. Nothing saves through it yet; the first thing that does must come with SC1's registry.
- Before any host binds `proxyInitialization`: the failed-run hazard of decision 7 (leftovers on
  the proxy scope, no stale-waiter rule), unless the hook neither launches nor can fail.
- SC3: the install point becomes the attempt-as-a-unit of SC-D6 (a fresh `ProxyContext` per
  attempt), and needs `systemMintWait`'s non-blocking wait before any host binds a hook that can
  park on the iOS store's gate.

**Not verified.** Nothing on a device: no host binds the install point or uses the proxy caller, so
the Android smoke gate and the iOS apps exercise only the forwarding. The install point's
once-per-registry guarantee under two threads minting at once is argued from its lock, not tested.

---

## 10. As built (SC1a)

SC1 is split in two reviewable slices (§5): SC1a, here, builds the proxy registry, its interim
rules and the pinned order, and moves group A, `TombstoneRegistry` and `ShareReconciler`; SC1b
moves the rest of group B and group C and splits the `init*Service` functions. No stored or wire
shape changed.

**The proxy registry and SC-D2's interim rules.**

- `ProxyContext.observerRegistry` is the store-wide registry. `ExecutionContext.saveData`,
  `deleteData`, `drainDeleteCascade` and `drainDeleteCascadeSlice` all span two registries, the
  proxy's first and then the saving session's own, in that order for every step.
- The lane is decided **once** for a save, by `ObserverRegistry.prepareSave(registries, …)`: it is
  refused when any lane-aware observer on either side refuses it, and both registries then
  dispatch that one lane, each lane-aware observer receiving its own prepared token.
- `wantsSaveOutcome` is asked of both: the store comparison runs when either side wants it.
- A delete's `beforeDataDeleted`, the row removal and `onDataDeleted` over both registries stay
  inside the one transaction.
- `StagedDeleteCascade`s are found on both registries, proxy first; one slice spends one budget
  across both.
- A save through the proxy caller now reaches the proxy registry (SC0's open question 2). Its own
  session registry stays empty.
- A context built outside a registry has a private proxy, and its `destroy()` clears that proxy's
  registry, as it cleared its own registry before.

**§2's pinned order.** `ObserverPhase` (`RELATION_MAINTENANCE`, `SYNC_CORE`, `POLICY`) orders the
proxy registry: an observer is added after every observer of its phase or an earlier one, so
registration order matters only within a phase. A session's registry registers everything as
`POLICY`, so its order is unchanged. `ProxyObserverRegistryTest` pins the order for saves and
deletes, registering in the worst order on purpose.

**What moved, one commit each, off its per-context registration in the same commit.**

| Observer | Phase | Installed by | Context it reads/writes through | Lifetime |
|---|---|---|---|---|
| `RelationMaintainer` | relation maintenance | `ClientRegistry`'s install point, before the host's `proxyInitialization`, so before any session is built; every `installRelationMaintainer()` call site (the `init*Service` functions, the JS plugins) finds that copy | the proxy caller; writes the store directly | the graph |
| `FileSyncSettingsRelationMaintainer` | relation maintenance | `initFileService`, idempotently (`ObserverRegistry.addIfAbsent`) | the proxy caller; writes the store directly | the graph |
| `LatestSampleMaintainer`, `WorkoutActivityRollupMaintainer` | relation maintenance | `initHealthService`, idempotently | the proxy caller; write the store directly | the graph |
| `TombstoneRegistry` | sync core | itself, in its constructor, on its context's proxy | the context that built the engine; no context write | the engine's scope |
| `ShareReconciler` | sync core | itself, in its constructor, on its context's proxy | the context that built the engine (SC-Q1) | the engine's scope |

`registerSessionObservers` no longer adds `TombstoneRegistry` or `ShareReconciler` to each later
session. One fallback stays: a session whose proxy is not the one the engine registered on (one
`SyncEngineHolder` shared by two proxies; no host does that today) gets both on its own registry,
which its saves reach once since its proxy has no copy. Without it that session's rows would go
unindexed and a peer's tombstone for them would delete nothing.

**Decisions it took.**

1. **`RelationMaintainer` reads `proxy.relationRegistry` per save** (SC0's open question 1). It
   takes a `() -> RelationRegistry` and memoises its per-type lookups only for the registry
   instance it last saw, so a late module's generation bump rebuilds them. The fixed-registry
   constructor stays, for tests that hand-build a registry.
2. **A store-wide observer that belongs to the engine leaves with it.**
   `ProxyContext.addStoreWideObserver(observer, phase, lifetime)` removes the observer as soon as
   the lifetime's Job is **cancelled**, not when it completes: the rebuild gate treats an engine as
   dead once its scope is cancelled (`SyncEngine.isAlive` is `scope.isActive`), while the Job
   completes only after its children unwind, and the synchronous teardown paths cancel without
   joining. Removing on completion left a window in which a rebuilt engine's `TombstoneRegistry`
   sat beside the dead one's and every save reached both. A lifetime with no Job is refused, since
   it could never be removed. On a session registry a dead engine's observers went with the
   session's `destroy()`; on the proxy nothing else removes them. Group A observers are the
   graph's, so they have no lifetime.
3. **Idempotent installs are atomic.** `ObserverRegistry.addIfAbsent` checks and adds in one CAS,
   so two sessions initialising at once install one copy. Its factory must have no side effects.
4. **The init functions keep their non-observer work per session.** `initHealthService` still runs
   both backfills from every session's hook, as before; `initFileService` still seeds the root and
   builds its sweeper. Splitting them is SC1b's.
5. **A store-wide observer registers last.** `TombstoneRegistry` registers itself in an `init` at
   the end of the class: once on the proxy, any session's save on any thread can reach it, and a
   field not yet initialised would throw out of dispatch after the row was written, so that
   session's `SyncObserver` would never emit it (`TombstoneRegistryConstructionTest`).
   `ShareReconciler` registers after its fields too.
6. **The observation window follows the engine, not the sessions.** Before, `TombstoneRegistry`
   observed a session for as long as that session held it; now it observes every save for as long
   as the engine's scope runs. On a host with a system session the two are the graph's lifetime
   either way. On one without (iOS route-1, the JS runtime, `InProcessProxy`), or after a fence,
   the engine is built on an app session A, and once A ends a later session B's saves carry no
   `LocalWriteMetadata` (the ghost-file guard) until a new engine is built. Accepted as low risk:
   B's emits are dead in that window too, since the engine's consumer ended with A. SC3 moves the
   engine to the proxy scope and closes it.

**SC-Q1, settled.** A moved observer writes through the **proxy caller**, as §7 recommended, with
one exception that lasts until SC2: an observer whose writes must be sealed by the sync engine
keeps writing through the context that built the engine. The engine's `SyncObserver` is still on
that context's own registry, and the proxy caller's registry is empty, so a `SharedFile` row
`ShareReconciler` saved through the proxy caller would never be emitted to the relay. The four
group A observers write the store directly (`Database.saveData`, `addToArray`) and never through
a context, so they read through the proxy caller with no such constraint. `TombstoneRegistry`
writes nothing through a context. SC2, which puts the one `SyncObserver` on the proxy, moves
`ShareReconciler`'s writes to the proxy caller.

**Per-instance state audited** (§2's last warning), for each moved observer: `RelationMaintainer`'s
memo is a CAS map; `TombstoneRegistry`'s maps are touched under the database lock; the
`ShareReconciler`'s state is under its `stateLock` and `passLock`; the health and file-sync
maintainers keep no mutable state between saves. None needed a change for the move.
`DeletedFolderSubtreeReaper` was not touched, so the `drains` lock §2 says is owed today is left
for SC1b, which moves that observer.

**Tests that encoded the per-session shape, rewritten rather than deleted.**

- `TombstoneForALaterSessionsRowTest`: both cases kept; adds a row saved through the proxy caller
  and the one-copy pin.
- `TombstoneIndexBackfillTest` and `StrandApplyTest`: "a session the registry does not observe"
  models an older build's store; the fixture now takes the one copy off the proxy and puts it on
  every other session's own registry, so each save still reaches it at most once.
- `LaterSessionRuntimeDutiesTest.theShareReconcilerObservesALaterSession`: pins one copy on the
  proxy and none on any session.
- `ClientRegistryTest.aMintedSessionCanMaintainRelationsBeforeItsInitialisationHookRuns`: asks
  the proxy's registry, and that the session holds no copy of its own.
- The JS `NoBackgroundWorkInATabTest` and `PhotoPluginTest` list the proxy's registry with the
  session's.

**How "exactly once" is tested.** Two halves: `ProxyObserverRegistryTest` shows a proxy observer
fires once per save through either of two sessions, a per-request context, the proxy caller and
an ingest write; and each moved observer's test shows it is one copy on the proxy and on no
session's registry (`storeWideCopiesOf` in `:core-test-utils`), plus a behavioural case for the
proxy caller or ingest where its effect is visible (relation membership, the file-sync fold, the
workout count, a tombstone that deletes).

**What SC1b finds in place.** The registry, its rules and phases; `addIfAbsent` and
`addStoreWideObserver` to install with; `storeWideCopiesOf` to pin a move with.

**Not verified.** Nothing on a device: the Android smoke gate is run once for the stack by the
maintainer. No test runs two threads installing one observer at once; `addIfAbsent`'s atomicity is
argued from its CAS.

---

## 11. As built (SC1b)

SC1b moves group B and most of group C to the proxy registry, one observer (or one coupled group)
per commit, each off its per-context registration in the same commit. No stored or wire shape
changed.

**Group B: the sync core, once per engine.** Each is built on the context that builds the engine,
writes through it, and is registered with `addStoreWideObserver(…, SYNC_CORE, lifetime)`, the
lifetime being the engine's scope, as SC1a did for `ShareReconciler`. `registerSessionObservers`
installs them through `installStoreWideSyncObservers` on the build path only (the call without an
`engineHolder`); a later session that reuses the engine adds none. A session on another proxy than
the engine's reaches no store-wide copy, so it gets its own, built on it and launching on its scope,
as §10's fallback does for the tombstone registry; no host shares an engine across proxies today.
With no engine holder (tests, legacy wirings) every `initSyncService` builds an engine; the build
path then removes any group B copies already on the proxy before installing its own, so a save
reaches one copy and it is the newest engine's (`SharedRealmRestoreTest` restarts that way, the
first engine still live). ⚠ `TombstoneRegistry` registers itself in its constructor and has no such
rule: `TombstoneRegistryTest` and fifteen other classes build a second one on one proxy on purpose
(a simulated restart), so a refusal there needs those tests reworked first. Production always
passes a holder, and the JS runtime builds once.

| Observer | Writes through | Launches on | What changed |
|---|---|---|---|
| `DeviceRecordObserver` | the engine-building context (`SYNC_INGEST` deletes, never emitted) | nothing | one copy per engine |
| `MembershipRecordObserver` | the same, the same way | nothing | one copy per engine |
| `AdmissionMigrationObserver` | the engine-building context: its announcement and grant are `USER` saves the engine must emit | nothing | its once-per-session guards are once per engine, so a process announces once |
| `SharedRealmEndObserver` | the engine-building context: it acts only on an ingested delete, which arrives through that context, and journals inside the delete's transaction | nothing | the session it passes `onPersonalRowDeleted` is always that context |
| `SharedRealmJoinObserver`, `MemberSelfBindObserver` | the engine-building context (the join's membership-record re-emit is a `USER` save) | the engine's scope (self-admission, relay admission) | an admission no longer dies when the app whose save started it unbinds; it dies with the engine, and a rebuilt engine installs new copies |

**`SharedRealmRestorer` belongs to the engine.** It was built by the first session only, the one
that built the realm registry, because a later session's scope could end under an admission it
launched. It holds the join and self-bind observers it drives, so it moves with them: built beside
them in `installStoreWideSyncObservers`, launched on the engine's scope, and it holds the
store-wide copies (`SyncCoreStoreWideTest` pins that it does).

None of group B needed SC2 to move. The link SC-Q1 protects is that their writes reach the
engine's `SyncObserver`, and writing through the engine-building context keeps it.

**Group C, once per proxy.** Each is installed idempotently (`ObserverRegistry.addIfAbsent`, phase
`POLICY`), built on the proxy caller, by whichever session's hook runs first.

| Observer | Writes through | Launches on | What changed |
|---|---|---|---|
| `IngestedDeleteRecorder` | nothing (its recorder) | nothing | an ingested delete is recorded once whatever context ingest uses |
| `NotificationRetention` | the proxy caller (`USER` deletes; peers learn by tombstone, a notification references no content) | the proxy scope (`retentionScope` now defaults to it) | a pass no longer dies with the saving app; one save counter per proxy; notices saved through the proxy caller count |
| `ImportRunRetentionObserver` | the proxy caller (as above; an import run references no content) | nothing | runs saved through the proxy caller are capped |
| `MomentReconciliationPass` | the proxy caller (`DERIVED` saves, which no `SyncObserver` emits) | the proxy scope (its coalesced run) | one coalescing flag per proxy, so a burst across two apps is one run |
| `ReminderRearmObserver` | the proxy caller (the plan writes the schedule relation directly) | the proxy scope (its debounce loop) | one loop per proxy; `planOnStart` plans once per proxy |
| `ContactPhotoSupersededRecorder` | the device-local candidate file, under the store's lock | nothing | lane-aware, so it joins SC1a's one lane decision |
| `NewArrivalsObserver` | nothing (its scheduler); desktop's batch reads through the proxy caller | the proxy scope (the scheduler's loop) | one scheduler per proxy, built at the first arrival |
| the entitlement reader | nothing (the provider, the credential sink) | the proxy scope (the owner backstop, usage fetches), passed by Control's hooks | one per proxy **and provider**; one backstop per process |
| `WorkoutChanges` (JS) | nothing | nothing | one copy on the runtime's proxy |

**Left per session until SC2, and why.** Four observers write rows that a `SyncObserver` must see,
through the context they were built on: `FileHistoryPolicyObserver` and
`DeletedFolderSubtreeReaper` delete content-referencing rows at `USER` origin (only a
`SyncObserver`'s `beforeDataDeleted` records the content such a delete releases, for the relay);
`PlaceReconciler` and `PlaceRoleInferencePass` save `USER` rows the engine must emit. The engine's
`SyncObserver` is on the engine-building context's own registry and on no registry the proxy
caller's saves reach, so built on the proxy caller their writes would never be emitted or
released. They cannot write through the engine-building context either: their modules cannot reach
it. Each install site says so. SC2, which puts the one `SyncObserver` on the proxy, moves them.

**An interim bridge was considered and not built:** registering the engine's `SyncObserver` also
on the proxy caller's own registry would have sealed the proxy caller's saves before SC2. Closed
as not needed: the maintainer declined it, and SC2a puts the one `SyncObserver` on the proxy, which
seals the proxy caller's saves on the engine's part (§12).

**The `drains` lock.** `DeletedFolderSubtreeReaper`'s `drains` map is copy-on-write over an
`AtomicReference` (the module has no atomicfu): `onDataSaved` voids an entry on the saving thread
with the store's lock released, and the `DrainState` fields stay under the store's lock, where every
writer of them runs. Owed with or without the move; the reaper itself stays per session (above).

**The `init*Service` splits.** The proxy part each function now installs is the observer plus the
work that is the observer's own (its loop, its scheduler, its seed and backstop). What is left:

| Function | Moved to the proxy now | Left per session, and until when |
|---|---|---|
| `initSyncService` (`registerSessionObservers`) | group B, the restorer | the `SyncObserver` and its inputs (sync gates, `RealmRegistrar`, the relay factory): SC2 |
| `initFileService` | `IngestedDeleteRecorder` | seeding `/` (`ensureRootFolder`), the sweep's one-shot repair, building the orphaned-file sweeper: SC3. Each is idempotent per call, and the sweeper is registered only from the process part already. The two policy observers: SC2 |
| `initNotificationService` | `NotificationRetention`, its scope | nothing |
| `initHealthService` | `ImportRunRetentionObserver` | `backfillIfEmpty` / `deriveIfStale` from every session's hook: SC3. Both are cheap once settled, and a one-shot belongs in `proxyInitialization` |
| `initTimelineService` | `MomentReconciliationPass` | `PlaceRoleInferencePass` and its `inferNow()`: SC2 |
| `initPlaceService` | nothing | `PlaceReconciler` and its `reconcileAll()`: SC2 |
| `initCalendarService` | `ReminderRearmObserver`, its loop | the Snooze / Dismiss action handler holder: SC3 (holders) |
| `initContactService` | `ContactPhotoSupersededRecorder` | nothing |
| `installNewArrivalsIndexing` | the observer and its scheduler (a factory over the `ProxyContext`) | nothing |
| `initEntitlementStorageReading` | the reader, its seed and backstop | the trust-set print per call: harmless; SC3 |

**Decisions it took.**

1. **A factory with no side effects.** `addIfAbsent` may build a copy and throw it away, so an
   observer that launched in its constructor now launches from the installed copy only:
   `ReminderRearmObserver.start()` (run when `addIfAbsent` returns the copy just built),
   `NewArrivalsObserver`'s scheduler built lazily at the first arrival, the entitlement reader's
   seed and backstop only when its observer was the one installed.
2. **The entitlement reader is one per proxy and provider.** A provider is what a reader feeds, and
   the JS `StorageStatusTest` installs a second reader with its own provider beside the runtime's.
   Production passes one provider singleton, so it gets one reader.
3. **Group B dispatches before the session's `SyncObserver`.** Proxy observers fire first (§10), so
   the join observer now registers a realm before the saving session's `SyncObserver` queues the
   membership row, where it used to run after it. The row is on the personal realm, so its routing
   does not depend on the shared realm being registered; nothing else found reads that order.
4. **A failed system-session attempt** (iOS Control's refusal, SC-D6) leaves group C's copies
   installed: they are built on the proxy caller and launch on the proxy scope, so nothing of the
   failed context stays in them, and the next attempt's idempotent install finds them. Group B's
   leave with the failed attempt's engine scope. ⚠ One exception: the entitlement reader's
   unverified-record report reads the installing context's error recorder, which on Control's
   hosts is the system session's, until the proxy carries a recorder of its own (SC3).

5. **The engine-dead window.** An engine's copies leave the proxy registry when its scope is
   cancelled. Until a rebuilt engine installs new ones, no session has a group B observer at all,
   where before each session had its own. A `SharedRealmMembership` saved in that window is not
   joined on save; `restoreMissingRealms` registers it when the rebuilt engine starts, so it heals.
6. **A mixed-registry dependency.** `PlaceRoleInferencePass` (still per session) counts `Moment`
   visit saves of any origin. The moment pass's `DERIVED` writes now go through the proxy caller and
   reach no session's copy, so the role pass counts fewer of them: benign (they are recomputations,
   not new visits), but the count now depends on which registry each writer reaches. Gone in SC2b
   (§13): both passes are on the proxy.

**Fire-and-forget launches on the proxy scope** (`docs/tech-debt.md` "Fire-and-forget launches in
proxy init"): a collector that dies there is dead for the process, not one session. Three are
long-lived: `ReminderRearmObserver`'s loop and the new-arrivals scheduler's loop (each catches a
failed plan, arm or batch and goes on, so only cancellation ends it), and the entitlement backstop.
The others are one launch per event (a notification pass, a moment run, the engine-scoped
admissions), so a failure ends that event only. The proxy scope is a `SupervisorJob`, so one child's
failure does not cancel the rest.

**Per-instance state audited.** Group B: `AdmissionMigrationObserver`'s guards, the join observer's
`admitting` set and the self-bind observer's bound maps are now each under a lock held only around
the guard, never across a save (a lock held across a save would wait on the store's lock while an
ingest transaction holding it waits here); the announce and the mint claim their guard before
acting. Group C: `NotificationRetention` and `MomentReconciliationPass` were already atomic;
`ReminderRearmObserver` and the arrival schedulers use a conflated channel; the contact recorder
writes only inside a store transaction. ⚠ The entitlement reader's derivation fields are plain and
reached from every session's saving threads and its backstop: a race costs a redundant derivation or
fetch, or a figure one poll stale. Recorded, not locked (its module has no lock primitive).

**How each move was tested.** As SC1a's two halves: one copy on the proxy and on no session
(`storeWideCopiesOf`), plus a behavioural case where the effect is countable.
`SyncCoreStoreWideTest` (group B, the restorer's observers, that they leave with the engine, one
copy when a second engine is built on the proxy, and SC-Q1's link by behaviour: an announcement
ingested through a later session makes the owner mint a grant the engine emits as a block);
`FileServiceStoreWideTest` (records counted: an ingested delete through the proxy caller and a
delete through each of two sessions, once each); `NotificationRetentionStoreWideTest`,
`HealthRollupsStoreWideTest`, `MomentReconciliationStoreWideTest` (the proxy caller's writes are
pruned, capped, reconciled); `ReminderRearmStoreWideTest` (one plan, on the proxy caller; a burst
through three contexts plans twice); `ContactPhotoRecorderStoreWideTest`;
`NewArrivalsIndexingTest` (one arrival through the proxy caller); `EntitlementReaderStoreWideTest`;
the JS `WorkoutChangesStoreWideTest`.

**Mutations, each against its own commit and restored.** For every move: the commit's parent
(the per-session registration) is red, missing the proxy copy and, where there is a behavioural
case, missing the proxy caller's write; the old registration left beside the new one is red as a
second copy (and, for `IngestedDeleteRecorder`, each delete recorded twice). Beyond those: an engine
lifetime ignored leaves `DeviceRecordObserver` on the proxy after the engine ends; the other-proxy
fallback removed leaves that session with no copy; `AdmissionMigrationObserver` built on the proxy
caller mints a grant the engine never emits; the replace on a second engine removed leaves two
copies; a restorer built
with its own join observer is red; `ReminderRearmObserver.start()` called by every install (a second
loop on one channel) plans a burst three times. ⚠ Green, and so not guarded by a test: the
`drains` map back to a plain map (a thread race), the arrival scheduler built eagerly and the
entitlement reader's "installed by another call" return dropped (both matter only in an install
race or with a second backstop, which no test produces).

**What SC2 finds.** Four group C observers per session, each install site saying why; group B and
`ShareReconciler` writing through the engine-building context, to switch to the proxy caller once
the one `SyncObserver` is on the proxy; the interim bridge above, unbuilt (closed in §12).

**Not verified.** Nothing on a device: the Android smoke gate is run once for the stack by the
maintainer. No test runs two threads through an install race or the `drains` map.

---

## 12. As built (SC2a)

SC2 was split in two: SC2a (this section) is the save's session and the one `SyncObserver`; SC2b
moves the four group C observers §11 left per session, switches group B's and `ShareReconciler`'s
writes to the proxy caller, and deletes the session registry, which until then still dispatches,
after the proxy's. No stored or wire shape changed: the lane journal's rows record no session, as
before.

**The save's session (SC-D3).** `LaneAwareDataObserver.admitsToLane`, `prepareSave` and
`onDataSaved` take the originating `Session?`; `ExecutionContext.saveData` passes its `session`
(the handle every per-request context of a session shares, never the context), and
`ObserverRegistry.prepareSave` carries it in `PreparedSave` to dispatch on both registries. The
proxy caller and an ingest write pass `null`. Deletes carry none: `SyncObserver`'s delete hooks
are the engine's, whoever deletes. The two other lane-aware observers (`TombstoneRegistry` and
the contact photo recorder in `ContactPhotoSweep.kt`) take the parameter and ignore it.

**One observer, registered once.** The engine's `SyncObserver` is built on the context that builds
the engine and registered on that proxy's store-wide registry, phase `SYNC_CORE`, for the engine's
scope (`buildEngineObserver`). A save through any session, the proxy caller or ingest reaches it
once. With no engine holder (tests, legacy wirings) a second engine on one proxy replaces the
first's copy, as group B's copies are replaced. ⚠ Dispatch order moved: the observer used to be on
a session's own registry, which dispatches after the proxy's, so it was told of a save after every
store-wide observer; now it is told in `SYNC_CORE`, before `POLICY`. A nested save that a `POLICY`
observer makes is therefore queued after the save that caused it, not before. No test changed
meaning; recorded because an ordering a later reader assumes may be the old one. ⚠ And the proxy
caller's writes are sealed now: on the registry of no session, they reached no `SyncObserver`
before, so a `Syncable`, non-`DERIVED` row written through `ProxyContext.caller` now produces a
block where it produced none.

⚠⚠ **A lookup of a session's emitters goes through `sessionSyncBlockEmitters`**, never the
session's own registry, which no longer holds the observer: one that did
(`SharedRealmGrantManager.drainOwnEmitters`, the wait before a key rotation or rewrap) found
nothing and returned "sealed" at once, so saves queued before a rotation could be sealed under the
new key (`RotationDrainsTheSessionsPartTest`).

**The part (SC-Q2).** `SyncObserver.SessionEmitter`, an inner class: one per live `Session`
(`attachSession`), plus the engine's own (`enginePart`, on the engine's scope). A part holds what
§3 lists: its emit channel and the consumer launched on the session's scope, its undelivered and
held saves, its open task lanes. Held content, the refusal and backoff flags and the content
counters are the observer's, so the engine's. A part is attached on the reuse path of
`initSyncService` only: the session that builds the engine uses the engine's part, as its saves
went to the runtime's observer before. A context with no `Session` (built outside a registry
without a client id) uses the engine's part too. `SyncProxyComponents.sessionEmitter` is the
session's part; `syncObserver` is the one observer for every session.

**Which part a save goes to.** `takeSave`: the saving session's part while its scope is active;
the engine's for `null` and for a session with no part. Inside a part a save is held while the
realm is locked and queued otherwise, so a session's saves keep their save order whichever request
made them, and no order is kept between parts (SC-Q4). A session whose scope has ended is sealed
by the engine's part (SC-Q3), but ⚠⚠ never ahead of what its own part still has: the HLC ticks
when a block is sealed, so a newer save of a row sealed first would lose to the older one at every
peer. While the part's consumer may still be stopping, the save is kept on the part behind its
leftovers; once the consumer has stopped, the first such save hands the leftovers over and follows
them. One lock per part covers taking a save and the hand-over (`handOverSavesTo`), so the Job's
completion handler and the unlock edge never interleave two hand-overs, and a save never lands on
a part after its hand-over. ⚠⚠ And a part leaves the list only after its hand-over, when its Job
completes: a save made in between would otherwise miss the part and go to the engine's part ahead
of its leftovers (`aSaveRacingThePartsEnd_isSealedAfterTheSavesItsPartStillHad`, driven through
the `betweenPartEndSteps` seam).

**Which part a wait or a lane goes to.** `emitterFor(session)` (through `PerSessionSyncBlockEmitter`,
which `SessionEmitters` asks by `Session`): the session's part, answering or not, while it is
listed and has not handed its saves over, so a wait on a cancelled session says `ConsumerGone`;
the engine's part once the part has handed them over or is unlisted, or for a session that never
had one. ⚠ So
an operation still running on a session that has fully ended now waits on the engine's part,
which holds that session's leftovers and its later saves (SC-Q3), and reads `Sealed`: before, it
read `ConsumerGone` from the dead observer. `SessionEmittersTest`'s case was rewritten to say
both. A part's wait watches its consumer, not the scope's Job: a session's Job can stay open,
cancelled, for as long as an uncancellable child runs, and a wait that watched the Job never
returned in that window.

**A session's end (§3's two steps).** A part stops answering when its scope is cancelled
(`answering` is `scope.isActive`): the unlock edge and the holder's fan-out skip it, and its
session's saves go as the save rule above says. When its Job completes, the part is unlisted and the engine alive
then (`leftoversTarget`, which after a rebuild is the newer engine) adopts its leftovers with P3's
`adoptLeftoversOf` / `handOverSavesTo`, now internal. In the window between, the unlock edge takes
a cancelled part's held saves once its consumer has finished, as `sealHeldSaves` did.

**What SC-D4 listed, and what became of it.**

| Was | Now |
|---|---|
| `SessionSyncObservers` | deleted; its list is the observer's parts, its bound `SyncObserver.SEAL_HELD_SAVES_BOUND_MS` |
| `registerSessionObservers`' per-session `SyncObserver` | deleted; `attachSessionToEngine` attaches a part. In SC2a a session on a proxy that holds no copy got the one observer on its own registry; SC2b removed that fallback and refuses such a session (§13) |
| `RuntimeSyncBlockEmitter`'s fan-out | deleted; `SyncObserver.anySessionEmitter` (the engine's part and every answering part) |
| `SessionEmitters` | asks `PerSessionSyncBlockEmitter.emitterFor(session)` |
| `sealHeldSaves`' loop, the per-session `replayHeldContent` launches | `SyncObserver.sealHeldSaves`, `replayHeldContent` (each answering part's journal replay launched on its own scope) |
| the lease sweep's close by task id on every session | `TaskRegistry` records the latest registering `Session` on the row (a task registered again after an app restart has its lane on the new session's part); the sweep calls `closeLaneOf(session, taskId)`, which closes a lane the holder's emitter opened on every part it opened it on |
| `StrandApply.everySessionIsIdle` over the session list | `SyncObserver.everyPartIsIdle`, the engine's part and every listed part, cancelled ones included |

**Tests.** Rewritten to the new shape, same claims: `EndedSessionLeftoversTest`,
`UnlockReplayOrderTest`, `LaterSessionRuntimeDutiesTest` (a cancelled session's part is held listed
by an uncancellable child instead of being added to a list by hand), `StrandApplyTest` (the same),
`SessionEmittersTest` (a session's own waits go to its part; the ended-session case says both
steps, above), `SyncEngineElectionTest` and the two concurrency tests (one observer, one part per
session). `TombstoneForALaterSessionsRowTest` passed unchanged. New: `SyncObserverSessionPartsTest`
(two requests of one session, one part, save order; a dead part says `ConsumerGone` and a busy one
is waited out; a lane one session opened takes no other session's save; two sessions' held saves
sealed at one unlock with no barrier left; the proxy caller's save held and sealed by the engine's
part; SC-Q3; the lease sweep closes the lane on the registering session's part only, on the
latest registrant's, and on every part for a lane the holder opened; a save after a session's end is
sealed after what its part still had; a lane spilled under a lock batches again after the unlock;
a scope with no Job is refused) and `RotationDrainsTheSessionsPartTest`; in
`:core-common`, the session reaching prepare, lane and dispatch as the `Session` across two
per-request contexts, and with no lane.

**Mutations, each applied alone and restored.** Red: `partForSave` ignoring whether the part
answers (the SC-Q3 case); `partForSave` always the engine's part (the two-requests, lane and
lease cases, and `EndedSessionLeftoversTest`, `UnlockReplayOrderTest`); no part attached on the
reuse path (eighteen cases across six classes); an ended part's leftovers not adopted
(`EndedSessionLeftoversTest`, `SessionEmittersTest`); the unlock edge sealing the engine's part
only (`UnlockReplayOrderTest`, `LaterSessionRuntimeDutiesTest`, the two-sessions case);
`closeLaneOf` ignoring the session and the task row recording none (the lease cases);
`emitterFor` always the engine's part, and a part's wait answering `Sealed` after its consumer
ended (the ended-session and dead-part cases); a part's wait watching the scope's Job (the
dead-part case, by timeout); `everyPartIsIdle` asking the engine's part only (`StrandApplyTest`);
`saveData` passing no session and `PreparedSave` dropping it (lane and leftovers cases); a save
after a session's end sent straight to the engine's part, `emitterFor` ignoring a hand-over, and
a hand-over that sets no flag (the save-order and SC-Q3 cases). Each fix after review was written
red first: the rotation's drain, the save order across a session's end, the task row's session,
the holder's lanes, the spilled lane and the Job check. ⚠ Not guarded by a red test: the per-part
lock itself (a race between two threads, which no test produces).

**The spilled lane at the unlock (was green under mutation).** The engine part's journal replay
runs first at the unlock edge and empties the journal, so a session part's own replay found
nothing and returned before resetting a lane it had spilled under the lock; that lane journalled
every save alone until its next checkpoint. This was so on master too. An empty journal now
resets the part's spilled lanes (`replayLaneJournalOnConsumer`).

**Open.** ⚠ After an engine rebuild, a session attached to the old engine is not attached to the
new one: its later saves reach the new observer's engine part, and its waits read that part's
`Sealed` while older saves may still be queued on its part of the old observer (adopted by the new
engine when the session's Job completes). A rebuild is rare (an app's dead engine is refused, not
rebuilt, `sync-runtime-process-owner.md` §16.1); re-attaching live sessions to a new engine is left
for SC2b or later.

**Not verified.** Nothing on a device; the Android smoke gate is the maintainer's, once for the
stack. No test runs two threads through `attachSession` racing a part's end, or through the
per-part lock.

---

## 13. As built (SC2b)

SC2b moves the four group C observers §11 left per session to the proxy registry, switches group
B's and `ShareReconciler`'s writes to the proxy caller, and deletes the session registry. Each
observer moved in its own commit, off its per-session registration in the same commit. No stored or
wire shape changed.

**Group C, the last four.** Each is installed with `ObserverRegistry.addIfAbsent` (phase `POLICY`),
built on the proxy caller, by whichever session's hook runs first; a one-shot that used to run per
session runs only when the copy just built is the one installed (§11's decision 1). ⚠ The first
caller's dependencies win: a later session's `addIfAbsent` gets back the copy already installed,
built from what the first session passed. That is safe while every host passes the same singletons
(the file database, the place store, the clock); a host that passed a session's own would see it
silently ignored.

| Observer | Writes through | Launches on | What changed |
|---|---|---|---|
| `FileHistoryPolicyObserver` | the proxy caller (the retention trim) | nothing | a history saved through the proxy caller is trimmed, where it reached no copy; one trim per save whoever saves |
| `DeletedFolderSubtreeReaper` | the proxy caller (the subtree's deletes) | nothing | every context's drain finds its one cascade, so a big folder still drains in slices whoever deletes it; registered after the history observer, which dispatches first, as before |
| `PlaceReconciler` | the proxy caller (merges) | the proxy scope (its coalescing delay) | `reconcileAll()` runs once per proxy, not once per session |
| `PlaceRoleInferencePass` | the proxy caller (roles) | the proxy scope (its coalesced run) | `inferNow()` once per proxy; its visit counter is an `AtomicInt`, now reached from every session's saving threads |

§11's decision 6 is gone with the mixed registries: the role pass and the moment pass are both on
the proxy, so the role pass counts the moment pass's `DERIVED` visit writes again, as it did before
SC1b. §11's `init*Service` table now reads: `initFileService` installs both policy observers,
`initTimelineService` the role pass, `initPlaceService` the reconciler; what each leaves per session
is the SC3 work the table names.

**What a proxy caller's write needs.** A write through the proxy caller has no `Session`, so the
engine's part seals it (SC-D3). The four observers' tests assert that on the engine's emission, not
on registration counts (`PolicyWritesThroughTheProxyCallerTest`): a history over the cap saved
through the proxy caller is trimmed and the engine queues the trim's tombstone, and through either
app session it is trimmed once; a folder deleted through the proxy caller as `SYNC_INGEST` is reaped
and the content each reaped file named is recorded as released by the engine's pre-delete hook
(`RemovedContentsStore`), once through either session; a big folder drains in slices through the
proxy caller and both sessions; two cells of one venue saved through the proxy caller are merged
and the merge is emitted; six nights of visits saved through the proxy caller infer a home and the
role is emitted. Per session, each of those reached no copy. One copy each is pinned by the
modules' `*StoreWideTest`s, which also assert that each copy's context is the proxy caller
(`assertSame(store.caller, ...)`). The two place-side tests add the case that would fail on a copy
built on the installing session: that session ends, then a save through the proxy caller is still
merged, or still infers a home.

**Group B and `ShareReconciler` write through the proxy caller.** `installStoreWideSyncObservers`
builds the join, device record, membership record, admission migration, end and self-bind observers
and the restorer on `proxy.caller`; `ShareReconciler` is built on it in `SharedRealmFiles`. SC-Q1's
exception (§7) ends: the engine's `SyncObserver` is on the proxy, so the proxy caller's writes reach
it. `AdmissionMigrationObserver`'s grant is pinned by behaviour (`SyncCoreStoreWideTest`: the grant
reaches the lane-aware observers with no `Session`, and is emitted). ⚠ The rest are pinned
structurally only (each observer's context is the proxy caller): their writes are deletes, which
carry no session, or need a shared realm the fixture does not build.

**The session registry is deleted.** `ExecutionContext` has no registry and no `addDataObserver`:
`saveData`, `deleteData`, `drainDeleteCascade*` and every `ofType` lookup dispatch
`proxy.observerRegistry`, the only one. SC-D2's interim rules went with it (`prepareSave` over two
registries, `wantsSaveOutcome` asked of both, dispatch proxy then session, drains on both), and
§2's invariant holds by construction: a context has nowhere else to put an observer. What replaced
the guard that refused a session add of a store-wide observer:

- `ObserverRegistry`'s constructor is internal to `:core-common`, and `ProxyContext` is its one
  production caller, so every registry a write can dispatch is a proxy's;
- `ObserverRegistry.add` refuses an instance already registered (`require`), the one way left to
  reach an observer twice;
- `sessionSyncBlockEmitters` looks on the proxy registry only.

Tests that put an observer on a session registry put it on the proxy's now. Two fixtures needed
more: `StrandApplyTest` and `TombstoneIndexBackfillTest` model a store an older build wrote, where
the tombstone registry missed one session's saves; with no session registry to leave it off, they
put `TombstoneRegistryHiddenFrom` in its place on the proxy, which drops that session's saves (by the
`Session` a lane-aware observer is handed) and the deletes a test marks. `storeWideCopiesOf` names a
context only when it is on another proxy, since a context's saves can no longer reach a copy of
their own. `ProxyObserverRegistryTest` is rewritten for one registry: dispatch order by phase, the
lane decided once across lane-aware observers, one budget across cascades, every context of the
proxy dispatching its registry, and a second `add` of one instance refused.

**The other-proxy fallback is a `check`.** `attachSessionToEngine` used to give a session on a proxy
other than the engine's the one observer on its own registry. No host does that: the engine holder
is a single of the same DI graph as the `ClientRegistry` (Control's three platform modules), and
other hosts pass no holder, so every `initSyncService` builds its own engine. With no session
registry left to fall back to, such a session is refused with a message naming both proxies (a
proxy has no name, so each is named by its identity hash).

**An engine replaced with no holder takes all of its copies with it.** With no engine holder, a
second `initSyncService` on one proxy builds a second engine, and `buildEngineObserver` removes the
first engine's copies. That removal now includes the first engine's `TombstoneRegistry` and
`ShareReconciler`, which register themselves and so were left behind: each save was indexed twice,
and the old reconciler, now writing through the proxy caller, would place a shared folder a second
time (`SyncCoreStoreWideTest.aSecondEngineOnOneProxyReplacesTheFirstsTombstoneRegistryAndShareReconciler`).

**§12's open question, the spilled lane at the unlock: a gap, and fixed.** A spilled lane holds
nothing in memory and skips its cap checkpoint, so once the engine's part had emptied the shared
journal at the unlock, every later save of a session's spilled task lane went to the journal alone
until the task's next explicit checkpoint or close: no row lost, but a long task stopped batching,
against what the replay states it does (each open lane stays open, fresh and un-spilled). SC2b
found it independently and fixed it red first; SC2a's review had fixed it already (§12), and the
merge keeps that fix, which resets only the spilled lanes on an empty journal. A lane that did not
spill keeps its memory: its deltas were sealed by the other part's replay and are sealed again at
its checkpoint, which receivers skip as equal-HLC deltas. The same holds for the key rotation's
drain on the session registry, found here and fixed in §12 (`RotationDrainsTheSessionsPartTest`).

**The rotation's drain covers the engine's part too.** `SharedRealmGrantManager.drainOwnEmitters`
waits, before a rekey, for the rotating session's part. Since SC2b the proxy caller's writes (the
share reconciler's rows, the policy observers' derived writes) sit on each engine's part, which no
session's drain reached, so one queued there could be sealed under the new key. The drain now waits
on the session's part and on each engine's part, and not on other apps' parts
(`RotationDrainsTheSessionsPartTest.theRotationsDrain_waitsForAProxyCallersSaveQueuedOnTheEnginesPart`).

**Mutations, each applied alone and restored.** Red: each group C observer back on its per-session
registration (the one-copy test, and for all but the history observer, whose second copy has no
countable second effect, the proxy caller's behavioural case); the other-proxy `check` removed (the
two refusal tests); group B built on the engine-building context again (the grant's source and the
construction test); `ShareReconciler` on it again; `ObserverRegistry.add`'s duplicate refusal
removed; a per-request context built on a proxy of its own. ⚠ Green, and so not guarded by a test:
group B's other writers and `ShareReconciler` back on the engine-building context, beyond the
construction test (above).

**Open.** §12's engine-rebuild gap is unchanged: a session attached to a dead engine's observer is
not re-attached to the rebuilt one. Not in SC2b's scope.

⚠ **A derived write and a user's write to one row can be sealed out of order.** The HLC a delta
carries is ticked when its part seals it, not when it was saved. A derived write through the proxy
caller seals on the engine's part; a user's edit seals on its session's part; the two parts drain
independently. So when both touch one row, the one saved second can be sealed first and carry the
older HLC, and on every peer the earlier save wins under last-writer-wins while this device keeps
the later one. Two writers today: `PlaceRoleInferencePass.inferNow` writes a `PlaceRole` keyed by
`placeId`, which the user also sets, and `PlaceReconciler`'s label carry saves the root `Place`, which
the user also edits. Before SC2b both sealed on the installing session's part, in save order with
that session's writes, though not with another app's. Not fixed here. What would close it: tick
the HLC at save rather than at seal (the delta carries the save's own stamp), or seal a derived
write on the part of the session whose save it was derived from. Either needs its own red-first
test, two parts lagging differently over one row.

**Not verified.** Nothing on a device; the Android smoke gate is the maintainer's, once for the
stack. Of the iOS tests only `:core-common:iosSimulatorArm64Test` ran (1449, green); every other
module's iOS tests compile only.

## 14. As built (SC3a)

**Scope.** `ClientRegistry`'s install point only. No host binds `proxyInitialization` yet, so no
host's behaviour changes; SC3b moves the hosts' per-process work onto it and deletes the system
session. The split follows SC0's pattern: the mechanism first, its first user next.

**The attempt as a unit (SC-D6).** `ClientRegistry.proxy` is now the published `ProxyContext`,
read through an atomic reference. `ensureProxyInitialised` runs one attempt on it: the relation
maintainer, then the hook. On failure the attempt's proxy is thrown away whole (its scope
cancelled, so what it launched ends; its caller destroyed; a fresh proxy with an empty observer
registry published in its place), so nothing a failed attempt registered or started survives into
the next one. No session is built before an attempt succeeds, so no context ever holds a discarded
proxy; on the success path the published proxy is the one built at construction, as before.

**The failure classes, as the system mint's (the track's §14.4):**
- a fence (`StoreHandleFenced` in the cause chain): the registry serves sessions without the
  proxy's work; the fresh proxy gets only its relation maintainer, and the hook never runs again.
  That rests on a fence being for good for the registry's store;
- a refusal that may lift (`RetryableStoreRefusal`): the call throws the store's own refusal and a
  caller that arrives afterwards tries again; one that was already waiting for the attempt is
  thrown its refusal and starts nothing (`lastRefusedProxyAttempt`, compared across the wait);
- anything else, a re-entry from the hook's own thread included: final, latched, and every later
  call throws `IllegalStateException` with it as the cause.

⚠ **This reverses SC0's "a throw is not remembered".** SC0 left a failed run retried by the next
lookup and recorded it as owed (§9): without the attempt as a unit a retry installed on top of the
failed run's leftovers. With it, the retry is kept for the one failure it suits (a refusal that may
lift) and everything else is final, as the system mint already was. SC0's tests that asserted the
retry are rewritten to the new contract (`ProxyContextTest`'s install-point cases).

**Waiting.** A waiter takes `proxyInitLock` in the host's `systemMintWait` steps when one is bound
(iOS Control binds one), so no thread blocks on an attempt, as for the system mint. `shutdown`
waits for a running attempt before ending the proxy, and `shutdownAndJoin` waits by suspending, so
the proxy each ends is the one published last.

**Tests.** `ProxyContextTest`: a re-entry is final, with and without a system session; any other
throw is final, with and without one; a fence serves sessions, never reruns the hook, ends what the
attempt launched, drops what it registered and keeps the relation maintainer; a refusal that may
lift is thrown as the store's own and retried once on a fresh proxy, with nothing of the failed
attempt left. `ClientRegistryConcurrencyTest`: a caller that must reopen a parked attempt's gate is
not blocked on it; a waiter from a refused attempt is thrown its refusal and starts nothing, and a
later caller tries once.

**Mutations, each applied alone and restored; all red.** The failed attempt's proxy not replaced;
its scope not cancelled; the stale-waiter rule removed; the wait step ignored (a blocking lock); an
ordinary failure not latched; the fresh proxy after a fence without its relation maintainer.

**What SC3b finds.** An install point that can carry the hosts' per-process work: the P2c failure
handling now lives on it as well as on the system mint, so SC3b can move each host's `perProcess`
block and the engine build into `proxyInitialization`, then delete the system mint with its
handling. ⚠ A hook that synchronously reaches a session of its own registry on its own thread
fails for good; the system session's hook was allowed to (it got the session it was inside). SC3b
must check each host's per-process block for such a call before moving it. Two more rules for the
hooks SC3b moves: ⚠ a hook must not hand its proxy, its proxy's caller or its scope to anything
that outlives the attempt before the hook has returned, since a failed attempt's proxy is ended
and replaced and such a reference would keep a dead one; and ⚠ a fenced attempt is invisible to
sessions (nothing tells a session there is no proxy work), so once the system session is gone a
fence means no sync engine runs at all, which SC3b must make visible or accept in writing.

**Review fixes.** An attempt never starts once the registry is closed (a caller past the closed
check before a shutdown would otherwise run one on the proxy shutdown had just ended), and a failed
attempt publishes no fresh proxy after shutdown (shutdown ends only the proxy it finds, so a later
one would never end). `shutdown` waits for a running attempt in the host's steps like any waiter.
The gate test starts its waiting caller only once the attempt is parked, so that caller is the
waiter.

**Not verified.** Nothing on a device; the registry suites ran on the JVM (desktop) only so far.

---

## 15. As built (SC3b)

**Scope.** Every host binds `proxyInitialization` and runs its process work there, on the proxy's
caller; the system session and everything that chose between it and an app's session are deleted.
One PR: the hosts' moves cannot land apart from the deletion (a host still minting a system session
would run its process work twice), and the deletion is mostly removed lines. No stored or wire shape
changed.

**The hooks.** The session hook keeps its name, `initialization` on the registry and
`platformProxyInitialization` in Koin: a rename touches every host and test for no change in
meaning, and SC-D8 puts renames last. The process hook is new, under
`PROXY_PROCESS_INITIALIZATION`, and `ProxyModule` runs it as `caller.processInitialization()` inside
the registry's `proxyInitialization`. A host's session hook is now two statements: copy the
recorder the caller built (`errorEventRecorder = proxy.caller.errorEventRecorder`) and
`attachToSyncEngine()`.

**Each host's move.**
- **Android, desktop (and the Hub, which assembles desktop's module), iOS Control and every route-1
  graph:** the whole of the old hook moved into the process hook, the three `parts.perX { }` blocks
  unwrapped in place, so the statement order is the order the hosts wrote, unchanged (the old
  scan's lists and the new one differ only by the bare DI lookups the old scan skipped and by the
  `val x =` a block's value was assigned to). `initSyncService` is passed
  `ClientRegistry.clientStreamCount` unconditionally, on every host, iOS route-1 included. Android's
  calendar action holder is passed without the per-process guard: the hook now runs on one context.
- **iOS:** Control's graph binds the wait step under `PROXY_INIT_WAIT` (`proxyInitWaitStep`, the
  renamed `systemMintWaitStep`). ⚠ **The route-1 graph binds it too**, new: its process work now runs
  inside the registry's attempt, so a main thread asking for a session waits on an attempt whose
  worker can be parked at the shared store's gate, which only the main thread reopens.
  `serviceVersionPin` asserts the step is bound on every graph it checks.
- **JS:** `proxyInitialization` runs every ordered plugin's `initialize` on the caller;
  `augment` runs a late plugin's on `proxy.caller`, unless reading the caller ran the proxy's attempt,
  which initialised that plugin already (`initializeLatePlugin`; `LatePluginInitializationTest`); the session hook is `attachToSyncEngine()`;
  the sync plugin passes `RuntimeContext.clientStreamCount` and no longer its own scope (the engine
  runs on the proxy's scope, a child of the runtime's).
- **`InProcessProxy`** takes a `processInitialization` run on the caller; **`TestProxy`** a
  `proxyInitialization`. ⚠ `TestProxy`'s store resolved traits through a session of its own
  registry, which deadlocks inside an attempt (the store's lock held, the attempt's lock awaited);
  it now resolves through the proxy's resolver. The production stores use the DI resolver.
- **`:system-test-utils`:** the hook moved as on the hosts, `activeStreamCount` fed, the entitlement
  reader on the proxy's scope, and a session hook that attaches.

**The engine.** Built once per graph, on the caller, by the process hook; a session attaches its part
with `attachToSyncEngine()`, which finds the engine as the one `SyncObserver` on its proxy's
registry, so a host with no `SyncEngineHolder` (JS, system tests) needs none. `checkMayBuild` keeps
only the replacement of a dead engine the caller built (a failed attempt's); a dead engine anything
else built is refused loudly.

**Deleted.** `ClientRegistry.mintSystemSession`, `systemContext()` and the system mint's lock, wait
and failure handling (`proxyInitWait` and `RefusedAttempt` remain, on the attempt);
`MINT_SYSTEM_SESSION`; `ExecutionContext.ownsProcessWork` and `hostMintsSystemSession`;
`SessionInitParts`; `checkMayBuild`'s owner rule. `quiesceSessionsAndJoin(processClientId)` keeps the
named session always (there is no system session to tell it apart from).

**§14's three checks, per moved block.**
1. *No synchronous reach for a session on the hook's own thread.* None found. The process work's
   in-process client readers (Control's constraint gate and Android's background-sync scheduler)
   start collectors on `Dispatchers.Default`, which wait on the attempt on other threads; the
   simulator, desktop and Robolectric graphs run the whole hook without a final failure.
2. *Nothing handed the proxy, its caller or its scope that outlives the attempt.* ⚠ **Accepted, not
   removed:** the holders and process consumers are bound to the caller during the hook, as they were
   bound to the system session. On a refusal that may lift the next attempt binds them again (the
   simulator's 30-access sweep ends with live holders every time). After a fence they keep the dead
   attempt's caller, whose cancelled scope fails what runs through it, and the store refuses every
   write anyway; a host rebuilds the graph.
3. *A fenced attempt.* ⚠ **Accepted in writing, not surfaced:** a fenced graph serves reads, builds
   no engine and runs no process work; each session's `attachToSyncEngine()` logs that it has nothing
   to attach to. Nothing is lost by it: the store refuses every write for good, so there is nothing
   to seal, and the two hosts that meet a fence rebuild their graph: Control on iOS
   (`rebuildRealRuntime`) and each route-1 app, whose shared store fences too and whose not-ready
   stand-in fences every access while it waits for Control (`FirstPartyLocalRuntime`, the
   `graphInstalled(rebuild = …)` hand-off). A user-facing signal would belong to that rebuild, not
   to the registry.
   ⚠ **Route-1's fence behaviour changed here.** Before SC3b a route-1 app's sync wiring ran in its
   session's hook, so a fence threw `StoreHandleFenced` out of `getExecutionContext` to the
   session's first caller. Now the wiring runs in the proxy's attempt, which takes the fence; the
   graph mints sessions with no engine and throws nothing, until the hand-off rebuilds it. That is
   the safer side on iOS: a Kotlin throw that crosses into Swift can end the process.

**Android's teardown (the track's §13.3): kept.** The constraint gate and the background-sync
registration read preferences as streams through the in-process client, and a stream needs a
session with a connection: the caller has none, and there is no store-direct reactive preference
read. So `onDestroy` still keeps Control's own session, and the engine on the caller survives it.

**Tests.** Rewritten with their subject: `SessionInitPartsWiringTest` → `ProxyInitializationWiringTest`
(each host's process hook pinned statement by statement in order; the session hook exactly two
statements; the registry running the hook on the caller; the stream count on every host; Android's
`onDestroy`; the wait step on Control and route-1 and no system session named; the iOS rebuild
order). `AndroidSystemSessionWiringTest` → `AndroidProxyInitializationWiringTest`;
`SystemSessionRuntimeOwnerTest` → `ProxyRuntimeOwnerTest`; `SystemSessionRuntimeOwnerIntegrationTest`
→ `ProxyRuntimeOwnerIntegrationTest`; `ControlSystemSessionTest` → `ControlProxyInitialisationTest`
(its P2c cases on the proxy attempt, on the simulator); `RouteOneHasNoSystemSessionTest` →
`RouteOneProxyInitializationTest`. `ClientRegistryTest`'s system-session cases, `afterAFence…`
among them, are deleted (`ProxyContextTest`'s install-point cases cover the attempt);
`ClientRegistryConcurrencyTest`'s are ported to the attempt. New: `OneSyncEnginePerGraphSystemTest`
and `ProxyInitializationJsTest` (one engine per graph, the session attached). Per host, the engine
is built once on the caller and every session attaches: the JVM fixture, the desktop graph,
Android's graph (Robolectric), Control's and the route-1 graph on the simulator, JS, system tests.
An iOS refusal that may lift is retried and ends with the engine built (the sweep and the
after-publish case); a fence serves reads and builds nothing (the JVM fixture and the simulator's
stand-in store); Android's teardown keeps the engine (the JVM fixture and Robolectric).

**Shutdown and a session's unsealed leftovers.** A session's part, when its scope completes, hands
what it left unsealed (held saves, queued saves; staged lane deltas are journalled and survive
anyway) to the engine's part, if that part still answers. `shutdownAndJoin`, the exit path of
desktop Control and the Hub, joins every session before it ends the proxy's scope, so the engine
adopts them: `ProxyRuntimeOwnerTest.shutdownAndJoin_endsEverySessionsPart_whileTheEngineStillAdoptsItsLeftovers`
pins it (red when the proxy is ended first). That is master's order too (sessions, then the system
session, then the proxy). ⚠ **Pre-existing, not changed:** a teardown that cancels the graph's
parent scope at once (iOS `closeProxyGraph`, the system-test harness's `TestSystem.shutdown`) or the
non-joining `shutdown()` ends the engine with the sessions, and what was unsealed in memory is
dropped; the session logs "no live sync engine took over". On master the same cancel dropped the
same saves: Control's client parts were already on the system session's engine under the same root
job, and a system-test session built an engine of its own on its own scope. The log is new in
system tests only because their sessions now attach to one engine (master: 0 lines on
`FolderSyncSystemTest`; this branch: 2, one per device). The rows themselves are in the store; what
is lost is their sealing until a later save of the same row.

**Mutations, each applied alone and restored; all red, each by a failing test (no compile error).**
The session hook without `attachToSyncEngine()` (desktop: the wiring test and the desktop graph's
integration test; Android: Robolectric); `attachToSyncEngine` attaching nothing (`ProxyRuntimeOwnerTest`);
the system-test and JS session hooks without it (`OneSyncEnginePerGraphSystemTest`,
`ProxyInitializationJsTest`); `ProxyModule` not running the process hook; desktop's stream count
dropped; `quiesceSessionsAndJoin` keeping no session (`ClientRegistryTest`, `ProxyRuntimeOwnerTest`);
`checkMayBuild`'s remaining rule removed; `shutdownAndJoin` ending the proxy before the sessions;
the wait step unbound on Control's graph (`ControlProxyInitialisationTest`, simulator) and on the
route-1 graph (the wiring test; `RouteOneProxyInitializationTest`, simulator).

**What ran.** `:core-common` desktop and iOS simulator (1439, green); `:sync-service-proxy` jvm;
`:control-shared-proxy` desktop and `testAndroidHostTest`; `:control-shared` desktop (the
integration tests); `:tenshu-sdk-ios-control` (33) and `:tenshu-sdk-ios-core` (217, 2 skipped)
simulator suites; `:tenshu-sdk-js:jsTest` (387, 4 skipped); `:system-test-utils`;
`compileTestKotlinIosSimulatorArm64` and `compileTestKotlinJs`; `scripts/ios-smoke.sh --build-only`
for Control and Fit (both compile); `scripts/run-gate.sh` once: 2671 test classes with fresh
results, the only reds the three Vision OCR tests a sandboxed shell cannot run; the JS line red on
one module, `:app-reachability`, whose test executable's link ran the Kotlin daemon out of memory
(`GC overhead limit exceeded`, the build running beside other sessions' builds), green when run
alone; both compile lanes green.

**Not verified.** The Android smoke gate and the two Android device checks of the track's §6 were not
run, and nothing ran on a device or a real iPhone. Swift beyond the two smoke builds is not compiled.

**Open.** A store-direct reactive preference read would let Android's teardown end Control's own
session too (§13.3 of the track). After a fence the holders keep the dead attempt's caller (above).

---

## 16. As built (SC4)

`ExecutionContext` is `SessionContext`, in one mechanical commit as SC-D8 asked. Nothing about the
type changed but its name: same package (`org.tenshu.core.common.proxy`), same members, same
behaviour. The sections before this one keep the old name, because they record the code as it
read when each phase shipped.

**How.** A scripted rename over every tracked `.kt`, `.kts`, `.swift` and `.json` file: the
substring `ExecutionContext` became `SessionContext` (so the compounds of the same concept moved
with it: `ClientRegistry.getExecutionContext` is `getSessionContext`, the test classes
`ExecutionContext*Test` are `SessionContext*Test`, and their files moved), and every identifier
starting `executionContext` became `sessionContext` (`executionContextOrNull`,
`executionContextProvider` included). `sessionExecutionContext`, the logging recorder's parameter,
became `sessionContext` rather than `sessionSessionContext`.

**Parameter and property names renamed too.** About 8100 `executionContext` names moved in the same
pass. The one clash was `ProxyGateway.call`, which already held both: a `sessionContext` local (the
session's context) and an `executionContext` local (the per-request one made by
`withEvaluationScope`). The session's one is `sessionWide` now, renamed before the pass, so the
per-request one could take the name.

**Kept.** Nothing that is stored or on the wire carried the name: no serial name, Koin qualifier or
`::class.simpleName` read it, no Swift, TypeScript or AIDL file names it, and the JS SDK's
exported surface does not expose it (`JsRuntime` is internal). The string literals that did change
are source-text matchers in `ProxyInitializationWiringTest`, which read the renamed source.
Unchanged on purpose: ADR 0008's file name and the ADRs' text (decision records),
`docs/how-to/android-release.md`'s note of a release's method diff, and other proposals' as-built
narrative. Living docs (`docs/agent.md`, the module `*-agent.md` files, the how-tos, `testing.md`,
`tech-debt.md`, `web/architecture.md`, `sync/design.md`, `protocol/desktop-ipc.md`) use the new
name. No `AGENTS.md` row named the type. `scripts/comment-claims-baseline.json`'s three entries
follow the moved files.

**What ran.** `scripts/run-gate.sh` once: 2678 test classes with fresh results, all green; the JS
test line green (29 modules); both compile lanes green. `scripts/android-smoke.sh` passed on a
private emulator, on its second run: the first stopped at `:drive-android:packageDebug`, the known
packaging flake, here an `OutOfMemoryError: Java heap space` inside the packager.
`scripts/ios-smoke.sh --build-only control` compiles. No Swift names the type, so the other nine
apps' Swift was not built.

**Not verified.** Nothing ran on a device or a real iPhone.
