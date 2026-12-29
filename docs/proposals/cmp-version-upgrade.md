# Compose Multiplatform 1.7.3 → 1.9.3+ upgrade — scoping

**Status:** v0.2 — **IMPLEMENTED 2026-07-08 (green; pending maintainer desktop-`run` + PR).**
Lifted the CMP **1.7.3** pin → **1.11.1** in one coordinated PR. Triggered by the Maps app's Ph7
(`docs/proposals/maps-app.md` §6), which needs a live **MapLibre** basemap binding (CMP ≥ 1.8).
Supersedes the tech-debt entry's conclusion (`docs/tech-debt.md` → *CMP Version Pin* now RESOLVED).

**As-built (§2/§5 confirmed — all mechanical, zero source drift):** bumped `jetbrains-compose`
`1.7.3 → 1.11.1`; deleted the **11** `force()`/`exclude()` resolutionStrategy blocks (+ the
hardcoded skiko `0.8.18` and the explicit `skiko-awt-runtime-macos-*` desktop deps) and the **6**
`fixComposeResourcesForAndroid` Sync-task workarounds. Empirical resolutions: skiko `0.144.6`
(not the §2-guessed `0.9.22.2` — 1.11.x uses a new scheme), JB `material3` `1.9.0` — **both
plugin-managed, no manual catalog pins needed** (Q2 = full delete confirmed). Android compose
resources now land via the plugin-native `copyAndroidMainComposeResourcesToAndroidAssets`.
Q3 = androidx compose BOM left pinned (`2026.05.00`, no split-brain). Q4 = Preview namespace flip
deferred (warnings-only follow-up; at 1.11.1 the compiler deprecates the *JB* namespace and prefers
`androidx` — the reverse of the 1.7.3 side-effect). **Kotlin stayed 2.3.21 → SKIE pin untouched.**
**Green:** `ui-core` + all five apps' `desktopTest` + Android `compileDebugKotlin`, full
`./gradlew test`, and `scripts/android-smoke.sh` (Control + Drive install/launch, no crash/ANR).
**Pending:** maintainer desktop-`run` click-through (sandbox can't screenshot) + squash-merge.

**Decisions (§11, locked 2026-07-08):**
- **Go** on the upgrade as its own track.
- **Target CMP 1.11.1** (Q1); fall back to **1.9.3** only if 1.11.1's source delta proves large
  during the `ui-core` step.
- **One coordinated PR** (§7) — `ui-core` + all five apps bumped + force-blocks stripped + fixed
  together; a half-bumped module graph will not resolve.
- **Maps Ph7 ships the schematic `MapSnippet` now** (Ph7a); live MapLibre swaps in
  after this track merges.
- Q2 (full delete vs minimal force) determined empirically in step 2. Q3/Q4 (androidx BOM, Preview
  namespace) settled inline during implementation.

**Owner's note:** this is a platform-wide toolchain change (every Compose UI module across
Drive / Control / Timeline / Fit / Maps), so it wants explicit sign-off on **target version**
and **rollout shape** before code. The empirical findings in §2 were produced by probing in a
throwaway worktree; no repo files changed.

---

## 1. Why the pin can move now (corrected finding)

The tech-debt entry pins CMP at **1.7.3** because newer CMP (e.g. 1.10.3) threw
`NoSuchFieldError` / `NoClassDefFoundError` in `desktopTest` under **AGP 9.1.x + Kotlin 2.3.x**.
Its **"revisit when AGP is bumped"** trigger has since fired — the repo is now on **AGP 9.2.1**.

Re-testing under the *current* toolchain (AGP 9.2.1, Kotlin 2.3.21, Gradle 9.4.1) found the
pin's cause is **resolved upstream**, but only above a version floor the earlier note didn't
capture:

