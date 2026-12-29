# Photos: a first-run setup that asks once and does the rest

**Status:** v0.2, design accepted by the maintainer 2026-12-17 (the sheet and mockups, §4). **OB-0 built (§11). OB-1 built (§12)**, Android 14's user-initiated job and *Waiting for Wi-Fi* included (§12.4). **OB-2 built (§14). OB-3 built: Android and desktop (§15), iOS (§16). OB-4 built (§17): pets are offered. OB-5 built on Android and desktop (§18): the *Places* page.** OB-6's design is accepted (§19); OB-6 built it on Android and desktop (§19.8), OB-6b on iOS (§19.9). **OB-7 built (§20): the owed notices; OB-7b (§25) on Linux and Windows.** **§21 (2026-12-19): Apple Maps for the places map on iOS and macOS, pre-selected on the sheet; AP-1 (iOS) built.** §13 (2026-12-18) adds a second page, *Places* (OB-D8, phases OB-5/OB-6), and the rule that the sheet starts from what the device already has (OB-D9).
**Date:** 2026-12-17
**Owner:** Benedikt
**Mockups:** [`photos-feature-onboarding-mockup.html`](photos-feature-onboarding-mockup.html) (Android sheet,
iOS list, the feed strip afterwards; open it in a browser, the switches work).
**Amends:** [`inference-service.md`](inference-service.md) IN-D3 (faces in onboarding) and IN-D10 (the only
route to a model), [`control-settings-topics.md`](control-settings-topics.md) §7 (the pets gate),
[`photos-pets.md`](photos-pets.md) §4 (PT-D2's onboarding flag),
[`../policy/in6-face-clustering-counsel-packet.md`](../policy/in6-face-clustering-counsel-packet.md) fact 4.
**Depends on:** [`photos-pets.md`](photos-pets.md) §11 (PT-5a) for the pets row only.

⚠⚠ **The design move: Photos asks, the proxy does the work.** One tap in Photos writes both consents
in the safe order, queues the download, and starts the first indexing pass. Control keeps every switch,
but as the *advanced* view. No second copy of the consent logic may live in Photos (§5).

---

## 1. The problem

Photos' smart features need three things from the user today, spread over two apps:

1. a realm switch *and* a device switch per capability (IN-D3),
2. a model download, on a different screen from the switches (IN-D10, Settings → Models),
3. then waiting for an overnight run (idle and charging, IN-D6), or finding *Index now*.

Each piece is right on its own, and together they are far more than a Google Photos user expects. The
settings-topic route (ST-1 to ST-7) only gets the user to the right page; by design it downloads,
enables and consents to nothing (ST-D4).

### 1.1 ⚠ A dead end found while designing this

On **Android and macOS**, Photos' *Open in Control* (the People line, the search note, the ST-3 offer card)
lands on Control's feature page, `ModelFeatureScreen`. That page has the device switches and **no
Download button**. After switching on, nothing indexes until the user goes back to the Models list and
downloads. `ModelSetup.forPeople`'s comment and [`control-settings-topics.md`](control-settings-topics.md)
§6 both say the page offers the model. iOS avoided this (*no model* opens the Models list, §14 there).
OB-0 (§9) fixes it.

## 2. What exists and is reused

| Piece | Where | Reused as |
|---|---|---|
| Consent pair and write order (realm yes, then device yes; off clears device first) | `ModelsViewModel.setRealmConsent` / `writeRealmConsent` | Moved into the proxy op (§5) |
| Per-platform model choice, shared detector | `ModelsViewModel`, catalog | Same |
| Downloads | `DefaultModelDownloader` (Android, desktop: in-process, no network rule, no cancel, lost when the process dies); `BackgroundModelDownloader` (iOS: journalled, `allowsCellular`) | Android and desktop get the iOS shape (§6) |
| *Index now* bar and its pass | `StartMediaIndexPass`, `ManualIndexWorker` (Android, notification + Stop), `BGContinuedProcessingTask` (iOS 26+) | The first pass after a download |
| New arrivals and the backlog | `MediaIndexRunner`, IN-D6 / IN-D6a | Unchanged; they take over after the first pass |
| One-time offer card above the feed | `FeatureOfferCard`, `FeatureOfferState`, `PhotosPreferences.FeatureOfferAnswered` | Replaced by the sheet (§4); the answered flag carries over |
| Backup selection | `BackupPreferences` (shared, Drive's drain reads it), Photos Settings | Written by the sheet's Back up row |

## 3. Every choice Photos has, and its default

**On already, no switch, no download:** date sections and the scrubber, search by country (offline), search
by place (Timeline's places), captions typed in Photos, the About sheet's camera details, skipping
duplicates at upload.

**Off by default:**

| Choice | Capability or preference | Download (Android, desktop / iPhone) | In the sheet |
|---|---|---|---|
| Back up this device's photos | `BackupPreferences` (+ videos) | none | Yes |
| By what's in them | `SEMANTIC_IMAGE_SEARCH` | ~380 MB / ~740 MB | Yes |
| By the words in them | `TEXT_IN_DOCUMENTS` (+ `TEXT_IN_IMAGES` where OCR is a model) | ~14 MB PP-OCR / none (Vision) | Yes |
| People | `FACE_CLUSTERING` | ~100 MB / ~130 MB | Yes (OB-D4) |
| Pets | `PET_RECOGNITION` | ~120 MB / ~100 MB | Yes, since OB-4 (OB-D5) |
| Tagging, query planning, speech | not offerable (no backend or vocabulary) | — | No |

⚠⚠ **"By the words in them" is the documents switch.** Photos' text-in-photos search and its search of
captions saved inside files both read the **document** index (`PhotoSearchCopy.textOff`), so with *Search
inside documents* off neither works. The switch also indexes every Drive document and syncs the amounts
found there (A48). OB-D3 says so in the row.

## 4. The sheet

One screen, shown once, the first time the feed was read and `FeatureOfferAnswered` is unset, with photos
or without (§24).

**Android:** a full-screen sheet, Material switches. Title *Set up Photos*, one line *Everything runs on
this phone. You can change it later in Settings.* Two groups, *Back up* and *Find your photos*, each row an
icon, a name, one line of what it means plus its size, and a switch. Below, *Also use mobile data* whose
line is the running total (*"494 MB to download, waits for Wi-Fi"*). *Skip* (text) and *Continue* (filled)
bottom right.

**iOS:** an inset grouped list, the same rows and copy, *Continue* as a full-width button and *Not now*
under it. Sizes come from the iPhone catalog.

**Rules (pinned by tests):**

- Every switch starts **off**. Skip carries the same weight as Continue. No copy argues for a feature.
- Each row states its **size** from the catalog for this platform. A capability without a size, or not
  offerable, gets no row (as `FeatureOffer` today).
- The People row says where face data lives and that turning it off deletes it: *Face data stays on this
  phone; only names sync. Off deletes it.*
- *Videos too* turns *Back up* on; turning *Back up* off turns videos off.
- *Also use mobile data* (OB-D2) is on phones and tablets only, off by default, and applies to this setup
  only.
- Continue with nothing on is the same as Skip. Either sets `FeatureOfferAnswered`.

**Afterwards: the strip.** Above the feed, one quiet strip per running piece: *Getting search ready · 120 of
380 MB · Waiting for Wi-Fi · Use mobile data*, then *Finding people · 1,240 of 8,500 photos · Pause*. It goes
when the work is done. Pause is IN-D6's visible switch.

**Photos Settings → On-device recognition** (*Features* until §22)**:** the same rows as the sheet, as the everyday place to change them. Each row
opens the existing topic for "more" (Control on Android and macOS, Photos' own Models on iOS). Control's
Models screen remains the advanced view: other devices, deleting models, diagnostics.

**Other devices.** Consent's realm half is shared, its device half is not. On a second device the sheet
shows rows already on in the realm as *On for your other devices. Turn on here too?*, still unticked.

### 4.1 References (other apps)

The combination (optional on-device AI, each with a large download, behind consent) is mostly ours; each
half has precedents. From memory, not re-checked against current builds:

- **Ente Photos**: end-to-end encrypted, on-device search and faces, opt-in with a consent screen, then the
  models download and indexing progress shows. ⚠ It uses one switch for all of it, which IN-D3 rejects; we
  keep one row per feature.
- **Google Photos backup setup**: the *back up, plus mobile data* shape every user knows.
- **Google Translate offline languages, Firefox translations**: the size on the row, Wi-Fi by default,
  progress where the feature is used.
- **Apple Intelligence, Siri voices**: a short setup, then a quiet *Preparing…* where the feature lives.
- **Immich**: runs its models on the user's server, so it never faces the download question on the phone.

## 5. The operation: `setUpFeatures`

One proxy operation in the inference service, called by Photos on Continue:

```
setUpFeatures(capabilities: List<InferenceCapability>, allowsCellular: Boolean): SetupTicket
setupProgress(): Flow<SetupProgress>   // per capability: Queued, WaitingForWifi, Downloading(b, total),
                                       // Indexing(done, total), Paused, Done, Failed(reason)
```

For each capability, in order:

1. Refuse anything not `offerableInOnboarding` (the op guards itself, OB-D6).
2. Write the realm yes, then this device's yes, the order `ModelsViewModel` uses today. The view model
   then calls this same code; there is one implementation.
3. Pick this platform's models for it, including the shared detector, and queue them on the durable
   downloader (§6) with `allowsCellular`.
4. When the last model for the capability is installed, start **one** pass under the *Index now* bar
   (battery not low), with its notification and Pause. Afterwards IN-D6a (new arrivals) and IN-D6
   (overnight backlog) take over.

The Back up row is not part of the op: it writes `BackupPreferences`, which Photos already owns.

**Older Control.** When Control does not know the op (schema skew), Photos falls back to today's topic
route for the ticked rows and says so in the strip.

**iOS.** The proxy runs in Photos (route 1), so the same op runs in-process; nothing iOS-specific beyond
the SwiftUI sheet.

## 6. Downloads that survive, and the mobile-data choice

Android and desktop get the iOS downloader's shape: journalled (resumes after the process dies), a
network rule (Wi-Fi unless `allowsCellular`), and cancel. On Android that is a WorkManager job with an
unmetered constraint. A download waiting for Wi-Fi can switch to mobile data from the strip and **keep
what it already fetched** (today Control's iOS screen restarts it, `CELLULAR_NEEDS_A_NEW_START`). iOS Low
Data Mode wins even with the box ticked. Desktop has no network choice and never shows the box.

## 7. Decisions

- **OB-D1 — Photos asks; the proxy acts.** The sheet's Continue is the user's yes. One op performs it (§5).
- **OB-D2 — Mobile data is a checkbox, off by default**, per setup, never a lasting setting. A waiting
  download may switch without losing its bytes.
- **OB-D3 — "By the words in them" turns on the documents switch and says so in the row** (*"Also makes
  Drive documents searchable"*). A photos-only text capability (its own consent pair, a version bump and a
  migration) is the alternative, built only if users trip over the wording.
- **OB-D4 — Faces are offered, unticked.** Asking is not defaulting, the argument the maintainer applied to
  pets on 2026-11-22. The row states custody and deletion. Amends IN-D3's *"never offered in onboarding"*,
  the threat model's A40, and counsel packet fact 4, all in OB-3's PR. ⚖️ The maintainer is counsel here.
- **OB-D5 — Pets are offered once PT-5a has shipped** and passed its local device check (M7's second half
  runs in that check). ⭐ **The cross-day re-measurement of PT-D11's 0.85 cut is dropped (maintainer,
  2026-12-17):** 0.85 is close to what comparable apps do, PT-5a's question covers what it leaves out, and
  the number changes if real users report wrong merges. This replaces gate 2 of
  `control-settings-topics.md` §7. ⭐ **Amended again 2026-12-18 (maintainer): pets ship in OB-4 before M7's second half runs.** Its local run follows; if it moves 0.65 / 0.05, only `PetCandidateRules.BestGuess` changes.
- **OB-D6 — The op guards itself.** App permissions are declared but not enforced
  (`core-semantic-permissions.md`), so: only `offerableInOnboarding` capabilities, the caller in front where
  the platform can tell (as T-C-22), and Control always posts *"Photos turned on People on this device ·
  Turn off"*. The threat model gets an entry beside T-C-22 in OB-2's PR.
- **OB-D7 — IN-D10 is amended**, from *"Settings → Models is the only route to a model"* to *"a model
  arrives only after the user's yes on a screen that states its size"*. ST-D4 is unchanged: a topic still
  only opens a page.

## 8. Costs

- The op and its progress stream: inference service version +1 with its `SchemaMigration` step, baseline,
  iOS pin (House Rule 9), Photos' `BundledAppManifestSource` entries. ⚠ PT-5a bumps the same service; the
  second to merge rebases its step.
- The durable downloader on Android and desktop (§6).
- The install hook that starts the first pass. Today nothing does.
- Photos UI: the sheet, the strip, Settings → Features, Compose and SwiftUI.
- Docs: IN-D3, IN-D10, A40, the T-C-22 neighbour, counsel fact 4, `control-settings-topics.md` §7.

## 9. Phases

| Phase | What | Gate |
|---|---|---|
| **OB-0** ✅ | Control's feature page gets **Turn on and download** (§1.1); fix the `ModelSetup` comment and `control-settings-topics.md` §6 | smoke + device |
| **OB-1** | Durable, network-aware, cancellable downloader on Android and desktop; switch to mobile data without restart | unit + device (kill mid-download) |
| **OB-2** ✅ | `setUpFeatures` + `setupProgress` (built as `featureSetups`, §14), the consent writer moved into the proxy, install hook → first pass; threat-model entry | gate + iOS lane |
| **OB-3a** ✅ | Photos sheet, strip, Settings → Features on Android and desktop; faces offerable (OB-D4 amendments); OB-D9 (§15) | gate, smoke |
| **OB-3b** ✅ | The same on iOS (SwiftUI), §16 | gate, `ios-smoke.sh photos`, device (⚠ owed) |
| **OB-4** ✅ | Pets row: flip `PET_RECOGNITION.offerableInOnboarding`, §17 | PT-5a merged; its device check follows (OB-D5) |
| **OB-7** ✅ | The notices owed: macOS says a setup (OB-D6), Android's download notification gets progress and *Stop* (§12.5), §20 | gate, smoke, tray `swiftc` |
| **OB-7b** ✅ | Linux and Windows say a setup too (OB-D6), §25 | gate; Windows agent unbuilt here (§25.3) |

OB-0 ships on its own. OB-1 and OB-2 can run in parallel. OB-3 needs OB-2. OB-5 and OB-6 are §13.4.

## 10. Open questions

1. **Backup on Android** needs the media permission and a folder choice. Proposed: the row asks for the
   permission on Continue and selects the camera folders; *Settings → Backup* has the rest.
2. **When the sheet appears for an existing user** after the update: once, if `FeatureOfferAnswered` is
   unset, with already-on features shown as on. ⭐ Settled by OB-D9 (§13.3): not at all if every row is already on.
3. **Battery line.** §7 of `control-settings-topics.md` asks rows to state the first pass's battery cost.
   Proposed: none per row; the strip's Pause and *faster while charging* say it where it happens.

## 11. OB-0 — as built (2026-12-17)

Control's feature page (`ModelFeatureScreen`, Android and desktop) now offers the download itself:

- **Off here, models missing:** *Turn on and download · 117 MB*, under the description. One press runs
  `ModelsViewModel.turnOnAndDownload`: the existing `turnOn` (realm, then device, prerequisite first),
  then `downloadFor`, which presses *Download* on each missing model. The repository queues them one at
  a time. A feature with a prerequisite asks first, as the switch does.
- **On here, models missing:** *Download · 88 MB*, with *"nothing happens on this device until it's
  downloaded"*.
- **Fetching:** each of the feature's models being fetched, pressed or queued is a row with its
  progress, worded as on the Models list.
- **Which models:** `ModelsUiState.modelsFor(capability)`, read from the catalog's `serves`, so the
  shared detector counts for pets and faces alike. ⚠ Before the catalog was read nothing is offered,
  and the page asks for a read on open (`refresh()` from the screen; the feature view model itself
  still reads nothing, `openingReadsAgainAndTheFeatureScreensInstanceTakesNoModelNews`).
- **What the page says:** a refused download (no space, not connected, store owned elsewhere, busy)
  gets the Models list's own sentence, from the one `downloadMessageText`. A download pressed **on
  this page** that fails later is said here too: the page's view model hears only the failures of the
  models it pressed (`newsBetween(…, failuresOf =)`), so one the Models list started is still said there
  alone (`aFeaturePagesOwnDownloadThatFailsIsSaidThere`, `aRefusedDownloadIsSaidOnThePage`).
- ⚠ **Not said yet:** a feature whose only missing model was answered *unsuitable* or *stopped loading*
  on this device offers no button, rightly, and says nothing about why. OB-3's sheet has to word it.
- ⚠ **Not changed:** the download's network rule (Android and desktop still download on any network
  until OB-1), and iOS, whose SwiftUI feature page is reached only from the Models list, which holds
  the download.

**Verified:** `ModelFeatureSetupTest` (6), three `ModelsViewModelTest` cases and the page's refusal
test; deleting the download from `turnOnAndDownload`, the page's refusal words or the page's own-press
record each turns its test red. Android smoke gate passed.

## 12. OB-1 — as built (2026-12-18)

Android and desktop now download through iOS's journalled `BackgroundModelDownloader`, over a
transport of their own, and the in-process `DefaultModelDownloader` is no longer bound there.

### 12.1 The transport

- **One fetch for both platforms**, `ModelTransferRunner`: ktor, streamed into
  `<artifact>.partial` in `inference/downloads/`, resumed with `Range: bytes=N-`, then moved to
  `<ref>.delivered` for the downloader to hash from disk. A `200` to a ranged request starts the
  partial again; a `416` drops it. ⚠⚠ The partial is named by the **artifact**, not the ref: the
  Wi-Fi-only and the mobile-data refs of one artifact share it, which is how §6's *switch to mobile
  data and keep what was fetched* works. A cancelled ref's partial is kept for two minutes
  (`PARTIAL_GRACE_MS`) in case the other choice takes it up, then dropped.
- **Retries**, `ModelTransferAttempts`: a dropped connection, a `5xx`, `408` or `429` is tried
  again, at most eight times; anything else is reported at once. A cancel makes any report still
  on its way not stand.
- **Android**, `WorkManagerModelTransferPort` + `ModelTransferWorker`: one unique WorkManager job per
  ref (`KEEP`), constrained `UNMETERED` for Wi-Fi only and `CONNECTED` with mobile data. ⚠⚠ The
  constraint **is** the Wi-Fi rule: WorkManager neither starts nor keeps the job on a network it
  does not allow, and a job stopped that way (or by the OS's time limit) resumes from its partial.
  While a job runs it holds `MODEL_DOWNLOAD`, which keeps Control's `dataSync` service up
  (`control-background-work-off-fgs.md` §2). ⚠ After a kill the job is started again in the
  background, where the OS refuses that promotion: it then runs as a plain job, stopped and resumed.
- **Desktop**, `InProcessModelTransferPort`: a coroutine per ref, retried with a growing pause. No
  network choice (§6); a download ends with the process and the next launch resumes it.
- **Resume**: each platform's session start calls `resume()`, which restarts what the journal
  names and sweeps what it does not.
- **Disk**: what is still to fetch plus 64 MiB (`onnxAdditionalDiskNeed`); nothing is compiled
  after the fetch and a delivered file is moved, not copied.

### 12.2 The service (inference v10 → v11, empty step)

- `downloadModel` gains `allowsCellular` (absent is Wi-Fi only).
- `cancelModelDownload`: nothing to cancel is success.
- `modelDownloads`, rows of the new `ModelDownloadUnderWay`, **with each download's own choice**:
  a caller that joins a download must ask with it, or it is refused as the other choice.
- Four new `ModelUnavailable` reasons, so Android words what iOS already did: `notEnoughSpace`
  (message = the two figures), `notStarted`, `otherCellularChoice`, `cancelled`.

### 12.3 Control's screen

- `ControlModelsCapabilities.cancel` is on, and `cellularChoice` on Android only
  (`MODELS_CELLULAR_CHOICE`, bound by its proxy module).
- ⚠⚠ The ledger's *fetching* is still a call of its own, but a download now outlives the process:
  every read asks `modelDownloads` and **joins** each one it has no call for, with that download's
  choice. A Control killed mid-download shows the row fetching again at its first read.
- A removal under a running download of the same model ends the download first, then removes; a
  cancel the proxy did not take answers *busy*, as before.
- **Mobile data is a question, not a second button** (2026-12-21): a row has one download button. Off
  an unmetered network it opens *Use mobile data?* with *Use mobile data*, *Wait for Wi-Fi* and
  *Cancel*, naming the model and its size; title and text are Offline maps'. A second icon (signal bars) told
  nobody what it did.
- ⚠⚠ **An unknown network (`onUnmeteredNetwork == null`) does not ask and downloads on Wi-Fi only**:
  the question says *You're not on Wi-Fi*, which is not known then, and Wi-Fi only never spends mobile
  data. **No connection at all is `false`, and asks**: the signal does not tell it from mobile data.
  Either answer then says the model list can't be reached, and nothing is kept for later: a download
  reads the catalog before it is journalled — unless another download is under way, when it is queued
  like any other. ⚠ Metered Wi-Fi (a hotspot) is `false` too, and is also
  told *You're not on Wi-Fi*, as in Offline maps.
- The question closes, starting nothing, when the network changes under it or its row stops offering
  the download.
- **A download already waiting for Wi-Fi** changes its mind by *Stop* and a new press, which asks again
  while the phone is still off Wi-Fi. ⚠ An unfinished file's partial is taken up if the new download
  starts within two minutes (§12.1); a file of the model that had already finished is fetched again,
  because a cancel drops what was staged.
- ⚠ **A yes to mobile data still queues behind another model's download**, one that is waiting for
  Wi-Fi included: the row says *Starts when the other download has finished*, and it starts at once
  only if that other one is stopped.
- A feature's own page does not ask: its download is on Wi-Fi only.

### 12.4 Android 14's user-initiated job, and *Waiting for Wi-Fi* (2026-12-18)

- **API 34+**, `UserInitiatedModelTransferPort` + `ModelTransferJobService`: a download asked for
  while Control is in front is a **user-initiated data transfer job** (`setUserInitiated`), one per
  ref, in JobScheduler namespace `model-transfer` (so its ids never meet WorkManager's), persisted,
  network `UNMETERED` for Wi-Fi only and `ANY` with mobile data, backoff 30 s exponential. It shows
  one *Downloading a model* notification (`setNotification`) and needs `RUN_USER_INITIATED_JOBS`.
  It holds no `MODEL_DOWNLOAD`: the point is to need no `dataSync` service. The attempt, its retry
  count and the cold-start graph wait are the WorkManager job's (`ModelTransferWorker`'s companion).
- ⚠⚠ **The OS refuses one to an app the user cannot see**, so a start from the background
  (the session start's `resume()` after a kill, or another app's call) goes to the WorkManager job of
  §12.1. A job that was scheduled keeps its kind across a kill (the OS reschedules it) and a reboot
  (persisted), so `resume()` finds the ref held and starts nothing.
- ⚠⚠ **One holder per ref across both transports**: `start` asks JobScheduler for the ref's job and
  WorkManager for its work under one lock before scheduling. A WorkManager that cannot be listed
  counts as possibly holding it, and the ref goes to WorkManager, whose `KEEP` refuses a second start.
  An id taken by another ref's job (`ref.hashCode()` met) also goes to WorkManager: scheduling would
  replace, and stop, the other job. `liveRefs` is the union, and unknown if either is.
- Below API 34 nothing changed: `WorkManagerModelTransferPort` is bound alone.
- **Waiting for Wi-Fi**: Control's row says *Waiting for Wi-Fi · 100 MB of 383 MB* (Models list and
  feature page) for a Wi-Fi-only download while the default network is not unmetered
  (`ModelsRepository.onUnmeteredNetwork`, Android's `AndroidNetworkStateProvider.unmeteredChanges`,
  bound as `MODELS_UNMETERED_NETWORK`). ⚠ Said from the network, not from the job: the job's own
  constraint holds it back on exactly that network, so the sentence is true by construction, and it
  needs no job state from either transport. The ledger now carries each download's choice to its row
  (`modelsSnapshot(wifiOnly =)`); it said `allowsCellular = true` for every row before.

**Verified (12.4):** `UserInitiatedModelTransferPortTest` (5: the two networks and the job's kind, one
job per ref, a refused job going to WorkManager and holding the ref there, an id taken by another
ref, the partial kept for the other choice in either transport; the WorkManager-holds check taken out
turns the refusal case red), `ModelsScreenTextTest.aWifiOnlyDownloadOffWifiSaysItWaitsForWifi`, the
ledger's choice on the row (`ModelsLedgerTest`). Emulator, API 37 (2026-12-18): a SigLIP download
pressed in Settings → Models ran as two user-initiated jobs (`userInitiatedApproved: true`); after
Home and `kill -9` of Control at 14 MB per artifact the jobs were rescheduled **still user-initiated**,
the partials grew on from 14.1 / 13.5 MB with no drop (sampled every 0.5 s), and the model installed.
With Wi-Fi off a Wi-Fi-only Pets download said *Waiting for Wi-Fi · 0 B of 84.3 MB*, its job held on
`CONNECTIVITY`; Wi-Fi on, it ran and installed. Android smoke gate passed.

### 12.5 Not done

- ⚠ **A download stopped from the OS's Task Manager** (a user-initiated job can be) is rescheduled
  if the OS allows it; if it does not, the ref is no longer held and the journal's download waits
  for the next `resume()`. Not seen on a device.
- ~~The notification has no progress and no Stop~~: both since OB-7 (§20).
- ⚠ **A stall is not bounded**: a server that trickles holds the job until the OS stops it.
- ⚠ **A partial can be orphaned**: the two-minute drop after a cancel is a timer in memory, lost
  with the process, and a transfer that gives up keeps its partial for the next press. Nothing
  sweeps `*.partial` (the downloader's sweep reads `*.delivered` only). Bounded by one model's size.
- ⚠ **A job stopped while its download installs** (its network went, or the OS's time limit) is
  started again, finds no partial, and fetches the artifact again for a record that is already gone.
  Rare, and costs bandwidth only.

**Verified:** `ModelTransferRunnerTest` (7), `InProcessModelTransferPortTest` (3, end to end through
the real downloader), `ModelOperationsTest` (the choice, cancel, the listing, each new reason),
`ModelsLedgerTest` (the choice per press, joining a download under way with its own choice, an
unknown list, cancel, removal under a download, a list asked for before a cancel, one call at a time,
the other choice refused), `WorkManagerModelTransferPortTest` (3). A dropped body after a `200` and a
cancelled model started again by a stale list each turned their test red when the fix was taken out.

## 13. Places, and what is already set up (added 2026-12-18)

Two gaps in §3–§4, found after OB-1: the sheet offers nothing for places, and it does not say what a
user already has.

### 13.1 Places: what the sheet is missing

What exists (`photos-places-map.md`):

- **Built and offline:** the places map (PM-0 to PM-5), search by your places (PS-1) and by country (PS-2).
- **Not built and not designed:** an online lookup for place names (PM-D2).
- **Built but not used by Photos:** the route to download a map region (`SettingsTopic.OfflineMapsRegion`,
  `OpenOfflineMapsButton`). Maps, Fit and Timeline show it; Photos does not.

⚠⚠ **The map is blank for most users.** The opening view is drawn from installed regions only and
never streamed (`photos-places-map.md` §5). The catalog's regions are few, so most libraries fall
outside them. A user who has not downloaded a region sees a blank map that says so, and the dots only
appear after they pan. Few users will work out that they need to download a region first.

**Maintainer, 2026-12-18:** most people expect these features, so the sheet must let them opt in.
Privacy-minded users will look for the offline-only path, so it stays the default.

### 13.2 OB-D8: a second page, *Places*, every row off

The sheet becomes **two pages in one flow**, since one page with every row would be crowded
(accepted by the maintainer with the mockups, 2026-12-18).
Mockups: [`photos-feature-onboarding-places-mockup.html`](photos-feature-onboarding-places-mockup.html).

- **Page 1, *Set up Photos*:** §4's *Back up* and *Find your photos* groups, unchanged. Its buttons
  become *Not now* (skips the whole setup) and *Next*.
- **Page 2, *Places*:** the three rows below. Buttons *Back* and *Done*. *Done* with nothing on applies
  page 1 alone.
- ⚠ **This amends §4: *Also use mobile data* moves to page 2**, the last one. Its line is the total of
  both pages. The setup is still one `setUpFeatures` call, made on *Done*.
- **Page 2 without a located photo** has no *Download maps* row (§24; it was first not shown at all).
- **Two pages, not two sheets at different times.** A second sheet shown later (say, on the first
  visit to the map) would interrupt the user a second time. Its job is done by the blank map's own
  offer (the last rule below).

| Row | What it does | What it discloses | Size |
|---|---|---|---|
| **Download maps for where your photos are** | Downloads the catalog regions that cover the library. They are worked out on this device from the photos' coordinates. | The tile host learns which regions were fetched. This is T-MR-01's region-level pattern, the cost already accepted for any region download. | The regions' total, e.g. *Bavaria, Portugal · 1.2 GB*. The mobile-data checkbox applies. |
| **Load the map online where none is downloaded** | Lets the places map stream where no region is installed, the opening view included. | ⚠⚠ The tile host learns roughly where the library was taken. | none |
| **Find places by name online** | PM-D2's own switch: a search the offline data cannot answer ("Lisbon") is looked up online. The match is then made against the photos on this device. | The search words only. Never a photo's coordinate (the case PM-D2 ruled out). | none |

Rules:

- **Every row starts off**, as §4 already requires. The group's line says the default plainly: *Places
  work offline. These use the internet.*
- **The first row is offered only where it helps.** If no catalog region covers any of the library,
  the row is not drawn. If regions cover only part of it, the row names the part they cover.
- ⚠⚠ **The second row reverses §5's rule** that the opening view is never streamed. Its PR amends the
  threat model (House Rule 2): T-MR-03 gains a *consented library-extent* case, and the line in §8.18
  about Photos' map changes. With the row off, nothing changes.
- ⚠⚠ **The third row never reuses Timeline's geocoding consent**, as PM-D2 requires. It is its own
  consent pair in the place service. Forward lookup of the query is the design. Reverse geocoding the
  library is still ruled out.
- **The places map gets the same two choices in place.** Over a blank map: *Download the map for
  here · 340 MB* and *Load it online*. They write the same settings as the sheet. This is what a user
  who skipped the sheet will meet.

**Who does the work.** As OB-D1: Photos asks and the proxy acts. `setUpFeatures` gains the region
download. It is another download whose size the user was shown (OB-D7). It goes through the region
delivery Control already runs, not through Photos. ST-D4 is unchanged: a topic still only opens a page.

### 13.3 OB-D9: the sheet starts from what this device already has

A user may already have set things up from Control, from Maps, Fit or Timeline, or on another device.
The sheet reads that first, and **no row offers a download that already happened**.

| Already | The row shows |
|---|---|
| Feature on here, model installed | On, *Ready*, no size |
| Model installed (by Control or another app), feature off | Off, *Already downloaded*, no size |
| On for the realm, not on this device | §4's *On for your other devices. Turn on here too?*, still off, then its size, or *Already downloaded* |
| Region installed that covers the library | *Download maps* drawn on, *Ready*. Only the uncovered part is offered, with its size. |
| Backup already set up | Its current state |

**If every row is already on, the sheet is not shown.** This settles §10 Q2 for existing users.

⚠⚠ **Whether "already installed" is true depends on the platform. Check each one; never assume.**

- **Android and desktop:** Control holds one model store and one region store for every app, so
  what Control or Maps installed serves Photos. *Ready* is true.
- **iOS, models:** Photos has its own Models page (ST-4). Whether a model downloaded through another
  route-1 app serves Photos must be checked before the row says *Ready*.
- **iOS, maps:** each app keeps its own install index (`control-settings-topics.md` ST-D6). A region
  downloaded in Maps may not serve Photos, so on iOS the row reads the install index Photos actually
  uses.

### 13.4 Phases

| Phase | What | Gate |
|---|---|---|
| **OB-3** | Adds OB-D9: the sheet reads what is already set up | as §9 |
| **OB-5** ✅ | The *Places* group (OB-D8), §18: the region rows in the sheet and on the map, `setUpFeatures`' region download, and the threat-model amendment for streaming the opening view | gate, smoke, device: a library outside every region |
| **OB-6** | *Find places by name online*: design the consent pair and the forward lookup (PM-D2), then build them; design proposed in §19 | design accepted first |

## 14. OB-2 — as built (2026-12-18)

The proxy now does the user's yes. Inference service v11 → v12, empty step (HR #9: two operations and a
row, nothing stored reshaped); the iOS pin moves with it.

### 14.1 The operations

- **`setUpFeatures(capabilities, allowsCellular)`** answers one `FeatureSetupState` row per feature asked,
  once each is *asked for*, not once it is done. Capabilities travel as one comma-joined string of ids;
  an id this build does not know is answered `refused · notOfferable`, never dropped.
- **`featureSetups()`** is the progress read. ⚠ **A deviation from §5:** a list, not a `Flow`. A
  screen re-asks while it shows a setup, as the Models list does with `modelDownloads`; a stream would
  need a holder of its own that outlives the request. Each row carries a phase (`queued`, `downloading`,
  `indexing`, `paused`, `done`, `failed`, `refused`), a reason, bytes fetched of the total still to fetch,
  and the running pass's files. *Waiting for Wi-Fi* is not a phase of its own: the row is `downloading`
  and the Models list's own download row says why it waits.
- ⚠ Rows live in memory in the proxy (`FeatureSetup`, one per graph). After a restart OB-1's journal
  carries the downloads on, but the rows are gone and the first pass waits for the scheduled one.

### 14.2 What the proxy does (`FeatureSetup`)

1. **Guards** (OB-D6): not `offerableInOnboarding` → `notOfferable`; a caller the transport did not
   attest → `unknownCaller` (⚠⚠ fails closed: a desktop peer whose code signature could not be checked
   arrives as `unattested-…` and is refused (⚠ Linux and Windows attest first-party apps too, §20.1); iOS
   route 1 accepts only the app the proxy runs in); macOS says another app is in front → `notInFront`;
   no catalog model serves it, no backend runs it without one and (for *Search inside documents*) no
   document index is served → `nothingHere`; no catalog to read → `failed · noCatalog`. Nothing is
   written for a refused feature. A feature already being set up answers its row and is not started
   twice; the second press's mobile-data choice does not change a download under way.
2. **Consent:** the prerequisite's rows, then the feature's, realm before device in each, written by the
   proxy with `saveData`. The prerequisite rule moved to the service module (`InferenceCapability.prerequisite`),
   so Control's switches and the proxy read one rule.
3. **Models:** each one the catalog says serves the feature and this device does not hold goes to the
   durable downloader with the caller's mobile-data choice, one after another.
4. **First pass:** once the last model is installed, the feature's own *Index now* operation
   (`startMediaIndexPass`, or `startDocumentIndexPass` for the two text features) runs on the proxy's own
   context, so all its refusals apply. ⚠ The op only *starts* a pass (on Android it queues a job), so the
   row stays `indexing`, with that pass's file counts, until a pass of that kind went through the whole
   library (`IndexProgressHolder.completedPasses`); *not ready* is asked again (§21.5a). A paused device
   leaves the row `paused`; any other refusal is `failed` with its reason.
   ⚠ On Android the pass now starts while Control is in the background, where Android 12+ may refuse
   `ManualIndexWorker`'s foreground start; the worker then runs without it, in WorkManager's own window.
   Not yet checked on a device.
5. **Notice:** Android posts *"Photos turned on features"* with *Turn off*, both opening Settings →
   Models (`AndroidFeatureSetupNotifier`, Control's new `models` deep link).

### 14.3 Deviations and what is not done

- ⚠ **Control's own *Turn on and download* does not call the op.** §5 had the view model call "this same
  code". The press there is already Control's, and the page holds state the op would duplicate: the
  optimistic switch, OB-1's download ledger and the mobile-data choice. Both paths share the prerequisite
  rule and the write order; the op is for other apps.
- ~~Desktop posts no notice~~: macOS since OB-7 (§20), Linux and Windows since OB-7b (§25).
  iOS needs none: the proxy runs in the asking app.
- Photos does not call the op yet: the client (`InferenceService.setUpFeatures`, `featureSetups`) is in
  place, and the sheet is OB-3.
- ⚠⚠ **Owed by OB-3:** Photos' `BundledAppManifestSource` entry for `setUpFeatures` and `featureSetups`.
  It ships with the caller, because `BundledAppTablesTest` pins each app's declared ops exactly.

**Verified:** `FeatureSetupTest` (16 cases): the four consent rows in order, the mobile-data choice
reaching the downloader, the first pass only after the model and on the proxy's own context, *done*
only once a pass finished, not ready waiting, other refusals failing, a second press joining, documents
needing only the index, no download for a model already here, refusals for not offerable, unattested,
not in front, nothing here and no catalog, a failed download starting no pass, and a paused device.
Deleting the attestation check or the wait for a finished pass turns tests red.

## 15. OB-3a — as built (2026-12-18)

The first-run sheet, the strip and Settings → Features on Android and desktop. ST-3's single-feature
offer card (`FeatureOffer`, `FeatureOfferCard`) is gone; the sheet answers the same device preference
(`FeatureOfferAnswered`), so a device that answered the card is not asked again.

### 15.1 The rules (`SetupSheet`, pure)

- **Rows:** *By what's in them* (search), *By the words in them* (documents, then text in images:
  OB-D3), *People* (OB-D4) and *Pets* (once offerable). A row needs a catalog model with a size, except
  *By the words*, which needs only the document index. On top of that, faces and pets follow this
  build's `faceGroupingRunsHere` / `petGroupingRunsHere`.
- **OB-D9:** each row reads both consent halves of **every** capability it carries (⚠ *By the words*
  is two: documents on and photo text off is not *Ready*) and the install list. On here with nothing to
  fetch is *Ready* (drawn on, fixed); on for the realm only is *On for your other devices. Turn on here
  too?*, still off, even when the model is already here; otherwise a model already here is *Already
  downloaded*. The size is what this device still lacks, and
  the total counts a model two rows share once. Every row *Ready*, and backup on where it exists, shows
  no sheet.
- **Unknown is no:** any read that did not answer (answered flag, catalog, install list, a consent
  half, backup where it exists) shows no sheet. An answer that did not store is written again at the
  next read. `readOnceOrNull` is the realm twin of `readOnceForDeviceOrNull`.
- *Videos too* turns *Back up* on, *Back up* off turns videos off; *Continue* with nothing on is *Skip*.

### 15.2 What the buttons do (`SetupSheetState`, process-wide)

- *Continue* writes the answer, turns backup on (Android only: `BackupPreferences`, every gallery folder
  if none was chosen, as Drive's switch does) and calls `setUpFeatures` with the ticked rows'
  capabilities and the mobile-data choice. *Also use mobile data* is on phones and tablets only
  (`setupOffersMobileData`).
- ⚠ **Older Control, or a refusal:** a `setUpFeatures` that does not answer, or a feature it refuses
  (`unknownCaller`, `notInFront`, …), leaves that row on the strip as *Finish setting this up in Control ·
  Open*, which opens its topic (§5); where nothing routes topics the line has *Dismiss* instead. The user
  pressed Continue, so a refusal is never silence.
- **The strip** reads `featureSetups` every two seconds while a setup is under way: *Getting search ready
  · 120 of 380 MB*, *Finding people · Indexing 1,240 of 8,500 · Pause*. A done line leaves; a failed one
  stays until dismissed, and a dismissed one stays gone. *Pause* and *Resume* write `IndexingPaused` for
  this device (IN-D6). ⚠ A first pass that found indexing paused ends as PAUSED in the proxy and nothing
  restarts it, so *Resume* asks `setUpFeatures` for it again. One poll loop for the run; a kick restarts
  it with an immediate read. ⚠ It polls every two seconds while anything is under way, in the background
  too: a long first pass is polled for its whole run.
- **Settings → Features** lists the same rows, *On* or *Off · size*, each opening its topic where
  Control routes topics. It sits outside Settings' state branches, so it stays when Control is
  unreachable.
- Photos' manifest declares `setUpFeatures`, `featureSetups`, `availableModels` and `installedModels`.

### 15.3 Not done

- **iOS** is §16.
- ⚠ **Not checked on a device:** the sheet over a real catalog, and the first pass started from the
  background (§14.2).

**Verified:** `SetupSheetTest` (15: the rules above, the holder's Continue, Skip, fallback, strip and
Pause), `SetupSheetScreenTest` (5: switches start off, *Ready* fixed, the total and the Wi-Fi wording,
Continue with nothing is Skip, the choice carried, no mobile-data row on desktop), `BundledAppTablesTest`.

## 16. OB-3b — as built (2026-12-18)

The same sheet, strip and Features rows on iOS, drawn by SwiftUI over the **same** `SetupSheetState`.

- **The holder** is built by `PhotosLocalRuntime` over the route-1 graph's client, on the graph's scope, only
  where on-device AI was bound (a build or phone without it shows no sheet and no Features rows), and taken
  down with the graph. ⚠ A rebuild installs a successor while the screens are already up, so no `onAppear`
  reads for it: `PhotosSetup.install` refreshes it, or the sheet, strip and Features stay empty until the next
  foreground. Work still in flight when the old graph goes is cancelled with it: an unsaved answer brings the
  sheet back (it re-asks), but a Continue whose answer was saved and whose `setUpFeatures` was cut off is
  dropped with no fallback line; those features read Off in Features. Open, not built.
  `setUpFeatures` runs in-process: its caller check accepts only the host app (§14).
- ⚠ **Superseded 2026-12-19 (§21.4): iOS offers no *By the words* row at all.** Before that:
  ⚠⚠ **iOS has no document index**, so *By the words* is photo text alone here
  (`ClientSetupSheetSource.notHere`, `SetupSheet.Inputs.notHere`): the row is judged and asked for over
  `TEXT_IN_IMAGES` only, and its line does not mention Drive documents. Without this the row could never be
  *Ready* on an iPhone, and every Continue would be refused for documents. Text in images needs no download
  on iOS (Vision), so the row says *No download*.
- ⚠ **Fallback rule, all platforms:** a feature falls back to its page only when *every* capability asked
  for it was refused. A half that was taken is under way, not a failure.
- **Swift sees keys, not Kotlin enums** (`PhotosSetup`, `PhotosSetupRow`, `PhotosSetupLine`): it switches on
  `search`/`words`/`people`/`pets` and the status and phase strings, and words them itself through
  `Localizable.xcstrings` (German included).
- **The sheet:** a full-screen cover over the loaded Library, inset grouped list, *Continue* full width and
  *Not now* under it; it cannot be swiped away. *Also use mobile data* on iPhone and iPad. No backup rows:
  Photos on iOS holds no backup setting. Refreshed when the Library appears and whenever Photos returns to
  the front.
- **The strip** floats over the bottom of the feed (an overlay, so the grid's frame and insets never move);
  a fallback line's *Open*, and every Features row, open Photos' own Models page (ST-4), which is where a
  feature is finished on iOS.

**Verified:** `SetupSheetTest` (24, two new: a capability this device cannot run is left out of its row; a
half-refused feature does not fall back), `scripts/ios-smoke.sh --build-only photos` (Swift compiles).
⚠ **Not checked on a device or simulator run:** the sheet over a real iPhone catalog, and §13.3's question,
whether a model another route-1 app downloaded serves Photos (the row would then say *Already downloaded*
from Photos' own install list, which is the one its search reads).

## 17. OB-4 — as built (2026-12-18)

Pets are offered at first run, unticked, on all three platforms: `InferenceCapability.PET_RECOGNITION` lost its
`offerableInOnboarding = false`, so every capability is offerable today.

- ⚠ **Shipped before PT-5a's local device check** (M7's second half, `photos-pets.md` §11.7), by the
  maintainer's decision (OB-D5's amendment). The confirm-card thresholds 0.65 / 0.05 rest on one dog,
  in-sample; if the local run moves them, change `PetCandidateRules.BestGuess` and nothing else.
- ⚠⚠ **The refusal guard has no member any more, and stays.** `FeatureSetup` takes an `offerable`
  predicate (the capability's flag in production) so `FeatureSetupTest` still proves a capability that is
  not offerable is refused with nothing written. A future capability added with the flag off is refused
  by the same line.
- **A row the build cannot run is not offered.** Android and desktop already drop the People and Pets rows
  where Control's build has no grouping (`SetupSheetScreen.kt` `runsHere`). iOS now does the same through
  `notHere`: faces and pets each have a build flag (`TENSHU_PHOTOS_FACES`, `TENSHU_PHOTOS_PETS`, both on in
  the shipping build), and a graph that bound neither backend leaves its capability out of the sheet.
- Tests: `SetupSheetTest` (the fresh sheet has four rows), `InferenceCapabilityTest.facesAndPetsAreOffered`,
  `FeatureSetupTest` (the refusal over the seam).

## 18. OB-5 — as built (2026-12-18)

The *Places* page on Android and desktop: *Download maps for where your photos are* and *Load the map
online where none is downloaded*, the same two choices over a blank places map, and the switch in
Settings. The third row, *Find places by name online*, is OB-6.

### 18.1 Where it differs from §13.2

- ⚠⚠ **No Places page on iOS.** iOS Photos has no places map (`photos-places-map.md` §6: the scene is
  Compose, and no Compose UI ships on iOS), and an iOS app's regions live in an in-memory file store
  that a process restart empties (`IosRegionSupport`). A page there would download regions nothing
  draws. The iOS sheet stays one page; §13.2's iOS mockup waits for an iOS places map.
- ⚠ **The region download is not in `setUpFeatures`.** Photos asks Control's own map-region op,
  `downloadRegion(regionId, allowMetered)`, which every map app already calls. It is the same proxy and
  the same region delivery (OB-D1 holds: Photos asks, Control acts), the metered refusal is Control's,
  and nothing on the wire changes. Widening `setUpFeatures` would have been an op reshape (House Rule 9)
  for nothing the existing op lacks.
- **The download line is the strip's own** (`SetupSheetState.maps`): *Downloading maps · 120 of 1,200
  MB*, gone once every region landed. A failure stays, with *Open* to Control's offline maps
  (`SettingsTopic.OfflineMaps`) where Control routes topics, else *Dismiss*.

### 18.2 The rules as built

- **The page is decided on the device.** `TerminusPlacesSetup` reads the library once per run and pairing
  (`allMediaRead`, PM-D8's cost), keeps one point per ~1 km cell, and matches them against the catalog's
  coverage boxes in memory (`RegionTerminus.offersForRoute` for the tightest regions, `missingForRoute`
  for what no installed region covers yet). ⚠ It reads only while the sheet is unanswered: Settings does
  not draw the page. No located photo, or a library that could not be read, is a page without
  *Download maps* (§24).
- **Rows:** *Download maps* is drawn only where a catalog region covers the library; with every such
  part installed it is drawn on, *Ready*. An unreadable catalog or install list offers no regions rather
  than a download that may already have happened. *Load the map online* is drawn wherever the page is.
- ⚠ **The switch is unknown until read.** A page whose switch could not be read is no page
  (`SetupSheet.sheet`): it would be offered off over a yes already given.
- **OB-D9 across both pages:** every row on both pages already on shows no sheet; a device with page 1
  done and page 2 open still gets the sheet, so the question it never answered is asked.
- **Buttons:** with a page 2, page 1 says *Skip* / *Next*, and *Also use mobile data* and the total move
  to page 2, whose total counts both pages. *Back* only turns the page; *Done* is the one answer, and
  with nothing on page 2 it applies page 1 alone.
- ⚠⚠ **The map switch** (`PhotosPreferences.PlacesMapOnline`, device-scoped, off by default) is read
  before the map opens, so a map is never opened unstreamed and then reopened streamed. With it on, the
  shared opening (`PhotoLiveMap`) asks the stream once for the centre of the library's extent, **only when
  nothing installed draws the opening**, through the same one-stream-per-opening gate. Threat model
  T-MR-03 (consented library extent) and §8.18 are amended; `photos-places-map.md` §5 points here.
- **The blank map** says *No map is downloaded for where these photos were taken.* and offers
  *Download Bavaria · 340 MB* (the catalog region under the library's centre, on Wi-Fi only) and *Load it
  online*. They write what the sheet writes; a landed download looks for the installed region again.
- **Settings** has the switch (Android and desktop), the one place to turn it off again.
- **Maps wait for Wi-Fi by retrying.** Control refuses a region on mobile data unless *Also use mobile
  data* was on, so a refused download is kept and tried again whenever Photos comes back to the front;
  the strip says *Maps didn't download. They try again on Wi-Fi.* with *Retry*, and *Dismiss* (or
  *Open*) stops the retries. A map-online yes that could not be stored is tried again the same way.
- **A page with nothing to ask is not drawn.** Every Places row already on: no page 2. Page 1 with no
  backup and no row left to turn on (a desktop with everything set up): the sheet opens on Places.
- ⚠ **A re-read never takes page 2 away.** A refresh whose Places read failed keeps the page that is up,
  so the user's ticks there survive a focus change.
- ⚠ **An installed region that fails to stage is "Map not available", not a stream**, switch or no
  switch: online is for where nothing is installed.
- ⚠⚠ **The map anchors on the photos a region covers, never on the extent's centre** (fixed
  2026-12-19, found on a phone). The library there was Bavaria (12 photos), Valencia (6) and the Algarve
  (8): its extent's centre is near the Pyrenees, where no region is, so with the switch on the map
  streamed nothing, offered no *Download*, and told the user to download a region in Control. It cannot
  have streamed later either: a map with no tiles has no gesture to stream after. Now
  `RegionTerminus.anchorFor` (pure core `libraryAnchor`) counts each photo for its tightest covering
  region and picks the region with most photos, an installed one first; the map looks up its installed
  region, its *Download* offer and its opening stream at that region's photo nearest their mean.
  `PhotoPlacesBasemap(openOnlineAt = …)` carries the point to the opening stream.
- ⚠⚠ **"Nothing installed" is nothing that draws the anchor**, not a null opening (fixed the same day,
  same phone). With no region downloaded, Android opens the bundled demo extract (a few towns), and the
  opening counted it as installed: the switch was on and the map stayed blank. `PhotoLiveMap` now
  streams online whenever what opened does not cover the point (`PhotoMapTiles.covers`); an installed
  region covering it still opens unstreamed. Checked on the phone: the Bavaria region streamed and drew.
  ⚠ Only with a known anchor: with none (an unreadable catalog) the point is the extent's centre,
  which can lie outside the installed region the photos are in, so an installed opening then draws and
  is never streamed past (`anInstalledOpeningWithNoAnchorIsNotStreamedPast`).
- ⚠ **No region covers any photo:** the blank map says *There is no map yet for where these photos
  were taken.* and offers neither *Download* nor *Load it online*. An unreadable catalog is unknown,
  not "nothing covers" (`PlacesMapAnchor` null): the old words and offers stay.
- ⚠ **Known limit, closed once `global` is published** (2026-12-19, `maps-region-delivery.md` §6.1):
  one stream per opening, so the opening drew only the anchored region and the photos elsewhere (here
  Valencia and the Algarve) sat on a blank map. `libraryAnchor` now also names the region to stream
  (`LibraryAnchor.regionId`, carried as `PlacesMapAnchor.regionId` into `streamFor(…, prefer)`): a
  **downloaded** region whose box holds **every** photo (`maps-region-delivery.md` §6.2), else the whole-world `global` region, so the one stream draws
  the whole library. The anchor point is unchanged (most photos, installed first), so an installed
  region still opens the map without the network. Until `global` is in the catalog the old limit
  stands. The sheet's *Load the map online* row is still drawn for a library no region covers.

### 18.3 Checks, and what is not checked

- Tests: `SetupSheetTest` (8 for the page and the holder), `SetupSheetScreenTest` (3 for page 2),
  `PlacesMapScreenTest` (the blank map's offers), `PhotoMapStreamAfterGestureTest` (a blank opening is
  not streamed offline, is streamed once online, and an installed one never is), and
  `PhotoPlacesBasemapTest`'s source guard (an opening reaches the gate only behind the switch).
- ⚠ **Not checked on a device:** §13.4's gate, a library outside every region, with the switch on and
  off; and a real region download from the sheet.

## 19. OB-6 — *Find places by name online*: the design (accepted 2026-12-18)

PM-D2 (`photos-places-map.md`) allows one online lookup, behind its own switch: the **words** of a
search that the offline sources cannot answer are looked up, and the answer is matched against the
photos on the device. This section is that design.

> **Maintainer, 2026-12-18:** accepted, with D1–D3 as recommended. D3 is narrowed by §19.7.

### 19.1 What happens, end to end

1. The user searches "photos in Lisbon". PS-1 (your places) and PS-2 (countries) run first, offline,
   as today.
2. Only if **neither** matched the place words, and this device's switch is on, Photos asks Control
   for a **forward lookup of those words** (`"Lisbon"`, never the whole query, never a coordinate).
3. Control's map-region proxy asks Photon `GET /api?q=Lisbon&limit=5&lang=<device language>` and
   returns up to five candidates: name, kind (city, region, country, …), country code, and an **area**
   (Photon's `extent` box; a point with a radius by kind where it has none).
4. Photos keeps the best candidate (§19.4) and reads its photos with PS-1's own bounded read,
   `hitsInAreas(boxes)`: the same `captureLatE7`/`captureLngE7` range predicates, no library walk.
5. The result line names what was found, so a wrong guess is visible: *"In Lisbon, Portugal (looked up
   online)"*.

With the switch off, step 2 never happens and PM-D3's line stays, now with the offer: *"No place
called 'Lisbon' among your places. Look it up online?"*, a button that turns the switch on (the same
write as the sheet and Settings) and runs the search again.

### 19.2 What leaves the device, and to whom

- **The place words of a search the offline data could not answer.** Not the rest of the query ("photos
  of the beach in"), not a coordinate, not a photo, not the library's extent.
- **To:** Photon, through Control (the proxy's egress, R1; Photos keeps no `INTERNET`). ⚖️ **The host is
  a decision (D2 below):** the public instance is komoot's, a third party that sees the words and the
  device's IP.
- **When:** on submit only, never per keystroke, and once per distinct query per run (a cache in
  Photos), so typing and re-opening a search sends nothing new.
- ⚠⚠ **Never Timeline's geocoding consent** (PM-D2), and **never reverse geocoding of the library**:
  the op takes words and returns places; it has no coordinate parameter.

### 19.3 The switch

- `PhotosPreferences.PlaceSearchOnline`, **device-scoped, off by default, absence is no**, the same
  shape as OB-5's map switch: the device is what sends, and a yes on the phone says nothing about the
  desktop. (D1 below.)
- Where it is turned on: the *Places* page's third row (*Find places by name online · Sends what you
  type, never where your photos were taken*), the PM-D3 line's *Look it up online*, and Settings, which
  is also where it is turned off.
- ⚠ **Enforced where the words leave, not only where they are typed.** The proxy op reads the caller's
  switch before it calls Photon and refuses without it, so no other app can use Photos' yes, and a
  Photos build with a bug cannot send without one. Timeline's reverse op checks its consent only in the
  app; this one does not repeat that.

### 19.4 Choosing among the candidates

- Prefer, in order: a candidate whose area contains photos; a city, town or village over a street or a
  venue; the device's country over others. A name that matches nothing with photos says so: *"Lisbon,
  Portugal: no photos taken there"*, never an empty list.
- More than one candidate with photos (Paris, France and Paris, Texas): show the first, and a chip per
  other one, so the user picks.

### 19.5 Shape of the change

- **Map-region service:** a new op, `forwardGeocode(words, language, limit)` → a list of a new
  composite (`name`, `kind`, `countryCode`, the area as E7 box). ⚠ House Rule 9: a new op and a new
  composite reshape the service, so its version is bumped with its `SchemaMigration` step and the shape
  baseline regenerated. `PhotonGeocoder` gains the forward call over the same endpoint configuration.
- **Photos:** `PhotoHitSource.ONLINE_PLACE`, asked after PLACE and COUNTRY; the PM-D3 line's offer;
  the sheet's third row (Android and desktop, where the *Places* page exists); the Settings switch on
  every platform, iOS included, since search is shared logic and runs there.
- **Threat model:** a new T-MR entry (query words to the geocoding host; IP correlation residual, as
  T-MR-03), and §8.18's Photos lines.

### 19.6 Decisions for the maintainer

- **D1. One device switch, not a realm and device pair.** §13.2 said "its own consent pair in the place
  service". A pair exists for inference because a feature's data syncs (the realm half says "this
  realm uses faces"); here nothing syncs and only this device sends. Recommended: one device switch,
  enforced in the proxy (§19.3).
- **D2. Which Photon.** Komoot's public instance is free but a third party with a fair-use policy, and
  Timeline already uses it for reverse lookups. Recommended: ship on the public instance with the
  disclosure saying "a map search service", and move both lookups to a Tenshu-run Photon when one
  exists (`DEFAULT_ENDPOINT` is already configurable). The alternative, waiting for our own host,
  blocks OB-6 on infrastructure.
- **D3. iOS.** Search runs on iOS too. Recommended: the Settings switch and the PM-D3 offer on iOS in
  the same phase; the sheet row only where the *Places* page exists.

### 19.7 iOS is OB-6b, not OB-6 (found while building, 2026-12-18)

D3 put the switch and the offer on iOS in the same phase; OB-6 shipped without them, and OB-6b adds
them (§19.9). ⚠ **The reason first given here was wrong.** It said iOS Photos hosts no `MapRegionService`
and no geocoder. It does: route 1 runs Control's own proxy graph in-process, which registers the
map-region service, its client module and a Photon egress (`mapRegionComponents`' default endpoint) for
every first-party app. "Route 1 offers no geocoding" in Timeline's runtime is about Timeline's own
place-naming rail, not the op. What iOS lacked was only the gate and the Photos side.

### 19.8 OB-6 as built, Android and desktop (2026-12-18)

- **The op.** `forwardGeocode(words, language, limit)` → `TList<PlaceCandidate>` (name, kind, country
  code, country, E7 box). Map-region service v2, empty `SchemaMigration` from v1 (an op and a composite
  only), baseline regenerated. Photon `GET /api?q&limit&lang` (lang only for en/de/fr/it); an extent
  becomes the box, a point gets a box sized by kind, a country with no extent is dropped.
- ⚠⚠ **Enforced in Control** (`ProxyPlaceSearchSwitch.kt`): the caller must resolve to Photos through
  the app allowlist (Android's client id is `app.tenshu.photos.android`, not the app id) **and** this
  device's `photos.places.searchOnline` row must hold `true`; anything else fails with
  `PlaceSearchUnavailableError` (`refused`) without calling Photon, and an unreachable host with the same
  error (`unreachable`). ⚠ An empty list means only "Photon found nothing": a refusal read as that would
  tell the user the place does not exist, and cache it. The error is a new composite in the v2 bump. The JS SDK and Maps' in-process proxy wire no gate, so they refuse; iOS wires it since OB-6b (§19.9).
- **Submit, not typing.** Typing runs the debounced offline search only; the search field's *search*
  key (`submit()`) is the only thing that may ask online.
- ⚠⚠ **Which words leave** (`onlinePlaceWords`): the name after the **last** anchor anywhere in the query
  ("dog in Lisbon with Anna" → "Lisbon"), cut at a joining word; with no anchor, the whole query only if
  it has no joining word. At most three words, else nothing is sent. A bare name ("Lisbon") is asked only when no
  offline source found anything; "in Lisbon" is asked when the place and country sources found nothing.
  Answers are cached per words and language for the run; a failed lookup is not cached.
- **Choice.** Candidates are read in rank order with PS-1's bounded box read: the chosen one up to 60
  photos, the others one photo each, only to decide their chips. A box across the antimeridian is two:
  ⚠ the proxy keeps Photon's west/east order (Fiji: 177 → -178) and wraps a point's box, never sorts it,
  or the box would ring the world. Photos' manifest declares `forwardGeocode`, so Control's Apps screen
  names it.
- **Words.** The result notes are English shared copy, like the other search notes; badge, button and
  sheet row are translated.
- ⚠ **Not checked on a device:** a real lookup through Control on a phone, the switch off on one device
  and on on another.

### 19.9 OB-6b as built, iOS (2026-12-18)

- **The gate.** Control's iOS `PlatformProxyModule` wires the same `photosPlaceSearchSwitch` as Android
  and desktop. On route 1 that proxy runs inside Photos, whose session carries `app.tenshu.photos.ios`;
  the catalogue maps it to Photos (`MacCodeSignature`, shared with macOS desktop Photos, which is why
  desktop's caller id is that one too). Any other caller of the iOS graph is refused before Photon.
- **The Photos side.** `MapRegionOnlinePlaceLookup` moved into `photos-shared-logic` (which now depends on
  the map-region service and client) so the SwiftUI app reaches it. `PhotosLocalRuntime` installs
  `PhotosPlaceSearch` (the switch store and the lookup) for **every connected graph**, not only where
  on-device AI is admitted: the lookup needs no model. `PhotosSurface.search` hands both to the view
  model, with the device's language and region (`NSLocale`). Not connected, nothing is installed.
- **SwiftUI.** The search field's Search key calls `submit()`, the only path that may ask online;
  *Look it up online* sits with the notes when `layout.lookUpOnline`; the other places of that name are
  chips (`onlineChoices`). Settings has *Find places by name online* as a Toggle, drawn only while
  `PhotosPlaceSearch` is installed. iOS has no *Places* page (§18.1), so no sheet row.
- ⚠ **The offer is its own row, not a note.** "No place called …" is often the search BODY with no
  note at all, so a button inside the notes would never show (found in review); Compose gates its row
  the same way. ⚠ Settings' model observes from creation: the section is empty until available, and an
  empty view in a List never appears.
- ⚠ **Known limit:** the search view model takes the lookup when it is made, so after a graph rebuild a
  search tab still open uses the old graph's client; its switch read fails, which sends nothing, and the
  online step stays off until the tab is made again. The repository has the same limit.
- **Checks.** `ProxyPlaceSearchSwitchTest` pins the iOS caller id through the real catalogue;
  `scripts/ios-smoke.sh --build-only photos` compiles the Swift. ⚠ Not checked on a phone: a real lookup
  through the in-process proxy, and the Settings switch round trip.

## 20. OB-7 — as built (2026-12-18): the notices owed

Two notices the earlier phases left owed: OB-D6's on macOS (§14.3), and progress with *Stop* on Android's
download notification (§12.5).

### 20.1 macOS says a setup (OB-D6)

- **Where it is posted.** Only the menu-bar agent holds notification permission, so the daemon keeps the
  setups and the agent polls, as for pending requests: `FeatureSetupNoticeBoard` (bound as the proxy's
  `FeatureSetupNotifier` on desktop) → bridge `featureSetupNotices` → `FeatureSetupNotifier.swift`.
- **One per app.** A second press replaces the first with a new key, so it is posted again under the same
  notification id, replacing rather than stacking.
- ⚠ **Kept ten minutes.** The agent remembers what it posted per process; a notice still served after it
  restarts is posted once more, and older ones are history, not news. Nothing is withdrawn when one ages
  out: it stays readable in Notification Center.
- **Words:** *"Photos turned on features"*, *"They are set up on this Mac. Open Control to see them or turn
  them off."*, Android's. ⚠ The name comes from the **attested** caller id through the bundled catalogue,
  never from the app; a caller it does not know is *"An app"*.
- ⚠ **No *Turn off* button and no deep link:** a tap raises Control, as every tray notice does (the shared
  delegate); Settings → Models is one click from there. Android's *Turn off* also only opens that page.
- **Linux and Windows:** the op is accepted there too (§14.2's "nothing is attested" was stale: both attest
  first-party apps, by install path and MSIX package). Their notices are OB-7b, §25.

### 20.2 Android's download notification

- **Progress:** while any user-initiated download job runs, the job service watches the current graph's
  `ModelDownloadProgressHolder` and updates the one shared notification once per whole percent:
  `modelTransferShare` sums every download this process watches (a download of unknown size counts in
  neither sum), with *"120 MB of 340 MB"*; indeterminate until one states its size.
- **Stop** (`ModelTransferStopReceiver`, not exported) runs `stopEveryModelDownload`: every download the
  **journal** holds, each cancelled as the Models row cancels one, so a download resumed after a kill that
  has not moved yet is stopped too. A feature being set up whose download is stopped fails as *cancelled*
  and starts nothing more.
- ⚠⚠ **An update never outlives the last job.** The update checks that a job still runs, and the last run
  stops the watcher, under one lock, before the job is finished. Otherwise an update racing the end posts
  an ongoing notification after the OS took the job's down, and nothing would remove it.
- ⚠ **Known limits:** the holder drops a download when it ends, so with two the bar falls back when the
  first finishes; and the watcher reads the graph's holder once, so a graph rebuilt while jobs run
  freezes the bar until they end. A Stop is held under eight seconds (the broadcast's limit), and a
  journal that cannot be read stops nothing rather than throwing in the receiver.
- ⚠ **Not changed:** the WorkManager fallback (a download asked for from the background, §12.4) still runs
  under Control's own `dataSync` notification, which has neither. A Stop tapped in a process the OS has
  just started has no graph and stops nothing: no download of that process exists yet.

### 20.3 Checks, and what is not checked

- Tests: `ModelTransferNoticeTest` (6: the share, unknown sizes, Stop over the journal with a failing
  cancel, an unreadable journal, a downloader that cannot cancel), `FeatureSetupNoticeBoardTest` (5),
  `ControlFeatureSetupNoticesBridgeTest` (2: the payload and the catalogue name). The tray agent compiles
  with `swiftc` (the `buildTrayAgent` source list).
- ⚠ **Not checked on a device:** the macOS notice from a real Photos press (needs the packaged agent's
  notification permission), and the Android bar and Stop during a real download.

## 21. Apple Maps for the places map on iOS and macOS (decided 2026-12-19)

Photos' places map draws Tenshu's own tiles, which today cover six catalog regions (`photos-places-map.md`
§5); iOS streams no map at all (`ios-fit-timeline-maps-parity.md` B-4) and keeps no downloaded region past
the process. So on Apple platforms the places map gets a second renderer, Apple Maps, chosen on the setup
sheet's *Places* page and in Settings. Tenshu's own maps remain the more private choice.

### 21.1 Decisions

- **AP-D1 — Apple Maps is the setup sheet's starting answer on iOS and macOS** (the maintainer's call:
  most users expect it, being used to Apple Maps). ⚠⚠ **A starting answer, not a stored one**: the setting
  is stored off, `SetupSheet.firstChoice` pre-selects the row, and only *Done* with it still on writes yes.
  *Not now*, and a user who never sees the sheet, keep it off, so "absence is no" holds. This narrows
  `ios-apple-maps-option.md` D1 for this one map; the hero election of Maps, Fit and Timeline is unchanged
  and stays off by default.
- **AP-D2 — Scope: Photos' places map only,** on iOS and macOS. Android never draws Apple Maps. It is not
  the hero election (`ios-apple-maps-option.md` D9) and does not change it; it widens that doc's D6 by one
  map.
- **AP-D3 — Kept on the device, never in a synced setting** (`ios-apple-maps-option.md` D3): a synced
  row can be written from another device, which would open a channel to Apple on a phone that never chose
  it. iOS: `UserDefaults` key `tenshu_photos_places_apple_maps` (`PhotosPlacesMap`); macOS: key `placesAppleMaps`
  in the app's own `Preferences` node, beside the hero election's `renderer` key but never read by it
  (`MacPlacesAppleMaps`, §21.7). The shared code sees only `PlacesAppleMapsSettings`.
- **AP-D4 — What Apple Maps draws:** each located photo as its own thumbnail, grouped by MapKit's
  clustering (the newest photo's thumbnail and a count), and the current photo (the list's position, PM-D5)
  larger, never grouped. A tap on a photo opens it; a tap on a group zooms to it. The camera fits the
  library when the screen opens and on *Show all*, and otherwise moves only by the user's hand (PM-D5);
  the list follows the user's moves (PM-D7), from the same shared `PlacesMapViewModel`.
- **AP-D5 — With Apple Maps off on iOS, no map is created.** The map's place says what turning it on sends
  and offers *Use Apple Maps*; the list works as before. Tenshu maps on iOS Photos (MapLibre, a durable
  region store and B-4 streaming) are AP-3. ⚠⚠ **On macOS, with it off, no `MKMapView` is created**
  either: the map is Tenshu's own, as on Windows and Linux.

### 21.2 Phases

| Phase | What | State |
|---|---|---|
| AP-1 | iOS: the setting, the sheet's *Places* page (Apple Maps + *Find places by name online*), Settings row, Collections' *Map* tile, the SwiftUI screen over MapKit | built, §21.3 |
| AP-2 | macOS: the Compose desktop places map over a live `MKMapView` (the `MacLiveMapView` bridge needs points, thumbnails and an area callback), the row on the sheet's *Places* page and in Settings | built, §21.7 |
| AP-3 | iOS: Tenshu maps in Photos (MapLibre, durable regions, streaming B-4) | owed |

### 21.3 AP-1 as built (2026-12-19)

- **Shared:** `SetupSheet.Places` gains `appleMaps`/`appleMapsHere` and `mapOnlineHere` (iOS draws no
  map-online row: it streams nothing), with `known`/`allOn` over the rows a platform draws;
  `SetupSheet.Choice.appleMaps`; `SetupSheet.firstChoice`; `SetupSheetSource.setAppleMaps`, retried like
  the other two switches. `NoRegionsPlacesSetup` is the *Places* source where no region is offered: always
  a page (§21.4). `PlacesMapUiState.mapPhotos` is the photos behind `points`, one
  each, same order, same instance across moves (for pins with thumbnails).
- **iOS:** `PhotosPlacesMap` (the `UserDefaults` switch), `PhotosSetup.places()` and the four-argument
  `accept`, `PhotosSurface.placesMap()`. SwiftUI: page 2 of the sheet (*Next*, then *Done* answers both
  pages), `PlacesAppleMapsSection` in Settings, the *Map* tile, `PlacesMapScreen.swift`. The phone sheet
  rests at the shared `PLACES_SHEET_PEEK_FRACTION` and only its handle drags it, as on Android; it carries
  VoiceOver actions to raise and lower it.
- ⚠ **Not measured:** MapKit with tens of thousands of pins. Each located photo is one annotation; a
  library past a few thousand may need its points thinned before they reach MapKit.

### 21.4 Two corrections to the iOS sheet (2026-12-19)

- **Every iPhone gets the sheet, not only one with on-device AI.** Only the model features need it
  (Vision and the search model); the map does not. iOS used to install the sheet only where on-device AI
  was admitted, which left the *Places* page out on every other phone. Now a phone without it passes every
  capability as *not here*, and `SetupSheet.rows` answers "no rows" for a device that runs none of the
  features, without needing the model catalog (which such a phone cannot read). Its sheet is the *Places*
  page alone; SwiftUI already opens on it when there are no rows.
- ⚠⚠ **No *By the words* row on iOS.** Photos' own graph has no text index there (only Drive's has one),
  so its search never looks for words in photos (`PhotosSurface.search`, `searchText = false`). The row
  turned on a search that does not exist, and the setup then refused it (Vision's text reader is not an
  inference backend, so `FeatureSetup.needsNoModel` said nothing here could do the work), which left a
  *Finish setting this up* line with nothing to finish. `TEXT_IN_IMAGES` is now *not here* on iOS Photos,
  beside `TEXT_IN_DOCUMENTS`. A phone that answered the sheet before keeps both consent rows it wrote;
  they do nothing in Photos and are still read by Drive's index. Offering the row again needs a text index
  Photos can search (CAP-D4).
  ⚠ **Reversed the same day** by [`photos-ios-text-search.md`](photos-ios-text-search.md): Photos now
  binds its own photos-only index, its search asks it, and `FeatureSetup` counts Vision as needing no
  model (PTS-D6), so *By the words in them* is offered again on an iPhone with on-device AI. A phone
  without it is offered no text row.
- **The *Places* page no longer waits for a located photo.** It first appeared only for a library with
  one, which hid it from a new user, whose library is empty when the sheet comes (found on a phone with
  a one-photo library). On iOS it costs no read and downloads nothing, so it is always offered.

### 21.5 *Finding pets · Couldn't finish* with both models downloaded (found 2026-12-19, fixed)

On the iPhone the pets line failed although both its models were on the phone and its preflight had
passed. The files told the order: the pet embedder landed at 15:56, the animal detector at 16:01, and the
pets preflight verdict was written that same minute. `FeatureSetup` asks for the first pass the moment the
last download ends, but on iOS a model that has just landed is not a backend yet: it is compiled for
CoreML and checked (`AiReadiness`, `ios-on-device-inference.md`) first. With no other backend on the phone
yet (faces landed at 16:03), *Index now* refused with `noBackend`, and the setup turned that into
*Couldn't finish*. Faces, set up after, found the pets backend ready and started.

**Fix (`FeatureSetup.follow`):** a first pass refused for `noBackend` is asked again every
`BACKEND_RETRY_MS` (3 s) for up to `backendSettleMs` (2 min then, 10 now: §21.5a); the row reads *indexing* meanwhile, and only
a backend that never comes is a failure. Every other refusal fails at once, as before. Android and desktop
are unaffected in practice: their ONNX backend serves as soon as the file is there.
⚠ The reason a line failed is not shown on iOS, so this was read from the phone's model and verdict
files, not from the row.

### 21.5a *Looking through your photos* with no photo read (found 2026-12-20, fixed)

On the iPhone the search model passed its check at 18:33, and at 18:40 no index file existed, while the
strip still said *Looking through your photos*. Likely heat: iOS's own CPU report for Photos shows thermal
pressure 20 at 18:22, when People and pets had just become ready. The code has the path: a first pass refused for `notReady` (too warm, Low Power Mode, a low battery, not in front) was
never asked for again, and on iOS nothing else starts it by day.

- **`notReady` is asked again** every `DEVICE_RETRY_MS` (15 s) until the device allows it.
- **A setup waits for its own model** (`servedHere`). *Index now* starts once any model is there, so
  search's first pass could run for faces alone and count as done. For the same reason a pass that was
  already running when the model landed is waited out, not joined.
- **`BACKEND_SETTLE_MS` is 10 min, was 2:** the search model took about three on the phone.
- **The strip says which it is:** *Indexing 412 of 3,120*, *Preparing the model*, or *Waiting: too warm
  or low on power*; *Indexing your photos* only until the library is listed.

- ⚠⚠ **Done is a pass that went through the whole library** (`IndexProgressHolder.completedPasses`), not
  one that ended: a batch of new arrivals, or an automatic pass the start replaced, never ends a setup.
  A pass already running when the setup asks is waited out, since it may have begun without this
  feature's model or switch.
- **A pass that stopped short** is asked for again only if the device does not allow indexing at that
  moment (heat, power, Photos not in front), and goes on from the store. ⚠⚠ If the device does allow it,
  somebody stopped it, or iOS was low on memory: nothing but a press starts that again
  (`ForegroundIndexing`), and the line leaves.
- ⚠⚠ **Android: a pass the system stopped is still followed** (§23). WorkManager stops `ManualIndexWorker`
  for its own reasons (the 6 h limit, heat, quota) and runs it again later, and `allowManualIndexing` only
  knows the battery, so "the device allows it" said *done* there. While the unique work
  `manual-media-index` is still unfinished (`ManualIndexQueue`), the setup waits for it; the user's *Stop*
  cancels the work, and then the line leaves as on iOS.

⚠ Still open: with several features set up at once, a pass stopped on purpose ends only the setup that
started it; one still waiting its turn starts its own once.
⚠ Still open: a model check that a hot phone postpones past the 10 min also reads *Couldn't finish*,
though it would pass the next time Photos comes to the front.

### 21.6 Review fixes (2026-12-19)

- **The camera fits only on a new opening** (the screen opening, *Show all*), never after a re-read: a
  delete in the viewer re-reads the library and kept the list's area, so a re-fit left map and list
  disagreeing (PM-D5).
- **Every camera change after the user's move is theirs until the next fit**, and a double tap counts as a
  move: a fling's deceleration and MapKit's double-tap zoom used to leave the list on the old area.
- **A Places page read again with one switch unread stays up** (`SetupSheetState.refresh`): losing it on a
  phone with no feature rows left a *Continue* that only skipped. SwiftUI waits for the page before showing
  a sheet with no rows, since the rows and the page come on two streams.
- **A setup that waited for its backend counts only its own pass as done** (`FeatureSetup.follow` reads the
  finished passes again before each try): the progress is shared by search, people and pets.
- Not fixed on iOS, low: a group whose photos share one coordinate zooms in but never splits on the map;
  the list still opens them. macOS opens such a group's newest photo instead (§21.7).

### 21.7 AP-2 as built — macOS (2026-12-19)

- **Bridge.** `map-view-bridge.swift` gains a second hosted map, `PlacesLiveMap`, beside the route map: the
  same window embedding, frame, hide, dark, status and destroy calls (`HostedMap`), plus
  `tenshu_placesmap_*` for points, the current photo, a thumbnail and a fit. `MacLiveMapView.createPlaces`
  and friends are its Kotlin face over FFM. **Events are polled, not called back**: the map queues opens,
  thumbnail requests and the latest visible area per map, and Kotlin drains them every 50 ms
  (`nextPlacesEvent`). An upcall from the AppKit thread into the JVM was the alternative, and an area is
  only ever wanted as its latest value. ⚠ An open or a thumbnail request carries the generation of the
  pin list it was raised under, and `ApplePlacesMapController` drops one from an older list: a re-read
  renumbers the photos, and the new list reaches Kotlin before the map has it. A map's events are dropped
  once it is destroyed.
- **What it draws:** AP-D4, with MapKit's clustering. Thumbnails are asked for only when a pin is shown,
  loaded at 128 px, at most four at a time, kept in a bounded cache (400), and a failed load is asked
  for again the next time its pin shows. A group in one spot (all members within 50 m) cannot be split
  by any zoom, so a click on it opens its newest photo; any other group zooms to its members.
- ⚠⚠ **Only a user's move reports an area** (PM-D7), and **whose a change is comes from input, never
  from the camera**. A change that begins within 0.75 s of the user's mouse, scroll, pinch or key on the
  map (an app-local `NSEvent` monitor) is theirs, the zoom buttons included. Comparing the camera with the
  last fit's was tried first and failed: MapKit settles a fit and a resize after the call returns, so a
  window resize read as a move, narrowed the list and stopped refitting (review, 2026-12-19). A resize
  refits a map the user has not moved and leaves a moved one where it is. ⚠ **The fit happens on a new `PlacesMapUiState.opening` only**
  (creation counts as the first), never on a re-read: `ApplePlacesMapController`, as on iOS (§21.6).
- **Compose.** `ApplePlacesMap` (`:ui-map` desktopMain) owns the view; `PlacesAppleMap` is the
  `expect` in Photos with an empty Android actual, and `rememberPlacesNativeMap` decides between it and
  Tenshu's map from the switch, drawing nothing until the switch has been read. ⚠⚠ **A native view draws
  above all of Compose**, so `PlacesMapScreen` takes it as `nativeMap`, forces the side-by-side layout
  (never a sheet over the map), and the map hides while a Compose dialog, menu or popup is open, as the
  route map does (`ios-apple-maps-option.md` §8.6).
- **The switch.** `MacPlacesAppleMaps` over the app's own `Preferences` node (`app/tenshu/<appId>/basemap`,
  key `placesAppleMaps`; absence is off). It is bound only on macOS with the bridge in the build
  (`placesAppleMapsHere`), so Windows and Linux have no row, no sheet answer and no Apple code path. The
  sheet's row starts from `SetupSheet.firstChoice` and writes yes only on *Done*; Settings has the row
  above *Map online*. ⚠⚠ **The sheet keeps the user's answers when it is read again** (focus, a synced
  region, a landed model): it used to restart from `firstChoice` on every new `Sheet`, which re-ticked an
  unticked *Apple Maps*. `SetupSheet.carriedOver` keeps the edits, drops answers to rows the new sheet
  lacks, and lets *Apple Maps* follow `firstChoice` only until the user touches it. The page no longer
  jumps back either. Android's sheet is the same Compose code.
- **Tests:** `ApplePlacesMapControllerTest` (no view while off, one create, fit only on a new opening, a
  load failure made again a bounded number of times, §21.8), `MacPlacesAppleMapsTest`, `PhotoPlacesBasemapTest` (the places map is gated on its own
  switch and never on the hero election; Android has no path to it), `PlacesNativeMapTest` (unbound, unread
  and off never compose the Apple map), and the sheet's tests, a re-read sheet among them.
- **Seen on this Mac (dev run).** `TENSHU_PHOTOS_PLACES_FIXTURE=map` (or `sheet`) runs the real screen
  over forty fixture photos without a Control, in a dev run only: the sheet's row pre-selected, Apple Maps
  with groups and thumbnails, a group click zooming with the list following, a photo click opening it with
  the map hidden under the dialog and back after, and the switch turned off showing Tenshu's map in the
  same run. After the review fixes: a resize leaves the list on all forty and refits; a drag and the zoom
  button narrow it; *Show all* refits and the list stays whole; on the sheet (which the fixture re-reads
  every 3 s) an unticked Apple Maps stays unticked through re-reads and a refocus. ⚠ MapKit draws nothing while its window is covered, so a capture of a background window shows
  pins on an empty ground.
- ⚠ **Not exercised:** a packaged, signed Photos (the dylib is packaged and signed by the same
  `embedMasNativeLibraries` as the route map), a real library through Control, and libraries of tens of
  thousands of photos (each is one annotation, as on iOS, §21.3).

### 21.8 The map was an empty dark box after turning Apple Maps on (reported 2026-12-26, fixed)

**Reported on a packaged Mac build:** with the Tenshu map seen first, turning *Apple Maps* on left the
map's place black; closing the places map and opening it again showed Apple Maps.

- **What the black was.** Not MapKit: the plain Compose surface under the native view, with no view above
  it. `ApplePlacesMap` drew that surface with no chrome, so a map that had failed for good and a map still
  on its way looked the same, an empty box in the theme's background (near black in the dark theme).
- **Why there was no view.** `mapViewDidFailLoadingMap` before the first complete frame marks the view
  failed, `ApplePlacesMapController` removed it, and "a failure is final for this map" meant nothing made
  another until the screen was composed again. MapKit reports that failure for causes that pass by
  themselves. ⚠ **Inferred, not reproduced:** on the reporting Mac, GeoServices rewrote its network
  defaults and its active tile group within the half minute in which the switch was turned on
  (`~/Library/Caches/GeoServices`, 12:15:53 and 12:16:25, after the Tenshu map's first frame at
  12:14:57), which is the first `MKMapView` after days without one. A dev run on the same Mac minutes
  later, with that refresh done, drew Apple Maps every time: switched in place, opened after the switch
  through `KmpNavHost`, created hidden and shown later. Nothing in the Compose path differs between a
  first and a second opening.
- **The fix.** A load failure is no longer final at once (`AppleMapRetry`, shared with the route map): the
  failed view is removed and another is made after 3 s, then 15 s, then 60 s, and only the failure after
  the last is final. ⚠⚠ Bounded on purpose, never a loop against Apple; every pass still re-reads the
  switch, so off during a wait makes no view. A view that cannot be created at all is final at once, as
  before. While a retry is pending the surface says "Loading map…"; after the last it says "Map not
  available" (`BasemapChrome`), so the box is never unlabelled again.
- **So the next report can be read.** Each load failure writes one line to the app's diagnostics log
  (`applemap`, `apple_map_load_failed`: which map, and whether another view follows). The Apple path
  logged nothing before, which is why this one had to be inferred. ⚠ No coordinate or place in it.
- **The other direction and the route map.** Apple Maps back to Tenshu's map was checked in the same dev
  runs and was not affected: off destroys the view on the next pass and `PlacesMap` is composed in its
  place. The route map (`AppleLiveMapController`) had the same one-failure-is-final rule, with the route
  drawn on its surface instead of an empty box; it now retries the same way.
- **Tests:** `ApplePlacesMapControllerTest` (a map that did not load is made again without reopening the
  screen; the last failure is final; off while waiting makes no view; a view that cannot be created is
  final at once) and the same three for `AppleLiveMapControllerTest`.
- ⚠ **Not verified:** the fix against the real failure. It needs a Mac whose GeoServices configuration is
  stale, or a network that fails MapKit's first load; neither could be made on demand here.

## 22. Settings says what the features are, and an answer is stored last (2026-12-20)

**Reported on the iPhone:** Settings said only *Features*, over rows like *By what's in them*, which read
only under the sheet's *Find your photos*; and *Find places by name online* was off after a setup with
every switch on.

- **The group is *On-device recognition***, with *Objects and scenes*, *Text in photos*, *People* and
  *Pets*, each with the sheet's explanation and *On* or *Off · size*. The sheet keeps its own titles. Under
  it, one sentence: AI models on this device do this, and no photo is sent anywhere for it. On iOS *Models*
  is the group's last row; on Android and desktop the sentence names Control's Settings → Models. ⚠ It does
  not say a download turns a feature on: a download from Models asks first.
- ***Places*** holds the map's switches and the name lookup's.
- **Android and desktop:** both groups scroll with the settings. Pinned under them they left a small screen
  almost no room for the rest; only the legal links stay pinned. *Places* is drawn in
  every state: Apple Maps is kept on the device, and turning it off must not wait for Control.
- ⚠⚠ **`FeatureOfferAnswered` is written last** (`SetupSheetState.saveAnswer`): after every switch of the
  answer and backup are stored and the proxy was asked for the features. It was written beside them, and a
  yes not yet stored lives in that process alone, so a Photos that closed in between lost it for good. Now
  the same end brings the sheet back, with the switches already stored shown on.
- ⚠⚠ **A refused write is not stored** (`stored`, `GridMotionSettings.kt`): Control answers a write it could
  not make with a **returned** failure, and the switches took "nothing was thrown" for stored. A store that
  was not ready when *Done* was pressed therefore lost the yes with nothing tried again. Guard:
  `DeviceSwitchStoredTest`.
- ⚠ **Known limit:** features the proxy did not take keep their *Finish setting this up* line for this run
  only, since an older Control that cannot take them would otherwise bring the sheet back at every start. Guards: `theAnswerIsStoredOnlyAfterEverySwitchOfIt`,
  `theAnswerIsStoredOnlyAfterTheProxyHasTheFeatures`. ⚠ Which of the two happened on the phone is
  not known: its store cannot be read from outside.
- ⚠ **Known limit:** *Download maps* (Android, desktop) is not waited for, since it can wait days for Wi-Fi;
  a Photos that closes before the regions land forgets them, and Maps offers them.

## 23. Android catches up with the iPhone fixes (2026-12-20)

What the iPhone sessions fixed, checked against the shared Kotlin and Android and fixed there too.

- **A first pass Android stopped** keeps its setup line (§21.5a): `FeatureSetup` asks `ManualIndexQueue`
  whether the work is still queued, and only a finished or cancelled one ends the wait. A queued job
  cancelled before it runs again never reports, so it is asked every `DEVICE_RETRY_MS`.
  ⚠ A job that stays queued and never runs (Control never gets a session) keeps the line on *Indexing*
  for as long; that is chosen over a line that says done for a pass that never happened.
- **The strip no longer freezes when Control goes away mid-setup** (`SetupSheetState.pollUntilSettled`): a
  failed read used to end the polling, leaving a line on its last numbers. It now keeps asking while a line
  is under way. ⚠ Still open: an unfinished setup is held only in Control's memory, so a Control restart
  forgets it and the line leaves.
- **Turning the phone keeps the sheet's ticks and page** (`ChoiceSaver`, `rememberSaveable`). ⚠ The
  choice saves a marker even when nothing is on: `listSaver` keeps no empty list, and *Apple Maps* would come
  back ticked.
- **Collections groups the library off the main thread** (`workDispatcher`, as on iOS). ⚠ Still open: it
  rereads the library on every return to the tab.
- **Covers, faces and tiles keep their picture on return** (`DecodedPreviews`, 32 MB of decoded pictures):
  the first frame draws what was drawn last, and the picture is still loaded again, so a sharper one
  replaces it.
- **Readable on black:** the editor's selected tool and tab and the viewer's caption button use the dark
  scheme's primary in both themes (the light one is 2.85:1 on black); the viewer's subtitle is 90 % white
  and its top scrim holds 60 % black past the date.
- ⚠ "Too warm" cannot be said on Android or desktop: neither reads heat.
- Checked by tests and the emulator smoke run only; a system stop of the worker was not seen on a phone.

## 24. A new pairing asks again, and two steps everywhere (2026-12-21)

Found on a phone: *Forget this device* and a new pairing in Control, with Photos left running, did not bring
the sheet back.

- ⚠⚠ **A new pairing is a new device, and Photos outlives it.** Control mints a new device id while the apps
  beside it keep running. Two things held on to the old one:
  - `DeviceIdentity` kept the first id for the life of the process, so every per-device setting of Photos
    and Drive was read and written under a device that no longer existed. It now asks for each read, and
    an open stream (`ids`, `observe`) asks again when Control's connectivity or last sync time moves,
    and moves at once when any read through the same holder meets a new id. While Control does not
    answer, the last id stands in.
  - `SetupSheetState` remembered *answered* for the run. It now drops everything it holds (the answer,
    yeses not yet stored, the strip) when the id has moved, before it retries anything: a yes given to the
    old pairing is no answer for the new one.
  - ⚠⚠ A backup drain that began before the new pairing no longer moves the backup cursor
    (`BackupPreferences.cursorDevice`): the new device would skip files it never uploaded.
  - Photos declares the thumbnails it draws again for the new device, and the backup folder takes the new
    device's name.
  - The iPhone was not affected: a new pairing there builds a new graph, and a new sheet state with it.
- **The *Places* step is always there on Android and desktop too**, as on iOS since §21.4. It waited for a
  photo with a location, and the sheet is met while the library is still arriving, so a new device got one
  long page instead of two steps. Without a located photo the step has no *Download maps* row, and gains it
  at a later read.
- **A new user's empty library gets the sheet too**, on every platform (maintainer, 2026-12-21). It waited
  for the first photo. ⚠⚠ No realm yet and a locked realm also look like an empty library, so the answer
  counts as unknown there and no sheet shows (`realmAnswers`); nor does it over a feed still loading or one
  that failed. ⚠⚠ That decides the opening only: the first photo reloads the empty feed, and a sheet taken
  away for it would lose its ticks. A realm unlocked while Photos is in front is a cue to read again.
- **What stays different from iOS, and why:** Android has more rows because it can do more (backup, *By the
  words in them*, *Download maps*, *Load the map online*). *Also use mobile data* sits on the last step,
  because *Download maps* adds to its total. The buttons sit bottom right, as Android sheets do (§4).
- ⚠ **Still open:** `CalendarDeviceIdentity` is Calendar's own copy and still keeps the first id.

## 25. OB-7b — as built (2026-12-18): Linux and Windows say a setup

The maintainer's choice (2026-12-18): a notice on both, rather than refusing the op where none existed,
because a user will want to know which features came on whatever the risk. Both read the same board as
macOS (§20.1), with its ten-minute window, one notice per app and a new key per press.

### 25.1 Linux

- **Control posts it itself.** On Linux Control is its own tray, so there is no agent to ask: a loop
  (`LinuxFeatureSetupNotices`, composed in `Main.kt` on every Linux desktop), at the tray's ten-second pace, words each new notice
  (`FeatureSetupNoticeTexts`) and posts it over `org.freedesktop.Notifications` on the session bus
  (`LinuxDesktopNotifier`), with `desktop-entry` and icon `app.tenshu.control`.
- **Replace, don't stack:** a second press for the same app passes the first notification's id as
  `replaces_id`. **A click** (the default action, *Open Control*) raises the window, as the tray's *Open*
  does, but only for an id this process posted.
- ⚠⚠ **Not tied to the tray host:** a notification server is its own service, present on plain GNOME where
  no tray host is, so the loop is composed outside the tray (review: it first lived inside it, and so posted
  nothing without a host). A session with no server (a bare window manager) shows nothing, and nothing throws.
- ⚠ **A failed post is tried again** at the next tick: a notice is marked said only once posted (the server
  may not be on the bus yet at login). A lost bus connection is closed and opened again at the next post.
- ⚠ **English only**, like the rest of the Linux tray.

### 25.2 Windows

- The tray agent asks `featureSetupNotices` on its ten-second poll, beside pending requests and reminders, and
  posts a toast per new key (`Notifier.ReconcileFeatureSetups`), tag per app so a later press replaces. Words
  in English and German (`Strings`); the title from `TrayState.FeatureSetupNotices`. A click raises Control,
  as every agent toast does.
- An older daemon has no such method: the call answers nothing and nothing is posted.
- ⚠ **No toast where the agent is not the tray:** when Control draws its own notification-area icon (a dev
  run, or an agent the supervisor gave up on) or the agent has no package identity, nothing posts it.
- ⚠ The title names the app only when its attested caller id equals the catalogue's `WindowsPackage`; the
  same assumption Windows registration rests on.

### 25.3 Checks, and what is not checked

- Tests: `FeatureSetupNoticeTextsTest` (5: once per press, a failed post offered again, the Linux install-dir caller named from the
  catalogue, an unknown caller, oldest first), `TrayStateTests.FeatureSetupNoticesAreTitledByTheAppAndRowsWithoutAKeyAreDropped`.
- ⚠⚠ **The Windows agent was not compiled for this change**, and its xunit test was not run: the Windows CI
  lane has no runner, and no .NET SDK was on the Mac it was written on. It follows the agent's own
  patterns line for line, but the next Windows build is its first.
- ✅ **Linux, in the Lima VM (Ubuntu 24.04 GNOME Wayland, 2026-12-18):** a probe through the real session
  bus posted under *Tenshu Control* with its icon, and a second press **replaced** the first (one entry in
  GNOME's list). The branch's own Control (Gradle run, a VM-only hook adding one setup to the board) posted it
  from `Main.kt`'s loop, and activating it opened a Control closed to the tray, focused, with the handler run
  once. ⚠ GNOME sends one click's `ActionInvoked` **four times** (twice from the shell, twice from a second
  bus client): an id now raises Control once, found there.
- ✅ **A minimized window comes back on a click** (and on the tray's *Open Control*, the same `show()`): GNOME
  refuses to restore a minimized XWayland window for an app that is not in front, though both Compose and AWT
  know it is minimized, so clearing the flag did nothing. On Linux `Main.kt` hides and re-shows a minimized
  window instead, as a window closed to the tray comes back. Checked in the VM: minimized, then activated,
  it returned focused.
- ⚠ **Not checked:** a real Photos press with the packaged apps (the op's acceptance on Linux is OB-2's), KDE,
  and anything on Windows.
