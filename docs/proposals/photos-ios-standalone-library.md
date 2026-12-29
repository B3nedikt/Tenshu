# Photos on iPhone fills its own library while Drive is absent

**Status: v0.4 · 2026-12-22. Phase 1 is built and was walked on a simulator and on a phone (§5.1).
Phase 2 is built as two PRs (§6.7): the one-drainer lease and the shared backup module with Drive
running under the lease (§6.8), then Photos' own drain, its Settings and the listing (§6.9). Both
are tested on the JVM and the iOS simulator's test host; neither has backed up a photo on a
phone (§9).** Phase 1 (add
photos by the system picker) is the resubmission fix for guideline 5.6. Phase 2 (Photos runs the
backup while Drive is not installed) amends PIO-D5.

Relates to: [`photos-ios.md`](photos-ios.md) (PIO-D5, the decision this amends; PIO-5, the settings
it changes), [`ios-standalone-first-launch.md`](ios-standalone-first-launch.md) §9.11 (show and
explain, never hide), [`ios-per-app-frameworks.md`](ios-per-app-frameworks.md) (D6, §5.3: an app's
binary holds no other app's code), [`drive-synced-folders.md`](drive-synced-folders.md) (the backup
engine), [`../how-to/ios-5-6-audit.md`](../how-to/ios-5-6-audit.md) (findings P1 to P7).

## 1. The problem

Tenshu Photos on iPhone cannot put a photo into itself. Its library is the photos in the realm's
file tree, and on iPhone the only writers are Tenshu Drive's "+" → *Choose Photo* and Drive's photo
backup. Read at `19a4eb9c4`:

- no picker, importer or photo-library access anywhere in `ios/photos-ios/Sources`, and no
  `NSPhotoLibraryUsageDescription` (`ios/photos-ios/project.yml:15-16`);
- the empty state says "Turn on backup in Drive." and has no button
  (`ios/photos-ios/Sources/LibraryScreen.swift:309-314`);
- PIO-D5 keeps the backup drain in Drive, because two route-1 processes draining one library into
  one replica would upload twice.

So on a phone with only Photos, every screen the App Store listing shows is unreachable. That is the
pattern App Review rejected Control, Drive and Contacts for (guideline 5.6), and the dependence on a
second app is what Drive 1.0.1 was rejected for (4.2.3(i)). ⚠ Photos is waiting for review today
with this build; a rejection is the likely outcome, and Phase 1 is the fix to resubmit with.

It is also a dead end for a real user who installs Photos first.

## 2. What Photos becomes

**Alone, Photos is an encrypted gallery you fill by hand.** With Control and a plan it also backs
the library up. Once Drive is on the phone, Drive does the adding and the backing up, as today.

| On this iPhone | Add single photos | Backup | Where it runs |
|---|---|---|---|
| Photos only | Photos (Phase 1) | switch shown, off, says it needs sync | nowhere |
| Photos + Control, plan | Photos (Phase 1) | Photos (Phase 2) | Photos |
| Photos + Drive | Drive | Drive, shown in Photos with *Open Drive* | Drive |
| Photos + Drive + Control | Drive | Drive | Drive |

What still works alone, unchanged: browse, viewer, albums, favourites, duplicates, trash, the
editor. On an iPhone with iOS 26 and at least 6.5 GiB of memory, after a model download: search by
description, people and pets (`ios/photos-ios/project.yml:152-158`, `AiStaticGates.kt`).

## 3. Decisions

| # | Decision | Why |
|---|---|---|
| **PSL-D1** | While Drive is not installed, Photos offers *Add Photos* through the system picker (`PhotosPicker`, iOS 16). | The picker runs out of process and hands over only what the user picks: no permission prompt, no purpose string, no library access. It is the one-device path the reviewer and a first-time user need. |
| **PSL-D2** | The action sits in the Library's empty state and in Settings → *Library*. The Library's toolbar is not touched. | The maintainer's rule: no extra button that is otherwise not needed. Apple's Photos has none because the camera fills it. The toolbar has no menu to hold it, and its two buttons are measured glass (`photos-ios.md` §8.21). |
| **PSL-D3** | With Drive installed, the same places say that photos are added and backed up in Tenshu Drive, with *Open Tenshu Drive*. Nothing disappears without a sentence in its place. | §9.11's rule. A control that vanishes when another app is installed is the shape 5.6 names. |
| **PSL-D4** | Picked photos go to `/Backup/<device>/Added in Photos`. | See §4. |
| **PSL-D5** | "Drive is installed" is `canOpenURL("tenshu-drive://")`, re-read on every foreground. Photos adds `tenshu-drive` to `LSApplicationQueriesSchemes`. | Drive registers that scheme (`ios/drive-ios/project.yml:99-100`); it is how every app already detects Control (`RealmStorageSurface.canOpenControl`). No bundle-id probing (`control-cross-app-open.md`). |
| **PSL-D6** | Phase 2 amends PIO-D5 to: **one drainer per phone, Drive when it is installed, otherwise Photos.** The right to drain is a lease in the shared store, not the installed check alone. | PIO-D5's reason stands: two drainers upload twice. The installed check is true for both apps in the minutes after Drive is installed. |
| **PSL-D7** | The backup's iPhone glue moves out of Drive's SDK into a module both apps link. Photos never depends on `:tenshu-sdk-ios-drive`. | `ios-per-app-frameworks.md` §5.3. |
| **PSL-D8** | Backup in Photos is shown and explained without sync, exactly as Drive's is: the switch is off and disabled with the line saying what it needs. | §9.11. Backup keeps an encrypted copy on the relay, so it needs a plan wherever it runs. |

