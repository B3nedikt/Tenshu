# A session context and a proxy context

**Status:** Proposed, design only (2026-12-02). Nothing here is built. It is the follow-up that
[`sync-runtime-process-owner.md`](sync-runtime-process-owner.md) §12 decided on and left for a
design doc of its own: that track got every host to one sync engine owned by a process-lifetime
*system session*; this doc replaces the system session with what it stands in for. Reviewed once
against the code (2026-12-02); the corrections are folded in.

**Scope:** `ExecutionContext` in `:core-common` and what it is split into; the observer registry
and the save path; the per-session state inside `SyncObserver`; where the process's own work
runs (the sync engine, the holders an OS-woken worker reads, scheduled `HeadlessSafe` ops); the
host initialisation hooks (`SessionInitParts`) and the `init*Service` functions they call. **Not**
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

⚠⚠ **The invariant: today each save reaches exactly one copy of each observer.** A save through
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
- `RelationMaintainer` is installed when the `ProxyContext` is constructed, before any session is
  published, as `mintSession` guarantees today (`ContactsLocalRuntimeTest` guards it);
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
| SC0 | `ProxyContext` (shared members, scope with its fallback, `relationRegistry` per schema generation, `storedContentReferences`, the process-wide error recorder), `Session`, the proxy caller, and a once-per-graph install point that runs before the first session is published. `ExecutionContext` holds `proxy` and `session` and forwards. `RelationMaintainer` installed at construction. No observer moves; the system session stays and keeps running its hook. | Gate green, iOS lane, no behaviour test changes; `ContactsLocalRuntimeTest` green. |
| SC1 | The proxy registry beside the session one, with SC-D2's interim rules and §2's pinned order; group A, B and C observers move one per commit, each off its per-context registration in the same commit, each `init*Service` split into its proxy and session parts, each move stating what changes for it (§2). The per-session `TombstoneRegistry` / `ShareReconciler` adds deleted. The `drains` lock. | Per moved observer: a save through two different app sessions and an ingest write each reach the one copy exactly once (red before the move for the ingest or the second session, or for the double fire if the old registration is left); a large folder delete still drains in slices; the dispatch-order test. |
| SC2 | The session through the lane-aware contract; one `SyncObserver` with per-session parts; everything SC-D4 lists rewritten or deleted; the session registry deleted. | Rewritten to the new shape and green in meaning: `EndedSessionLeftoversTest`, `UnlockReplayOrderTest`, `SessionEmittersTest`, `LaterSessionRuntimeDutiesTest`, `TombstoneForALaterSessionsRowTest`; a save through two requests of one session lands in one part (ordering); Android smoke gate. |
| SC3 | `proxyInitialization` / `sessionInitialization`, the attempt as a unit (SC-D6), holders and process consumers bound to the proxy caller, `clientStreamCount` on every host, the JS init path split; the system session, `SessionInitParts` and `ownsProcessWork` deleted. | Rewritten for the proxy attempt and green: the P2c cases of `ControlSystemSessionTest`, `ClientRegistryConcurrencyTest` and `ClientRegistryTest` (a refusal for now is retried on a fresh attempt; a fence leaves a graph that serves reads and installs nothing; no thread blocks on the attempt; a stale waiter starts nothing). Deleted or rewritten with their subject: `SessionInitPartsWiringTest`, `AndroidSystemSessionWiringTest`, `SystemSessionRuntimeOwnerTest`, `ClientRegistryTest`'s `afterAFence…` case. iOS simulator suites; Android smoke gate and the two Android device checks of the track's §6. |
| SC4 | The rename. | Gate green; `scripts/check-agents-md-size.py` if a row names the type. |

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

1. **SC-Q1. Where a moved observer writes.** Through the proxy caller (recommended: one identity
   for all work no app asked for, and an observer that also executes an operation needs it
   anyway), or through `ProxyContext.saveData(source = null)` directly. SC0 makes both available;
   the first observer that writes, in SC1, settles it.
2. **SC-Q2. Naming the per-session part of `SyncObserver`** (SC-D4). Settle in SC2.
3. **SC-Q3. A session that saves after its scope ended.** Today such a save reaches a session
   registry that `destroy()` cleared, so it fires nothing. Store-wide, it fires the proxy's
   observers with a `Session` whose part has stopped answering. Recommended: the observer routes
   it to the engine's part, as session-end leftovers are. Confirm in SC2 with a test.
4. **SC-Q4. Ordering across sessions.** Each session's blocks stay in its save order; there is no
   order between sessions today either (separate consumers). Nothing here changes it; recorded so
   SC2 does not introduce one by accident.

---

## 8. Not addressed

- **Several processes over one store** (iOS route-1: each first-party app is its own process over
  the shared replica). Observers in one process never see another process's saves; a store-wide
  registry is store-wide per process. Unchanged by this doc.
- **Narrowing operation signatures** to `ProxyContext` (SC-D1): opportunistic, not a phase.
- **`TContext.components`**: `BackgroundScopeProvider` stays session-scoped (SC-D5); the rest of
  ADR 0008's "TContext A vs B" audit is untouched.
