# Photos: the places map, and search by place

**Status:** v1.0 (2026-12-15). PM-0 is built: Linux (§6.1), and Windows x64 since 2026-12-24 (§6.1a). PS-1,
search by your places, is built (§3.1). PS-2, search by country, is built and wired (§3.2, §3.2.6). PM-1's photo
scene is built in `:ui-map` (§6.2) and was seen drawing on a Mac. PM-2's screen is built (§4.1). PM-3
is built (§6.3): the list follows the map, the scene is dropped into the screen, and a stream attaches
only after a user gesture. PM-4 is built (§6.4): the phone layout, and Android streaming only after a
gesture; seen on an emulator, the stream swap included, but not on a real phone. Nothing else is built.
Decisions PM-D1…PM-D9 were settled by the maintainer on 2026-12-16: all agreed as
built except PM-D2, which now allows an online lookup later behind its own consent. PS-3 is later,
Windows was deferred until it was run (§6.1a), and Android map streaming gets no cap for now. **PM-5, videos on the map, is
built (§6.5)**; ⚠ only videos uploaded since then carry a location.

**Scope:** two features that rest on the coordinate a photo carries where it has one:

1. **Search by place** (§3): typing "Munich", or later "Portugal", finds the photos taken there.
2. **The places map** (§4–§6): a map of where the library was taken, with the photo list beside it.
   As the list scrolls, a circle with the current photo moves to where that photo was taken.
   Desktop first.

