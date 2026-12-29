# Desktop basemap: a real default map for Mac and Windows

**Status:** Spike and Fit memory measurement run 2026-11-22: **passes with conditions on the macOS
direct build; that spike did not run Windows** (§4a, §4b). ⭐ **The macOS renderer is built (§7).** D1–D3 in §6 are decided. Notarization and
App Store validation are still owed. ⭐ **Linux runs it too** (§8), through MapLibre's OpenGL runtime. ⭐ **On `maplibre-compose`
0.22.0 since 2026-12-21** (§10): the Windows blocker's fix, with Kotlin 2.5 and Compose 1.13. ⭐ **Windows x64 draws
it since 2026-12-24** (§11), with Vulkan, its natives staged in the MSIX; Intel and NVIDIA are unverified.
**Date:** 2026-11-22
**Related:** [`maps-region-delivery.md`](maps-region-delivery.md) track 4a,
[`ios-apple-maps-option.md`](ios-apple-maps-option.md) D1/D6/§8.5, threat model A35(f), T-MR-05.

## 1. Recommendation

**Embed MapLibre, in this order: prove Windows, notarization and a real Mac App Store build, then
ship with lazy initialisation.** The spike rendered our own offline tiles in a signed macOS app with the network denied. No
hard blocker appeared on macOS. Do **not** write a Compose vector renderer: it would be a second
cartographic engine that every future style change has to be proven against, and the reason to take
that cost, a native dependency being unworkable, has not materialised.

The results that could still change this are **Windows**, which has not been run at all, and **App
Store review**, which has not been attempted. Memory is
acceptable for a hero map: about **+85–115 MiB** inline in Fit's real screens (§4b).

## 2. Where things stand

- Desktop draws no map by default. Fit, Timeline and Maps show the route or pin on a plain surface
  reading "Map not available".
- Apple Maps is an opt-in macOS snapshot for inline heroes. It cannot be the default (D1), and it
  does nothing for Windows.
- ⭐ **"Externally blocked" is no longer true on macOS.** `org.maplibre.compose` 0.20.0, the version we
  already pin, ships as `maplibre-compose-jvm`, and it renders offline `pmtiles://file://` (§4a). The
  version-catalog comment ("desktop target ~15% complete") is stale.
- The engine is not in the 261-byte `maplibre-compose-runtime-*` jars. It is in the classifier jars
  of `org.maplibre.nativeffi:maplibre-native-ffi-runtime-<backend>-jvm` (`natives-<os>-<arch>`). The
  binding uses `java.lang.foreign`, so it needs JDK 22+. The desktop apps already bundle 25.

## 3. The options

