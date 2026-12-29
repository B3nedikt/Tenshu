# Schema ids, precomputed — and a schema graph that is not built at startup

**Status:** Step 1 built (2026-12-14): per-call hashing removed, no wire byte changed.
**Steps 2–4 are not pursued** (2026-12-17): a lazy-registration build of steps 2–3 was measured on
a **release** Control and gained nothing (§7.1), so it was closed unmerged. §§3–5 stay as design
record only.

**Scope:** `:core-common`'s id hashing (`util/IdUtil.kt`, `util/Md5.kt`), the binary
parser/serializer, `SchemaRegistry`'s lookups, and how Control builds its schema graph at
startup (`apps/control/control-shared-proxy/.../di/ProxyModule.kt`, `ControlApplication`).

---

## 1. The problem, as measured

2026-12-14, Android phone (OnePlus CPH2581), **debug builds**: a cold Control start spends ~3 s on
its main thread before `ProxyService` can bind. jdb sampling put 39 of 40 main-thread samples in
`ControlApplication.onCreate` → first `koin.get` → `TContext` → `SchemaRegistry` →
`coreSchemaConfigurations()`, which builds all 42 module configs eagerly (3,369 `typeMapping`
registrations, 2,185 distinct ids). ~20–25% of the samples were inside MD5.

Three things make the cost structural rather than incidental:

1. **Modules are eager values.** Each is a top-level `val … = tModule { … }`; touching the list
   runs every module's DSL.
2. **The wire carries hashes, not ids.** A type is named on the wire by `idToUuid(id)`, a 16-byte
   name-based UUID v3 (MD5). `SchemaRegistry.getTypeId(bytes)` can only answer bytes→id if every
   id has been hashed — i.e. every module built.
3. **Control asks for the graph in `Application.onCreate`**, on the main thread, before anything
   needs it.

⚠⚠ **The id scheme itself must not change** (`core-semantic-permissions.md` SP-D6): the 16 bytes
are in every stored row, synced block and IPC frame. Everything below keeps the bytes and moves
*when* (and whether) they are computed.

⚠ **Debug-build numbers overstate.** A debuggable APK runs on ART without AOT-compiled app code,
so the DSL and MD5 run interpreted or barely JIT'd. The `-Xint` row in §2.3 is the closest JVM
analogue. A release build with a baseline profile (§6) is the number users see; measure that too
before sizing steps 2–3.

## 2. Step 1 — remove per-call hashing (built)

### 2.1 What was hashing on every call

| Where | What it hashed | How often |
|---|---|---|
| `idToUuid` | `nameUUIDFromBytes("tenshu")` **and** the id — two MD5s | every call |
| `Md5.kt` | allocated `S`/`K` tables, a boxed `MutableList<Byte>` padding, a padded copy and a slice per block | every hash |
| `BinarySerializer.toByteArray` | `idToUuid(token.value)` | every `ReferenceToken` written |
| `BinaryParser.parseData` | `"tenshu/core/reference"` (twice), `TList.ID`, the expected type's id, the composite's id | per value parsed |
| `SchemaRegistry.getReference(type)` / `getTypeId(kClass)` | no hash, but a scan over every config | per reference parsed |

### 2.2 What changed

- **`idToUuid` is memoised.** The namespace hash is computed once; each id is hashed once per
  process. The memo (`IdUuidMemo`) is lock-free on a hit — an immutable map read through an
  `AtomicReference` — and takes an atomicfu lock only on a miss, batching misses into the next
  published map (growth is geometric, so publishing is O(n) over the process, not O(n²)). It is
  `commonMain` only, no JVM collections, and bounded at 32,768 ids (an id past that is hashed and
  not kept: every caller today passes a schema id, but `idToUuid` is public).
- **`idToUuid` still returns a fresh array**; module-internal readers (parser, serializer,
  `idToKotlinUuid`) use `idToUuidShared`, which returns the memo's own array. ⚠ Shared arrays are
  compare-only.
- **`md5Hash` is allocation-light**: constant tables hoisted, full blocks read from the input in
  place, the tail assembled in one 64/128-byte scratch array. Still pure Kotlin, so every target
  hashes identically. (A platform MD5 via expect/actual was not worth it: JVM's `MessageDigest`
  is not faster than this for 30–60-byte inputs once the namespace is cached, and JS/iOS would need
  a third and fourth implementation to keep in step.)
