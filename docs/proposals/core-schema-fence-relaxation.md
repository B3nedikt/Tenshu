# Relaxing the schema fence: a data version beside an API version, and a hold per service

- **Status:** **Part 1 built** (V1 to V3). V1 (2026-12-19, §3.9): the six slots are
  bounded, a write outside a bound is refused, and the shape baseline pins a data or API class per
  type. V2 (2026-12-20, §3.10): every service declares `apiVersion` and `apiFloor`, and the
  app↔Control announce reads those and no longer the data version. V3 (2026-12-20, §3.11): the
  shape baseline names the numbers a change owes and refuses a data bump over API-only bytes;
  House Rule 9 says the same. ⚠ §3.11 lists what the rules cannot see. **Part 2 phase H1 built**
  (2026-12-20, §4.10): `fenceScope` and the leaf check exist, and no service declared it then,
  because Calendar's review found unattended writers a hold must stop. That is now H3's write
  gate (§4.11, which also decides Q5: a held service is read-only). **H2 built** (2026-12-20,
  §4.12): every block's stamp names only the services it holds, and a lane checkpoint seals one
  block per run of a service group. **H3 built** (2026-12-20, §4.13): the per-block rule, the
  ledger, the replay and the write gate. Inert as a hold until §8.10, since no service declared
  `FenceScope.SERVICE`; a block ahead of this build now fences its realm on arrival. **H4 built**
  (2026-12-20, §4.14): the `SchemaHoldStatus` row, the banner in each app that uses a held
  service, Control's home row, the tray state and the iOS own-verdict read. ⚠ No Swift or web
  surface, and no device pass. **H5 built** (2026-12-21, §4.15): a shared realm's queue is
  restamped, and a read made at the user's request answers with `ReadNeedsUpdateError` where it
  used to finish with nothing. ⚠ No app words that error yet. **Open items closed** (2026-12-21,
  §4.16): the five items §4.15 listed, a whole-track review, and a pass on two emulators with
  Calendar opted in locally. ⚠ §4.16 lists what that review and pass leave to close before the
  first service declares `FenceScope.SERVICE`. **Part 3 (§8) is the plan for that**: five phases,
  F1 to F5, ending with Calendar declaring it. **All five are built (§8.6 to §8.10), F3 in the part F5 needed and F4 but for the hub. Calendar declares `FenceScope.SERVICE` (F5, 2026-12-22, §8.10), and a runtime's version caps reach the block stamp (§8.11).** ⚠ Of the device pass of §8.4 only part of the Android half has been run (§8.12), and the declaration softens nothing before Calendar v3 (§8.10). Two parts
  that ship separately:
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

### 3.9 V1 as built (2026-12-19)

**What exists.**

| Piece | Where |
|---|---|
| `genericData(id, of, isOptional)`, named like `list` and `maybe`. `of` is required, one schema or a non-empty `unionType(…)`, so an unbounded slot is a compile error, not a test failure. The slot's field type is `GenericData<of>`: the bound is an ordinary type parameter, serialized with the schema, and `Field.holds` reads the member ids back. `Field.Schema` keeps its three positional fields, the stored row is unchanged (the store, the serializer and the parser key on the `GenericData` base and ignore the parameter), and the shape baseline pins the base, so no shape moved. `Field.isParameterized` excludes a slot, since the chain evaluator reads a parameterised entity field as a list | `Dsl.kt`, `Field.kt`, `FieldUtil.kt` |
| The six bounds. Preference values: `TBoolean`, `TInteger`, `TString`, `TByteArray`, and whatever its owner marked a `PreferenceValue` (`Setting.VALUE_HOLDS`, shared by both setting rows). The marker is owned by preference-service and has two halves: a trait for composites, and `PreferenceValue.ConstantRoot` as the parent of a constant family, since a constant carries no traits. File-service opts in `PathSyncOverrideSet` and `SyncPolicy`, so preference-service names no type of a service that depends on it. A bound member that is a trait admits every type carrying it, at the write check and in the walk. ⚠ A constant's parent is part of its pinned shape, so the opt-in moved file-service to v7 with an empty step; no stored or sent byte changed. The four `EXTRAS` slots: `TString` | `Setting.kt`, `PreferenceValue.kt`, `SyncPolicy.kt`, `PathSyncOverrideComposites.kt`, `HomeDevice.kt`, `DeviceState.kt`, `Routine.kt`, `RoutineRun.kt` |
| The write refusal: `SessionContext.saveData` throws `GenericSlotViolation` for any origin but `SYNC_INGEST`, before the row is stored | `GenericSlotBound.kt` |
| The walk | `SchemaDataClassification.kt` |
| The baseline line is `typeId\|serviceId\|version\|class\|shape`, and the file ends with one `@open\|host\|field\|type` line per open field (below). A class change and a new open field fail the test until the file is regenerated. A slot with no bound, a bound id that resolves to nothing, or a slot host used as another type's field fails it outright | `SchemaShapeBaseline.kt`, `schema-shape-baseline.txt` |

On the graph `:system-test-utils` wires, 316 pinned types are data and 453 are API-only.

**How the bounds were audited.** Every `PreferenceAdapter` in the tree (eight, of which two live
in file-service) and every construction of `RealmSetting` / `DeviceSetting` outside
`WriteSettingImplementation`: inference's `FeatureSetup` (a `TBoolean`) and file-service-proxy's
`writeDeviceSettingValue`, whose five callers all pass `StringListAdapter` output (a `TByteArray`). For `EXTRAS`: the hub bridge writes a
`TString`, home-device defaults to an empty `TString`, and nothing writes a routine's extras at
all, they are only carried over from the existing row. No web or Swift code writes a setting
except through the Kotlin adapters.

**Where the build departs from §3.2, and why.**

- **A third kind of root: declared peer payloads.** §3.2's roots are stored rows. The block
  payload wrappers (`DataBlockPayload`, `DeltaBatchPayload`, `FileContentManifestPayload`) are
  stored by nothing and parsed by every other device, and the first run of the walk classed them
  API-only. `ModuleConfiguration.registerPeerPayload(typeId)` declares such a type, in code and
  never serialized. The three wrappers are declared.
- **Open fields are pinned, not expanded.** A data field typed `Data`, `Composite`, `Entity` or the
  value base can hold any registered type, exactly as an unbounded slot could. Two exist,
  `DataBlockPayload.value` and `SyncDelta.value`, and what they carry is a synced row, which is a
  root in its own right. The walk records them and does not fan them out. ⚠ Every `api` verdict
  therefore rests on those two fields never being written with an API-only type, which today is
  true by construction of `SyncObserver` and checked by nothing.
- **An ancestor is data, its other subtypes are not.** §3.2's closure reads as if every subtype of
  every reached type were data. Applied to a row's parent that is the whole registry, since every
  composite descends from `Data`. Subtypes are followed only from a type reached as a field's
  type, a slot's entry, a relation's element or a root.
- **A root's traits are data.** A `DataIdProvider` decides the row's key, so a change to one moves
  where a peer's write lands.
- **The per-type version column stays for now.** §3.2 replaces it with a per-service header
  carrying all three numbers. Two of them do not exist before V2, so the header lands there.
- **Stored property values are not typed by the schema.** A property relation declares no value
  type, so the walk cannot follow one. A value stored under a property is data only if it is a
  root itself.
- **The write check looks at the saved row's own slots**, not at rows nested inside it. The walk
  fails the test if a slot's host is ever used as another composite's field type.

⚠⚠ **Owed before V3 may say "do not bump `version`".** The walk is only as good as its roots, and
payloads that reach another device without being a stored row are declared by hand. Three are.
These are classed API-only today and have **not** been audited: the pairing and offer payloads
(`tenshu/sync/pairing/request`, `offerPairingSession`, `pairingInitiation`), `signedHlcTip`,
`tenshu/task/backgroundTask` and `genericSpec`, the contact invitation results, and the composites
exchanged with the relay (`changesResponse`, `tombstonesResponse`, `edgedPush`, `pushedEdge`,
`cascadedTombstonePush`, `reviveEntry`, `syncLogResponse`). The relay ones are a third contract,
gated by `RELAY_PROTOCOL_VERSION` and by neither service number. Until each is either declared
or shown never to leave the device, V3's rule would let a reshape of one pass as API-only.

**Known limits of V1.**

- *Re-saving a peer's wider row is refused.* The ingest exemption covers the apply only. An
  older build that reads a row whose slot a newer peer filled with a type outside this build's
  bound, then saves it again (the routine and home-device update paths re-save `extras`), gets
  `GenericSlotViolation`. Today the realm fence answers it, because admitting a type bumps its
  service. Part 2's hold must keep that true for the slot's host.
- *The refusal is untyped.* `WriteSetting` forwards whatever value its caller sends, so a client
  can cause it, and it surfaces as an `IllegalArgumentException`, not a typed `TError`.
- *The baseline does not pin a bound.* It pins the slot as `GenericData`, so widening `of` to a
  type that is already data, or marking such a type a `PreferenceValue`, changes no line. The
  bump of the admitted type's service is then a review duty and not a test.
- *The write check is uncached.* It resolves the row's schema and looks at each field's type on
  every save that is not an ingest. Not measured; a per-type list of slot fields would remove it.
- *The opt-in cost file-service a version.* A constant's parent is pinned, so `SyncPolicy`'s move
  under the marker is a v7 with no byte changed. `check-web-schema-versions.py` refused to cap a
  service over any changed line, which would have held the site back until the released apps
  knew v7; it now treats a constant that still exists as unchanged, since a constant travels as
  its id (`core-schema-evolution.md` §7.12).

