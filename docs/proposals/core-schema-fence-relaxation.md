# Relaxing the schema fence: a data version beside an API version, and a hold per service

- **Status:** Design, not built (2026-12-07). No code in this PR. Two parts that ship separately:
  Part 1 (§3) splits each service's version into a data version and an API version; Part 2 (§4)
  replaces the whole-realm pull stop with a per-service hold for services that declare it safe.
- **Date:** 2026-12-07
- **Owner:** Benedikt
- **Extends:** [`core-schema-evolution.md`](core-schema-evolution.md) (announce §6, realm epoch
  and pull fence §7, migrations §8) · [`core-schema-skew-surface.md`](core-schema-skew-surface.md)
  (what the user is told).
- **Overlaps, and must be reconciled with:**
  [`core-version-compatibility.md`](core-version-compatibility.md). That doc found the same
  defect in September (§2: *one version number is gating three different contracts*) and
  proposed deriving a data version from classified migration steps (its O3, §4.4, phase VC-2).
  None of VC-1…VC-4 is built. Part 1 here reaches VC-2's outcome by a different route and
  §3.7 says exactly what it supersedes there. That was open question Q1, decided 2026-12-08 for
  the declared number.
- **Related:** [`core-task-composite.md`](core-task-composite.md) (one task, one lane, one
  checkpoint block; Part 2 changes the last clause) · [`sync/threat-model.md`](../sync/threat-model.md)
  A37 and T-SE-01 · House Rules 1, 2, 8, 9.

---

## 0. The question

Since 1.0.1 the apps ship on channels with different delays: Play, the App Store, F-Droid, and
direct downloads for macOS and Linux. A device that is behind on one service's version stops
pulling **everything** in the realm until it is updated, so every bump of a service that syncs
data is in effect a request that all platforms update at once.

Two ideas, both designed here:

1. **Stop bumping the number that fences for changes that cannot hurt a peer device.** An
   operation's parameter or return shape never crosses the relay. It should not be able to move
   the realm epoch.
2. **When a device really is behind on one service, set aside that service's data and keep
   syncing the rest.**

One constraint governs both, agreed with the maintainer: the fence is never loosened into letting
an old build parse bytes it cannot read. Positional composites misread without an error
(`core-schema-evolution.md` §2 fact 1), and a silent drop is what the fence exists to prevent.
Everything below either narrows *when* the fence engages or narrows *what* it stops. Nothing
lets unreadable bytes through.

Two fixed points from the release: from the first 1.0.1 install nothing may wipe, and the frozen
`VersionVector` / `ServiceVersion` composites, the `AnnounceSession` envelope and the
`RealmSchemaEpoch` row must stay readable by every released 1.0.x build.

## 1. What was verified, and how

**Read in code on 2026-12-07** (this worktree, master at `89f283181`):

| Fact | Where |
|---|---|
| One declared number per service, `service(id, relations, version = 1)`, never serialized | `platform/core/.../schema/Dsl.kt` |
| Declared versions today: Inference 9, Mia 3, File 2, Identity 2, Photo 2, every other service 1; `TENSHU_STORAGE_FORMAT_VERSION = 1` | each `*Service.kt`, `StorageFormat.kt` |
| That one number is read by: the announce (`SchemaAnnouncer`, `AnnounceSessionImplementation`), the block stamp (`BlockPayloadEnvelope.stampOf`), the epoch writer, the pull fence, `DeviceSchemaVersionPublisher`, `SchemaCompactionMaintenance`, the store migrator, the JS runtime's store stamp, `SchemaMigrationRegistry.verify` and `SchemaShapeBaseline` | grep for `serviceSchemas()` and `currentVersionVector(` |
| The announce already carries two vectors, `current` and `requires`; `currentVersionRequirement` returns the current vector | `SchemaVersioning.kt` |
| Admission: refuse iff `requires > proxyCurrent` or `current < proxyFloor`, per announced service; a service the proxy does not know is judged with floor and current 0; proxy services the client did not announce are not judged | `AnnounceSessionImplementation.kt` |
| Service wire floors are the migration chain's floor; the core floor is always the current core version | `currentVersionFloors` |
| The epoch writer raises the realm's entry to the writer's **declared** version for every service whose types the emitted value contains; core is updated only on an existing row | `RealmSchemaEpochWriter.onLocalWrite` |
| The fence compares the recorded entry against the declared version, ignores services this build does not know, fences on core, and judges each realm on its own row | `SchemaPullFence.verdict` |
| A fenced personal realm skips the fetch; the cursor is only assigned inside the pull branch. Shared realms: `pullSharedRealms` skips a fenced realm before `getChanges`, and `runtime.cursor` is assigned after the page is applied | `SyncScheduler.drainAndPull`, `pullSharedRealms` |
| The block envelope is `[varint core][varint stampLen][VersionVector][payload]`, and the stamp is the emitter's **full** declared vector, serialized once per `SyncObserver` | `BlockPayloadEnvelope`, `SyncObserver.blockStamp` |
| The decode funnel opens the envelope, then parses. A stamp **ahead** of this build is not judged: it goes to the live parse, and any exception yields `null`, which drops the block | `SyncProcessor.openAndParse`, `parsePayload`, `PayloadUpcaster.upcast` |
| The upcaster treats a service absent from the stamp as "not in the payload" | `PayloadUpcaster.upcast` |
| A delta batch applies delta by delta at each delta's own HLC, with no atomicity across the batch | `SyncProcessor.applyDeltaBatch` |
| A block older than a recorded tombstone is short-circuited, a newer one is a re-create; a list member is purged only when it is tombstoned **and** absent | `resolveConflictAndSave`, `purgeDeadMembers` |
| The processor enforces device, membership and key-retirement rules on identity rows as they arrive | `SyncProcessor` (`isStaleDeviceBlock`, `membershipRecords.acceptsIncoming`, the retired-key rule) |
| `OrphanedFileSweeper` deletes a `File`/`Folder` row when any ancestor row on its path is absent | `OrphanedFileSweeper.kt` KDoc |
| The restamper recognises an up-to-date queued block by **byte equality** of its stamp with the current full vector | `PendingBlockRestamper.restamp` |
| The shape baseline pins `typeId, serviceId, serviceVersion, shape` for composites, operations (with their return type) and constants; it knows nothing about `Syncable` or storage | `SchemaShapeBaseline.kt`, `schema-shape-baseline.txt` (719 lines) |
| Six `genericData` slots exist, each with no type bound | `RealmSetting`, `DeviceSetting`, `Routine`, `RoutineRun`, `HomeDevice`, `DeviceState` |
| A store whose recorded service version is above the build's is wiped | `StoreSchemaMigrator` (`from > current`) |
| Mia's two bumps reshaped returned composites in place (`MiaAnswer.clarification`, `MiaAction.alternatives`) and added operations, each with an empty step | `MiaService.kt` KDoc |

