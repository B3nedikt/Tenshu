# Tenshu Maps — the source of every claim in the store description

Design §4.4: a claim with no source is not published. `scripts/store-listing.py check` fails when a
sentence under the description's `HOW … PRIVATE` heading is not quoted here (`> ` line, verbatim) with
at least one `- source:` whose path exists. The app has no support page yet, so the wording follows
Drive's and Control's reviewed claims and this app's privacy-label draft (`store/maps/privacy-label.md`). ⚠ A
threat-model amendment that weakens one of these has to change the listing too (House Rule 2) — it
is a public promise.

## Privacy sentences (checked)

> Maps never uses your location.
- source: ios/ios-basemap/Sources/TenshuMapView.swift — `showsUserLocation = false`; no location request in ios/maps-ios/Sources
- source: store/maps/privacy-label.md — Location: not collected; the purpose string exists only because MapLibre links CoreLocation
- source: apps/maps/maps-android/src/main/AndroidManifest.xml — Android: INTERNET, ACCESS_FINE_LOCATION and ACCESS_COARSE_LOCATION all `tools:node="remove"`

> The map is drawn on your device from the regions you download.
- source: ios/ios-basemap/Sources/BasemapStyle.swift — the tile source is a downloaded region (else the bundled demo file); no streamed source on iOS (ios/maps-ios/Sources/MapsMapHero.swift, B-4)

> Tenshu's map server sees which regions you download, not which places you look at.
- source: store/maps/privacy-label.md — item 4 (regions come from tiles.service.tenshu.app); ⚖️ counsel to confirm the tile host's log retention
- source: docs/proposals/ios-apple-maps-option.md — "our CDN saw one download, once" versus per-view tile requests

> Your places are encrypted on your device before they are uploaded.
- source: docs/sync/threat-model.md — invariant I1 and asset A5 (user data): places (`:place-service`) are realm Syncables, sealed before they reach the relay
- source: AGENTS.md — House Rule 1

> Tenshu's servers store only encrypted data, and they don't have the keys to read it.
- source: AGENTS.md — House Rule 1: the relay sees ciphertext only
- source: docs/sync/threat-model.md — invariant I1; the keys (A1–A4) never reach the relay in the clear

> The server can still see some facts it needs to sync: how much you store, how many devices you have, and when they sync.
- source: docs/sync/threat-model.md — asset A6 (metadata) and T-T-07 (metadata analysis)

> If you turn on Use Apple Maps, Apple serves the map, and sees which place you open and when.
- source: docs/proposals/ios-apple-maps-option.md — D9/D10: off by default, per app; MapKit tile requests tell Apple which place, trip or workout is open, and when
- source: ios/maps-ios/Sources/RegionPickerView.swift — the in-app disclosure under the switch; the default MapLibre renderer is ios/ios-basemap/Sources/MapRendererControl.swift

## Feature claims (reviewed by hand, not by the checker)

Checked against the iOS code on 2026-12-21 (`ios/maps-ios/Sources` and the shared modules), after
the guideline 5.6 changes (`docs/how-to/ios-5-6-audit.md`, Maps). Paths are under the repo root; a
bare file name is in `ios/maps-ios/Sources/`. ⚠ Every line under the description's first two headings
is reachable on one iPhone with only Maps installed; what needs Timeline or Control has its own heading.

