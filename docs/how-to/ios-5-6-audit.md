# Guideline 5.6 audit of the iOS apps

**Status (2026-12-21):** a read-only audit at commit `19a4eb9c4`. Nothing here is fixed yet; each
finding names its smallest fix. Contacts is not covered: its fix is that commit.

**Where each app stands with Apple (the maintainer, 2026-12-21):** Control is approved. Drive,
Photos, Calendar and Fit are waiting for review. Contacts was rejected and is being resubmitted with
that commit. Timeline, Mia, Maps and Home are not submitted and will not be until they are ready;
their findings are being fixed in their own branches. Photos' fix is designed in
[`photos-ios-standalone-library.md`](../proposals/photos-ios-standalone-library.md).
⚠ Drive, Photos and Fit are in review with the findings below unfixed.

App Review rejected Control (2026-11-23), Drive (2026-12-11) and Contacts (2026-12-21) under
guideline 5.6, "features that appear to have been intentionally hidden during the review process",
without naming a feature. Each time the listing or its screenshots showed something the reviewer's
one fresh iPhone could not reach ([`app-store-release.md`](app-store-release.md) §4). This document
applies the same test to every other app.

## How to read this

**The reviewer's device:** one Tenshu app, no Tenshu Control, no account, no plan, no second device,
no other person, a Release build. They may install Control and sign in with the review account,
which gives a fresh, empty realm on the free plan. The phone sits on a desk for minutes.

**The test, per app:**

1. every screenshot in `store/<app>/listing.json`: reachable with content like the capture?
2. every feature line in the description and promotional text: reachable alone, and under the
   right heading?
3. Swift sources: UI left out on a condition, dead buttons, screens that can only be empty, empty
   states that do not say how to fill them;
4. `review/notes.txt`: does it explain an absence, or send the reviewer somewhere unreachable?
5. anything in the binary that reads as a switch on review conditions.

**Verdicts:** *clear* (nothing found that fits the pattern), *at risk* (the pattern is present but
off the listing's main line, or a reviewer could get past it), *will be rejected* (a listed
screenshot or a first-heading feature line cannot be reached).

| App | Pushable | Verdict | The one-line reason |
|---|---|---|---|
| Control | yes | at risk | the Apps tab that drew the first rejection is still shipped and still empty; the notes point at a video of it filled from a Mac |
| Drive | yes | fixed in code and listing (2026-12-22); a new build and a store push are owed | was: three of five iPhone screenshots show sync-only states; one needs a second person |
| Photos | yes | will be rejected | no way to add a photo in Photos; all nine screenshots show a filled library |
| Fit | yes | fixed in code and listing (2026-12-22); a new build, new captures, a site deploy and a store push are owed | was: two of three iPhone screenshots need sleep data or a moving, strapped recording; the notes describe a screen that never appears |
| Calendar | yes | clear | everything listed is reachable; three small items |
| Timeline | yes | fixed in code and listing; new captures and a device pass owed | was: no screenshot reachable, no manual entry or import on iOS, one tab fills only from Fit. See its section |
| Mia | yes | at risk (fixed in code and listing, 2026-12-21; not walked on a phone) | ships only after an app it can read is on the App Store; three screenshots owe a new capture |
| Maps | copy only | fixed, not yet submittable | a place can be added in Maps and opens on its map; the stub tabs are gone. Owed: captures, `listing.json`, a walk on a phone (MP5) |
| Home | no | will be rejected (4.2 first) | H2 to H4 fixed 2026-12-21; H1 is not fixable alone: nothing can be saved without a device a Hub reports |
| Mail | no | not submittable | a development build by design; no icon, no listing, no mail server baked in |

## What was and was not verified

- Every file and line below was read in the sources at this commit. Six parallel readers did the
  first pass; the findings in this document were then checked against the sources a second time.
- ⚠ **Nothing was built or run.** No Release build was walked on a phone.
- ⚠ **The screenshot images are not in git** (only their hashes). What a capture shows comes from
  `screens.json`, the capture code (`ios/<app>-ios/Screenshots/`),
  `web/apex/support-pages/stories.ts` and `docs/proposals/store-screenshot-stories.md`.
- Not established: whether Control and Drive are downloadable from the App Store today (X1, P1);
  what the relay answers a realm with no plan; whether iOS delivers a visit to a phone that has not
  moved; which entitlements file the archive signs Timeline with.

## Cross-app findings

### X1. The way to sync is "install Tenshu Control", and the apps offer no link to it

- ⚠ Closed 2026-12-29: Control is on the App Store and `TENSHU_CONTROL_APP_STORE_ID` carries its
  Apple ID, so builds archived since offer *Get Tenshu Control*. What follows is the state audited.
- `ios/ios-onboarding/onboarding.yml:28` set `TENSHU_CONTROL_APP_STORE_ID: ""`.
  `ios/ios-storage/Sources/ControlAppStore.swift:28` then returns nil, and every *Get Tenshu
  Control* is left out: `ios/ios-storage/Sources/RealmStorageBanner.swift:70`,
  `ios/drive-ios/Sources/SettingsView.swift:86`, `ios/drive-ios/Sources/CreateShareLinkSheet.swift:109`,
  `ios/drive-ios/Sources/ManageAccessView.swift:214`.
- The welcome screen handles it correctly: the row turns into a sentence and stays
  (`ios/ios-onboarding/Sources/ConnectToControlView.swift:111-127`).
- **What the reviewer sees:** every description, promotional text and review note says "add Tenshu
  Control, a free app". The app names it and gives no way to get it. If Control is not downloadable
  on review day, the whole *ADD SYNC WITH TENSHU CONTROL* section and every sync screenshot is
  unreachable.
- **Fix:** submit the others only once Control is released, archived with the id set (the rule in
  `app-store-release.md` §1). Until then, keep sync screenshots out of every listing.

### X2. Review notes that explain an absence

"That is expected" after a sentence saying a screen is empty is the wording that did not help three
times. It is in `store/photos/review/notes.txt:8`, `store/timeline/review/notes.txt:8,10`,
`store/mia/review/notes.txt:9,11`, `store/maps/review/notes.txt:6` and
`store/home/review/notes.txt:8`. Rewriting the note is not the fix; in each case the app or the
listing has to change, and the note then has nothing to explain.

⚠ The strip line "a strip says the data is saved on this iPhone only; that is expected" is in every
note and is not this pattern: the strip is shown, and it says why.

### X3. Nothing in the Release binaries switches on review conditions

- Only the `DebugHarness` configuration defines `DEV_HARNESS` (for example
  `ios/drive-ios/project.yml:160`, `ios/fit-ios/project.yml:178`). Every `-seedFixture`,
  `-shellDestination`, `-devShowContentUnprovisioned` and `-syncCapsuleScript` read is inside
  `#if DEBUG` or `#if DEV_HARNESS` (`ios/ios-onboarding/Sources/ControlSetUpGate.swift:44-49`,
  `ios/ios-shell/Sources/AdaptiveAppShell.swift:84-91`, `ios/timeline-ios/Sources/TimelineIosApp.swift:80-86`).