**Read in docs only, not re-checked in code:** the iOS shared-replica behaviour
(`ios-shared-store-sqlite.md`), the smoke gate's lockstep and announce steps, the fields of
`SchemaFenceStatus`, the relay's pull routes, and everything `core-version-compatibility.md`
measured on devices.

**Taken from the hand-over, not re-checked:** that between Android 1.0.2 and master only
`MiaService` moved, and that Mia stores and syncs nothing. No release tag exists in this
checkout to diff against.

**Not verified at all:** nothing here was run. Order-independence of ingest (§4.4) is read from
the code and its comments, not from a test executed for this doc.

⚠ **One finding outside the brief, from the table above.** Mia's chain is registered from 1, so
Control's wire floor for Mia is 1 and a 1.0.2 Mia app is **admitted** by a master Control. That
app then decodes a `MiaAnswer` that gained a field with the old layout. Today's announce is too
lax in exactly the place the fence is too strict. Part 1's floor rule (§3.4) closes it; whether
it bites a real install is listed under follow-ups (§7).

## 2. Why one number cannot be right

`service(id, version = N)` answers three questions with one integer:

| Question | Who is protected | Gate |
|---|---|---|
| Can this build read rows an older build stored? | the same device, after an update | store migrator |
| Can a peer device read what this device syncs? | other devices | realm epoch and pull fence |
| Can the other binary on this device parse what I send it? | app and Control | announce |

The third question has a strictly larger answer set than the second. Everything a peer device can
misread is a stored shape, and stored shapes also cross IPC, so every data change is also an IPC
change. The reverse is false: an operation's parameters, an operation's return type and an error
composite cross IPC and nothing else.

So the number that fences peers moves for changes that cannot reach a peer. Mia is the clean
example, and harmless only by luck: it syncs nothing, so its entry never enters an epoch row.
The same change in `FileService` would have fenced every 1.0.x device in every realm at the
first file write from an updated device.

---

## 3. Part 1: a data version and an API version

### 3.1 The two numbers

```kotlin
val Schema: ServiceSchema = service(
    id = ID,
    version = 2,        // DATA version. Stored rows and synced shapes. Unchanged meaning for
                        // everything persisted: store stamp, migration chain, block stamp,
                        // realm epoch, DeviceSchemaVersion.
    apiVersion = 5,     // API version. Everything the other binary on this device can see:
                        // operations, their params and returns, errors, AND every data shape.
    apiFloor = 4,       // Oldest client API version this build still serves.
    relations = listOf(…),
)
```

For `:core`, which registers no `ServiceSchema`: `TENSHU_STORAGE_FORMAT_VERSION` stays the data
number, and two new constants beside it, `TENSHU_CORE_API_VERSION` and `TENSHU_CORE_API_FLOOR`,
carry the other two.

**Today's `version` becomes the data version and keeps its name.** Every place that persists the
number (store stamps, `SchemaMigration(fromVersion)`, block stamps, epoch rows,
`DeviceSchemaVersion` rows) already holds data-version semantics for released builds, because
before the split every change moved the one number. Keeping the name means none of those readers
changes and no stored number is reinterpreted.

**The API version is a superset, not an independent axis.** It moves on every change of either
kind:

| Change | `version` | `apiVersion` | `apiFloor` |
|---|---|---|---|
| Stored or synced shape reshaped in place | +1, with its `SchemaMigration` step | +1 | raised to the new `apiVersion` |
| New `Syncable` type, or new constant in a family a stored row can hold | +1 (empty step) | +1 | unchanged |
| Operation param or return shape reshaped in place, operation or relation removed | unchanged | +1 | raised to the new `apiVersion` |
| New operation, new param or return composite for it, new relation | unchanged | +1 | unchanged |

This is what makes the split cheap. Because `apiVersion` moves whenever `version` does, the
announce gate needs **one** number per service, exactly as now. The frozen `VersionVector`
carries the API vector in the announce and the data vector in the stamp and the epoch, and no
envelope changes.

**Seeding.** At the split commit `apiVersion = version` for every service (Mia 3 / 3, File 2 / 2,
Inference 9 / 9, …) and the core API constant equals `TENSHU_STORAGE_FORMAT_VERSION`. A released
build's single number N is then a valid reading on both axes, since for a pre-split build the
two coincide by construction. After the split they diverge only upward. `apiFloor` is seeded per
service from the history between the oldest supported release and the split: 1 where nothing was
reshaped in place, the version of the last in-place reshape otherwise. For Mia that is 3 unless
the audit in phase V2 shows a 1.0.2 client never decodes the reshaped composites.

**Rejected alternatives.**

- *Two independent numbers (pure data, pure operation), both checked by the announce.* The gate
  would need two numbers per service in an envelope that cannot grow a field. The ways to fit
  them are extra list entries under derived ids, which an unmodified proxy refuses unless the
  client plays tricks with zero requirements (an unknown id is judged with proxy version 0), or
  a second announce operation with a fallback round trip. Both buy nothing: builds come from
  one tree, so the two numbers are checked conjunctively and a superset number carries the same
  information.
- *Rename `version` to `dataVersion`.* Touches twenty-odd declarations and every consumer for no
  behaviour change, and makes the migration DSL (`fromVersion`) read as if it referred to
  something else.
- *Keep one number and classify each migration step* (`core-version-compatibility.md` O3). It
  works, and it is more expressive, since it can also tell "client sends" from "proxy emits".
  It costs a `compat` set on every step, a verifier for the declared set, and an empty migration
  step for every API-only change, which rewrites every store's version stamp for a change that
  touched no row. An API-only bump then also arms the downgrade wipe (`from > current` in
  `StoreSchemaMigrator`), which fired on a real iPhone (`core-version-compatibility.md` §1.6).
  With a declared API number, an API-only change touches no store and registers no step. The
  two designs compose: O3's direction-aware classification can later refine how `apiFloor` and
  a per-call requirement are derived, working on `apiVersion`. See §3.7.
- *Three numbers (store, data, wire)*, O4 in that doc. A reshape of a local-only stored row
  would then not move the epoch. Rare, and avoidable by giving a derived local row a new type
  id instead of reshaping it, which is already the rule for status rows
  (`core-schema-evolution.md` §7.7). Not worth a third number to forget. Q2.

### 3.2 How a change is classified

The author must never have to decide which number to bump. `SchemaShapeBaseline` gains a class
per pinned entry and a header line per service, and `SchemaShapeBaselineEnforcementTest` names
the number.