- **AGP 9 support was *added* in CMP 1.9.3 / 1.10.0** ([KMP docs](https://kotlinlang.org/docs/multiplatform/multiplatform-project-agp-9-migration.html)).
  CMP **1.8.2 and 1.9.0 predate it** — they fail at *configuration time* with
  `KotlinMultiplatformAndroidComponentsExtension.onVariant(...)` (the AGP-9 KMP-library variant
  API). That is the wall an initial probe hit; it is **not** the pin's `desktopTest` issue and
  it is **gone at 1.9.3**.
- At **CMP 1.9.3** on this exact toolchain: the `onVariant` wall **clears**, dependencies
  **resolve**, and Compose-resource generation **runs**. The remaining failures are ordinary
  **source/coordinate drift** (§2), not a hard incompatibility.

**Net:** the pin is not stale-by-luck — it is liftable *because* AGP moved to 9.2.1 and CMP
1.9.3 added matching support. The blockers below are mechanical.

## 2. What actually breaks at 1.9.3 (all mechanical)

Three things, all fixable:

1. **The `force()` / `exclude()` blocks are the 1.7.3 workaround and now actively harm.**
   Each Compose module force-pins *every* compose artifact to one umbrella version and
   `exclude`s the `androidx.compose.*` groups. At 1.7.3 that avoided a JetBrains-vs-androidx
   class collision; at **1.9.x the classes live under `androidx.compose.*`**, so the excludes
   strip the real `Composable`/`runtime` classes → `Unresolved reference 'Composable'`. These
   blocks should be **removed** (hypothesis) or reduced to a minimal targeted force.
2. **`material3` is version-decoupled from the umbrella.** `org.jetbrains.compose.ui:ui`,
   `:foundation`, `:runtime` publish `1.9.3`, but **`org.jetbrains.compose.material3:material3`
   stops at `1.9.0`** (`material3:1.9.3` is a 404). Any force referencing `$composeVersion` for
   material3 must target its own line.
3. **skiko bumps `0.8.18 → 0.9.22.2`** (the skiko bundled by CMP 1.9.x).

**Not affected — the load-bearing de-risker:** **Kotlin stays 2.3.21.** Since Kotlin 2.0 the
Compose *compiler* ships with Kotlin (the `kotlin.compose` plugin), decoupled from the CMP
*runtime*. This upgrade moves only the **runtime + gradle plugin**, so it does **not** touch
the Kotlin compiler or the **SKIE ⨯ Kotlin pin** (`skie = 0.10.12`, zero headroom — see
tech-debt). No Kotlin/AGP/Gradle bump is required.

## 3. Target version

| Option | Notes |
|--------|-------|
| **CMP 1.9.3** | The empirically-probed floor for AGP 9 on this toolchain. Conservative; smallest source delta from 1.7.3. |
| **CMP 1.11.1** (latest stable) — **recommended** | Latest is always compatible with the latest Kotlin; min Kotlin 2.1.0 (we're on 2.3.21). More source drift than 1.9.3 but avoids a second upgrade soon, and 1.11.x is where MapLibre-Compose bindings are actively tested. skiko/material3 pins differ from 1.9.x — pin them from the chosen version's poms. |

Recommendation: **target 1.11.1**, but keep 1.9.3 as the documented fallback if 1.11.1's source
delta proves large. (1.12.x is beta — out.) Exact skiko + material3 versions are read from the
chosen CMP's `ui-desktop` / `material3` poms at implementation time, not guessed.

## 4. Blast radius (concrete)

- **11 build files** carry the `force()`/`exclude()` + hardcoded skiko `0.8.18`:
  `ui-core`, and `{drive,control,timeline,fit,maps}-{shared-ui|shared|desktop}` (per app: the
  shared-UI/​shared module + the desktop run module).
- **6 build files** carry the `fixComposeResourcesForAndroid` Sync-task workaround + the
  `androidComponents { onVariants { … addStaticSourceDirectory } }` asset wiring:
  `ui-core`, `{drive,control,fit,timeline,maps}-shared-ui`/`control-shared`. **Candidate for
  deletion** — CMP 1.9.3 adds first-class AGP-9 Compose-resource support; validate by removing
  and checking Android resource generation.
- **5 Android app modules** apply `platform(libs.compose.bom)` (androidx BOM `2026.05.00`):
  `control`, `drive-android`, `fit-android`, `timeline-android`, `maps-android`. Reconcile the
  androidx BOM with the CMP-managed versions (or drop the manual force where the plugin now
  manages it).
- **31 source files** import `org.jetbrains.compose.ui.tooling.preview.Preview` (a documented
  side-effect of the pin). Check whether the androidx `Preview` namespace is again usable at the
  target; if so this is an optional cleanup, not a blocker.
- **Version catalog** (`gradle/libs.versions.toml`): `jetbrains-compose`, plus new pins for the
  decoupled skiko + JetBrains-material3 lines.

## 5. Migration plan (ordered)

1. **Bump the catalog** `jetbrains-compose` → target; add `skiko` + `jetbrains-compose-material3`
   version entries (replace the 11 hardcoded `0.8.18` and the material3 `$composeVersion` forces
   with catalog refs — or delete per step 2).
2. **Delete the `force()`/`exclude()` blocks** in the 11 files (the hypothesis: unnecessary at
   1.9.x). Rebuild each module's `desktopTest`; if a genuine collision remains, re-add a
   **minimal, commented** targeted force rather than the whole apparatus.
3. **Delete the `fixComposeResourcesForAndroid` workaround** in the 6 files; verify Android
   Compose-resource generation still runs (`:<app>-android:compileDebugKotlin` + a resource-using
   screen).
4. **Reconcile the androidx compose BOM** in the 5 app modules.
5. **Source fixes** for CMP 1.7→target API drift (the `AppBottomSheet`/`AppDialog` etc.
   `Unresolved reference` class in `ui-core` first, since everything depends on it). Optionally
   flip the `Preview` import back to androidx.
6. **Update the pin docs**: rewrite the `docs/tech-debt.md` CMP entry (or retire it) and drop
   the CMP-1.7.3 caveats from `CLAUDE.md`.

Sequence within the module graph: **`ui-core` first** (all UI depends on it), then per app
(Drive / Control / Timeline / Fit / Maps), each gated on its `desktopTest` + Android compile +
a desktop `run` smoke.

## 6. Validation (House Rule #7)

Per module, green before moving on:

- `./gradlew :<module>:desktopTest` — the exact environment the pin cited.
- `./gradlew :<app>-android:compileDebugKotlin` — AGP-9 Compose-resource path.
- `./gradlew :<app>-desktop:run` — boots + renders (human/desktop smoke; screenshotting is
  sandbox-blocked, so this is the maintainer's click-through).
- Full `./gradlew test` at the end.
- Android on-device smoke for at least one app (resource + Preview path differs on device).

## 7. Rollout shape (decision needed)

- **One coordinated PR** — recommended. The force blocks are a *shared* apparatus; a half-bumped
  graph (some modules 1.7.3, some target) will not resolve, because a downstream app pulls both.
  A single PR that bumps + strips + fixes across `ui-core` + all five apps is the honest unit.
- **Staged (`ui-core` + one app first)** — only viable if the intermediate state compiles, which
  the shared force blocks make unlikely. Not recommended.

Either way this is **its own track**, landed **before** the live-MapLibre Maps Ph7 (which sits
on top of it). Until it lands, Maps Ph7 ships the **schematic `MapSnippet` render behind the
`expect`/`actual` seam** (`maps-app.md` §6 Ph7, Option A) so Maps is not blocked on this.

## 8. What it unblocks / pays for itself

- **Live MapLibre** for Maps Ph7 (the trigger) and any future map surface.
- **Deletes the `fixComposeResourcesForAndroid` hand-wiring** (6 files) — a maintenance tax that
  only exists because 1.7.3's resource path didn't work with the AGP-9 KMP plugin.
- **Removes 11 files of `force()`/`exclude()` cruft** — the pin's workaround.
- Two-plus years of Compose fixes/perf across Drive/Control/Timeline/Fit/Maps.

## 9. Alternatives considered

- **Isolate the AGP-specific Compose wiring into a `ui-core` Android wrapper** (raised in
  review) — does not help: the blocker was CMP-plugin ⨯ AGP-version *coordinate* coupling
  (fixed by CMP 1.9.3), not android-specific code that could be hidden behind a module boundary.
- **Bump AGP/Gradle further** — the toolchain is already *past* the AGP-9 floor; the fix is the
  newer **CMP**, not a newer AGP. A Kotlin bump is explicitly *not* wanted (SKIE pin).
- **Stay on 1.7.3, ship Maps with the schematic map only** — viable indefinitely for Maps slim
  (the schematic is faithful to the handoff's `MapSnippet`), but leaves the pin + workarounds +
  the live-map ceiling in place. This upgrade is worth doing on its own merits regardless of Maps.

## 10. Open questions

- **Q1 — target 1.11.1 or 1.9.3?** (§3). Recommend 1.11.1; fall back to 1.9.3 if source delta bites.
- **Q2 — can the `force()`/`exclude()` blocks be fully deleted, or is a minimal targeted force
  still needed** for a residual androidx-vs-JB collision on some module? (Determined empirically
  in step 2; hypothesis = full delete.)
- **Q3 — androidx compose BOM**: keep pinned (`2026.05.00`) or let the CMP plugin manage it? Pick
  one to avoid split-brain versions in the app modules.
- **Q4 — flip `Preview` back to the androidx namespace** (31 files) in this PR, or leave as a
  follow-up cleanup?

## 11. Decision needed

1. **Go / no-go** on the upgrade as its own track.
2. **Target version** (Q1) and **rollout shape** (§7).
3. Whether Maps Ph7 ships the **schematic render now** (unblocked) or **waits** for this track.

## 12. Version

CMP-upgrade scoping v0.1 · 2026-07-08. No code. Empirical basis: throwaway-worktree probe under
AGP 9.2.1 / Kotlin 2.3.21 / Gradle 9.4.1 — CMP 1.8.2/1.9.0 fail (`onVariant`, pre-AGP-9); CMP
1.9.3 clears config + resolution, leaving only force-block/​material3/​skiko/​source drift.

---

## 13. Follow-up bump — CMP 1.12.0 + BOM 2026.08.00 (2026-08-26)

Routine maintenance bump, one release behind on both halves. **The two move together**, and that
is the only non-obvious part of this track's steady state:

| Catalog key | From | To |
|-------------|------|----|
| `compose` (`androidx.compose:compose-bom`) | `2026.06.01` | `2026.08.00` |
| `jetbrains-compose` (`org.jetbrains.compose` plugin) | `1.11.1` | `1.12.0` |

BOM `2026.08.00` carries `androidx.compose.{ui,runtime,foundation,material}` **1.12.0**, and CMP
**1.12.0** wraps that same androidx release. Bumping either alone splits the Compose runtime the
Android app modules resolve from the one the KMP UI modules resolve — the exact split-brain Q3
(§10) was asking about. There is no `2026.07.x` BOM; Google skipped the month.

`material3` stays pinned at **1.4.0** by hand — the BOM maps it to 1.4.0 at both the old and new
version, so the narrow per-module `resolutionStrategy` (docs/agent.md *Material3 Alignment*) is
unchanged. `material-icons-extended` is still 1.7.8 in both BOMs.

**Kotlin:** none needed. CMP 1.12.0 publishes against `kotlin-stdlib` 2.2.20 and the repo is at
2.4.10 (newer compiler, older klib — the supported direction). The Compose *compiler* comes from
the `org.jetbrains.kotlin.plugin.compose` plugin at `version.ref = kotlin`, so it is not coupled to
the CMP version at all. SKIE's Kotlin pin is untouched.

**Source drift: zero.** No call-site changes, no new deprecations hit, no resolutionStrategy edits.

**Validation** (House Rule #7) — all four gates run on the bump alone:

- `./gradlew assemble` — green. (⚠ It also surfaced a **pre-existing, unrelated** failure:
  `:calendar-shared-logic:compileTestKotlinIos{Arm64,SimulatorArm64}` — four
  `MutableList.replaceAll` call sites in `CalendarManagementViewModelTest`, which binds to
  `java.util.List.replaceAll` on JVM but to an `@ExperimentalNativeApi` `actual` on K/N. Reproduced
  identically with the versions reverted; the module is Compose-free by construction. It is latent
  because neither `run-gate.sh` nor `iosKotlinCheck` compiles iOS **test** source sets. Since fixed.)
- `scripts/run-gate.sh` — all green, 112 test tasks, 1436 fresh test classes.
- `./gradlew iosKotlinCheck` + `scripts/ios-smoke.sh --build-only drive` — both pass (the Swift
  half matters here: CMP is what the iOS shells link).
- `scripts/android-smoke.sh` — PASSED, including the Fit/Contacts canary lockstep (`schema v20 ==
  source`). ⚠ Took three runs for environmental reasons already documented elsewhere: the
  `packageDebug`/`mergeLibDexDebug` AGP flake, then an LMK reap of Fit
  (`exit-info reason=3 LOW_MEMORY`, 135 MB free) that a cold boot cleared. Neither was the bump.

---

## 14. Follow-up bump — CMP 1.12.1 + BOM 2026.09.00 (2026-10-14)

A patch on both halves, taken in the 2026-10 dependency sweep alongside Gradle 9.8.1. The pair still
matches: BOM `2026.09.00` maps `androidx.compose.{ui,runtime}` to **1.12.1**, and CMP **1.12.1**'s
`ui` module requires `androidx.compose.runtime:runtime-retain` **1.12.1**. `material3` (1.4.0) and
`material-icons-extended` (1.7.8) are unchanged in the BOM, so the hand pin and the per-module
`resolutionStrategy` stay as they are.

---

## 15. Follow-up bump — CMP 1.13.0 + BOM 2026.11.01, with Kotlin 2.5.0 (2026-12-21)

Taken for `maplibre-compose` 0.22.0, which requires Compose 1.13.0 and Kotlin 2.5.0 and is what
unblocks the Windows desktop map (`desktop-basemap-renderer.md` §10). One PR, whole repo:

| Catalog key | From | To | Why |
|-------------|------|----|-----|
| `compose` (`androidx.compose:compose-bom`) | `2026.09.00` | `2026.11.01` | The pair rule |
| `jetbrains-compose` (`org.jetbrains.compose` plugin) | `1.12.1` | `1.13.0` | maplibre-compose 0.22 |
| `kotlin`, `kotlin-test` | `2.4.20` | `2.5.0` | maplibre-compose 0.22 (its klibs and `kotlin-stdlib` are 2.5.0) |
| `skie` | `0.10.15` | `0.10.17` | 0.10.15 stops at Kotlin 2.4.20 |
| `maplibreCompose` | `0.20.0` | `0.22.0` | The trigger |

**The pair still matches, and the next BOM would not.** BOM `2026.11.01` maps
`androidx.compose.{ui,runtime,foundation,material}` to **1.13.0**, and CMP **1.13.0**'s `ui` requires
`androidx.compose.runtime:runtime-retain` **1.13.0**. `2026.12.00` maps them to 1.13.1: do not take it
until CMP 1.13.1. Both poms were read from the repositories, not inferred.

⚠ **`material3` moved in the BOM** (1.4.0 → 1.5.0 at `2026.11.01`) but the catalog's hand pin
(`material3 = "1.4.0"`) and the per-app narrow `resolutionStrategy` (docs/agent.md *Material3 Alignment*)
were left as they are, and still agree: CMP 1.13.0's `compose.material3` is JetBrains `material3` 1.9.0,
which depends on androidx `material3` 1.4.0 (`dependencyInsight`, `:maps-shared-ui` and `:maps-android`).
Moving the Material line is a separate, visible UI change.

**SKIE:** 0.10.17's `KotlinCompilerVersion` table (read from its Gradle plugin jar) ends `…, 2.4.20, 2.4.21,
2.5.0`, so 2.5.0 is again the top of its range. The `ios-about` notice moves with it.

**Other compiler plugins:** none to bump. The Compose compiler and kotlinx-serialization plugins are
`version.ref = kotlin`; the repo applies no KSP, kapt, detekt or ktlint. Koin 4.2.2 needs no change for
2.5.0. No module sets `allWarningsAsErrors`, so Kotlin 2.5's new warnings (about 150 "unused return value"
on `runCatching`, and CMP 1.13 deprecating the `compose.*` Gradle accessors) stay warnings and are left.

**Source drift:** confined to the map, plus one Kotlin 2.5 error. `:ui-map` (Android and iOS) and
`:ui-map-maplibre` were ported to the 0.22 API (package moves, `moveCamera(…toCameraUpdate())`, gestures in
`GestureOptions`, `MapUiOptions.None` gone). Kotlin 2.5 makes a non-local `return` inside an expression-bodied
function without a declared type an error (`RETURN_IN_FUNCTION_WITH_EXPRESSION_BODY_AND_IMPLICIT_TYPE`); one
function had it (`ModelTransferJobService.watchProgress`, now `: Unit`). The non-mechanical parts — the
Android backend pinned to OpenGL ES, the Linux backend pinned to OpenGL, and the packaged engine library
loaded by Tenshu rather than by a library property — are in `ui-map-agent.md` *Render backend* and
`desktop-basemap-renderer.md` §10.

⚠ **One behaviour change seen in a test.** At 1.13 a press on a clickable that is only partly inside its
scroll container first scrolls it fully into view, so the release lands off it and the click is dropped
(`HomeScreenTest.weekCardsAndStatsOpenTheirMetric`, measured: the Steps card moved 754 → 539 px on the press;
at 1.12.1 the same click opened it). The test now scrolls the whole card into view before tapping, which is
what it meant. Whether a real mouse click on a half-hidden card now needs a second click was not checked.

**Validation:** see the PR. iOS (compile, SKIE, `scripts/ios-smoke.sh`), macOS and Linux map renders were
not run: the bump was made on a Windows host.

### 15.1 `compileSdk` 37.2 (resolved in the same PR)

At `compileSdk = 37` (Platform 37.0) `checkDebugAarMetadata` failed in **every** Android app, not only the
map-bearing ones: Compose 1.13.0 itself (`androidx.compose.{ui,ui-tooling,ui-tooling-data,foundation,
foundation-layout,animation}-android` 1.13.0) declares `minCompileSdk=37`, `minCompileMinorSdk=1`, and
`maplibre-compose-android` 0.22.0 and `regional-preferences-android` 0.1.0 declare minor 2. Kotlin compilation
was unaffected; packaging, the app unit tests and the smoke gate were not.

So every Android module (165 build files) now says `compileSdk { version = release(37) { minorApiLevel = 2 } }`,
the AGP 9.5 DSL for a minor platform (`CompileSdkSpec.release(Int, CompileSdkReleaseSpec.() -> Unit)`, read from
`gradle-common-api` 9.5.0; the same block exists on the KMP `android {}` target, which has no `compileSdkMinor`
property). It is spelled out per module, like the `compileSdk = 37` it replaced, rather than set from the root
build: a root `subprojects {}` hook would have to reach two different extension types and race each module's
own value. ⚠ It needs **SDK Platform 37.2** (`platforms;android-37.2`; `scripts/cloud-setup.sh` installs it).
`minSdk` (24) is unchanged; `targetSdk` moved to 37 with it (§15.2).

### 15.2 `targetSdk` 37 (Android 17)

All eleven apps target 37. The official "apps targeting Android 17" list was read against the code; what
it leaves behind:

- **Cross-app open.** A target-37 app must stop passing `MODE_BACKGROUND_ACTIVITY_START_ALLOWED`.
  `fireLaunchTicket` passes `MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE` from API 36 up: the caller
  is the visible app acting on a tap, which is the case that mode names.
- ⚠ **A calendar subscription on the home network no longer loads on Android 17.** A target-37 app needs
  the `ACCESS_LOCAL_NETWORK` runtime permission to reach a private address, and Control (the only app
  with `INTERNET`) does not declare it, so a LAN-hosted ICS URL times out. Nothing else on Android talks
  to the LAN. Declaring the permission means a "nearby devices" prompt in Control; not decided.
- ⚠⚠ **A dev build pointing Control at `http://10.0.2.2:8080` no longer reaches the host.** The
  emulator's host alias counts as local network (seen 2026-12-23 on an API 37 image): Control's
  connect times out while a shell on the same emulator connects, and neither `cmd appops set …
  ACCESS_LOCAL_NETWORK allow` nor the `RESTRICT_LOCAL_NETWORK` compat switch changes that. What
  works: build with `TENSHU_RELAY_URL=http://localhost:<port>` (and the commerce and mail origins
  likewise) and run `adb reverse tcp:<port> tcp:<port>` per emulator. Loopback is not local network,
  and the network security config already allows cleartext to `localhost`.
- Certificate Transparency and Encrypted Client Hello are on by default at 37. No trust manager or pin
  is customised, so no change was made; both have a per-domain opt-out in the network security config.
- Not affected, each checked by grep: widget bitmap cap, `MessageQueue` reflection, `static final`
  writes, native libraries loaded from writable files, the Contacts `Data` view, background audio,
  orientation and resizability opt-outs, RFCOMM, the keystore key cap. ⚠ The JNI inside ONNX Runtime,
  MediaPipe, MapLibre and bundled SQLite was not audited; a device run is the check.
