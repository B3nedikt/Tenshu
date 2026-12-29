# Photos on iOS: finding a photo by its words

**Status:** v0.2 — design written 2026-12-19, option (a) built in the same change (§5). The choice
between (a) and (b) is the maintainer's; this doc recommends (a), and the build follows the
recommendation so it can be judged running. Undoing it is removing one module from Photos' graph.

**Scope:** Photos' search on iOS finding a photo by the words in it (Vision OCR) and by the caption
saved in its file, and the setup sheet offering *By the words in them* again on iOS.

**Not in scope:** a text switch in Photos' own iOS Settings → Models (§6), Mia's iOS graph (still no
index), any background pass.

Sibling docs: [`photos-embedded-captions.md`](photos-embedded-captions.md) CAP-D4 and §10 (Photos'
text source, which iOS left off), [`drive-content-search.md`](drive-content-search.md) §21–§24
(Drive's iOS index, Vision OCR, synced text), [`photos-feature-onboarding.md`](photos-feature-onboarding.md)
§21.4 (why the row was withdrawn on iOS).

## 1. The problem

On route 1 every app runs its own proxy graph. Only Drive's binds a `TextIndex`
(`ownedTextIndexModule`, CS3-D3), so in Photos' graph `contentSearchIfIndexedHere()` is `null` and
`filesContaining` answers `noIndex`. `PhotosSurface.search` therefore builds the view model with
`searchText = false`, and §21.4 took *By the words in them* off the iOS sheet: it turned on a search
Photos could not run.

Two halves are missing in Photos' process: an index to search, and a pass that fills it with the
words of the photos (OCR) and their file captions.

## 2. The two options

**(a) Photos binds its own text index and runs its own pass over its photos.** A second FTS5 file,
in Photos' own private container, behind Photos' existing realm custody; a document pass in
Photos' graph whose walk is narrowed to the images the caption reader claims.

**(b) Drive's index moves to the App Group and both apps read one.** One FTS5 file in the shared
container; Drive's pass fills it, Photos' graph binds a reader over it.

### 2.1 Duplicate work

- **OCR runs about once per photo per realm under either option.** The pass publishes what it reads
  to the A49 text-layer slot, and an OCR-marked content is indexed from the synced text before its
  bytes are considered (`drive-content-search.md` §24.10). Under (a), whichever of Drive and Photos
  reaches a photo first runs Vision; the other indexes the published blob. ⚠ Not when both reach it
  in the same few seconds before the mark has synced back: then both read it. The passes run only
  while their own app is in front, so that needs both apps open at once (split view on an iPad).
- **The caption reader runs twice**: one 256 KiB prefix read per photo, per app, once, then stamped
  (CAP-D4's cost, paid by each index). For 10,000 photos about 2.5 GB of local reads in each app,
  the first time, while that app is in front.
- **(b) has none of this**, but only because Photos never indexes anything: its search then finds
  only what Drive's pass read, and Drive's pass runs only while Drive is in front (CS3-D5).

### 2.2 Storage

- (a) stores the photos' words twice on a phone with both apps: in Drive's index (Drive's walk reads
  every document, photos included) and in Photos'. Photos' copy is photos only (§3 PTS-D2), so it is
  bounded by the photo text, which is small next to the photos: a caption is at most a few KB, an
  OCR read rarely more. (b) stores it once.

### 2.3 The threat model

The index is a plaintext copy of user text at rest (A47).

- **(a)** adds a second copy of the **photo part** of A47, in **Photos'** own container, under the
  rules Drive's copy already has (threat model, iOS document index note of 2026-12-05): never the
  App Group, excluded from backup (nothing is stored if the exclusion fails), behind a custody whose
  stamp names the realm by owner and shared-store epoch, erased at sign-out, by path when no graph
  is up. Photos' container already holds A40 (face templates) and the image vectors under the same
  custody, so this adds no new kind of exposure to that container. ⚠ A new parser of untrusted bytes
  runs in Photos' process: ImageIO through Vision, with Drive's caps (§23 of the content-search
  doc). Photos already decodes every photo it shows, so this is not a new decoder in that process,
  but it is a new path to it. Photos also writes A48 rows, as every device with an index does.
- **(b)** puts A47 in the shared container every first-party app's process can read, and their
  extensions too. Decision C (A4) already makes the first-party apps realm co-owners on iOS, so the
  marginal confidentiality loss is smaller than it sounds. ⚠⚠ But it is the one asset whose house
  rule is that an index is a file **one** app holds (CS3-D3), and moving it means: a writer in one
  process and a reader in another (FTS5 under WAL across processes, and the custody's clear, today an
  in-process `Mutex`, racing a reader in the other app); whose sign-out erases it (Photos' leaving the
  realm would delete Drive's index, or neither app's sign-out would); and the backup exclusion of a
  directory in a container whose other files are backed up. Each needs its own design and test.

### 2.4 What the user gets

- (a) works with Photos alone. A Photos user who never installs Drive gets text search.
- (b) needs Drive installed **and opened** before Photos' search finds anything, and finds nothing
  new until Drive is opened again. Making Photos run the pass too, to avoid that, turns (b) into two
  writers of one file, which is (a)'s duplicate work plus (b)'s cross-process risk.

## 3. Recommendation and decisions

**Recommended: (a).** It is self-sufficient, it reuses a pattern already built and tested twice
(Drive's index, Photos' own stores), and its cost is bounded and one-off. (b) saves a caption read and
some storage, and pays with the CS3-D3 rule, a cross-process writer design, and a search that depends
on another app being opened.

- **PTS-D1 — Photos owns a text index on iOS, in its own container.** `photos-private/inference/text-index.db`,
  under the same root and the same `inference/` tree as its vectors, so a failed backup exclusion
  purges it with the rest.
- **PTS-D2 — Photos' pass walks photos only.** A `DocumentWalkScope` narrows the document walk to
  the names the caption reader claims (`EmbeddedCaptionTextExtractor.handles`), so Photos' copy of
  A47 never holds a PDF's or a text file's words, and its pass never reads one. ⚠ Not a filter on
  the search: Photos' search already keeps only image names (`photoTextCandidates`).
- **PTS-D3 — One custody for every Photos store.** The text index joins Photos' existing
  `InferenceStoreCustody` (its `textIndex`), whose gate is the one the image pass, `photosLike` and
  now the document pass and `filesContaining` ask. ⚠⚠ Its `cancelPass` stops **both** runners: a
  realm change found by a search must stop a document pass before clearing the index under it. A
  pass's own check (`fromPass`) stops neither, which is safe because the two passes share one pass
  slot and never run at once.
  ⚠⚠ A model's arrival is not a realm change: a new fingerprint clears the vectors alone, so it stops
  the image pass alone (the custody's `cancelVectorPass`). Stopping both there ended a text pass
  part-way whenever *by description* and *by the words* were turned on together, and the setup
  counted the short pass as done.
- **PTS-D4 — Not tied to the on-device AI flag.** Vision's text reader and the caption reader are not
  the downloaded model, so the index is bound on every iPhone and the search asks it on every iPhone.
  ⚠ The sheet still offers the row only where on-device AI was admitted: a phone without it keeps the
  *Places* page alone (§21.4 of the onboarding doc). There the consent comes from Drive's
  *Search inside documents* screen, the one place on such a phone that writes it.
- **PTS-D5 — Started while Photos is in front, as Drive's is.** At install when the scene is already
  active, and at each foreground, through the same 30-minute `PassThrottle` (CS3-D5). Nothing wakes
  Photos to index text.
- **PTS-D6 — The feature setup counts a platform's OCR as "needs no model".** `FeatureSetup`'s
  `runsWithoutModel` now says yes to `TEXT_IN_IMAGES` wherever the graph has an OCR reader and an
  index (`ocrTextExtractors() != null`). Before, it asked only the backend registry, where Vision's
  text reader is not registered, so the sheet's yes was refused and the row read *Finish setting
  this up* (§21.4). On Android and desktop this changes nothing where the catalog lists a model for
  the capability (the model path is taken first).
  ⚠ Not iOS alone. It is true on any graph with an OCR reader and no catalog model for the
  capability: macOS Control reads with Vision too, so a setup asked there for *the words in them*
  was refused as *nothing here* and is now accepted, its consent written and its document pass
  started. Elsewhere on desktop and on Android an installed OCR model with the catalog out of reach
  no longer fails the setup as *no catalog*. Both are the same statement: what reads the text is
  here already.

## 4. What (b) would have to answer, if chosen instead

Kept so the maintainer can weigh it without re-deriving it: the cross-process clear (a file lock or
a stamp both apps read before every query), the sign-out rule (which app's leaving erases the shared
file), the backup exclusion inside the App Group, whether the extensions may read it, and a threat
model amendment moving A47's iOS copy from Drive's container to the shared one.

## 5. As built (2026-12-19)

| Piece | Where |
|---|---|
| Photos' module: the FTS5 index, Vision's image reader, the photos-only walk, the bar | `:control-shared-proxy` `iosMain/OwnedTextIndex.kt`, `photosTextIndexModule` |
| The walk's narrowing seam | `MediaLibrarySeams.kt` `controlDocumentSource(walks = …)`, `DocumentWalkScope` resolved in `ProxyModule` |
| The custody holds the index and stops both passes; teardown and sign-out take it | `OwnedInferenceStores.kt` |
| `runsWithoutModel` for a platform's OCR | `ProxyModule.kt`, the `FeatureSetup` binding |
| Installed, started at foreground, the row back on the sheet | `tenshu-sdk-ios-photos` `PhotosLocalRuntime` |
| Search asks the index | `PhotosSurface.search`, `searchText = true` on both routes |
| The not-switched-on line names a switch that exists on iOS | `PhotoSearchCopy.textOff(status, home)` |
| The in-app end-to-end probe with Vision (DEV_HARNESS) | `PhotosTextProbe`, `-photosTextProbe` in `PhotosIosApp` |

⚠ No schema or wire change and no service version moved: `filesContaining` and the pass exist on
every platform already. Threat model: the *Photos iOS text index note* of 2026-12-19.

### 5.1 Verified

- `PhotosOwnedInferenceStoresTest` (simulator, Photos' production graph): the index is Photos' own,
  under its root and never the App Group; the walk takes photos only and the OCR set reads images
  only; a new realm clears it and a sign-out with no graph erases it by path; and
  `aPhotoIsFoundByAWordInIt`: a PNG uploaded into the graph, Photos' pass, `filesContaining` finds it
  by a word, as OCR. `aRealmChange_stopsARunningDocumentPass_andItLeavesNoWords` holds a pass inside its
  read and changes the realm under it. `InferenceStoreCustodyTest`: a fingerprint change stops the
  vector pass alone, a realm change both. ⚠ With a stand-in engine: in the simulator's **test runner** Vision returns no
  observations on a page that plainly has text (`IosImageOcrTest`'s note), so a real-engine test
  there could only fail.
- ⚠ `-photosFixture` cannot show this: its library is `MockPhotosRepository`, whose text search is
  scripted. The app's own run with the real Vision is `-photosTextProbe` (DEV_HARNESS,
  `PhotosTextProbe`): the same graph over a throwaway realm, a drawn photo, Photos' pass, and
  `PhotosRepository.searchText`, what the Search tab asks; one line to the console.
  Run 2026-12-19 on the iPhone 18 Pro simulator (DebugHarness build): `pass: indexed=1 empty=0
  failed=0; search "marmalade": Available, [/receipt.png «Marmalade 12.50»]`. The photo was found by
  a word that only Vision read from its pixels.
- ⚠ **Owed: a real iPhone.** Vision on a device, the pass's memory on a large library, and the
  first-launch cost of the caption reads (§2.1) are unmeasured.

## 6. Still not true

- **No text switch in Photos' iOS Settings → Models.** The sheet turns it on; turning it off, or on
  later, is Drive's *Search inside documents* screen. The search's not-switched-on line says so.
  A Photos-only user who skipped the row has no way back in Photos: the follow-up is a text row on
  Photos' Models screen.
- **No pass in the background**, as for Drive.
- **Mia's iOS graph** still has no index.