**The data set** is computed by a walk over the registered schemas:

1. *Roots:* every composite with the `Syncable` trait, every entity type, every composite with a
   `DataIdProvider`, and the element schema of every registered relation, synced or local.
2. *Closure:* from each root, every type reachable through a typed field (composite, list,
   optional), every inherited parent, every registered subtype of a reachable type (a field typed
   as a parent can hold any child), and every constant in a reachable constant family.
3. *`genericData` slots:* a slot contributes exactly its declared `holds` set. An unbounded slot
   fails the test.

Everything else pinned is **API-only**: operation schemas, composites reachable only from an
operation's params or return, request objects, error composites.

⚠⚠ **The six `genericData` slots must be bounded first, or the walk says nothing.** All six sit
in `Syncable` rows and accept any registered `Data`, so an honest walk concludes that every type
in the registry is synced data. This is the finding of `core-version-compatibility.md` §4.2 and
its remedy is adopted unchanged: `genericData(id, holds = …)` names the admissible type ids, the
**write** path refuses a value outside the set, and parsing stays permissive. Without the write
check the bound is a comment.

**A composite used both as a stored field and as an operation return is data.** Reachability from
a stored root wins, whatever else reaches the type. `File` is returned by a dozen operations and
is data; `MiaAnswer` is returned by operations, reachable from no stored root, and is API-only.
There is no mixed class, because a data change already moves both numbers.

**The baseline file** gains one column and one record kind:

```
@service|tenshu/file/service|2|5|4                      (version | apiVersion | apiFloor)
tenshu/file/file|tenshu/file/service|data|path@…,…
tenshu/file/service/upload|tenshu/file/service|api|…
```

The per-type version column goes: every regeneration rewrote it to the current number for every
type, so it never recorded when a type changed (`core-version-compatibility.md` §4.5 notes the
same). The per-service header is the only version state the check needs.

**The rules**, comparing the pinned header `(d, a, f)` with the live `(d', a', f')`:

| Observed | Required | The failure message says |
|---|---|---|
| A `data` type's shape moved | `d' > d`, `a' > a`, `f' = a'`, a chain step from `d` | "bump `version` and `apiVersion`, raise `apiFloor`, register the migration" |
| A new type or constant classed `data` under a synced root | `d' > d`, `a' > a` | "new synced vocabulary: bump both; an empty step is correct" |
| An `api` type's shape moved, or an `api` type was retired | `a' > a`, `f' = a'`, **and `d' = d` unless a data change is also present** | "bump `apiVersion` and raise `apiFloor`. Do NOT bump `version`: this type is never stored or synced" |
| A new `api` type | `a' > a` | "bump `apiVersion`" |
| A type's class changed from `api` to `data` | as a new data type | "this type is now reachable from <root>: it has become synced data" |
| `d' > d` with no data change observed | failure | "nothing stored or synced changed: `version` must not move" |

The last row is the one that stops the old habit. Today a bump that reshapes nothing is legal
and common (Mia twice, the sync-service bump in `core-version-compatibility.md` §1.3); after
phase V3 an unjustified data bump fails the test.

Two tightenings fall out, both of which close holes that exist today. A new `Syncable` composite
currently passes as a plain addition with no bump demanded, although an older peer drops the
unknown type and its cursor moves on. And a reshape currently has to move "the version" without
the test being able to say that the migration step is or is not owed.

⚠ The baseline's coverage is the graph `:system-test-utils` wires
(`SchemaShapeBaselineEnforcementTest` KDoc lists what is outside it). Classification inherits
that limit. A service outside the graph keeps one number in practice until it is added.

### 3.3 Where each number is consumed

| Consumer | Reads today | Reads after |
|---|---|---|
| Store stamp and `StoreSchemaMigrator`, `SchemaMigrationRegistry.verify`, JS store stamp | `version` | `version` (unchanged) |
| Block stamp, `PayloadUpcaster`, `PendingBlockRestamper` | `version` | `version` (unchanged) |
| `RealmSchemaEpochWriter`, `SchemaPullFence`, `DeviceSchemaVersionPublisher`, compaction | `version` | `version` (unchanged) |
| `SchemaAnnouncer` (`current`, `requires`) | `version` | `apiVersion` |
| `AnnounceSessionImplementation` (`proxyVector`, `wireFloors`) | `version`, chain floor | `apiVersion`, `apiFloor` |

In code: `currentVersionVector` stays the data vector, and a new `currentApiVector` /
`currentApiFloors` pair feeds the announce. `currentVersionFloors` loses its announce caller and
remains the store's readable floor.

The goal then holds by construction, not by discipline: the epoch writer and the stamp read a
number that the test forbids moving for an API-only change.

### 3.4 What the announce does with an API mismatch

Apps update independently on Play, so both directions are routine states that last hours or
days.

**Older app, newer Control** (`appApi < controlApi`). Admitted iff `appApi >= apiFloor`. The floor
stays put across additive changes and rises only on an in-place reshape or a removal (§3.1), so:

- An older app keeps working against a newer Control for every operation it knows, **as long as
  changes were made by addition.** `core-schema-evolution.md` §9.1 already states the rule that
  makes this the default: an operation's wire contract is immutable, and a changed contract is a
  new operation id with new composites.
- After an in-place reshape the older app is refused with `updateClient`, and the existing
  surface says *"Update Photos"*. That is stricter than today for service bumps, where the chain
  floor admits the old client and it misreads. It is the honest answer, and it affects only apps
  that announce the reshaped service: admission judges the services a client announces and no
  others.
- A **data** reshape always raises the floor, because stored rows are returned over IPC in their
  new layout and nothing down-levels them per session (`core-schema-evolution.md` §9.2 was never
  built). So a real data migration remains a same-device lockstep event for the apps that use
  that service. Part 1 does not change that. It changes how often it happens, by removing every
  bump that was not a data change.

**Newer app, older Control** (`appApi > controlApi`). Refused with `updateProxy`, *"Update
Control"*, exactly as today: the app announces `requires = current`. Whether a newer app could
keep working for the calls an older Control understands is the per-call check of
`core-version-compatibility.md` §4.5 (O6, phase VC-4). It needs a table of when each tag was
introduced and is out of scope here. Part 1 leaves the `requires` vector free to drop below
`current` when that lands, with no envelope change.

**Core.** The core slot is judged the same way with the two core constants. Today the core floor
is hard-wired to the current version, so any core bump refuses every older app on the device
(`core-version-compatibility.md` §1.1). With a declared `TENSHU_CORE_API_FLOOR` an additive core
operation leaves the floor alone and older apps stay admitted. The floor is seeded equal to the
current value, which is today's behaviour, and relaxes only through the test's rules.