- **Parser**: `REFERENCE_TAG` and `LIST_TAG` are constants; every other id goes through the memo.
- **`SchemaRegistry`**: `getReference(type)` and `getTypeId(kClass)` answer from indexes built like
  `typeIdIndex` and dropped on every `registerConfig`, with the old precedence (last-registered
  wins) kept.

Pinned by `IdToUuidWireBytesTest` (`commonTest`, every target: 17 ids whose lengths straddle MD5's
padding edges, values from an independent Python `uuid3`) and `SchemaIdWireBytesEnforcementTest`
(`control-shared-proxy` desktopTest: every one of the 2,185 ids Control registers, against a
verbatim copy of the pre-step-1 code, plus every `typeMapping` key). Both were checked red against
a one-bit change to the version nibble.

### 2.3 Numbers (JVM, M-series Mac, 2026-12-14)

Benchmarks: `SchemaIdHashingBench` (`:core-common` desktopTest) and
`CoreSchemaConfigurationsBench` (`:control-shared-proxy` desktopTest), both skipped unless
`TENSHU_SCHEMA_ID_BENCH=1`; each file's KDoc has its command. Median of three rounds/runs; the `-Xint` rows are one run each.

| Measure | Before | After |
|---|---|---|
| `idToUuid`, warm, repeated id | 570 ns/op | **14 ns/op** |
| `idToUuid`, first sight of an id | 614 ns/op | 533 ns/op ¹ |
| `md5Hash`, 38-byte input | 231 ns/op | **123 ns/op** |
| Serialize 300 entities (59.6 KB) | 2,523 µs | **646 µs** |
| Parse the same | 4,056 µs | **1,062 µs** |
| `coreSchemaConfigurations()` cold, JIT | 209 ms | 204 ms |
| register 42 configs + first `getTypeId` | 30 ms | 29 ms |
| `coreSchemaConfigurations()` cold, `-Xint` | 887 ms | **784 ms** |
| register + index, `-Xint` | 125 ms | 112 ms |
| `idToUuid` over the 2,185 real ids, `-Xint`, warm | 32,474 ns/op | **367 ns/op** |

¹ One MD5 instead of two, but a first sight now also pays the memo insert and its share of the
geometric republishing.

**Reading it.** Step 1 makes every parse and serialize ~4× faster — the steady-state win, felt on
every IPC frame and every sync block. It barely moves a *JIT'd* cold graph build: on a warm JVM
the DSL, not the hashing, is the 200 ms. Interpreted (`-Xint`, the nearest analogue of a debug
ART build) it takes ~100 ms off the build, which is about the share the phone's samples put in
MD5 — the rest of those 3 s is the DSL itself, which only steps 2–3 remove.

### 2.4 Owed

- **Step 1's steady-state gain on a phone** is unmeasured: the cold-start question was settled
  on a release build (§7.1), the per-parse saving was timed only on the JVM.
- JS and iOS were not benchmarked; both lanes compile and run the pin test.

## 3. Step 2 — a generated, pinned id table per service

**What.** One generated table per service: for every id the service's modules register,
`id → (16 wire bytes, kind, owning module)`, where kind is composite / value / constant / union /
trait / operation / field / property / relation, and a reference marker for ids that resolve to a
`Reference`. Emitted as Kotlin (`commonMain`, a `ByteArray` literal per id or one packed
`ByteArray` + offset table — the packed form keeps the constant pool small on Android and the
JS bundle compact) under each service's `-common` module, plus one for `:core`.

**How it is produced.** By the same JVM walk as `SchemaShapeBaseline`: a test in
`:system-test-utils` over `serviceGraphConfigs()` (the same 42 modules as
`coreSchemaConfigurations()` today) renders the tables, and an **enforcement test** fails if any
table and its DSL disagree — an id in the DSL but not the table, the reverse, or different bytes.
Regeneration is the shape baseline's ritual: a system property rewrites the files and fails on
purpose, so the diff is reviewed. ⚠ A **new** service is outside the walk until its `-common`
module is added to `:system-test-utils`, exactly as House Rule 9 notes for the shape baseline —
the same omission costs the same way, so the two should share one list.

**What uses it at runtime.** `SchemaRegistry.getTypeId(bytes)` consults the union of the tables
before (or instead of) building `typeIdIndex`; `idToUuid` consults it before hashing, so a
first-party id is never hashed on a device at all. **Ids registered at runtime** — third-party
modules, test fixtures, anything not in a table — fall back to computing, through the step-1 memo.
The fallback is not an error path: it is how a third-party plugin works.

