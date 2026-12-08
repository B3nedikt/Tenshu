# How-To: Wiring a New Feature Service into the Control Proxy

A feature service is five modules (`:x-service`, `-common`, `-client`, `-proxy`, `-test-utils`)
that pass their own tests long before any app can use them. This is the checklist for the day the
service joins a proxy: every place it must be registered, in order, with what breaks at each one
that is skipped.

[`add-composites-and-operations.md`](add-composites-and-operations.md) covers the step before
this one: the types and operations *inside* a service and their registration in the service's own
`ModuleConfiguration`. This document starts where that one ends.

⭐ **A service ships when it is in the proxy's schema list, not when its tests are green.** Every
service test builds its own `TestProxy` registry, and a registry a test assembles is never the
registry the app assembles, so nothing inside the service can see a missing registration. Calendar
shipped four phases and the inference track four slices that no device could run, for this reason
([`inference-service.md`](../proposals/inference-service.md) §17).

Throughout, `x` stands for the service's name (`photo`, `calendar`) and `X` for its capitalised
form. `:photo-service` is the smallest complete example to copy from; `:calendar-service` is the
one with a merger, a clock and a tombstone.

---

## The checklist at a glance

⚠ **Silent** means: compiles, the service's own tests pass, and `scripts/run-gate.sh` is green.

| # | Where | Skipped, it fails | Caught by |
|---|-------|-------------------|-----------|
| 1 | Gradle: `apps/control/control-shared-proxy/build.gradle.kts` | loudly on the platform you build; ⚠ **silently for iOS** off macOS | `compileKotlinIos*` (macOS only) |
| 2 | `coreSchemaConfigurations()` | ⚠⚠ **silently**: no row materialises on any device | nothing generic; add your types to `ProxySchemaCoverageTest` |
| 3 | The factory chain, three platforms | ⚠ **silently** on the platform that lacks the arm | `ServiceFactoryChainWiringTest` |
| 4 | `initXService()`, three platforms | ⚠⚠ **silently**: synced rows are stored but unfindable | nothing |
| 5 | `SemanticMergerRegistry`, three platforms | ⚠⚠ **silently**: concurrent edits fall back to last-writer-wins | nothing |
| 6 | Sync-cycle hook | ⚠⚠ **silently**: the op exists and nothing calls it | nothing |
| 7 | `PinnedServiceVersions` | ⚠ red only in `iosTestCheck`, which the gate does not run | every `<App>DeclaredServiceVersionsTest` |
| 8 | The JS runtime plugin | ⚠⚠ **silently** until step 7 is done; then red in the gate | JS `DeclaredServiceVersionsTest` |
| 9 | `:tenshu-sdk-ios-<app>` exports | loudly (Swift does not compile) | `scripts/ios-smoke.sh` |
| 10 | `:system-test-utils` lists and baselines | ⚠⚠ **silently**: the pin is absent, not wrong | nothing, until the first reshape breaks a peer |
| 11 | A second server URL | ⚠⚠ **silently** in a release build | nothing |
| 12 | `:hub` | nothing to edit; ⚠ a running hub must be rebuilt | nothing |
| 13 | App consent surface | ⚠ the Apps screen under-reports | `BundledAppTablesTest` (Fit and Photos only) |
| 14 | Counts and lists | stale docs | `check-agents-md-size.py` for `AGENTS.md` only |
| 15 | Verification | | |

Steps 1–5 and 7–8 apply to every service. Steps 6, 9, 11 and 13 apply only when the service has
the thing they wire.

⚠⚠ The table covers a step that is **skipped**. Two traps hit a step that is done: the release
order under step 2, and a hook installed once per client session under step 6.

---

## 1. Gradle dependencies

**`apps/control/control-shared-proxy/build.gradle.kts`**, next to the `:photo-service` lines in each source set:

| Source set | Add |
|------------|-----|
| `commonMain` | `:x-service`, `:x-service-common`, `:x-service-client` |
| `androidMain` | `:x-service-proxy` |
| `desktopMain` | `:x-service-proxy` (declared `api` there) |
| `iosMain` | `:x-service-proxy` |