⚠ **A residual Part 1 does not close.** An addition the *proxy emits* from an operation that
already existed, such as a new error subtype, reaches an older client as an unknown tag. The
client cannot parse that response, and the reachability engine renders the whole app as skewed
until a later response parses (`core-version-compatibility.md` §2.2). The test cannot see which
operation may throw a new error. Until VC-4's response down-levelling exists the rule for
authors is: a pre-existing operation must not emit a type newer than the session's announced
API version, which the proxy holds in `SessionAnnouncement.announcedVector`.

⚠ **`core-version-compatibility.md` §5 (VC-0) still applies and is not replaced.** A refused
client re-announces in a tight loop today. Part 1 makes refusals rarer, not cheaper.

### 3.5 Mixed fleets during the transition

"Pre-split" is every released build and every build before phase V2: it knows one number N per
service. "Post-split" knows `version` D and `apiVersion` A, with D = A = N at the split and both
only rising afterwards.

**On one device.**

| Pair | What is announced | Verdict | Sound because |
|---|---|---|---|
| pre-split app, post-split Control | N as `current` and `requires` | refused iff `N < apiFloor` | N is the app's API version; numbering is continuous across the split |
| post-split app, pre-split Control | A as `current` and `requires` | refused iff `A > N_control` | a pre-split Control at N has exactly API N; A equals N only if nothing changed |
| iOS route 1 | in-process, same binary | inert | unchanged |

No envelope changes, no new operation id, no fallback round trip. The reply's `proxyVector` and
`wireFloors` change meaning from data to API numbers; a pre-split app only displays them.

**Across devices.** The epoch row, the block stamp and `DeviceSchemaVersion` keep carrying
`version`.

| Writer | Reader | Reader fences iff | Sound because |
|---|---|---|---|
| post-split (records D) | pre-split at N | `D > N` | the reader can read iff no data change lies in (N, D]. Changes before the split are unclassified and count as data, which is today's behaviour. Changes after it move D only if they are data |
| pre-split (records N) | post-split at D | `N > D`, which cannot happen between releases | a pre-split build is older, so N ≤ D |
| post-split | post-split | `D_writer > D_reader` | exact |

⭐ **Released builds benefit without updating.** The fence is evaluated by the reader, but what it
compares against is what the *writer* recorded. Once writers record a number that does not move
for API changes, an installed 1.0.x reader stops being fenced by them. Part 1 is the only part
of this doc that helps devices already in the field.

⚠ **An epoch already raised stays raised.** MAX-merge never decreases, so a realm whose entry
was raised by a pre-split API-only bump keeps fencing readers below it until they update. By the
hand-over's evidence no released realm is in that state (only Mia moved, and Mia writes no
synced rows). Development realms that saw branch builds may be.

**iOS siblings over one replica.** The replica is stamped with `version`, so after the split two
route-1 apps that differ only by an API change no longer disagree about the store. Read in
`ios-shared-store-sqlite.md`, not verified here.

### 3.6 House Rule 9 and the tests

**Proposed wording** (replaces the rule's first paragraph and its first two bullets; the wipe
warning and the relay paragraph stay as they are):

> 9. **Changed a shape? Bump the number the shape baseline names, and ship what it asks for, in
>    the same PR.** A service carries two versions. `version` is the **data** version: stored
>    rows and anything synced. It fences other devices and drives `SchemaMigration`.
>    `apiVersion` is the **API** version: everything the other binary on this device sees. It
>    gates only the app↔Control session.
>    - **Stored or synced shape changed** → bump `version` **and** `apiVersion`, register the
>      `SchemaMigration` step, raise `apiFloor`.
>    - **Only an operation's params or return, an error, or a relation changed** → bump
>      `apiVersion` only. ⚠⚠ Do **not** bump `version`: it would fence every older device in
>      every realm over bytes that never leave this one.
>    - **Prefer adding to reshaping.** A new operation id with new composites leaves `apiFloor`
>      alone, so older apps keep working. A reshape in place raises the floor and cuts them off.
>    - **A `:core`-owned type** follows the same split with `TENSHU_STORAGE_FORMAT_VERSION`
>      (data) and `TENSHU_CORE_API_VERSION` / `TENSHU_CORE_API_FLOOR`.
>    - **Unsure which?** `SchemaShapeBaselineEnforcementTest` classifies every type and its
>      failure names the number.

**Tests that change.**

| Test | Change |
|---|---|
| `SchemaShapeBaselineTest`, `SchemaShapeBaselineEnforcementTest` | the class column, the service header, the rule table of §3.2, the unbounded-slot failure. Each rule mutation-checked: remove the rule, the paired test must go red |
| `PropertyKindBaselineEnforcementTest` | a new relation requires an `apiVersion` bump (today it requires nothing, which is the 2026-07-30 blank-tab incident in `core-version-compatibility.md` §1.5) |
| `ServiceMigrationChainsReachTheirVersionTest`, `CoreStepsReshapeNothingTest` | unchanged: the chain reaches `version` |
| `AnnounceSessionImplementationTest`, `SchemaSessionGateTest` | judged on API numbers; new cases for a pre-split vector against post-split floors, both directions |
| `SchemaVersioningWireTest` | unchanged: the frozen composites do not move |
| `RealmSchemaEpochBumpTest`, `SchemaPullFenceTest`, `BlockVersionStampTest` | one new case each over a test service bumped in `apiVersion` only: the epoch row is not written, no peer fences, the stamp bytes are identical |
| A new store test | an `apiVersion`-only bump leaves the store's recorded versions untouched and an older build reopening that store does not wipe it |
| New: `genericData` write check | a value outside `holds` is refused at write, on every slot |
| `scripts/android-smoke.sh` steps 4.5 and 4.6 | 4.6 (admission) is the correctness assertion. 4.5's storage-format equality stays valid for the data number; it must not grow an API-equality check |

### 3.7 What this supersedes in `core-version-compatibility.md`

Accepted 2026-12-08 (Q1): §4.4 and phase VC-2 (the data version derived from classified steps) are replaced by
the declared `version`. Decision D3 is answered the same way (the epoch records the data
version; raised realms stay raised). §4.3's wire floor becomes the declared, test-checked
`apiFloor`, and the core part of VC-1 is done by §3.4. Kept as written: VC-0 (refusal cost),
VC-4 (per-call vocabulary and response down-levelling, now operating on `apiVersion`), VC-5 to
VC-8, and the `genericData` bound, which moves from VC-1 into phase V1 here. That doc's D1
carries a pointer here; its header note lands with V2.

### 3.8 Phases

