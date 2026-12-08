# A save's HLC, taken when the save happens

**Status:** Proposed, design only. No code. Revised after review (2026-12-06).
**Date:** 2026-12-06
**Tree read:** `master` at `8f1bff041`. Every `file:line` below is from that tree.
**Origin:** the cross-part reorder recorded as a known gap in
[`core-session-proxy-context.md`](core-session-proxy-context.md) §13 ("A derived write and a user's
write to one row can be sealed out of order"), and the same-session instances SC2a closed by
hand-over ordering (§12).

Paths: `SSP/` is `services/sync/sync-service-proxy/src/commonMain/kotlin/org/tenshu/sync/proxy/`, `CC/` is
`platform/core-common/src/commonMain/kotlin/org/tenshu/core/common/`.

**Evidence marks.** **[V]** was read in code on the tree above. **[I]** is inferred from code that
was read, and no test or run confirms it. Every claim in §2, §3 and §5 carries one. A review read
the [V] claims against the code and agreed that §3.2 and §3.3 follow from it; they stay [I] until
the H0 tests produce them.

---

## 0. Summary

Today a row's last-writer-wins HLC is ticked on the emit consumer when the save is **sealed** into a
block, not when the save is **written**. Since SC2a there is one `SyncObserver` per proxy with one
part (queue plus consumer) per session and one for the engine, and nothing orders one part's seals
against another's. So two saves of one row can be sealed in the reverse of the order they were
written, and the older one then wins at every peer while this device keeps the newer one. That is a
silent, permanent divergence.

This doc proposes taking the stamp **inside the transaction that writes the row**, from the clock of
the realm the row belongs to, floored at everything the store already knows about the row (its last
local write, its last ingest, its tombstone), and carrying it in memory to the seal. The seal uses
the stamp it is handed instead of ticking, after checking the stamp still belongs to the realm it
seals into. Seal order then stops deciding LWW for stamped saves. A row with an unsealed save that
could not be stamped keeps today's seal-time ordering until that save is sealed (§2.7), because
mixing the two regimes on one row is itself a reorder. Deletes take their stamp the same way, inside
`deleteData`'s transaction (§2.8).

It changes **no stored row and no wire shape** (§2.4, §3): the stamp rides in-memory events, the
lane journal already stores a per-delta HLC, and the per-row floor reads rows that exist. Under the
recommended locked-save rule (§5.4 (b)) the relay learns nothing new worth an amendment beyond a
short T-T-07 note (§4).

Recommendation (§7): do it, in four phases, red tests first.

---

## 1. How a save reaches a block today

**[V]** The path, in order:

1. `ExecutionContext.saveData` (`CC/proxy/ExecutionContext.kt:718`) calls
   `observers.prepareSave(...)` (before the write, outside any transaction), then
   `database.saveData(toSave)` (the store takes and releases its own lock), then
   `observers.onDataSaved(...)` **after the lock is released** (`:744`). `deleteData` is different on
   purpose: it holds one transaction across the delete and its observers (`:778`).
2. `SyncObserver.onSaved` (`SSP/SyncObserver.kt:1303`) drops `SYNC_INGEST` and `DERIVED`, then
   `takeSave` (`:1069`) picks a part: the saving session's while it answers, else the engine's.
3. `SessionEmitter.take` (`:605`), under the part's `handOverLock`: if the realm is not enabled the
   save is **held** in `pendingSaves` as a `HeldSave(data, cleared)` (`:265`, in memory only);
   otherwise it is queued as `EmitEvent.Saved(data, laneId, cleared)` (`:205`). Neither carries a
   stamp. "Not enabled" covers a lock and the cold-start window before the keys are loaded.
4. The part's consumer (`:493`) runs `processSavedData` (`:2361`) or, for an open lane,
   `stageIntoLane` (`:797`).
5. **The stamp is taken here, on the consumer:**
   - a standalone block: `generateSyncBlock` ticks `clockFor(realm).tick()` (`:2741`), where
     `clockFor` (`:2697`) is the shared realm's own clock (`RealmRegistry.clockFor`,
     `SSP/RealmRegistry.kt:324`) or the personal `syncManager.hlcManager`; the same stamp goes to
     `TombstoneRegistry.recordEmittedWrite` (`:2742`);
   - a lane delta: `stageDelta` ticks `syncManager.hlcManager.tick()` (`:845`; lanes are personal
     only, `:837`), writes the `SyncDelta` with that HLC to the durable lane journal (`:864`), and
     keeps it in `lane.staged` keyed by `target|property`, **last staged wins** (`:871`);
   - a lane checkpoint: `sealBatch` (`:2331`) wraps the staged deltas in a `DeltaBatchPayload` and
     ticks a **fresh** HLC for the container's envelope (`:2341`); each delta keeps its own;
   - the journal replay (`:929`) coalesces by the same key, **last in journal order wins** (`:958`),
     and reseals each delta with the HLC it was journalled with.