- ⚠⚠ **`iosMain` is the one that gets forgotten.** Without it iOS does not compile at all, and
  neither `desktopTest` nor `./gradlew test` can see that: the root build skips the iOS *test*
  compile for every `-proxy` module, and Kotlin/Native cannot cross-compile an Apple target, so on
  Linux the iOS lane reports success having compiled nothing. The bar is
  `./gradlew :control-shared-proxy:compileKotlinIosSimulatorArm64` on a Mac.
- ⚠ **If `ProxyModule.kt` (commonMain) itself names a type from `-proxy`**, the `-proxy` module
  belongs in `commonMain` instead, as `:map-region-service-proxy`, `:identity-service-proxy`,
  `:storage-service-proxy` and `:inference-service-proxy` are. Declared per platform it breaks the
  commonMain metadata compile and the iOS compile.

**`apps/control/control-shared/build.gradle.kts`** only when one of Control's own screens reads the service. A
service wired for other apps needs nothing there.

**`tenshu-sdk-js/build.gradle.kts`** and **`tooling/system-test-utils/build.gradle.kts`** are steps 8 and
10.

---

## 2. The schema list

**`apps/control/control-shared-proxy/src/commonMain/kotlin/app/tenshu/control/di/ProxyModule.kt`**, function
`coreSchemaConfigurations()`: add `xServiceCommonModule` and `xServiceClientModule`, as a pair.