- The Kotlin overrides are gated on a debug binary (`DevRelayOverride.kt:21`;
  `TimelineLocalRuntime.kt:293` refuses the Takeout seed in a release binary).
- No remote flags. No client-side handling of the review account.
- Two leftovers, both inert, worth closing so the claim is structural:
  - `ios/drive-ios/Sources/DriveIosApp.swift:63` reads `-epcAutoConnectFromControl` outside any
    `#if`; its value is used only under `DEV_HARNESS`. Fix: wrap it.
  - `apps/drive/drive-shared-logic/src/iosMain/kotlin/app/tenshu/drive/ui/share/ShareHost.ios.kt:10-11`
    reads `TENSHU_SHARE_HOST` with no debug-binary check; it only changes a share link's host. Fix:
    add `Platform.isDebugBinary`.
- The mock repositories and screenshot fixtures (`installFakes`, `installMock`,
  `PhotosScreenshotFixture.kt`) are linked into the release frameworks and called only from debug
  Swift. Low risk; noted because a symbol dump shows them.

### X4. `app-store-release.md` §1's table is stale

- Photos is in `PUSHED_APPS` and has screenshots, but the table still says "hold back". The
  hold-back reason is still true (P1).
- Maps: "the map shows only the bundled Florence demo tiles" and "region download says it is not
  available" are no longer true. Region download is real; the alert shows only on a failure.
- Fit: "Apple Health import, record and save a workout: submit" leaves out that the listing's
  screenshots show more than that (F2, F3).
- Timeline and Mia are in `PUSHED_APPS`; §5.1 lists six pushable apps.

## Control: at risk

The listing is clean: no screenshot and no description line shows Apps, Data or Home. The binary
still carries the tab that drew the first rejection.

**Screenshots** (`store/control/listing.json:8-9`). The walk taps through the real onboarding with
no launch argument and no fakes. `01-welcome`, `02-protected`, `03-recovery`, `04-add-device`,
`05-devices`, `06-settings` and `08-sign-in` are reachable alone. `05-storage` (iPhone) and
`07-storage` (iPad) were captured after a sign-up: reachable by taps with the review account, not
with no account.

| # | Finding | Where | What the reviewer sees | Smallest fix |
|---|---|---|---|---|
| C1 | The Apps tab can only be empty on iPhone | `ios/control-ios/Sources/ControlIosApp.swift:615-618`, `ios/control-ios/Sources/AppsView.swift:36-37`; the capture code skips it for this reason, `ios/control-ios/Screenshots/ControlScreenshots.swift:298-299` | a tab reading "No apps installed.", also with Drive installed beside it | take the tab out of the iOS shell until iOS apps register; or replace the text with where apps come from |
| C2 | The notes point at content the reviewer cannot reach | `store/control/review/notes.txt:1-3` | a video in which Home, Data and Apps are filled "from a Mac in the same realm" | delete those sentences; say what one device shows |
| C3 | Settings → *Connect an app* is a dead end | `ios/control-ios/Sources/SettingsView.swift:90-99`; its text sends the user to "Connect to Control" in Drive (`ios/control-ios/Sources/EpcAppPairingView.swift:188`), which is compiled only under `DEV_HARNESS` (`ios/drive-ios/Sources/EpcPairingView.swift:5`) | a QR code and a wait that never ends | remove the section from Release; it is not in the listing |
| C4 | The Data tab's empty state says nothing | `ios/control-ios/Sources/DataView.swift:45-47` | "No realm data yet." | one line saying the Tenshu apps on this realm fill it |
| C5 | Home's empty state names only paired devices | `ios/control-ios/Sources/HomeView.swift:124-126` | "Sync activity from your paired devices will show up here." | also name apps on this iPhone |
| C6 | Storage usage is left out without a plan | `ios/control-ios/Sources/ServicesView.swift:127`; `store/control/en-US/description.txt:21` promises "how much you use" | "No plan", an explanation and the sign-in link, no usage section | keep the section with a line saying it shows once sync is on; add the sign-in step for the storage frame to the notes |

**Fine:** the sign-in link is offered whenever the realm is unfunded
(`ios/control-ios/Sources/ServicesView.swift:95`; the old `sourceKey == "none"` gate is gone).
Shares explains its empty state. Nothing is keyed on the store id. Every step label in the notes
matches the Swift strings.

## Drive: fixed in code and listing; a store push is owed

**Status (2026-12-22):** D1 to D6 below are fixed in the tree, not in the build or the listing Apple
holds. What changed:

- **D1 to D3, the strict reading.** Both App Store slots now show `01-files`, `02-photos`,
  `03-preview`, `04-file-actions`, `05-add`: plain captures, every one reachable alone. The
  iPhone's captioned story (`ios/iphone69framed/…`, with backup, share link and the shared folder)
  is still published and still in the manifest; it is no longer in `listing.json`. ⚠ Bringing two
  of its frames back is the narrower reading described under *How strict the verdict is* and needs
  that paragraph's four conditions first.
- **D4.** Without a plan the Shared tab ends with a line saying that sharing needs sync and where
  sync comes from (`SharedView.needsSyncNote`), in both wordings (Control installed or not).
- **D5.** The notes' sync sentence is in the order Control shows it, in every app.
- **D6.** Turning Photo Backup on needs a *confirmed* plan (`SyncAvailability`), with or without
  Control, so the switch no longer asks for the photo library on a realm that cannot back up; with
  Control installed the line under the disabled switch says to set up storage there. ⚠ A backup
  that is already on keeps its live section whatever the plan (`SettingsView.backupOn`): it is the
  only place that turns it off, and there it reads "Paused: no storage plan". "Paused: storage
  full" is left for a full plan (`DriveBackupSurface.statusCopy`, key `paused_no_storage`).

Not verified: anything with a plan (the live switch, the two pause sentences) needs a sign-in. The
maintainer owes a new build and `store-push.sh drive` for any of this to reach review.

**As audited on 2026-12-21, before those fixes:**

The code follows "show and explain" as `ios-standalone-first-launch.md` §9.11 says. The listing does
not follow the rule the Contacts fix wrote down.

⚠ **How strict the verdict is.** It applies `app-store-release.md` §4 literally: every screenshot
reachable "with no account". That margin is ours; no rejection stated it. What the three rejections
support is narrower: the reviewer could not reach the thing at all. Read that way, D1 splits in two:

- `06-share-folder` (a second member) can never be reached by a reviewer and has to go.
- `03-backup` and `04-share-link` (iPad `06-share-link`) are reachable on one device with Control
  and the review account. They are defensible once Control is downloadable, the app links to it
  (X1), the notes walk the exact steps to each frame, and the sync frames come after the standalone
  ones with captions that say they need sync. Control is approved; X1's store id is still unset.