**Why the hash is still the truth.** The table is a cache of `idToUuid`, generated from it and
checked against it; it is never hand-edited and never a second scheme. SP-D6 stands.

⚠ **Collision check moves to build time.** `typeIdIndex` refuses two ids on one set of bytes
(threat model T-SP-02). With a table, the generator must make the same refusal over the whole
table, and the runtime fallback must still check a runtime id against the table.

## 4. Step 3 — per-service lazy registration

**Goal.** The id table (step 2) answers bytes→id and id→module without running any DSL; a
module's DSL runs the first time something needs one of its ids' *schemas, factories or ops*.
A cold start then builds only the modules the first screen and the store open actually touch.

### 4.1 What forces the whole graph today

There is **one forcing point**: `single<SchemaRegistry>` (`CoreCommonModule.kt`) →
`createDefaultSchemaRegistry` → `named("coreSchemaConfigs")` (`ProxyModule.kt`) →
`coreSchemaConfigurations()`, which reads all 42 top-level vals (on the JVM, reading one runs its
file's static initialiser) and registers each with its prerequisites. `TContext` alone is cheap:
it resolves components per lookup.

Who asks for it first:

- **Android `ControlApplication.onCreate`**: `startKoin` builds nothing (no `createdAtStart`), but
  `koin.get<PendingRequestsRepository>()` does — `TenshuPendingRequestsRepository` →
  `TenshuClient` → `TenshuEnvironment(schemaRegistry = get(), …)`. The same construction opens the
  `ObjectStore` inside `runBlocking` with `StoreSchemaMigrations(schemas = get())`, starts the
  `SchemaAnnouncer` (whose `announce()` walks every service schema), and builds a chain over
  `contactService`. `HostPairingMonitor` later reuses the same `TenshuClient`.
- **Desktop `Main.kt`**: `get<ProxyGateway>()` → `ClientRegistry` → `Database` → `ObjectStore`,
  opened with `StoreSchemaMigrations(schemas = get())`.

### 4.2 What needs *every* module, not one id

Lazy registration is only a win where a consumer asks about one id. These walk every config and
would force the whole graph again:

| Consumer | Walks | When |
|---|---|---|
| Store open (`StoreSchemaMigrator`, `SchemaMigrationRegistry.verify`, `coreReadableFloor`) | `serviceSchemas`, `schemaMigrations`, `allSchemas` | **every cold start** |
| `SchemaAnnouncer`, `AnnounceSessionImplementation`, `currentVersionFloors` | service versions, migration floors | startup + every client handshake |
| `DeviceSchemaVersionPublisher`, `SchemaPullFence`, `SyncObserver.blockStamp`, `RealmSchemaEpochWriter` | service versions | proxy init / first sync |
| `RelationRegistry` via `ProxyContext.relationRegistry` | `relationSpecs` | first save |
| `ContentDeclarationsCache`, `SchemaDrivenContentWalk`, `FreedContentResolver` | `registeredRelations` | per save (cached per `generation`) |
| `realmDataTypeIds`, `serviceDataArraysHolding` | `allSchemas`, `serviceDataRelations` | Data screen, `DeleteRealmData` |
| `StrandApply`, `TombstoneIndexBackfill` (`syncableTypes`) | `allSchemas` | background passes |

**The key observation: almost all of these want *service-level* facts — the version vector, the
migration chain, relation specs — not schemas.** So step 3 splits a module into two halves:

1. **A manifest, generated with the id table** (step 2): service id + version, migration floors,
   the id set, and the declarative relation/content edges. Enough for store open, the announce,
   the fence and the epoch writer. Built in microseconds from constants.
2. **The body**: schemas, factories, operations, mergers — built on first use of an id.

Migrations are the hard case: a `SchemaMigration` carries frozen schema snapshots, and the store
open runs `verify` over them. Either the manifest carries only the floor and the chain length
(and `verify` moves to the step-2 enforcement test, where it already effectively lives — it is a
developer check), or the store open builds exactly the modules whose stored version is behind,
which on a steady-state start is none.

### 4.3 What would break, and must be designed around

- **Keys that are not a type id.** `classToTypeMapping` (`KClass`), `relations` (`[from, rel]`),
  `serviceDataRelations`, `traitFactories` (`type × trait`), `valueRequirementBindings`, and
  `operations` (receiver type → op id; a client module adds ops onto a common module's type). The
  table must record, per id, **every** module that contributes under that id, and a lookup by a
  compound key must load the modules of each component. `classToTypeMapping` needs the generator
  to emit `KClass → id` too (Kotlin can reference the class constant from `-common`).
- **One id, several modules.** Client modules re-register common types to add RO factories
  (`timelineServiceClientModule` re-registers `Moment`, `SubjectRef`); field ids are in
  `typeMapping` too. The table maps id → set of modules, and "first use" loads all of them.
- **Order is semantics.** Every lookup is `configs.asReversed().firstNotNullOfOrNull` —
  last-registered wins — and `platformSchemaConfigs` (e.g. `coreCommonAndroidModule`) is appended
  last to override everything. Lazy loading must preserve the *declared* order, not load order: a
  module loaded late must slot in at its declared position. `owningServiceOf` additionally
  depends on which modules are loaded (it returns null for a type a service-less client module
  re-registered last).
- **`generation` and the caches keyed on it.** Every `registerConfig` bumps it, and
  `ContentDeclarationsCache` / `ProxyContext.relationRegistry` rebuild. Loading 42 modules one by
  one would rebuild them 42 times; if relation/content edges live in the manifest (4.2), the body
  loads stop bumping it.
- **Caches that assume a fixed schema set for the process**: `SyncObserver.blockStamp`,
  `SchemaPullFence.declaredVersions`, `RealmSchemaEpochWriter.declaredVersions`, the
  `SyncProcessor` / `PendingBlockRestamper` upcasters, the store-open migrator. Fed from the
  manifest, they stay correct, because the manifest *is* fixed for the process.
- **Prerequisites.** Only two production modules declare any (`fileServiceCommonModule` includes
  `notificationServiceCommonModule`; `fileServiceClientModule` includes the notification client
  module and the file common module). Loading a module loads its prerequisites first — already
  what `registerConfigImpl` does.
- **Thread safety.** Today `configs` is a plain list mutated during a single-threaded startup.
  Lazy registration mutates it under load from any thread; it must become a copy-on-write list
  behind an atomic (42 entries — the copy is free), and the three indexes must be rebuilt or
  patched under the same discipline.
- **Third-party modules** register at runtime and have no table entry: they stay eager, through
  the step-1 memo.

### 4.4 Order of work

1. Generate the manifest + id table (step 2), enforced.
2. Feed store open, announce, fence, epoch writer and block stamp from manifests. Measure: if the
   remaining cold-start cost is the first screen's modules, stop here and go to 3.
3. Make module vals lazy (`val x by lazy { tModule { … } }` behind a `ModuleHandle`) and the
   registry load on first id use. Keep an "eager" switch for tests and the enforcement walks.

## 5. Step 4 — toward schema-first code generation

`docs/tech-debt.md` *"Index-Based DTO Fragility"* names the long-term fix: schema-first code
generation of domain interfaces, DTOs, ROs and DSL extensions, with fast paths for base-schema
fields and a dynamic fallback for properties added by other modules. Steps 2–3 are its first
two increments:

- **Step 2 generates the first artefact** (the id table) from the schema, with the generator,
  the enforcement test and the regeneration ritual it will reuse for everything else.
- **Step 3 makes the module the unit of laziness**, which is also the unit a generator would
  emit.

What could be generated next, in order of payoff:

1. **The schema objects themselves** (`CompositeSchema`, fields, parents, type parameters) as
   constants. This removes the DSL's cost entirely for first-party types and turns the shape
   baseline from a pinned *check* into the *source*.
2. **DTO field indexes** — the "fast paths" of the tech-debt item. A generated
   `FIELD_NAME = 3` replaces `schema.values.indexOf(…)` lookups and fails at compile time on a
   reshape, instead of at parse time on a peer.
3. **`typeMapping` / `classToTypeMapping` / `referenceMapping` registration**, which today is
   repeated imperative DSL calls.

What must stay code:

- **Factories** (`dtoFactory`, `roFactory`, request-object factories): they construct Kotlin
  objects and close over behaviour; a generator can emit their *signatures*, not their bodies.
- **Dynamic-property chains** (`dynamicProperty`, `@defer`ed projections, relation specs with
  query bodies): they are chains over runtime data, not shapes.
- **Migrations** (`SchemaMigration`, `CompositeMigration`): their frozen `from`/`to` snapshots
  could be generated, their field mappings are decisions.
- **Mergers, maintainers, operation implementations**: behaviour.
- **Third-party modules**: whatever the generator produces, the DSL path stays, since a plugin
  registers at runtime (§3's fallback).

⚠ The generator must consume the schema as authored — the Kotlin DSL — until an authoring format
replaces it. Inventing a second source (a YAML/IDL) before step 3 has shown where the remaining
cost is would be the expensive half of the work for an unmeasured share of the win.

## 6. Startup work outside the schema

### 6.1 `ControlApplication.onCreate`

Everything after `startKoin` runs on the main thread before `ProxyService` can bind:

| Line | Needs the schema graph? | Could move |
|---|---|---|
| `get<AndroidPendingRequestNotifier>()` | no | stays (cheap) |
| `get<PendingRequestsRepository>()` + `notifier.start(…, repository.unread)` | **yes — builds it, opens the store in `runBlocking`** | to a background coroutine; the notifier subscribes when the repository is ready |
| `AndroidSchemaFenceNotifier(…).start(…, get<SyncHealthHolder>()…)` | no | stays |
| `HostPairingServiceLauncher(monitor = get<HostPairingMonitor>())` | yes (reuses `TenshuClient`) | same background coroutine, after the repository |
| `get<AppLockController>()` | no | stays |

Moving the two schema-bound lines off the main thread does not make the graph cheaper, but it
lets `ProxyService` bind and the first frame draw while it builds — and it is a day's work, not a
step-3 project. ⚠ The repository's `unread` drives *system notifications*: if the process was
started for a background `DrainSync`, the notifier must still be started before the drain
posts, so "start later" means "start on a background thread now", never "on first activity".
⚠ The store open inside `runBlocking` is the other main-thread cost and must move with it; any
binder call that arrives first then waits on the same `Database` instead of racing it.

### 6.2 An Android baseline profile for Control

**There is none today** — no module in the repo applies `androidx.baselineprofile` or depends on
`androidx.profileinstaller`. A release build of Control therefore JIT-compiles the schema DSL,
`ModuleConfigurationImpl`, `SchemaRegistry` and the parser on every cold start until ART's
background dexopt catches up.

Proposal:

- A `:control-baselineprofile` module (`com.android.test` + `androidx.baselineprofile`) with one
  generator: cold-start Control, wait for `ProxyService` bound, open the main screen.
- Covered by construction: `coreSchemaConfigurations()` and every module val, `tModule`/
  `ModuleConfigurationImpl`, `SchemaRegistry.registerConfig` and its indexes, `idToUuid`/`md5Hash`,
  `BinaryParser`/`BinarySerializer`, the store open and migrator. Add a rule file entry for
  `org.tenshu.core.common.**` as a floor so a path the generator misses is still compiled.
- `profileinstaller` in `:control` so sideloaded and F-Droid installs get it too (Play delivers
  cloud profiles itself; F-Droid and direct APKs do not).
- Measure with Macrobenchmark `StartupMode.COLD` on the release variant, before and after —
  which is also the honest replacement for the debug-build number in §1.

⚠ A baseline profile helps the *code*; it does not make 2,185 hashes or 42 DSL runs disappear.
It is the cheapest lever and should land first, but it does not replace steps 2–3.

## 7. Recommended order

### 7.1 Measured, and why steps 2–4 stopped (2026-12-17)

⚠⚠ **The ~3 s in §1 is a debug-build cost.** On the same phone, a **release** Control with steps
2–3 built (generated per-module manifest, lazy `SchemaRegistry` lookups) freed its main thread at
~2.8 s against ~2.7 s without them: the first module built at +2.73 s, the rest ~20 ms later. A
perfetto sched trace showed main **asleep** while incoming binder calls waited, so the schema
graph was never what release cold start waits on. The Timeline Home-load track later found the
release cost: the StrongBox decrypt of the device signing key (`timeline-home-load-performance.md`
§8.2). Steps 2–3 therefore cost a second registration path, a pinned manifest and a skipped
migration-chain `verify` at store open, for no gain, and were not merged. Steps 2 and 4 existed
to make step 3 possible and go with it. Re-open this only with a release measurement that puts
schema building on the critical path.

The order below is the original plan, kept for the record.

1. Step 1 (this PR). 2. Measure a **release** build on the phone, then add the baseline profile
(§6.2) and move the schema-bound `onCreate` lines off the main thread (§6.1) — both cheap. 3. Step
2, which pays for itself through the hashing and the build-time collision check. 4. Step 3's
manifest half (§4.4.2), then measure again before the lazy body half. 5. Codegen (§5) as the
tech-debt item's long-term fix, not as a startup measure.