6. Held saves go to the consumer at the unlock edge (`replayHeldSaves`, `:731`; `sealHeldSaves`,
   `:1166`), and an ended part's are handed over (`handOverSavesTo`, `:753`, through `adoptSave`,
   `:787`). Each is stamped when that consumer reaches it.

Two things already stamp at the moment of the action, not at a seal:

- **Tombstones [V].** An operation deletes the row (`deleteData`) and then calls
  `TombstoneEmitter.emit`, which ticks in `enqueueTombstone` (`:2542`) on the operation's thread,
  **after** the delete's transaction; `emitAll` likewise (`:2669`). The tick is always the
  **personal** clock, and the block is always stamped with the personal realm, even for a
  shared-realm entity: the tombstone queue drains to the personal relay only, a known gap the code
  records (`:2524`). `emitAt` (`:2478`) accepts a caller's authored stamp. Separately,
  `TombstoneRegistry.onDataDeleted` (`SSP/TombstoneRegistry.kt:380`) ticks `localEventHlc()`
  **inside** the delete's transaction for its in-memory short-circuit (`:416`).
- **The local-write record [V].** `TombstoneRegistry.recordSave` (`SSP/TombstoneRegistry.kt:210`),
  from `onDataSaved`, writes `LocalWriteMetadata(idHash, hlc)` with `localEventHlc()`, which
  production wires to `syncManager.hlcManager.tick()` (`SSP/SyncProxyInitialization.kt:429`). So
  every save of a syncable row is **already ticked once at save time**, into a local-only row, and
  ticked **again** at seal for the wire. Within one process the wire tick is the later of the two;
  across processes sharing a store (§5.2) nothing orders them.

The clock is `HLCManager` (`CC/util/HybridLogicalClockUtil.kt:96`): an in-process `AtomicReference`
CAS loop; `tick()` is `max(now, last)` with a counter, `update(remote)` folds a remote stamp in and
always returns a value above it, `seed` only raises. **[V]** No bound on how far a remote physical
time may be ahead. Ingest folds every accepted HLC into the realm's clock (`SyncProcessor.observe`,
`SSP/SyncProcessor.kt:229`), in the ingesting process only.

---

## 2. Where the stamp would be taken, and how it travels

### 2.1 Taken in the write's transaction, from the row's realm clock, floored at the row

**Where.** In `ExecutionContext.saveData`, the write becomes one `database.transaction { }` that
holds: the stamp, `database.saveData(toSave)`, and the `LocalWriteMetadata` record of that same
stamp. The observers' `onDataSaved` dispatch stays outside it, as now. The stamp is produced by a
lane-aware observer hook called inside the transaction (a new
`stampSave(data, origin, source): HybridLogicalClock?` on `LaneAwareDataObserver`; §6 Q1),
implemented by `SyncObserver`, and handed to its own `onDataSaved` in the `PreparedSave` token that
already carries `cleared` (`SSP/SyncObserver.kt:1448`).

**Why under the lock [I].** The lock is what orders two writes of one row. A stamp taken anywhere
after it is released (in `onDataSaved`, or at `takeSave`) can be taken in the reverse of write
order by two threads. `TombstoneRegistry`'s own comment on `savesInFlight` describes exactly this
gap for its record (`SSP/TombstoneRegistry.kt:158`), and works around it with an in-flight mark
rather than closing it.

**Which clock.** The realm the row routes to, resolved as the seal resolves it
(`routedRealm`, `SSP/SyncObserver.kt:2705`): a registered shared realm's own clock, else the
personal clock. ⚠⚠ Never the personal clock for a shared-realm row: the stamp goes on the wire, and
the personal device id must never appear in a shared realm's envelopes (threat model T-GR-05). Today
`LocalWriteMetadata` is ticked with the personal clock for every row (`SyncProxyInitialization.kt:429`);
that is harmless only because the record is local. Under this design the record and the wire stamp
are the same value, so the record moves to the realm clock too.

**Floored at the row.** The stamp is `clock.update(floor)` when a floor exists, else
`clock.tick()`, where `floor` is the highest of:

- the row's `LocalWriteMetadata.hlc` (its last local write, any process);
- the row's `SyncMetadata.hlc` (its last ingest, any process);
- its recorded tombstone (`tombstoneHlcFor`, `SSP/TombstoneRegistry.kt:489`, which includes the
  local short-circuit).

`update` always answers strictly above its argument, so a row's stamps rise strictly above every
version of it the store holds. ⚠⚠ `SyncMetadata` is load-bearing: within one process an ingest has
already raised the clock through `observe`, but on iOS route-1 the ingest may have run in **another**
process (§5.2), and after a restart the clock is not seeded until the tip path runs (§5.3). Without
it, a save of a row ingested at H can be stamped below H: every peer refuses it, and this device
refuses its own echo too (`SyncMetadata` is H), so the device keeps its value and nobody else ever
does. Cost: up to three point reads per save of a syncable row, inside a transaction the save opens
anyway; the record write that follows replaces the one `recordSave` makes today.