**Screenshots** (`store/drive/listing.json:8-9`). `01-files`, `02-photos`, `03-preview`,
`04-file-actions`, `05-add` and `05-viewer` are reachable alone: they were seeded by `-seedFixture`
through the same ops as the "+" menu. The rest:

| # | Finding | Where | What the reviewer sees | Smallest fix |
|---|---|---|---|---|
| D1 | Three of five iPhone screenshots show sync-only states | `store/drive/listing.json:8` (`03-backup`, `04-share-link`, `06-share-folder`); captured on a funded realm with a second member (`docs/proposals/store-screenshot-stories.md:392-460`) | a disabled backup switch (`ios/drive-ios/Sources/SettingsView.swift:66-77`); a "needs sync" text after *Generate Link* (`ios/drive-ios/Sources/CreateShareLinkSheet.swift:104-106`); a Share screen with only "You / Owner" (`ios/drive-ios/Sources/ManageAccessView.swift:69-78`). The member row is unreachable even with Control and the review account | iPhone slot becomes `01-files`, `02-photos`, `03-preview`, `04-file-actions`, `05-add`. At least drop `06-share-folder` |
| D2 | One iPad screenshot needs a plan | `store/drive/listing.json:9` (`06-share-link`; `store/drive/screens.json:13`) | the "needs sync" text instead of a link | remove it from `ipad13.screens` |
| D3 | Folder sharing is in a screenshot and nowhere in the description | `store/drive/en-US/description.txt` | a listed feature with no words | goes away with D1 |
| D4 | The Shared tab is empty alone and does not say why | `ios/drive-ios/Sources/PairedAppView.swift:77-81`; `ios/drive-ios/Sources/SharedView.swift:147`, `:260`, `:414` | "You haven't shared anything yet.", "Nothing shared with you yet.", "No connected contacts yet." | one footer line without sync, reusing the "Sharing needs sync" sentence |
| D5 | The notes have one step out of order | `store/drive/review/notes.txt:13` | "Sign in or create" named after the phrase; in code *Turn on sync* leads to Services, whose *Sign in or create* row opens the flow that shows the phrase first | reorder the sentence (the same sentence is in every app's notes) |
| D6 | Backup reads "Paused: storage full" with Control installed and no plan | `ios/drive-ios/Sources/SyncAvailability.swift:28-31` | the live switch asks for full photo access, then gives the wrong reason | key the live switch on a confirmed plan, or give no-plan its own wording |

**Fine:** both tabs, the "+" menu, the row menu (Share or Share Link, Rename, Move, Delete) and the
folder toolbar Share are always shown. Every line under *WHAT YOU CAN DO* is reachable alone, and
the sync features sit under the sync heading. The notes no longer describe anything as absent.

## Photos: will be rejected

Photos cannot put a photo into itself. The only source is Tenshu Drive on the same phone.

**Update 2026-12-21, after the audit:** P1, P4 and P5 are fixed in the tree, not in the build Apple
has: *Add Photos* on the system picker (empty Library and Settings → *Library*), the description and
the notes rewritten. P2 follows for every frame but `03-search`. P3, P6 and P7 are open. Design and
as-built: [`photos-ios-standalone-library.md`](../proposals/photos-ios-standalone-library.md) §5.1.

| # | Finding | Where | What the reviewer sees | Smallest fix |
|---|---|---|---|---|
| P1 | No import in Photos | no `PHPicker`, `PhotosPicker`, `fileImporter` or camera anywhere in `ios/photos-ios/Sources`; empty state at `ios/photos-ios/Sources/LibraryScreen.swift:309-314` | "No Photos Yet … Turn on backup in Drive.", no button, and it names the route that needs sync | an *Add Photos* button (empty state and toolbar) opening the system picker, which needs no permission, writing through the op Drive's *Choose Photo* uses (`ios/drive-ios/Sources/FilesView.swift:710`) |
| P2 | All nine screenshots show a filled library | `store/photos/listing.json:8-9`; the iPhone set is a funded 114-photo story realm, the iPad set is seeded by Drive's `-seedFixture` | none of them | follows from P1 |
| P3 | `03-search` shows description search | caption "Search what's in your photos, on your device"; `store/photos/en-US/description.txt:13` claims only search by file name. The feature needs a model download and a capable device | a search field that finds nothing | drop the frame, or add the description line with its requirements |
| P4 | The description contradicts itself | `store/photos/en-US/description.txt:3-5`: *WORKS ON ITS OWN*, then "Install Tenshu Drive on this iPhone too". Lines 8, 9, 11 and 12 under *WHAT YOU CAN DO* need a photo | an app that says it works alone and asks for another | follows from P1; until then this is also a 4.2.3(i) rejection, the one Drive 1.0.1 got |
| P5 | The notes | `store/photos/review/notes.txt:3` against `:11`; `:8` explains the absence; `:11` names a *More* menu that holds About, Captions and Revert, while add-to-album and trash are bottom-bar buttons *Add to* and *Bin* (`ios/photos-ios/Sources/PhotoViewerScreen.swift:486-534`) | steps that do not match the screen | rewrite after P1 |
| P6 | A first-run *Set up Photos* cover opens over the empty library | `ios/photos-ios/Sources/LibraryScreen.swift:231-238` | model downloads offered for a library that holds nothing; the notes do not mention it (not confirmed on a standalone realm) | mention it in the notes; consider holding it until the first photo |
| P7 | Failure copy names Control on a phone without it | `ios/photos-ios/Sources/LibraryScreen.swift:323` | "Photos can't reach Tenshu Control right now." | reword for the standalone case |

**Added 2026-12-22 (Phase 2, not in any build Apple has):** Settings gains a *Backup* section whose switch, *Back up my photos*, is shown on a phone with no storage plan as off and disabled, with a sentence saying it needs sync; it is never hidden. The first tap that turns it on is the app's only request for the photo library. `store/photos/review/notes.txt` describes this for a reviewer on one device. Not seen on a device: `photos-ios-standalone-library.md` §9.

**Fine:** tabs, the Settings gear, Favourites, Duplicates, Map, Albums, Trash and every Settings row
are always shown; rows that need a model are shown and explained. Album create, rename and delete
work alone.

## Fit: fixed in code and listing; new captures, a site deploy and a store push are owed

**Status (2026-12-22):** F1 to F7 below are fixed in the tree, not in the build, the listing or the
site Apple sees. What changed:

- **F1, F6.** The notes no longer describe the first-run chooser, and call the first tab "Home".
- **F2.** Both slots show `01-home`, `03-workout`, `02-history`, `05-browse`; the sleep frames
  are out. ⚠ `07-profile` is left out until it is captured again: the published capture shows the
  old Profile ("Batch import", the detection line). The notes say that sleep and the other health figures come from Apple
  Health only and what their cards look like without it. ⚠ `01-home` still shows a night's sleep:
  defensible only because the notes name the import that fills it.
- **F3.** A sample run with a route and heart rate, inside the bundled Florence basemap so its
  map draws as in the screenshot, is in `web/apex/public/samples/`, and the notes
  give its address and the import path. ⚠⚠ The address answers only after an apex deploy: push the
  notes after the deploy, never before. The site sends it as a download (`Caddyfile`); whether
  Safari on a phone then lists it under "Downloads" is untested. `ActivityFileParserTest` pins that the file imports with
  both streams. Profile's row is now "Import a file" under "Files", and the screen's first button
  reads "Choose a file".
- **F4.** "steps" while recording, "laps" and "water" are out of the App Store description.
- **F5.** No auto-detection switch on iOS; Fit's own source reads "Workouts you record in Fit"
  and "Always on", with no word of detection or entry by hand.
- **F7.** The *Data sources* row has no chevron and says where the list is; History's and a
  category's empty state say how they fill.

Walked on an iPhone 17e with no Health import: Home, History, Sleep, Profile, the import screen
and Fit's own source read as above. Not verified: picking the sample file on the phone, and
anything with Health data.

**As audited on 2026-12-21, before those fixes:**


Recording and saving a workout works alone. The iPhone screenshots show more than a desk phone can
produce, and the notes describe a screen the build never shows.

| # | Finding | Where | What the reviewer sees | Smallest fix |
|---|---|---|---|---|
| F1 | The notes' step 3 describes a screen that never appears | `store/fit/review/notes.txt:8` and the "(see 3)" clause; `ios/fit-ios/Sources/FitIosApp.swift:223-226` shows it only when `onboarded` is false, and the real repository answers true (`apps/fit/fit-shared-data/src/commonMain/kotlin/app/tenshu/fit/data/FitProjectionRepository.kt:569`) | no "Apple Health / Import a file / Start fresh" chooser | delete step 3 and the clause |
| F2 | The sleep screenshot is unreachable | `store/fit/listing.json:8` (`04-sleep`; iPad `06-sleep`); sleep has no manual entry and comes only from Apple Health or sync | a dimmed card (`ios/fit-ios/Sources/BrowseView.swift:75-77`) and "No data yet. Import or record data to see it here." (`ios/fit-ios/Sources/CategoryDetailView.swift:194-202`) | swap the frame for the record screen; or add manual sleep entry |
| F3 | The workout screenshot needs movement, a strap or a file | `store/fit/listing.json:8` (`03-workout`); a still recording saves, but the map needs two fixes and the chart a strap (`ios/fit-ios/Sources/WorkoutDetailView.swift:56-68`) | a workout with a duration and nothing else | host a sample `.gpx` with heart rate on the support page and name the import path in the notes; relabel the *Google Takeout* row (`ios/fit-ios/Sources/ProfileView.swift:114-131`), which is also the `.gpx` and `.tcx` entry |
| F4 | Description lines the iOS app never renders | `store/fit/en-US/description.txt:7` "steps as you go" (the live screen shows time, distance, pace and bpm, `ios/fit-ios/Sources/RecordView.swift:190-197`); `:12` "laps" (never populated on the real path); `:10` "water" (imported, shown nowhere) | a listed feature that is not there | take the three words out |
| F5 | *Detect activities automatically* does nothing on iOS | `ios/fit-ios/Sources/DataSourceDetailView.swift:41-59`; `store/fit/claims.md:64` says it only stores a preference. The same screen says workouts can be entered "by hand", for which iOS has no UI | a switch with no effect | drop the toggle on iOS and trim the sentence |
| F6 | The notes call the first tab "Today" | `store/fit/review/notes.txt:9,12`; the tab is *Home* (`ios/fit-ios/Sources/FitIosApp.swift:305`) | a label that is not on screen | rename in the notes |
| F7 | Small | a *Data sources* row with a chevron and no action (`ios/fit-ios/Sources/CategoryDetailView.swift:169-183`); History's empty state gives no hint (`ios/fit-ios/Sources/HistoryView.swift:24-26`) | | make the row navigate; add a hint |

**Fine:** all five tabs are always shown. The Apple Health button is left out only where HealthKit
is missing, with a sentence in its place. No Health Connect or Google Fit wording on iOS. The
labelled sample importer is test-only.

## Calendar: clear

**Status (2026-12-22):** K1 to K4 below are fixed in the tree. K1: the notes' step 5 gives a sample
calendar served from the site (`web/apex/public/samples/`, pinned by `HostedSampleCalendarTest`),
for the subscription; the import is reached with a file the app itself exports, because Safari may
open an `.ics` in Apple's own sheet instead of saving it. ⚠⚠ The address answers only after an apex
deploy: push the notes after it. K2: the Reminders section keeps a "Reminders are on" line. K3: the empty
agenda says "Tap + to add one." K4: `screens.json` has a `story` block for the framed frames. Walked
on an iPhone 17e for K2 and K3; subscribing to the sample is untested until the deploy.

Every line under *WHAT YOU CAN DO* is reachable by taps on one device with no account. Nothing in
the app or the listing depends on another person or another app. The notes' labels match the
sources and describe nothing as absent.

| # | Finding | Where | Smallest fix |
|---|---|---|---|
| K1 | The subscribed-calendars screenshot needs an address the reviewer must bring | `store/calendar/listing.json:8` (`02-calendars`); the sheet is an empty field (`ios/calendar-ios/Sources/CalendarsScreen.swift:229-248`) | put one public holiday `.ics` address in the notes' step 5 |
| K2 | The Reminders section disappears once permission is granted | `ios/calendar-ios/Sources/RemindersPermissionSection.swift:26-29`, while the notes send the reviewer there | keep a "Reminders are on" line; the welcome screen's own comment warns against a row that vanishes when tapped (`ios/ios-onboarding/Sources/ConnectToControlView.swift:106-108`) |
| K3 | Empty states do not say "tap +" | `ios/calendar-ios/Sources/CalendarAgendaView.swift:117-124` | one more sentence |
| K4 | `listing.json` names frames `screens.json` does not describe | `02-calendars`, `04-import` (and Fit's `04-sleep`) are documented only in `stories.ts` | add them to `screens.json` |

## Timeline: fixed in code and listing; new captures and a device pass are owed

**Status (2026-12-21):** T1 to T8 are worked through below. Timeline is not being submitted yet; what is still owed before it is,
is listed at the end of this section.

All six screenshots needed recorded visits and moves, and the iOS app had no manual entry and no
import.

| # | Finding | Verified in the sources | What was done |
|---|---|---|---|
| T1 | No screenshot was reachable | yes: the listing's six frames come from a debug-only Takeout seed, and the empty state offered nothing to tap once recording was on | Turning on *Record places and trips* now adds the place the phone is at as a visit, shown as the "now" row; Home's and Places' empty states have *Add this place* (`timeline-movement-capture.md` §41). `listing.json` is cut to `01-today`, `05-places`, `06-place` |
| T2 | A desk phone recorded nothing | yes: `IosLocationCapture` wrote a visit only from a `CLVisit`, which iOS delivers after the user has left | T1's change. iOS's later report of the same stay lands on the same row (§41.2) |
| T3 | The Activities tab can never fill in Timeline alone | yes: it reads Fit's workout rollups | Kept, and it now says so: "Workouts you record in Tenshu Fit appear here … Timeline itself records places and trips". Not taken out: on one iPhone the first-party apps share one store, so the tab fills as soon as Fit has a workout, with no sync and no account. The description does not mention it |
| T4 | Description lines sat under *WHAT YOU CAN DO* that one device cannot reach | yes | A new heading, *AS YOU MOVE*, takes the feed of trips, the journey suggestion, Always access and merging two places. *WHAT YOU CAN DO* keeps what a phone at a desk reaches by taps. German follows |
| T5 | *Recognise places by Wi-Fi* was shown and inert on a device | yes: `project.yml` signs every `iphoneos` build, the archive included (`scripts/ios-archive.sh` overrides nothing), with `Timeline.device.entitlements`, where `wifi-info` is commented out | The switch is left out until the entitlement is on: Settings shows it only when `TenshuWifiRecognition` in `project.yml` is `true`, to be set together with the entitlement. Not enabled here: the capability has to be turned on for the App ID in the developer portal first, and a build that declares it without that does not sign |
| T6 | A false "Can't reach Tenshu Control" bar on a fresh realm | the mechanism, yes; the failing read was not reproduced (nothing was run on a simulator with a fresh realm) | `TimelineProjectionRepository` took any failed read for Control being gone. On iOS route 1 the proxy is in the app's own process, nothing probes, and the flag stood for the life of the process. The route-1 repository is now built with `proxyInProcess = true`, and a failed read there is logged and shown as empty, never as an outage. In a provisioned Release build the bar, and with it the *Set up* path that ended at "Tenshu Control isn't installed on this iPhone", can no longer be raised by a read |
| T7 | The map screenshots show a map only central Florence gets | yes | Not fixable in copy: needs new captures (owed, below). The two route frames are off the listing |
| T8 | The notes explained the absence | yes | Rewritten: six steps on one device, each listed screenshot named in its step |

**Still owed before Timeline is submitted**

1. ⚠⚠ **A device pass of §41.** Nothing here was run on an iPhone. Turn recording on at a desk,
   check the "now" row, the place and its detail; then leave, and check the stay is one row with
   its real length (`timeline-movement-capture.md` §41.3).
2. ⚠⚠ **New captures of `01-today`, `05-places` and `06-place`.** The published captures under those
   names are the seeded fortnight in Florence: a day of walks, a list of places, a place with three
   visits on the Florence extract. `listing.json` names them because `store-listing.py check`
   accepts only published keys; a push before the re-capture would list exactly what T1 and T7
   describe. They have to show what one device shows: one visit marked "now", one place, and the
   place's detail as a phone outside the bundled extract draws it (empty tiles with a pin, or Apple
   Maps once elected). The capture walk (`TimelineScreenshots.swift`) still drives the six-frame
   seeded story and needs a one-device walk; the simulator delivers no `CLVisit`, but
   `simctl location` gives `requestLocation` a fix, which is all §41 needs.
3. **T6's failing read.** The read of an empty place-service collection that came back as an
   internal error is not diagnosed (`store-screenshots.md` §3f); it now costs an empty list for
   that read and no banner. ⚠ That is the price of T6's fix: on iOS a failed read of a timeline
   that has history is drawn as an empty one, with only a `read_failed_in_process` line in
   Diagnostics to say so. A failure state of its own on the iOS screens is owed.
4. **A place outside a downloaded region draws on empty tiles** (`TimelineMapHero.swift`, B-4).
   The reviewer's place detail is a pin on a blank map until they pick Apple Maps in the card under
   it. Worth a sketch or a plain card before submitting.
5. **X1 applies:** the notes' sync paragraph names Tenshu Control; submit only once Control is
   downloadable.
6. The shared banner's *Set up* still ends at "Tenshu Control isn't installed on this iPhone"
   (`ios/ios-onboarding`, shared with the other apps). Timeline no longer reaches it in a
   provisioned Release build; the screen itself is unchanged.

## Mia: fixed in code and listing; ships only beside a released app it can read

**Status (2026-12-21):** M2, M3, M5 and M6 are fixed in the app, M1 and M4 in the listing. ⚠ Nothing
was walked on a phone or a simulator; the Swift was compiled (`scripts/ios-smoke.sh --build-only mia`)
and the answer sentences are pinned by `MiaPhotoSearchHomeTest`.

Mia creates no data. Alone, a question that is understood finds nothing: "Nothing matched."
(`apps/mia/mia-shared-logic/src/commonMain/kotlin/app/tenshu/mia/data/TenshuConversationRepository.kt:285`).
That is not changed, and cannot be without inventing data or adding a model. What changed is that the
app and the listing now say so before the user finds out: the second intro page, the empty chat and
Settings each say that Mia answers from the other Tenshu apps on the device, naming Tenshu Calendar.

⚠⚠ **Release precondition.** Mia is submitted only once an app it can read is released on the App
Store, and the review notes name that app. The notes name Tenshu Calendar (waiting for review on
2026-12-21). If another app is released first, the notes' steps, the description's example and the
listing's first screenshot move to that app together.

| # | Finding | What was done | Still owed |
|---|---|---|---|
| M1 | The first four screenshots need other apps' data | `store/mia/listing.json` lists `04-calendar`, `06-history`, `01-welcome` for both slots: the calendar answer beside Tenshu Calendar, and two screens reachable alone. `review/notes.txt` walks each one on one device with no account | the three captures (below); the files, photos and workouts frames come back one at a time, each when its app is released and the notes walk it |
| M2 | Four "Coming soon" rows in Settings | removed (`ios/mia-ios/Sources/MiaSettingsView.swift`). Settings holds *Speaking to Mia*, *What Mia reads*, the privacy policy and the licences | none |
| M3 | The intro promises what does not exist | three pages rewritten (`OnboardingView.swift`): what Mia does, that it reads the other Tenshu apps and finds nothing alone, and that questions stay on the device. No widget, Siri, voice identification or model settings | none |
| M4 | The description contradicts itself | *WORKS ON ITS OWN* is now *NEEDS ANOTHER TENSHU APP*, its own heading, first; "early preview" is gone and the limits stand under *WHAT MIA DOES NOT DO*; promotional text and notes follow (en-US, de-DE) | the Play listing (`store/mia/play/`) still says "An early preview"; Android was not in scope |
| M5 | The microphone is left out, not disabled | drawn as `mic.slash`, and a tap opens an alert with the reason (`ChatView.swift`); Settings carries the same sentence | none |
| M6 | Some answers send the user to another app's Settings | the three photo refusals an iPhone can meet say "If you have Tenshu Photos installed, …" and open with "I can't search your photos" (`AskMiaImplementation.kt` `inPhotos`). The document refusal on iOS is always `noIndex`, which names no app. The Control and "Mia's settings" sentences belong to Android, desktop and the withheld actions, and are not reachable on iOS | none |

Beyond the findings: every new string has its German, and the intro, Settings and microphone
strings, which had none, are in `Localizable.xcstrings` now. History's empty state says how it fills.

**Owed before a submission:**

1. **Three new captures**, en and de, iPhone and iPad: `01-welcome` (the empty chat's text
   changed), `04-calendar` and `06-history`. ⚠ The committed `04-calendar` was taken on a funded
   realm seeded by three apps, and `06-history` is titled "Show me my tax files", a question the
   notes no longer ask. Capture them the way the notes describe: Calendar and Mia only, no sync,
   the calendar question first.
   ⚠⚠ **The walk cannot do that yet.** `ios/mia-ios/Screenshots/MiaScreenshots.swift` still
   requires the dev lab's funded realm, waits for the sync strip to go, asks the files question
   first and asserts History's row is "Show me my tax files"; `scripts/store-screenshots.sh mia`
   seeds Drive and Fit before it. It needs a review mode: Calendar's seed only, no dev lab, no
   wait for sync, the calendar question first.
   ⚠⚠ **Nothing stops a push of the stale three**: the manifest still holds them under the same
   names, so `store-listing.py check mia` is green. Push Mia with `--no-screenshots` until the new
   captures are in the manifest.
2. **A walk on a phone** of the notes' seven steps, Release build, Calendar and Mia from the store
   or TestFlight. Not verified: that Mia reads Calendar's event with no Control and no plan (the
   old notes claimed it; `mia-query-layer.md` §19 says Mia was never asked on a real device);
   whether Mia shows "Welcome to Mia" after Calendar set the device up (the notes say "if");
   Calendar's exact field labels in step 2.