Each is one PR. Internal CI is off, so "verified with" is what is run locally before merge.

| Phase | Contents | Behaviour change | Verified with |
|---|---|---|---|
| **V1: bound the slots, classify** | `genericData(id, holds = …)` on the six slots with the write-side refusal; the data/API walk in `SchemaShapeBaseline`; the baseline file gains the class column. The test reports classes and enforces nothing new | none, except a write outside a slot's set is refused | `scripts/run-gate.sh`; the `holds` sets audited against every `WriteSetting` and `EXTRAS` writer in the tree; `scripts/android-smoke.sh` (a refused preference write is a startup-visible failure) |
| **V2: the second number** | `apiVersion` / `apiFloor` on `service(...)`, the two core constants, `currentApiVector` / `currentApiFloors`, the announce reads them. Seeded `apiVersion = version`; floors seeded from the history audit | the wire floor becomes the declared floor: an app below it is refused where today it is admitted and misreads | `scripts/run-gate.sh` (both lanes: the announcer is `commonMain`); `scripts/android-smoke.sh` step 4.6; one emulator pass with a 1.0.2 app beside a V2 Control, and a V2 app beside a 1.0.2 Control |
| **V3: enforcement and the rule** | §3.2's rule table live in the enforcement test, including "do not bump `version`"; House Rule 9 reworded in `AGENTS.md`; `core-schema-evolution.md` §4 and `core-version-compatibility.md` annotated; the three "API-only bump moves nothing" tests | from here an API-only change moves only `apiVersion` | `scripts/run-gate.sh`; mutation check of every rule; `scripts/check-agents-md-size.py` and `scripts/check-doc-claims.py --base master` |

V1 before V2 before V3 for the reason `core-schema-evolution.md` §8.9 records: the check must
exist before the policy relies on it.

**Threat model (House Rule 2).** V1 and V2 need no amendment: nothing new crosses a trust
boundary and the relay sees nothing different. V3 owes a one-sentence amendment to **A37**, whose
text defines the epoch as the highest *schema* version emitted per service. It becomes the
highest *data* version, and the amendment should say that the API version never leaves the
device. No new threat entry: T-SE-01's analysis is unchanged.

---

## 4. Part 2: hold one service, not the realm

### 4.1 The model

Today a realm whose epoch is ahead for any known service stops its whole pull. The proposal:

> A service that declares it can be held alone is **held**: blocks that carry its data are set
> aside, unread, in a local ledger, and the realm's cursor moves on. Everything else in the
> realm applies as usual. A service that does not declare this keeps today's whole-realm fence.

Three choices carry the design, and each is forced by something read in code.

**The unit that is set aside is the block, never a row inside it.** A positional composite has no
length prefix, so a reader cannot skip a value whose shape it does not know and continue behind
it. A block is either parsed whole or not parsed.

**Once a service is held in a realm, every later block carrying that service is held, including
blocks this build could read.** Otherwise an older device's readable write lands on top of a
newer device's unreadable one and the service's local state stops being a state that ever
existed. The sharpest case is in the tree: `OrphanedFileSweeper` deletes a `File` row whose
ancestor `Folder` row is absent, so applying a readable child whose parent sits in the ledger
would get the child deleted, with the cursor already past it. Holding the service as a unit
makes its local state a consistent stop point, and replay applies its blocks in the order the
relay served them. Within the service, the behaviour is exactly today's fence followed by
today's resume.

**Holding alone is opt-in per service.** The default stays the whole-realm fence, because
whether a service's rows can lag behind the rest of the realm without breaking something is a
property of that service's invariants, not something a schema walk can prove (§4.7).

```kotlin
service(id = ID, version = 2, apiVersion = 5, apiFloor = 4,
        holdsAlone = true)   // Part 2: safe to set aside without stopping the realm
```

### 4.2 Knowing before parsing

The block stamp already sits inside the ciphertext and is already read before the payload is
parsed. What it lacks is scope: it carries the emitter's version for every service the emitter
*has*, not the services whose bytes are in *this* block. A reader behind on Photos therefore
cannot tell a block of calendar events from a block of photos when both come from an updated
device.

**The stamp becomes scoped.** The emitter writes, per block, the `VersionVector` restricted to
the services whose types the block's values contain, at the emitter's data version for each,
plus the core number as now. The walk that computes this exists: `containedTypeIds` and
`owningServiceOf`, which the epoch writer runs on every emit and caches per type.

Why this is the right carrier:

- **It stays inside the ciphertext.** The relay sees no difference in any field it reads (House
  Rule 1). A per-block service list in plaintext would be the app-inventory leak A37 and T-SE-01
  exist to prevent, at finer grain than the epoch vector.
- **It is the frozen composite, unchanged.** Fewer list elements, same schema. No new envelope
  segment, which an older reader would have taken for payload bytes.
- **Released readers handle it correctly as they are.** `PayloadUpcaster` already reads "absent
  from the stamp" as "not in this payload, nothing to migrate". With a scoped stamp that
  sentence is exactly true.
- **No marker is needed to tell scoped stamps from full ones.** One rule covers both: *a block is
  ahead for service S iff its stamp names S above this build's version.* On a scoped stamp that
  is exact. On a full stamp from a build before Part 2 it is conservative: it may hold a block
  that did not contain S. That costs a delay, never a misread, and between releases it does not
  arise, since a build without Part 2 is older than any build with it.

**Mixed blocks stop being produced.** A lane checkpoint seals its deltas into one block per
*service group*: deltas whose contained-service sets are equal go together, and a checkpoint that
touched three groups emits three blocks. A value that embeds a foreign service's type (a
preference row holding a sync-service value) belongs to the group of both, which is inherent:
the two cannot be parsed apart. This amends `core-task-composite.md`'s "one checkpoint, one
block" to "one block per service group". Nothing on the receiving side relied on the single
block: `applyDeltaBatch` applies each delta in its own transaction at its own HLC.

⚠ The emitter side must ship in the same release as the reader side or before it. A reader with
Part 2 gains nothing from an emitter without it: every block from that emitter is ahead for
every service the emitter is ahead on.

**Rejected:** a new framed batch payload where each delta is a length-prefixed byte array with
its own stamp. It would allow row-level set-aside inside one block. It is a new synced wire type,
so it is a `SyncService` data bump, which fences every released device until it updates: the
flag day this doc is trying to end, spent on a granularity that the "hold the whole service"
rule makes unnecessary.

### 4.3 The reader's rule

Per incoming block, after the bound envelope open and before the payload parse. `mine` is this
build's data vector, `H` the set of services held in this realm.

1. `core > mine.core`: the realm is fenced whole (§4.7). The block goes to the ledger and the
   realm stops fetching.
