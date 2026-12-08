# Stranded rows: running the tombstone rule that was never run

**Status:** Built, first version, revised after review (2026-11-27). `StrandApply` deletes
stranded rows of an **allow-list of leaf types** that pass the strand test, indexes the listed rows
that win, and counts the rest. It runs on **desktop and Android only**. **Not in this build:**
files, folders and every type off the list (§2 is unbuilt), iOS, running totals in the marker row,
the diagnostics-ring copy of the closing line, and the two-device system test of §6. Run once
by hand on real desktop stores (§0.2). §0.1 records what the build decided; where it differs from a section below, §0.1
is what the code does.
**Date:** 2026-11-27
**Source of truth for the problem:** `docs/tech-debt.md`, *"A tombstone for a row saved through an
app's session deleted nothing"*; `docs/sync/design.md` §2.6, *"Rows the index never held"*.

Paths are relative to the repository root. `SSP/` abbreviates
`services/sync/sync-service-proxy/src/commonMain/kotlin/org/tenshu/sync/proxy/`, `FSP/` abbreviates
`services/file/file-service-proxy/src/commonMain/kotlin/org/tenshu/file/`. Every `file:line` was read on
2026-11-27; a claim marked **unverified** was not read in code.

## 0. Summary

This is not a new problem class. A delete is a tombstone, and one rule decides it: a tombstone
removes a row when it is not older than the row's last write, otherwise the row wins as a
re-creation (`SSP/SyncProcessor.kt:330-373`). A **stranded row** is a row for which that rule was
never run, because the tombstone's target did not resolve (`SSP/SyncProcessor.kt:320`). The
tombstone itself was recorded (`PersistedTombstone`). The repair is to run the rule now, wherever
its inputs can be trusted and the delete is known to stay with its row.

- **One pass, `StrandApply`, with its own marker.** Every unindexed row with a recorded tombstone
  that passes the strand test (§1) is deleted locally, with no new tombstone, **if its type is on the
  allow-list** (§0.1). The original design said "all non-folder types"; the build narrowed it.
- **Files and folders** are left exactly as they are (§2 was the design for empty folders and is
  not built).
- **Everything else is left alone and counted** (§3): one closing line with counts per type id.
- **One accepted cost** (§1.3): an edit that never produced a block is lost with its row.
- No new operation, no Control screen, no stored schema, no version bump, no wire change.

## 0.1 As built

Code: `SSP/StrandApply.kt` (the pass, `StrandDecision`, `StrandApplyTypes`), `StrandApplyTest`,
`StrandApplyTypesTest` (`:system-test-utils`). Wired in `initSyncService` beside the index
backfill, runtime-building session only.

- ⚠⚠ **Eligibility is a default-deny allow-list of stored type ids** (`StrandApplyTypes.ELIGIBLE`),
  not "every non-folder type". A delete can do far more than remove its row:
  `SharedRealmEndObserver` ends a whole shared realm on an ingested delete of a membership or a
  member authority key, both `Syncable` and keyed by a bare realm id. A deny-list cannot be shown
  complete, so a type is listed only when every `beforeDataDeleted` / `onDataDeleted` that reacts
  to it has been read and found confined to the row, and no other row type hangs off it. Listed:
  `tenshu/mail/outboxEntry`, `tenshu/photo/trashedPhoto`, `tenshu/photo/edit`,
  `tenshu/health/workout`, `tenshu/health/importRun`, `tenshu/notifications/notification` and its
  seven concrete kinds.
  Left off, with the reason:
  - `tenshu/mail/attachment`, `tenshu/photo/albumEntry`, `tenshu/contact/contactSource`,
    `tenshu/calendar/eventOverride`, `tenshu/calendar/reminderState`: nothing reacts to their own
    delete, but their tombstone comes from the parent's delete, and the parent is stranded with
    them and not listed. Removing the child alone half-applies the delete: a dismissed reminder can
    alert again, a moved occurrence goes back to its base time, a contact loses its sources and
    then its photo, an album is emptied, a message no longer has the attachments it counts.
  - `tenshu/file`: its delete removes the file's `FileModification` rows, notes the path for
    plaintext collection (`IngestedDeleteRecorder`), and dirties `ShareReconciler`, whose next pass
    can remove the file from a shared folder for every member. `tenshu/file/folder`: the cascade.
  - Album, person, event, reminder, mail message, routine: other rows refer to them and may have
    been added since the tombstone.
  - Everything else: not read.
  A row off the list is counted `notListed` and is neither deleted nor indexed.