3. **The support page.** Both descriptions end in `tenshu.app/apps/mia/support/ios/…`, and
   `web/apex/content/apps/` has no `mia` folder, so the page may not exist. App Store Connect
   needs a working support URL.
4. **A grant revoked on another device.** `QueryPlanner` then answers "I'm not allowed to read
   your …. You can turn that back on in Mia's settings.", and Mia on iPhone has no grant
   switches. Not reachable on a fresh device (every source is granted by default), so it is not a
   5.6 risk; the sentence needs a platform seam in `:mia-service`, or the switches on iOS.

**Proposed, not built:** an answer that says where to look when a source is empty. "Nothing
matched." is the same sentence whether Calendar holds no event next week or Calendar is not on the
phone. Mia cannot see installed apps, but it can see that a source has no rows at all, and could
then answer "Your calendar is empty. Calendar events come from Tenshu Calendar." That is a change to
`AskMiaImplementation.kt`'s answer path on every platform (a count read per source, and §14.1's
verdict rules apply), so it is a decision for the maintainer and not part of this fix.

## Maps: fixed in code and copy; not submittable until captured (not pushable yet)

**Status (2026-12-21):** MP1 to MP4 are fixed on the branch that carries this section; MP5 is owed.
The table is the audit as it was read at `19a4eb9c4`; what changed is under it. The design record is
[`maps-app.md`](../proposals/maps-app.md) §7.2.