**`recordSave` stops ticking.** `TombstoneRegistry.recordSave` writes the carried stamp, never a
tick of its own. ⚠⚠ If it kept its post-write `localEventHlc()` tick while the wire stamp moved
into the transaction, `recordLocalWrite`'s highest-wins would leave `LocalWriteMetadata` **above**
the wire stamp: a peer edit stamped between the two would be accepted by every peer and refused
here, a new divergence. For an unstamped save (§2.7) it records nothing at write; the seal's
`recordEmittedWrite` records the seal tick, as today.

**When there is no stamp.** `SYNC_INGEST` / `DERIVED` origin (never emitted); no realm to route to
(not enabled, §5.4; a key naming an unregistered shared realm, `isUnroutable`); or a row with an
unsealed unstamped save (§2.7). The hook answers `null` and the seal ticks as today.

### 2.2 In the queued event

`EmitEvent.Saved` and `HeldSave` gain `stamp: HybridLogicalClock?`. Both are in-memory
(`Channel`s, `SSP/SyncObserver.kt:463`, `:480`), so this is not a stored or wire reshape (House
Rule 9 does not apply). `take`, `takeAfterEnd`, `replayHeldSaves`, `handOverSavesTo` and
`adoptSave` copy the field through; `undelivered` already keeps the whole event.

### 2.3 Through held saves

Under the recommended §5.4 (b), a save made while the realm is not enabled has no stamp, so a held
save carries one only in two narrow cases: a save after its session's end (`takeAfterEnd`, held
whatever the realm), and a lock landing in the milliseconds between the write and `take`. Each is
sealed with its carried stamp, late. Only under §5.4 (a) would locked saves in general carry write
stamps; the semantics change that brings is described there.

### 2.4 Through the lane journal

**[V]** `SyncDelta` already has a required `hlc` field (`services/sync/sync-service/.../SyncDelta.kt`), the journal
stores whole `SyncDelta`s, and the replay reseals with the stored HLC. So `stageDelta` uses the
carried stamp instead of `tick()` (`SSP/SyncObserver.kt:845`), and the journal row's **shape does
not change**; only the value it holds is earlier. No `SchemaMigration`, no version bump.

⚠ **Coalescing must keep the highest stamp, not the last arrival.** Both the live path
(`lane.staged[key] = delta`, `:871`) and the replay (`coalesced[key] = delta`, `:958`) keep the
last one in. Today that is the highest stamp by construction, because the stamp is ticked in the
order the consumer reaches them. With save-time stamps the arrival order is `onDataSaved` order,
which can differ from write order (§3.2), so both compare and keep the delta with the higher HLC,
whole (its value travels with its stamp). The live path's size bookkeeping
(`stagedSizes`, `stagedBytes`, `:870`) must follow the delta it keeps: a lower-stamped arrival that
is discarded must not overwrite the kept delta's size. The journal removal at checkpoint is by
`deltaId` and is unaffected.

The container's envelope HLC (`sealBatch`, `:2341`) stays a seal-time tick: it is a checkpoint
marker, and receivers merge each delta at its own HLC (`SyncProcessor.applyDeltaBatch`,
`SSP/SyncProcessor.kt:934`) **[V]**.

### 2.5 Through the content plane