## 4. Where picked photos go

Backup already has a convention: `/Backup/<device>/<bucket>` (`backupDestinationFolder`,
`libs/app-ingest/src/commonMain/kotlin/app/tenshu/ingest/backup/SyncedFolderController.kt:1388`;
`BACKUP_ROOT` in `services/file/file-service/src/commonMain/kotlin/org/tenshu/core/file/CapturedPhoto.kt:120`).
Picked photos join that tree in a bucket of their own.

- **No hand-over move.** When Drive is installed, or another device joins the realm, the photos are
  already where this device's backup lives. Nothing sits in the root, nothing has to be moved.
- **They count as photographs.** `CapturedPhoto.backedUp` is true for a file under `/Backup/`
  (`PhotosNearImplementation.kt:136`), and photo reads rank on it. A file elsewhere ranks as a
  screenshot might.
- **Drive already understands the tree.** It names the device and warns before a whole device
  folder is deleted (`BackupDestination`).
- **No double upload when backup turns on later.** The backup's duplicate gate compares content
  hashes across the realm, not paths (`DuplicateContentGate.kt`). ⚠ It reads the shared
  skip-duplicates setting: with that off, a hand-picked photo is uploaded again by the drain.
- **Its own bucket,** so hand-picked photos do not pass for a full copy of an album. iPhone backup
  buckets are *All Photos* and the user's album titles (`IosMediaSourceProvider.kt:95,152`); an
  album of the user's that happens to be called "Added in Photos" would share the folder, which is
  harmless.