No place could be created in Maps, and the map is drawn only on a place's detail screen.

| # | Finding | Where (at `19a4eb9c4`) | State |
|---|---|---|---|
| MP1 | No place, so no list, no detail, no map | `ios/maps-ios/Sources/PlacesView.swift:85-95`: "No places yet. They appear as Timeline records the places you visit." | **fixed**: *Add a place* |
| MP2 | Three of four tabs are stubs | Saved: "the store has no field for one yet" (`PlacesView.swift:104-116`); For you: "Nothing suggested yet." (`:143-151`); Contribute: two cards with no action (`:278-290`) | **fixed**: out of the iOS shell |
| MP3 | The notes explain the absence and send the reviewer to Timeline | `store/maps/review/notes.txt:6,9` | **fixed**: rewritten as steps that reach content |
| MP4 | Two region picker messages are wrong | a catalogue failure shows as an empty list; any failed download reads "Download isn't available yet" (`ios/maps-ios/Sources/RegionPickerView.swift:100-110`) | **fixed**: one message each |
| MP5 | No iOS captures, no `listing.json` | `store/maps/screens.json` | **owed**: see below |

### What changed

- **MP1, *Add a place*.** The list has an *Add a place* button. It opens a map with a fixed pin
  (`AddPlaceView.swift`); the user moves the map, types a name and taps *Save*, and Maps opens the
  new place, whose detail draws the map. The place is a `:place-service` row written through the
  existing `recordPlace` op, so nothing stored changed shape (House Rule 9 does not apply) and it
  syncs like a place Timeline records. The detail has *Rename*.
  - *Why this and not a browsable map screen:* adding a place needs a browsable map anyway (the
    pin has to come from somewhere, and Maps does not use location), so the one sheet gives both,
    and only a place makes the list, the detail and the listing's "your places" true. A map alone
    would have left all three empty.
  - ⚠ On a fresh phone the map in *Add a place* is the bundled Florence extract. A pin can go only
    where the phone holds the map (that extract, or a downloaded region chosen under *Map*); outside
    it *Save* is off and a line says why. iOS never streams tiles.
  - ⚠ *Add a place* always draws with MapLibre, also after *Use Apple Maps* is turned on.