**[I]** Unchanged. A manifest block is ticked when its bytes are emitted (`SSP/SyncObserver.kt:3876`)
and `FileContentManifestApplier` compares no HLC on the way in (the only HLC in it is a tick, `:236`).
The row that names the content is an ordinary save and gets its save-time stamp. The rule that
matters for content is queue order (a row is in the outbound queue before its bytes go,
`sealHeldSaves`' contract, `:1166`), and B4's adds-before-removes push ordering, which rides the
edge sidecar (`PendingBlockEdgeStore`), not the HLC. Neither moves.

### 2.6 One save, several blocks

`processSavedData` emits an entity block plus one block per `Syncable` property (`:2361`), each
ticked separately today. With one stamp per save they share it. **[I]** Harmless: the entity and each
property are compared under different keys on the receiver (`SyncMetadata` keyed by the row hash vs
`hash/propertyId`, `SSP/SyncProcessor.kt:1000`), so equal HLCs never meet. Only one production
property is `Syncable` (`File.Relation.Data`, `:1010`).

### 2.7 One row, two regimes: an unstamped save pins the row to seal order

⚠⚠ A stamped save of a row must never be sealed while an **unstamped** save of the same row,
written earlier, is still unsealed. Example: S1 is saved under a lock (no keys, so no stamp, and
`recordSave` notes it as unnamed and writes no `LocalWriteMetadata`); after the unlock S2 of the same
row is stamped t2; S1's held replay is then sealed with a seal tick t3 > t2. Peers keep S1, this
device S2. Today both are ticked at seal, in queue order, so S2 wins everywhere. The same holds for
every save in the cold-start window before the keys are loaded (`take` holds while `!isEnabled()`),
and for a save of an unroutable row.

**Rule.** `SyncObserver` keeps an in-memory count of **unsealed unstamped saves per row** (by the
hash of the `DataId`, which needs no keys), raised by the hook when it answers `null` for a
syncable, emittable save and lowered when the consumer has sealed that save (or dropped it as not
queued). While a row's count is above zero, the hook answers `null` for it too, so every later save
of that row is sealed at seal time behind the first, in queue order, exactly as today. Within one
process, in memory is enough: the held and queued saves it counts are in memory too, and a process
death loses both. A count that leaks (a save lost without being lowered) only keeps that row on
today's behaviour for the life of the process, the safe side. Within a part this is already
ordered; across parts it is today's ordering, no worse.

⚠⚠ **This rule does not yet close the cross-process case** (§6 Q7). The count is one
`SyncObserver`'s, and on iOS route-1 each app runs its own runtime over the shared store (§5.2). An
unstamped save held by process A is invisible to process B, whose count for the row is zero, so B
stamps a later save of that row; when A's held save is sealed with a seal tick, that tick is above
B's stamp and A's older value wins on every peer while the store keeps B's. A still-running sibling
keeps its queue and its count, so "a process death loses both" does not help.

**Alternative.** Stamp held saves at the unlock edge, in held order, inside one store transaction
that also opens stamping for new saves, so no later save can be stamped first. It covers the lock
case but not the unroutable row or a save handed over unstamped, so the count is still needed for
those; recorded, not recommended.

### 2.8 Deletes take their stamp in the delete's transaction

§3.3's fix needs the tombstone and the save on one ordered axis. Today they are not: the tombstone
is ticked after the delete's transaction, on the personal clock, unfloored (§1). Proposed, for a
**personal-realm** row: the stamp is taken inside `deleteData`'s transaction (which already runs its
observers in it, `ExecutionContext.kt:778`), from the personal clock, floored at the row's
`LocalWriteMetadata`, `SyncMetadata` and existing tombstone like a save. `TombstoneRegistry.onDataDeleted`
already ticks there for its short-circuit (`:416`); it records the floored stamp instead, and
`emit` for that row defaults to it through `emitAt`'s `authoredAt`. A delete then lands strictly
above every save of the row written before it, in any process, and a later save (floored at the
tombstone) strictly above the delete.

⚠ **Shared-realm rows are not fixed by this.** Their tombstones go to the personal relay stamped with
the personal realm (`:2524`, the known tombstone-plane gap); stamping them with the realm's clock
would put the realm-local device id on the personal stream, the T-GR-05 link the other way. Until
the tombstone plane routes per realm, a shared-realm row's save and delete stamps come from two
clocks and §3.3's ordering is not claimed for them.

### 2.9 The seal checks the stamp belongs to its realm

The realm is resolved at save time and again at seal (`routedRealm`). An owner adoption or a
"Forget this device" between the two can change the realm or the device id the seal stamps for, and
a carried stamp would then put the old realm's or old identity's node id on another realm's
envelope, a T-GR-05-style identity link. So the seal uses a carried stamp only if
`stamp.deviceId == clockFor(sealRealm).deviceId`; otherwise it ticks, as today, and logs. (The
supersession checks that refuse a block for a realm that is no longer current, `realmStillCurrent`,
run as today.)

### 2.10 The clock itself must be one per realm

`RealmRegistry.clockFor` (`SSP/RealmRegistry.kt:324`) answers the runtime's clock or, failing that,
`fallbackClocks.getOrPut(...)` on a plain `HashMap` (`:315`) with no lock. **[V]** Production
registers runtimes with a `clockFactory` (`SyncProxyInitialization.kt:544`), so `runtime.clock` is
set and the fallback is not reached there; tests and legacy wirings can reach it. Stamping from
arbitrary save threads would make an unsynchronised `getOrPut` able to mint two clocks for one
realm, and per-realm monotonicity would not hold. H1 guards it (under `runtimesLock`, or a `check`
that `runtime.clock` is set); nothing here claims monotonicity without that.

---

## 3. What a peer sees, and every place that relies on seal order

### What is on the wire **[V]**

- A standalone `SyncBlock` carries **one** HLC, in its envelope, bound into the payload's AEAD
  (`EnvelopeAuth.sealSyncBlock`, `sync-envelope-authentication.md` §3.2). The receiver merges at
  `block.hlc` (`applyDataBlockPayload`, `SSP/SyncProcessor.kt:904`).
- A `DeltaBatchPayload` carries one HLC per delta inside the ciphertext, plus the container's envelope
  HLC; the receiver merges each delta at its own.
- So the stamp is already on the wire per row in both shapes. This design changes the value, not the
  field. A peer on an older build compares exactly as before (`resolveConflictAndSave`, `:1027`;
  `isNewer` at `:1129`) and needs no lockstep.

What changes for a receiver, all **[I]**:

- A device's block HLCs are no longer monotone in push order. Nothing on the receiver assumes they
  are: merge is per row, `DeviceLastSeenRecorder` keeps the max (`DeviceLastSeenRecorder.kt:82`),
  and `HlcDivergenceTracker` reads signed tips, not blocks.