⚠ **The device segment must be the backup's own label,** `BackupPreferences.deviceLabel()`
(`BackupPreferences.kt:425`: the identity service's device name, else the device id), or the two
write to sibling folders. ⚠ That function falls back to the raw device id until the device row has
a name. What a realm that Photos set up alone answers is an open question (§8, Q1): a folder named
by an id is the hand-over looking "out of order", which this section exists to prevent.

⚠ The word *Backup* in the path: a user without sync sees `/Backup/…` in Drive for photos that are
backed up nowhere. Accepted, for one tree instead of two. The sync strip already says the data is
on this iPhone only.

## 5. Phase 1: add photos by the picker

Small, and the whole of the review fix.

**Swift (`ios/photos-ios`).**
- `LibraryScreen`: the empty state gets its action. Drive absent: *Add Photos* opens the picker.
  Drive present: *Open Tenshu Drive*, with a sentence saying photos are added there. The backup
  sentence stays as the second line, and names sync as what backup needs.
- The Library toolbar menu gets *Add Photos* while Drive is absent.
- The picker hands each item over as a file with its original name. Drive's `PickedPhoto` transfer
  and its staging helper (`ios/drive-ios/Sources/FilesView.swift:1116-1172`) are the model; they
  are Drive's Swift, so the helper moves to a shared Swift folder or is written again in Photos.
- `project.yml`: add `tenshu-drive` to `LSApplicationQueriesSchemes`. ⚠ No purpose string.
- Every new string in `Localizable.xcstrings` with its German.

**Kotlin (decisions in tested `commonMain`, PIO-D2).**
- `photos-shared-logic`: an add-photos operation on `PhotosRepository` that resolves the
  destination (§4), skips a file the realm already holds by content hash, uploads, and reports per
  file. The upload is the file service's `UploadFile`, which Photos already calls for an edited
  copy (`EditedCopyUpload`, `TenshuPhotosRepository.saveEditedCopy`).
- ⚠ `EditedCopyUpload` carries the bytes inline. That is fine for a photo and wrong for a video: a
  video needs the upload by file that Drive uses (`uploadFile(uriString:parentPath:)` through
  Drive's repository). Phase 1 either takes images only (the picker filtered to images, said in the
  copy) or gets a by-file seam. Q2.
- The capture time and place: an edited copy passes them explicitly. Whether a plain `UploadFile`
  of a HEIC or JPEG reads them from the file's metadata is to be checked before relying on it (Q3);
  a picked photo that lands at today's date in the feed is a visible defect.
- A view model state for "adding n of m", and failures said per file. Not-connected is a failure,
  never an empty success.

**Tests.** JVM tests for the destination, the duplicate skip and the per-file outcome; a Swift UI
test that adds from the simulator's stock library and sees the tile; `iosKotlinCheck` and
`scripts/ios-smoke.sh --build-only photos`.

**Listing, with the same change (`store/photos/`).**
- Description: *WORKS ON ITS OWN* loses "install Tenshu Drive on this iPhone too"; *WHAT YOU CAN
  DO* leads with adding photos; a line for search by description with its requirements, or the
  `03-search` frame goes.
- "Photos does not read your photo library" becomes "Photos sees only the photos you pick";
  `claims.md` and `privacy-label.md` follow. ⚖️ The label's answer for photos changes from none to
  user content the user adds.
- Review notes: add a few photos by the picker, then walk every listed screenshot on one device.
  The *More* menu's contents are corrected (audit P5), and the first-run *Set up Photos* cover is
  mentioned.
- Screenshots: the iPad set and the story set are reachable once photos can be added. ⚠ One check
  first: whether the on-device AI consent switches save in a realm Photos set up alone (Q4). If
  not, the search frame is unreachable for a reviewer and goes.

### 5.1 As built (2026-12-21)

| Piece | Where |
|---|---|
| The operation: destination, duplicate skip, numbered name, one outcome per photo | `TenshuPhotosRepository.addPhotos`, `AddPhotos.kt` (`photos-shared-logic`); `AddPhotosTest` |
| The iPhone reader: hash and by-reference upload of a staged file | `IosPickedPhotoSource` (`tenshu-sdk-ios-photos`), bound in `PhotosLocalRuntime` |
| The Swift flow: picker, staging, capture date, progress, report | `ios/photos-ios/Sources/AddPhotos.swift` |
| The two places it is offered | `LibraryScreen` (empty state), `PhotosSettingsScreen` (*Library* section) |
| The content-hash fold both apps use | `foldContentHash` (`libs/app-ingest`); Drive's `foldPlatformContentHash` now calls it |

What was settled while building:

- **Images only (Q2).** The picker is filtered to images and the listing says so. The upload reads a
  file whole into memory, in Drive as well, so a video needs a streamed upload first.
- **Photos passes the capture time (Q3).** `UploadFile` does not read it from the file: it dates a
  new file by the `sourceModifiedAt` it is given, else now. Swift reads EXIF `DateTimeOriginal`
  (with its offset when the camera wrote one, else in the device's zone) and falls back to the
  file's creation date. ⚠ Drive's *Choose Photo* passes the staged copy's modification date
  instead; whether that is the capture date was not checked.
- **By reference, not inline.** The upload is `UploadSourceFile` with the staged file's path, read
  inside the operation by `IosFileUploadSource`, the reader every route-1 app binds. A file that
  cannot be read is a failed result for that photo, not an abort.
- **The duplicate skip is unconditional.** A hand-picked photo the realm already holds, anywhere, is
  reported as already in the library and not written. It does not read the skip-duplicates
  setting: that setting is the backup's. The backup's later skip of these files still does (§4).
- **A different photo under a taken name** is kept as `IMG_0042 (2).HEIC`, never skipped or replaced.
- **A pick is at most 50 photos.** Each is staged on disk until it is added.
- **One add runs at a time.** ⚠⚠ The Library and Settings each offer *Add Photos*, and a run reads
  what the realm holds once, before its first write, so two runs side by side would store the same
  photo twice. `addPhotos` is serialised in the repository, and both buttons are disabled while a
  run is on.
- **At most three added photos are on their way to the relay at once.** ⚠ The upload op keeps a
  photo's bytes until its push ends. The run waits up to 20 s for one of three to end before it
  reads the next photo, then goes on regardless: a push that never ends slows a run, it does not
  stop it.
- **A photo is added once its row can be read, not when the upload op answers.** The op answers
  only after it has tried to send the bytes to the relay, and adding a photo should not wait on a
  network. `addPhotos` uses the edited copy's early return (`awaitCopyOnDevice`,
  `photos-editing.md` §9.6); `AddPhotosTest` holds it with a relay that never answers.
  ⚠ What prompted it, seen once: on 2026-12-21, on a simulator with no plan, the first build sat at
  "Adding 0 of 3" for more than three minutes with the first photo already in the Library. The
  cause was not diagnosed. ⚠ It was **not reproduced on 2026-12-22**: on the same simulator, with no
  plan, the relay refused each content upload within about a second (a 401, or the connection
  dropped) and the backoff stopped further attempts. So "the op never comes back without sync" is
  not established. A realm with no plan no longer makes that upload at all: the bytes are journalled
  and the op answers once they are local (`ios-standalone-first-launch.md` §9.13). The early return
  still matters with a plan, where the op does send before it answers.

**Walked on an iPhone 17 simulator (Debug build, only Photos installed, no sync):** the empty
Library shows *Add Photos*; the system picker opens with no permission prompt; three picked photos
appear under their capture dates (2018, 2012, 2009); the same flow from Settings → *Library* with
one repeat and two new photos reports "Added: 2, Already in your library: 1". Not walked: a Release
build, a real phone, an iPad, German, a full realm, a pick of 50, and the Drive-installed state
(*Open Tenshu Drive*).
- **No reshape.** No op, parameter or stored type changed, so no version moved (House Rule 9), and
  Photos' declared permissions already list `createFolder` and `sourceFileUpload`.

⚠ Still open from §5: P6 and P7 of the audit (the first-run cover over an empty library; the failure
copy naming Control) were not changed. The `03-search` frame and the description's search line wait
on Q4.

## 6. Phase 2: Photos runs the backup while Drive is absent

### 6.1 What is already shared

The engine (`SyncedFolderController`), the preferences and the narrow upload interface
(`BackupDataPlane`) are in `libs/app-ingest`, and `photos-shared-logic` already depends on it.

### 6.2 What moves

Out of `ios/tenshu-sdk-ios-drive/src/iosMain` into a module both SDKs link (working name
`:tenshu-sdk-ios-backup`), about 1,700 lines:

| File | Lines | What it is |
|---|---|---|
| `DriveBackupSurface.kt` | 689 | the Swift-facing surface; most of it is not Drive's |
| `IosMediaSourceProvider.kt` | 323 | buckets and "what is new since the cursor" over PhotoKit |
| `BackgroundUploadManager.kt`, `-Journal`, `-Staging`, `-Bridge`, `BackgroundUrlSessionContentBlobStore.kt` | 408 | the background `URLSession` upload |
| `IosPhotoLibrary.kt` | 101 | the `phasset://` reader |
| `IosBackupEnvironment.kt`, `BackupScopeSelection.kt`, `IosMediaAccessProvider.kt`, `IosPhotoUploadSource.kt` | 196 | environment, selection, access |

Swift: `ios/drive-ios/Sources/PhotoBackupView.swift` (268 lines) and `SyncAvailability.swift` move
to a shared Swift folder compiled into both apps, as `ios/ios-storage` is.

### 6.3 The upload path: one implementation (option A, taken)

`BackupDataPlane` has six members. Sized by reading Drive's `TenshuFilesRepository`: the backup
half is small. Five members are a few lines over the client each (`createFolder` down a path, the
upload task awaited with a wire cancel, the storage figures joined with sync health, the bulk
task, the cellular one-shot); the sixth, the content hash, is the platform's. Nothing of the
repository's listing, sharing or conflict code is involved.

- **A, taken.** `RealmBackupDataPlane` (`libs/app-ingest`) is that half over a `TenshuClient` and a
  two-method platform seam (`BackupUploadSource`: hash a source, start its upload). Drive's
  repository forwards `ensureBackupDestination`, `contentHashOf`, `uploadForBackup` and
  `storageStatus` to it, so Drive's own tests keep covering the one implementation. Photos uses it
  as it is.
- **B, not taken.** A second implementation in Photos would be a second copy of the rule that
  matters most here: a file already at its destination is skipped, not uploaded again.

⚠ `withBulkUploadTask` stays Drive's own override: its folder upload heartbeats the same task
handle. The shared class has the same one line for an app with no folder upload.

### 6.4 One drainer: the lease

**What was read before building (Q5, Q1).**

- **One device id per phone.** Every route-1 app derives it from the same signing key in the shared
  Keychain (`FirstPartyLocalRuntime.assembleBase`), so `DeviceIdentity` answers the same id in
  Drive and in Photos.
- **The backup rows are shared, with no app in their key.** A device setting's key is
  `<deviceId>/<preferenceId>` (`DeviceSetting.kt`), and the ids are `drive.backup.enabled`,
  `.buckets`, `.cursors` whichever app writes them. They live in the one App-Group store. So the
  switch, the selection and the cursors Photos writes are the ones Drive reads, and the reverse.
- **So a hand-over resumes, it does not walk the library again.** The cursor is per source and
  bucket (`drive.gallery/phasset.userLibrary`), and Photos uses the same source id and bucket ids.
  `TwoDrainersOnePhoneTest.cursorsAreShared_…` holds this.
- **⚠⚠ And so both engines would drain.** One `enabled` row turns on every engine that reads it.
  Before Phase 2 only Drive built one. With two, the lease below is what keeps the second from
  walking the same library from the same cursor.
- **The device label is a name, not an id (Q1).** A realm an app mints alone saves a Device row
  named by `UIDevice.name` (`StandaloneCustodian.mint` → `CreateRealm`), so `deviceLabel()` answers
  that name and falls back to the id only if the row cannot be read. ⚠ Since iOS 16 `UIDevice.name`
  is the generic "iPhone" for an app without the user-assigned-device-name entitlement, which no
  Tenshu app has: two iPhones in one realm share `/Backup/iPhone/…`. That is today's behaviour in
  Drive too, and is not changed here.

**What keeps a photo from being uploaded twice.** Three guards, none of which reads the
skip-duplicates setting, and one narrowing:

| Layer | Where | What it rules out |
|---|---|---|
| The lease | `BackupDrainLease`, a device-local record | two live engines draining at once |
| The shared cursor | the store | the app that takes over offering what the other handled |
| The hand-over content check | `DuplicateContentGate.openForHandOver` | the same bytes under any path, for everything a hand-over offers |
| The re-check before the upload | `BackupDrainRight.holds` in the engine | a holder that lapsed while it read or hashed a file uploading it when it wakes |

⚠ **The destination path is not one of the guards.** Today both apps name a photo's destination the
same way, and `UploadFile` answers an existing path with `Skipped`, so a second upload of the same
asset usually stops there. That is a property of today's naming, not a rule of this design: two
*different* photos with the same original file name in one album collide on that path too, and the
second is skipped for good (`tech-debt.md`, *"Two assets with one file name in a backup folder"*).
A fix that keeps both must be free to change the path, and nothing above leans on it.

**The lease.** `BackupDrainLease` (`libs/app-ingest`), asked by the engine through
`BackupDrainRight`: before a drain enumerates anything, at every file boundary (`stillHeld`, which
gives way to a waiting app), and for the file in hand immediately before its upload and before its
cursor is written (`holds`, which gives way to nobody).

- It is a **record with a deadline, not a held lock.** iOS kills an app that is suspended holding a
  lock in a shared container, so nothing is held across a drain. The holder renews every 20 s while
  it drains; a hold lapses 60 s after its last renewal.
- It is a **file in the App-Group container** (`backup-drain/lease.state`), not a row of the store.
  A device setting is synced to every device of the realm, and a heartbeat must not be. A new store
  type would have needed operations to reach it. Each change is one read and one write under a
  `flock` held for that long only (`AppGroupDrainLeaseStore`, the pattern of `HlcWatermarkFile`).
  So no schema'd type is added and no version moves (House Rule 9).
- **Drive outranks Photos.** Photos takes the lease only while `canOpenURL("tenshu-drive://")` is
  false, and gives up a hold as soon as it learns otherwise. Drive, finding a live Photos hold,
  writes a request into the record; Photos sees it at its next file boundary, gives way, and may not
  take the lease back while the request stands. Drive looks again every 2 s. Photos never asks a
  live Drive to give way.
- **The file in hand is finished by the app that started it, cursor included.** The mid-file
  renewal and `holds` ignore the request; only the file boundary honours it. Releasing mid-file
  would have both apps uploading that one file at once, and giving way before the cursor write
  would leave the file for the other app to read whole again.
- **A token per engine.** The record carries the token of the engine that holds it. A hold under
  this app's name and another token is this app's earlier engine: a dead process, or the engine of
  a graph that was rebuilt and is still winding down. It is taken over at once, and the old
  engine's release reaches only its own hold.
- **A drain that loses the right asks again** after 2 s, and is then granted, told when to come
  back, or told the drain is not its own. So a request by an app that was then suspended, or a
  record that could not be locked for a moment, delays the backup and does not strand it. A run
  that stopped this way publishes no "Backed up N"; it stays open for the drain that carries on.
- **A record in a later format is another build's.** A build that reads a version above its own
  neither takes nor writes the lease: the price of never overwriting a lease it cannot read.
  ⚠⚠ **Rule for whoever introduces version 2: both apps must read a version, in released
  builds, before either writes it.** Otherwise: Photos is updated first and writes one v2
  record; Drive, still at v1, is installed, is denied every minute for good, and Photos does not
  drain because Drive is installed. Neither backs up, and nothing on screen says so. The same
  happens to an older app left alone after the newer one was removed. The rule stands beside the
  constant (`DrainLeaseRecord.VERSION`).
- **Asking again is backed off.** An app that is turned away, or loses the right, waits 2 s, then
  twice as long each time up to a minute, and starts short again after a drain that kept the
  right. A turned-away ask lists no album: the new-album scan runs only for the app that drains.
- **A stamp far in the future counts as lapsed,** or a clock set back would hold the lease for as
  long as it was set back.
- **A record that cannot be locked or read is never a hold.** The drain does not run, or stops.

**"As soon as Drive shows up" in practice.** iOS tells no app that another was installed or removed.

| Event | When the drain moves |
|---|---|
| Drive is installed and opened while Photos drains | at Photos' next file boundary, if Photos is running; else within 60 s of Photos' last renewal |
| Drive is installed, Photos is not running | at Drive's first launch: the lease is free |
| Drive is removed while it drained | at Photos' next foreground, once Drive's hold has lapsed (60 s at most) |
| Drive is removed while idle | at Photos' next foreground: Drive released the lease after its last drain |
| Both are opened in the same minute | one wins the record; the other is turned away and looks again |

**The hand-over check does not depend on a setting.** The record also names the **trusted** app:
the one whose last drain ran every source to its end and wrote every cursor, with no other app's
drain since. A drain by any other app, or with none on record, is a hand-over: its content check
runs with the skip-duplicates setting off as well as on, and the photo both apps touched, or one
the user added by hand in Photos (§4), is skipped. Trust is

- **cleared the moment another app takes the lease**, however little it then drains, and
- **given only to a drain that finished.** One that was paused or switched off part-way, lost the
  right, had no device label, skipped a source or a deselected album, stopped an album after its
  failures, or could not write a cursor, leaves files behind the cursor that nobody checked, and
  its next drain is a hand-over again.

The cost is one hash per candidate, and the shared cursor keeps the candidates to what is new.

**The holder that lapsed.** A holder suspended mid-file can resume after another app took over.

- *Suspended before its upload starts* (the content check reads the file and the few after it,
  then the destination folder is made): the engine asks `holds` again with nothing between the
  answer and the upload, finds the hold gone, and uploads nothing. Today the path and the content
  check would also stop that upload; the test runs with neither, so the re-check stands alone
  (`TwoDrainersOnePhoneTest.aHolderSuspendedBeforeItsUpload…`).
- ⚠⚠ *Suspended inside the upload* **is still open.** `UploadFile` checks the destination first
  and saves the row last, with reading, hashing, writing and thumbnails in between; a holder
  suspended there for longer than its lease saves over the row the other app wrote meanwhile: one
  row, two sets of content on the relay, and the loser's is never freed. It takes a suspension of
  more than 60 s inside one file's upload **and** the other app draining that same file in that
  time. `TwoDrainersOnePhoneTest.…InsideTheUpload…_knownOpen` pins it (its upload is as
  non-atomic as the real one). Closing it means the op re-checking the path at its save and
  undoing what it wrote before: the bytes, the sidecar and the emit ownership taken ahead of the
  row. That is a change to `UploadFileImplementation`'s ordering for every caller, not to its
  shape, and was left out of this PR for that reason (`tech-debt.md`).
- ⚠⚠ *The same app's own rebuilt engine* **is open too, and needs no lapse.** When an app's graph
  is rebuilt, `PhotoBackupSurface.start` cancels the old engine's scope and starts the new one
  without waiting, and the new engine takes over its own app's hold at once (another token, same
  app). If the old engine is inside an upload and its cancellation has not landed, the new one
  offers the same file from the same cursor, into the same window of `UploadFile`. This is how
  the surface behaved before there was a lease; the lease does not make it worse and does not
  close it. Waiting for the old drain needs `start` to suspend (it is called from the runtime's
  install on the main thread), or the same re-check at the op's save.