- **MP2.** The iOS shell is one list. Saved, For you and Contribute are not shipped until each has
  something behind it. On the detail, the Save pill, the "Trips through here" card and the History
  card that could only say "No visits recorded here yet." are gone; a place with no confirmed role
  no longer prints "Store" under its name.
- **MP3 and the copy.** The description's first two headings list only what one iPhone reaches;
  Timeline has its own heading; "Tenshu Timeline" is no longer a requirement. The promotional text
  no longer says "the places Timeline recorded". The notes are six steps from a fresh install to a
  place on a map. The gate's purpose string says "keep your places", not "the places you save".
- **MP4.** *Offline maps* shows "Couldn't load the list of regions. Check your connection and try
  again." with *Try Again* for a catalogue that could not be read, and "Couldn't download this
  region" for a failed download.

### What was and was not verified

- Kotlin: `:maps-shared-logic:desktopTest` and `:maps-shared-data:desktopTest` pass, with new tests
  for the draft, the add and rename round trip through an in-process `:place-service`, and the
  held-areas read. `scripts/store-listing.py check maps` is green.
- The Swift and the `iosMain` changes compile (`scripts/ios-smoke.sh --build-only maps`,
  `./gradlew iosKotlinCheck`).
- **Run once on a simulator (2026-12-22, iPhone 17e, iOS 27.2, Debug build, only Maps installed, no
  account):** *Start Using Maps* → *Add a place* → the Florence map pans under the pin → a name →
  *Save* → the sheet closes and the place opens on its map → *Rename* → back to a list of two
  places → the gear opens *Offline maps*.
  - ⚠⚠ That run found that **no push had ever worked in the shipping shell**: the
    `NavigationStack` was built without its path binding, so neither a place nor *Offline maps*
    opened. The empty list had hidden it, and the `-mapsScreen` probes mount each screen directly,
    so they cannot see it. Fixed in `MapsIosApp.swift` (`PlacesRoot`).
  - A second place saved without moving the map is a second row; the first keeps its name.