- A block may carry an HLC below the tip its device already published. The tip says what the device
  has *observed*; it never promised its later blocks would be above it.

### 3.1 The cross-part reorder (the §13 gap) **[V] mechanism, [I] reach**

Saves of one row on two parts (a user's edit on their session part, a `PlaceRoleInferencePass` role
or a `PlaceReconciler` label carry on the engine part) are stamped when each part's consumer reaches
them. The "derived" writers here are ordinary `USER`-origin saves through the proxy caller
(`PlaceReconciler.kt:223` saves with the default origin), not `WriteOrigin.DERIVED`, which is never
emitted. Closed: the stamp is taken under the write lock, so the later write has the higher stamp
whichever part seals first.

### 3.2 Two requests of one session, one row **[I], new**

SC-Q4 says "a session's saves keep their save order whichever request made them"
(`core-session-proxy-context.md` §12). They keep their **enqueue** order. Enqueue happens in
`onDataSaved`, after `saveData` released the store's lock (`ExecutionContext.kt:744`), so request A
can write v1, request B write v2, and B's `takeSave` run before A's. The consumer then seals v2
first and v1 second, v1 gets the higher HLC, peers keep v1 and this device keeps v2. The window is
the few instructions between the write and `takeSave`, so it is rare; no test produces it. Closed by
§2.1 plus the coalescing rule in §2.4.

### 3.3 A queued save, then a delete **[I], predates SC2a**

The tombstone is ticked when the operation emits it (§1). A save of the same row still queued on a
consumer is ticked later, at its seal. `generateSyncBlock` serialises the queued `Data`, never the
current row (`:2709`ff), and no delete path waits for the emit queue (of the `awaitEmitIdle`
callers, none is a delete). So save at t1, delete and tombstone at t2, seal at t3 > t2: every peer
applies the tombstone, then accepts the block as a recreate (`hlc > tombstone`, the documented
recreate rule at `SSP/SyncProcessor.kt:1041`). This device has deleted the row, but `recordEmittedWrite`
at the seal writes a fresh `LocalWriteMetadata` at t3 for the deleted row, and its own echo is
newer than its tombstone, so it recreates it too. The deleted row comes back everywhere.

**What closes it, and where.** With the save stamped in its write's transaction (§2.1) and the
delete stamped in the delete's, floored at the row (§2.8), the save is strictly below the tombstone
for a **personal-realm row** in one process. Across processes sharing a store it holds only once
§5.2's store lock is verified and §6 Q7 is answered. Not claimed: a shared-realm row (two clocks,
§2.8), and a save whose stamp was withheld by §2.7, which keeps today's seal-time behaviour and so
this defect, for that row, until its unstamped saves are sealed.

### 3.4 Held saves at the unlock edge **[V] mechanism**

Under §5.4 (b) nothing changes here: locked saves are unstamped, are sealed at the unlock as today,
and §2.7 keeps later saves of the same rows behind them. `sealHeldSaves`' barrier logic and "a row
before its bytes" are queue rules and stay.