- Either way it writes no cursor: `advanceCursor` asks the lease first.

⚠ **Not closed here: the upload a removed app left in flight.** Drive hands sealed chunks to its
own background `URLSession` and advances the cursor once they are staged, not once the relay has
them. Removing Drive cancels those transfers. The staged chunks and their journal are files in the
App-Group container (`upload-staging/`), so they survive the removal, but nothing re-sends them:
only Drive's own process reads that journal. Adopting them is the second PR's (§6.7), because it
needs Photos to have a background session of its own, with its own staging directory: two processes
over one journal file would each overwrite the other's entries. Until then the rows exist, the
bytes are on the phone, and those files are not on the relay until Drive is installed again.

`ios-scheduler-lease.md` was read as the nearest design: it is not built, and what it would lease
(schedule runs) is safe to run twice. Its rules for the clock and for never holding a lock across
work are followed here.

### 6.5 What Photos gains as a platform citizen

- `NSPhotoLibraryUsageDescription`, asked on the first tap of the switch, never at launch.
- The Photos framework in its binary: `ios-per-app-frameworks.md` D6 and the per-app allowlist.
- A background refresh identifier and the background session's `handleEventsForBackgroundURLSession`
  (Photos already has that hook for model downloads; the two sessions need distinct identifiers).
- Listing: "Photos reads your photo library only after you turn on backup"; label, `claims.md` and
  notes again.