- **The `File.LastModifiedAt` narrowing and the folder checks are not in the code**: with no file
  type listed they had nothing to act on.
- **Condition 4, "nothing queued for the row".** No new accessor on `SyncObserver`. Three parts:
  1. *A save is marked from before its write until it is recorded.* `ExecutionContext.saveData`
     writes the row, releases the lock, then tells its observers, so a pass could read the new row
     with the old stamp. `TombstoneRegistry` is now a `LaneAwareDataObserver`: its `prepareSave`
     runs on the saving thread before the write, for every origin, and marks the row; the mark is
     cleared in the transaction that records the save. The pass reads `saveInFlight` in the
     transaction it deletes in. `saveData` is the only place the observer registry is dispatched
     from, so this covers every save that reaches an observer at all; a write made straight on the
     `Database` reaches none and is not a user edit. A save that throws leaves its mark, which only
     keeps a row; past 4 096 marks the pass refuses.
  2. *A save recorded without realm keys is remembered* (`savedUnnamed`, in memory, capped at
     4 096, the pass refusing past it): it could be neither stamped nor indexed, and its write sits
     in a held-saves queue nothing outside the observer can read. Kept for the life of the process.
  3. *Every live session's emit consumer is idle*: `awaitEmitIdle()` on the engine's part and on
     each session's part of the one `SyncObserver` (`SyncObserver.everyPartIsIdle`), each on its own
     scope, all under one second; a session that does not answer refuses the page.