| | A. Embed MapLibre | B. Compose renderer on `:vector-tile` + `:basemap-core` |
|---|---|---|
| **Reuses** | The style JSON, glyphs, tiles and region delivery, unchanged | PMTiles directory, MVT decoder, palette, camera maths |
| **Must build** | `actual`s, native packaging, signing | Tile cache, polygon tessellation, line joins and casings, style expression evaluation, SDF or font labels, label collision, pan and zoom |
| **Effort (estimate)** | **1–2 weeks** after the §4a conditions, excluding region delivery on desktop | **6–10 weeks** to approach parity, then permanent upkeep |
| **Visual parity** | Same engine as mobile | A second look to keep in step, and labels are the likely gap |
| **Main risk** | Windows, and a bridge that reads Skiko internals by reflection | Scope, and performance on large full-screen maps |
| **Binary size** | **+20.4 MB per app** trimmed, +30.8 MB untrimmed (macOS arm64, measured) | Close to zero |
| **Store and signing** | New native code through notarization, Mac App Store sandbox and MSIX | No new native code |
| **Egress (HR #1)** | Zero with our style (measured), but the engine holds a working HTTP stack | Nothing can fetch, by construction |

What `:vector-tile` gives option B is real but is the easy third: about 2,300 lines covering tile
access, MVT decoding and rail matching. `:basemap-core`'s `BasemapStyle.kt` *emits* MapLibre style
JSON. Nothing in the repository evaluates it, tessellates geometry or places labels.

## 4. The spike and its pass bar

Throwaway branch, Fit's workout hero only, on an Apple Silicon Mac and a Windows x64 machine.
It passes only if all of these hold:

1. Renders a local region through `pmtiles://file://`, with labels from the local glyphs.
2. **Makes no network request**, shown by a packet capture or an outbound-blocking firewall rule,
   not inferred from the style. The existing no-egress guard only inspects style URLs.
3. Runs in a **packaged, signed** build: notarized on macOS, and installable as MSIX on Windows.
   ⚠ A dev `:run` proves nothing here, because signing is where embedded native libraries fail.
4. Survives Mac App Store sandboxing, or we record that the direct build alone gets it.
5. Composes correctly with Compose windows: clipping, rounded corners, overlays, scrolling inside a
   detail page and window resize.
6. Opens and closes a hero 50 times without a native crash or steady memory growth.
7. Adds an acceptable size per app. ⚠ **The maintainer sets this limit**, since it multiplies by
   every map-bearing desktop app.

## 4a. Spike result (2026-11-22)

A standalone harness using the real `:basemap-core` style and the bundled Firenze archive, with no
Control, relay or user data. Apple Silicon, JDK 25, Compose 1.12.1, MapLibre Compose 0.20.0.

| # | Criterion | Result | Evidence |
|---|---|---|---|
| 1 | Local PMTiles and glyph labels | ✅ Streets, water, parks and labels | Observed |
| 2 | No network | ✅ Renders under `sandbox-exec (deny network*)`. An injected detector saw 0 connect, DNS, send or URL events, and did catch a deliberate test URL | Observed. No packet capture |
| 3 | Packaged and signed | ⚠ **Fails as shipped**, passes with natives pre-extracted and signed | Hardened runtime observed. **Notarization untested** |
| 4 | Mac App Store sandbox | ✅ Renders with no network entitlement | Runtime observed. **Store acceptance not tested** |
| 5 | Compose interop | ✅ Clip, overlays, scrolling, resize | Observed. Trackpad, multi-monitor and dark theme not tested |
| 6 | 50 open/close | ✅ 0 crashes. 260 opens on a fixed heap stayed flat | Observed |
| 7 | Size per app | +30.8 MB, or **+20.4 MB** without unused LWJGL bindings | Observed. Trimmed build was only render-tested |
| — | Windows | Real DLLs exist for x64 and arm64, roughly 30–33 MB per app | ⚠ **Untested** |

**Conditions before shipping:**

1. Run the harness on Windows x64, including an MSIX install.
2. Notarize a Developer ID build.
3. Teach `embedMasNativeLibraries` to pre-extract and sign `libmaplibre-native-c.dylib` and
   `liblwjgl.dylib`. As shipped, library validation rejects the dylib the library extracts to temp.
   Set `org.maplibre.nativeffi.library.path`, `org.lwjgl.librarypath` and
   `org.lwjgl.util.NoHashChecks=true`, since re-signing changes the hash LWJGL checks. (⚠ Since 0.22 the
   engine's property is Tenshu's `tenshu.maplibre.library`, §10.)
4. Add LWJGL to the licence notices.
5. ⚠⚠ **Never rely on a default style.** `rememberMapState` defaults to `BaseStyle.Demo`, and the engine
   embeds third-party tile hosts. Every call site passes our style and an explicit `cacheFile`, and
   the no-egress guard stays on every style. Offline is a property of our style, not of the engine.
6. ⚠⚠ **Initialise MapLibre only when a map is first shown, and dispose it on leaving.** See §4b.
7. ⚠ Re-test on every Compose bump. The desktop bridge reads Skiko internals by reflection.
8. ⚠⚠ **Prove a real Mac App Store build (D3).** Build with the distribution identity and provisioning
   profile, with no temporary file exception, and pass App Store Connect validation and TestFlight
   review. The spike's sandbox run proves the runtime only. The specific risk is static review of
   the library's reflection into Skiko and its Objective-C calls through FFM.

## 4b. Memory in Fit's real screens (2026-11-22)

Fit's real workout detail and route-map composables over `MockFitRepository`, packaged and signed,
with Fit's own JVM flags (no max heap). `phys_footprint` after a forced GC, three alternating runs,
machine load at most 6.7.

| State | Median MiB | Range | vs no map |
|---|---:|---:|---:|
| No MapLibre | 304 | 297–310 | |
| On the classpath, no map shown | 306 | 303–316 | +2 |
| Inline hero | 387 | 381–393 | **+83** |
| Full-screen | 434 | 425–442 | **+130** |
| After a scripted pan and zoom | 522 | 501–534 | **+218** |
| Left the map, +60 s | 452 | 406–459 | +148 |
| After 50 hero open/close cycles | 433 | 421–456 | +129 |

Two repeat series put the hero at +113 and +117 and full-screen at +158 and +160. The no-map baseline
drifted by about 30 MiB between batches, so compare only within a series.

- ⚠ **The spike's "+450 MB" is withdrawn.** It compared a plateau with a sample taken during startup
  and used `-XX:+AlwaysPreTouch`, which counts the whole heap as dirty.
- **Where it goes (hero, fixed heap, +95 MiB):** malloc +34, untagged VM +24, IOSurface and
  IOAccelerator +14, GPU/driver +12, other +11. The live JVM heap grew about 2 MiB. Separating
  MapLibre from Compose's Metal use is assessed, not measured.
- ⚠ **Leaving the map does not return to baseline.** Disposing gives back 70–110 MiB from the peak, and
  about 80–150 MiB was still held 60 s later. What it consists of is unknown.
- **What helps:** lazy initialisation avoids almost the whole cost until a map opens.
- **What did not measurably help:** `maximumCacheSizeBytes` = 1 MiB with `clearAmbientCache()`,
  `MapRuntime.close()`, and `maximumFps` = 30. ⚠ These runs were on a busy machine (load up to 35), and
  anything under about 30 MiB is noise. Trimming LWJGL saves about 10 MB of disk and no memory.
- `reduceMemoryUse()` exists in `maplibre-native-ffi`, but `maplibre-compose` 0.20.0 exposes no public
  route to it, so it was not tested.

⚠ **Unlike a real signed-in Fit:** no `App()` shell, Koin graph, Control client, sync or real data, so
real absolute numbers will be higher. The archive is a 1.3 MB extract (z12–14), and real regions are
larger. Light palette, one 2x display. Long sessions and Windows are unmeasured.

## 5. After the conditions hold

1. Add the desktop `actual`s behind the existing `OfflineBasemap` and `RouteBasemap` API. Callers do
   not change.
2. Keep "Map not available" for a place with no installed region. The chip credit becomes the OSM
   credit through `OsmDataContent`, which the ODbL requires.
3. Wire region delivery to desktop. ⚠ This is separate work: today the desktop actuals ignore
   `regionBundlePath` and `streamSource`, and a renderer with no regions has nothing to draw.
4. Amend A35(f) and T-MR-05 in the same PR, since desktop would gain a default renderer.
5. Reconsider the Apple Maps copy, which currently says the alternative is no map.

## 6. Decisions for the maintainer

- **D1.** ✅ Spike approved and run, 2026-11-22.
- **D2.** ✅ **Accepted by the maintainer, 2026-11-22:** about +20 MB of disk per app and about
  +85–220 MiB of memory while maps are used. ⚠⚠ The acceptance is conditional on **lazy
  initialisation**: MapLibre must not load until a map is first shown. About 80–150 MiB stays after
  leaving a map.
- **D3.** ✅ **Decided by the maintainer, 2026-11-22: the first release includes the Mac App Store
  build**, alongside the direct build. Condition 8 in §4a is therefore a release gate. If review
  rejects the library, that outcome returns to the maintainer rather than shipping the map on the
  direct build by default.

## 7. As built on macOS (2026-11-22)

- **`:ui-map-maplibre`** holds the MapLibre code. ⚠⚠ It is separate because `maplibre-compose-jvm` is
  Java 25 bytecode and `:ui-map` targets 17. `:ui-map` discovers it through `ServiceLoader`, so no
  engine class loads until a map is composed. That is the D2 condition.
- **The macOS, Linux and Windows shells depend on it** (Linux: §8; Windows since 2026-12-24: §11).
- **Tile order:** streamed region, downloaded region, bundled demo, then no map. ⚠⚠ The catalog and the
  installed-region lookup both fall back to their *first* region when none covers a point, so an
  archive whose bounds miss the target is refused rather than drawn empty under an OSM credit.
- **Scenes:** `DesktopBasemapScene.Route`, `.Point`, and `.Photos` (2026-12-15, `photos-places-map.md`
  §6.2): a heat-map style plus one Compose marker overlay. ⚠⚠ `.Photos` is MapLibre only and opens
  on installed data with no stream source; a stream attaches only after a user gesture, by a style swap
  on the mounted map so the engine keeps the user's camera (`photos-places-map.md` §6.3). Its current
  photo lives in snapshot state outside the scene's equality, so moving the marker never rebuilds the
  style or the camera.
- **Streaming is on demand.** A `MapResourceProvider` answers the engine's byte-range requests through
  Control's `streamRegionRange`, so panning reaches any tile in the region. ⚠⚠ Android's sparse
  prefetched file is a different mechanism and leaves holes outside its first camera. The engine's
  ambient cache lives in each app's own `Library/Caches`, never the shared App Group data root:
  fetched tiles are a coarse record of where the user looked (A35).
- **A window that is not Metal shows "Map not available".** The engine reports no style failure there,
  so without this check the user would get a blank map under an OSM credit.
- **Logging goes through `Diagnostics`** (`core-logging-facade.md` §0.1), never `Log` or a logger of
  its own. Only meaningful events are recorded, with no region id. Fit, Maps and the desktop map apps
  now install a sink; on a Mac it sits in the app's own `Library/Logs`, never the App Group.
- **Trackpad pinch comes from the JDK.** ⚠⚠ Compose Desktop reports no pinch event, so MapLibre's scale
  handling never fires. `MacPinchGesture` listens through `com.apple.eawt.event`, which needs an
  `--add-exports` on each map app, and zooms around the cursor.
- **On an interactive map, a two-finger trackpad scroll pans and a mouse wheel zooms.** ⚠⚠ AWT's
  `MouseWheelEvent` drops the phase and precision, so `MacScrollMonitor` reads them from an `NSEvent`
  local monitor over FFM: no new dylib, no entitlement, no MapKit. Precise deltas **with** a scroll or
  momentum phase pan 1:1 in the user's system direction. A notched wheel, or a smooth mouse with no
  phase, keeps the library's zoom, and so does every scroll if the monitor cannot install.
  - ⚠⚠ **A Magic Mouse reports phases like a trackpad and cannot be told apart**, so it pans.
    Holding Command or Option when a gesture starts keeps zoom on any device.
  - ⚠⚠ **AppKit cannot see Compose's hit-testing.** A gesture becomes the map's only when Compose
    delivers its first event there, so a scrollable popup over the map keeps its own scrolling.
  - ⚠⚠ **Never read `MapState.cameraPosition` per delta.** Engine viewport reports trail our writes
    and overwrite it, which lost 19 of 200 dp in a burst. `PanCameraBase` builds on the last write.
- **Signing:** `embedMasNativeLibraries` pre-extracts both dylibs, strips them from the jars and points
  the launcher at the bundle copies. It still refuses any other native entry.
- ⚠⚠ **First-run race, found by the signed harness:** two maps on one screen extracted the bundled
  assets together and one fell back to no map. Extraction now uses per-writer temp files and an atomic
  move, because every map app shares that directory. ⚠ Windows refuses that replace while any handle
  is open on the target (another writer's content check is enough), so a refused replace counts as done
  when the file already holds the right bytes (`BundledBasemapAssetsTest.concurrentFirstRunsAllSucceed`).
- **Windows paths, written before the Windows map shipped (2026-12-19; shipped in §11).** ⚠ The per-app id
  (`DesktopMapRendererControl.appIdOf`) splits the launcher path on `\` as well as `/` and drops `.exe`:
  before, a packaged app was named after its whole install path and a dev run never reached
  `tenshu.appId` (`DesktopAppIdTest`). The id is now the launcher's name (`TenshuFit`), or
  `fit-dev` in a dev run. So a Windows app's diagnostics log is `~\.tenshu\logs\<id>\diagnostics.log`,
  and its tile cache `%LOCALAPPDATA%\Tenshu\app.tenshu.<id>\basemap`, which MSIX redirects into the
  package, never `~\Library\Caches` (`BasemapCacheDirTest`).

**Verified:** a Developer ID-mode bundle, signed with an Apple Development identity under the hardened
runtime with library validation on, launched with all network denied from a data directory containing
spaces. It drew a streamed route, a place, and the honest no-map state outside coverage. Tests cover
extraction races, stream caching and coverage refusal.

**Trackpad routing verified** with synthetic `CGEvent`s posted in-process, in a hardened-runtime bundle
with and without App Sandbox. **Not verified with real hardware:** a physical trackpad, wheel mouse,
smooth high-resolution mouse, Magic Mouse or pinch.

**Not verified:** a real signed-in Fit, Timeline or Maps; a real downloaded region; the non-Metal
fallback at runtime (forcing `skiko.renderApi` did not change the packaged app's backend); pan beyond the
tiles fetched for the initial camera on a streamed full-screen map; notarization; App Store validation
and review; Windows.

## 8. As built on Linux (2026-12-15)

`photos-places-map.md` §6.1 has the run. In short:

- **Runtime by build host:** `maplibre-compose-runtime-linux-{arm64,x64}` on Linux (named
  `-runtime-opengl-linux-*` before 0.22), `-runtime-macos-arm64` on a Mac; the backend is set per map (§10). `MapLibreDesktopHost` decides: Apple Silicon macOS into a Metal window, Linux into an OpenGL
  window, nothing else. ⚠ Linux keeps every LWJGL binding, Vulkan included. The tile cache is the XDG
  cache there, never `~/Library`.
- **Fit, Maps, Timeline and Photos depend on it on Linux** (2026-12-15). Packaging moves its three natives into
  the image (`linux_stage_natives.py`): `native/lwjgl/liblwjgl.so` and `liblwjgl_opengl.so` through
  `-Dorg.lwjgl.librarypath`, and the engine through `-Dtenshu.maplibre.library` (before 0.22,
  `-Dorg.maplibre.nativeffi.library.path`), which names the **file**, not a directory, and which
  `StagedMapLibreNative` hands to the engine before the first map (§10). The engine never unpacks once that has run; ⚠⚠ LWJGL unpacks a classpath copy whatever its property says, so it is safe only because staging empties the jar.
- ⚠⚠ **The GL stack is opened by name at run time, so `ldd` cannot see it.** The engine and LWJGL link
  only the C runtime (libc, libm, libpthread, libdl). LWJGL's EGL opens `libEGL.so.1`, its GL `libGLX.so.0`, and the engine `libOpenGL.so.0` or
  `libGL.so.1`. The four map packages therefore declare `libegl1, libglx0, libopengl0 | libgl1` by
  hand (`linux-package.sh`). The driver behind them is the machine's.
- ⚠⚠ **Skiko refuses `llvmpipe` and `virgl`** for OpenGL on Linux, so a machine with only Mesa's
  software OpenGL (any GPU-less VM) gets a software window and "Map not available", by design.
- **Verified:** an interactive route drew, panned and zoomed in the Lima VM (arm64, X11), through a
  VM-only shim over Skiko's list. On x86-64 a packaged build loads all three natives from `/opt` with
  nothing unpacked, and Fit, Maps and Timeline start from it; on arm64 all four are built and staged (`desktop-linux-port.md` §14.4).
  **Not verified:** a map drawn on x86-64 or by a packaged build, real GPU hardware and Wayland.

## 10. maplibre-compose 0.22 (2026-12-21)

The whole repo moved to `maplibre-compose` **0.22.0**, with Kotlin **2.5.0**, Compose Multiplatform **1.13.0**
(`compose-bom` **2026.11.01**) and SKIE **0.10.17**: 0.22 requires Compose 1.13 and Kotlin 2.5, and it is the
release whose Windows Vulkan path survived the resizes that crashed 0.20 (the `spike/maplibre-022` run, never
merged). The bump itself is in `cmp-version-upgrade.md` §15. The Windows map stayed off in that change; §11 turns
it on.

What 0.22 changed under this renderer, and what was decided:

- **Runtimes, renamed.** One per OS and CPU, carrying every graphics API: `-runtime-macos-arm64` and
  `-runtime-linux-{x64,arm64}`. Android's runtime is inside `maplibre-compose`.
- ⚠⚠ **The backend is a per-map `RenderOptions.renderBackend`, defaulting to Vulkan on Linux and Windows, with
  no fallback once chosen.** 0.22 can bridge a Vulkan map into a Linux OpenGL window, but Linux stays on
  OpenGL, the path PM-0 ran: only LWJGL's OpenGL natives are staged and the packages declare no Vulkan loader.
  So the desktop map passes `MapLibreDesktopHost.renderBackend()`: Metal on macOS, OpenGL on Linux.
  Android pins OpenGL ES for the same reason (`ui-map-agent.md` *Render backend*).
- ⚠⚠ **The engine's loader no longer reads `org.maplibre.nativeffi.library.path`** (`maplibre-native-ffi`
  0.202612.5, read from `NativeLibrary`'s bytecode). It loads, in order: a library already loaded; the copy in
  a runtime jar on the classpath, used in place when the classpath entry is a directory and otherwise extracted
  once into a content-keyed user cache (`$XDG_CACHE_HOME` or `~/.cache`, then `maplibre-native-ffi/natives/…`,
  on Linux; `~/Library/Caches/…` on macOS; `%LOCALAPPDATA%\maplibre-native-ffi\natives\…` on Windows; else a
  temp directory); then `System.loadLibrary` over `java.library.path`. No property moves the cache. So the
  packaged apps keep moving the library out of the jar (Linux `linux_stage_natives.py`, macOS
  `embedMasNativeLibraries`), and name the staged file in Tenshu's own `-Dtenshu.maplibre.library`, which
  `StagedMapLibreNative` hands to the public `loadNativeLibrary(Path)` before the first map. A named file that
  is missing fails the map ("Map not available") rather than loading a copy from anywhere else. Chosen over
  `java.library.path` because the launcher owns that property, and over the cache because a user-writable
  cache is what §4a condition 3 and `desktop-linux-port.md` §4.1 exist to keep out.
- **macOS LWJGL excludes kept.** `maplibre-compose-jvm` 0.22 depends on `lwjgl-{egl,opengl,vulkan}` (no
  `opengles` any more); the Metal path (`MetalPresentationHost` → `MetalMapHost`) imports none of them, so the
  excludes stand. The runtime brings only `lwjgl`'s own natives, as before. Read from the sources, not run.
- **API port (mechanical):** `ExperimentalMaplibreComposeApi` moved to the root package; the AWT presentation
  host became `map.ProvideDesktopMapPresentationHost` / `rememberDesktopAwtMapPresentationHost`;
  `StyleLoadState` moved to `style`, `MapResource*` to `network`; `setCameraPosition(p)` became
  `moveCamera(p.toCameraUpdate())`; camera gestures moved from `MapInteractions` to `GestureOptions` (⚠ an
  unported `MapInteractions.None` still compiles and no longer stops a pan); `MapUiOptions.None` is gone.
- **The natives jars carry the engine alone.** `maplibre-native-ffi-runtime-jvm` 0.202612.5's
  `natives-{linux-x64,linux-arm64,macos-arm64}` jars hold only `libmaplibre-native-c` (plus licences and an SBOM),
  so the staging lists are unchanged. ⚠ The explicit-path loader also loads companions it finds beside the file
  (`libvulkan.so.1`, `libEGL.so.1`, `libGLESv2.so.2`; the Windows jar ships `dxcompiler.dll`, `vcruntime140.dll`):
  a future version that ships them must have them staged next to the engine, and both stagers fail loudly on them.
- **New dependency:** `dev.sargunv.regional-preferences` 0.1.0 (ISC), in the licence notices.
- ⚠⚠ **Android `compileSdk` 37.2**: 0.22 and Compose 1.13 need it; raised repo-wide in the same change
  (`cmp-version-upgrade.md` §15.1).

**Verified on Windows:** every desktop shell and every Android app compiles; `:ui-map-maplibre`'s tests pass,
including `StagedMapLibreNativeTest` and the backend choice in `MapLibreDesktopHostTest`. **Not verified:** a
macOS or Linux map render, Linux packaging (`linux-package.sh`) and the signed macOS bundle with the new
property, the iOS `actual`s, and an Android map on a device or on the smoke gate's emulator.

## 11. As built on Windows (2026-12-24)

Windows 11 x64, AMD Radeon RX 9070 XT beside an AMD iGPU, one 4K screen, `maplibre-compose` 0.22.0, Compose 1.13.0,
JDK 25. The two spikes before this (2026-12-19, on the never-merged `spike/maplibre-022` branch, whose doc carries
them as §9 and §9a) found: at 0.20 the OpenGL runtime drew a blank map and Vulkan crashed the JVM on the first
resize; at 0.22 Vulkan renders and resizes, and OpenGL renders only through a system-memory copy.

- **Wiring.** `:ui-map-maplibre` takes `maplibre-compose-runtime-windows-x64` on a Windows x64 build host, and
  Fit, Maps, Timeline and Photos depend on the module on Windows, as on macOS and Linux. A Windows arm64 build host
  gets no runtime and `MapLibreDesktopHost` answers no there. Windows keeps every LWJGL binding: the bridge opens
  its Vulkan device through `lwjgl-vulkan`.
- ⚠⚠ **The window is Direct3D 12, the engine is Vulkan.** The library bridges a Windows Compose window from
  Direct3D 12 only (Skiko's default there): the engine renders into a texture shared with the window's D3D12 device.
  `MapLibreDesktopHost` presents only into a `DIRECT3D` window, so a window forced to OpenGL or ANGLE, or one Skiko
  fell back to software on, gets "Map not available". `renderBackend()` names **Vulkan**, the library's own
  default there, so it cannot drift: the OpenGL producer still trips the WGL pixel-format bug (`wglCreateContext
  failed`), cannot share the texture, and copies every frame through system memory (the 0.22 spike measured
  +375 MiB working set fresh and up to +838, against +114 to +163 for Vulkan, and a lower frame rate).
- ⚠⚠ **No Vulkan device: "Map not available", never OpenGL.** Without a driver the engine fails inside its render
  thread (`Failed to create a Vulkan instance: Unable to find a Vulkan driver`), reports no style failure and leaves
  an empty map under an OSM credit (seen, with the loader's driver list emptied by `VK_LOADER_DRIVERS_SELECT`).
  So `canPresentIn` also asks `WindowsVulkanProbe`: `vulkan-1.dll` loads, an instance is created, at least one
  physical device is listed. It runs once, when a map is first composed (D2), over FFM, with no new native.
  ⚠ The probe is weaker than the engine's needs: a Vulkan 1.0 device that cannot share a texture with the window's
  D3D12 device (an old driver, a translation layer in a VM) passes it and would still draw an empty map; checking
  the device's API version and `VK_KHR_external_memory_win32` is the next step if that is ever seen. It runs on the
  thread composing the first map (instance creation loads every driver and implicit layer; unmeasured), and its
  answer is kept for the process, so an app started in a Remote Desktop session keeps no map until it restarts.
  Rejected: falling back to OpenGL. A PC with no Vulkan is usually a VM, a Remote Desktop session or a pre-2016
  GPU, where the OpenGL the engine needs is missing too, and where it is not, the readback path costs several
  hundred MiB, which D2 never accepted.
- **Natives in the MSIX.** `packageMsix` (`stageWindowsMapNatives` in `gradle/desktop-msix.gradle.kts`) moves them
  out of their jars into the layout, rewrites the jars without them, and names them in the launcher's `.cfg`:

  | File | Size | From | Found through |
  |---|---:|---|---|
  | `app\native\maplibre\maplibre-native-c.dll` | 19.6 MB, unsigned | `maplibre-native-ffi-runtime-jvm` `natives-windows-x64` | `-Dtenshu.maplibre.library=$APPDIR/native/maplibre/maplibre-native-c.dll` (`StagedMapLibreNative`) |
  | `app\native\maplibre\dxcompiler.dll` | 22.3 MB, Microsoft-signed | same jar | beside the engine |
  | `app\native\maplibre\vcruntime140.dll` | 0.1 MB, Microsoft-signed | same jar | beside the engine |
  | `app\native\lwjgl\lwjgl.dll` | 0.5 MB, unsigned | `lwjgl` `natives-windows` | `-Dorg.lwjgl.librarypath=$APPDIR/native/lwjgl` |
  | `app\native\lwjgl\lwjgl_opengl.dll` | 0.4 MB, unsigned | `lwjgl-opengl` `natives-windows` | same |

  - ⚠⚠ **The engine's companions must sit beside it, not on `PATH`.** The explicit loader (`loadNativeLibrary(Path)`)
    first `System.load`s `vcruntime140.dll` (and `vulkan-1.dll`, `libEGL.dll`, `libGLESv2.dll` if present) from the
    engine's own folder, then the engine. `dxcompiler.dll` is one the engine loads itself; on the Vulkan path it was
    never loaded in any run here, but it is the library's declared companion and stays, until the engine's source
    says when it is needed (it is 22 MB of the delta).
  - ⚠⚠ A native in those jars that the step does not know fails the build, so a new companion is audited rather
    than unpacked at run time. LWJGL unpacks a classpath copy whatever its property says, which is why its DLLs
    leave the jars rather than only being named.
  - **Seen:** the packaged layout's own jars and natives, run with `-Dtenshu.maplibre.library` and
    `-Dorg.lwjgl.librarypath` as its `.cfg` sets them, drew the photo scene and three route/point maps; every map
    module (`maplibre-native-c.dll`, `vcruntime140.dll`, `lwjgl.dll`) loaded from `app\native\`, `vulkan-1.dll` from
    System32, and neither `%LOCALAPPDATA%\maplibre-native-ffi` nor `%TEMP%\lwjgl_<user>` was created. ⚠ The
    launcher itself could not be run (no package identity and no Control); the MSIX install is the maintainer's.
  - **Size, Photos:** the MSIX grows from 136.7 to 173.0 MB (+36.3 MB download) and the installed folder by
    60.8 MB: 43.0 MB of natives and 18 MB of jars (`lwjgl-vulkan` alone is 8.8 MB). Control, Drive and Calendar are
    unchanged; Fit, Maps and Timeline have no MSIX yet.
- **Signing.** The engine and LWJGL DLLs are unsigned; `dxcompiler.dll` and `vcruntime140.dll` carry Microsoft's
  signature. An MSIX signature covers every file through the block map, so the package is intact either way, and
  the Store re-signs the package, not the files in it. The App Certification Kit's "Digitally signed file test" is an
  *optional* desktop-bridge test that warns on an unsigned PE and does not decide onboarding (Microsoft Learn,
  *Windows Desktop Bridge app tests*, checked 2026-12-24); the packages already carry unsigned PEs (the jpackage
  launcher, Skiko). ⚠ The direct-download package (`-Ptenshu.msix.direct`) is signed the same way, by package; to
  clear that warning, or to be safe under Smart App Control, its release would Authenticode-sign the unsigned DLLs
  with the release certificate before `makeappx` — not done, and not verified that Smart App Control needs it for a
  packaged app.
- **Measured** (working set / private bytes, a window of 1800×1200 px at scale 1.5; one run each, so they show no
  slow leak): the photo scene on the staged package natives, fresh 431 / 583 MiB; after 240 resizes 30 ms apart 483 /
  1,148; after three cycles of filling the 4K screen, restoring and minimising 478 / 1,246; after 90 s of posted
  drags and wheel zooms 470 / 1,197. Three maps on one screen (hero, point, full route) 510 / 755 fresh, 570 / 1,288
  after 150 resizes and a minimise. No crash, no `hs_err` file and no Application Error or WER event after the runs;
  every close was clean. The no-map baseline was not re-measured (0.22 spike: 252 / 837 MiB).
- **Not verified:** Intel and NVIDIA drivers (the D3D12/Vulkan texture sharing and the resize path are
  driver-specific; only AMD has run), Windows on arm64, a real VM without a GPU (the probe was checked by hiding the
  drivers), a second monitor, a resize dragged by hand, the installed MSIX, and Fit, Maps and Timeline with real
  data: their dev runs need Control, so their scenes were drawn by a throwaway harness over the bundled Florence
  archive.