- **Reviewed once by an independent reviewer** (cloud Codex was at its usage limit that day). It
  found, and this branch fixes: the dead navigation above; a second name on a taken spot renaming
  the first place; a region's archive opened by coordinate and not by the region picked; a
  progress row that could stick in *Add a place*; "There are no regions" shown while a retry was
  in flight, and a stale-list note that never went; the German promotional text missing a clause.
  Recorded and not fixed: a pin near a place Timeline captured is folded into it and names it
  (`maps-app.md` §7.2), and Maps' list does not fold merged rows.
- ⚠ **Not run:** a Release build, a phone, German, iPad, a region download, a pin on a downloaded
  region (the *Map* menu), and the off-map case where *Save* turns off.
- **The tile catalogue answered on that run**: *Offline maps* listed Bayern, Berlin-Brandenburg,
  Österreich and Schweiz with sizes. ⚠ A Debug simulator build read it, on one day; it is not a
  statement about the archive build. The **"Firenze (test)"** region that run still saw, offered by the place detail as "Keep Firenze
  (test) offline", left the catalogue on 2026-12-26.

### MP5: owed before a first submission

1. **Walk a Release build on one phone** with only Maps installed, through the six steps in
   `store/maps/review/notes.txt`. Until then MP1 is "run on a simulator", not "run as shipped".
2. **Captures, on one device, not seeded through Timeline** (`store/maps/screens.json` `planned`):
   `01-places` (two or three places added in Maps), `02-add-place` (the pin map with a name typed),
   `03-place` (a place added in Maps, its map with the pin), and `04-offline-maps` only if the
   production catalogue is live. iPhone 6.9" and iPad 13", English and German. No iOS walk exists
   yet (`ios/maps-ios/Screenshots/` does not exist).
3. **`store/maps/listing.json`**, the non-localised files it needs, and Maps in `PUSHED_APPS`.
4. **The tile catalogue**: confirm `https://tiles.service.tenshu.app` serves the signed catalogue
   for the archive build (the "Firenze (test)" entry is gone from it since 2026-12-26). If it does not, *Offline maps* shows the "Couldn't load" row on every
   review device, and the description's region line and `04-offline-maps` have to go.
5. **Timeline's heading.** The description names Tenshu Timeline as a separate app. Keep the
   *WITH TENSHU TIMELINE* section only if Timeline is on the App Store when Maps is submitted
   (the same rule as X1 for Control).
6. **Control's App Store id** (X1), as for every app.
7. **Not built, and not claimed:** deleting a place (`:place-service` has no delete op), moving a
   pin, search. `store/maps/claims.md` lists them under "Left out on purpose".
8. ⚠ **The Play listing must not take the *Add a place* line**: on Android and desktop Maps still
   cannot add a place (`maps-app.md` §7.2).

## Home: will be rejected (no listing yet)

**Status (2026-12-21): H2, H3 and H4 are fixed on the page; H1 is not, and cannot be from the code
that exists.** Home is still not submittable. The findings as audited, then what was done.

| # | Finding | Where (at the audit commit) | State |
|---|---|---|---|
| H1 | All content tabs can only be empty | `DevicesView.swift`, `AutomationsView.swift`, `ActivityView.swift` | ⚠ **open.** The iPhone now authors automations, but not on one device (below) |
| H2 | Settings is a placeholder | `HomeIosApp.swift`: "arrive with a later milestone" | fixed: Settings is the privacy policy and the licences |
| H3 | The notes describe the whole app as empty | `store/home/review/notes.txt` | rewritten as a draft; two `[OWED]` items stop it being sent |
| H4 | The Play copy cannot be reused | `store/home/play/en-US/full_description.txt` | fixed: `store/home/en-US`, `de-DE`, copy-only |

### H1: what one iPhone can and cannot do

Verified in the sources, and it is worse than "give the iPhone one real function":

- **No automation can be saved without a device.** `AutomationProgramMapper.unsupportedReason` is
  the one gate, and the only actions it lets through are *switch a device* and *run another
  automation*. The notify action is refused because the engine fails it
  (`RoutineEngine.notify`: "not supported yet"). So the first automation of any realm needs a
  device, and a device exists only once a Tenshu Hub has bridged one. This holds on Android and
  desktop too; their screenshots use a Hub with simulated devices.
- **Nothing else in the shared code is standalone.** Devices and the Hub tiles are synced rows a
  Hub writes; Activity is the engine's run receipts, and no engine runs on an iPhone
  (`RoutineExecution.NEVER`, `routines-engine.md` RE-D13).
- ⚠ No sample or simulated device was added to the shipping path. This shell was cleared of a mock
  household on 2026-10-02 for a reason.

**What was built instead** (`home-and-mia-apps.md` §8.1, *automations are authored*): the iOS shell
got the write surfaces the shared view models already had, as Contacts did.

- Automations: "+" and *New automation*, an editor (name, a time of day, actions that turn a device
  on or off or run another automation), a switch per row, edit on tap, delete by swipe or in the
  editor. `HomeLocalRuntime` binds `automationAuthoringHomeRepositories`; devices stay read-only
  below the UI.
- With no device, the editor still opens. Its *Do* section says an action switches a device and
  this home has none yet, and *Save* stays off. That is show-and-explain, not a function.
- A refused write is reported (`writeFailed` / `saveFailed`), not thrown: uncaught, it ends the
  process on iOS.
- Every empty state says what fills it and what this phone does: *No devices yet* (a Hub reports
  them, they are paired on the Hub), *No automations yet* (the button, and where automations run),
  *No activity yet* (runs are listed; set automations up in the other tab).
- The Activity filter is gone. *Devices* and *Voice* answered "aren't recorded yet" and "isn't
  available yet", and with one kind left there is nothing to filter.

So on one phone a reviewer can: open the app, read three explained screens, open the editor, type
a name, pick a time, and cancel. That is not minimum functionality.

### What was verified, and what was not