The same-session and ended-session hand-over ordering (SC2a's `takeAfterEnd`, `handOverSavesTo`,
the part's listing rule, `core-session-proxy-context.md` §12) stops being load-bearing for LWW for
stamped saves, and stays load-bearing for unstamped ones (§2.7). It **stays**: it also keeps queue
order (content after rows, waits meaning "sealed").

### 3.5 Tombstones vs late saves, in general

Covered by §3.3 for personal-realm rows. Two related rules keep working, **[V]** read:

- `supersedes` (`SSP/SyncProcessor.kt:348`) compares an inbound tombstone with the higher of
  `SyncMetadata` and `LocalWriteMetadata`. Under this design `LocalWriteMetadata` is the stamp that
  went on the wire (§2.1), so the device compares what its peers compare.
- `recordEmittedWrite` (`SSP/TombstoneRegistry.kt:315`) exists so an own echo never reads as newer
  than the last local write. For a stamped save it records nothing new (highest wins); for an
  unstamped save (§2.7) it is still the only record of the wire stamp, so it **stays**, and its KDoc
  is rewritten to say which saves it serves. Its documented exception
  (`SyncProcessorOwnEchoTest.aQueuedWriteOverwrittenByAnIngest_stillConvergesFromItsEcho`) changes
  outcome for a stamped save: a queued write overwritten by a **newer** ingest now loses everywhere
  and the device keeps the ingest; one overwritten by an **older** ingest was already refused by the
  ingest's own `isNewer` check, because `LocalWriteMetadata` holds the save stamp. Both converge. That
  test is rewritten for the stamped case and kept as it is for the unstamped one.

### 3.6 The strand pass **[V]**

`StrandDecision.of` (`SSP/StrandApply.kt:60`) compares the row's `LocalWriteMetadata` stamp with its
tombstone and keeps a row whose save is in flight (`saveInFlight`) or was written unnamed. With the
stamp written in the row's transaction, the stamp/row gap that `savesInFlight` covers is gone for the
stamp; the mark still covers the index entry, so it stays. For a stamped row the pass's comparison
becomes the same one a peer made, which is what `sync-stranded-row-recovery.md` §1 wants.

### 3.7 The rekey drain **[V]**

`SharedRealmGrantManager.drainOwnEmitters` waits for queued saves to be sealed before a rotation, so
none is sealed under the new key. That is about **keys**, which stay bound at seal. A realm's clock
does not change at a rotation, so a carried stamp is valid either side, and §2.9's device-id check
still passes. Unchanged. Open: whether the T-GR-02 re-seal of rows queued across another device's
rotation should keep the original stamp (§6 Q4).

---

## 4. Relay and threat model

**House Rule 1.** The relay still sees ciphertext only. **[V]** It reads `block.hlc` today for
tombstone GC: once every device has acknowledged a tombstone and the retention window has passed,
it drops the bodies of the target's blocks whose HLC **physical time** is below the tombstone's
physical time (`SyncMailbox.kt:417`; the backend truth for storage is
[`sync-relay-persistence.md`](sync-relay-persistence.md)). **[I]** A block stamped earlier is dropped
by that rule only when its physical time is below a tombstone's, which is when it would lose on
every device anyway, except for a block in the tombstone's own millisecond, which the physical-time
comparison keeps, as it does today. No relay change, no `RELAY_PROTOCOL_VERSION` bump.

**House Rule 2.** No asset (A1 to A4, A9) and no envelope shape changes. What the relay learns: under
§5.4 (b) an envelope HLC's physical time moves from seal time to write time, which for a stamped
save is milliseconds earlier (the queue lag), and for the two held cases of §2.3 at most a session's
teardown earlier. That is a negligible T-T-07 delta; the amendment in H2 is a short note saying so,
and that T-GR-05 is preserved by §2.1's realm-clock rule and §2.9's check. ⚠ Under §5.4 (a) it is
not negligible: a save held under a lock would carry its write time, so the relay would learn that
the user edited at 02:00 while the device was locked where today it learns 08:00. That sharper
T-T-07 amendment belongs to the (a) follow-up, if it is ever taken.

---

## 5. Clock semantics

### 5.1 Across a lock and unlock **[V]**

`SyncManagerImpl.hlcManager` (`SSP/SyncManagerImpl.kt:142`) is one `HLCManager` per device id, held
across a lock; a new device id (after "Forget this device") gets a successor seeded from it. So a
process's stamps rise across a lock. Ingest while unlocked `update`s it.

### 5.2 Across processes sharing a store (iOS route-1) **[V] setup, unverified consequence**

On iOS route-1 the first-party apps each run an in-process runtime over one shared replica, under
Control's one device id (`ios-first-party-route-1-migration.md`, `ios-shared-store-sqlite.md` §5.4).
Each process has its **own** `HLCManager` with the **same** device id, and ingest raises only the
ingesting process's clock; the durable watermark raises a process clock only on the tip path
(`SyncScheduler.mergedHlc`, `SyncScheduler.kt:2920`), and only after the store's history is pulled.
So two processes can mint the same `(physical, counter, deviceId)`, or a lagging one can stamp a later
write of a row below another process's earlier write or ingest of it. Seal-time stamping has the same
hole today.

The per-row floor (§2.1) is meant to close it for one row, and holds only if **the floor read, the
stamp and the record write happen in one outermost store access that is a cross-process write lock**.
That is what the shared SQLite replica's write transaction is designed to be (`BEGIN IMMEDIATE`,
`ios-shared-store-sqlite.md`). Which iOS store is live depends on the build: the SQLite replica is
switched on for debug binaries and the dev lab (that doc's Q62), the file store elsewhere, and this
doc did not check whether the file store's transaction is cross-process. So the cross-process claim
is **unverified** until an iOS test (`iosTestCheck`) runs two processes, or two store handles with
their own `HLCManager`s, against the live store kind. A JVM fixture with two `HLCManager`s over one
in-process store proves the floor's arithmetic, not the lock. Across rows, two processes' stamps
stay unordered, which LWW does not need.

### 5.3 A wall clock that steps backwards, and a restart **[V]**

`tick()` never goes below the clock's last value within a process. A restarted process starts at
`(0,0)` and is not seeded until the tip path runs, so its first stamps follow the wall clock; the
floor (with `SyncMetadata`) keeps each row's stamps above every version of it the store holds.

### 5.4 A save while the realm key is missing **[I]**

While locked, and in the cold-start window before the keys load, the row's realm may be unknown
(`routedRealm` reads registry state the lock clears) and `wireIdFor` answers `null`, which is why
`recordSave` today notes the save as "unnamed" and writes no `LocalWriteMetadata`
(`SSP/TombstoneRegistry.kt:219`). Two options:

- **(a) Stamp with the personal clock when the row's realm is the personal one**, which needs only the
  `DataId`'s namespace (not the keys) and a device id. The floor reads key by the wire name, which
  needs keys, so the floor would be skipped. And a held save would then be ordered by when the user
  made it, not by the unlock: today a save made under a lock is stamped at the unlock, after this
  device has ingested what peers did meanwhile, so it beats every concurrent peer edit; under (a) an
  edit made locked can lose to a peer's later edit where today it always wins. A user-visible
  behaviour change, and the sharper T-T-07 delta of §4.
- **(b) No stamp while not enabled**: the save falls back to seal time, as today, and §2.7 keeps the
  row's later saves behind it.

Recommended: **(b)**. Every defect in §3 is closed for saves made while enabled, and nothing about
locked saves changes. (a) is a follow-up with its own decision (Q5). Whether `currentDeviceId` is
readable under a lock was not checked.

### 5.5 Skew **[V]**

`HLCManager.update` accepts any remote physical time; there is no maximum-drift guard. This design
neither adds nor needs one: it moves a stamp earlier by the seal delay, never later. A peer with a
fast clock wins LWW today and still does.

---

## 6. Open questions

- **Q1. Which hook.** A new `stampSave` called inside the write's transaction, or `prepareSave` moved
  inside it. Moving `prepareSave` holds the store lock across every lane-aware observer's prepare
  (today `SyncObserver`'s cleared-content read and `TombstoneRegistry`'s in-flight mark); a separate
  hook keeps the locked section to the floor reads, the tick and one write. Recommended: the separate
  hook. Both need a check against the iOS replica's `HOLD_MAX`.
- **Q2. Engine part vs session part for derived writes.** §13 also offered "seal a derived write on
  the part of the session it came from". Not needed once stamps are taken at write; recorded so
  nobody builds both.
- **Q3. `recordEmittedWrite`.** Stays (§3.5): unstamped saves still need it.
- **Q4. The T-GR-02 re-seal.** Rows re-sealed after another device's rotation: carried stamp or a new
  one. Not read in code here.
- **Q5. §5.4 (a)**, stamps under a lock: a product decision, because it changes who wins.
- **Q6. Shared-realm tombstones** (§2.8): fixed only when the tombstone plane routes per realm.
- **Q7. The unstamped-save rule across processes** (§2.7), owed by the phase that ships it (H1/H2).
  *What breaks:* on a host where several processes run their own runtime over one store (iOS route-1
  today; Android and desktop run one runtime per store, through Control, so they do not have this
  case **[I]**), a save held unstamped in one process (locked, cold-start key window, unroutable row) does
  not stop a sibling from stamping a later save of the same row, and the held save then wins at
  peers by its later seal tick. *Candidate answers:*
  1. **Coordinate the pending state through the store**: the count lives in the shared store (a
     per-row marker row written in the save's transaction and cleared in the seal's), so every
     process's hook reads it under the same write lock as the floor. Costs a write per unstamped
     save and a clear per seal, and a marker left by a process that died must be recognised as stale
     (it names the writing process and its launch, and a marker from a process that is gone is
     dropped, since its held save died with it).
  2. **Keep the row on seal-time ordering until pending saves are drained**, by a store-wide signal
     instead of a per-row one: while any process holds unstamped saves (e.g. it has not finished its
     unlock edge), every process answers `null` for every save. Simpler, coarser: one locked process
     turns stamping off for all of them.
  3. **No stamping on such hosts until the processes share one runtime**: route-1 apps fall back to
     seal time entirely, so §3.1 to §3.3 stay open on iOS route-1. The cheapest, and honest about
     what the floor's cross-process claim already lacks (§5.2).
  *Test the phase must have:* two processes (or two app targets) over one shared SQLite replica on
  the iOS simulator, through `iosTestCheck` or `scripts/ios-smoke.sh`: process A saves a row while
  locked, process B saves the same row unlocked, A unlocks and seals; the second device must hold
  B's value. A JVM fixture with two `SyncObserver`s over one in-process store can pin the logic of
  answer 1 or 2, not the cross-process lock.

---

## 7. Alternatives and recommendation

| | Closes §3.1 | §3.2 | §3.3 | iOS rows (§5.2) | Reshape | Cost |
|---|---|---|---|---|---|---|
| **A. Stamp at write (this doc)** | yes | yes | personal-realm rows | not yet: needs §5.2's lock verified and Q7 answered | none | up to three point reads per save in a transaction it opens anyway; a per-row count |
| B. Keep seal-time; serialise parts per row (a row queued on part Q sends its next save to Q) | yes | no | no | no | none | a row→part map with its own lifetime and hand-over rules, on the hot path |
| C. Stamp at enqueue (`takeSave`) | yes | no | partly | no | none | as A, minus the lock; leaves the §3.2 race |
| D. Seal a derived write on its originator's part (§13's second idea) | PlaceRole/label only | no | no | no | none | each derived writer must know its source session |
| E. Per-row sequence numbers on the wire | yes | yes | yes | yes | **wire reshape**: a new `SyncDelta`/envelope field, House Rule 9 bump and migration, threat-model amendment | high, and LWW across devices still needs the HLC |