### 6.6 Settings

PIO-5's settings stand with one change. *Backup* is always shown. Drive absent: the live switch,
sources and status, or the disabled switch with its sentence when there is no sync. Drive present:
status, "Backup runs in Tenshu Drive", *Open Tenshu Drive*.

### 6.7 Two PRs

| PR | What | State |
|---|---|---|
| 1 | The lease, the hand-over check, `RealmBackupDataPlane`, `:tenshu-sdk-ios-backup` with the glue moved, Drive draining under the lease | built (§6.8) |
| 2 | Photos builds the engine while Drive is absent; Settings → *Backup* (§6.6); the permission on the first tap; background refresh and a background session with its own identifier and staging directory; adopting a removed Drive's staged uploads; the listing, label, `claims.md` and review notes | built (§6.9) |

PR 1 changes nothing a user of Photos sees, and nothing in Photos' binary, so it can merge while
Photos waits for review. PR 2 changes the privacy answer for the photo library and ships with its
listing text in the same build.

### 6.8 As built: PR 1 (2026-12-22)

| Piece | Where |
|---|---|
| The right to drain, asked by the engine | `BackupDrainRight`, `SyncedFolderController` (`drainRight`) |
| The lease | `BackupDrainLease`, `DrainLeaseRecord`, `DrainLeaseStore` (`libs/app-ingest`); `BackupDrainLeaseTest` |
| Two engines over one phone's rows | `TwoDrainersOnePhoneTest` (skip-duplicates off in every case) |
| The hand-over content check | `DuplicateContentGate.openForHandOver` |
| The one upload path | `RealmBackupDataPlane`, `BackupUploadSource` |
| The record on the phone | `AppGroupDrainLeaseStore`, `appGroupDrainLease` (`:tenshu-sdk-ios-backup`) |
| The glue, moved | `ios/tenshu-sdk-ios-backup`: `PhotoBackupSurface` (was `DriveBackupSurface`), `IosMediaSourceProvider`, `IosPhotoLibrary`, `IosPhotoUploadSource`, the background upload, with their tests |