- ⚠⚠ **All of that is per process, so the pass is off on iOS**, where the first-party apps are
  sibling processes over one shared store (`control-shared-proxy` iosMain builds its
  `SyncEngineHolder` with `strandApplyEnabled = false`). Desktop and Android open the store from
  one place each (`control-shared-proxy`'s platform module); no second opener was found by reading.
- **Kill switch:** `SyncEngineHolder.strandApplyEnabled`. ⚠ Build-time: read when an engine is
  built, with no setting behind it. A wiring with no holder never runs the pass.
- **Caught-up signal:** `SyncScheduler.storeHistoryPulled()`, as §4.1 names it.
- **A save made while sync is paused is not a member of the accepted-cost class.** The pause gate
  stops the scheduler's tick and the content plane (`SSP/SyncScheduler.kt:1038`); `SyncObserver.onSaved`
  asks only whether the realm is enabled (`SSP/SyncObserver.kt:616`), so a paused save still
  produces its block and its stamp.
- **The app sessions' observers did hold the registry before the fix**, so a stranded row is
  stamped by its own emit: `StrandApplyTest`'s fixture asserts it for every row it strands.
- **The delete** is `deleteData(row, origin = SYNC_INGEST)` on the runtime's context, in the same
  transaction as the reads it rests on. Afterwards the tombstone is still recorded with no local
  marker above it, the stamp is gone, and the row's own older block is refused if served again.
- **A pass that could not name a row stores nothing**, counted per row, so a realm that locks and
  opens again inside one pass cannot carry the position past rows it skipped.
- **Marker and counts.** The reserved row holds the position only. Per-type counts live in memory,
  so the closing line (a `println`) covers the passes of the process that finished the walk.
- **A key with any realm namespace is never eligible**, registered realm or not.

- **One engine per process runs the pass.** An engine rebuilt after an app's session that built
  it ended would have a new registry and a new list of session observers, while the sessions that
  outlived it keep the old ones, so neither could be asked about their saves. No engine is rebuilt
  that way any more: a dead engine is replaced only when a system session built it, before any
  client session exists (`sync-runtime-process-owner.md` §16.1), so each engine a holder publishes
  installs the pass when the host allows it.
- **Deletes made in a pass that then refuses are not in the closing line's `applied`.** The pass
  stores no position and adds no totals, and the next pass no longer sees the rows it removed.

## 0.2 The run on real stores (2026-11-27)

One user on two desktop Controls and a second user on a third, against the local stack
(`scripts/local-commerce-stack.sh`), each Control with its own data root.

1. **On builds from before the tombstone fix**: Alice signs up on device one, device two joins by
   pairing, Bob signs up, and the two exchange a contact invitation. Alice sends Bob a message
   from device two, which has no account session.
2. Device two is refused by the mail server (`401`). Device one delivers the message five seconds
   later and drops its outbox entry. Device two keeps posting the same delivered message every
   minute: its entry is stranded, as in `mail-private-email-service.md` §3.9.
3. **Both of Alice's Controls are restarted on current master**, over the same stores.
4. Device two, first sync cycle:
   `TombstoneIndexBackfill: walk complete — examined=17 indexed=1 unstamped=1 …; 1 rows have a recorded delete that was not applied`,
   then
   `StrandApply: walk complete — examined=17 applied=1 … — tenshu/mail/outboxEntry: examined=1 applied=1`.
   One `MailSyncTick -> send=not-signed-in` is logged before the pass and none in the 150 seconds
   after it; the mail server sees no further post.
5. Device one, which held no strand: `StrandApply: walk complete — examined=15 applied=0`.

⚠ What this shows and does not: one listed type, on a store a few minutes old with 17 syncable
rows, on desktop. Android, a large store, the other listed types and every refusal path are still
covered by tests alone.

## 1. The strand test

**Conclusion: five conditions, read in one transaction per row. A row that passes is deleted. The
test is as strict for a mail outbox entry as for a photo; no type gets a looser one.**

### 1.1 The conditions

1. The row is unindexed (`resolveDataId(wireName) == null`, `SSP/TombstoneRegistry.kt:566`) and a
   tombstone T is recorded for it (`recordedTombstoneHlc`, `SSP/TombstoneRegistry.kt:434`).
2. **No `SyncMetadata` row exists for it** (the point read at `SSP/TombstoneRegistry.kt:233`).
3. A `LocalWriteMetadata` stamp exists (`localWriteHlc`, `SSP/TombstoneRegistry.kt:276`) and is not
   newer than T.
4. Nothing is queued for the row: no pending block, no held lane delta, no deferred content emit,
   and the emit consumer of every session is idle.
5. The store has pulled its realm's history (§4.1).

Never eligible, whatever the test says: `DeviceRecord` and `MembershipRecord` (append-only, as in
`SSP/SyncProcessor.kt:321-325`), and any row whose key carries a shared-realm namespace. Tombstones
travel on the personal stream only (`SSP/SyncProcessor.kt:261-262`), so a shared-realm row cannot
be stranded by this defect, and the index walk already shows how to recognise one
(`SSP/TombstoneIndexBackfill.kt:221-225`).

### 1.2 Why each condition is there

- **(2) excludes R4.** An ingested save runs on the system session, which the registry always
  observed, so an ingested row was always indexed. The only code that removes an index entry is
  `onDataDeleted` (`SSP/TombstoneRegistry.kt:286-298`), and it leaves `SyncMetadata` in place. One
  delete of `SyncMetadata` does exist: `DataIdMigrator.sweepSyncMetadata`
  (`services/sync/sync-service-common/.../DataIdMigrator.kt:292-293`, `:376`). ⚠ It is inert here only because
  it keys by the local hash while the record is keyed by the wire name; given the right key it
  would remove a migrated row's record and this condition would stop holding for it. So an unindexed row *with* `SyncMetadata` was ingested, deleted, and created again
  through an unobserved session. That is exactly the row `recordEmittedWrite` refuses to stamp
  (`SSP/TombstoneRegistry.kt:226-229`), so its recorded age is its first life's. It fails and is
  kept.
- **(3) is the ordinary comparison**, with "no version" read as *unknown* and never as *older*.
  For a row that was never ingested the stamp is trustworthy: `SyncObserver` calls
  `recordEmittedWrite` for every entity-level block or delta it emits (`SSP/SyncObserver.kt:1536`,
  `:2085`), and with no ingest on record the call always stamps. An app session's `SyncObserver` did hold the
  registry before the fix (§0.1).
- **(4) closes the gap between a save and its stamp.** Since the registry observes every session
  it stamps at the save (`recordSave`), and the in-flight mark covers the instant between the
  write and that record; the wait for idle emit consumers is the second line. Before the fix the
  stamp was written on the emit consumer, after the save, which is where the routes of §1.3 come
  from. ⚠ `TombstoneEmitterHolder` holds one session's observer
  (`docs/tech-debt.md`, *"One sync runtime, one session per app"*), so "idle" must be asked of
  every session's observer, not of the holder. §0.1 has the mechanism that was built.
- **A property-only write does not stamp the row** (`SSP/SyncObserver.kt:1536`,
  `if (propertyId == null)`). That is not a new hazard: the ordinary rule compares entity-level
  versions too, so a tombstone applied on time would have removed the same row.

### 1.3 The accepted cost

**What is lost:** an edit made after T, in an **earlier process**, that never reached
`recordEmittedWrite`. The row's stamp then still reads a write before T and it passes the test.
Nothing of that process is left to ask. Known routes:

- a save in the cold-start window before the realm's keys are loaded, or in a lock window, held by
  an observer and never replayed before the process ended;
- a realm locked between the save and the emit consumer reaching it, so the block was dropped as
  not queued;
- a serialise or encrypt failure before the stamp;
- a process killed with saves still in the in-memory emit channel;
- a stamp left over from a previous life of the row: before the fix a delete through an app
  session never ran `onDataDeleted`, so `LocalWriteMetadata` survived, and a re-creation that did
  not emit reads as that older write.

A save made while sync is paused is not a member (§0.1).
**Where:** on the one device that still holds the row. Every other device deleted it at T.
**Accepted** by the maintainer, given an exposure window of about a month. ⚠ The list is of routes
found, not a proof there are no others: a re-created row is not exhaustively "emitted, once
ingested, or unstamped".

One cheap narrowing was recommended for `File` rows (not built: no file type is listed), where the loss is largest: keep the row when
its own `LastModifiedAt` is later than T's physical time. It can only turn a delete into a keep.
**Unverified:** that every op that changes a file sets it (`MoveFile` does,
`FSP/impl/MoveFileImplementation.kt:392`).

## 2. Folders

> **Not built.** The first build never deletes a folder (§0.1). This section stays as the design
> for a later one.

**Conclusion: "no member rows" is not enough. A stranded folder is removed only when no `File` row
anywhere has a path under it, and its member list is empty at the moment of the delete. Any folder
that fails either check is left unindexed and inert.**

- **The cascade runs on every folder delete.** `DeletedFolderSubtreeReaper.onDataDeleted` fires for
  any delete of a `File`-typed id, whatever the origin (`FSP/proxy/FileServiceProxyInitialization.kt:244`).
  With a deletion point on record, which a stranded folder has by definition, it reaps every member
  whose version is at or below T **or null** (`:278-290`). That is R1. A member newer than T is
  kept, orphaned, and the orphan sweep is re-armed to tombstone it for the whole realm
  (`:296-300`, `FSP/proxy/OrphanedFileSweeper.kt:162-176`). That is R2.
- **With an empty member list the reaper does nothing.** It reads the list, finds it empty and
  returns before judging or re-arming anything (`:263-269`).
- **But a row can lie under a folder without being in its list.** Membership is an array kept by
  the relation maintainer from each child's own path
  (`services/file/file-service-common/.../file/common/FileRelationMembership.kt:46-62`), and rows outside it are
  a measured fact: the orphan sweep exists because the reaper "degrades to descendants not reaped"
  (`FSP/proxy/OrphanedFileSweeper.kt:26-35`). Such a row is not an orphan while the folder stands.
  Deleting the folder makes it one, and the next re-arm of the sweep deletes it realm-wide.
- **So the test is by path, and it costs one extra scan.** The store has no path index, but the
  pass already pages every `File` and `Folder` row, and a row's path is the scanned entry's first
  field, readable without loading the row (`FSP/proxy/OrphanedFileSweeper.kt:242-245`). The pass
  therefore works in two steps for the file family:
  1. In the main walk a stranded folder that passes the strand test and has an empty list is only
     noted, by path, in memory (capped at 64; beyond that the rest are counted and left).
  2. Only if any were noted, one more bounded scan of the two file type ids drops every noted path
     that is a proper prefix of some row's path. The survivors are deleted, each in a transaction
     that re-reads the strand test and the member list.
- **The window between scan and delete** is covered by the list: a child saved in between goes
  through the relation maintainer and appears in the list the delete re-reads. **Unverified:** that
  the maintainer runs for a save from every session.
- A restart during step 2 forgets the notes. The marker is not written until step 2 ends, so the
  file family is walked again. Rows already removed are gone, so the repeat is cheap.
- A stranded folder that contains only another stranded empty folder is not removed in the same
  run: its list is not empty. It is counted and left.

## 3. What is left alone, and how it heals

**Conclusion: three groups stay exactly as today, unindexed and inert, and each is counted. One
group is indexed, because for it the rule's answer is "the row wins".**

| Group | Why kept | How it stops being stranded |
|---|---|---|
| Folder with anything under it | §2 | Deleting it in Drive is a fresh delete with a new tombstone and the ordinary cascade. Renaming or moving it re-saves the subtree above T |
| Once ingested (`SyncMetadata` present) | age is its first life's | Any save through any session indexes it with a stamp above T (`SSP/TombstoneRegistry.kt:143-183`) |
| No recorded write | age unknown | The same: its first save |
| Stamp newer than T, non-folder | the row wins | **The pass indexes it** (`rememberDataId`). The stamp can lag the row but never lead it, so the row really is newer than T, and from then on a later delete finds it |
| Stamp newer than T, folder | the row wins | Left unindexed. Indexed, a re-served T would run `reapSupersededMembers` on it (`SSP/SyncProcessor.kt:289-291`). Heals by any save |

A kept row can always be removed by hand: a delete on that device emits a fresh tombstone. Until it
is saved or deleted, a fresh delete from another device still does nothing to it, as today.

**The closing line.** When the walk ends the pass prints one line, and appends the same to the
diagnostics ring if `:sync-service-proxy` can reach it (**unverified**; `:core-common` depends on
`:diagnostics`, `platform/core-common/build.gradle.kts:178`). Per concrete type id: `applied`, `indexed`,
and kept by reason (`onceIngested`, `unstamped`, `queued`, `folderNotEmpty`, `fileModifiedLater`).
Counts and type ids only, never an id or a path. The totals are kept in the marker row so a walk
that spans launches reports the whole store, which the index walk's line does not
(`SSP/TombstoneIndexBackfill.kt:179-184`, "this process's passes").

## 4. Ordering and convergence

**Conclusion: the pass makes local deletes that agree with what the realm already decided. It
sends nothing, so there is nothing to converge. The hazards are all about acting too early.**

1. **Caught up first.** The gate is `SyncScheduler.storeHistoryPulled()`
   (`SSP/SyncScheduler.kt:1138-1157`), the definition the orphan sweep uses
   (`FSP/proxy/OrphanedFileSweeper.kt:132`). It is stricter than the `backfillCursor == 0L` that
   `ContentDeclarationBackfill` asks (`SSP/SyncProxyInitialization.kt:713`): it also reads the
   first-pull marker and treats an unreadable one as not pulled. A pass before the gate stores
   nothing and moves no cursor.
2. **The delete is ingest's own.** `executionContext.deleteData(row, origin = SYNC_INGEST)`, the
   call ingest makes when a tombstone wins (`SSP/SyncProcessor.kt:301`), without
   `drainDeleteCascade`. With that origin the registry stamps no local "now" marker above T
   (`SSP/TombstoneRegistry.kt:313-323`), which would otherwise refuse blocks in (T, now] here while
   every other device accepts them.
3. **Content and refcounts.** An ingest-origin delete owes the relay no removal:
   `SyncObserver.beforeDataDeleted` returns at once (`SSP/SyncObserver.kt:1747-1748`). The edge was
   retired at the relay by the original tombstone
   (`FSP/impl/DeleteFileImplementation.kt:125-135`), so declared refcounts are already right. On
   the device, `IngestedDeleteRecorder` notes the path of a deleted `File` so its plaintext is
   collected later (`FSP/proxy/IngestedDeleteRecorder.kt:45-58`), and the file's history rows go
   with it under the same origin (`FSP/proxy/FileServiceProxyInitialization.kt:631-660`). For other
   types, bytes held outside the row are whatever an on-time tombstone would have left; the pass
   adds no cleanup of its own (see open question 2).
4. **Two devices holding the same strand** each delete their own copy. Neither sends anything.
5. **The relay serving T again.** For a removed row, `record` is a no-op at an HLC it holds and the
   target no longer resolves. For a kept row, it stays unindexed and the tombstone still does
   nothing (`TombstoneIndexBackfillTest.theSameTombstoneServedAgainAfterTheWalk_stillDeletesNothing`).
6. **Relay retention.** The pass reads `PersistedTombstone`, which the registry keeps indefinitely
   (`docs/sync/design.md` §2.6, "Recreate semantics"), so it does not need the relay to still hold T.
7. **A second device sees nothing.** No block, no tombstone, no content call.

## 5. Mechanics

**Conclusion: the index walk's shape with a different marker and one decision function. A reserved
raw store row is all it stores.**

- **Marker.** One reserved raw row beside the index walk's
  (`platform/core-common/.../proxy/db/ObjectStore.kt:408-416`): a type and hash position, the running
  totals, and `SWEEP_COMPLETE`. Reserved rows are not registered composites and owe no bump under
  House Rule 9 (`ObjectStore.kt:450-454`). The pass never reads
  `loadTombstoneIndexBackfillCursor`: that row says "indexed" and nothing else
  (`SSP/TombstoneIndexBackfill.kt:31-33`).
- **One decision function,** `StrandDecision.of(row): Apply | Index | Keep(reason)`, pure over the
  reads of §1.1. It is the only code that may answer `Apply`. It does not call `supersedes` or
  anything else that reads a missing version as older, and nothing that deletes calls it but the
  pass.
- **Bounded and resumable.** Run from `addSyncCycleHook` (`SSP/SyncScheduler.kt:703`), 250 rows a
  cycle, one short transaction per row that re-reads the row under the lock before acting
  (`SSP/TombstoneIndexBackfill.kt:200-217`). A pass under a locked realm, with a shared realm
  unopened, or before §4.1's gate stores nothing.
- **Idempotent.** A removed row is gone; an indexed row is no longer unindexed; a kept row is
  judged the same way again. The pass runs once per store and ends at its marker.
- **Kill switch.** `SyncEngineHolder.strandApplyEnabled` (§0.1).
- **House Rule 2.** No threat-model amendment: no wire shape, relay data or asset A1 to A4 or A9
  changes. The pass applies a tombstone that was authenticated before it was recorded
  (`SSP/SyncProcessor.kt:263-268`), later than ingest would have and under a stricter rule. Anyone
  holding the realm key can already author a tombstone that deletes the row on arrival, so no
  capability is added. `docs/sync/design.md` §2.6 gets its paragraph when the pass ships.

## 6. Tests the build must have

Each guard test must be seen red with its guard removed, not only green with it.

- **The rule runs:** `aStrandedRowThatPassesTheTest_isDeletedLocally_forEveryNonFolderType`
  (walks every registered `Syncable` type), `aRowWhoseStampIsNewerThanItsTombstone_isIndexedAndKept`.
- **R1:** `aStrandedFolderWithAnUnstampedChild_isNotRemoved_andTheChildSurvives`.
- **R2:** `aStrandedFolderWithAChildNewerThanItsTombstone_isNotRemoved_andTheOrphanSweepIsNotReArmed`.
- **R4:** `aRowIngestedDeletedAndCreatedAgainThroughAnUnobservedSession_isKept`.
- **Folder by path:** `aStrandedFolderWithAnEmptyListButARowUnderItsPath_isNotRemoved`;
  `anEmptyStrandedFolder_isRemoved_andOneThatGainsAMemberBeforeTheDelete_isNot`.
- **The guard:** `thePassDeletesNoRowThatFailsTheStrandTest`, one case per keep reason, and
  `noDeleteMadeByThePassReapsAMember` (a spy `StagedDeleteCascade`, member counts before and after).
- **Timing:** `thePassDoesNothingBeforeTheStoreHasPulledItsHistory`;
  `aRowWithAQueuedBlockOnAnotherSession_isKept`.
- **Silence:** `thePassQueuesNoBlockNoTombstoneAndNoContentRemoval`, and a two-device system test
  `afterThePassTheSecondDeviceHasPulledNothingNew_andBothLackTheRow`.
- **Marker:** `thePassNeverReadsOrWritesTheIndexWalksMarker`;
  `aWalkAcrossARestartReportsTheWholeStoresCounts`.
- **Accepted cost, pinned so it stays visible:**
  `anEditThatNeverEmittedAfterTheTombstone_isLostWithItsRow`.

## 7. Phases

| Item | Ships | Exit criterion |
|---|---|---|
| **1. `StrandApply`** | the pass, its marker, the decision function, the closing line | §6 green with each guard seen red; the closing line read on a desktop, an Android and an iOS store, and the tech-debt entry's first *Owed* bullet closed with those counts |
| **2. The container gate** (separate, independent) | `diedWithAContainer` counts by the resolved type | `aFolderTombstoneFromAPeer_armsTheContainerGate`, built with the narrowed wire type |

Item 2 is a live defect by reading, not run. `diedWithAContainer` returns early when
`tombstoneCountForType(parent.type)` is zero (`SSP/SyncProcessor.kt:393`). `record` counts under
`block.targetEntityType` (`SSP/TombstoneRegistry.kt:371-372`), which on a receiving device is the
narrowed constant `tenshu/entity` (`SSP/TombstoneWireType.kt:40-43`), while a folder's id type is
`tenshu/file`. On a device that never emitted a file tombstone itself the gate is inert.
`FolderRecreatedOverTombstoneTest` uses a concrete type and does not notice. The pass does not
depend on it.

## 8. Considered and rejected

- **Moving stranded files to trash.** Trash is not a file-service state: it is a `MoveFile` to
  `/Trash` issued by the Photos client plus a `TrashedPhoto` record
  (`services/file/file-service/.../file/TrashRoot.kt:4-16`), Drive's delete is hard, and nothing purges `/Trash`
  (`TrashRoot.kt:38-39`). The move would re-create the file on every device that deleted it, and
  charge its storage again, months later.
- **A review list in Control.** It needs a new operation, a version bump and a screen, for a
  one-off cleanup. A kept row is already removable by hand, and the ordinary rule already says
  what to do with the rest.
- **A census phase before the pass.** The pass reads everything a census would, so the measurement
  is its closing line.
- **A looser test for "bookkeeping" types.** One test for all types is simpler to guard, and the
  strict test already removes them.
- **Indexing the rows and waiting for T to be served again.** That takes ingest's path, cascade
  included, which is R1 and R2 (`docs/sync/design.md` §2.6).

## 9. Open questions

1. **Is the path scan for empty folders worth building?** Recommended: yes as specified, and it is
   the piece to cut if the build finds it awkward. Then folders are never removed by the pass, and
   an empty stranded folder is deleted by hand.
2. **Do `MailAttachment` and `Workout` leave bytes behind?** Their ops remove local bytes
   themselves (`services/mail/mail-service-proxy/.../impl/MailImplementations.kt:192-194`,
   `services/health/health-service-proxy/.../executor/DeleteWorkoutImplementation.kt:58-61`). **Unverified:**
   whether an ingested tombstone does the same today. Recommended: the pass does what ingest does
   and no more; if ingest leaks, fix it there. `MailAttachment` is not on the list (§0.1), so
   the question is open for `Workout` alone; `TrashedPhoto` needs no special handling.
3. **Keep the `File.LastModifiedAt` narrowing of §1.3?** Recommended: yes. It is the only
   type-specific line in the decision function.