**Verified.** Each guard (the refusal, the ingest exemption, each violation kind, each rule of
the walk including the trait and union rules, the slot's exclusion from `isParameterized`) was
removed in turn and each time a named test went red.

### 3.10 V2 as built (2026-12-20)

**What exists.**

| Piece | Where |
|---|---|
| `service(id, relations, version, apiVersion = version, apiFloor = 1)`. Both new numbers are code-side and never serialized, like `version`. The declaration refuses `apiVersion < version` and a floor outside `1..apiVersion` | `Dsl.kt`, `ServiceSchema.kt` |
| `TENSHU_CORE_API_VERSION` and `TENSHU_CORE_API_FLOOR`, both 1 | `StorageFormat.kt` |
| `currentApiVector`, `currentApiFloors`, `currentApiRequirement` (the last replaces `currentVersionRequirement`). `currentVersionVector` and `currentVersionFloors` are untouched and keep every stored and synced reader | `SchemaVersioning.kt` |
| The client announces its API vector as current and as requirement; the proxy answers and judges with its API vector and its declared floors. The frozen envelope did not move | `SchemaAnnouncer.kt`, `AnnounceSessionImplementation.kt` |

**The seeds.** `apiVersion = version` for every service, by the parameter's default, so no
declaration states it until its first API-only change. `apiFloor` is 1 except where the history
since the release baseline holds a reshape in place or a removal, read from each service's own
version comments:

| Service | `version` | `apiFloor` | The last change an older client cannot survive |
|---|---|---|---|
| `tenshu/identity` | 2 | 2 | v2 reshaped `Member` in place (a real migration step) |
| `tenshu/inference/service` | 12 | 11 | v11 added a required parameter to `downloadModel` (v7 had added a field to `FileTextMatch`, which is returned in lists) |
| `tenshu/mail/service` | 7 | 7 | reshaped in place repeatedly up to v6, and while still at version 1 after the release commit (`SetMailMessageRead`'s parameter, `MailSyncResult`, `MailMessage`), so no number below 7 names one shape |
| `tenshu/file/service` | 7 | 1 | v2 to v5 added; v6 appended a trailing optional parameter to four terminal ops (tolerated, below); v7 moved no byte |
| `tenshu/mia/service` | 3 | 2 | v2 added fields to `MiaAnswer` and `MiaAction`; v3 added an op. §3.1 guessed 3 |
| calendar 2, mapRegion 2, photo 4, timeline 3 | | 1 | every bump added an operation, a type or a derived property |
| every other service, and `:core` | 1 | 1 | never bumped since the baseline |

⚠⚠ **This is the behaviour change of V2.** Before it the announce floor was the migration
chain's floor, which is 1 for every service with a complete chain, so an older app was always
admitted and then misread whatever had been reshaped. A Control with V2 refuses an app below a
floor above with `updateClient`. Against the released 1.0.7 apps (file 5, inference 9, mail 1)
that is every app that announces the inference or mail service, until it is updated. Mail is
not in the default release set.

**What an older client survives, read from the parser.** A composite is positional with no
field count. `BinaryParser` reads an optional field as null when the buffer has already ended,
and a request buffer is exactly its callstack. So a **trailing optional parameter on a terminal
operation** is tolerated: the older client's shorter bytes parse with the parameter null. That
is the file service's v6, and why its floor stayed 1 then (⚠ since raised to 8, for a removal:
`file-remove-bg-upload-variants.md` §10). Nothing else is tolerated. A required
parameter overruns the buffer and the call fails (inference v11). A field appended to a
composite that is returned inside a list shifts every element after the first for a reader that
does not know it (`FileTextMatch`, `MiaAction`). An optional parameter anywhere but the end of
the buffer has the next bytes read as its marker.

**Where the build departs from §3.1 to §3.8, and why.**

- *The seeds are defaults, not twenty declarations.* `apiVersion` defaults to `version`, so a
  data bump carries the API number with it until a service states `apiVersion` explicitly.
  ⚠⚠ **After that nothing moves it for you.** The declaration refuses only a data version
  *above* the API version. A service at `version = 7, apiVersion = 8` that takes a data reshape
  to `version = 8` and leaves `apiVersion = 8` passes, and an app built at API 8 on the old shape
  is admitted. Until V3's rule table reads both numbers, the author of every data bump on a
  service with an explicit `apiVersion` owes the API bump by hand.
- *The core floor is held at the core API version.* §3.4 lets an additive core change leave the
  floor behind. Nothing can yet tell an additive core change from a reshape, and House Rule 9
  still names only `TENSHU_STORAGE_FORMAT_VERSION`, so `CoreApiNumbersTest` fails when the core
  API version falls behind the storage format version or the core floor behind the core API
  version. That keeps what the announce did before the split: any core bump refuses every
  older app. V3 relaxes the second half.
- *Compaction no longer raises the announce floor.* A shortened chain used to raise the floor
  with it. The declared floor ignores chains, so retiring a migration step says nothing to apps.
- *The baseline has no `@service` line yet.* It belongs with the rules that read it (V3), and a
  second change of the baseline's format would have to be taught to
  `check-web-schema-versions.py` again (§3.9).
- *The floors were audited from the version comments, not from the shapes.* The shape baseline
  of the release commit would be the stricter source. V3's first run compares against it.

**Not done.** §3.8 asks for one emulator pass with a released app beside a V2 Control and one
with a V2 app beside a released Control. The mixed-fleet verdicts are covered by
`AnnounceSessionImplementationTest` with a split service; the two device passes are owed.

**Verified.** Each of the six guards (the proxy's vector, the proxy's floor, the client's
vector, the floor's source, the two refusals at declaration) was removed in turn and each time a
named test went red. The core slot's two rules are assertions on constants, all 1 today.

### 3.11 V3 as built (2026-12-20)

**What exists.**

| Piece | Where |
|---|---|
| `@service|id|version|apiVersion|apiFloor` and `@relation|serviceId|propertyId` lines in the pinned file; `:core` is the service `-` with its three constants | `SchemaShapeBaseline.render` / `parse` |
| The rule table: each observed change is one of five kinds and `owedBy` turns the kinds, the pinned numbers and the declared numbers into one line per number that is wrong | `SchemaShapeBaseline.check`, `Violation.NumbersOwed` |
| Regenerating is refused while any number is owed, so it is not a way past the rules | `SchemaShapeBaselineEnforcementTest` |
| House Rule 9 reworded; A37 says the epoch records the data version | `AGENTS.md`, `docs/sync/threat-model.md` |
| An API-only bump moves nothing: the store's recorded versions and row bytes, the block stamp's bytes, the epoch row, the fence's verdict | `SqliteObjectStoreMigrationTest`, `BlockVersionStampTest`, `RealmSchemaEpochBumpTest`, `SchemaPullFenceTest` |

**The table as built.**

| Observed | Kind | Owed |
|---|---|---|
| a `data` type's shape moved, or a `data` type was retired | `DATA_RESHAPED` | `version` and `apiVersion` up, `apiFloor` = `apiVersion` |
| a new `data` type or constant; a type whose class became `data` | `DATA_ADDED` | `version` and `apiVersion` up |
| the same, when no synced root reaches it (a device-local row; added with H3, §4.13) | `LOCAL_ADDED` | `apiVersion` up; `version` must not move |
| an `api` type's shape moved or it was retired; a relation was retired | `API_RESHAPED` | `apiVersion` up, `apiFloor` = `apiVersion` |
| a new `api` type or constant; a new relation | `API_ADDED` | `apiVersion` up |
| optional parameters appended to a terminal operation, return unchanged | `API_APPENDED` | `apiVersion` up |
| `version` up and no `DATA_*` kind observed | | a failure: put `version` back |
| any of the three numbers below its pinned value | | a failure: the numbers only rise |
| pinned types reshaped or retired under a service with no `@service` line | | a failure: restore the line |

**Where the build departs from §3.2 and §3.6, and why.**

- *The tolerated append is its own kind.* §3.2 raises the floor for any `api` reshape. The parser
  reads a trailing optional parameter of a terminal operation as null from an older caller
  (§3.10), so raising the floor there cuts off apps that would have worked: the mistake the first
  seed of the file service's floor made.
- *The per-type version column stays.* §3.2 drops it. `check-web-schema-versions.py` reads the
  release commit's file by column, and the header lines carry everything the rules need.
- *Relations are pinned in the shape baseline*, not judged from `PropertyKindBaseline`, which
  keeps its own question (how a property's value is stored) and its own file. One file means one
  regeneration and one place that knows the service's numbers.
- *Two acknowledgements, both sets in the enforcement test.* `dataBumpsNoLineShows` lets a
  `version` bump through when something stored did change and no pinned line shows it (a stored
  value's meaning, a merger, a slot's bound, which §3.9 notes is not pinned). `classCorrections`
  lets a type move from `api` to `data` with no bump when it was data all along. Each entry is a
  line in a diff with its reason.
- *No migration step is demanded by the baseline.* `ServiceMigrationChainsReachTheirVersionTest`
  already holds that every `version` has one.
- *The core floor is free again.* V2 held it at the core API version by a test because nothing
  could judge a core change. The table now does, for `:core` as for any service.

**The audit owed before V3** (§3.9) was done by reading every `api` line for bytes that persist
or leave the device. Three types were data all along and are now declared peer payloads (the
correction went through `classCorrections`, emptied again once the file pinned them `data`):
`VersionVector` and `ServiceVersion` (serialized into the block stamp and the two synced
schema-version rows, where the walk cannot follow a byte field) and `SignedHlcTip` (the relay
keeps it and serves it to every other device). Cleared: pairing, contact invitation, grant and
recovery payloads (the relay wire for all of them is JSON or text), background task specs (in
memory), the scheduler's rows (already data), the hub (a sync peer through data rows).

**What the rules cannot see.** ⚠⚠ Each of these is an `api` verdict that is not the whole truth.

- *Seven relay wire composites* (`edgedPush`, `pushedEdge`, `reviveEntry`,
  `cascadedTombstonePush`, `changesResponse`, `syncLogResponse`, `tombstonesResponse`) are
  serialized to the relay as bytes. They are classed `api`, so a reshape is told "`apiVersion`
  only", which is right about the data version and silent about `RELAY_PROTOCOL_VERSION`, their
  real gate. A third class would say it. Open question Q10 (§5).
- *A new constant leaves the floor alone*, as §3.2 has it. An older app beside a newer Control is
  then admitted and can be sent an id it cannot resolve. That was already so before the split
  (the announce floor was 1); the split makes it fixable by raising the floor, at the price of
  cutting older apps off for every new enum member. Q11.
- *`:core` types are attributed to `tenshu/app/service`.* `CoreCommonModule` registers that
  service, so the baseline has always judged core types by its version and only three types fall
  to the `-` line. House Rule 9 names the core constants for a core-owned type; the test names
  the app service. Not changed here.
- *`OpenTargetRequest`* travels app to app on iOS in a URL, where no announce runs, so neither
  number gates it.
- *EPC* seals ordinary IPC bytes onto a relay rendezvous to a remote proxy. It announces, so the
  API version is the right gate, but "never leaves the device" is not literally true there.
- *Stored property values* are not typed by the schema graph (§3.9), and services outside the
  graph `:system-test-utils` wires are not judged at all.
- *A retired relation is judged by its pinned owner*, and a type that moves between services
  with its shape unchanged is not observed at all, so a later retirement asks the old owner.
  A relation is pinned by property id alone: one receiver more or fewer of the same id is
  invisible.
- *The tolerated append assumes a terminal operation ends its callstack.* Every caller in the
  tree sends it last and nothing enforces it. An operation chained after one would have its
  bytes read as the missing parameter's marker.

**Verified.** 26 guards were removed in turn (each row of the table, each acknowledgement, each
condition of the tolerated append, each observation, and the data-version read in the store, the
stamp, the epoch writer and the fence) and each time a named test went red.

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
        fenceScope = FenceScope.SERVICE)   // Part 2: safe to set aside without stopping the realm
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
3. `ahead` contains a service whose `fenceScope` is `REALM`: the realm is fenced whole, as in 1.
4. `ahead` is not empty and every member declares `FenceScope.SERVICE`: add them to `H`, set the block aside.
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
  unfenced device would have applied them in. Nothing of this device's interleaves, because it
  does not write a held service (§4.11). `purgeDeadMembers` removes a member only when it is tombstoned *and* absent, so a
  member whose row is merely held is not purged.
- *This device's own writes to a held service* are refused (the write gate, §4.11). Left
  writable they would be pushed at the old shape, and a whole-entity last-writer-wins type would
  overwrite a newer peer's field this build never saw.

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

**What must clear the ledger** (⚠ as built, a relay reset does not: §4.13)**:** a store wipe, leaving or forgetting a realm, and a relay reset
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
`drive-shared-realm-file-model.md`, not re-checked in code), which belong to services that will not declare `FenceScope.SERVICE` (§4.7), so in practice a shared realm keeps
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
| The affected app (Photos, with Photos held), Android and desktop | **Update Control to get new photos.** Photos added on your other devices since [date] will appear after the update. Everything here is safe. Changes to photos wait for the update. | names the runtime owner, never the service (`core-schema-skew-surface.md` §3.1). The Update action and its tri-state route are the fence banner's |
| The affected app, iOS route 1 | **Update Photos to get new photos.** … | the runtime is the app's own. Each app reads its **own** verdict, never a shared row (`core-schema-skew-surface.md` §8.9) |
| Every other app on the device | nothing | their data is current |
| Control home | a passive row: *"Photos is waiting for a Control update"* | Control always shows it; it is the owner |
| Desktop tray | a state below `NEEDS_UPDATE` and above `SYNCED` | a held device must not read as plainly Synced: that is how a fenced desktop went unnoticed for days (`core-schema-skew-surface.md` §8.8) |
| Notification | none | data is safe and the device mostly works. A whole fence still notifies as built |

Rules the copy keeps: say what is still true and only that; never promise that waiting fixes it;
a whole fence outranks a hold, and a refused session outranks both.

⚠ **A held service's listing is stale, not empty, and it is read-only (§4.11).** The banner sits on the
surface whose data is stale and stays until the update, like the fence banner.

### 4.7 What cannot be relaxed

Said plainly, because for most of the realm's structure the honest answer is to keep the fence.

| Case | Answer | Why |
|---|---|---|
| **Core format skew** | whole-realm fence, as today | core covers the serializer, the payload wrappers and every inherited parent field. Nothing in a block is readable |
| **`SyncService`** | whole-realm fence | it owns the block payload types themselves and the rows that steer sync (the epoch, device schema versions, compaction receipts). A build behind on it cannot open any block's wrapper |
| **`IdentityService`** | whole-realm fence | device, membership and key rows are enforced as they arrive: stale-epoch rejection, removed devices, retired keys. A device that sets a revocation aside keeps trusting what the realm revoked. This is a security invariant, not a parsing one |
| **`FileService`** | whole-realm fence | other services build on its rows and its content plane, and the file tree has an ancestor invariant that a sweeper enforces by deleting. Holding it would dangle everything built on it |
| **A service another service's rows depend on** | whole-realm fence | holding it holds its dependents' meaning. `FenceScope.SERVICE` is for leaves |
| **A block from a build before Part 2 that is ahead** | held as if it contained every service it is ahead on | its stamp is not scoped. Conservative, and absent between releases |
| **Ledger over budget** | whole-realm fence from that point | bounded storage |
| **A realm on a released 1.0.x reader** | whole-realm fence, forever | the reader is the one that decides, and it has no ledger. Part 2 helps only pairs of builds that both have it |
| **A service this build does not know** | unchanged: its blocks are dropped as unparseable | already true today and not made worse. Q6 |

**What qualifies for `FenceScope.SERVICE`.** A leaf feature service, checked two ways. Mechanically, by a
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
| **H1: declare** | `fenceScope` on `service(...)`; the leaf test; the per-service invariant review, starting with one service | `scripts/run-gate.sh --quick`, then full | none |
| **H2: emit** | scoped stamps at every `SyncObserver` seal site and in `RealmRewrapPass`; one block per service group at checkpoint; the restamper's per-entry check; `core-task-composite.md` amended | `scripts/run-gate.sh` (both lanes); a test that a block with a scoped stamp is read correctly by a registry built as a released build's (the upcaster's absent-service rule); `scripts/android-smoke.sh` | **amendment owed**: see below |
| **H3: hold** | the per-block rule in the decode funnel; `H`; the ledger and its budget; the cursor advancing over held blocks on the merged, two-lane, catch-up and shared-realm paths; replay at start; **the write gate** (§4.11): while a service is in `H`, a local save or delete of one of its types is refused with a typed error. No surface yet: a hold is logged per transition | `scripts/run-gate.sh`; scheduler tests in the style of `SchemaPullFenceTest` (held block not applied, cursor moved, other service applied, a write to a held type refused and a write to any other type accepted, replay applies once, crash between ledger write and cursor); a two-device system test over the real relay in `:system-test-utils`; `scripts/android-smoke.sh` | amendment owed for the ledger at rest |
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

### 4.10 H1 as built (2026-12-20)

**What exists.**

| Piece | Where |
|---|---|
| `service(..., fenceScope = FenceScope.REALM)`, code-side like the version numbers. ⚠ Nothing acts on it before H3 | `Dsl.kt`, `ServiceSchema.kt` |
| The leaf check: for a service, the data walk is started from every root the service does not own, and whatever it reaches that the service does own is a problem. Plus: it owns no peer payload, and it is not named realm-only | `ServiceFenceEligibility` |
| Every declaring service is held to it, over the baseline's graph. The realm-only services are sync, identity and file, with §4.7's reasons, and app, whose grant and registration rows are permission rows | `ServiceFenceEligibilityEnforcementTest` |
| The same test pins which services are not leaves by shape, so the check cannot go quiet | `theServicesTheRestOfTheRealmStandsOnAreNotLeaves` |

**The walk's verdict on today's graph.** Not leaves by shape: app (it carries the core types),
file, notification, preference, sync. Identity is a leaf by shape and is kept from being held
only by the realm-only list, which is the point of that list: its reason is what it does with
rows, not what they look like. Every other service in the graph is a leaf by shape: calendar,
contact, health, home device, hub management, inference, ingest, logging, mail, map region, mia,
photo, place, routine, storage, task, timeline, and three that own no types at all (file system,
sync schedule, realm data). That is the mechanical half only.

**The first review: Calendar does not qualify yet.** No service declares `FenceScope.SERVICE` in this
phase. Calendar is a leaf, its rows reference nothing outside the service but device ids, and
its readers (Mia's name lookup, the app's routes, the web editor) accept a missing or stale row.
Unattended writers break the claim:

- `seedDefaultCalendar` writes the Personal calendar when there are no calendar rows and the
  default is unset or names the first calendar. A device paired while Calendar is held has no
  calendar rows, and its write lands on the realm's Personal calendar (name, colour, the
  lock-screen flag) by last-writer-wins. This is the known window in `tech-debt.md`, which a hold
  makes open-ended.
- The six-hourly subscription refresh upserts the feed's events, deletes the events the feed no
  longer names, and rewrites each whole `CalendarSubscription` from the stored row even when the
  feed is unchanged. From frozen state that reverts a newer peer's edits four times a day. It is
  the case Q5 asks about, but periodic and with nobody watching.
- **Not yet ruled out:** the mirror refresh (`ApplyExternalEvents` deletes, and
  `CalendarMirrorStamp` is synced) and reminder delivery, which writes `ReminderState`. The
  review is not complete until each is read against a hold.

None of them can stand down before the hold exists, which is H3's `H`. H3 therefore carries a
write gate (§4.11) that stops all of them at once, without each having to ask. The order is: H3
builds the hold and the gate, the review is finished against the gate, then Calendar declares.
The service's declaration carries the review as a comment.

⚠ This changes what H1's review is for. §4.7 asks whether anything *deletes or errors* on a
missing row. The findings are a different thing: writers that take stale or absent rows for the
truth and push. **The review question for every candidate is "what writes this service's
rows with nobody asking, and from what?"**

**A correction to V1's walk, found here.** The data walk followed a trait schema's own fields
(what the trait requires of its carrier) as if rows stored them. Through them it reached the root
trait as a value, which stands for every type that carries any trait, so every service looked
embedded in every other. A trait's descriptor fields are no longer followed. Eight types that
only that path reached are now classed `api`: the root trait and the sync and conflict strategy
constants, which describe a schema and are in no row.

**What the leaf check cannot see.**

- *Ids kept as strings.* Calendar's two preference rows hold calendar ids. Nothing typed points
  at Calendar, so the walk is right that the rows parse, and silent on what reads the id.
- *A named subtype of a primitive* owned by the candidate counts only where another service's
  row names it (a field, list element, union member or slot of that type). ⚠ A field, list or
  slot of the plain primitive could still be handed a named subtype by code, which writes the
  subtype's id in a list, union or slot. The walk does not follow that.
- *Ownership is per module configuration.* A type registered in a configuration with no service
  has no owner and is never attributed to a candidate.
- *Property values* and services outside the graph, as for the baseline (§3.9).

**Verified.** Each guard of the check (the field, list and slot edges, the inherited parent, the
foreign constant family, the peer payload, the realm-only list, judging only declaring
services, skipping primitive subtypes, the trait descriptor rule) was removed in turn and each
time a named test went red.

### 4.11 The write gate (decided 2026-12-20, built in H3)

While a service is held, this device does not write its rows. A save or a delete of a type the
held service owns is refused in the proxy with a typed error, whoever asks: an app, a scheduled
job, a launch seed, an importer. Reads are untouched, and so is every other service.

**Why.** H1's Calendar review found that the hazard of a hold is not code that deletes on a
missing row. It is code that takes frozen or absent rows for the truth and writes: a seed that
sees an empty store, a refresh that rewrites whole rows from what it has. Each such write is at
the old shape and lands on a newer peer by last-writer-wins. A review can find these one service
at a time and can miss one. The gate makes the whole class impossible, so the review no longer
has to be complete to be safe.

**What it settles.**

- **Q5 is answered: a held service is read-only on this device.** This reverses Q5's earlier
  recommendation. The cost named there stands: apps need a state for it. H4's surface carries
  it, and the typed error is what an app shows until then.
- The gate sits where every write already passes, beside the grant check, and asks the same
  question the reader's rule asks: does this type's owning service belong to `H`. It needs no
  per-service code.
- Tombstones arriving from peers are still applied (§4.3). The gate is about this device's own
  writes only.

**What it changes about `fenceScope`.** With the gate, most of what the per-service review
protects against holds by construction, and the declaration could be derived from the leaf check
plus a short realm-only list. That is not done yet: `fenceScope` stays an opt-in declaration
until the gate exists and has been watched. Deriving it would also want the leaf check to refuse
references, so nothing elsewhere acts on a pointer that dangles during a hold. ⚠ Still outside
both: ids kept as plain strings, and a service that reads frozen rows and writes its own from
them.

### 4.12 H2 as built (2026-12-20)

**What exists.**

| Piece | Where |
|---|---|
| The scoped stamp: the frozen `VersionVector` restricted to the services whose types the payload's values contain, each at this build's data version, plus the core number | `BlockStampScope` |
| Every production seal uses it: the per-save block, the lane batch, the content manifest and its re-keyed copy, the re-wrap pass, the restamper's reseal | `SyncObserver`, `RealmRewrapPass`, `PendingBlockRestamper` |
| A lane checkpoint and the journal replay seal one block per **run** of a service group | `SyncObserver.sealBatch` |
| The restamper recognises a current block by its entries, since scoped stamps share no bytes. A full stamp from this build passes too, so blocks queued before this build are not resealed | `PendingBlockRestamper.isCurrent` |

**Runs, where §4.2 said groups.** §4.2 has a checkpoint seal one block per service group. As built
it seals one block per run of consecutive deltas with the same services. Blocks are applied in
the order sealed, and a receiver drops a property delta whose entity it has not yet applied
(`SyncProcessor.attachPropertyAndSave`). Collecting a group from across the batch would seal a
property ahead of the entity staged before it; the single block used to keep that order for free.
The cost: a task that interleaves groups pays one block per switch. A property counts as its
owner's service, so an entity and its own properties stay in one run, which is the shape of
every bulk producer today.

**What a stamp names.** Every composite and entity type in the payload's value graph, every
constant and value type a service owns, plus the property a wrapper carries a value of, each
attributed to its owning service. Consequences worth knowing:

- The payload wrapper is in the graph, so **sync is in every stamp**.
- Core types are attributed to the app service (§3.11). A lane delta carries a core clock, a
  composite, so **a batch names app as well**. App is pinned and never ahead.
- A core scalar (a plain string, a number) names nothing: the core number answers for it, and
  counting it would put app in every stamp and make the entry say nothing. This is the line the
  leaf check draws (§4.10): a named value type counts, a plain primitive does not.
- Service-owned constants and value types are an addition to the epoch writer's walk, which
  collects composite types only. A reader that does not know one cannot parse past it. The realm
  epoch is unchanged.
- A property block holds a bare value, so only the property's id says whose it is.

**The stamp cache on released readers, measured.** Released builds keep the last 16 parsed
stamps, and scoped stamps raise the number of distinct stamps from one per emitting build to one
per build and service combination. Parse cost is linear in the entries (JVM, this graph):

| Stamp | Bytes | Parse |
|---|---|---|
| all 26 services (today's) | 1,431 | 151 µs |
| 3 services | 191 | 15 µs |
| 2 services | 137 | 10 µs |

So a cache miss on a scoped stamp costs about a tenth of what the cache was built to avoid, and
the 80 ms measured on a phone for a full stamp scales to a few milliseconds. Stamps are scoped
exactly, with no coarsening. Every block is also about 1.2 kB smaller. This build's own cache
holds 64. ⚠ Not measured on a phone.

**What an older reader does with a scoped stamp.** What it always did: `PayloadUpcaster` reads a
service absent from the stamp as absent from the payload. `HistoryUpcastTest` already sealed its
blocks with one-service stamps, so that rule was under test before this phase.

**Not built here.** Nothing reads the scope to decide anything: that is H3's per-block rule.
Until then a scoped stamp changes no behaviour on any reader.

**Limits. H3 must close the first two before it trusts a stamp.**

- ⚠ *A module that registers several services* attributes all its types to the first
  (`SchemaRegistry.owningServiceOf`), so the file system, schedule and task services are never
  named. Safe for the upcaster, because every migration chain today sits under a first-declared
  service, and nothing pins that.
- ⚠ *The walk stops at 32 levels* and says nothing when it does.
- A type no service owns contributes nothing. The core number covers core shapes.
- The walk reads values, so an absent optional field names nothing. That is correct: its bytes
  are not in the block.
- *A released build that scans a queue this build filled* reseals each scoped block with its own
  full stamp, since it compares stamp bytes. That needs a downgrade, and the result is a valid
  block.
- Shared-realm queues were outside the restamper until H5 (§4.15).

**Verified.** Twelve mutations (a group collected across the batch, runs never split, scalars
left out, core scalars counted, the property's owner left out, the full stamp, a wrong version, both restamper verdicts
forced, the three seal sites unscoped) each fail a named test in `ScopedBlockStampTest`
(in `RealmSchemaEpochBumpTest.kt`) or in `PendingBlockRestamperTest` (in `HistoryUpcastTest.kt`).

### 4.13 H3 as built (2026-12-20)

**What exists.**

| Piece | Where |
|---|---|
| The per-block rule of §4.3, the ledger, its budget, the replay and the write gate | `SchemaHold` |
| The ledger row: one set-aside block as received, its realm, its arrival order and why it waits | `HeldBlock`, in the `SyncService.Collections.HELD_BLOCKS` array |
| The rule's place: after the bound envelope open, before the payload parse; and once more on the parsed payload | `SyncProcessor.ingest` |
| The fence verdict lets a service that may be held alone be held, and adds what a ledger fences | `SchemaPullFence.verdict` |
| A slice of each realm's ledger replayed per tick, before the verdict | `SyncScheduler.replayHeldBlocks` |
| The write gate's seam, asked by `SessionContext.saveData`, `deleteData` and `deleteAllData` | `ProxyContext.localWriteGate` |
| A block fetched by id is applied on a fenced realm, so a fenced device can still renew its entitlement | `SyncProcessor.processFetchedBlock` |
| The typed refusal | `ServiceHeldError` |
| An equal-HLC apply is a no-op for every strategy, which closes the `Manual` case §4.4 names | `SyncProcessor.resolveConflictAndSave` |

⚠ **No production service declared `FenceScope.SERVICE` at H3** (Calendar does since §8.10), so
nothing was held in production and the gate refused nothing. What did change for every device: a block stamped ahead on the core
format or on any service is no longer parsed. It is kept, and its realm stops pulling at once,
where before it was parsed, dropped or garbled, and lost until the epoch row caught up.

**Where the built thing differs from §4.3 to §4.5.**

- **The cursor needed no change.** All four pull paths (merged log, separate lanes, catch-up,
  shared realms) hand each block to the processor and move the cursor past the page afterwards,
  whether or not a block was applied. The rule sits in the processor, so a set-aside block is
  written to the ledger inside that call and the pull loops are untouched.
- **The ledger row is its own transaction, not the page's.** It is written before the processor
  returns, so before the cursor moves. A crash in between serves the page again, and the row is
  keyed by realm and block id, so the second serve replaces it.
- **A fenced realm keeps the rest of its page.** Once a block fences the realm, every later
  block of that realm is set aside unparsed (recorded as waiting behind a fence), because the
  cursor passes a served page as one. Pulling stops from the next tick. After the update, a
  pulled block goes on joining the ledger until the replay has drained those rows, so a newer
  write is never applied ahead of an older one that still waits.
- **The budget is soft by one page,** for the same reason: the block that crosses it and the
  rest of its page are kept, then the realm is fenced.
- **Arrival order, not relay sequence.** A block does not carry the sequence it was served at.
  The row carries a store-wide counter, which is the order the relay served them in.
- **The block is kept as serialized bytes.** A nested block has an identity of its own and would
  be stored as its own row under the block's key.
- **Held is per realm; the write gate is per device.** A write does not say which realm it will
  land in, so a service held in any realm is read-only everywhere on this device.
- **The gate refuses every origin but a peer's block,** a locally derived projection included.
  ⚠ It stands on the `SessionContext` writes, which are the ones that emit a block. A proxy that
  writes the database directly is not asked; such a write is never pushed.
- **A retired key's block past its cutoff is rejected before its stamp is judged.** Otherwise a
  removed member's block, stamped ahead, would be kept and could fence the realm.
- **A kept block that cannot be read back is never dropped.** The cursor is past it, so the row
  is its only copy. It stays, and its realm stays fenced.
- **One replay pass per process, 64 blocks per realm per tick.** What this build cannot read now
  it cannot read until it is replaced. The pass carries the services that stay held behind the
  blocks it has passed over, so a readable block never overtakes an unreadable one of its service.
- **A block that no key opens is kept,** and the pass waits: the realm is locked or its key is not
  here yet. One that opens and is then dropped by the ordinary rules leaves the ledger.
- **A relay reset does not clear the ledger,** against §4.4's list. Its blocks are authentic blocks
  of the realm's keys, and a re-pull from zero only writes the same rows again. Leaving a shared
  realm clears that realm's rows and forgetting the device clears all of them
  (`RealmRegistry.onRealmForgotten`, `onDeviceForgotten`).

**The baseline learned what §4.4 assumed.** §4.4 says the ledger's row types owe no data bump.
The check as Part 1 built it disagreed: a new type with a `DataIdProvider` was "new stored or
synced" and owed `version`, which would have fenced every older device over a ledger that
never leaves this one. A module now declares such a row with `registerDeviceLocal(typeId)`,
beside `registerPeerPayload`. A new type that only declared rows can contain is `LOCAL_ADDED`:
`apiVersion` only, and a `version` bump for it is refused. Undeclared, a stored row is taken for
data as before, and a type that any other row can contain is data whatever is declared. A
*reshape* of a device-local row still owes the data version, since `SchemaMigration` runs on it
(Q2 stands). `SyncService` went to `apiVersion` 2.

**Limits.**

- ⚠ The on-demand read paths (`processSyncBlockAsync`, the content stream) do not consult the
  hold. They fetch one entity's blocks at the user's request and parse them as before. Closed
  in H5 (§4.15).
- ⚠ The two limits §4.12 records for a stamp stand: a module with several services names only
  its first, and the value walk stops at 32 levels. Step 5 of the rule reads the parsed payload
  with the same walk. §4.12 asked H3 to close both; H3 did not, since neither can matter while
  nothing declares `FenceScope.SERVICE`. Both must be closed before a service does.
- ⚠ **A build that stamps every block with its full vector fences an older reader sooner than
  the epoch did:** on its first block of any kind, where the epoch fenced only once it wrote a
  row of the service that is ahead. Builds from H2 on name only the services a block holds.
- A shared realm's epoch holds its services from the first tick, not from process start; the
  personal realm's from process start.
- A block that no key opens keeps its realm's replay waiting, and while rows wait behind a
  fence the realm's pulled blocks join them. Nothing gives up on a key that never arrives.
- A block whose apply throws stops that realm's replay for the tick and is tried again on the
  next. The pull goes on; what stays in the ledger keeps its service held or its realm fenced.
- ⚠ On iOS route 1 several app runtimes share one store. One that lacks a module would replay a
  block it cannot parse as an ordinary drop. Not verified on a device.
- The ledger is read whole once per process to rebuild what is held, up to the budget per realm.
- A hold is logged once per transition and has no surface (H4).
- ⚠ **Not built: the two-device system test over the real relay** that §4.8 asks for. It needs two
  runtimes with different versions of one service in one test process, which the system-test
  harness does not offer. The scheduler-level tests below stand in for it.

**Verified.** `SchemaHoldTest` (the rule, the epoch's half, the gate, the ledger and its replay,
a whole fenced realm applied after the update, a second realm, the retired key, the unreadable
row, the fetched block, the crash repeat on a `Manual` type) and `SchemaHoldSchedulerTest` (the cursor moves, the realm
keeps pulling, a fencing block stops the next pull, a tick replays, the production wiring
installs the gate). ⚠ Not tested: a replay after a crash between two deltas of one batch, which
§4.4 asks for; a throwing apply during replay; a failed ledger read at start.

### 4.14 H4 as built (2026-12-20)

A held service now has a surface. It was inert in production when this was written, for the
reason §4.13 gives: no service declared `FenceScope.SERVICE`. Calendar does since §8.10.

**The row.** `SchemaHoldStatus` (`tenshu/sync/schema/holdStatus`) is one row with two fields: its
key and the held service ids, sorted and comma-joined. `SchemaPullFence.publishHold()` writes it
when the set differs from what this process last wrote, from every `evaluate()` and once more
after the tick's pulls, since a pull is where a block first holds a service. It lists what is
held in **any** realm (`SchemaHold.heldAnywhere()`): an app shows a service's rows from every
realm in one listing. No row means the proxy has not judged yet, which every reader treats as
unknown, never as "nothing held". The same value goes to `SyncHealthHolder.observeSchemaHold()`.
A tick that returns before the pull (locked, not set up, paused) publishes too: the row needs no
keys, and forgetting the device empties the hold while leaving sync disabled. A failed write is
logged, never thrown into the tick, and tried again on the next call; the holder is told first.
⚠ The row is persisted, so a row from the previous process is read as current until this
process's first tick. That tick rebuilds the hold from the ledger, which is the same answer
unless the update that just landed lets the replay empty it.

**Numbers (House Rule 9).** The sync service's `apiVersion` went 2 → 3 for the new type and its
`schemaHold` relation; its data version did not move. The row is declared with
`registerDeviceLocal`, and that needed one change to the baseline's rule: a service relation
whose type reads only declared device-local rows is now a device-local root too. Before, the
relation an app reads the row through made the row count as synced, and the baseline asked for a
data bump that would have fenced every older device over a row that never leaves this one. A
relation that also reads any other type is still an ordinary root, and a declaration on a type
that carries `Syncable` is ignored.

**Who shows it.** `SyncService.heldServices(shown)` narrows the row to the service ids the app
passes: the ones its banner's words speak for. ⚠ This is narrower than §4.6's "a held service is
one it announces", on purpose. An app announces every service it reads: Drive registers
timeline, health and contact beside file, and Photos registers contact and place. A banner that
says "files can't be changed on this device" over a held Timeline service would be false, and in
Drive it would outrank a full realm. So each app names its own:

| App | Shows a hold of |
|---|---|
| Drive | file |
| Photos | photo, file |
| Fit | health |
| Maps | place |
| Mail | mail |
| Contacts | contact |
| Calendar | calendar |
| Timeline | timeline |
| Mia | every service it registers; its sentence says "some of your data" |

The consequence: a held service that an app only reads beside its own data is not mentioned in
that app (held Contacts in Mail's address completion). Its rows there are stale and say
nothing. Each app binds the read into `MutableSchemaSkewSource.bindHold`, and
`ControlReachability(schemaHold = …)` reports `UnreachableReason.Held(update, serviceIds)`.
`SchemaHoldSurfaceWiringTest` keeps Mia the only caller that passes its whole registry.

**Precedence.** On a reachable device: a fence, then a hold. A refused session and a dead channel
outrank both, because the row is stale behind either. `Held` ranks with `Fenced` in
`evaluateSuiteSyncProblem`: below locked and device-unrecognised, above storage. It is not a wall
anywhere, and waiting does not fix it (`waitingWillFix`).

| Surface | What was built |
|---|---|
| Photos, Fit, Maps, Mail, Contacts, Calendar, Timeline | a `Held` branch in the app's Control banner, English and German, four sentences each by who hosts the runtime (Control, the app, both, unknown). The fence banner's icon and Update button |
| Mia | the strip that showed only `Fenced` shows `Held` too, in its own words: part of the data is waiting and the rest is current |
| Drive | its own path: `SyncBannerState.UpdatePending`, shown for a held file service only, directly under the fence and above the transfer states, because a held file service refuses writes |
| Control home | `SchemaHoldRow`, a passive card in neutral colours under the fence banner. Hidden while the device is fenced |
| Desktop tray | `SyncStateCode.UPDATE_PENDING`. It takes `SYNCED`'s place and nothing else's. A line in the macOS, Windows and Linux trays, not tinted as a warning |
| iOS route 1 | `FirstPartyLocalRuntime.Base.ownSchemaHold(shown)`, this runtime's own verdict narrowed the same way, bound in Fit, Maps, Contacts, Timeline and Mail |
| Notification | none, as designed |

**Where this differs from §4.6.**

- **No date in the copy.** §4.6's sentence says "since [date]". The row carries no date, so the
  banners say that new items from the other devices will appear after the update.
- **Control's row names no app.** §4.6 writes *"Photos is waiting for a Control update"*. Nothing
  maps a service to the app that shows it (the same section says so), and Control holds only
  service ids. The row says some data is waiting.
- **The tray state replaces only `SYNCED`.** §4.6 asks for a state below `NEEDS_UPDATE` and above
  `SYNCED`. Offline and Syncing still win, since they say what sync is doing right now.

**Not built, and what each means.**

- ⚠ **No Swift surface.** No Swift code draws the fence banner either: Swift reads only whether
  Control is reachable. The Kotlin read is in place for the iOS apps that render their banner in
  shared Compose; a SwiftUI screen shows nothing for a hold, as it shows nothing for a fence.
- ⚠ **Mia on iOS** reads only the fence (`deviceFenced`), so its answers do not mention a hold.
- ⚠ **No web surface.** Web Drive reads `sync.schemaFence` through the gateway and has no read of
  the hold row.
- **Home** shows nothing. It binds no fence either, by its own design.
- **Photos, Calendar and Drive on iOS** bind no hold. Photos and Calendar have no route-1 fence
  surface; Drive's iOS read surface builds its ViewModel with the default, which is "nothing held".
- ⚠ **Control on iOS reads the shared row** through `TenshuSyncRepository.schemaHold()`. On route
  1 every app's runtime writes that row, each from its own verdict, so Control's home row there
  can show a sibling's. Not verified on a device; the fence banner has had the same read.
- ⚠ **The Windows tray's test was extended and not run**: there is no .NET SDK on the build
  machine. The macOS tray source type-checks; its strings are English only, as before.
- ⚠ **No device pass.** §4.8 asks for two emulators on the local relay. With no service
  declaring `FenceScope.SERVICE`, two real builds cannot produce a hold, so the pass has nothing
  to show until a service declares it. The same gap as H3's missing two-device system test.

**Verified.** `SchemaHoldTest` (the row is unknown before the first verdict, lists what is held,
is written once per change, clears, covers every realm, survives a restart) and
`SchemaHoldSchedulerTest` (the tick that pulls the block writes the row and tells the holder);
`SchemaHoldRelationLocalTest` (an app reads the held services it declares and no others, over the
client chain); `UnreachableReasonTest`, `SchemaHoldSourceTest`, `SuiteSyncProblemTest`,
`ControlBannerPostureTest`, `WaitingWillFixTest`; `SyncBannerTest` and
`SuiteSyncOrderMatchesDriveTest` for Drive; `SchemaHoldRowViewModelTest`, `SyncStateCodeTest`,
`ControlTrayModelTest`; Mia's `FencedBannerTest`; `SchemaShapeBaselineTest` for the relation rule
and for a declaration on a type that syncs, which is ignored.
Two source scans guard the wiring no behaviour test can see: `SchemaHoldSurfaceWiringTest` (every
app that binds the fence binds the hold, and passes it on) and
`RouteOneOwnSchemaFenceWiringTest` (no route-1 runtime reads the shared hold row). ⚠ The seven
per-app banner branches have no test of their own beyond compiling against their string keys.
⚠ Not tested: a failed write of the row, and `FilesScreenViewModel` fed a hold end to end (only
`SyncBanner.evaluate` is).

---

### 4.15 H5 as built (2026-12-21)

The two tails of §4.8's last row.

**A shared realm's outbound queue is restamped.** `PendingBlockRestamper.restampShared(realmId,
queue, realm)` runs the personal pass's repair over one shared realm's queue, once per realm and
process. `SyncScheduler.drainSharedRealms` calls it right before that realm's drain reads the
queue, so a realm restored late (a device that started locked) is still repaired before its
first push. A failed repair is logged and the realm drains as queued. Three things differ from
the personal pass:

- **The key.** A block is tried under the realm's current key and then each retired one, and is
  resealed under the key that opened it. A block queued across a rotation therefore stays under
  the retired key: moving it to the current key is the re-seal pass's work
  (`RealmRuntime.queuedAcrossRotation`), and this pass changes a block's encoding only.
- **The device.** The upcast runs as the realm's device id. A migration step may write the
  device id into what it rebuilds, and the personal id inside a shared realm's block would link a
  member's personal realm to the share (threat model T-GR-05). The personal pass keeps the
  personal id.
- **Still inert without migration chains,** as the personal pass is: no chain, nothing to upcast
  from.

**A read made at the user's request says why nothing arrived.** Three paths used to parse what
they fetched whatever its stamp said, and finish with nothing when that failed: the entity-block
fetch (`SyncProcessor.processSyncBlockAsync`), the content-plane manifest fetched by content id
(`resolveContentManifest`), and both ways of opening a content stream. Each now reads the stamp
before the payload, as the pull does.

| Path | A block or manifest ahead of this build |
|---|---|
| `OnDemandResolution.resolve`, entity blocks | not parsed; when a block bound to this entity is ahead and no readable content for the requested property arrived in the same fetch, `TResult.Failure(ReadNeedsUpdateError)` |
| `OnDemandResolution.resolve`, manifest by content id | `TResult.Failure(ReadNeedsUpdateError)` |
| `openContentStream`, either route | the op throws `ReadNeedsUpdateError` |
| `contentChunkRefs` (the reclamation sweep) | `null`, "cannot name them", as before |

`ReadNeedsUpdateError` (`tenshu/sync/service/error/readNeedsUpdate`) carries the ahead service
ids. It is a new type, so `SyncService.apiVersion` went 3 → 4 and the floor did not move.

- **A parsed block that carries rows of a service held alone is refused too**, so an on-demand
  read cannot overtake that service's blocks in the ledger. This is step 5 of §4.3. A manifest
  is exempt: the pull never applies one, so it overtakes nothing, and both manifest routes judge
  by the stamp alone. ⚠ A realm fenced as a whole does not stop a readable row of the fetched
  entity here, which is what these reads did before the hold existed.
- ⚠ **A manifest's stamp names the service that owns its property.** After a data bump of the
  file service, an older device cannot read any manifest the newer device writes, although the
  manifest's own shape is unchanged: new files, thumbnails and previews backfilled for rows the
  older device already has, and content re-emitted at the same address. Those reads delivered
  bytes on a fenced device until now. That is §4.2 applied to manifests, and it is the one way
  this phase removes a read that worked.
- **Nothing is set aside by a read.** The pull owns the ledger and is served the same block in
  its own order. A read judges one block and writes no row.
- ⚠ **An ahead manifest is never "absent".** `ManifestLookup.Ahead` is decided before `Absent`
  and `Refused`, so it never reaches the content repair, which would re-upload over it.
- ⚠ **An unparsed block cannot say what it held.** When an entity's fetch returns an ahead block
  and no readable content, the read fails with "needs update" even if the ahead block was a row
  and the property simply has not been uploaded yet. The device is behind on that entity either
  way. When readable content arrives beside an ahead block, the read succeeds.
- A processor wired without a `SchemaHold` (tests, tools) reads no stamp here and behaves as
  before.

**Not built.**

- ⚠ **No app words `ReadNeedsUpdateError`.** The callers of `resolve` (thumbnails, previews, the
  offline keeper, share links, mail attachments) already receive a `TResult` and were not
  changed, so they see one more kind of failure. Each caller's handling of it was not audited,
  and no screen says "update to open this" yet.
- `SyncObserver`'s own manifest checks (`contentResolvability`, `ensureContentOnRelay`) were not
  touched. They answer "unknown" for a manifest they cannot open, which is the safe answer.

**Must be closed before the first service declares `FenceScope.SERVICE`.** Collected here from
§4.12 to §4.14. All five are closed in §4.16, which carries the list that replaces this one:

- A module that registers several services stamps only its first (§4.12).
- The stamp's value walk stops at 32 levels and says nothing (§4.12).
- Drive, Photos and Calendar on iOS bind no hold, so a held service there shows no banner while
  its writes are refused (§4.14).
- Control on iOS reads the shared hold row, which a sibling runtime can overwrite (§4.14).
- The two-emulator device pass of §4.8, which needs a service that can be held.

**Verified.** `PendingBlockRestamperTest` (a shared block resealed under the realm's key and
never the personal one, once per process, as the realm's device, a retired key kept) and
`SharedQueueRestampWiringTest` (the scheduler's drain pushes the resealed block), both in
`HistoryUpcastTest.kt`. `SchemaHoldTest` for the entity-block read and the stream;
`ContentManifestBindingTest` for the manifest by content id, the stream over it, the resolver's
failure and the sweep. Seventeen mutations each fail a named test. ⚠ Not tested: the requested
property's content beside an ahead block succeeding, a manifest block of a held service being
read, a refused block leaving the clock alone, a shared realm's on-demand read (the per-realm
processor takes the same path, with its own hold key), a shared-queue block dropped by decision,
and the scheduler's catch around the shared repair.

### 4.16 The open items, closed (2026-12-21)

The five items §4.15 listed, two findings of a review over the whole track, and what that
review and the device pass leave open.

**The five items.**

- **A module with several services.** `SchemaRegistry.owningServicesOf(typeId)` answers with
  every service registered in any module that registers the type, and the stamp
  (`BlockStampScope`) and the write gate use it. A stamp may now name more than a block holds,
  never less. ⚠ The cost: every block names `tenshu/sync/scheduleService` and
  `tenshu/task/service` beside the sync service (the wrapper is a sync type), and a block with a
  core composite names `tenshu/realmData/service` beside the app service. A data-version bump of
  one of those fences older devices on every block. All of them fence the whole realm already.
  `ServiceFenceEligibility` refuses `FenceScope.SERVICE` for a service that shares its module
  (`moduleSiblingsOf`), so `tenshu/file/service` can never be held apart from `tenshu/file/system`.
- **The 32-level walk.** `containedTypeIds` takes `onCutShort`; the stamp names every declared
  service when the walk was cut short. A scalar is read at any depth, since nothing lies below it.
- **iOS, every route-1 app.** The strip every iOS app already mounts (`RealmStorageBanner`, fed
  by `RealmStorageSurface`) says when a service the app shows is held: "Update this app to get
  everything. …". Each runtime names its services in `Config.heldServicesShown` (`null` means
  every service the runtime registers; Home names none). English and German in the ten string
  catalogs. The verdict is the runtime's own `SyncHealthHolder`, never the shared row.
- **Control on iOS.** `GenesisGuardedSyncRepository` answers `schemaFence()` and `schemaHold()`
  from Control's own `SyncHealthHolder`.
- **The device pass**, below.

**From the review.**

- **A pull that set rows aside behind a fence is not a complete pull.** This was live: the
  cursor passed rows the ledger kept, and `PullProgress` still recorded "complete", which
  `SharedRealmEnder`, `ShareReconciler`, `SharedRealmStopper` and the re-seal pass read as "every
  served row is applied". A member-key row waiting behind a fence could have ended a share on a
  device one build behind. `SchemaHold.keepsUnappliedRows(realm)` is true while the ledger fences
  the realm or keeps rows from behind a fence; the scheduler then records neither a complete
  pull nor "caught up", for the personal realm and each shared one. Rows of a service held alone
  do not count: such a service is a leaf and nothing waits on its rows. A row served behind a
  fence that the replay finds to be a held service's is relabelled with that service, so it
  stops counting.
- **The emitters ask the write gate.** Several delete paths tombstone first and delete second,
  so the gate at `deleteData` refused the delete after the tombstone had gone to every peer.
  `SyncObserver`'s `emit`, `emitAt`, `emitWithCascade`, `emitAll` and `emitPropertyBlock` now ask
  the gate before queuing. `DataIdMigrator`'s owed tombstones are the one caller with no write of
  its own: a refused one stays owed and the rest of the pass goes on.
- **Two builds, end to end.** `TwoBuildsOneRealmSystemTest` pairs two devices whose builds
  differ in one service's version, over the real relay and scheduler
  (`TestSystem.client(extraSchemaConfigs)`): the older build keeps the newer row out, reports
  the hold and no fence, goes on receiving files, and refuses its own write of that service.
  ⚠ It does not run the update; the replay stays with `SchemaHoldTest`.

**The device pass** (two `Medium_Phone` emulators, a local relay and commerce from
`scripts/local-commerce-stack.sh --no-enforce`, one realm). ⚠ The builds were local and are not
in the tree: Calendar with `fenceScope = FenceScope.SERVICE` at version 2 on one emulator
(Control and Calendar), and at version 3 with an empty step on the other. What was seen:

1. The newer build's Calendar seeded its default calendar on first launch. The older build
   showed "No calendars yet" and Calendar's banner ("Update Tenshu Control to get new events. …");
   Control's home showed "Some data is waiting for a Control update". No fence banner.
2. A Drive folder created on the newer build afterwards arrived on the older one.
3. Adding a calendar on the older build did nothing: the sheet closed, no calendar appeared,
   nothing crashed. ⚠ It also said nothing. The banner is the only explanation the user gets.
4. After installing the newer Control and Calendar over the older ones, the default calendar
   appeared once, both banners were gone, and an event created there reached the other device.

⚠ Not covered: a hold that arrives while Calendar already has rows and running writers (the
older build's own default-calendar seed never ran before the hold), a subscription refresh
under a hold, iOS, desktop, a shared realm, and a process restart while held. One pass, once.

**Not built, and to close before the first service declares `FenceScope.SERVICE`.**

- ⚠ **No app words `ServiceHeldError` or `ReadNeedsUpdateError`** (step 3 above). No iOS, JS or
  web SDK maps them either, and what a released app does with an error type it does not know
  is untested.
- ⚠ **Unattended writers do not stand down.** `ensureDefaultCalendar` catches only
  `RealmWritesHeldException`; Calendar's writer review (§4.10) is unfinished.
- ⚠ **After the update the hold outlasts it for a while.** The replay drains 64 blocks per realm
  per tick and is skipped on a paused, locked or disabled tick, so the gate and the banner stay
  until it finishes.
- ⚠ **The ledger on iOS route 1** is one store shared by several processes, each with its own
  in-memory index: a sibling can miss rows, and one that does not know a service can drop its
  row on replay.
- ⚠ **Slice snapshots** (`SliceSnapshotReader`, `SliceSnapshotWriter`,
  `MomentSliceSnapshotProducer`) ignore the hold in both directions.
- ⚠ **Web and the hub** run the hold and the gate with no surface.
- ⚠ **The epoch row under-names.** `RealmSchemaEpochWriter` still records only a type's first
  service, so an older device learns of a sibling's bump from the first block's stamp and not
  from the cheaper epoch check. Safe, and not the "never less" rule the stamp keeps.
- ⚠ **A type registered again by another service's module** is attributed to both services.
  The stamp over-names, which is safe, but a hold of one then holds the other's rows of that
  type, and `ServiceFenceEligibility` does not see it. A rule over every registered id of a
  module was tried and refused nearly every service, so it needs a narrower statement first.
- Smaller: three manifest readers parse without the stamp (`SyncObserver.resolveContent`,
  `openPersonalContentOutcome`, `RealmRewrapPass.open`); a shared realm's cursor restarts at 0
  each process and sets its log aside again after an update; `SchemaHold.start()` loads every
  kept block's bytes on the init path; Mia's answer path reads only the fence; the strip's
  per-app service lists are hand-written (Maps names only `PlaceService`, Timeline only
  `TimelineService`).

**Verified.** `ScopedBlockStampTest` (a type of a module with several services names all of
them; a value deeper than the walk names every service; an emit asks the gate first, every
form), `ServiceFenceEligibilityTest`, `ContainedTypeIdsConstantTest`, `SchemaHoldSchedulerTest`
(a pull that set rows aside behind a fence is not complete; one that only held a service is),
`PullProgressWiringTest` (the shared realm's twin), `SchemaHoldTest` (a row from behind a fence
is relabelled), `DataIdMigratorJournalTest` (a refused owed tombstone stays owed and the others
go out), `TwoBuildsOneRealmSystemTest`, `RouteOneOwnSchemaFenceWiringTest` (Control on iOS, and
every runtime naming its strip's services), `RealmStorageStripTest` (iOS; compiled, and run only
by `iosTestCheck`). ⚠ Not tested: the German strings by a reader, and the strip on a simulator
with a real hold.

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
- **Q5. Should a held service be read-only on this device?** **Decided 2026-12-20: yes**, by the
  write gate of §4.11. The earlier recommendation was to keep it writable for parity with the
  fence; H1's Calendar review showed unattended writers make that unsafe.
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
- **Q9. The first `FenceScope.SERVICE` service.** **Recommendation: Calendar**, as the smallest synced
  leaf with system tests already in `:system-test-utils`, then Photos, where the benefit is
  largest and the file references need the careful review.
- **Q10. A class for what only the relay reads?** Seven sync composites are serialized to the
  relay and gated by `RELAY_PROTOCOL_VERSION`, and the baseline classes them `api` (§3.11).
  **Recommendation: a `relay` class** whose reshape owes `RELAY_PROTOCOL_VERSION` and neither
  service number, declared the way a peer payload is.
- **Q11. Should a new constant raise `apiFloor`?** Today it does not, so an older app can be sent
  an id it cannot resolve (§3.11). **Recommendation: no, and teach the parser instead**: an
  unknown constant id read as the family's parent would let additions stay additions.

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
  one reason `fenceScope` is declared and reviewed instead of derived.

## 8. Part 3: the first service held alone

Parts 1 and 2 built a mechanism no service uses. Part 3 is the work between that and Calendar
declaring `FenceScope.SERVICE` (Q9), ordered so that each phase can ship on its own and nothing
before F5 changes what a user sees today. It is cut from §4.16's list. **All five are built (§8.6 to §8.10): F3 in the part F5 needed, F4 but for the hub, and F5 without its device pass.**

### 8.1 What "done" means

A device one release behind on Calendar's data version, in a realm where a newer device has
written Calendar rows:

- keeps syncing everything else, on every platform that ships Calendar;
- shows why Calendar is stale, and says so again when the user tries to change it;
- writes no Calendar row and sends no Calendar tombstone, attended or not;
- after its update shows each held row once, and the banner and the refusal end within one
  sync tick of the replay finishing.

⚠ **The declaration helps only devices that already run a build that knows it.** A build reads
`fenceScope` from its own registry, so a build where Calendar is still realm-scoped fences on a
newer Calendar block exactly as today. F5 therefore has to be in the field for one release
before the first Calendar data bump it is meant to soften. Until then it changes nothing.

### 8.2 Phases

| Phase | What | Gate | Needs |
|---|---|---|---|
| **F1: a refusal speaks** | each app words `ServiceHeldError` and `ReadNeedsUpdateError` where a write or an open fails; the iOS, JS and web SDKs map both; a test of what an app that does not know the type does with it | `scripts/run-gate.sh`; `scripts/android-smoke.sh`; `scripts/ios-smoke.sh --build-only` | none |
| **F2: writers stand down** | Calendar's writer review finished (§4.10); every unattended Calendar writer stops while the service is held; a rule and a test for the next service's writers | `scripts/run-gate.sh`; a system test with a held Calendar and each writer run | none |
| **F3: the ledger holds up** | the ledger on iOS route 1 read from the store, not a per-process index; the release after an update made prompt; slice snapshots; the two-module type; the epoch row; the three manifest readers | `scripts/run-gate.sh`; `./gradlew iosTestCheck`; a two-process test on the shared replica | none |
| **F4: the missing surfaces** | web and the hub show a hold; iOS draws the whole-realm fence as well as the hold; Mia's answer path reads the hold | `scripts/run-gate.sh`; the web typecheck and tests; `scripts/ios-smoke.sh --build-only` | F1 for the wording |
| **F5: Calendar declares it** | `fenceScope = FenceScope.SERVICE` on `CalendarService`; the eligibility test's pinned set; the device pass of §8.4 | `scripts/run-gate.sh`; `scripts/android-smoke.sh`; the device pass | F1, F2, and F3's iOS item |

F1 and F2 are independent of each other. F3's other items and F4 may land after F5: they make a
hold better, they do not make it unsafe. Photos is the second service (Q9) and gets its own
writer review; it is not part of this plan.

### 8.3 Each phase

**F1: a refusal speaks.** The device pass of §4.16 showed the gap: adding a calendar on the held
device closed the sheet and did nothing. Both errors already travel as typed composites, so
this is a mapping per app, not new plumbing.

- One shared sentence per error, owned beside the banner's words, so the refusal and the banner
  name the same app to update (`core-schema-skew-surface.md`: Control on Android and desktop,
  the app itself on iOS route 1).
- Calendar first, since it is the first service. Then every caller of the on-demand read that
  can now fail with `ReadNeedsUpdateError`: thumbnails, previews, the offline keeper, share
  links, mail attachments (§4.15 lists them, none was audited).
- ⚠ **An app that does not know the type.** `ReadNeedsUpdateError` raised the sync API version,
  so an app from before it can still be admitted by a newer Control and be sent a composite it
  cannot name. What such an app does is untested. Find out first: if it fails the call cleanly,
  nothing is owed; if it does not, the error has to travel as a type that app already knows.

**F2: writers stand down.** The write gate refuses a held write, but a writer that runs unasked
then fails on every launch or every refresh, and one that reads "no row" as "deleted" may act
on the absence. Known so far for Calendar (the comment on `CalendarService.Schema` has the
review): the default-calendar seed (`seedDefaultCalendar`, which today catches only the
whole-realm hold) and the subscription refresh. Mirrors and reminders are not reviewed yet.

- Each such writer asks whether its service is held before it starts, and skips the run.
  A skipped run is not a failure and is not retried in a loop.
- The seed needs more than a skip: on the held device there are no calendar rows *because* they
  are held. After the release it must not seed a second default beside the one that arrives.
  The device pass saw the right outcome once, with a device that had never seeded; a device
  that seeded before the hold is the untested case.
- The rule for the next service goes into `docs/agent.md`: a writer nobody asked for checks the
  hold, and a missing row of a held service is unknown, not deleted.

**F3: the ledger holds up.**

- ⚠⚠ **iOS route 1, required for F5.** Several app processes share one store and each keeps
  its own in-memory index of the ledger, so a sibling can miss rows, hand out an `order` twice,
  or, where it does not know a service, drop that service's row on replay. The shared replica
  holds no rows in memory for exactly this reason; the ledger's index should be read from the
  store inside the access that uses it. A process must also never drop a row for a service it
  does not register.
- **The release after an update.** The replay drains 64 blocks per realm per tick and is skipped
  on a paused, locked or disabled tick, so the gate and the banner can outlast the update.
  Release a service as soon as its own rows are drained, and keep draining within a tick while
  there is work, under a time bound.
- **Slice snapshots** (`SliceSnapshotReader`, `SliceSnapshotWriter`,
  `MomentSliceSnapshotProducer`) neither skip a held service's rows when written nor judge a
  stamp when read. Decide per snapshot whether it can carry a held service's rows at all.
- **A type registered by two services' modules** is attributed to both, so holding one holds
  the other's rows of that type. Needs a statement of which registrations count as owning
  before `ServiceFenceEligibility` can check it (a rule over every registered id refused nearly
  every service, §4.16).
- **The epoch row** records only a type's first service; **three manifest readers** parse
  without the stamp; **a shared realm's cursor** restarts at 0 each process; `SchemaHold.start()`
  loads every kept block's bytes at init. Each is small and none blocks F5.

**F4: the missing surfaces.** Web and the hub run the hold and the write gate and show nothing.
On iOS the strip now says a service is held (§4.16) but no Swift draws the whole-realm fence,
which the same strip could carry. Mia's answer path reads the fence and not the hold, so it can
answer from a held service's stale rows without saying so. ⚠ Whether Calendar is reachable on
the web at all was not checked; if it is, the web item moves in front of F5.

**F5: Calendar declares it.** One line on `CalendarService.Schema`, the comment above it
replaced by what F2 established, and `ServiceFenceEligibilityEnforcementTest`'s set updated.
⚠ Check what `SchemaShapeBaselineEnforcementTest` names for the change before assuming it owes
no number. Then §8.1's sequencing note: the release carrying F5 goes out before the Calendar
data bump it is for.

### 8.4 The device pass F5 owes

The pass of §4.16 with local builds covered one path on Android. F5's pass uses the tree's own
builds plus one local build with Calendar a version ahead, on the local relay, and covers:

- a hold that arrives while the held device already has calendars, events and a subscription,
  with each unattended writer given time to run;
- a restart of Control and of Calendar while held;
- the refusal's words on a write, and the banner, on Android, desktop and iOS;
- two iOS apps open on one device while held (the shared ledger);
- the update: each held row once, no second default calendar, the banner and the refusal gone;
- a shared realm, if Calendar rows can live in one by then.

### 8.5 Open questions for Part 3

- **Q12. One sentence for a refused write, or one per app?** **Recommendation: one**, shared and
  parameterised by the app to update, like the banner. Per-app wording drifts. **As built (§8.6):
  one, and not parameterised.** The catalogue's entries take no arguments, and the banner above
  the screen already names what to update.
- **Q13. Does a released app's handling of an unknown error block F5?** It depends on what F1's
  test finds. **Recommendation: decide after the test**; if it misbehaves, carry the refusal as
  an error type every released app already knows and keep the typed one for newer apps.
  **Answered (§8.6): it does not block.** The call fails cleanly and the app's banner asks for
  an update.
- **Q14. Should the first opt-in wait for web and hub surfaces (F4)?** **Recommendation: no,
  unless Calendar is on the web.** A hold with no surface there is the same silent staleness a
  fence with no surface would be, and not worse.
- **Q15. Is one release in the field enough before the first held data bump?** A device two
  releases behind still fences. **Recommendation: yes, one**, and say so in the release note of
  the bump; the fence is the fallback, not a failure.

### 8.6 F1 as built (2026-12-21)

**What an app that does not know the error does (Q13).** Its executor cannot parse the answer,
folds it into a failed call and reports `CallOutcome.Unintelligible`, which `ControlReachability`
words as skew: *update*. So the write fails, nothing is thrown at the caller, and the banner
points at the remedy, though it cannot say which service. No second carrier is owed.
`RemoteBinaryTaskExecutorConnectionTest` pins it with an error type only the answering side
registers, beside a control with a known one. ⚠ The skew latch clears on the next readable
answer, so on such an app the banner comes and goes with each refused write.

**Words.** `error_service_held` and `error_read_needs_update` are in all three catalogues:
`:ui-core` (English and German), `ErrorCopySurface` for SwiftUI (English, as everything there),
and eight web apps (English, German, French). The web sentences end on *reloading this page may
help* in place of naming an update, because a tab's remedy is a reload and whether one helps
depends on what is deployed.

**Calendar says so.** `TenshuCalendarRepository` dropped the result of every user write: a
refused save closed the sheet and did nothing, which is what §4.16's device pass saw. Event,
occurrence, calendar, subscription and reminder writes and the file import now throw the
failure with its error (`TResult.orThrowError`). The view models already caught and carried a
copy key, except the pause switch of a subscription, which logged and now reports; Compose
already rendered the key (⚠ not on the calendars list once it had rows: §8.9). Not converted: the launch seed, the subscription refresh, the phone
calendar copies and the reminder notification actions, which nobody is watching (F2). SwiftUI rendered the action's words only; it now asks
`CalendarSurface.problemText`, which adds the error's sentence. ⚠ This surfaces **every** failed
Calendar write, not only a held one. That is the intent, and it is a visible change: a write
that used to fail without a word now shows *Could not save: …*.

**Drive says the right thing on open.** A read that brings no bytes cannot say why, because a
property that fails to resolve is left out of an otherwise successful answer
(`OnDemandMaterialiser`). So content written by a newer build opened as *"may still be
syncing"*, which waiting never fixes. `TenshuFilesRepository.getRemoteFile` now asks the content
stream on that path, the one op that returns the refusal itself, and reports the update error's
key when that is the reason. The question costs a second trip to the relay, so only an open
asks it; keeping a file or folder offline does not.

**Not fixed, from the caller audit.** No other content read lets the typed error reach a
screen. Each of these still shows what it showed before:

| Path | What the user sees |
|---|---|
| Drive video and text streams (`FilePreviewViewModel.openStream` drops the error) | video falls back to the read above, so it is right; text opens a hand-off screen with no reason |
| Drive open externally, save, keep offline | a generic failure, or the toggle reverts in silence |
| Thumbnails, previews, backfills, the offline keeper | a placeholder or a log line; unattended, so no message is owed |
| Share link | *"no longer available"* (`ShareLinkImplementation` turns the failed resolve into not found) |
| Mail attachment | *"not here yet"* |
| Control's file bridges (Files app, Finder) | the system's own "unavailable" |
| Web download and preview | `download.failed`, `notHere`, `openFailed`, `notDownloaded` |
| Web Drive and apex | no typed error catalogue at all |

The share link and the mail attachment tell the user something false in this case and are the
two worth fixing before a service whose rows carry content declares `FenceScope.SERVICE`.
Calendar's rows carry none, so neither blocks F5.

⚠ `ios/calendar-ios`'s debug-only `StoreFixtureSeed` calls the repository from Swift, where a
throw that the interface does not declare ends the process. It seeds a fresh store, so a
refusal there is not expected; noted because the failure would be an abort, not a message.

**Verified.** The full gate on the first cut (128 test tasks, JS and iOS lanes; commerce
Postgres not verified), then the review's fixes with their module tests. The Calendar test
drives ten write paths through a refusing gate and failed with `orThrowError` taken off one of
them; the Drive test has a control without the refusal and stubs the stream op, so it pins the
repository's mapping and not the proxy's refusal, which `ContentManifestBindingTest` covers.
Web: `vitest` in the eight apps. Swift was compiled for Calendar only.


### 8.7 F2 as built (2026-12-21)

**The review of Calendar's writers, finished.** §4.10 left the copies of a device's own
calendars and reminder delivery unread. Read against a hold:

| Writer | Runs | From a held device it would | Now |
|---|---|---|---|
| The launch seed (`ensureDefaultCalendar`) | every app launch | find no calendar rows, write the default-calendar preference (**not refused**: another service's row) and fail the calendar | asks first, writes neither |
| The subscription refresh | every six hours, in the proxy | fetch every feed, then throw at its first write, four times a day | asks first, fetches nothing |
| The refresh of calendars copied from this device (`MirrorRefresher.refreshAll`) | a content trigger, a daily job, each foreground | read the source, then fail in `ApplyExternalEvents` and in the stamp | asks first, reads nothing |
| A reminder notification's Dismiss and Snooze | a tap outside the app | fail inside the OS receiver, which swallows it and reports the action as nobody's | claimed, nothing written |
| Reminder delivery and re-arming | timers | nothing: they write no Calendar row. They arm and show alerts from the rows this device has | unchanged |

A reminder on a held device therefore still fires for what this device last knew. That is the
read-only promise (§4.11), and the banner says the calendar is behind. ⚠ A Dismiss or Snooze
tapped during a hold is lost: the alert is gone from this device, and the other devices still
show theirs.

*Refresh now* on one copied calendar and every screen write are things the user asked for.
They are left to fail with F1's words. ⚠ *Refresh feeds* is the exception: the button and the
schedule run the same op, which cannot tell them apart, so on a held device the button does
nothing and says nothing. Before this phase it fetched, failed and said nothing either
(`refreshSubscriptionsNow` is best-effort). F4's.

**How a writer asks.**

- In the proxy, `ProxyContext.refusesLocalWrite(typeId)` asks the write gate the question a
  save would, without writing.
- In an app, `SyncService.holdsNow(serviceId)` reads the proxy's hold row once. ⚠ Not the flow
  the banner collects, which is the first thing this phase got wrong: the seed runs at launch,
  before that flow has a value, and read "nothing held". `false` when the read fails, since a
  proxy from before the hold has no such relation and holds nothing.
- The proxy now writes that row at start, with the gate. Before, the row followed the first
  sync tick, so an app asking earlier (or with sync paused or the realm locked) read the last
  run's answer.
- On iOS the app is its own proxy and asks its own write gate, which stands from the proxy's
  start. ⚠ Not `SyncHealthHolder`'s hold, which has no value before a tick (the review caught
  this: the first cut read it).
- `holdsNow` is for an app that talks to Control. The row is shared by every app on an iOS
  replica, each judged against its own versions, so a route-1 runtime never asks it.
- `TenshuCalendarRepository` takes the question as a required argument. A composition root that
  left it out would seed and refresh through a hold with no test failing.

The rule for the next service is in `docs/agent.md`, *Writers nobody asked for*. ⚠ §8.2
promised "a rule and a test". There is a test per writer and no mechanical check that finds an
unattended writer in a service: the review before a declaration is still what lists them.

**The seed after the release.** The held set is what the epoch names plus what the ledger still
holds (`SchemaHold.publish`), so a device that has updated stays held until its waiting rows
are replayed. The seed keeps skipping until then and afterwards finds the realm's calendars.
A device that seeded before the hold has its own Personal row and returns early, as before.

**Not closed.**

- A device paired with the app opened before its first pull can still seed, because no hold
  exists yet. That is the older race (`tech-debt.md`, *Calendar seeds its default calendar
  before the first sync*), which a hold neither causes nor widens.
- A hold that begins between the seed's question and its two writes lets the preference out
  and refuses the calendar. The default then names `personal` on every device; where the realm
  has no such calendar, readers accept an id with no row. One proxy round trip wide.
- The web app has none of these writers (`Calendar.kt` in the JS SDK: no seed, no feed fetch,
  no reminder firing).

**Verified.** Each of the four checks was removed in turn and its test went red. The proxy's
two tests hold the service with a gate that refuses Calendar types only; the app's two flip the
question the repository is handed, and the seed's asserts that the preference stays unwritten.
`holdsNow` is tested against a real hold row, including the row written at start
(`SchemaHoldRelationLocalTest`). ⚠ Not exercised: `installSchemaHold` itself (the test repeats
its two calls), the wiring of `holdsNow` into the Compose graph and of the gate into the iOS
runtime, and that the real gate maps `ReminderState` and `CalendarSubscription` to Calendar
(it uses the lookup every save uses). No device pass.

### 8.8 F3 as built (2026-12-22): the part F5 needs

**What several processes over one store actually do.** Read before building, and it changed
the item:

- Every route-1 app runs its own sync engine over the shared replica. Nothing elects one, so
  two foreground apps both pull. The personal cursor is one row they share, so a block one
  process set aside is never served to the other: the ledger is how the other learns of it.
- Every route-1 app registers the same services (`buildProxyModule()`), and the store turns a
  build away when the store records a service it does not know or a higher version
  (`ReplicaClassification`, pinned by `ReplicaOpenTest.aNewerStoreIsSkewByLayoutCoreOrServiceStampAndIsNeverOpenedReadWrite`).
  That is judged at open; a process already open when a newer build migrates the store is
  fenced at its next access by the store's epoch (`SharedReplicaStore`). ⚠ Read in the code,
  not exercised here.
  ⚠ So §8.3's *"a sibling that does not know a service drops its row on replay"* cannot happen
  between two processes the store serves, and nothing was built for it. It would need a store
  that serves two builds at once, which the classification exists to prevent.
- `Database.transaction {}` on the shared replica is a write transaction no other process
  shares, and a read inside it sees everything committed before it. Its hold is limited to one
  second.

**What was wrong, and is fixed.** `SchemaHold` read the ledger once per process and then
trusted its own index.

| Fault | Effect | Now |
|---|---|---|
| A block a sibling set aside was unknown here | this process's write gate stayed open, and a readable block of the held service could be applied ahead of it | `refresh()`: the index is rebuilt when the ledger's member list differs from the rows indexed. The scheduler calls it every tick, before the replay |
| A row's `order` came from a per-process counter | two rows with one order; the replay's watermark then skips one | given out inside the transaction that writes the row, which first checks that the index is in step |
| What a sibling replayed stayed indexed here | the service stayed held here after the sibling released it | the same refresh |
| Forgetting a realm deleted only the rows this process had indexed | a sibling's rows outlived the realm | read again inside the deleting transaction |
| The replay took rows in index order, and a block served twice moves to the end of the index | sliced, the replay passed the later block first and then never returned to the earlier one (one process is enough for this) | sorted by `order` |

The cost when nothing changed is one small read of the array's member list per tick. A change
costs one read of the whole ledger, block bytes included, so while a sibling sets aside or
drains, every tick of this process reads it again.

⚠ **The one-second hold.** Reading a long ledger does not fit in a shared-store transaction
(a few thousand members in one access have breached the limit before, `DatabaseImpl`), and a
breach fences the store. So the index is brought in step *outside* the writing transaction and
only compared inside it; on a difference the write backs out and tries again, three times,
before it reads inside after all. ⚠ Forgetting a realm is weaker: it is usually reached from
inside the caller's save, where every read is already inside a transaction, so it reads the
ledger there whenever a sibling has written it since this process's last tick (or at all, while
this process is paused or locked).

⚠ **The comparison is with the rows indexed**, not with a member list remembered from an
earlier read. The first cut remembered the list, read before the rows: a sibling's add and
remove between the two reads could leave the list equal to the store's while the index
differed, with nothing to notice it later (the review found it).

⚠ **Still per process.** The replay pass (`replayedThrough`, what stays held behind it) is each
process's own, so two processes may hand the same block to the ingest. Every apply path
tolerates that (§4.4). A sibling's hold closes this process's gate at this process's next tick,
not at once: the gate reads memory, since it is asked on every write. In practice both
processes learn of a newer version from the same epoch row, each on its own tick.

**A pass that ended starts again** when a row lands behind it. Two processes drain after an
update; one, judging a pull from the index it had before the other's last delete, sets aside a
block it could have read. With both passes ended nothing would hand it back before a restart
(the second review found it). The cost on a held device: each newly kept block is handed to the
ingest once, on the next tick, and comes back as still held.

⚠ **Not noticed by the refresh:** a row a sibling rewrote in place (served behind a fence, then
found to be a held service's). This process keeps it as "waiting behind a fence", which holds
more and not less, until its own replay reads the row.

**The release after an update.** A tick handed back one slice of 64 blocks per realm, so a long
ledger took a tick per slice. A tick now hands back slice after slice for up to 250 ms and
wakes itself for the rest. A service was already released at the end of the slice after which
no ledger row named it; that was not the delay. ⚠ Unchanged: the replay does not run on a tick the scheduler skips
(paused, locked, disabled), so a paused device stays held after its update until it syncs.

**Decided, with no code.**

- *Slice snapshots.* A snapshot is written from and applied to a service's rows outside the
  pull, so it sees neither the stamp nor the hold. The one producer is Timeline's
  (`MomentSliceSnapshotProducer`). **A service with a snapshot producer does not declare
  `FenceScope.SERVICE` until its producer stands down while the service is held**, by §8.7's
  rule: it is a writer nobody asked for. Calendar has none.

**Left open, none of it in F5's way.**

- A type registered by two services' modules is still attributed to both (§4.16).
- The epoch row records only a type's first service; three manifest readers parse without the
  stamp.
- A shared realm's cursor is in memory and restarts at 0 in each process, so each process pulls
  and sets aside that realm's log itself. With the refresh that is redundant work, not a fault:
  the same key replaces the row.
- `SchemaHold`'s first read loads every kept block's bytes, and so does a refresh after a
  change. An index row without the bytes would need a stored type; not worth a version bump
  before a service declares.
- Two processes pulling with one cursor can move it backwards (read, pull, write the maximum of
  what each read). That is older than the hold and is the shared replica's to fix.

**Verified.** Two `SchemaHold` instances over one store stand for two processes
(`SchemaHoldTest`, the last group): the refresh, the order, the release, forgetting a realm, a
row added while this process deletes its own. Two scheduler tests: a tick reads what a sibling
set aside, and a tick drains 150 kept blocks (with the time bound lifted, so the machine's
speed is not part of the test). Each change (the tick's refresh, the check before a row is
written, the read before a realm is forgotten, the sort, the loop over slices) was removed in
turn and a named test went red. ⚠ Not tested: the back-out and retry itself, which needs a
sibling writing between two statements of one test. ⚠ Not run on a real shared replica: the tests use the in-memory store,
where a transaction is a lock in one process. That the SQLite transaction excludes other
processes is the store's own claim and its own tests'.

### 8.9 F4 as built (2026-12-22)

**Calendar is on the web, with writes** (`web/calendar`, every `calendar.*` write on its
allowlist). §8.3 said to check; by its own rule the web item stood in front of F5, and it is
the first thing built here.

| Surface | Before | Now |
|---|---|---|
| Web Calendar | the runtime held the service and refused its writes; the page showed nothing but the refusal on a save | a banner above every view while Calendar is held, saying to reload the tab, with a **Reload** button where the page is its own tab. ⚠ Framed by the apex the runtime is the parent's, so reloading the frame would change nothing and the button is left out (web Drive's fence banner still has that button there). `Calendar.observeHeld` (SDK) → `calendar.held.observe` (bridge, on Calendar's allowlist alone) → `SyncBanner` |
| iOS strip | said a held service; a whole-realm fence was drawn by no Swift at all | the same strip says the fence too (`needs_update`), from this runtime's own verdict, in all ten apps that mount it. Fenced goes before held: nothing arrives at all |
| Mia's answer | read the fence only, so it answered from a held service's rows as if they were current | an answered turn on a device that holds any service ends on *"some of your data on this device is waiting for an update"*, with or without hits. The fence's note goes first when both are set |
| Calendar's *Refresh now* | on a held device the op returned having skipped every feed, and the tap showed nothing | the repository asks first and the screen says *Could not refresh* with the refusal's sentence. ⚠ Only a refresh that could not start says so; a feed that failed to fetch is as silent as before. The scheduled run is unchanged: it still stands down in silence (§8.7) |
| Calendar's list, Android and desktop | `problem` was drawn only while the list was empty, so with calendars listed **no failed write on this screen showed anything**, a refused delete or unsubscribe on a held device included (§8.6 claimed otherwise) | an alert over the list, as SwiftUI has |

**Choices.**

- *The web signal is Calendar's, not a general one.* `calendar.held.observe` carries a boolean
  and lives in the calendar namespace, so the page needs no service id and no other origin
  learns what this browser holds. The next web app with a service that declares adds its own.
- *Mia says "some of your data", for any held service.* An empty answer names no service on the
  app's side (the proxy knows the plan's source, the answer does not carry it), so the note
  cannot be narrowed to the service an answer read without a new field on the answer. ⚠ So a
  held Calendar adds the note to an answer about files. True, and wider than it need be.
- *The refresh is refused in the app, not by the op.* The op is the schedule's too, and a
  scheduled run that throws is a failed job to retry. The app knows it was asked.
  `ErrorCopyKey.SERVICE_HELD` is the key `ServiceHeldError` derives, pinned equal by
  `TwoBuildsOneRealmSystemTest`.
- *The iOS fence sentence says "update this app"*, as the hold's does: on route 1 the runtime
  that is behind is the app's own. It does not say that changes still upload: a fence ranks
  above no plan, a full realm and offline on the strip, where they do not.
- *Mia's banner and Mia's note read different sets*: the banner the held services Mia's client
  declares, the note every held service on the device, because the planner reads services the
  app links no client for.

**Not built.**

- **The hub.** It is headless; its surfaces are its log and the synced `HubStatus` row Home
  reads. The log already has the engine's lines for a fence and a hold. A field on the row is
  a stored shape change with a version bump (HR 9), for a device nobody reads calendars on.
  Recommendation: leave it until the hub's status row is next reshaped for its own reasons.
- **Web apps other than Calendar** show neither a hold nor, Drive apart, the fence. No other
  service is near declaring; each gets its banner with its declaration.
- **Mia on the web** has no fence note either (`web/mia` reads the answer's text as sent).
- **The share link and the mail attachment** still word a read that needs an update as "no
  longer available" and "not here yet" (§8.6). Unchanged, and still owed before a service whose
  rows carry content declares.
- **Adding a subscription on a held device** fails at its save and says so; its first refresh
  is best-effort and stays silent.

**Verified.** `web/calendar`'s `SyncBanner.test.tsx` (shown while held, gone after, gone when
the stream ends) and the gateway's wiring and allowlist tests; `RealmStorageStripTest` (the
fence's key and words, before a hold, below locked); `MiaFencedAnswerSystemTest` (the hold's
note with and without hits, the fence first) and `MiaLocalRuntimeTest` (route 1 reads its own
holder; the two iOS tests run on the simulator and not in the gate, which only compiles them);
`CalendarManagementViewModelTest` and `TenshuCalendarRepositoryTest` for the refresh.
⚠ Not verified: the alert on the calendars list has no UI test, and nothing here ran on a
device or in a browser.

### 8.10 F5 as built (2026-12-22)

`CalendarService.Schema` declares `fenceScope = FenceScope.SERVICE`. The comment above it is the
claim's other half: what makes Calendar a leaf, the four unattended writers that stand down
(§8.7), and what a later change must not add.

**What it owes in numbers: nothing.** `SchemaShapeBaselineEnforcementTest` passes unchanged. The
scope is not a stored shape and not on the wire: a build reads it from its own registry when a
block ahead of it arrives, so no version, no migration step and no baseline entry moves.

**What changes for a user: nothing until Calendar v3.** Between two devices at the same
Calendar version nothing is ahead, declared or not. ⚠⚠ **The bump already in this tree is not
softened.** Calendar is at data version 2 here (2026-12-15) and at 1 in the released apps
(`WebVersionCaps.kt` caps the site at 1 for that reason). The release that first carries the
declaration is the one that carries v2, so a device still on a released build has no
declaration to read and fences its realm on the first Calendar write from an updated device,
as it does for every other service that moved since. The first bump the declaration softens
is the next one, to v3, and then only on devices whose build carries it (§8.1). ⚠ Nothing
enforces that order. Whoever makes that bump has to check which releases carry the
declaration; the bump's own PR is the place to say so.

**Tests.**

- `ServiceFenceEligibilityEnforcementTest.theServicesHeldAloneAreTheReviewedOnes` pins the set
  of services that declare it to Calendar. A second service has to be added by name, next to
  the sentence that says the name comes with its review.
- `CalendarHeldSystemTest`: two devices over the real relay, pairing and scheduler, one with
  the tree's Calendar and one with the same schema a data version on (and the empty step that
  bump owes). The older device keeps its own calendar, does not apply the newer calendar or
  event, lists Calendar alone in `SchemaHoldStatus`, is not fenced, receives a file written
  after the held rows, sends a file of its own, and has a Calendar save refused with
  `ServiceHeldError` under `ErrorCopyKey.SERVICE_HELD`. With the declaration removed it fails
  (the older device fences and the file never arrives), and so does the pinned set.
- ⚠ Not in that test: the update and the replay (a device there cannot be rebuilt over its own
  store; `SchemaHoldTest` has the replay), the apps' unattended writers (each has its own test,
  §8.7), and any UI.

**The device pass of §8.4 is owed, but for most of its Android half (§8.12).** Nothing in F1 to F5
ran on a desktop install, an iPhone or in a browser against a real hold; §4.16's two-emulator pass with a local opt-in is
the only one, and it predates F1 to F4. Each bullet of §8.4 stands, plus one F4 added: the web
Calendar banner, in its own tab and framed by the apex. It needs one local build with Calendar
a version ahead, which is the same one-line change `CalendarHeldSystemTest` makes in a module.
⚠ Until it is run, "a held Calendar behaves" is a claim of the unit and system suites only.
**Run it before the first Calendar data bump is merged, not after.**

**Still open on the track**, none of it Calendar's: the hub's surface, the hold on web apps
other than Calendar, the share link's and the mail attachment's wording (§8.9); F3's remaining
items (§8.8); House Rule 9's first bullet, which still says a data bump "fences other devices"
without the exception a service held alone now is; and Photos as the second service (Q9),
which needs its own writer review and the content wording first.

### 8.11 A version cap reaches the block stamp (2026-12-22)

Found by F5's review. The website ships ahead of the released apps and records a service below
the version it declares where a write holds nothing added since (`RecordedVersionCap`,
`core-schema-evolution.md` §7.12). The cap reached the realm's epoch row and nothing else:
every block was still stamped at the declared version. §7.12 chose that on purpose, when a
stamp ahead of the reader only took the live parse. H3 changed what a stamp ahead does (§4.13):
the block is kept and its realm fenced, or its service held. From the first released app with
H3, one web write of a capped service would have stopped that app's realm, or held the
service, though the epoch let it pull and the cap says the bytes are ones it writes itself.
⚠ No released app has H3 yet, so nobody met this.

**Now.** `BlockStampScope` takes the caps and names a capped service at
`min(declared, cap)` unless the block holds a type in the cap's `typesSince`, the rule the epoch
writer has. Every sealer of a runtime gets the same list: `SyncObserver`'s emit, its lane
batch, its key-scoped manifest copies, `PendingBlockRestamper` and the shared-realm rewrap
(through `RealmRegistry`), since a reseal that stamped the declared version would undo the
first seal.

- **A lane's run is one stamp**, so `sealBatch` breaks a run where the stamped versions
  change, where it used to break only on the set of services. A delta holding a newer type
  does not ride in a block stamped at the cap.
- **The restamper takes a capped stamp for current.** It compared with the declared version,
  so on a capped runtime it would have resealed its own blocks on every start.
- **`RecordedVersionCap` moved to `:sync-service-common`**, beside `BlockStampScope`.
- ⚠⚠ **A reader at the declared version now upcasts a capped block from the cap**, where it
  used to take the live parse. That is safe on one condition: every type a step in
  `(cap, declared]` reshapes is in the cap's `typesSince`, so a block holding it is stamped at
  the declared version and no step runs over it. Mail is the live case: its 5 to 6 step
  reshapes `MailAccount`, which did not exist at the cap and is named. Every other step above
  a cap today is empty. ⚠ The check does not read steps. It refuses a cap over a layout that
  changed since the released apps, and now a cap **below** the version they know, which the
  epoch tolerated and the upcast does not. A type added and reshaped since the release has to
  be named, which the check already asks for.
- ⚠ **A cap must stay at or above its service's upcast floor.** A block stamped under the floor
  is dropped whole by decision. Every chain reaches its cap today, and compaction, the one
  thing that raises a floor, never runs (`core-schema-evolution.md` §8.3.7).
- **The stamp is never lower than the epoch rule gives.** It looks for `typesSince` among the
  property and constant ids too, and one hit lifts every capped service of the block.
- **Only the web passes caps**, as before. Every other runtime's stamps are byte-identical.

Tests, each failing with its line removed: `ScopedBlockStampTest` (a capped service at its
cap; a block holding a type added since at the declared version; a cap above the declared
version changes nothing; a checkpoint breaks a run where the stamp changes, with one service
throughout), `PendingBlockRestamperTest` (a block at the cap is left alone; a block under the cap is
resealed at the cap, not at the declared version) and `KeyScopedManifestStampTest` (the
re-seal's copy of a manifest is stamped at the cap). `HistoryUpcastTest` pins the reader's
half: a block in today's shape stamped at a cap is applied unchanged.
⚠ Not tested: a browser against a released app.

### 8.12 The device pass, Android half as run (2026-12-23)

Two emulators (API 37), the local stack from `scripts/local-commerce-stack.sh --no-enforce`, one
realm with a free account. ⚠ The newer builds were local and are not in the tree: Calendar at
version 3 with an empty step. The older builds were the tree's own (Calendar at 2, with the
declaration). Control, Calendar and Drive on both.

1. The older device created the realm, got its default calendar from the launch seed and saved
   an event. The newer device was paired in and showed that event.
2. One event saved on the newer device held Calendar on the older one. Calendar showed the
   banner on its month view and its calendar list, and Control's home showed "Some data is
   waiting for a Control update". No fence banner anywhere.
3. A new calendar on the older device was refused in the sheet: "Could not save: This can't be
   changed on this device until Tenshu is updated. Another of your devices saved it with a
   newer version." Nothing was written.
4. A Drive folder created on the newer device after the hold arrived on the older one.
5. Control and Calendar were force-stopped on the older device and started again, then left for
   over a minute. The banner was back, the device's own event was readable, the newer event was
   absent, and the newer device still listed one default calendar: the launch seed stood down.
6. The newer Control, Calendar and Drive were installed over the older ones. The newer event
   appeared once, there was one default calendar, both banners were gone, and a calendar created
   there reached the other device. No crash or ANR on either device.

A second pass the same day, same setup, added a subscription (a public https feed: the sheet
refuses `http://`) and an event with two reminders on the older device before the hold:

7. *Refresh now* on the subscription under the hold was refused in a dialog: "Could not refresh:
   This can't be changed on this device until Tenshu is updated. Another of your devices saved
   it with a newer version." ⚠ The scheduled refresh did not run: WorkManager declined the forced
   job as early. It takes the same guard in `SubscriptionRefresher`.
8. A reminder fired under the hold with *Snooze* and *Dismiss*. *Snooze* cleared the
   notification and stored nothing, so there was no re-alert ten minutes later; the event's
   other reminder stayed armed. That is what `ReminderActionHandler` is written to do, and it is
   silent: the user who snoozes on a held device is not reminded again. *Dismiss* under a hold was
   not pressed; it takes the same branch.
9. After the update: the held event once, one default calendar, one subscription, no banner,
   *Refresh now* accepted, the next reminder armed again, and *Dismiss* cleared it.

⚠ Seen on both devices, held or not: after `am force-stop`, starting Control and Calendar arms no
reminder alarm. On Android the plan runs only when a calendar row is saved or deleted
(`ReminderRearmObserver`, `planOnStart` off), and nothing re-arms at boot. A held device makes
that worse: its Calendar writes are refused and incoming Calendar rows are parked, so no row
changes and a lost alarm stays lost until the update. Fixed since, below the calendar: Control
records each punctual alarm it sets and sets it again after a boot and at process start
(`PunctualAlarmLedger`, `calendar-app.md` §4.7).

⚠ Still not covered of §8.4's list and §8.10's addition: desktop, iOS and its two-apps case, a
browser, and a shared realm. Each pass ran once.
⚠ The pass needed `adb reverse` and `localhost` origins: at target SDK 37 an emulator's
`10.0.2.2` is local network and Control cannot reach it (`cmp-version-upgrade.md`).