**Related:** [`photos-app.md`](photos-app.md) §13 (place sections, and §13.2 on why Photos cannot
geocode), [`mia-query-layer.md`](mia-query-layer.md) §12 (Mia's "my pictures from Munich"),
[`desktop-basemap-renderer.md`](desktop-basemap-renderer.md) (the desktop MapLibre renderer),
[`maps-region-delivery.md`](maps-region-delivery.md) (tile streaming and its viewport leak, threat
model T-MR-03), [`desktop-linux-port.md`](desktop-linux-port.md) (the Linux map gap), [`photos-embedded-captions.md`](photos-embedded-captions.md) CAP-6 (the search
source this one copies).

---

## 1. What Google Photos does (seen on a phone, 2026-12-15)

Collections → Places → *View map*:

- A map takes the top of the screen, with a **heat map** of where the photos were taken. The photo
  list sits under it in a sheet, grouped by day, with a count.
- ⭐ **As the list scrolls, the map does not move.** A circle holding the top photo's thumbnail
  jumps to where that photo was taken, and the sheet's header shows its date. Scrolling through a
  day spent in two towns moves the circle between them.
- Zooming the map changed the list, which appears to show only the photos inside the visible area.
  Not confirmed: the count was not on screen after the zoom.

The appeal is the scroll: the library read as a trip, the map answering "where was this?" without a
tap.

## 2. What we already have (swept 2026-12-15)

- **A photo's coordinate, where it has one.** `Photo.latE7` / `lngE7`, projected in the feed row
  (`feedRowProjection`, `File.CaptureLatE7` / `CaptureLngE7`). ⚠ Nullable, and often null: Android
  strips GPS from uploads without `ACCESS_MEDIA_LOCATION` (`Photo.kt` KDoc). Takeout imports carry
  the sidecar's coordinate (`takeout-import-and-recall.md` TB-D4).
- **Places, and photos grouped by them.** `placesRead()` reads the `Place` rows (label, city,
  coordinate), and `groupPhotosByPlace` assigns each photo to its nearest named place within
  250 m in one pass (Collections' Places section).
  - ⚠⚠ **A Photos-only user has no places.** `Place` rows come from Timeline's capture
    (`photos-app.md` §13.2). Without Timeline the Places section is absent, and anything built only
    on places finds nothing.
- **A map.** `:ui-map` renders MapLibre on Android, and on the macOS desktop through
  `:ui-map-maplibre` (`desktop-basemap-renderer.md` §7). iOS draws MapLibre through
  `ios/ios-basemap`, and web has its own; both out of scope here. Desktop scenes are one route or
  one point (`DesktopBasemapScene.Route` / `.Point`), and since PM-1 the photo scene (`.Photos`,
  §6.2). Photos depends on `:ui-map` and the map-region client modules on desktop since PM-3 and on
  Android since PM-4 (§6.4).
  - **Linux: built by PM-0 (§6.1).** The renderer runs on Linux through MapLibre's OpenGL
    runtime, in a window Skiko draws with OpenGL. **Windows x64: built by PM-0 (§6.1a)**, through
    MapLibre's Vulkan backend into the window's Direct3D 12 texture.
  - ⚠ **Since 2026-12-19 the places map has its own Apple Maps election on iOS and macOS**
    (`photos-feature-onboarding.md` §21), pre-selected on the setup sheet; what follows is the heroes'.
    On macOS it replaces the MapLibre map whole (`ApplePlacesMap`, §21.7), and the screen then keeps
    the side-by-side layout, since a native view would draw over a sheet.
  - ⚠⚠ **Apple Maps is an election on iOS and macOS, confined to the three heroes and the
    full-screen route** (`ios-apple-maps-option.md` D6, threat model A35 / T-MR-05). The photo map
    is **MapLibre only**: it must not reach the heroes' `appleMapsDrawHere()` path or ask the
    renderer question in Photos, or it widens D6.
- **Tiles.** A region is installed, streamed on demand through Control, or absent. ⚠⚠ Streaming
  tells the tile host which areas are viewed: accepted as a named cost for every `:ui-map`
  consumer (T-MR-03). §5 is about not widening it.
  - ⚠ **No world overview ships.** The only bundled archive is the Firenze demo (z12–14); a
    low-zoom world bundle is an open question (`maps-region-delivery.md` Q2), and the low-zoom
    prefetch was retired.
  - ⚠ **One archive per map.** The desktop picks a stream over an installed region over the demo,
    once per scene (`resolveLiveTiles`), so a map cannot span several regions. ⚠ The photo map alone
    can swap its archive once, from installed data to a stream after a user gesture (PM-3, §6.3; on
    Android PM-4, §6.4). The heroes' Android stream is a prefetch of the first camera's ranges and
    leaves holes outside it; the photo map does not use it. ⚠ Since §6.7 (2026-12-26) the photo map may
    swap again when the user moves off a regional stream (the world replaces it), up to three streams per
    opening: still one archive at a time.
- **Mia's precedent.** "My pictures from Munich" resolves the name against `Place.label`, then asks
  `photosNear` per matched coordinate, 500 m (`mia-query-layer.md` §12). An unknown name is said as
  unknown, never as an empty result.

## 3. Search by place

### PM-D1 — Three steps, in this order (agreed 2026-12-15)

1. **Your places.** A search source, `PhotoHitSource.PLACE`, the shape of CAP-6's caption source:
   the query matched against each place's label and city (every word, any case), then the photos
   `groupPhotosByPlace` assigns to the matching places. No index, no model, no new op, so every
   platform. The badge says where ("in München").
2. **Countries, offline.** Bundled, simplified world borders; each photo's coordinate tested
   against them (bounding box first, then point in polygon). "Portugal" finds every photo taken in
   Portugal, whether or not the user ever had a place there, and **it works for a Photos-only
   user**. A few thousand photos are milliseconds in memory, so nothing is stored and no schema
   changes. A small table maps country names in the app's languages to ISO codes.
3. **Cities, offline, if wanted.** A bundled world-cities list names the nearest city. ⚠ A guess at
   the edges: between two towns it picks the nearer, and the nearest named city is not always the
   one people say (a suburb, not "Lisbon"). Regions ("Algarve") would need a second border set,
   one level down; same technique, more data.

None of this is inference. "Is this point in Portugal?" has one right answer. A model is only
needed for queries that name no place ("Iberia", "holiday by the sea") or for what is in the
picture, which "looks like" search already covers.

### PM-D2 — ⚠⚠ Offline by default; an online lookup only behind its own consent (changed 2026-12-16)

> **Maintainer, 2026-12-16:** search by place stays offline by default, as below. An online lookup
> may come later, **only** for queries the offline data cannot answer, behind **its own explicit
> switch**. ⚠⚠ Never Timeline's geocoding consent reused: that one covers naming the few places a
> user dwelt, not the coordinates of a photo library. Not designed and not built.
>
> **Maintainer, 2026-12-18:** users expect this, so it must be easy to opt into: it is offered on the
> setup sheet's *Places* page, off by default (`photos-feature-onboarding.md` §13, OB-D8). The design
> is a **forward** lookup of the typed words, matched against the photos on the device, so only the
> search words leave it. The same page offers a region download for where the photos are, and the
> blank map offers it again, because few users will work out that a region must be downloaded first.

Timeline's reverse geocoder is Photon, reached through Control behind a consent switch
(`ReverseGeocodeImplementation`, `PhotonGeocoder`). It returns a country code, so it would answer
"Portugal". But geocoding the library sends the coordinate of **every photo** to a third party: a
far larger disclosure than naming the few places a user dwelt. Search by place stays offline. Step
2's dataset brings a licence and an app-size decision with it, to be settled before it is built
(public-domain border sets exist at a few hundred KB simplified).

### PM-D3 — An unknown name is said, not shown as nothing *(agreed 2026-12-16)*

As in Mia §12.2: a query that matches no place and no country is not "no photos match" for this
source. Its line says what it searched ("No place called 'Lisbon' among your places"). With step 2
built, a country name never hits this.

### 3.1 PS-1 as built: search finds the photos taken at your places (2026-12-15)

A new source, `PhotoHitSource.PLACE`, asked after the caption source and before tags. The query's
words are matched against each `Place` (`placesMatching`), then the photos Collections' Places would
file under a matched place are read (`PhotosRepository.photosAtPlaces`). No index, no model, no new
op, no schema or wire change, and never Photon (PM-D2), so it runs on every platform, iOS included.

- **Matching.** Every query word must **start** a word of the place's label or city, ignoring case:
  "munich" finds "Munich Hbf", "café luit" finds "Café Luitpold", "münchen" finds every place whose
  city is München. ⚠ Word starts, not substrings as the caption source matches: a place hit is a claim
  about where a photo was taken, and substrings make wrong ones out of short words ("in" inside
  "Berlin"). Typing still narrows letter by letter. ⚠ No accent folding: "Munchen" does not find
  "München", and Kotlin common has no Unicode normaliser to do it with.
- **Which photos.** `photosTakenAt`: a photo belongs to the **nearest** of all the user's places
  within `DEFAULT_PLACE_RADIUS_M` (250 m), and is a hit when that place matched. The same rule as
  Collections' Places and the viewer's place line (`nearestPlace`), so search, the section and the
  viewer never disagree about a photo; typing "station" does not claim a photo taken at the café
  next to it. ⚠ **Not Mia's 500 m** (`mia-query-layer.md` §12.3): Mia answers one question and
  needs no consistency with a section, while here a hit the Places section files elsewhere would
  read as a bug. Both radii are guesses awaiting a real library (`PhotoPlace.kt`).
- **Ranking: after `CAPTION`, before `LABEL`** (`PhotoHit.primarySource`, and the merge order).
  Like the caption it needs no model and can be checked (the badge names the place; the viewer shows
  the same place by the same rule). It ranks below the caption because it is derived, a coordinate
  and a radius, where the caption is the user's own words about this photo. It ranks above a tag
  because no model is involved.
- **Badge:** "at Café Luitpold, München" (`PhotoSearchCopy.placeName`: the label, with the city when
  the label does not already say it). Compose uses `photos_search_badge_place` ("bei …" in German).
- ⚠⚠ **The read is narrowed, never the library** (`TenshuPhotosRepository.photosAtPlaces`). The
  matched places are grouped into areas (`placeAreas`: places within 30 km share one, so "Munich"
  over two hundred places is one read and a Munich in North Dakota is a second, small one; at most
  6 areas, those with most places first). Each area is one `readLibrary` walk narrowed in the proxy
  by two `inRange` predicates on new chain accessors, `File.captureLatE7` / `captureLngE7` (stored
  values, so the walk stays fused), and it **stops at the page** that holds more than `PLACE_LIMIT`
  (60) hits. ⚠⚠ A box holds everything taken in it, not only at the matched places: two stations at
  opposite ends of a city make a box over the city, and a handful of hits there would page through
  most of the library on every keystroke. So one search reads at most `PLACE_PAGE_BUDGET` (4) pages
  across all its areas (found in review). A query that names no place reads only the `Place` rows,
  which it does per search (projected, a few fields a row; Collections reads the same once per
  refresh). `RealRepositoryReadTest` pins that the box is applied in the proxy (it fails with the
  predicates removed) and that the budget stops the read. ⚠ Images and videos, as the caption source
  reads.
- ⚠ **The box is sized with the haversine's own earth** (`EARTH_RADIUS_M`, 111,195 m to a degree).
  The first cut used 111,320 m and was 28 cm short of the 250 m circle, so a photo at the edge was in
  Collections' Places but never read by search (found in review, pinned by a test).
- **The limits are said** (`PlacePhotos.complete`). More than 60 hits, an area left unread, or the
  page budget spent: the list carries the cap footer ("Showing the first … matches"), as the name
  source's does. Exactly 60 is not cut.

**PM-D3, as built.** A query *asks* about a place when it starts with "in", "at", "near" or
"around" (Mia's anchors, §12.4, less "from": Mia strips time words first, Photos search parses none,
so "from 2019" would be told there is no place called 2019). Otherwise a bare word may be a name, a
tag or a place, and the source says nothing about it unless the answer is empty.

| What happened | Empty answer | With other hits |
|---|---|---|
| Asked "in Lisbon", no place matches | The **body** says "No place called "Lisbon" among your places. Search by place looks only at the places Timeline saved." Never "No photos match". | Note: "No place called "Lisbon" among your places." |
| No places at all (a Photos-only user) | Asked: the body says "Lisbon" wasn't searched as a place, and why. Bare word: "No photos match" stands, with the note "Searching by place uses the places Timeline saves, and you don't have any yet." | Asked: the same note. |
| A place matched, no photo taken there | Note naming the place: "…is one of your places, but no photos were taken there." | Nothing. |
| The places or the photos could not be read | Could not look (`couldNotLook` holds `PLACE`), never "no such place". | "Couldn't search your places this time, so there may be more." |

⚠ "No places" does not count as having looked (`anySourceLooked`): there was nothing to look
through. A place answer that did look, matched or not, does.

- **iOS.** No Swift switches over `PhotoHitSource` (grepped `ios/` 2026-12-15: none). The Search
  screen draws `PhotoSearchCopy.badge` and the shared notes, so the place badge and lines reach iOS
  with no Swift change. ⚠ The badge stays English on iOS: `PhotosWords.say` has no entry for a
  sentence carrying a place name, the caption badge's posture.
- **Not connected** now answers `placesRead` with `null`, not an empty list: unread places are not a
  Photos-only user.
- ⚠ **One slow place search costs the sources after it**: `lookUp`'s sources share one bound each,
  and one that does not answer stops the rest (tags, text, "looks like"). The page budget is what
  keeps the place source short of that bound.
- **Tests.** `PlaceSearchTest` (19): the anchor grammar; word starts, every word, any case; the
  radius and nearest-place rules; the areas; the badge; the ranking; each PM-D3 row above; a failed
  read; the copy has no em dashes. `RealRepositoryReadTest` (+2) through the real proxy.
  `PhotosCallsOffTheCallerTest` (47 members), `NotConnectedPhotosRepositoryTest`, and two
  `PhotoSearchViewModelTest` expectations now carry the new source.
- **Unverified.** The iOS lane (Kotlin/Native and Swift) was not compiled: written in a Linux
  container. Nothing ran on a device, against real Timeline places, or measured the area read on a
  large library.

### 3.2 PS-2's core, as built (2026-12-15)

A standalone library, **`:country-lookup`** (`libs/country-lookup/`), with its generator, tests and
the measurements below. Photos search uses it (§3.2.6). ✅ **Dataset decided
(2026-12-15, maintainer):** Natural Earth admin-0 10m, simplified as in §3.2.2, with its default
de facto view of disputed areas (§3.2.3), and an alias list for names NE lacks added when Photos is
wired (§3.2.6). This settles PM-D1 step 2's "once the dataset's licence and size are settled".

```kotlin
CountryLookup.default.countryAt(latE7, lngE7): CountryCode?   // ISO 3166-1 alpha-2, null at sea
CountryLookup.default.countryAt(latE7, lngE7, shoreMetres = 0) // no shore distance
CountryLookup.default.countriesNamed("Österreich"): Set<CountryCode>
CountryLookup.default.namesOf(CountryCode("PT")): List<String>
```

#### 3.2.1 The dataset: a comparison, and a recommendation

| | Natural Earth admin-0, 1:10m | Natural Earth admin-0, 1:50m | geoBoundaries CGAZ ADM0 |
|---|---|---|---|
| Licence | Public domain | Public domain | CC BY 4.0 (task brief; not re-read here) |
| Attribution duty | None. NE suggests "Made with Natural Earth", optional | None | ⚖️ Credit required, in the app's licences screen at least |
| Source size | 13.3 MB GeoJSON, 544 k vertices | 3.1 MB, 98 k vertices | ⚠ 401 MB GeoJSON (its Git LFS pointer, read 2026-12-15) |
| Bundled, as encoded here | **703 KB** (570 KB deflated), as shipped; 1.76 MB unsimplified | 424 KB (334 KB deflated) | Not measured (below) |
| Wrong within 1 km of a land border¹ | **0.21 %** as shipped | 34 % | Not measured |
| Wrong at random land points¹ | 0.000 % as shipped (0.15 % without the shore distance) | 0.24 % | Not measured |
| Vatican | ⚠ A 110 m × 130 m dot over the basilica: the square and gardens answer IT | Present | Not checked |
| San Marino, Monaco, Liechtenstein, Andorra | Drawn, answer right | Drawn | Not checked |
| Lesotho | A hole in South Africa; right | Right | Not checked |
| Baarle-Hertog / Baarle-Nassau | ⚠ Not drawn: the whole town answers NL | Not drawn | Not checked |
| Disputed areas | One "de facto" view, with POV variants published (§3.2.3) | Same | Per geoBoundaries' docs, US Department of State lines; not read here |

¹ Against the unsimplified 10m table, which is the reference, not ground truth: 20 000 points
each, from `CountryLookupMeasurement.compareTables`.

- **Why CGAZ was not measured.** Its files are on `www.geoboundaries.org` and in Git LFS, and this
  session's network allowed neither. Its full-resolution size would have to be simplified by
  roughly 500× to match NE 10m's bundle, so its accuracy at a bundled size is not obviously better.
  ⚖️ Its attribution duty is a licence obligation the two NE sets do not carry.
- **Others considered, not measured.** GADM (non-commercial licence: excluded). OpenStreetMap's
  admin boundaries (ODbL: a bundled derived database has share-alike duties, ⚖️ counsel; the most
  precise, and the largest by far). Tables derived from NE (world-atlas TopoJSON and similar)
  add nothing over the source.
- ✅ **Decided: Natural Earth 10m, simplified as below.** Public domain, so no notice in
  the app; at 703 KB it is 1.7× the 50m set's size and about 160× more accurate near borders.
  50m gets a third of the points within a kilometre of a border wrong: Strasbourg–Kehl and
  Geneva–Annemasse are exactly the places it fails.

#### 3.2.2 The encoding and the lookup

- **The generator** is `libs/country-lookup/tools/generate_country_data.py` (stdlib Python). It
  fetches NE v5.1.2's GeoJSON pinned by commit URL and sha256, refuses any other bytes, and writes
  `data/countries.bin`, which is checked in (703 KB); regenerating it from the pinned source gives
  the same bytes. A Gradle task (`embedCountryData`) turns the
  file into a Kotlin string constant at build time, so no target loads a resource: no Android
  asset, no iOS bundle, no JS fetch.
- **Topology first.** Vertices snap to 1e-4 degree (about 11 m). Every ring is cut into arcs where
  the set of rings using a point changes, so a border two countries share is **one arc**,
  simplified once and stored once: neighbours always see the same line and no gap or overlap
  opens (`noPointIsInTwoCountries`).
- ⭐ **Two tolerances.** Land borders are simplified to 0.001 degree, coasts to 0.02 degree. A
  border decides *which* country; a coast decides only land or sea. One 0.02 tolerance for both
  is 559 KB with 22 % wrong within 1 km of a border; the split was 712 KB with 0.21 % (measured on the
  first cut; the review fixes changed names and the no-state land, not the tolerances).
- **The shore distance.** A point in no country takes the nearest border's country within
  3 km (`DEFAULT_SHORE_METRES`). It covers the coarse coast (a coastal town otherwise falls "at
  sea": Funchal and Anadyr did), and a photo on a beach, a pier or a boat in harbour. ⚠ It does
  not reach across the antimeridian.
- **The lookup** is a horizontal ray cast to the east, half-open in latitude, in exact `Long`
  arithmetic, over a 0.1 degree latitude-band index. In each band, a polygon's edges form a group
  with its own x-range; a point outside that range is outside the polygon (an even number of
  crossings), so only the few polygons around a point are tested. Holes (Lesotho in South Africa,
  the Vatican and San Marino in Italy) and multi-part countries (Madeira, the Azores) fall out of
  the parity count.
- **Codes.** `ISO_A2_EH`, which gives France and Norway (whose `ISO_A2` is `-99`) and Kosovo
  (`XK`). Features with neither are assigned in the generator, named one by one: Somaliland → SO,
  Northern Cyprus and the UN buffer zone → CY, Akrotiri and Dhekelia → GB, Guantánamo Bay → CU
  (their borders only: their names are not their state's, §3.2.4). Indeterminate areas are kept as
  **land of no state** (code `--`) and answer null: Bir Tawil, the Siachen Glacier, the Southern
  Patagonian Ice Field, the Spratly Islands, Scarborough Reef, Bajo Nuevo and Serranilla Banks.
  ⚠⚠ Kept, not dropped (review fix): dropped, a point inside one was "in no country", and the shore
  distance handed it to the nearest neighbour (Bir Tawil answered EG, Siachen IN), and their borders
  were simplified as coasts.
- ⚠ **Territories are one country with their state where NE's "countries" layer has them so.**
  French Guiana, Réunion and the other French overseas regions answer FR, not GF or RE; Puerto
  Rico, Guam and the like have their own features and codes. ISO counts both groups apart; the
  maintainer may want the map-units layer instead for the first group (it also splits Belgium and
  the UK, so it is not a drop-in swap).

#### 3.2.3 Disputed areas

NE's default file is drawn "de facto", and NE publishes **point-of-view** variants of the same
layer for about 30 countries (the default file's `ADM0_A3_xx` columns say who each feature belongs
to in each view). The shipped table uses the default view. What it answers:

Probed 2026-12-15, one point each:

| Place | Answers | Note |
|---|---|---|
| Simferopol, Sevastopol (Crimea) | ⚠ **RU** | NE's default view; Ukraine's POV file and ISO 3166 say UA |
| Donetsk | UA | |
| Laayoune (Western Sahara) | ⚠ **MA** | NE draws EH as a separate feature, but Laayoune falls in Morocco's polygon |
| Taipei | TW | NE's own `ISO_A2` is `CN-TW`; `ISO_A2_EH` gives TW |
| Pristina | XK | Not an ISO 3166 code; a user-assigned one NE uses |
| Katzrin (Golan), East Jerusalem | IL | |
| Ramallah | PS | |
| Kyrenia, north Nicosia | CY | Northern Cyprus, by the generator's mapping |
| Hargeisa | SO | Somaliland, by the generator's mapping |
| Sukhumi, Tskhinvali | GE | |
| Stepanakert | AZ | |
| Tiraspol | MD | |
| Leh, Itanagar / Aksai Chin / Gilgit | IN / CN / PK | Each as administered |
| Stanley, Gibraltar, Ceuta | FK, GI, ES | |
| Hong Kong, Macau | HK, MO | |
| Bir Tawil | null | Land of no state, never a neighbour |
| Llívia, Büsingen, Campione | ES, CH, CH | ⚠ Büsingen (DE) and Campione (IT) are drawn into Switzerland |

✅ **Decided (2026-12-15):** the default de facto file, one view for every user. A POV file stays
possible later (same format, a different pinned URL), or several chosen by the app's region; neither
is built, and changing it is a regenerated table, not a code change.

#### 3.2.4 Names for search

Every name NE gives a country's **main feature**, English first: `NAME_LONG`, `ADMIN`, `NAME_EN`,
`NAME`, `FORMAL_EN`, `NAME_ALT`, `NAME_CIAWF`, `NAME_SORT`, `BRK_NAME`, `GEOUNIT`, and `NAME_xx` in 26 languages (Arabic, Bengali,
German, Greek, English, Spanish, Persian, French, Hebrew, Hindi, Hungarian, Indonesian, Italian,
Japanese, Korean, Dutch, Polish, Portuguese, Russian, Swedish, Turkish, Ukrainian, Urdu,
Vietnamese, and Chinese simplified and traditional): 4 966 names, 94 KB of the table.

- ⚠⚠ **The main feature only** (review fix): the one natively coded, preferring its own `ISO_A2`,
  then the one that is its own sovereign. Taking every feature under a code lent territories' names
  to their state: "Akrotiri" (the Santorini site) found the United Kingdom, and `namesOf(GB)` began
  with "Dhekelia".

- `countriesNamed` matches a **whole** name, any case, accents ignored: "portugal", "Österreich",
  "osterreich", "Allemagne", "Германия", "日本". Text typed decomposed (a letter, then a combining
  mark, as macOS input can produce) folds the same way. The fold table is generated from Unicode's
  decompositions; both the names and the query go through the one function.
- ⚠⚠ **Only Latin, Greek and Cyrillic fold, and only combining diacritics drop** (review fix). Other
  marks are part of their word: dropping every mark took the vowel signs off Hindi and Bengali names,
  and Togo and Tonga became one word.
- ⚠ **Not `SOVEREIGNT`**: it names every territory after its state, so "United States of America"
  found Puerto Rico and Guam.
- ⚠ Whole names only: "port" finds nothing (PM-D3 then says so). Prefix matching for a
  search-as-you-type field is not built. Common names NE does not carry are added as aliases (§3.2.6).

#### 3.2.5 Measurements

JVM, this cloud container (4 cores, Xeon 2.3 GHz, JDK 17, the module's toolchain;
`CountryLookupMeasurement`).

| | |
|---|---|
| Table | 702 695 bytes (570 KB deflated) in format 2; 709 114 in format 3 (§3.2.6); 239 countries and the no-state land, 4 274 polygons |
| In the JVM jar | 664 KB; the embedded class is 952 KB uncompressed (base64 text) |
| Cold load, fresh JVM | about 120 ms: 35 ms base64 (⚠ this container disables the JVM's base64 intrinsic, so a real JVM is faster), 85–90 ms decode and index |
| Warm load | 55–100 ms |
| Lookups per second | 6–8 million with no shore distance; 3.7–5 million with it (1 M random points worldwide, and 1 M in Europe) |
| Memory | Not measured; the index holds about 285 000 edge entries, 16 bytes each, about 4.6 MB |

A few thousand photos are therefore well under a millisecond once loaded; the load is the cost,
and it belongs off the main thread.

- ⚠ **Size on the other targets is inferred, not measured.** Kotlin/Native keeps string constants
  as UTF-16, so the 950 KB of base64 is about 1.9 MB in the iOS binary; an Android APK carries it
  as a DEX string (about 950 KB, compressed in the APK to about 640 KB). The JS bundle carries the
  base64 text as is. Shipping the raw file as a platform resource would save about a quarter on
  Android and more than half on iOS, at the cost of a loader per platform.

**Tests.** Known points (Lisbon, Porto, Madeira and the Azores, Strasbourg vs Kehl, Geneva vs
Annemasse, the Vatican, San Marino, Monaco, Lesotho, the open sea, Fiji and Chukotka either side of
the antimeridian, both poles), the index against a brute-force point-in-polygon, no point in two
countries, and 1 200 reference points (`ReferencePoints`: within 500 m of a land border, and inside
islands and microstates under 0.2 degree across) answered by the unsimplified table. Each rule was
removed and the suite rerun; each removal turned a test red:

| Rule removed | Test that fails |
|---|---|
| Half-open edge rule (an edge owns both ends) | `noPointIsInTwoCountries` |
| Holes (outer rings only) | `enclavesAreNotTheirSurroundings` |
| Multi-part countries (first part only) | `madeiraIsPortugal`, 5 others |
| The shore distance | `aBeachOrAHarbourIsTheCoastsCountry`, `eitherSideOfTheAntimeridian` |
| The band group's x-range test (as an inside shortcut) | 12 tests |
| A horizontal edge's band range, off by one | `theIndexAgreesWithBruteForce`, `enclavesAreNotTheirSurroundings` |
| The accent fold table | `namesInManyLanguagesFindTheCountry`, `decomposedAccentsFold` |
| Dropping combining marks | `decomposedAccentsFold` |
| Generator: shared arcs (each ring simplified alone) | `noPointIsInTwoCountries` |
| Generator: the fine border tolerance | `nearLandBordersTheSimplifiedTableAgrees` (193 of 600 wrong) |
| Generator: a closed ring may collapse | `enclavesAreNotTheirSurroundings` (the Vatican) |

One rule was dropped because no test could tell it was there: a tolerance floor of a tenth of an
arc's extent. It saved 1 KB and changed none of the reference points once the shore distance
applies.

**Platforms** (verified on a Mac, 2026-12-15). JVM: built and tested. Android: `compileAndroidMain`
built; no Android-specific code. JS: `jsTest` runs in the gate and passes. iOS: the common tests pass
on the simulator (`iosSimulatorArm64Test`), which `iosTestCheck` now runs. The measurement harness
(`CountryLookupMeasurement`) runs only with `COUNTRY_LOOKUP_MEASURE` set, never in the gate.

#### 3.2.6 PS-2 in Photos, as built (2026-12-15)

A second offline search source, `PhotoHitSource.COUNTRY`, next to PS-1's place source. "Portugal",
"in Portugal", "Spanien" and "in Holland" find the photos whose coordinate is inside that country's
borders. No index, no model, never Photon (PM-D2), and ⭐ **it works for a Photos-only user**, who has
no places. No schema, wire or relay change, so no threat-model amendment: the coordinates are read
where they already are and nothing leaves the device.

- **The query.** PS-1's grammar (`placeQuery`): an anchor ("in", "at", "near", "around") is
  dropped, and anchored and bare queries ask the same thing. The rest goes to `countriesNamed`
  (whole names, any case, accents folded, every name in NE's 26 languages plus the aliases below).
  ⚠ Whole names only, so typing "Portu" reads no photo (`aNameBeingTypedReadsNothing`). Only a
  complete name costs a read.
  - A leading article is skipped when the whole query names nothing: "the Netherlands" (as the
    badge writes it), "in der Schweiz", and German's dative "in den Niederlanden" (the last word's
    n dropped, after "den" only).
  - ⚠ A bare query of fewer than 4 letters (`MIN_BARE_COUNTRY_NAME`) names a country only in
    capitals ("UK", "USA"). The 26 languages make short everyday words into country names ("man"
    is the Isle of Man, "y" is Italy in Vietnamese, "bi" is Belgium). With an anchor ("in man") the
    user said it is a place, so it stands.
- **Ranking: after `PLACE`, before `LABEL`** (`PhotoHit.primarySource` and the merge order in
  `lookUp`). Like the place source, it uses no model, and `countryAt` has one right answer (it can
  be wrong only within about 100 m of a land border, §3.2.5). It ranks below the place because a
  whole country says less about a photo than the place it was taken at. A photo that both sources
  find ("Georgia" as a saved place and as a country) is one row with both sources, and its badge
  names the place.
- ⚠⚠ **The read is bounded the way PS-1's is: boxes, never the library.** The earlier plan
  ("computed per query over the library read Collections already holds") was dropped. The Search
  view model holds no library read, and making one per query is the whole-library walk PS-1 ruled
  out. Instead:
  - The library gained `boundsOf(code)`: one box per polygon (a mainland, an island, an exclave).
    NE cuts land at the antimeridian, so no box wraps it.
  - `countryAreas` joins parts within 1 degree (`COUNTRY_AREA_JOIN_DEG`) and repeats the join until
    no two boxes are near each other, because a merged box can reach a part neither half reached.
    The largest box comes first. Portugal becomes six reads (the mainland, Madeira, the Selvagens
    and three Azores groups) instead of one box across the Atlantic, the United States 13, New
    Zealand 8. Greece's hundreds of islands become a handful of reads.
  - ⚠⚠ Each box is grown by `countryAt`'s 3 km shore allowance (`DEFAULT_SHORE_METRES`), the
    longitude by the box's highest latitude, clamped to the globe. Without it a point `countryAt`
    calls Portugal could lie outside every box read for Portugal: Cabo da Roca and Nordkapp both
    did (`theBoxesReachAsFarOffTheCoastAsTheBorders`).
  - Each box is one `readLibrary` walk, narrowed in the proxy by the same `captureLatE7` /
    `captureLngE7` `inRange` predicates PS-1 added. On the client, `countryAt` decides which photos
    count: the box only narrows the read. A Strasbourg photo inside Germany's box is read and
    dropped (`aCountrySearchReadsOnlyItsBoxes_andTheBordersDecide`).
  - PS-1's loop is now shared (`TenshuPhotosRepository.hitsInAreas`), so the country source keeps
    PS-1's budget, `PLACE_PAGE_BUDGET` (4 pages of 500), and a stop at the page past
    `COUNTRY_LIMIT` (60). ⚠⚠ **The budget counts photos read, not reads**: an island with three
    photos costs three. Counted in reads, every country of five or more parts was always cut at its
    fifth (16 countries, the United States and Portugal among them, Kauai never read). A country
    reads up to `MAX_COUNTRY_AREAS` (16) parts, which bounds requests; the budget bounds volume, at
    most one page past it (`aCountryOfManyParts_isReadWhole_whenItHasFewPhotos`). PS-1's places keep
    `MAX_PLACE_AREAS` (6).
  - ⚠ For the country the user lives in, or the one next door, the box covers most of the library:
    a box takes in its neighbours (Canada's covers Seattle and Boston, Austria's Munich, Indonesia's
    Singapore). The search then reads the newest 2,000 photos in it and says it may be cut. ⚠⚠ An
    empty answer from a cut read never says "none were taken in X": it says only the newest photos
    were looked through (`noPhotosInSoFar`, `anEmptyCutAnswer_saysOnlyTheNewestWereLookedThrough`).
    That is the price of a bounded read, and it is said, not hidden. Splitting a box into the
    sub-boxes that cover its land would lower it; not built.
  - Images and videos, as the place source reads.
- **Loading the table.** `CountryTable` loads `CountryLookup.default` on `Dispatchers.Default`.
  `PhotoSearchViewModel` starts that load as it is constructed, that is when search opens, and
  never on a keystroke. A query that arrives during the load waits for it within the source's usual
  bound. The app shares `CountryTable.Bundled`, so a second Search screen finds the table already
  built. A table that cannot be built, or a photo read that fails, means the source could not look
  (`COUNTRY_FAILED`). Not connected answers `null` too. ⚠ Tests that build a `PhotoSearchViewModel`
  call `CountryTable.Bundled.loadNow()` in their setup: the view model's own load runs on another
  thread, which `advanceUntilIdle` does not wait for.
- **`nameIn(code, language)`** (library). It accepts a BCP 47 tag or just its language part (`de`,
  `de-AT`, `pt_BR`). Chinese goes to `zh-Hant` for Hant, TW, HK or MO, and to `zh` otherwise. It
  falls back to English, then to the country's first name, and never returns an alias.
  `nameLanguages` lists the 26 tags.
- **The badge.** Compose uses `photos_search_badge_country`: "in %1$s", and in German "Land: %1$s".
  ⚠ The German string is not "in …" because German puts an article before some countries ("in der
  Schweiz", "in den Niederlanden") and the name has none. The name comes from
  `PhotoSearchCopy.countryName`, in the language the copy is written in: English or German,
  otherwise English, because "in Allemagne" inside an English template is worse than English
  throughout. In English it adds the article English wants ("the Netherlands", "the United
  Kingdom", "the Bahamas"); that is English grammar, so it lives in the copy, not the table.
  ⚠ **iOS follows PS-1's posture:** the Search screen draws the shared `PhotoSearchCopy.badge`,
  which is English ("in Portugal"), and `PhotosWords.say` has no rule for it, so the badge stays
  English. No Swift changed. `:tenshu-sdk-ios-photos` exports `:country-lookup`, so a Swift badge
  can later call `nameIn` with the device language.
- **Notes** are the shared English sentences, as PS-1's are, with each country's English name.

**PM-D3, with countries.** A country name never counts as an unknown place:

| What happened | Empty answer | With other hits |
|---|---|---|
| The query names a country | No place line at all, and no "no places" line for a Photos-only user | Nothing |
| A country matched, no photo taken there | Body "No photos match …", note "None of your photos with a location were taken in the Netherlands." ("with a location": a photo with no coordinate may have been taken there) | Nothing |
| A country matched, the read stopped at its budget, nothing found | Body "No photos match …", note "None of the newest photos looked through were taken in Austria. Older photos were not looked through." | The capped footer |
| Asked "in Lisbon", neither a place nor a country (user has places) | Body "No place or country called "Lisbon". Search by place looks at the places Timeline saved and at the names of countries." | Note "No place or country called "Lisbon"." |
| Asked "in Lisbon", no places at all | Body "No country is called "Lisbon". Searching by place uses the places Timeline saves, and you don't have any yet." | The NO_PLACES note, as PS-1 |
| The country table or the photos could not be read | Could not look; PS-1's place lines keep their original words (they say nothing about countries) | "Couldn't search by country this time, so there may be more." |

⚠ A country matched counts as having looked (`anySourceLooked`); no such country does not, as
PS-1's no places: the table answered without a photo read, so the other sources failing beside it is
"nothing was looked through" (`aCountryNamedIsLooking_noSuchCountryIsNot`).

**Size (2026-12-15).** The table ships as a base64 string of 946 KB in generated Kotlin. The
Photos debug APK grew 0.70 MB over the previous Photos build, the search code and a day of master
included; that matches the string deflated (the raw table gzips to 572 KB). ⚠ On iOS, Kotlin/Native
keeps a string literal as UTF-16, so the framework carries about 1.9 MB (worked out from the
encoding, not diffed: a debug framework is 353 MB). Storing it as a byte resource would halve iOS;
not done.

**On an emulator (2026-12-15, the 30 geotagged photos above).** "Italy" and "Italien" find the Italian
photos, each badged "in Italy"; "in the Netherlands" and "Austria" say none of the photos were taken
there; a bare "man" names no country, and "in man" the Isle of Man. That last showed the badge's English
missing its article ("in Isle of Man"), fixed in the English article list.

⚠ Natural Earth's borders decide, so their choices show in search: the United Kingdom includes
Akrotiri and Dhekelia on Cyprus (a photo near Limassol is "in the United Kingdom"), the United States
Guantánamo. "Kongo" finds the Republic of the Congo (CG), its German name.

**The table, format 3.** `data/countries.bin` is now 709,114 bytes (+6.4 KB): per country and
language, the index of that language's name, then the aliases. The generator still downloads NE
v5.1.2 pinned by commit and sha256, and regenerating gives the same bytes (checked twice, sha256
`5353328814b4…`). `COUNTRY_DATA_FORMAT_VERSION` is 3 in both the script and `CountryData.kt`.

- **Aliases** (`ALIASES` in the generator, decided 2026-12-15): "UK", "Great Britain", "England",
  "Scotland", "Wales", "Northern Ireland" → GB; "Holland" → NL; "America" → US; "Korea" → KR;
  "Macedonia" → MK; "Congo" → CD, so "Congo" finds both states. They are search words only:
  `nameIn` never returns one. ⚠ **"USA" is not an alias**, because NE already carries it (Swedish
  and other columns). The generator refuses to build if an alias is already one of that country's
  names, so the list cannot go stale. ⚠ England, Scotland, Wales and Northern Ireland each find the
  **whole** United Kingdom, because NE's countries layer has GB as one feature. The badge says
  "in the United Kingdom", which is honest about what was matched. ⚠ "Korea" is the South only, and
  German "Kongo" finds only the Republic of the Congo (CG), whose German name it is: the alias list is English.

**Build wiring.** `:photos-shared-logic` has `api(:country-lookup)`; `:tenshu-sdk-ios-photos` has
`api` and `export`. ⚠ This is the first iOS framework that links the library.

**Tests.** `CountrySearchTest` (16): countries with their islands, newest first; anchors and other
languages; aliases and the badge; a name being typed reads nothing; ranking; the cut line; the load
at open, on its own dispatcher, once; a failed load or read; each PM-D3 row above; looking; the
badge's name and article; the areas (parts, join, re-merge, no wrapping); no em dashes.
`RealRepositoryReadTest` (+2) through the real proxy: only the boxes are read and the borders
decide; the page budget stops the read. `CountryLookupTest` (+6): aliases, an alias never shown,
`nameIn` and its fallbacks, a name in every language, bounds. PS-1's tests now expect the new
wording where the country table was asked (`PlaceSearchTest`, 2 lines). `PhotosCallsOffTheCallerTest`
has 48 members, and `PhotoSearchViewModelTest`'s bound test lists `COUNTRY` among the sources not asked. Each rule was removed and the tests were rerun; each removal turned one red:

| Rule removed | Test that fails |
|---|---|
| The table loads when search opens (moved to the first query) | `theTableLoadsWhenSearchOpens_offTheMainDispatcher_once` |
| The load on its own dispatcher (the caller's instead) | `theTableLoadsWhenSearchOpens_offTheMainDispatcher_once` |
| Joining a country's near parts | `aCountrysPartsAreSeparateAreas_nearOnesJoined_theLargestFirst`, `mergedAreasAreMergedAgain` |
| Merging again after a merge (one pass only) | `mergedAreasAreMergedAgain` |
| The borders decide (every photo in the box kept) | `aCountrySearchReadsOnlyItsBoxes_andTheBordersDecide`, `aCountrySearchStopsAtItsPageBudget_andSaysSo` |
| The page budget | `aCountrySearchStopsAtItsPageBudget_andSaysSo`, `aPlaceSearchStopsAtItsPageBudget_andSaysSo` |
| Ranking (country hits merged before place hits) | `aCountryRanksAfterThePlace_andBeforeATag` |
| No read before a whole name matched | `aNameBeingTypedReadsNothing` |
| A failed load is could-not-look (answered as "no country") | `aFailedLoadOrRead_couldNotLook` |
| A country silences "no such place" and "no places" | `aCountryNameIsNeverAnUnknownPlace` |
| The "No place or country" wording | `neitherAPlaceNorACountry_isSaid` |
| The country table answering counts as looking | `theCountryTableAnswering_isLooking` |
| The English article | `theBadgeNamesTheCountryInTheCopysLanguage`, `aliasesFindTheirCountry` |
| Names only in the copy's languages | `theBadgeNamesTheCountryInTheCopysLanguage` |
| Generator: the aliases (table regenerated without them) | `aliasesFindTheirCountry` (both suites), `anAliasIsNeverShown` |
| Library: `nameIn`'s English fallback | `nameInTheAsksLanguageWithAnEnglishFallback` (⚠ green at first: the first name is English for most countries; Côte d'Ivoire now pins it) |
| Library: Chinese by region (TW, HK, MO) | `nameInTheAsksLanguageWithAnEnglishFallback` |

**Unverified.** None of this was compiled for iOS (Kotlin/Native or Swift): it was written in a
Linux container, so the first framework build linking `:country-lookup` has not happened. Nothing
ran on a device. Not measured: the APK and iOS size delta (`scripts/android-apk-compare.py`),
Android load time and memory, the Android smoke gate, and how long a country read takes on a
large real library.

## 4. The places map

### PM-D4 — Desktop first, then the phone *(agreed 2026-12-16)*

On the desktop the map and the list sit side by side, and wheel scrolling through a year is how
the feature is meant to be used. The phone gets Google's layout (map on top, list in a sheet) after
the desktop one has been lived with. The screen opens from Collections' Places section (*View
map*) and from a place's page.

### PM-D5 — ⭐ The map never moves on its own *(agreed 2026-12-16)*

Scrolling moves **only the circle**: the camera stays where the user put it. That is what makes the
scroll readable (a map that pans per photo is motion sickness), and it is the privacy property in
§5: a camera that follows the list would fetch tiles along the library's whole history.

- When the current photo is outside the visible area, the circle sits at the map's edge, pointing
  towards it, with no pan. A tap on it pans there: the user's choice.
- A photo with no coordinate moves no circle. The header still shows its date.

### PM-D6 — A heat map, and the one circle *(agreed 2026-12-16)*

Where the library was taken is a heat map over the photos with coordinates, as Google draws it. The
moving circle is the only thumbnail on the map. ⚠ Rejected for now: one thumbnail per cluster. It
needs a thumbnail read per cluster per zoom level, and it competes with the circle the whole
feature is built around.

### PM-D7 — The list follows the visible area *(agreed 2026-12-16)*

The list shows the photos inside the map's visible bounds, newest first, grouped by day, with the
count. Panning or zooming narrows or widens it; *Show all* resets the camera to the library's
extent (from installed data only, §5). A photo with no coordinate is never in this list: the
screen is about where.

### PM-D8 — One library read, no new op *(agreed 2026-12-16)*

> **An open map now follows the library (§6.6):** one read when it opens, then one per settled
> change of the library while it is on screen. Still no op, and never a read per scroll or move.

> **Videos: built as PM-5 (§6.5).** It took the two things this note named, neither a schema
> change: the read's one category predicate widened to image-or-video (`allMediaRead`, one
> predicate, not two), and a reader for a video's own location. ⚠ The read below is now
> photographs **and videos**; Collections' read stays images-only.

The screen reads the library once (`allPhotosRead` → `readLibrary`, as Collections does) and keeps
the photos with a coordinate in memory: bounds filtering, the heat map's points and the circle are
arithmetic. ⚠ That read is images only, so a video with a coordinate is absent until the read
widens (`photos-app.md` §39.2). No op, no schema change, no relay change. ⚠ The read is the cost
for a large library; Collections already pays it, and its measurements apply (§39, O(realm ×
pages) in §39.5). Wiring owed: `:ui-map`, the map-region client modules (and their op permission
entries if Photos is a new caller), and the macOS shell's map setup (`LocalBasemapWindow`, the
native-library signing step).

### 4.1 PM-2 as built: the desktop screen, against a map slot (2026-12-15)

Built in Photos before PM-1's scene exists, so the map is a seam with a placeholder behind it.

- **Entry point: a *Map* tile on the Collections tab** (beside Favourites and Duplicates;
  `CollectionsScreen(onOpenPlacesMap)`, gated by `placesMapHere`, `true` on desktop and, since PM-4,
  on Android). It pushes `Destination.PlacesMap`.
  - ⚠ **Not *View map* on the Places row, as PM-D4 proposed.** That row exists only for a user with
    named Timeline places (§2), and the map needs only coordinates: a Photos-only user with a
    thousand geotagged photos would never find it. *View map* on the Places row and on a place's
    page can still be added once the map draws; both would open this same destination.
  - ⚠ The tile is added in the Compose screen, not in the shared `CollectionsLayout`, so the iOS tab
    (which draws that layout) is unchanged.
- **Grouping: by day, newest first, each header with its count** (`placesMapItems`). Not by place:
  a place needs Timeline's rows (§2), and a day is what Google's sheet groups by. A day in two towns
  is one header with the circle moving between them under it.
- **Shared logic** (`:photos-shared-logic`, `ui/screens/places/`, Compose-free):
  - `placesMapPhotos`: images with **both** halves of a coordinate, newest first. ⚠ Images only is
    enforced here as well as by the read (§39.2), so a fake or a later widened read cannot add videos
    without someone deciding how a video's circle draws.
  - `placesMapPoints`: one `PhotoMapPoint(latE7, lngE7)` per photograph, the heat map's input. Only the
    coordinate: no path, no time.
  - `currentPhotoAt(items, firstVisibleIndex)`: the photograph on the first visible row; on a day
    header, the first photograph under it; past the end, the last photograph; `null` only with no
    photographs. The index is the lazy grid's flat one, headers included, over the same `items` the
    screen lays out.
  - `PlacesMapViewModel(repository, dayStartOf)`: **one** `allPhotosRead()` per open of the screen
    (PM-D8: the paged, images-only §39 read, 500-row pages, bounded by Collections' timeout), then
    arithmetic. `onFirstVisibleItem(index)` moves `current` and nothing else: ⚠⚠ no read, no camera.
    A failed or timed-out read is `failed`, never an empty map.
  - ⚠ Its own read, not Collections'. `CollectionsViewModel` keeps only the derived sections, not the
    library, so there is nothing to borrow without reshaping a 1,500-line view model; the cost is a
    second §39 read when the screen opens. Worth sharing if the map is opened often on a large library.
- **The screen** (`PlacesMapScreen`, `:photos-shared-ui`): the map takes the width, the list a 400 dp
  column on the right (PM-D4). The bar says *Places* and "N photos with a location"; a photo without a
  coordinate is not on the screen (PM-D7). The list reports `firstVisibleItemIndex` to the view model;
  the current photograph's thumbnail is loaded in the composition (192 px, dropped the moment the
  photograph changes so an old thumbnail is never drawn at a new place). A tap opens the viewer over
  the photographs with a location, in list order.
- **The seam** (`PlacesMapSlot.kt`):

  ```kotlin
  data class PlacesMapCircle(val latE7: Long, val lngE7: Long, val thumbnail: ImageBitmap? = null)

  @Composable
  fun PlacesMap(points: List<PhotoMapPoint>, current: PlacesMapCircle?, modifier: Modifier = Modifier)
  ```

  Its body calls `PlacesMapPlaceholder`: a plain surface saying "The map is coming.", with the circle's
  thumbnail so the scroll can be seen to move it. No network, no `:ui-map`. ⚠⚠ Its KDoc carries the
  §5 contract: the camera never moves because `current` or `points` changed; the opening camera comes
  from installed data only, with no stream source; MapLibre only; changing any of that is a threat-model
  amendment. `PlacesMapScreen` takes the slot as a parameter (`map: PlacesMapSlot`) so tests can record
  what the map is handed.
- **Tests.** `PlacesMapTest` (shared logic, 14): the coordinate filter, images only, newest first,
  the day grouping, the current photograph on a row, on a header and past the end, one read across
  scrolls, a scroll before the read lands, a failed read not shown as empty. `PlacesMapScreenTest`
  (desktop, 4): a scroll moves the circle the map is handed while the points stay the same instance,
  the bar's copy and the placeholder, the failed state's retry, the tile present only when offered.
  Each rule was removed once and its test went red.

**Left for the PM-1 drop-in.** ✅ Done with PM-3 (§6.3), with two changes: `PlacesMap` now delegates to an
`expect` `PlacesMapScene` so `:ui-map` sits in desktopMain only, and the slot also carries `opening` and
`onVisibleArea`.

1. In `PlacesMap`'s body, replace `PlacesMapPlaceholder(points, current, modifier)` with the `:ui-map`
   photo scene, passing the three through. That is the one call; nothing in the screen or the view
   model changes. ⚠ The screen composes the map only once the library read has landed (review fix):
   the scene frames its opening camera from the first points it sees, so an empty list would open it
   on the whole world, and on desktop reframe it when the points arrive.
2. Add `:ui-map` (and, where the scene needs them, the map-region client modules and their op
   permission entries) to `:photos-shared-ui`'s dependencies, and to the desktop shell the MapLibre
   setup the other map apps have (`LocalBasemapWindow`, the macOS native-library signing step; the
   Linux natives of §6.1 once the Linux shells take the renderer). Photos depends on none of these today.
3. Hand the scene **no stream source** and an opening camera from installed regions only (§5), and keep
   the camera out of any effect keyed on `current` or `points`. A test that the camera position is
   unchanged across a change of `current` belongs with the scene.
4. Where the map cannot render ("Map not available", §6), the list still works: the screen needs nothing
   from the map.
5. Not in PM-2, by design: the edge marker and tap-to-pan (PM-1's scene), the list following the
   visible area and *Show all* (PM-3), the phone layout (PM-4).

**Unverified.** How the screen looks on a real desktop (only the Compose test harness drew it), on
macOS, Windows or Linux; any run against a real library through Control; the Android build beyond
compiling (no tile there).

## 5. ⚠⚠ Privacy: the view must not stream the library's locations

Rendering photo locations on this device discloses nothing. **Fetching tiles for them does.**

- The **opening camera** (the library's extent) is drawn from **installed regions only**, never
  streamed. No world overview ships (§2), so outside an installed region it is blank and says so,
  until `maps-region-delivery.md` Q2 brings one.
  ⚠⚠ **Amended 2026-12-18 (`photos-feature-onboarding.md` OB-D8, §18):** unless this device's
  *Load the map online where none is downloaded* switch is on, which only the user turns on (the
  setup sheet's *Places* page, the blank map's *Load it online*, Settings). Then an opening with no
  installed region streams, once, at the centre of the library's extent: threat model T-MR-03's
  consented library-extent case. Off, which is the default, this rule is unchanged.
- **Scrolling never fetches** (PM-D5: the camera does not move).
- **Panning and zooming by the user** may stream, as the heroes do: the user chose the area, and the
  T-MR-03 cost is the one already accepted. **Desktop, as built (PM-3, §6.3):** after the user's first
  move, and only where the opening archive has no data at the centre of the view, the map asks Control
  for the catalog region covering that centre and swaps its style to that one stream. The engine keeps
  the user's camera across the swap, so the first streamed tiles are the user's view.
  ⚠ *Amended 2026-12-26 (§6.7):* "the opening archive" became "the archive drawn now": a later move off
  an attached regional stream asks the same way, at the centre of that view, and the world replaces it.
  - ⚠ **Amended 2026-12-15 (PM-3): "within the one region the map is drawing" became "the one region
    covering where the user moved to".** Streaming the region the map opened on would add nothing: an
    installed region is served whole from disk, and the stream would be the same bytes. The stream
    exists for the user who pans off their installed region.
  - ⚠ **The residual, stated.** The first move can be tiny, so the first streamed view can sit close to
    the opening camera, which is the library's extent. That is the T-MR-03 cost of any user pan. It
    applies only where installed data does not cover the view, and the region is resolved for the
    centre of the view, never the extent.
  - **Android, as built (PM-4, §6.4):** the same rule through the same code. The heroes' first-camera
    prefetch is not used; the engine reads the stream one range at a time through Control after the
    user's move, as the desktop's does.

Held to that, this feature needs **no threat-model amendment under House Rule 2**, beyond adding
Photos to the threat model's list of `:ui-map` consumers that strip `INTERNET` (Photos does). That line
was added with PM-3 (§8.18 of the threat model), and amended with PM-4 to state Android's guarantee. A
camera that follows photos, or an opening camera that streams, would tell the tile host the
library's places: that needs an amendment, and should not be built.

## 6. Platforms

### PM-D9 — Find out Linux and Windows by running it *(agreed 2026-12-16)*

The renderer was gated to macOS, but MapLibre publishes Linux and Windows runtimes (§2). PM-0 wires
the OpenGL runtime, lets the renderer present into an OpenGL window, and runs the existing desktop
map on the Lima Linux VM (arm64; x64 is the shipping target of `desktop-linux-port.md`), then on a
Windows machine, before photo-map code depends on it. A platform where it renders joins the shells
that depend on `:ui-map-maplibre`; one where it does not keeps "Map not available", and the photo map
there shows its list without the map. The list, the bounds filter and the circle's state are shared
logic, so nothing is lost there but the picture.

### 6.1 PM-0 on Linux, as built (2026-12-15)

- **Wiring.** `:ui-map-maplibre` takes `maplibre-compose-runtime-opengl-linux-{arm64,x64}` (since 0.22
  `maplibre-compose-runtime-linux-*`, with OpenGL set per map: `desktop-basemap-renderer.md` §10) when built
  on Linux, chosen by the build host's arch, the way the Metal runtime is chosen on a Mac.
  `MapLibreDesktopHost` decides: Apple Silicon macOS into a Metal window, Linux into an OpenGL window,
  nothing else. On Linux the map's tile cache lives in the XDG cache (`~/.cache/app.tenshu.<app>`).
  - **Fit, Maps, Timeline and Photos depend on it on Linux too**, and their packages carry its natives in the
    image: LWJGL, LWJGL's OpenGL binding and the engine (`maplibre-native-ffi-runtime-opengl-jvm`), each
    moved out of its jar by `linux_stage_natives.py` and found through the property its loader reads.
    ⚠ The engine and LWJGL open the GL stack by name, so those packages depend on `libegl1, libglx0,
    libopengl0 | libgl1` by hand: `ldd` sees only the C runtime. `desktop-linux-port.md` §14.4 has the run.
  - ⚠ On Linux the build keeps every LWJGL binding. The OpenGL runtime presents through GL and EGL,
    and its surface code loads Vulkan classes as well: excluding them fails the map with
    `NoClassDefFoundError: VkPhysicalDevice`.
- **Packaged, x86-64** (2026-12-15, a cloud sandbox, Xvfb, no GPU): the three natives load from
  `/opt/tenshu/<app>/lib/app/native/` and nothing is unpacked into `/tmp`; Fit, Maps and Timeline start
  and are attested by Control. ⚠ No map was drawn there: Skiko refuses `llvmpipe` (below), and an
  unset-up device stops at *Set up Tenshu Control* before any map screen.
- **Seen in the VM** (Ubuntu 24.04 arm64, GNOME on **X11**, OpenJDK 25): an interactive route over
  the bundled Florence demo drew in a Compose window. Streets, labels, river and the route line were
  all there, a drag panned it and the wheel zoomed it. MapLibre logged *Rendered the first map frame
  with OpenGl on maplibre-linux-map-renderer*.
- ⚠⚠ **Skiko refuses Mesa's software OpenGL.** Its unsupported-adapter list names `llvmpipe` and
  `virgl` on Linux (`GraphicsApi.jvm.kt`, Skiko 0.150.1). On such a machine the window is drawn in
  software and the map says "Map not available" (`MapLibreDesktopHostTest` holds that). A VM with no
  GPU is such a machine: the run above needed a VM-only shim over that list, never committed. A Maps
  run in the VM with its shell wired did fall back to software as expected; it had no place to open a
  map on.
- This also explains `desktop-linux-port.md` §8's "Skiko cannot create a GL context": it was never a
  failed context. GLX hands out direct contexts in that VM, and Skiko refuses the renderer by name.

### 6.1a PM-0 on Windows, as built (2026-12-24)

`desktop-basemap-renderer.md` §11 has the run, the natives and the measurements. In short:

- **Fit, Maps, Timeline and Photos depend on `:ui-map-maplibre` on Windows x64**, with
  `maplibre-compose-runtime-windows-x64`. The engine draws with **Vulkan** into the Direct3D 12 texture the
  Compose window presents; Photos' MSIX carries the engine and LWJGL in `app\native\`, never unpacked at run time.
- ⚠⚠ **A PC with no Vulkan device shows the list with "Map not available"**, as PM-D9 says for a platform
  that does not render: the engine would otherwise draw an empty map under an OSM credit.
- **Seen** on an AMD GPU: the photo scene (heat map, circle, labels, rounded clip) on the package's own staged
  natives, through 240 resizes, minimise and restore, and a pan-and-zoom soak whose gestures narrowed the list.
  ⚠ Not seen: Intel or NVIDIA, the installed MSIX against a real library, and Windows on arm64.
- ⚠⚠ **Load it online did nothing, found on the installed MSIX (2026-12-24).** The press saved the switch (this
  device's `photos.places.mapOnline` row in Control read true), but the open map heard nothing back from the switch's
  stream and never reopened online, so the button stayed. The likely carrier is `tech-debt.md`'s *two identical
  observers in one session share a stream id*: every device switch in Photos observes the same `deviceSettings`
  chain. On that run the region download's progress line also read 0 of 1803 MB after 30 s while Control had written
  180 MB of it, the same shape. The fix does not wait for the stream: the press opens the map from the write's own answer, and a
  switch that would not save, or no stream or no bytes from Control, is said under the map with the button kept
  (`PlacesMapScreenTest.loadItOnlineOpensTheMapFromItsOwnWrite_whenTheSwitchStreamStaysSilent`). ⚠ The stream
  itself is not fixed. Photos' desktop shell now keeps the map diagnostics log (`~\.tenshu\logs\<app>\diagnostics.log`),
  with a `placesmap` line for each of those failures. ⚠ Not seen: the online map drawing on Windows after the fix.

### 6.1b The map's first moments on the desktop, as built (2026-12-24)

Found on Windows: the map did appear, but only after a while, and until then its place was an empty square,
which read as broken.

**Measured** (dev run of `runPhotoSceneDemo`, Windows 11, AMD GPU, Vulkan, warm drivers; milliseconds from the photo
map's first composition):

| Step | Bundled demo | Installed region (Bavaria, 1.7 GB, a local copy) | Region streamed (a local stand-in, 60 ms per read) |
|------|-------------:|----------------:|---------------:|
| Vulkan probe (`WindowsVulkanProbe`), on the UI thread | 80–90 | 89 | 88 |
| Opening archive resolved (assets, header), off it | 45 | 41 | 43, then 1 header read |
| Engine library load + `createMapRuntime` | 2 + 13 | 1 + 13 | 2 + 13 |
| Style `Ready` | 884 | 680 | 796 |
| First frame (the style's background only) | 1156 | 946 | 1098 |
| First complete frame (every tile in view) | 1172 | 969 | 1247 |

- **The UI thread stalls three times**, each 200–400 ms: the first composition (the probe, ~90 ms of it), the
  engine attaching its map (inside maplibre-compose, after `rememberMapState`), and the engine's first frame (its
  surface and device). The last two are the library's own; nothing here can move them.
- **A local region is not slower than the demo:** the first tiles of a 1.7 GB archive are read in ~20 ms.
- **A stream is four reads deep before the first tile** (header, root directory, leaf directory, then the tiles,
  ~120 KB each at zoom 13.5), so a streamed first frame costs about four Control round trips more than a local one.
- **Not measured:** a cold PC (drivers and the engine's shaders not yet loaded), the installed MSIX, and Photos'
  own region lookup before the map is composed (`anchorFor`, `installedRegionFor`, `offerFor`, all IPC to
  Control). ⚠ The first open of a library inside an installed region also copied that whole region from Control
  into Photos (`stageRegionBundle`, 256 KB per read): for Bavaria, 1.7 GB, once. **No longer on the desktop**
  (2026-12-24): the installed region is read in place through Control and nothing is copied
  (`maps-region-delivery.md` §7.2, which has the measurements); Android still copies.

**What changed:**

- **"Loading map…"** (`basemap_loading`, en/de, `MapLoading` in `:ui-map`) stands in the map's place from the
  moment the screen opens until the engine has drawn its first complete frame: over Photos' region lookup
  (`PLACES_MAP_PENDING_TAG`), over the tiles being resolved (`NoBasemapSurface(loading = true)`, in `PhotoLiveMap`,
  so also on Android, and in the desktop heroes' `LiveOrNoBasemap`), and over the live desktop map
  (`CoveredUntilFirstFrame`). ⚠ Not on every Pending surface: the Apple live maps keep one under their native view
  for its whole life, and a spinner there showed whenever a menu hid that view (found in review).
  The caller's words stay on top of it, so the no-region offers and the online error line show while it loads.
  The OSM credit waits for the map: nothing of OSM's shows under the cover.
- ⚠⚠ **The signal is maplibre-compose 0.22's `MapState.events`:** the first `FrameRendered` whose
  `RenderStats.mode` is `Full`, or `Idle` (`awaitFirstMapFrame`). Not the first frame: MapLibre draws one with
  no tile in it, which is the empty square. A map still reading tiles 5 s after its first frame
  (`MAP_FIRST_FRAME_GRACE_MS`, a slow stream) shows itself as it fills. A map that draws no frame at all keeps
  saying it is loading; a style that fails says "Map not available" as before.
- ⚠ A stream attaching to a mounted map is a restyle, not a new map: no cover. A new opening (*Show all*, the
  online switch) is a new map, and covered again.
- **The Vulkan probe runs off the UI thread** (`DesktopLiveBasemap.warmUp`), while the map says it is loading. It
  was ~90 ms of a frozen window; the heroes in Fit, Maps and Timeline still probe on the UI thread.
- **The diagnostics log** has one `placesmap` line per places map (`places_map_first_frame`): the time to the first
  complete frame, when the probe answered, and how long the tiles took to read and draw, and whether they were
  a file or a stream. That is the breakdown to read off an installed MSIX.
- **Checked: photos outside every installed region, with another region installed and the switch off, show the
  offers.** `installedRegionFor` stages only a region covering the anchor (`requireCovering`), and the anchor is a
  photo in the region covering the library, never the installed one when it covers no photo
  (`LibraryAnchorTest.anInstalledRegionCoveringNoPhotoDoesNotPullTheAnchor`,
  `PlacesMapScreenTest.withAnUnrelatedRegionInstalledTheMapStillOffersTheRegionAndTheOnlineSwitch`). ⚠ Coverage
  is a bounding box: Salzburg is inside Bavaria's, and Bavaria's archive does hold Salzburg's streets (seen drawing).
- **Tests:** `MapLoadingTest` (when the cover lifts, what shows over it, and that a Pending surface without
  `loading` shows no spinner), the `LibraryAnchorTest` and `PlacesMapScreenTest` cases above, and
  `PlacesMapScreenTest.whileTheRegionIsLookedUpTheMapSaysItIsLoading`. ⚠ The `PlacesMapScreenTest` case holds the
  scene given the terminus' answers; the anchor itself is `LibraryAnchorTest`'s. Not driven by a test: the desktop
  actual's wiring around the real `live.Render` (it needs a GPU; seen in the demo).
- ⚠ **Not seen:** the installed MSIX on the maintainer's PC, Intel or NVIDIA, and the spinner over a real
  streamed map through Control.

### 6.2 PM-1, the photo scene, as built (2026-12-15)

**API** (`:ui-map` commonMain, plain types, no Photos dependency):

```kotlin
@Composable
expect fun PhotoPlacesBasemap(
    points: List<BasemapCoord>,       // every photo with a coordinate; binned into heat cells here
    current: BasemapCoord?,           // the current photo, or null: no circle (PM-D5)
    currentThumbnail: ImageBitmap?,   // supplied by the caller, or null: a plain dot
    modifier: Modifier = Modifier,
    height: Dp? = null,               // null fills the parent
    initialCamera: BasemapCoord? = null, // null: framed once to the points' extent
    regionBundlePath: String? = null, // an installed region; else the bundled demo
    content: @Composable BoxScope.() -> Unit = {}, // chrome, e.g. BasemapChrome(showPin = false)
)
```

- **Heat map: a MapLibre `heatmap` layer in the style**, not an overlay. That answers §8's question
  for both renderers at once, because Android and the JVM read the same style JSON
  (`photoHeatmapStyleJson` in `:basemap-core`, beside the other styles and their no-egress guard). The
  layer sits under the labels. Points are binned into ~22 m cells (`binHeatPoints`), each weighted
  logarithmically by its count and saturating at 64 photos (`heatWeight`), so home does not drown out
  a trip.
- **The circle is a Compose overlay** (`PhotoMarkerLayer`), placed from the live camera by pure
  geometry in commonMain (`PhotoMarkerGeometry.kt`: Web Mercator projection at 512 dp per tile,
  `photoMarkerPlacement`'s edge clamp and screen bearing). The map is north-up and flat (rotate and
  pitch are off), which is what makes our own projection agree with the engine's.
- ⚠⚠ **PM-D5 holds by construction.** The current photo is outside everything the map is keyed on:
  on the desktop it lives in a `PhotoMarker`'s snapshot state, compared by identity, so the scene stays
  equal; on Android it only reaches the overlay. The overlay reads the camera and never writes it. The
  one camera write is the edge marker's tap (`panToPhoto`, keeping the user's zoom). The opening camera
  is keyed on `initialCamera` alone, never on the points or the window size.
  - ⚠ **A change to the points' extent re-chooses the archive and so reopens the map**, with a fresh
    opening camera, **while the user has not moved the map** (§6.6). New points in the same extent only
    restyle it. Compose the map after the first read rather than before.
- ⚠⚠ **No stream source (§5).** The parameter does not exist; the desktop passes `streamSource = null`
  as a constant, and Android never calls `buildStreamedPartial`. `PhotoPlacesBasemapTest` holds both
  at the source.
- ⚠⚠ **MapLibre only (D6).** The actuals never ask the Apple Maps election, `appleMapsAllowed` or
  `MapChoicePrompt`: an elected Apple Maps user gets MapLibre here. `PhotoPlacesBasemapTest` fails if
  any actual names them. ⚠ The places map's own Apple Maps switch (`photos-feature-onboarding.md` §21.7)
  sits outside these actuals, in `rememberPlacesNativeMap`; the same test pins that it reads only that
  switch.
- **No tiles, no map.** Every platform falls back to the honest `NoBasemapSurface` ("Map not
  available"), never Android's schematic, which would put invented streets under real photo
  locations. `NoBasemapSurface` moved to commonMain for that.
- **iOS:** the no-map surface, always (no Compose UI ships there). **Web:** not reached; it has its
  own map stack.
- **Demo:** `./gradlew :ui-map-maplibre:runPhotoSceneDemo` opens the scene beside a scrolling list of
  ~400 fake photos over the bundled Firenze demo, with three photos off the tiles (Pisa, Rome, and one
  with no coordinate) to exercise the edge marker and the no-circle case. No Control, relay or user
  data; its data dir is under `build/`. Needs a GPU-backed window (§6.1).

**Verified (cloud, no GPU):** the geometry, binning, weighting and style (`PhotoMarkerGeometryTest`,
`PhotoHeatmapTest`); the overlay's placement, its tap and that walking the current photo never calls a
pan, through Compose UI tests (`PhotoPlacesBasemapTest`); the no-map fallback; `:ui-map` compiles for
Android and the demo compiles.

⚠⚠ **Not verified: nothing has been seen drawing.** No heat map has rendered on any device: the
desktop needs a GPU (Skiko refuses `llvmpipe`) and there was no Android emulator. Owed before PM-2:
run the demo on a Mac and look at the heat layer, the circle tracking a scroll, the edge marker and
its tap; the Android smoke gate (House Rule 8), though no app composes the scene yet; the iOS lane
compile (macOS only). Also unseen: whether the circle visibly trails the map during a fast pan (the
overlay reads `MapState.cameraPosition`, which trails the engine's own frames, §7 of
`desktop-basemap-renderer.md`), and how the heat style performs with a large library.
- **Review fixes (2026-12-15, verified on a Mac):** the edge marker's box was unsized, so its arrow
  was drawn under the thumbnail and the marker sat 14 dp off its placement. Seen on screen with no
  arrow; now sized, with a test on its bounds. The Android tile KDoc claimed a coverage check it does
  not make (it uses an installed region as is, like the heroes). ⚠ Known limit: the opening frame
  uses plain min/max longitude, so a library spanning the antimeridian opens near zoom 1 over the
  wrong side of the world; the marker itself wraps correctly.

### 6.3 PM-3, the list follows the map, as built (2026-12-15)

Stacked on PM-1 and PM-2. The scene from §6.2 replaces PM-2's placeholder on desktop.

**The list follows the visible area (PM-D7).**

- **The scene reports the user's view.** `PhotoPlacesBasemap(…, opening, onVisibleArea, streamAfterGesture)`.
  The renderer marks a `PhotoMapGestureLatch` on a drag, a scroll, a double-click, a pinch, a trackpad pan
  or the edge marker's tap. Once the camera rests for 300 ms after one of those, it reports the camera, and
  `photoMapVisibleArea` turns it into a `PhotoMapArea` with the marker's own projection. ⚠⚠ The opening
  camera, and anything the engine does to the camera before the user acts, is never reported. A single
  click is not a move. ⚠⚠ **Input alone is not a move either** (review fix): the latch also needs the
  settled camera to differ from the last one seen before the input (`onCameraSeen`), so a click's
  jitter or a double click on the chrome within the settle time cannot report the opening camera and
  stream where the library is. The renderer wiring itself (`trackUserMoves`, the `snapshotFlow`) needs a
  GPU and is untested; the latch's rules are (`PhotoMapViewportTest`). ⚠ Keyboard moves are not seen, so they neither narrow the list nor stream.
- **The filter is Photos shared logic, pure:** `PlacesMapArea` (E7) and `placesInArea`. ⚠⚠ Across the
  antimeridian `west > east`, and `contains` takes the span from west eastwards. A plain range test would
  hand back the rest of the world. A `null` area is *Show all*.
- **The view model** (`onVisibleArea`, `showAll`) re-lists from the one read (PM-D8) and keeps the area
  across a retried read. ⚠⚠ **PM-D5 holds by construction:** a new area changes `items` and `current`, never
  `points` (the same instance) or `opening`, the only two things the map reopens on (what a later read
  may do to them: §6.6).
- **The screen:** the bar says "N photos of M in this area" while following, with *Show all*. An empty area
  says "No photos in this part of the map", never "none of your photos has a location". A *change* of area
  scrolls the list to the top: the list moves, the map does not. ⚠ Only a change: coming back from the
  viewer keeps the list's place (review fix; it had jumped to the top, and the circle with it).
- **Show all** widens the list and bumps `opening`, which reopens the map at the library's extent, on
  installed data, with any stream detached. That is PM-D7's "resets the camera", and it is a tap.

**The opening camera (§5).** Desktop looks up the installed region covering the **centre of the library's
extent** (`PlacesMapTiles.installedRegionFor`, over `RegionTerminus.renderableRegionPathFor` with
`requireCovering`, staged under `photos/map-regions`; since 2026-12-24 read in place through Control instead,
`installedStreamFor`, `maps-region-delivery.md` §7.2). Nothing leaves the device for it. ⚠ Only a covering
region is staged: without `requireCovering` the terminus stages the first installed region, possibly
gigabytes, which the renderer then refuses (review fix). The map is composed only once that answer is in,
so it opens once. With no region there is nothing to draw: no world overview ships (§2). The map says
"Map not available", plus "No map is downloaded for where these photos were taken. Download the region in
Control to see them on the map."
- ⚠ **A library inside the bundled demo (Florence) still draws it**, with the card above (true: no region
  is downloaded). That map can be moved, and then streams like any other. Elsewhere:
- ⚠ **A blank map cannot be moved, so it never streams.** With no installed region and outside the demo,
  the surface is `NoBasemapSurface`, which has no camera. A Photos-only user with no regions sees no map until they
  download one. Streaming for that user would need a live map with no basemap (heat only) to pan. Not
  built: it is a new render path nobody could watch draw here.

**Stream only after a gesture (§5).** ⚠⚠ **The switch was possible without the opening camera streaming.**
`rememberMapState` (maplibre-compose 0.20.0) keeps one `MapState` per runtime and applies a new base style
with `updateBaseStyle`. The camera stays where it is, and `initialCameraPosition` is read only at creation.
So `PhotoLiveMap` (desktop) works like this:
1. It opens on `DesktopPhotoMapTiles.opening`: `resolveLiveTiles` with `streamSource = null` as a constant.
2. It hands the renderer a `PhotoMapEvents` (identity-compared, like the marker) whose `onUserCamera`
   reports the area. Where the opening archive has no data at the view's centre (`covers`, from the
   `.pmtiles` header), it asks `PhotoStreamGate`.
3. The gate asks the app's `PhotoMapStreamProvider` with **the view's centre**. In Photos that is
   `RegionTerminus.renderableStream`, so the catalog region is resolved locally and the proxy's
   `streamRegionRange` serves it. `streamCovers` refuses the catalog's fallback region. Then the gate
   changes only the tile URL. The scene object and the mounted map are unchanged, so MapLibre swaps the
   style and fetches the user's view.
4. One stream per opening (§2's one archive per map). A provider with nothing there leaves the gate open
   for the next move. ⚠ *Amended 2026-12-26 (§6.7):* one archive **at a time**; a move off an attached
   regional stream asks again, so the whole-world region replaces it. *Show all* or a new extent re-keys the whole thing: a fresh opening, unstreamed.
- ⚠ Once streamed, the installed region's own area draws from the stream's region if that covers it, else
  blank: one archive per map.
- **Wiring:** `:ui-map`, `:map-region-app` and the map-region modules in `:photos-shared-ui`'s **desktopMain
  only**, so the Android APK carries no map engine until PM-4 (§6.4 moved them to commonMain). The map-region client is registered in the
  desktop `platformSchemaConfigs` (Control hosts the proxy; there is no per-app allowlist, as Fit's comment
  records). `:photos-desktop` adds `:ui-map`, `runtimeOnly(:ui-map-maplibre)` on macOS, `LocalBasemapWindow`,
  the `eawt` export for pinch, and `-Dtenshu.appId=photos-dev` so a dev run's tile cache is Photos' own
  (on Windows too since 2026-12-19, when the id learned `\` and `.exe`: `desktop-basemap-renderer.md` §7).
  Android's `PlacesMapScene` was still the placeholder (unreachable: no tile there) until PM-4 (§6.4).

**Tests.** `:ui-map`:
- `PhotoMapViewportTest` (5): the area's corners agree with the marker projection, the antimeridian,
  a world-wide view, Mercator clamping, and the latch refusing every camera until the user acts.
- `PhotoMapStreamAfterGestureTest` (8): a recording provider and a recording stream source see **no
  request and no byte** before a gesture. A move inside the installed region reports the area and streams
  nothing. A move off it asks once, with the user's centre, and swaps the URL on **the same scene**. One
  stream per opening. *Show all* reopens unstreamed. A provider with nothing there. The desktop opening
  never calls `streamTilesUrl`. `covers` reads the header. A stream that misses the point is refused.
- `PhotoPlacesBasemapTest`'s source guard now reads: Android and iOS never stream, the desktop opening
  passes `streamSource = null`, and `.streamFor(` has one call site, in the gate.

Photos:
- `PlacesMapTest` (+9): inside and outside, both sides of the antimeridian and not the world, edges,
  `null` area, no coordinate, a move keeping `points` and `opening`, *Show all*, the empty-area copy,
  an area set before the read lands.
- `PlacesMapScreenTest` (+2, 1 changed): the list follows what the map reports, the slot sees the same
  points and opening until *Show all* bumps it. With no region the map says so and never asks for a stream.

Each rule was removed once and its test went red: the antimeridian test (both copies), *Show all*'s
reopen and widen, the points list following the area, the opening asking the provider, streaming where
installed data covers, more than one stream, a remount on the swap, the latch, and a stream source on the
opening. The `null` area could not be removed without a compile error.

**Review fixes (2026-12-15).** The latch's input-without-a-move rule, the list keeping its place on the
way back, a covering-only region stage, and the stream gate bounded at three failed attempts per opening
(each is a catalog and a header read through Control) and keeping a move made while an attempt is in
flight. Each has a test that went red with its fix removed, except the covering-only stage, which has
no terminus harness to test it in.

**Not verified.** ⚠⚠ Nothing here has been seen drawing. The cloud has no GPU and Skiko refuses `llvmpipe`
(§6.1). Specifically unseen:
- MapLibre swapping the style mid-session with the camera held.
- The 300 ms settle feeling right.
- A real gesture tripping the latch on a Mac trackpad, a mouse or the Linux renderer.
- The double-click guess (`doubleTapTimeoutMillis`).
- A real Control with a real installed or streamed region.

The iOS lane, the Android smoke gate (House Rule 8: `:ui-map`'s and Photos' `androidMain` changed) and a
packaged macOS build (signing of the MapLibre natives in Photos for the first time) are owed locally.

### 6.4 PM-4, the places map on Android phones, as built (2026-12-15)

Stacked on PM-3. ⚠⚠ **Written in a Linux container with no emulator and no GPU: nothing here has been seen
drawing.** What is verified is below, under *Tests*.

**The question PM-4 had to answer first: can Android swap the style without losing the camera?** Yes,
by reading the library, not by running it. Since maplibre-compose 0.15 Android draws through the same
`maplibre-native-ffi` runtime as the desktop: in 0.20.0 both platforms compile `maplibreNativeMain`, and
`rememberMapState` is common code that keeps one `MapState` per runtime (`rememberSaveable(runtime)`) and
applies a new base style with `updateBaseStyle` in a `SideEffect`, reading `initialCameraPosition` only at
creation. That is the code path PM-3 relies on for the desktop. ⚠ The same reading says
`MapRuntimeOptions.resourceProvider` exists on Android too, which is what made a real stream possible
rather than the heroes' sparse file.

**One session, two renderers.** PM-3's `PhotoLiveMap`, `PhotoStreamGate`, `PhotoMapTiles`, `PhotoMarker` and
`PhotoMapEvents` moved from `:ui-map` desktopMain to commonMain (`PhotoLiveMap.kt`), unchanged but for the
scene type: the renderer is handed a common `PhotoMapScene` (heat, initial camera, marker, events, compared by
identity), which the desktop maps onto `DesktopBasemapScene.Photos` once per scene. The pointer rules
(`trackPhotoMapUserMoves`) and the settle reporting (`ReportPhotoMapUserMoves`, 300 ms) moved out of the
desktop renderer into the same file, and both renderers call them. So the §5 rules are one implementation:
`PhotoMapStreamAfterGestureTest` now drives the session Android uses.

**Android's renderer** (`PhotoPlacesBasemap.android.kt`):
- **Opening:** `AndroidPhotoMapTiles.opening` uses the installed region only when its header covers the
  points (the desktop's rule; before PM-4 Android used any installed region as is), else the bundled demo
  when it covers them, else "Map not available". ⚠⚠ Never a stream, never `buildStreamedPartial`.
- **Moves:** the box around `MaplibreMap` carries `trackPhotoMapUserMoves`: a pointer that travels past the
  touch slop while down (a drag, or a pinch's fingers), a second press within the double-tap timeout, or a
  scroll marks the latch; a single tap does not, ⚠ nor a finger's tap with a few pixels of jitter, which a
  phone almost always delivers. The edge marker's tap marks it before it pans. A camera is reported only
  once it has rested 300 ms **and** differs from the last camera seen before the input by more than float
  error (1e-7°, 1e-3 zoom): the engine may hand the opening camera back off by that much (PM-3's review
  rule, the same latch).
- **Stream:** after such a move, where the opening archive has no data at the view's centre, the gate asks
  Photos' provider (`RegionTerminus.renderableStream` for the view's centre), refuses a stream whose header
  misses the point, and hands back `pmtiles://tenshu-region://<key>/archive.pmtiles`. The engine reads that
  through `PhotoMapStreams`, a `MapResourceProvider` on the photo map's own runtime (`PhotoMapRuntime`, its
  ambient cache at `cacheDir/photo-map/maplibre-cache.db`), which serves only that scheme and reads each
  range through Control's `streamRegionRange` in proxy-sized reads (`RegionStreamUrls`, jvmMain). One stream
  per opening, at most three empty attempts, *Show all* reopens unstreamed: all the gate's, unchanged.
  - ⚠ **Not the heroes' path.** `buildStreamedPartial` prefetches the ranges a static camera reads before the
    map opens; for this map that camera is the library's extent. The provider fetches only what the engine
    asks for, and the engine is pointed at it only after the move. Panning further streams further, as on
    the desktop (T-MR-03).
  - ⚠ The desktop keeps its own copy of the provider (`RegionStreamResources` in `:ui-map-maplibre`): that
    module is Java 25 bytecode and `:ui-map` cannot depend on it. Same scheme, same read size.
- **Rotation.** ⚠ Turning a phone usually crosses 600 dp, which composes the map in the other layout: a
  fresh map at its **opening** camera, unstreamed, with a fresh latch. A list left on the old area would
  then name an area the map no longer shows, so a switch of layout while following is *Show all*
  (`switchingLayoutWhileFollowingShowsAll`). A recreation that keeps the layout keeps the user's camera:
  the tiles seam is equal by its region path, so the map's saveable key survives (a fresh seam by
  identity lost it). A desktop window resized across 600 dp behaves the same way.

**The phone layout** (`PlacesMapScreen`, shared): chosen by width, not platform (`placesMapLayoutFor`): under
600 dp the map takes the top and the list sits in a sheet resting at 45% of the height; wider (a phone on
its side, a tablet, a desktop window) the PM-2 layout.
- ⚠⚠ **Only the handle and the header drag the sheet; the photographs scroll inside it**, as in Google's
  (2026-12-19, found on a phone). It was Material's `BottomSheetScaffold`, which takes the list's first
  upward scroll to raise the sheet: one swipe covered the whole map. Nested scrolling gives the sheet the
  scroll before anything between it and the list, so the sheet is drawn in `MapOverSheet` instead: a
  `draggable` on the handle, snapping to rest or raised. Its height is the space below its top edge, so the
  list's last rows are never below the screen. Pinned by
  `aSwipeOnThePhotosScrollsThemAndLeavesTheSheet_theHandleRaisesIt`.
  ⚠ The handle also carries a *Show more photos* / *Show more of the map* accessibility action, so
  TalkBack and switch access can move the sheet without a drag, as they could Material's. A new grab
  cancels a snap still running.
- ⚠⚠ The map is laid out **above the resting sheet** (down to it, plus the sheet's 28 dp corner), so the
  area it reports is the part the user can see. A map drawn under the sheet would narrow the list to places
  hidden behind it. Dragging the sheet covers the map; it never resizes it or moves its camera.
- The sheet's header names the day the circle's photograph was taken (`currentDayAt`, the day header it sits
  under), as Google's sheet does, and the list's count. The bar keeps the title, the "N photos of M in this
  area" line and *Show all*.
- The circle's thumbnail and the list's position are remembered above the layout switch, so turning the
  phone keeps both.
- The view model, the filter and the copy are PM-2/PM-3's, unchanged.

**Wiring.** `:ui-map`, `:map-region-app` and the map-region modules moved to `:photos-shared-ui`'s
commonMain (the module has no iOS target), and `PlacesMapScene` and `TerminusPlacesMapTiles` with them: one
scene for both platforms, the PM-2 placeholder deleted. Android registers the map-region client in
`platformSchemaConfigs` and binds `PlacesMapTiles` over `RegionTerminus` with a `JvmRegionBundleStager` in
`filesDir/map-regions`, as Fit does. `placesMapHere` is `true` on Android. The manifest strips MapLibre's
merged `ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION`, as Maps does; `INTERNET` was already stripped.

**Threat model.** §8.18 amended in the same change (House Rule 2): Photos is the fourth Android `:ui-map`
consumer, and the paragraph states the real guarantee and the residual of §5.

**Tests.** `:ui-map`:
- `PhotoMapUserMovesTest` (8, new): a drag, a pinch and a double tap mark the latch, a single tap does not
  (touch input); the engine settling with no input reports nothing; input that leaves the camera where it
  was reports nothing; a move reports once it has settled, with the map's size, and not before.
- `RegionStreamUrlsTest` (5, new): the URL is the private scheme and names no host, two region ids never
  share one, only the scheme is served, a range is read in proxy-sized reads, past the end is empty.
- `PhotoMapStreamAfterGestureTest` (9): unchanged rules, now against the common session.
- `PhotoPlacesBasemapTest`'s source guard: no platform calls `buildStreamedPartial` or `.streamFor(`; the
  only `.streamFor(` and the only `tiles.stream(` are in `PhotoStreamGate`; Android's opening names no
  stream and its stream URL is minted only in the tile seam's `stream`.

Photos:
- `PlacesMapTest` (+2): the layout threshold; the sheet header's day.
- `PlacesMapScreenTest` (+3): on a 400 × 800 dp screen the map ends where the sheet's list starts, the
  sheet's scroll moves the circle and its header's day while the points stay the same instance; a wide
  screen has no sheet; the sheet's list follows the map.

**Review fixes (local verification, 2026-12-15).** A failed opening stage (a full disk) is "Map not
available", not a crash (`anOpeningThatThrowsLeavesTheMapUnavailable`; master had caught it, the move to
the shared session had not). The touch slop and the camera tolerance above
(`aTapWithAFewPixelsOfJitterIsNotAMove`, `theOpeningCameraHandedBackByTheEngineIsNotAMove`). The layout
switch above. `covers` reads the opening archive's bounds cached by `opening` on IO, not the file on
main. `RegionStreamUrls` refuses a read with no range or over 16 MiB, which would pull a whole region
through Control (`aRequestWithNoRangeOrTooLargeIsRefusedWithoutAnyRead`). The manifest's location strip
is defensive: maplibre-compose 0.20.0's AARs declare only `INTERNET` and `ACCESS_NETWORK_STATE`. Each of
these tests went red with its fix removed.

Each rule was removed once and its test went red: the drag, double-tap and single-tap rules, the settle
delay, the latch in the reporter, the scheme check, a stream in Android's opening, the covers check and a
remount on the swap in the shared session, the map laid out under the sheet, the header's day, the width
threshold, and `currentDayAt`'s day.

**Seen on an emulator (2026-12-15, API 37 arm64, Control set up with no sync, 30 geotagged JPEGs uploaded
through Drive, no region downloaded so the opening archive is the bundled Florence demo).** Control's
received bytes were read from `dumpsys netstats` around each action:
- The phone layout draws: the map over the sheet, the heat map and the circle on the current photo, the
  sheet's header and list, *No map is downloaded…* over the map. A second `MapRuntime` in Photos works.
- Idle, a single tap on the map, and *Show all*: **0 bytes** through Control, and the list stays (or goes
  back to) the whole library.
- A drag: the list follows ("6 photos of 30 in this area") and *Show all* appears. Where the catalog has no
  region (Rome: the dev catalog offers Bayern, Berlin, Österreich, Schweiz, Firenze and Toscana), each
  settled move costs one catalog read (~3 KB) and draws nothing; after three, nothing more is asked.
- A move off the demo into Tuscany (Strada in Chianti): the Toscana stream attached through Control's
  `streamRegionRange` and its tiles drew at the user's view, **the camera held across the style swap**
  (the question this phase opened with, until now answered from the library's source only).
- ⚠ **What streaming costs, measured step by step** (a second pass, same day). The drag that attached
  Toscana and drew Tuscany at the opening zoom: **2.7 MB**. Then each double tap down to street level in
  Florence: 1.1, 1.1, 1.6, 0.5, 1.9 and 1.1 MB, about **10 MB** in all. A pan at a zoom already read
  cost nothing. So the first pass's 7 MB was the map data each zoom's screen needs, not waste: the proxy
  fetches the tile host in 256 KiB chunks (`StreamingChunkBytes`), and at about 1 MB a zoom the chunking
  adds little to what the tiles weigh. ⚠ It is the shared streamed path's cost (Maps streams the same
  way), so a cap would belong to Control's streaming, never to Photos; none is built. The D10 low-zoom
  prefetch (`prefetchLowZoom`) is not called by anything, so it is not part of these figures.
- Touches reach `trackPhotoMapUserMoves` before MapLibre's own gestures: drags and double taps counted.
- The APK: MapLibre's engine is 13.4 MB on arm64 (stored uncompressed, ~5.8 MB gzip for the download),
  9.0 MB on armeabi-v7a, 14.1 MB on x86_64. The Kotlin it adds is not measured (a debug build's dex).

**Rotation, seen on Android (2026-12-15, same emulator).** Until then turning the phone landed Photos on its
feed, the places screen and the photo viewer gone: the shell held its back stack in `remember`, which an
activity recreation drops. The stack and the rows its routes point at are now retained in the activity's
`ViewModelStore` (`PhotosNavState`, Drive's shape; `PhotosNavStateTest`). With it: the places map, dragged
until the list followed ("24 photos of 30 in this area"), turned to landscape on the places screen in the
wide layout with the list back on the whole library and no *Show all*; the viewer turned both ways on
the same photograph. ⚠ That sight is consistent with the design above but does not prove it: a places
view model lost and rebuilt would look the same. The code says it is kept (the nav entries' stores skip
their clear when the activity is destroyed for a rotation) and the saveable layout comes back, so the
switch's *Show all* runs; a rotation that keeps the layout (a tablet staying wide) and still reads
"24 photos of 30 in this area" afterwards would tell the two apart, and was not tried. ⚠ After process death Photos still opens at the feed: retained,
not saved, because a viewer route without its `List<Photo>` is an empty pager.

**Not verified, and found.**
- ✅ Fixed after this pass, and seen fixed on the emulator: an area with no photographs left the sheet
  empty, because the sheet is as tall as the screen and its centred sentence sat below the edge; the
  sentence and its *Show all* now sit at the top (`onAPhoneAnEmptyAreaSaysSoInTheRestingSheet`). And
  *No map is downloaded…* stood over streamed tiles; the map now reports when a stream attaches
  (`PhotoPlacesBasemap`'s `onStreaming`, `showsNoRegionWords`) and the words step aside until *Show all*
  reopens on installed data, or the stream fails to draw and the map says "Map not available".
  ⚠ One stream per opening: after a pan off the streamed region the map is blank there and the words
  stay away. Saying so again needs a coverage check against the stream, which Android's tiles seam
  does not make; accepted. ⚠ *Amended 2026-12-26 (§6.7):* both seams now check a stream's coverage,
  and a pan off a regional stream attaches the world instead, so the blank is gone where `global` is
  published; the words still stay away.
- Real phones (the sheet's drag against the map's pan, the 45% rest) and real GPUs.
- The iOS lane (unaffected: `photos-shared-ui` has no iOS target, and `:ui-map`'s iOS actual is unchanged;
  `iosSimulatorArm64` compiled in the local gate).

### 6.5 PM-5, videos on the map, as built (2026-12-16)

- **The reader** (`MediaMetadata.kt`, `readMovieLocation`): an MP4/MOV's coordinate from either
  place phones write it. Android (`MediaRecorder.setLocation` / `MediaMuxer.setLocation`; checked
  against a real phone's camera videos) writes `moov/udta/©xyz`: a u16 length, a u16 language, then
  ISO 6709 text, `+DD.DDDD+DDD.DDDD/`. An iPhone writes QuickTime metadata: `moov/meta` → `keys`
  names `com.apple.quicktime.location.ISO6709`, and the `ilst` item numbered by its 1-based index
  holds the text, with an altitude; ffmpeg and some editors put that `meta` under `moov/udta`, also
  read. `parseIso6709` takes degrees (padded or not), `DDMM` and `DDMMSS` (the whole-digit count says
  which) and refuses what EXIF refuses: out of range, and (0, 0).
  - ⚠ Its own `runCatching`: the outer catch answers an empty `MediaMetadata`, so a throw here would
    have cost the video its duration and size as well (pinned by a byte-corruption test).
  - ⚠ Not EXIF, so the HEIF walk never saw it: every video had landed with no coordinate.
  - ⚠ QuickTime's `meta` is a plain box, the ISO one a FullBox; both occur, and the first child is
    not always `hdlr`, so the plain reading is tried first and the FullBox one when it finds no `keys`.
  - A still's EXIF wins where a file has both (a Live Photo's video half).
- **Where it runs**: the upload's one parse (`UploadFileImplementation`, `readMediaMetadata`), which
  already wrote a video's duration and size. It writes the same two `File.CaptureLatE7/LngE7`
  scalars a photograph gets, so **no schema change, no version bump** (HR #9): the stored shape is
  unchanged, only more rows fill it. Android hands the proxy the unredacted original for a
  `content://media` video exactly as for an image (`setRequireOriginal`, `BinderTaskTransport`).
- ⚠⚠ **Not backfilled.** The coordinate is read from the bytes at upload, and nothing re-reads a
  file already in a realm (`photos-app.md` §17.4), so an existing video stays off the map until it is
  uploaded again. "Where are my videos" on an existing library is the question this will produce. A
  backfill is not impossible everywhere: the uploading device often still holds a video's bytes
  locally (the viewer's info sheet reads them), so a device-local pass over those is a possible later
  step; a device without them would have to fetch whole videos, which is why none was built.
- **The read**: `PhotosRepository.allMediaRead`, the §39 paged read with `isMedia()` for its one
  category predicate and the feed's projection (`Category`, `DurationMs` for the tile's badge). A
  member of its own, not a flag on `allPhotosRead`: Collections stays images-only (§39.2).
  `placesMapPhotos` keeps whatever carries both halves of a coordinate.
- **Drawn as a photograph is**: one heat-map point, the circle from the poster thumbnail, the list's
  tile with its duration badge, a tap opening the viewer. The count still says "photos", as albums
  holding videos already do.
- **Pinned by** `MediaMetadataTest` (Android `©xyz`; iPhone keys at index 1, 2 and 5, both `meta`
  forms; DDMM / DDMMSS; the refusals; a bad tag costing nothing else) and `PlacesMapTest`
  (`aVideoWithACoordinateIsOnTheMap_andOneWithoutIsNot`,
  `theScreenReadsPhotosAndVideos_neverTheImagesOnlyRead`).
- Not done: the 3GPP `loci` box (no phone seen writing it), and the web SDK's photo reads.

### 6.6 An open map follows the library, as built (2026-12-21)

A map opened while a just-paired phone was still syncing said *"None of your photos has a location yet"*,
and kept saying it after the photos had arrived: the library was read once, at open.

- **The signal** is `PhotosRepository.mediaRevision()`, the revision of the watch the feed's own reload and
  the edit index already tick. ⚠⚠ It opens **no observer**. `libraryChanges()` would: it observes lists that
  Collections and iOS's `libraryWatch` observe too, and two observers of one chain share a stream id. The
  promise is therefore Collections': never staler than the Library grid.
- **The view model** reads again when the revision differs from the one its last read *began* at, only while
  something collects its state (and 5 s beyond), spaced as Collections spaces its walks (5 to 30 s). Such a
  read is silent: it never shows the spinner, a failure keeps the drawn map and is tried again, and a read
  that finds the same photographs publishes nothing, because a new `points` instance is a map drawn again.
- **Still syncing** is said instead of "none" while data is being pulled and nothing with a location is
  here. ⚠ The smoothed signal starts at "no" whatever is going on, so "no" is believed once it has lasted
  1.5 s, and an empty map then says "none" only after one more read that succeeded.
- ⚠⚠ **PM-D5 under a growing library.** Until the user first *touches* the map, a library with another
  extent frames it again. After that nothing but *Show all* does; the heat map or the pins still gain every
  photograph. ⚠⚠ Each map decides this itself and the view model never bumps `opening` for it: a settled
  move is reported only after the gesture, so the view model would take the map away mid-drag.
  - MapLibre: `rememberPlacesLookup` holds the extent and the anchor its region was looked up for (a new
    lookup takes the map down), `PhotoLiveMap` the extent it is keyed on. ⚠ Both are saved: the camera is
    restored only under the key it was saved with, so coming back from the viewer needs the old anchor.
  - iPhone: the coordinator fits on a new extent until its gesture watch has fired.
  - Mac: the controller places the native view again, which fits only while the user has not moved it.
- ⚠ Until *Show all*, a photograph from outside that region is drawn over whatever tiles the open map has.

Pinned by `PlacesMapFollowsTheLibraryTest`, `PlacesMapFollowWiringTest` (the DI line and iOS's wrapper; both
default to "never told"), `PhotoMapStreamAfterGestureTest.aLibraryThatOutgrowsTheMapReopensItOnlyWhileTheUserHasNotTouchedIt`,
`PlacesLookupTest`, `ApplePlacesMapControllerTest`
and `RealRepositoryReadTest` (the revision moves for a photograph arriving).

### 6.7 A regional stream gives way to the world, as built (2026-12-26)

**Found on Windows**, the day `global` was published (`maps-region-delivery.md` §6.1): the first time the
places map opened, everything outside the downloaded region stayed black after the user moved the map;
opening and closing it a few times fixed it. ⚠ The installed Photos predated the whole-world change, so part
of what was seen is the old stream rule; the fix is on master's code.

**Cause, confirmed by test.** The gate attached one stream per opening and then stayed shut
(`PhotoStreamGate.attached` was never reset), and both tile seams answered `covers` = yes for any stream
URL. So whichever stream the **first** move off the installed region attached was the map's archive for the
rest of the opening. Where that was a **regional** stream, every later move outside it drew nothing:

- **The build that was running** (before the whole-world change) streamed the *tightest catalog box* holding
  the view's centre: a first move into a DACH region not downloaded (Austria, say) attached that region,
  and the world never followed. A later opening whose first move landed outside DACH streamed `global` and
  worked, which is the "opening it a few times fixes it".
- **Master** streams a *downloaded* region holding the centre before `global` (`streamRegionFor` step 2), and
  the region `prefer` names: a library held by one downloaded region anchors on it (`libraryAnchor` case 1).
  A first move into a second downloaded region attached that one, with the same dead end past it. And a
  catalog read with no `global` in it (a Control that could not read the new catalog, a catalog served
  stale) attaches the tightest box, as before.

**Refuted:**

- *The first gesture outrunning the anchor lookup* (the stream asked with `prefer = null`). The map is not
  composed until `rememberPlacesLookup` is `done`, and `anchorRegion` is set before `done` in the same effect;
  `PlacesLookupTest` and the screen's pending tag hold that order. Nothing can reach the gate before it.
- *A stale catalog in Control.* The proxy keeps no catalog: every `catalog()` is a fresh fetch and verify of
  `catalog.json` (`CatalogImplementation` → `HttpRegionCatalogSource`; OkHttp, no HTTP cache), so a map opened
  after the publish sees `global`. ⚠ Not ruled out: an edge cache in front of the bucket. ⚠ Found on the way:
  `StreamingRegionSource` keeps each region's catalog entry (its object path) for the life of the process, so
  after `global` is next rebuilt a long-running Control reads the old dated object until it is deleted. Not
  fixed here.
- ⚠ *Possible as well, not reproduced:* a streamed range that fails (a cold edge timing out a chunk) stays
  blank for the opening, because MapLibre never asks for it again (`maps-region-delivery.md` §7.2.2 IP-D5).
  That also clears on reopening. The `placesmap` diagnostics line `places_stream_read_failed` tells the two apart.

**Decision (option a of the bug's brief, generalised).** A map still draws one archive at a time, and the
stream is still asked only after a gesture, only where the archive drawn has nothing at the view's centre:

- **The gate asks again when the user moves off the attached stream**, not only off the opening archive. With
  `global` in the catalog the answer there is the world (`streamRegionFor` steps 1/3: no downloaded region
  holds that centre), which draws everywhere, so nothing is asked after it.
- **Both tile seams cover what a stream's header says** (`DesktopPhotoMapTiles`, `AndroidPhotoMapTiles`, from
  the header `stream` already reads), where they answered yes everywhere. An unknown header still counts as yes.
- **Bounded:** at most `MAX_STREAMS_PER_OPENING` (3) streams attach per opening, so with no `global` regional
  streams cannot follow a user across a continent; the archive already attached is never attached again;
  the three-failure bound is unchanged. ⚠ *Amended 2026-12-28 (§6.8):* only streams read from the tile host
  count, and a place with no region is counted apart from a read that failed.
- **The camera stays the user's**: the swap is the same style swap as the first attach, on the same scene
  and mounted map (PM-3).
- ⚠ **Not built: a swap back to the installed region** when the user returns into it. Once the world draws,
  the downloaded region's own ground comes from the stream (from the network, at z14) until *Show all* or
  the next opening. ⚠ Nor the anchor's own downloaded region when the library is wider: `libraryAnchor` already
  sends a library no downloaded region holds to `global`, so a first move goes to the world directly.
- ⚠ **Not changed: a view whose centre is still inside the archive.** Zooming out from the middle of the
  installed region shows black around it and asks nothing, as §5 requires (the centre rule keeps the opening
  extent from streaming on a tiny first move). Moving the centre off it streams the world.

**Privacy (§5, T-MR-03).** No new kind of request: every stream is still asked after a gesture, at the centre
of the user's settled view, where the archive drawn has nothing. What changes is how many times an opening
may ask (three streams instead of one) and that the later ones read `global`, which T-MR-03's whole-world
amendment already covers. No threat-model amendment.

**Tests** (`PhotoMapStreamAfterGestureTest`): `aMoveOffARegionalStreamAttachesTheWorldInTheSameOpening` (the
bug: red before, the world replaces Lazio on the same scene and nothing is asked after it),
`theGateAttachesAtMostAFewStreamsPerOpening`, `theGateNeverAttachesTheSameStreamTwice`, and
`anAttachedStreamCoversWhatItsHeaderSays` (the desktop seam over the real demo archive; red before).

**Maps** does not share this code: its heroes resolve one archive per scene up front (`resolveLiveTiles` over
`renderableStream`), with no gate. A hero inside a downloaded region streams that region and stays blank past
it when panned; a hero elsewhere streams `global`. Not changed here.

**Not seen:** the fixed build drawing on the maintainer's PC, and the Android swap.

### 6.8 What an attach costs, and what a failed one costs, as built (2026-12-28)

A review of §6.7 read the gate and found three ways an opening could still end on a black map until it was
reopened, none worse than before §6.7, and one test the Android seam lacked. Each was reproduced by a test
that drives `PhotoLiveMap`'s own handler before the gate changed.

**1. The streams of an opening were spent by swaps that fetch nothing.** "Never the same archive twice" only
compared with the stream attached now, so with two downloaded regions A and B, moving A → B → A → B attached
three streams, and a later move to a place outside both never attached the world.

- **What the bound protects:** how many different archives one opening may open **on the tile host** (each is
  its own header, directories and tile cache), so that regional streams cannot follow a user across a
  continent where the catalog has no `global`. That is kept: at most `MAX_STREAMS_PER_OPENING` different
  streams read from the tile host attach, and one past the bound is refused **before** its header is read.
  ⚠ Each such refusal counts as a place with no region, so `MAX_FAILED_ATTEMPTS` of them in a row end the
  opening's attaching for every stream, a downloaded region and an earlier one included
  (`streamsFromTheTileHostStayBoundedWhileDownloadedOnesStillAttach` makes two refusals, not three). The
  count stays because a refused move still costs the catalog read below.
- **What no longer counts:** a region downloaded to this device, which Control serves from disk
  (`streamRegionRange`, `maps-region-delivery.md` §6.2), and a stream attached earlier in the same opening,
  which the bound already paid for. The second is attached again without a second header read.
- **How the gate knows:** `RegionStreamHandle.onDevice`, set by `RegionTerminus.renderableStream` from the
  same installed read `streamRegionFor` chooses by, carried through `PlacesMapStream` to
  `RegionStreamSource.onDevice`. ⚠ An installed read that fails counts as nothing downloaded, as it already
  did for the choice of region: the stream is then counted, which is the safe side.
- ⚠ **Still paid on every such swap:** one catalog read through Control (`catalog()` is a fresh fetch, §6.7),
  because only the catalog says which region holds the new centre. It is paid once per settled gesture
  that leaves the archive drawn, and a refusal for the bound counts as a place with no region (below), so
  refusals alone stop being asked for after three.

**2. One budget for two different things.** A move over a place with no region (open sea, with no `global`)
and a read that failed (Control or the catalog not answering, a header that timed out) shared one count of
three, never reset. Two moves over sea and one network failure shut the world out for the opening.

- **Decision: counted apart, and an attach clears both.** Counting apart is what the reported case needs: a
  reset on success alone would not help it, since nothing attaches between the three. The reset is there
  because of item 1: now that swaps between downloaded regions are free, an opening can hold many attaches,
  and failures hours apart should not add up to a dead map.
- Each count still stops at `MAX_FAILED_ATTEMPTS` (3), so neither open sea nor a dead network repeats the
  catalog read on every move.
- **The seam contract changed to tell them apart:** `PhotoMapTiles.stream` answers null where the stream has
  no map data at the point, and **throws** where its header cannot be read; both seams swallowed the second
  into the first.
- ⚠ **Not told apart:** `RegionTerminus.renderableStream` answers null both for an empty catalog and for one
  that could not be read, so through Photos an unreachable catalog counts as a place with no region. The
  bound it meets is the same three.
- ⚠ **Not changed:** three moves in a row over places with no region still end the asking for the opening,
  and a move back to land then draws nothing. Only a catalog without `global` has such places.

**3. A move made while an attach was in flight was dropped when it succeeded.** The user could sit on black,
off the regional stream that had just attached, until their next gesture.

- The handler now tells the gate every settled move (`PhotoStreamGate.userAt`), covered or not. When an
  attempt is done the gate looks at where the user is by then:
  - **off the stream it found:** that stream is attached and the gate asks again there, in the same
    attempt, with no further gesture (the bounds above apply);
  - **back where the archive drawn has map data:** the stream it found is dropped unattached, and not
    counted. It was found for a place the user has left, and would draw nothing where they are.
- ⚠ Still one attempt at a time, and still nothing asked that a gesture did not lead to: the second ask is
  for a camera the user settled on (§5).

**4. The Android seam's coverage is tested.** `AndroidPhotoMapTilesTest` (`:ui-map` `androidHostTest`, new;
Robolectric only supplies the `Context`) reads the bundled demo archive as a stream:
`anAttachedStreamCoversWhatItsHeaderSays` (red when `covers` answers yes for any stream),
`aStreamThatMissesThePointIsRefused`, `aHeaderThatCannotBeReadThrows`.

**Privacy (§5, T-MR-03).** No new kind of request. The second ask of item 3 is at the centre of a view the
user settled on after a gesture, where the archive drawn has nothing, as every ask is. Fewer requests reach
the tile host than before for a user with downloaded regions (a stream attached earlier is not read again);
the number of archives an opening may open there is unchanged. No threat-model amendment.

**Tests** (`PhotoMapStreamAfterGestureTest`, all red before the change except the last):
`movesBetweenDownloadedRegionsDoNotSpendTheOpeningsStreams`,
`aStreamAttachedEarlierInTheOpeningIsNotCountedOrReadAgain`,
`streamsFromTheTileHostStayBoundedWhileDownloadedOnesStillAttach`,
`twoPlacesWithNoRegionAndOneFailedReadStillLeaveTheWorldAskable`,
`aHeaderThatCannotBeReadCountsAsAFailedReadNotAsNoRegion`, `anAttachClearsTheFailuresBeforeIt`,
`aMoveMadeWhileAStreamAttachesIsAnsweredWhenItHasAttached`,
`aUserBackOnTheDrawnArchiveBeforeAStreamArrivesKeepsIt`, `readsThatKeepFailingStopBeingAsked`.
`RegionTerminusInPlaceTest.aStreamSaysWhetherItsRegionIsOnTheDevice` holds the flag over a real client.

**Not seen:** any of it on a phone or a PC with real regions and the real tile host; the iOS lane only
compiles (iOS draws its own map and ignores the stream parameters).

## 7. Phases

| Phase | What | Depends on |
|---|---|---|
| **PS-1** | Search by your places (PM-D1 step 1, PM-D3). ✅ Built (§3.1); iOS lane and devices unverified. | CAP-6 |
| **PS-2** | Countries, offline (PM-D1 step 2). ✅ Built: the library (§3.2) and the Photos source (§3.2.6); iOS lane green, sizes measured, seen on an emulator (§3.2.6). | PS-1 |
| **PS-3** | Cities, offline (PM-D1 step 3). Optional; **later** (2026-12-16): built once places and countries have been used for a while. | PS-2 |
| **PM-0** | Wire MapLibre's OpenGL runtime on Linux and run the desktop map (Lima VM), then Windows; keep the platforms where it renders. ✅ Linux renders (§6.1), and its shells (Fit, Maps, Timeline, Photos) and packages carry it. ✅ Windows x64 renders with Vulkan (§6.1a), Photos' MSIX carries it; a PC without Vulkan shows the list with "Map not available". | — |
| **PM-1** | `:ui-map`: a photo scene (heat map points, one thumbnail marker, edge marker) on Android and the MapLibre desktop renderer, MapLibre only (§2). ✅ Built (§6.2); seen drawing on a Mac. | — |
| **PM-2** | The desktop places map: map and list side by side, the circle following the scroll (PM-D5, PM-D6). ✅ Built (§4.1); the PM-1 drop-in landed with PM-3 (§6.3). | PM-1 |
| **PM-3** | The list follows the visible area, *Show all*, the opening camera from installed data (PM-D7, §5); streaming only after a user gesture (renderer work). ✅ Built (§6.3), desktop only. | PM-2 |
| **PM-4** | The phone layout (Android), the map over a sheet; Android streaming that is not a first-camera prefetch. ✅ Built (§6.4); seen on an emulator, the stream swap included. | PM-3 |
| **PM-5** | Videos on the map: a video's own location read at upload, the read widened to videos (PM-D8). ✅ Built (§6.5); no backfill. | PM-2 |

## 8. Unverified

- Whether Google's list really narrows to the visible area (§1).
- Linux on real hardware with a GPU, under Wayland, and a map drawn on x86-64 or by a packaged build
  (§6.1 drew one on arm64 under X11 from `gradlew`, through a shim; the x86-64 package was run
  without a GPU and only loaded the natives). ⚠ A packaged run has hidden missing JDK modules
  before (`desktop-linux-port.md`).
- Windows beyond one AMD PC: Intel and NVIDIA drivers, arm64, and the installed MSIX against a real library
  (§6.1a).
- Whether the heat map layer actually draws on both renderers. It is plain style JSON, so it needs no
  `maplibre-compose` API, but nobody has seen it yet (§6.2).
- How many photos a real library has with coordinates, and how long the read takes at that size
  (PM-D8).
- `:country-lookup` (§3.2): any device (Android load time and memory, the iOS and APK size the
  table adds), and the first iOS framework that links it (§3.2.6). geoBoundaries CGAZ, unmeasured.
- PM-3 (§6.3): that MapLibre keeps the camera across the stream swap (the latch, the list following
  the map and the stream asks were seen on a Mac with the demo), and the Linux renderer.
- PM-4 (§6.4): all of it on a phone: the style swap, the resource-provider stream, touch reaching the
  latch, the sheet.
- §6.8: swaps between two downloaded regions, a move made during an attach, and the failure counts, with
  real regions against the real tile host on any device.