This one list is the service set of the Android proxy, the desktop proxy, the hub and every iOS
route-1 runtime. (Android's `platformSchemaConfigs` is for platform-only core types, not services.)

- ⚠⚠ **Without the common module the proxy cannot materialise the service's rows; without the
  client module it cannot build the operations' request objects.** On a device every write fails
  and every synced row stays invisible, while every test stays green.
- ⚠ `ProxySchemaCoverageTest` asserts over this list, but only for Mia's sources and three
  inference types. It does not cover a new service. Add an `assertNotNull(registry.getSchema(…))`
  there for the service's stored row and one of its operations.
- From here on the service's version is part of the vector every store is opened with, which is
  what steps 7 and 8 pin. A store that has never recorded the service is stamped at the current
  version and keeps every row, so joining the list needs no migration and no version bump.

### Release order

⚠⚠ **A device on a build without the service loses that service's rows for good.**

- `SchemaPullFence` fences only on services in the device's own version vector. A peer that has
  never heard of the service is not fenced and keeps pulling.
- Each of the service's blocks fails to parse there and is dropped
  (`SyncProcessor.processSyncBlock`), and the pull cursor still advances to the relay's
  `nextCursor`.
- Nothing rewinds the cursor when the device later updates. The store migrator stamps the newly
  known service at its current version and touches no rows, so the update finds no rows and
  fetches none.

So every device in the realm must carry the schema **before the first row of the service is
written**. That includes the hub (step 12) and the browser runtime (step 8).

- Ship this step, with steps 7 and 8, in a release **ahead of** the first build that can write a
  row.
- ⚠ That narrows the window and does not close it: a device that skipped that release is still
  exposed. A service whose rows must reach every device owes a backfill.

---

## 3. The operation factory chain

**`apps/control/control-shared-proxy/src/{android,desktop,ios}Main/kotlin/app/tenshu/control/di/PlatformProxyModule.kt`**,
in the `single<(String) -> OperationImplementation>(named("platformImplementationFactory"))`
definition: add a `?: xServiceProxyImplementationFactory(operationType, …)` arm to the chain,
next to `photoServiceProxyImplementationFactory`, in **all three** files.

- ⚠ **The list in step 2 is common and this chain is per platform, so they go out of step one
  platform at a time.** On the platform that lacks the arm, no implementation is found for any of
  the service's operations, and the other two platforms work. `ServiceFactoryChainWiringTest`
  scans the three files for an arm per listed service.
- ⚠⚠ **Read the tombstone emitter inside the lambda.** `TombstoneEmitterHolder` is filled on the
  last lines of the initialization hook (`emitterHolder.emitter = components.tombstoneEmitter`),
  after this `single` is built. So:
  - pass `tombstoneEmitter = emitterHolder.emitter` *inside* the `{ operationType -> … }` lambda,
    as the routine, photo and calendar arms do; or
  - give a component that is built once the **holder**, as the `ContactProxyComponents` single
    does (`tombstoneEmitterHolder = get()`).

  A `val emitter = emitterHolder.emitter` above the lambda, or a components object built in a
  `single` from the emitter's *value*, captures `null` for the life of the process. That compiles,
  the delete works on this device, and it never reaches another one.
- ⚠⚠ **The holders are the runtime's emitters, never one session's.** Control has one sync runtime
  and one client session per app, every session's initialization hook writes the same two holders,
  and each session has its own `SyncObserver`. So the hook stores
  `components.tombstoneEmitter` / `.syncBlockEmitter` / `.fileContentEmitter`, which are the same
  for every session, and **never `components.syncObserver`**: that is whichever app connected
  last, it stops consuming when that app disconnects, and its queue is not the caller's.
  - An operation that saves a row and then emits its bytes waits for **its own session** in
    between: `syncBlockEmitterHolder.awaitEmitIdle(sessionContext)`, not
    `holder.emitter?.awaitEmitIdle()` (which waits for every app's queue).
  - Work that runs for no client (a sweep, a scheduler hook) uses the holder as it is.
  - `SessionEmittersTest` pins all of it.
- A components object that takes the emitter by value is therefore **built per dispatch**, inside
  the lambda. Keep it cheap and stateless; state that must outlive one call lives in its own
  `single` or in a `val` above the lambda (the `miaActions` registry is the example).
- ⚠ **Pass a real clock.** A factory whose `nowEpochMs` defaults to `{ 0L }` stamps every row at
  1970, and "newest first" then sorts nothing.
- Give the service an operation-coverage test in its own `-proxy` module: every operation id the
  client module registers is answered by the factory. `MailOperationCoverageTest` is the pattern.

---

## 4. `initXService()`

Same three files, in `single<SessionContext.() -> Unit>(named(PROXY_PROCESS_INITIALIZATION))`:
call `initXService()` next to `initPhotoService()`.

- ⚠⚠ **That hook is the process's work, run once per proxy graph on the proxy's caller, before the
  first session** (`core-session-proxy-context.md` SC-D6, §15). Observers, schedules, holders,
  tick hooks and collectors all go there. The session hook (`named("platformProxyInitialization")`)
  is only a session's part in the sync engine and its recorder: put nothing else in it. ⚠ Nothing in
  the process hook may reach a session of its own registry synchronously on its own thread; that
  fails the graph for good. `ProxyInitializationWiringTest` pins both hooks' statements per host,
  in order, and says where to add yours.

- ⚠⚠ **Without it a row that arrives through sync lands in the store and stays invisible to the
  service's relations**: present but unfindable. Rows written on the same device look fine, so
  this shows only on the second device.
- If every relation the service declares is `maintained = true`, the function is one line,
  `installRelationMaintainer()` (`PhotoProxyInitialization.kt`).
- A service with no maintained relation and no observer has no init function (Mia, inference,
  map-region).

---

## 5. Semantic mergers

Same three files, in `single<SemanticMergerRegistry>`: `register(XMerger())` next to
`EventMerger()`. A service whose init registers its own mergers takes the registry as a parameter
instead (`initTimelineService(mergerRegistry)`, `initPlaceService(mergerRegistry, …)`).

- ⚠⚠ **Without the registration the row falls back to last-writer-wins.** Two devices editing the
  same row concurrently lose one edit, with no error on either.
- ⚠ A merger reads a collection field with `resolveListField`, never `getField`
  ([ADR 0024](../adr/0024-merger-field-resolution.md)).
- The same merger is owed in the JS plugin (step 8) and in `SystemTestPlatformModule.kt`
  (step 10).

---

## 6. Sync-cycle hooks

Only for a service with work to do on every sync cycle (polling a mailbox, renewing something).

Same three files, after `val components = initSyncService(…)`:
`components.scheduler.addSyncCycleHook { … }`. Precedents: `InviteResponsePickup` and
`MailSyncTick` (both wired in the platform modules) and `BackgroundGrantPoll` (installed inside
`:sync-service-proxy` by `installBackgroundGrantPoll`).

- ⚠⚠ **Without the hook the operation exists and nothing calls it.** Nothing moves and nothing
  errors.
- ⚠⚠ **The hook is installed once per client session, not once per runtime.** The initialization
  hook runs for every client session. From the second session on, `initSyncService` hands back
  the scheduler the first one built (`copyForSession`), `addSyncCycleHook` is a plain list add,
  and no hook is ever removed. With several apps bound, the same hook is in the list once per
  session.
  - A hook that does its work **inside** the tick (`invitePickup.checkOnce()`) is only repeated:
    the copies run one after another under the tick lock, and the self-gate makes the repeats
    cheap.
  - A hook that **launches** work beside the tick starts one copy per session, concurrently.
    Either install it where the runtime is built, on the runtime scope, as
    `installBackgroundGrantPoll` does in `initSyncService`; or keep its "is one running, when
    did the last one start" state in a Koin `single` that every session's hook shares. Mail is
    the example of the second: `single { MailSyncGate() }` in each platform module, handed to
    every session's `MailSyncTick` (`mail-service-proxy`, `MailProxyWiring.kt`).
  - A session ends and its hook stays. A hook that launches on a session scope must do nothing
    once that scope is no longer active, and must not claim the shared interval when it does
    nothing. `MailSyncTick.onSyncCycle` returns before it touches the gate.
- The hook must gate itself on local state and cost nothing when there is no work. ⚠ The scheduler
  catches and logs a throwing hook per tick, so a broken hook is silent too.
- ⚠ `addSyncCycleHook` runs after the scheduler's enabled guard, so a sealed-realm process never
  calls it. Work that must run there too uses `addMaintenanceHook`, as the orphaned-file sweep
  does.

---

## 7. The service-version pin

**`ios/tenshu-sdk-ios-core/src/serviceVersionPin/kotlin/org/tenshu/sdk/ios/PinnedServiceVersions.kt`**:
add `"tenshu/x/service" to 1` to `SERVICES`, sorted by id.

This is one committed file. The root build compiles it into the iOS test source set of every
`:tenshu-sdk-ios-<app>`, and `tenshu-sdk-js/build.gradle.kts` compiles it into the JS tests, so
the ten `<App>DeclaredServiceVersionsTest`s and the JS `DeclaredServiceVersionsTest` need no edit
of their own.

- ⚠⚠ **Do this in the same change as step 2.** With step 2 done and the pin untouched, every iOS
  guard is red, but they run in `./gradlew iosTestCheck` and not in `scripts/run-gate.sh`. The JS
  guard meanwhile stays **green**, because the browser runtime and the pin both lack the service.
  The pin is what turns the browser's omission into a red test.
- Any later version bump (House Rule 9) updates the same line.

---

## 8. The JS runtime

The browser runtime is a sync peer. Sync drops a block whose type it has no schema for while the
lane cursor moves past it, so a service the browser does not declare loses its rows at ingest,
and adding the plugin later does not bring them back.

1. **`tenshu-sdk-js/build.gradle.kts`**: `api(project(…))` for `:x-service`, `-common`, `-client`,
   and `-proxy` if the browser gets the operations.
2. **A plugin**, one of:
   - **sync only** (schema and mergers, no operations, no init): an entry in
     `SyncedServicePlugins.kt`. ⚠ The service's maintained relations are then not maintained in
     the browser; the change that adds a read surface owes the init call.
   - **a full plugin**: `XPlugin.kt` implementing `JsRuntimePlugin` (`schemaConfigs`,
     `operationFactory`, `mergers`, `initialize`). `PhotoPlugin.kt` is the template. Read
     `ctx.tombstoneEmitterHolder.emitter` inside the factory lambda, for step 3's reason.
3. **`JsRuntimeBuilder.kt`**: add the plugin to the registration list. Before `SyncPlugin` by
   default; a plugin that needs the scheduler `SyncPlugin` publishes declares
   `dependsOn = setOf("sync")` instead, as `ContactPlugin` does.
4. `DeclaredServiceVersionsTest` (`tenshu-sdk-js/src/jsTest`) then passes against step 7's pin.

- ⚠⚠ **A plugin whose `initialize` starts background work is a regression in the browser.** A tab
  is a poor executor; check what the service's init starts before calling it.
- ⚠⚠ **A new outbound host** must be named in the apex page's `connect-src`
  (`web/apex/csp/csp.ts`, [`web/architecture.md`](../web/architecture.md) §5.3) or every fetch to
  it fails in the browser with all gates green.

---

## 9. iOS app frameworks

Only when an app's **Swift** names the service's types: in that app's
`tenshu-sdk-ios-<app>/build.gradle.kts`, `export(project(":x-service-common"))` and the matching
`api(…)`, as `tenshu-sdk-ios-calendar` does. `export` is not transitive.

The runtime itself already has the service: every route-1 app assembles `buildProxyModule()` and
so reads step 2's list.

---

## 10. System tests and baselines

All in **`:system-test-utils`**. ⚠⚠ A new service passes every check here for the wrong reason
until it is added: it is outside the graph, so its pin is absent rather than wrong.

1. **`tooling/system-test-utils/build.gradle.kts`**: `:x-service-common` and `:x-service-client`, always
   as a pair (element request objects are registered only in `-client`). Add `-proxy` only for a
   system test that runs the service's operations.
2. **`ServiceGraphConfigs.kt`**, `serviceGraphConfigs()`: both modules. This list feeds
   `SchemaShapeBaselineEnforcementTest`, `ServiceMigrationChainsReachTheirVersionTest`,
   `ElementRequestObjectRegistrationTest` and `TypedPredicateReceiverTest`.
3. ⚠ **Two tests keep their own hand-written list** and do not read `serviceGraphConfigs()`:
   `PropertyKindBaselineEnforcementTest` and `OnDemandWriterCompletenessTest`, each in a private
   `serviceGraphRegistry()`. Add both modules to both.
4. **Regenerate both baselines.** Each command rewrites its file and fails on purpose; read the
   diff, then re-run without the flag.

   ```bash
   ./gradlew :system-test-utils:test --tests '*SchemaShapeBaselineEnforcementTest*' -Dtenshu.schemaBaseline.regenerate=true
   ```

   ```bash
   ./gradlew :system-test-utils:test --tests '*PropertyKindBaselineEnforcementTest*' -Dtenshu.propertyKindBaseline.regenerate=true
   ```

   The files are `tooling/system-test-utils/src/test/resources/schema-shape-baseline.txt` and
   `property-kind-baseline.txt`. A new service relation appears in the second one as `CHILD_ROW`.

   ⚠⚠ **A baseline that regenerates to no change after you added types means the service is not
   in the list that test reads.** Go back to items 2 and 3.
5. **For a system test that runs the service on two devices**, mirror the production wiring in
   `di/SystemTestProxyModule.kt` (the `coreSchemaConfigs` list) and `di/SystemTestPlatformModule.kt`
   (init call, merger, factory arm).
6. **A property with `Syncable(SyncStrategy.OnDemand)`** needs an `ExternalPropertyWriter` in the
   `DelegatingExternalPropertyWriter(…)` of all three `PlatformProxyModule`s, of
   `SystemTestPlatformModule`, and of `OnDemandWriterCompletenessTest.registeredWriters()`.
   Without a writer the bytes reach the content plane with nothing able to declare them.

⚠ These tests run in `:system-test-utils:test`. A run scoped to the service's own modules does not
execute them and is green while the tree is red.

---

## 11. A second server URL

Only for a service that talks to a server of its own.

**`apps/control/control-shared-proxy/build.gradle.kts`**: resolve the origin with `resolveProxyOrigin(key, env,
default)`, add it to the `generateProxyRelayConfig` task (an `inputs.property`, and a `const val`
in the generated `RelayConfig`), and read `RelayConfig.X_URL` as the last fallback in each
platform module, behind the runtime `System.getenv` / `System.getProperty` reads. `COMMERCE_URL`
is the precedent on all three platforms.

- ⚠⚠ **Never a hardcoded fallback in a platform module.** Android has no runtime knob, iOS has one
  only in a debug binary, and a packaged desktop app inherits no shell environment, so the
  fallback is what ships. A loopback default sends a release build's calls to an address that
  answers nothing.
- The browser needs the host in its `connect-src` too (step 8).
- With no transport configured, make the operation report that state by name rather than succeed
  empty.

---

## 12. The hub

Nothing to edit. `HubRuntime` boots `buildProxyModule()` plus the **desktop**
`buildPlatformProxyModule()`, so the hub has the service as soon as steps 2–6 are done on desktop.

- Whatever the desktop arm needs must resolve in a headless JVM.
- ⚠ A hub is a sync peer with the full service set. One built before this change does not declare
  the new service; rebuild and redeploy it from the same `master`
  ([`hub-pi-deploy.md`](hub-pi-deploy.md)).

---

## 13. The app consent surface

Only once an app dispatches the service's operations.

**`apps/control/control-shared-logic/src/commonMain/kotlin/app/tenshu/control/data/BundledAppManifestSource.kt`**:
an `AppPermission` per operation the app dispatches, in that app's manifest, added **in the change
that adds the caller**.

- ⚠ Without the entry the Apps screen under-reports the app, and can leave the whole service off
  its page: the list of services an app uses is derived from these entries.
- ⚠ **It cannot be added early.** `BundledAppTablesTest` pins Fit's and Photos' permission sets
  exactly, so an operation declared before a caller exists fails there as over-declaring. For the
  other apps no test checks either direction.
- If Mia should be able to read the service, it also needs a `MiaSource` entry;
  `ProxySchemaCoverageTest` checks that every source's service is in step 2's list.

---

## 14. Counts and lists

- `README.md`: the "N feature services" line near the top, and the table under *Feature services*.
- `docs/agent.md`: the count in §1 *Feature Services* and "Three of the twenty" in §8.
- `AGENTS.md`: the spelled-out count in *Repo layout*. Run `python3 scripts/check-agents-md-size.py`.
- `settings.gradle.kts`: the service's `include` block carries a one-line comment naming its
  design doc.
- The service's own proposal: move its "owed when it joins a proxy" list to as-built.

---

## 15. Verification

| Run | Covers | Does not cover |
|-----|--------|----------------|
| `scripts/run-gate.sh` (full, not `--quick`, not one module) | steps 2–3 guards, step 8's guard, step 10's baselines | iOS guards; anything on a device |
| `./gradlew iosTestCheck` (macOS) | step 7's ten iOS guards | Swift |
| `./gradlew :control-shared-proxy:compileKotlinIosSimulatorArm64` (macOS) | step 1's `iosMain` dependency | |
| `scripts/android-smoke.sh` (House Rule 8) | startup wiring, schema lockstep across installed apps | a service nobody exercises at startup |
| One write and one synced read, per platform, on real devices | steps 4–6 | |

- ⚠ Read the smoke gate's output, not only its exit code: a registration gap shows there as an
  `IPC Client -> Failure … error/internal` line, not a crash. Piping it through `tail` hides the
  exit code.
- ⚠⚠ The smoke gate launches apps and asserts no crash, and a service nobody calls at startup does
  not crash. Steps 4, 5 and 6 have no automated guard: check them with two devices.

---

## Wire round-trip: a composite that crosses client → proxy

⚠⚠ **A composite an operation takes or returns must be registered as a runtime composite in the
service's `-common` module**: `composite(X::class, X.Schema, ::XDto)`. A `type(…)` registration in
the `-client` module is additional and never sufficient: it records the class and a request-object
factory, and no composite factory.

- There are two failures, and they need different guards:
  - **No composite factory.** The proxy cannot build the value it returns:
    `No composite factory registered for type: …`. Visible in-process, but only to a test that
    drives the operation through a real client and asserts the **fields** of what comes back, as
    `ReverseGeocodePlaceOpTest` does. Reading the fields is what proves the composite was built.
  - **No type id.** The receiving side cannot parse the bytes:
    `No type id registered for bytes: …`. ⚠⚠ **In-process tests cannot see this one at all**: the
    in-process connection hands live `Data` objects to its listeners and never runs the binary
    serialiser, so the gap appears only over real IPC (Android Binder, the desktop socket). Guard
    it with a serialise → parse round trip over the real registry, as `B3WireTypesRoundTripTest`
    does.
- On a device both usually show as an empty screen, because the caller folds the failure.
- Reshaping such a composite later, including adding an optional parameter, is a wire change under
  House Rule 9.