- **Android and desktop are unchanged.** The engine's default is `BackupDrainRight.Unshared`, which
  grants always; only the iPhone surface passes a lease.
- **Drive's behaviour changes in one way:** it takes the lease before a drain and gives it back
  after. With no Photos engine on the phone, which is every phone until PR 2, the lease is always
  free.
- **Drive's first drain on this build is a hand-over** (no app is on record), so it checks content
  once even with skip-duplicates off. With the shared cursor that is the photos new since the last
  drain.
- **A drain that is turned away leaves the status as it was** and looks again when the record says
  it can. There is no new backup state. A run handed to the other app for good is closed as
  `Disabled` in the app that gave it up, never as "Backed up N".
- **`PhotoBackupSurface.start` has no default right:** every call site passes one, and Drive
  passes a new lease per engine.
- **Left as they are** (review, 2026-12-22): a run that was handed away keeps showing its
  figures ("Backing up x of y") until the app drains again or is told the drain is not its own;
  the first backup ever on a phone is a
  hand-over and hashes the whole library once with skip-duplicates off; older docs still say
  `DriveBackupSurface`; the surface's test seams are visible from Swift.

### 6.9 As built: PR 2 (2026-12-22)

| Piece | Where |
|---|---|
| Who runs the backup | `PhotosBackup` (`Runner`: `DRIVE`, `PHOTOS_WITHOUT_ACCESS`, `PHOTOS`); `PhotosBackupRunnerTest` |
| The settings with no engine | `PhotoBackupSurface.startSettingsOnly` |
| One upload path on an iPhone | `IosBackupUploadSource` (Drive's delegate forwards to it) |
| The uploads' bindings, for both apps | `photoBackupUploadModule` (`:tenshu-sdk-ios-backup`); Drive's runtime includes it in place of its own lines |
| A removed Drive's staged uploads | `adoptStagedUploads`; `AdoptStagedUploadsTest` |
| Settings → *Backup*, the question, the session, the wake | `ios/photos-ios/Sources/PhotoBackup.swift` |

**Photos builds an engine only as `PHOTOS`.** Otherwise it holds the settings rows alone, so the
status row can show the stored switch and nothing can fetch from PhotoKit. That is what keeps the
photo-library question at the switch: PhotoKit asks by itself at the first fetch, and the engine
fetches as soon as it runs with the switch on, which Drive may have left on (Q5).

| Moment | What Photos does |
|---|---|
| Launch, before Swift has answered "is Drive here" | reads it as "yes": no engine |
| Drive not installed, the question never answered | no engine; the switch shows off; the first tap asks |
| Drive not installed, access granted | the engine, under the lease (`mayDrain` is the same test) |
| Drive appears | the next foreground or wake ends the engine; a drain already running is turned away at its next file by the lease, once Drive asks |
| Drive vanishes | the next foreground or wake takes over Drive's staged uploads, **whether or not Photos backs up or may read the library**, then builds the engine if it may; its first drain is a hand-over (§6.4) |

- **"Is Drive here" is asked on the main thread by Swift** (`canOpenURL`) at launch, at each
  foreground and at the start of a refresh wake. There is no notification for an install, so
  between two of those moments the lease is the guard, not this answer.
- **The switch shows what is true for Photos**: on only when the stored switch is on and Photos may
  read the library. With the row left on by a removed Drive and no grant, it shows off, and turning
  it on asks.
- **Turning the switch on keeps a scope that is already stored.** The switch is written through
  `writeBackupSwitch`: from off it selects the whole library, as in Drive; when the stored switch
  is already on (Drive left it on with *Selected albums*, and Photos showed it off for want of
  access), the albums stay. `BackupSwitchTest`.
- **The wake is armed from the stored row, read once** (`PhotoBackupSurface.storedEnabled`), never
  from the first value of `observeEnabled`, which is its seed `false` and would take the wake back
  at every foreground. A row that could not be read changes nothing; only a stored "off" cancels.
- **A removed Drive's staged uploads are taken over whenever Drive is not installed**, not only
  when Photos drains: they are sealed blobs of rows that are already synced, Drive's manual
  uploads among them, and sending them reads no photo. Drive's journal is removed only when
  nothing was left behind; a blob that could not be moved keeps its entry for the next look.
  When both apps staged one ref, Photos' own is kept: for a chunk the bytes are the same, for a
  manifest (its ref comes from the contentId) Photos' is the later one.
- **A completion with no graph is kept and settled at the next install.** iOS relaunches Photos
  for the session's events without a runtime; the completions are held in memory and settled in
  one coroutine with the resume after them (`BackgroundUploadManager.settleThenResume`), so what
  landed is not sent again. A completion that arrives while the graph is being attached is
  picked up by whichever side takes the list. ⚠ Open: a process iOS ends before Photos
  is opened loses them, and those chunks are sent once more (the relay stores them once).
  Installing the runtime in that relaunch, as the refresh task does, would close it, and was not
  done without a phone to see what the entry gate does to a launch with no protected time. Drive
  has the same gap.
- **A refresh wake kicks sync** (`syncNow`) before its drain, as Drive's does, so rows saved
  since the last push go out in that wake. The rows of the wake's own uploads are saved after the
  kick: they go out with the scheduler's tick inside the window, or at the next wake. ⚠ Read, not
  observed.
- **A lease per engine**: `PhotosBackup.refresh` builds a new one for each engine it starts.
- **The switch is live only once a plan is confirmed**, with or without Control, as Drive's is
  since its guideline-5.6 change; a backup that is already on stays live so it can be turned off.
  The disabled switch has two sentences: Control is not installed, or it is and has no plan.
- **Identifiers.** Session `app.tenshu.photos.content-upload` (the model download is
  `app.tenshu.photos.model-download`, Drive's upload `app.tenshu.drive.content-upload`); refresh
  task `app.tenshu.photos.backup-refresh`, armed only while the runner is `PHOTOS` and the switch
  is on; staging directory `photos-upload-staging`. `UIBackgroundModes` gains `fetch`.
- **Photos' graph now writes content through the background session in every case**, also for
  *Add Photos* and an edited copy: the binding is the graph's, and a graph is assembled once.
  With no bridge it falls back to the foreground store, as Drive's does.
- **The album picker is Photos' own and smaller than Drive's**: no new-album prompt, because
  Photos installs no prompt bridge and asks for no notification permission. An album that
  appears is recorded as known and not announced.
- **Sources are images and videos of the photo library**, as in Drive: the source is the same
  `IosMediaSourceProvider`.

### 6.10 After the first phone pass (2026-12-24)

On an iPhone 17e paired into an existing realm with a plan: the hand-over in both directions
mid-backup uploaded every item once (66 photos, then 76 with videos); "Paused: no connection"
came and went by itself. Two defects, both fixed here.

- **Defaults shown as settings while the engine starts.** For some seconds after Drive was
  removed, Photos showed the switch off, then "All Photos" for a stored choice of two albums.
  The stored rows were intact (read on the phone after a relaunch). Each observed row seeds a
  default ahead of the stored one, and the surface's own fallback while no graph serves is
  "All Photos". The screens now read `PhotoBackupSurface.observeSettings`: `null` until the
  switch has been read, then the rows as stored. Until then the switch is disabled and no
  scope is shown. ⚠ `writeBackupSwitch` writes nothing for a switch it could not read: before,
  a tap in that window read as "turning on from off" and reset the scope to the whole library.
  ⚠ How "All Photos" came to be drawn beside a switch that was on was not derived from the
  code: with the old observers the row should have been hidden or have read "None".
- **Limited photo access with an album choice backed up nothing** and said "Your photos are
  backed up". iOS shows an app no album under limited access, so the stored album ids matched
  nothing. The engine now drains the allowed photos whatever is stored
  (`BackupScopeSelection.drained`, through `galleryBackupSource`'s `drained`); the stored
  choice is not written and applies again with full access, and "selected albums" with none
  picked drains the allowed photos too. Both apps hide "Photos to back up" under limited
  access; the notice already says only the allowed photos are backed up.
  ⚠⚠ What is drained is the user library under an id of its own, `ALLOWED_PHOTOS_BUCKET_ID`, so
  its watermark is its own: on the library's bucket, the newest allowed photo would hide every
  older photo from the first drain with full access. Same destination folder, so a photo
  already there is skipped by its path. With full access back and albums chosen, an allowed
  photo is offered again for its album's folder; the content check skips it unless the user
  turned "skip what the realm already holds" off.
  ⚠ Open: an older photo allowed later is behind the date watermark (`tech-debt.md`, *"iPhone
  backup under limited photo access"*).

Not yet seen: the background refresh wake uploading with the phone locked.

## 7. What this does not change

- Android and desktop: Photos does not drain there, and Drive's "+" is unchanged.
- No schema'd type is reshaped (House Rule 9). The lease is a file beside the store, not a row
  (§6.4), so `SchemaShapeBaselineEnforcementTest` names nothing to bump.
- The threat model: no asset A1 to A4 or A9 and no relay shape is touched. The lease file holds
  two app names, a random token and two timestamps; no key and no user data. PR 2 lets Photos
  read the photo library and send from its own background session, which the threat model
  described for Drive only: T-B-04 is amended in PR 2 (the second consent surface, the staged
  chunks changing hands).
- The relay still sees ciphertext only.

## 8. Open questions

1. **Q1, device label.** Answered (§6.4): the device's name, because the standalone mint names the
   Device row. ⚠ The name is the generic "iPhone" on iOS 16 and later.
2. **Q2, videos in Phase 1.** Answered: images only (§5.1).
3. **Q3, capture time and place.** Answered for the time: Photos passes it (§5.1). The place was not
   looked at: whether a picked photo gets its GPS position from its EXIF is unchecked.
4. **Q4, AI standalone.** Do the two consent switches save without Control (`PhotosModelsCopy.kt`)?
5. **Q5, cursor hand-over.** Answered (§6.4): shared, switch included, so a hand-over resumes.
6. **Q6, the bucket's name.** "Added in Photos" is English in a path every device sees. Localise it
   at creation, or keep one spelling for the realm?
7. **Q7, Phase 2 at all.** Answered by the maintainer on 2026-12-22: yes. "Photos + Control, no
   Drive" is to back up.
8. **Q8, the removed app's staged uploads** (§6.4, the last warning). Answered for Drive removed
   (§6.9): Photos moves the chunks into its own staging directory and sends them. The other direction, Photos removed while its uploads were in flight, needs Drive to learn that
   Photos is gone, which today it cannot ask (`tenshu-photos` is not in Drive's query schemes).

## 9. Not verified

Phase 1's own checks are in §5.1.

**PR 1 of Phase 2.** Run: the lease and the two-engine cases on the JVM (`:app-ingest:desktopTest`),
with two mutants of the engine's checks killed by them; the gates named in the PR. Read, not run:
everything about two real processes. In particular:

- **The lease file was never contended by two processes.** `AppGroupDrainLeaseStore` is tested in
  one process with two handles. Two apps on a phone, one suspended mid-drain, was not run.
- **No drain ran on iOS.** A simulator has no plan and Drive's backup needs one; the phone was not
  used. That Drive still backs up on a phone with this build is unverified.
- **The 60 s and 20 s are chosen, not measured.** How long iOS lets a backgrounded holder renew was
  not observed.
- **Two processes writing one path was not raced on a device.** What remains open there is in
  §6.4 (*The holder that lapsed*).
- The line counts in §6.2 are `wc -l` of the files before they moved.

**PR 2 of Phase 2.** Run: `PhotosBackupRunnerTest` and `AdoptStagedUploadsTest` on the iOS
simulator's test host, the pinned plist tests, the Swift build of Photos and Drive. Read, not run:

- **No photo was backed up by Photos.** Not on a simulator (no plan, and the engine was only built
  in a test, with the switch off) and not on a phone. The first real drain is the maintainer's:
  Photos and Control with a plan, no Drive.
- **The Settings section was compiled, not looked at.** No screenshot, in either language, in
  either state.
- **The photo-library question was not seen.** That it appears at the switch and not before rests
  on the code path (one `requestAuthorization`, no engine before a grant) and on the runner test,
  not on a device.
- **The hand-over was not walked on a phone**: install Drive while Photos backs up; remove Drive
  with uploads in flight. On a simulator the shared container falls back to each app's own
  directory (`sharedReplicaDirectory`), so two apps there share neither the lease nor the staging
  directories: this can only be shown on a phone.
- **The background session and the refresh wake never fired.** The simulator does not suspend an
  app the way a phone does, and `BGTaskScheduler` grants nothing there.
- **`InfoPlist.xcstrings`** is the first in this repo: that the German purpose string reaches the
  system prompt was not seen.
- **The support pages changed with this PR must go live with the build, not before**: until the
  build ships, the page would promise a switch the shipped app does not have.