B and D patch the instance that was found and leave its siblings; B also adds exactly the kind of
cross-part ordering state SC2a spent a review round getting right. C is A without the lock and keeps
§3.2. E buys nothing A does not, at the cost of a reshape. **Recommendation: A**, with §5.4 (b).

### Phases

**H0. Red tests, no production change.** Each asserts the second device's outcome and fails on
`master`:
- §3.1: two parts, one row: a session's save of a `PlaceRole` and a proxy-caller save of the same row,
  the session part's consumer held back by a seam, the engine part sealing first; the later write's
  value must win at a second device (`SyncObserverSessionPartsTest` style, two-device fixture);
- §3.2: two requests of one session, a seam between `database.saveData` and `onDataSaved` (in the
  spirit of SC2a's `betweenPartEndSteps`) lets the second request's enqueue overtake the first's;
- §3.3: a personal-realm row saved, then deleted with the save still queued (consumer held), then
  released; the row must stay deleted on both devices.

Each red test is written against the outcome, so it stays red until H2. Tests that are green on
`master` and must stay green (regression pins for the regimes this design must not break):
- §2.7, the lock: S1 saved locked, unlock, S2 of the same row; S2 must win on both devices;
- §2.7, the cold-start key window: the same with S1 saved before the keys load;
- §5.4 (b): a locked save still beats a peer edit ingested during the lock (today's behaviour).

**H1. Take and carry the stamp; nothing seals with it yet.** The transaction in `saveData` and in
`deleteData`'s observers, the hook, the realm clock, the floor (all three rows), the per-row
unstamped count, `LocalWriteMetadata` written with the carried stamp, `recordSave`'s own tick removed,
`stamp` on `EmitEvent.Saved` and `HeldSave` through every hand-over, the `clockFor` fallback guarded.
Tests, each with its own assertion on the **stamps** (not on a second device, which stays red until
H2):
- stamps of one row rise in write order across two requests whose enqueues are reordered by the §3.2
  seam; mutation: the stamp taken after the transaction turns it red;
- the floor: a row ingested at H (the `SyncMetadata` row written, this process's clock **not**
  raised, standing in for another process's ingest or a restart) is stamped above H; mutation:
  `SyncMetadata` left out of the floor turns it red; likewise for the tombstone;
- two `HLCManager`s sharing a device id over one store: alternating saves of one row rise strictly;
  this proves the arithmetic only (§5.2);
- `LocalWriteMetadata` equals the carried stamp after a save; mutation: an extra post-transaction
  `localEventHlc()` tick turns it red;
- a delete's stamp is above the row's last save stamp and a later save's above the delete's
  (personal realm); a shared-realm row's tombstone stays on the personal clock (§2.8);
- a shared-realm row's stamp carries the realm device id, never the personal one (T-GR-05);
- a row with an unsealed unstamped save gets no stamp for its next save, and gets one again once
  that save is sealed; mutation: the count never consulted turns the §2.7 pins red after H2;
- `StrandApplyTest` and `TombstoneIndexBackfillTest` unchanged.
- iOS: the §5.2 cross-process floor in `iosTestCheck` against the live store kind, or §5.2 stays
  marked unverified in the as-built.

**H2. Seal with the carried stamp.** `generateSyncBlock` and `stageDelta` take it (an `authoredAt`
like `enqueueTombstone`'s); `emit` defaults to the delete's recorded stamp; both coalescing sites keep
the highest HLC and the kept delta's size (§2.4); the seal's device-id check (§2.9); the short T-T-07
note. H0's three tests go green, H0's pins stay green. Rewritten:
`SyncProcessorOwnEchoTest.aQueuedWriteOverwrittenByAnIngest_stillConvergesFromItsEcho` (stamped case
converges to the newer ingest; the unstamped case kept) and the `recordEmittedWrite` KDoc. New: a
stamp whose device id no longer matches the seal realm's clock (owner adoption, "Forget this device"
between save and seal) is replaced by a tick. Mutations: seal ignoring the carried stamp (H0 red),
coalescing last-in (a lane test with two out-of-order arrivals red), the size bookkeeping following
the last arrival (a lane cap test red), the device-id check removed (its test red). Run the full gate
and the Android smoke gate (House Rule 8 does not strictly apply, no `androidMain` change, but this
is the sync hot path).

**H3. Docs.** `core-session-proxy-context.md` §13's gap marked closed with a pointer here; SC-Q4's
sentence corrected (enqueue order, §3.2); `sync-stranded-row-recovery.md` notes the stamp is the wire
stamp for stamped saves. §5.4 (a) only if the maintainer decides Q5.

---

## 8. Not verified

Nothing here was run. The three defects in §3.1 to §3.3 are read from code and no test produces them
yet (H0 is that test). Not read: the T-GR-02 re-seal path, `currentDeviceId` under a lock, whether
the iOS file store's transaction is cross-process, and the iOS replica's transaction mapping beyond
what `ios-shared-store-sqlite.md` states.