- `:home-shared-logic:desktopTest` green, with the new cases (`HomeRepositoriesTest` authoring,
  `AutomationViewModelsTest` refused writes).
- `:tenshu-sdk-ios-home:iosSimulatorArm64Test` green: `HomeLocalRuntimeTest` creates, edits,
  switches off and deletes an automation through the repository the surface gets, over the real
  in-process proxy, and a notify action is refused with nothing stored.
- `python3 scripts/store-listing.py check` green with Home as a copy-only app.
- `scripts/ios-smoke.sh --build-only home` passes: the Swift compiles.
- Walked on a fresh simulator (iOS 27.2, no other Tenshu app, a Debug build): *Start Using Home*
  sets the phone up; the four tabs show the texts above; *New automation* opens the editor with the
  time picker, the explanation under *Do* and *Save* off; Settings has the two rows. The
  Automations tab was read once in German.
- ⚠ **Not seen on any screen:** a device row, an automation row with its switch, *Add action*, a
  save, the delete dialog, an Activity row. They need a device in the realm, and none has ever
  been on an iPhone (`home-and-mia-apps.md` §8.1). The writes behind them are covered only by
  `HomeLocalRuntimeTest`.
- ⚠ Not run: a Release build, a real phone, the full `scripts/run-gate.sh` (only Home's modules),
  the Android smoke gate (no `androidMain` changed; `:home-shared-logic` commonMain did).
- ⚠ Not checked: an automation with many devices (the *Add action* menu lists two entries per
  device).
- **Reviewed** by one independent reviewer agent on the commit's diff (cloud Codex was at its usage
  limit). Fixed from it: an edit opened before its row arrived saved as a second automation
  (`AutomationEditorUiState.ready`); a second tap on *Save* wrote twice (`saving`); the name field
  echoed stale text back over newer typing; a test that proved "nothing stored" on an unawaited
  first frame. Declined, and owed below: the time zone on edit.

### Still owed

1. **A function for one phone, or a decision that Home ships only with a demo realm.** The two
   candidates both need code outside the iOS shell: a notify action the engine can run (a
   proxy-authoritative notification type, `RoutineEngine.notify`), or a device source that is not
   a Hub. Until one exists, H1 stays open and 4.2 is the likelier rejection.
2. **A demo realm that a Tenshu Hub reports devices into**, kept running through review, with its
   sign-in details in App Review Information. The review account today opens a fresh, empty realm.
3. **A video** of the with-a-Hub steps in `store/home/review/notes.txt` on a phone in that realm.
4. **The pipeline files**: `listing.json`, `age_rating.json`, `primary_category.txt`, the captures
   `store/home/screens.json` lists under `planned` (three on one phone, three in the demo realm),
   and the support page `web/apex/content/apps/home/support/` that `support_url.txt` names.
5. **The sync wording.** The description says a Hub's devices arrive through sync, turned on in
   Tenshu Control. Drive was rejected under 4.2.3(i) while its listing said it needed Control;
   for Home the dependence is real, and the wording has not been tested against that guideline.
6. ⚠ **Editing an automation re-anchors it to the editing device's time zone.**
   `SyncedAutomationsRepository.save` sends the current zone on every save and
   `SaveRoutineImplementation` stores it over the author's. A routine made in Berlin for 22:30 and
   renamed on an iPhone in New York then fires at 22:30 New York time. It is the same on Android
   and desktop, but a phone travels; the fix is in `:routine-service` (keep the stored zone on an
   edit), not in this shell.
7. Smaller: the Activity rows' outcome text ("Ran", "Conditions not met") comes from
   `SyncedHomeActivityRepository` in English and is not localised on iOS; the Compose screens do not
   show the new `writeFailed` / `saveFailed` flags; RE-D13's open point (an iPhone counted as an
   eligible executor) now also applies to routines an iPhone authored.

**What blocks a first submission:** item 1 or, failing that, items 2 and 3 together with a
listing whose every screenshot the reviewer can reproduce in the demo realm; then item 4.

## Mail: not submittable

`ios/mail-ios/project.yml:11-13` declares a development build: no released client may write mail
rows until every released client carries the mail schema, so Mail is not in
`scripts/ios-archive.sh` (`:45-48`). There is no `store/mail`, no app icon and no mail server
baked in. What works alone is importing an mbox or `.eml` file, then reading, searching, starring
and archiving. Sending needs a contact, and registering needs a server. Before any submission the
listing would have to show only import, read and search, and the empty Inbox ("Nothing here") would
have to point at Import.

## Ranked fixes

Ordered by what unblocks a submission soonest, listing changes before code.

1. **Drive, listing only (D1, D2).** Change the two `screens` lists in `store/drive/listing.json`
   to the frames reachable alone. No code, no new captures. This is the whole of Drive's rejection
   risk.
2. **Control, C1 and C2.** Take the Apps tab out of the iOS shell (or explain it) and delete the
   video paragraph from the notes. Then C3: remove *Connect an app* from Release.
3. **Hold back Photos, Timeline and Mia** until items 5 to 7. Each would be rejected as listed, and
   a fourth, fifth and sixth 5.6 rejection on one account is a cost of its own.
4. **Fit, notes and listing (F1, F2, F3, F4, F6).** Delete the notes' step 3, rename "Today", swap
   the sleep frame, host a sample `.gpx` and name the import in the notes, take "steps as you go",
   "laps" and "water" out of the description. Then F5 in code.
5. **Photos, P1.** An *Add Photos* button on the system picker, designed in
   [`photos-ios-standalone-library.md`](../proposals/photos-ios-standalone-library.md) (Phase 1). It
   makes every screenshot but `03-search` reachable and removes the dependence on Drive
   (4.2.3(i)). Then the description, notes and P3.
6. **Timeline, T1 and T3.** A visit for the current place when capture is turned on, *Add this
   place* on the empty states, the Activities text, and a listing cut to today, place and places.
   Then T5, T6 and new captures (T7).
7. **Mia: done in code and listing (2026-12-21).** Owed: three captures and a phone walk; it ships
   after an app it can read is released (the Mia section).
8. **Calendar, K1 and K2.** A holiday address in the notes and a line that stays once reminders
   are on. Calendar can be submitted before these.
9. **Every app's notes (D5, X2).** Reorder the "Turn on sync" sentence, and remove each "that is
   expected" once the app no longer needs it.
10. **Control's App Store id (X1).** Set it once Control is released and archive the others from
    that commit; until then no listing carries a sync screenshot.
11. **Hygiene (X3, X4).** Wrap the two leftover reads, and bring `app-store-release.md` §1 and §5.1
    up to date.
12. **Maps, Home, Mail.** Maps: MP1 to MP4 are fixed, so not before MP5 (captures,
    `listing.json`, a Release build walked on a phone). Home and Mail: not before H1, and Mail's
    schema release rule.