| Claim | Evidence |
|---|---|
| Works on its own; no account, no other app; sync needs Tenshu Control | `MapsIosApp.swift` (`ControlSetUpGate(setUpHere:)`); `ios/ios-onboarding/Sources/ConnectToControlView.swift`, `SetUpHere.swift` (recovery phrase); `docs/proposals/ios-standalone-first-launch.md` §4.5, §9.6, §9.7 |
| Add a place: move the map under the pin, name it | `AddPlaceView.swift` (the pin map, *Name*, *Save*); `ios/tenshu-sdk-ios-maps/.../MapsSurface.kt` (`addPlace`); `apps/maps/maps-shared-data/.../PlaceProjectionRepository.kt` (`recordPlace`, user label); `MapsPlacePipelineIntegrationTest` |
| List of places; open one on the map; rename it | `PlacesView.swift`, `MapsPlaceDetailView.swift` (hero, pencil → *Rename this place*); `PlaceProjectionRepository.renamePlace` |
| Download a region, delete it | `RegionPickerView.swift` (Get / delete), `MapsPlaceDetailView.swift` (Keep … offline) |
| The map comes from a built-in area (Florence) and downloaded regions; it is not loaded as you move; places can be added only there | `ios/ios-basemap/Sources/BasemapStyle.swift` (region, then the bundled extract, then no tiles); no streaming on iOS: `MapsMapHero.swift` B-4, parity doc P6; `AddPlaceView.swift` (*Save* is off while the pin is outside the held map) |
| Apple Maps to show a place, off until turned on | `ios/ios-basemap/Sources/MapRendererSection.swift` on the Offline maps screen; `docs/proposals/ios-apple-maps-option.md`. ⚠ *Add a place* always uses the on-device map (`AddPlaceView.swift`), so the claim says "to show a place" |
| Timeline on the same iPhone fills the same list without sync | one realm and one shared replica per device (`docs/proposals/ios-standalone-first-launch.md` §2, §4.1); `PlaceProjectionRepository.kt` reads the shared `:place-service`. ⚠ Under its own heading, and only while Timeline is itself on the App Store |
| iOS 16, iPhone and iPad | `ios/maps-ios/project.yml` (`deploymentTarget` 16.0; XcodeGen's default device family 1,2) |

**Left out on purpose — the iOS app does not do it today:** search (no search UI on iOS, and none on
Android either); saving or bookmarking places, saved lists, suggestions and contributions (the
**Saved**, **For you** and **Contribute** tabs are not in the iOS shell: `:place-service` has no
bookmark field, nothing produces a suggestion, and there is no contribution queue); **Report a
problem**, **Edit** of anything but the name, **Directions** and **Share**; moving a place's pin;
**deleting a place** (`:place-service` has no delete operation); visit history (nothing reads
Timeline's visits into Maps); showing the user's location; routing; opening Maps from another app
(the `tenshu-maps` scheme is registered but unhandled); streaming tiles outside a downloaded region
(Android only); "browse the map anywhere". ⚠ On Android and desktop a place still cannot be added
in Maps: the Play listing must not take the *Add a place* line.

## Google Play only (store/maps/play/) — Android streams the map where no region is downloaded

> The map is drawn on your phone.
- source: ui/ui-map/src/androidMain/kotlin/app/tenshu/ui/map/StreamedPartial.android.kt — MapLibre renders vector tiles on the device

> Where you have not downloaded a region, Tenshu Control fetches the map around the place you open from Tenshu's map server, so that server can see which area you look at.
- source: ui/ui-map/src/androidMain/kotlin/app/tenshu/ui/map/StreamedPartial.android.kt — tiles streamed through Control for a place outside a downloaded region
- source: store/maps/claims.md — the feature table's "streaming tiles outside a downloaded region (Android only)"

> Download a region, and its map comes from your phone.
- source: ui/ui-map/src/androidMain/kotlin/app/tenshu/ui/map/StreamedPartial.android.kt — a downloaded region is read locally first

## Deutsch (de-DE)

The German listings' privacy sentences: Google Play's (`play/de-DE/`) and the App Store's (`de-DE/`),
one claim serving both where the sentence is the same. Each names the English claim it renders in
its `- translates:` line and cites that claim's sources. `check` holds the mechanics: every German
claim names an English claim that exists, the Play section renders the English Play listing's claims
one for one and in order (a dropped caveat fails), and a changed English claim flags its translation.
The App Store pair (`de-DE/` against `en-US/`) is held the same way: one for one and in order.
Whether the German says the same thing is review's job. Maps has no German support page yet; the
wording follows Drive's reviewed German claims.

> Maps nutzt nie deinen Standort.
- translates: "Maps never uses your location."
- source: ios/ios-basemap/Sources/TenshuMapView.swift — `showsUserLocation = false`; no location request in ios/maps-ios/Sources
- source: store/maps/privacy-label.md — Location: not collected; the purpose string exists only because MapLibre links CoreLocation
- source: apps/maps/maps-android/src/main/AndroidManifest.xml — Android: INTERNET, ACCESS_FINE_LOCATION and ACCESS_COARSE_LOCATION all `tools:node="remove"`

> Die Karte wird auf deinem Handy gezeichnet.
- translates: "The map is drawn on your phone."
- source: ui/ui-map/src/androidMain/kotlin/app/tenshu/ui/map/StreamedPartial.android.kt — MapLibre renders vector tiles on the device

> Wo du keine Region heruntergeladen hast, holt Tenshu Control die Karte um den Ort, den du öffnest, vom Kartenserver von Tenshu, deshalb kann dieser Server sehen, welches Gebiet du dir ansiehst.
- translates: "Where you have not downloaded a region, Tenshu Control fetches the map around the place you open from Tenshu's map server, so that server can see which area you look at."
- source: ui/ui-map/src/androidMain/kotlin/app/tenshu/ui/map/StreamedPartial.android.kt — tiles streamed through Control for a place outside a downloaded region
- source: store/maps/claims.md — the feature table's "streaming tiles outside a downloaded region (Android only)"

> Lade eine Region herunter, dann kommt ihre Karte von deinem Handy.
- translates: "Download a region, and its map comes from your phone."
- source: ui/ui-map/src/androidMain/kotlin/app/tenshu/ui/map/StreamedPartial.android.kt — a downloaded region is read locally first

> Deine Orte werden auf deinem Gerät verschlüsselt, bevor sie hochgeladen werden.
- translates: "Your places are encrypted on your device before they are uploaded."
- source: docs/sync/threat-model.md — invariant I1 and asset A5 (user data): places (`:place-service`) are realm Syncables, sealed before they reach the relay
- source: AGENTS.md — House Rule 1

> Die Server von Tenshu speichern nur verschlüsselte Daten und haben nicht die Schlüssel, um sie zu lesen.
- translates: "Tenshu's servers store only encrypted data, and they don't have the keys to read it."
- source: AGENTS.md — House Rule 1: the relay sees ciphertext only
- source: docs/sync/threat-model.md — invariant I1; the keys (A1–A4) never reach the relay in the clear

> Einige Fakten, die der Server zum Synchronisieren braucht, sieht er trotzdem: wie viel du speicherst, wie viele Geräte du hast und wann sie synchronisieren.
- translates: "The server can still see some facts it needs to sync: how much you store, how many devices you have, and when they sync."
- source: docs/sync/threat-model.md — asset A6 (metadata) and T-T-07 (metadata analysis)

### App Store only (de-DE/)

> Die Karte wird auf deinem Gerät aus den Regionen gezeichnet, die du herunterlädst.
- translates: "The map is drawn on your device from the regions you download."
- source: ios/ios-basemap/Sources/BasemapStyle.swift — the tile source is a downloaded region (else the bundled demo file); no streamed source on iOS (ios/maps-ios/Sources/MapsMapHero.swift, B-4)

> Der Kartenserver von Tenshu sieht, welche Regionen du herunterlädst, nicht welche Orte du dir ansiehst.
- translates: "Tenshu's map server sees which regions you download, not which places you look at."
- source: store/maps/privacy-label.md — item 4 (regions come from tiles.service.tenshu.app); ⚖️ counsel to confirm the tile host's log retention
- source: docs/proposals/ios-apple-maps-option.md — "our CDN saw one download, once" versus per-view tile requests

> Wenn du „Apple Maps verwenden“ einschaltest, liefert Apple die Karte und sieht, welchen Ort du öffnest und wann.
- translates: "If you turn on Use Apple Maps, Apple serves the map, and sees which place you open and when."
- source: docs/proposals/ios-apple-maps-option.md — D9/D10: off by default, per app; MapKit tile requests tell Apple which place, trip or workout is open, and when
- source: ios/maps-ios/Sources/RegionPickerView.swift — the in-app disclosure under the switch; the default MapLibre renderer is ios/ios-basemap/Sources/MapRendererControl.swift