2. `ahead = { S in stamp : this build knows S and stamp[S] > mine[S] }`. A service this build does
   not know is not ahead, as today.
3. `ahead` contains a service without `holdsAlone`: the realm is fenced whole, as in 1.
4. `ahead` is not empty and every member holds alone: add them to `H`, set the block aside.
5. `ahead` is empty: parse. If `H` is not empty and the parsed values contain a held service's
   types, set the block aside unapplied. Otherwise apply.

Step 5 parses before it decides, which is safe (nothing in the block is ahead) and exact for
both stamp kinds, and it costs one type walk per block only while something is held.

The epoch row keeps its job and loses its monopoly. It still engages a hold or a fence *before*
the first offending block arrives, and it is the only signal a released build has. But the
writer emits the epoch block after the save's own blocks, so the first new-shaped block can
precede it in a page. The per-block check is what makes the gate exact.

**Rows that reference held data.**

- *Relations and references* from an applied row to a held row dangle until the update. That is
  the state ordinary sync is in whenever the referenced row has not arrived yet, and the catch-up
  walk that fills history newest-first produces it routinely. It is the reason for the opt-in:
  a service qualifies only if a dangling reference to it is tolerated by everything that reads
  it (§4.7).
- *Tombstones* carry a hash and an HLC, no service identity and no payload schema, so they are
  never held. A tombstone for a held entity is recorded; on replay a held block older than it is
  short-circuited and a newer one is a re-create. Both orders are already handled, because the
  block and tombstone lanes drift apart today (`SyncScheduler.drainAndPull`'s lane comment).
- *Merges.* A `SemanticMerger` runs only on rows of its own type, so no merger sees a held row
  before replay. On replay the service's blocks arrive in relay order, which is the order an
  unfenced device would have applied them in. The only thing that interleaves is this device's
  own writes to the held service made in the meantime, which is exactly what a fenced device
  does today. `purgeDeadMembers` removes a member only when it is tombstoned *and* absent, so a
  member whose row is merely held is not purged.
- *This device's own writes to a held service* keep being pushed, at the old shape, and newer
  peers upcast them. A whole-entity last-writer-wins type can thereby overwrite a newer peer's
  field this build never saw. That is true of today's fence as well and is not made worse. Q5
  asks whether a held service should become read-only instead.

### 4.4 The cursor and the ledger

Today the cursor freezes, so nothing is skipped. With a hold the cursor **advances**, and what
was not applied is kept locally.

**The ledger** is a local, non-synced store of the set-aside blocks, one row per block:
the realm, the relay sequence it was served at, the original `SyncBlock` as received (ciphertext
and envelope fields), and the stamp entries that made it unreadable. The row is written in the
same transaction as the page it arrived in, before the cursor moves, so a crash cannot lose a
block between the two.

Storing the block as received, not its decrypted payload, means replay goes through the same
bound-envelope open and the same retired-key rule as a fresh pull. A key rotated while the
block waited is handled as it is for any old block.

**After the update**, a one-shot pass at process start (the `PendingBlockRestamper` placement,
before anything pulls) walks the ledger in sequence order per realm. Each block whose stamp
entries this build now satisfies goes through the ordinary `processSyncBlock` and its ledger row
is deleted once that returns. The pass is sliced across ticks, since an
unbounded pass at start-up is an iOS launch-watchdog kill. A service leaves `H` when the ledger
holds no more of its blocks, and until then its newly arriving blocks keep joining the ledger
behind them, so order within the service is preserved.

Why this meets the two requirements:

- **No re-pull of history.** Nothing is fetched twice. The cursor is past the held blocks and the
  blocks are local.
- **No second apply, except after a crash, where it is harmless.** A block leaves the ledger
  only after it has been applied. The two are **not** one transaction: `applyDeltaBatch` commits
  each delta of a lane batch on its own, so a crash mid-block leaves a committed prefix and the
  row still present, and the next start applies the whole block again. That is the same
  contract an ordinary pull already has (the cursor is stored after the page is applied, so a
  crash mid-page pulls and applies it again), and it is safe for the same reason: every apply
  is gated on the entity's recorded HLC, and a tombstone wins in either order. ⚠ H3 therefore
  **relies on apply being idempotent** and must pin it with a test that replays a ledger block
  after a simulated crash between two deltas. ⚠ One branch is **not** idempotent today:
  for a `ConflictStrategy.Manual` type, `resolveConflictAndSave` treats an incoming HLC *equal*
  to the stored one as a lost conflict and sets `SyncMetadata.isConflicted`, so replaying an
  already applied delta marks the row conflicted. No type declares `Manual` at the time of
  writing and the same repeat already happens on a crash mid-page in an ordinary pull, so
  nothing is exposed yet. H3 has to close it first, by making an equal-HLC apply a no-op for
  every strategy (the same block seen twice is not a conflict), and the replay test must cover
  a `Manual` fixture type. Per-delta progress in the ledger row was
  considered and rejected: it would be a second resume mechanism beside the one pull already
  has, guarding against a repeat that is already safe.

**The budget.** The ledger holds metadata blocks (a lane batch is capped by its sender at 256 KiB), and
content never rides them. It is still unbounded in time. A per-realm byte budget (suggested
32 MiB, Q4) bounds it: on overflow the realm falls back to the whole-realm fence from that
block on, which is today's behaviour, reached later. A device hydrating from zero on an old
build will hit the budget quickly and behave as it does now.

**Rejected alternatives.**

- *Keep only block ids and fetch them again after the update.* The relay has no fetch-by-id
  route, and a device asking for a specific set of blocks would tell the relay which blocks it
  could not read, which with timing is a signal about which apps it is behind on.
- *A second "low-water" cursor and a re-pull of everything since the hold began.* No new store,
  but it re-downloads and re-applies every block of the window, and it is correct only if every
  apply path is idempotent. That is the property the task asked this design not to depend on.
- *A cursor per service.* The relay cannot filter by service without learning it.

**What must clear the ledger:** a store wipe, leaving or forgetting a realm, and a relay reset
that invalidates the cursor. In each case the ledger and the cursor it is relative to go
together, since they live in one store.

⚠ **The ledger adds local-only row types to `SyncService`.** Under Part 1 that is no data bump: a
new type that is never synced moves neither the epoch nor any peer. It is a new *stored* type, so
it is new id, not a reshape of an existing row. If Part 2 were built before Part 1, the natural
"bump the service" reflex would fence every released device over a device-local ledger.

### 4.5 Shared realms and the outbound tail

**Shared realms** (`core-schema-evolution.md` §7.10). Each realm already has its own epoch row,
its own cursor and its own processor. Hold state is keyed the same way: `H` is per realm, the
ledger is per realm and the budget is per realm. A device can hold Photos in its personal realm
and nothing in a shared folder. Shared realms today carry file-tree and membership rows (read in
`drive-shared-realm-file-model.md`, not re-checked in code), which belong to services that will not declare `holdsAlone` (§4.7), so in practice a shared realm keeps
the whole-realm fence until a leaf service is shared. The mechanism is in place and inert.

Two shared-realm specifics. A member removed while blocks wait in the ledger loses the realm's
rows and its ledger together. And a realm key rotated during a hold is covered by the retired-key
rule on replay, which admits a block only if every HLC in it predates the retirement, the same
test it would have passed when first served.

**The outbound tail** (`core-schema-evolution.md` §8.8). Pushes stay allowed, per realm, as now.
Two things change:

- `PendingBlockRestamper` recognises a current block by byte equality with the full vector. A
  scoped stamp never equals it, so every queued block would be decrypted, parsed and re-encrypted
  at every process start. The check becomes "no stamp entry is below this build's version".
- The restamper covers the personal queue only. A held service's writes into a shared realm sit
  in that realm's queue under its own key. That gap exists today (§8.8 names it) and Part 2 does
  not widen it, but H5 is where it should be closed.

### 4.6 What the user sees

A device that is partly behind is a third state between healthy and fenced, and it must not
borrow the fenced state's words. *"New changes aren't arriving for any app"* would be false.

**The signal.** `SchemaFenceStatus` keeps its exact meaning: some realm has stopped pulling. Its
shape cannot change (it is read positionally by apps of other versions), and widening its
meaning would make every released app on the device show the whole-device banner for a partial
hold. A **new** local, non-synced row under a new composite id, `SchemaHoldStatus`, lists the
held service ids. Apps that predate it show nothing, which is correct for them: what they
display is complete or they are not the affected app.

**Who shows it.** An app shows the banner iff a held service is one it announces. That needs no
service-to-app table, which does not exist (`core-schema-skew-surface.md` §3.2): each app knows
its own services, and the copy uses the app's own noun.

| Where | Copy | Notes |
|---|---|---|
| The affected app (Photos, with Photos held), Android and desktop | **Update Control to get new photos.** Photos added on your other devices since [date] will appear after the update. Everything here is safe and still uploads. | names the runtime owner, never the service (`core-schema-skew-surface.md` §3.1). The Update action and its tri-state route are the fence banner's |
| The affected app, iOS route 1 | **Update Photos to get new photos.** … | the runtime is the app's own. Each app reads its **own** verdict, never a shared row (`core-schema-skew-surface.md` §8.9) |
| Every other app on the device | nothing | their data is current |
| Control home | a passive row: *"Photos is waiting for a Control update"* | Control always shows it; it is the owner |
| Desktop tray | a state below `NEEDS_UPDATE` and above `SYNCED` | a held device must not read as plainly Synced: that is how a fenced desktop went unnoticed for days (`core-schema-skew-surface.md` §8.8) |
| Notification | none | data is safe and the device mostly works. A whole fence still notifies as built |

Rules the copy keeps: say what is still true and only that; never promise that waiting fixes it;
a whole fence outranks a hold, and a refused session outranks both.

⚠ **A held service's listing is stale, not empty, and it accepts edits.** The banner sits on the
surface whose data is stale and stays until the update, like the fence banner.

### 4.7 What cannot be relaxed

Said plainly, because for most of the realm's structure the honest answer is to keep the fence.

| Case | Answer | Why |
|---|---|---|
| **Core format skew** | whole-realm fence, as today | core covers the serializer, the payload wrappers and every inherited parent field. Nothing in a block is readable |
| **`SyncService`** | whole-realm fence | it owns the block payload types themselves and the rows that steer sync (the epoch, device schema versions, compaction receipts). A build behind on it cannot open any block's wrapper |
| **`IdentityService`** | whole-realm fence | device, membership and key rows are enforced as they arrive: stale-epoch rejection, removed devices, retired keys. A device that sets a revocation aside keeps trusting what the realm revoked. This is a security invariant, not a parsing one |
| **`FileService`** | whole-realm fence | other services build on its rows and its content plane, and the file tree has an ancestor invariant that a sweeper enforces by deleting. Holding it would dangle everything built on it |
| **A service another service's rows depend on** | whole-realm fence | holding it holds its dependents' meaning. `holdsAlone` is for leaves |
| **A block from a build before Part 2 that is ahead** | held as if it contained every service it is ahead on | its stamp is not scoped. Conservative, and absent between releases |
| **Ledger over budget** | whole-realm fence from that point | bounded storage |
| **A realm on a released 1.0.x reader** | whole-realm fence, forever | the reader is the one that decides, and it has no ledger. Part 2 helps only pairs of builds that both have it |
| **A service this build does not know** | unchanged: its blocks are dropped as unparseable | already true today and not made worse. Q6 |

**What qualifies for `holdsAlone`.** A leaf feature service, checked two ways. Mechanically, by a
test: no type owned by another service has a typed field, a relation element or a `holds` entry
of the candidate's types, and no payload wrapper type is its own. By review, recorded in the
service's KDoc: nothing deletes, rewrites or reports an error because a row of this service is
missing while rows of other services are present. Candidates on a first reading of the service
list: Calendar, Contacts, Timeline, Mail, Photos (it references files; files do not reference
it), Routine, Home devices, Health, Place, Inference. Each needs its own review in H1, and the
list is a starting point, not a result.

So Part 2 does not end the fence. It ends the fence for the services that change most often and
that the rest of the realm does not stand on.

### 4.8 Phases

| Phase | Contents | Verified with | Threat model |
|---|---|---|---|
| **H1: declare** | `holdsAlone` on `service(...)`; the leaf test; the per-service invariant review, starting with one service | `scripts/run-gate.sh --quick`, then full | none |
| **H2: emit** | scoped stamps at every `SyncObserver` seal site and in `RealmRewrapPass`; one block per service group at checkpoint; the restamper's per-entry check; `core-task-composite.md` amended | `scripts/run-gate.sh` (both lanes); a test that a block with a scoped stamp is read correctly by a registry built as a released build's (the upcaster's absent-service rule); `scripts/android-smoke.sh` | **amendment owed**: see below |
| **H3: hold** | the per-block rule in the decode funnel; `H`; the ledger and its budget; the cursor advancing over held blocks on the merged, two-lane, catch-up and shared-realm paths; replay at start. No surface yet: a hold is logged per transition | `scripts/run-gate.sh`; scheduler tests in the style of `SchemaPullFenceTest` (held block not applied, cursor moved, other service applied, replay applies once, crash between ledger write and cursor); a two-device system test over the real relay in `:system-test-utils`; `scripts/android-smoke.sh` | amendment owed for the ledger at rest |
| **H4: surface** | `SchemaHoldStatus`; the banner in apps that announce a held service; Control's row and tray state; the iOS own-verdict read | `scripts/run-gate.sh`; `scripts/android-smoke.sh`; `scripts/ios-smoke.sh --build-only` for the Swift side; a device pass with two emulators on the local relay | none |
| **H5: tails** | the restamper for shared-realm queues; the on-demand read paths returning a typed "needs update" for an ahead block instead of `null` | `scripts/run-gate.sh` | none |

**Threat-model amendments (House Rule 2).**

- **H2** changes something the relay can observe: a checkpoint that touched several service
  groups now arrives as several blocks. A relay that counts blocks per push learns a weak bound
  on how many kinds of data a task wrote. It still sees no service id, no stamp and no sizes it
  did not see before. A37 and T-SE-01 gain a residual for it. If the maintainer judges even that
  too much, the mitigation is to split always into a fixed small number of blocks, which costs
  padding blocks (Q7).
- **H3** adds ciphertext blocks at rest in the local store. Same custody as the pending-block
  queue, to be stated under A37's residual, with the note that the ledger's stamp column is
  per-service information at rest on the device, which the epoch row already is.
- The scoped stamp itself needs a sentence under A37: per-block service scope exists, and it is
  inside the ciphertext for the same reason the epoch vector is.

### 4.9 Does Part 2 depend on Part 1?

**No hard dependency, and Part 1 should still go first.**

- Part 2 works on whatever number the stamp carries. Without Part 1 that number also moves for
  API-only changes, so Part 2 would hold a service for changes that Part 1 would not have fenced
  at all. It would be correct and wasteful.
- Part 1 is about a tenth of the work, touches no sync path, and is the only part that helps
  released builds (§3.5). Part 2 helps only builds that ship after it.
- Part 2's ledger rows are new local types in `SyncService`. Without Part 1's rule that a
  non-synced addition does not move `version`, the first person to add them is one reflex away
  from fencing the fleet.
- After Part 1, how often a hold would engage is measurable: count the data bumps per service
  over a few releases. That number should decide how much of Part 2 to build (Q3).

---

## 5. Open questions for the maintainer

- **Q1. Declared API number, or classified steps?** `core-version-compatibility.md` recommends
  deriving the data version from per-step effect declarations (O3) and lists the choice as its
  open decision D1. This doc recommends a declared `apiVersion` (§3.1) and supersedes VC-2 with
  it (§3.7). **Decided 2026-12-08 (maintainer): the declared number.** It is the smaller change,
  it stops API changes from touching stores at all, and O3's direction-aware classification can
  still be added on top for VC-4. What classified steps would add is expressiveness about the
  *direction* of a data change (an old reader can or cannot read new rows), which matters for
  Part 2 and VC-4, not for telling an API change from a data change, which is the problem here.
- **Q2. A third number for local-only stored rows?** A reshape of a row that is stored and never
  synced moves `version` and can therefore fence peers. **Recommendation: no.** Give such rows a
  new type id instead of reshaping them, and revisit only if it happens more than once a year.
- **Q3. Build Part 2 at all, and how far?** After Part 1 the remaining fences are real data
  migrations of services that sync. **Recommendation: ship Part 1, then H1 and H2** (cheap,
  compatible, and H2's scoped stamp has to be in the field before H3 can help anyone), **and
  decide H3 onward after two or three releases of data-bump counts.** H3 is the expensive and
  risky phase: it changes the invariant that the cursor never passes an unapplied block.
- **Q4. The ledger budget.** **Recommendation: 32 MiB per realm,** counted on block bytes, then
  fall back to the fence. Large enough for weeks of metadata on a leaf service, small enough to
  be invisible.
- **Q5. Should a held service be read-only on this device?** Today's fence allows local edits and
  pushes them. **Recommendation: keep it writable**, for parity with the fence and because a
  read-only mode is a new state in every app. Revisit if overwritten fields show up in practice.
- **Q6. Blocks of a service this build does not have.** They are dropped today, and the cursor
  moves past them, which matters for runtimes with a partial service set. Holding them instead
  would grow the ledger forever on a build that will never gain the service.
  **Recommendation: leave as is, and treat it as its own question** outside this doc.
- **Q7. Is the block-count signal of H2 acceptable?** **Recommendation: yes**, recorded as a Low
  residual under T-SE-01. The relay already sees block counts and timing per push.
- **Q8. `apiFloor` for Mia at the split.** A reshape in place between 1 and 3 suggests 3, which
  refuses a 1.0.2 Mia app against an updated Control with *"Update Mia"*.
  **Recommendation: 3, unless the audit in V2 shows the old client never decodes the reshaped
  composites**, because the alternative is what happens today: admission followed by a misread.
- **Q9. The first `holdsAlone` service.** **Recommendation: Calendar**, as the smallest synced
  leaf with system tests already in `:system-test-utils`, then Photos, where the benefit is
  largest and the file references need the careful review.

## 6. What this doc does not design

- The refusal storm and its cost to Control (`core-version-compatibility.md` §5, VC-0).
- A newer app working against an older Control per call (VC-4), and down-levelling what the proxy
  emits to an older client.
- The downgrade wipe (`core-version-compatibility.md` VC-7). Part 1 makes it rarer by keeping
  API-only changes out of the store stamp. It does not fix it.
- Compaction and the readable floor (`core-schema-evolution.md` §8.3), which is unaffected.

## 7. Follow-ups noticed while reading

- **A 1.0.2 Mia app against a Control built from master.** By the code it is admitted and then
  decodes a reshaped `MiaAnswer` with the old layout (§1). Not device-verified. Worth one
  emulator check before the next Control release, independently of this design.
- **`SchemaPullFence`'s call site comment** in `SyncScheduler.drainAndPull` still says the fence
  does not fence on core-version skew. It has since `core-schema-evolution.md` §7.11.
- **An equal-HLC apply of a `ConflictStrategy.Manual` row marks it conflicted**
  (`SyncProcessor.resolveConflictAndSave`). A block applied twice, which a crash mid-page already
  causes, is then read as a conflict. No type uses `Manual` today; fix before one does (§4.4).
- **`core-schema-evolution.md` §4.1.1** says service dependencies derive from `include(...)`
  edges. A grep of the `*CommonModule.kt` files finds one such edge (file-service includes
  notification-service). The dependency graph §4.7 would want does not exist as data, which is
  one reason `holdsAlone` is declared and reviewed instead of derived.
