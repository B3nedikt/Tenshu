# Desktop basemap: a real default map for Mac and Windows

**Status:** Spike and Fit memory measurement run 2026-11-22: **passes with conditions on the macOS
direct build; Windows is untested** (§4a, §4b). ⭐ **The macOS renderer is built (§7).** D1–D3 in §6 are decided. Notarization, App Store validation and
Windows are still owed.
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
   `org.lwjgl.util.NoHashChecks=true`, since re-signing changes the hash LWJGL checks.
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
- **Only the macOS shells depend on it**, so Windows packages are unchanged and keep "Map not available".
- **Tile order:** streamed region, downloaded region, bundled demo, then no map. ⚠⚠ The catalog and the
  installed-region lookup both fall back to their *first* region when none covers a point, so an
  archive whose bounds miss the target is refused rather than drawn empty under an OSM credit.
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
  move, because every map app shares that directory.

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
