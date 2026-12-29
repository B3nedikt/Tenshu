# File Upload Without Holding the File — Bounded-Memory Ingest

**Status:** **P0, P1, P2, P3 and P5 up to the phone check built** (as-built: §6a to §6h); P4's descriptor read, video stills and overwrite are built (§6j to §6l); §6k lists what Android still reads whole. ⚠ **An upload takes a file up to a little under 8 GiB** (§6h), **and on a desktop up to about 1.9 TiB**: larger content goes out as segments (`file-large-file-segments.md` §11.17); the Linux mount still stops at 2 GiB. Explorer (Windows) stages and streams its uploads since 2026-12-25 (§6m). ⚠ The iPhone backup takes a video up to that same 8 GiB since 2026-12-25, **before the phone check** (§6i, the maintainer's decision). §8's questions were decided with the maintainer on 2026-12-23
(each carries its decision).
Re-read against the code 2026-12-23: §1's table gained the Linux and Windows bridges, §4 D6 and
§6 P5 gained the iPhone design (open question 3 is answered), and §1a names the first consumer
that is waiting on it.
**Prompted by:** the Finder integration's 2 GiB upload cap
([`desktop-macos-integration.md`](desktop-macos-integration.md) §5b) — which turned out not to be
Finder's limit at all.

---

## 1. The problem

Every way a file enters a realm ends in `UploadFileImplementation.uploadFile(…, data: ByteArray, …)`
(`services/file/file-service-proxy/…/impl/UploadFileImplementation.kt`). The whole file is one array in the
proxy's heap, on every platform:

| Entry | Where the whole-file read happens |
|---|---|
| `UploadFile` / `ReplaceFile` (+ `Bg`) | the `TByteArray` op parameter |
| Android `UploadSourceFile` / `ReplaceSourceFile` | `FileInputStream(pfd).readBytes()` (`AndroidFileUploadImplementation.kt`) |
| iOS source-file ops | `IosUploadSourceReader.readBytes` (`IosSourceFileImplementations.kt`) |
| Drive desktop app | `readWithBudget`, which returns the whole file as a `ByteArray` sent inline (`DesktopFilesRepositoryPlatformDelegate.kt`) |
| Control `FolderWatcher` (synced folders on desktop) | `File(…).readBytes()` (`FolderWatcher.kt`) |
| Finder bridge | `createFileFrom` / `modifyContentsFrom` read the staged file whole through `FileProviderStaging.openUpload` (`ControlFileBridge.kt`; refused above `MAX_UPLOAD_BYTES`, just under 2 GiB) |
| Linux file-manager bridge | the staged file is read whole (`LinuxDriveStaging.kt`: "too large to upload whole"; `LinuxDriveWrites.writeLimit` caps a write by the heap) |
| Windows Explorer sync root | `readAll` into one array; a file over it is reported `TOO_LARGE` and not uploaded (`ExplorerSyncRoot.kt`). Staged and uploaded by name since §6m |
| iPhone photo backup | `IosPhotoLibrary.readOriginalBytes`: PhotoKit's chunks appended to one `NSMutableData`, copied to one `ByteArray`, **twice per asset** (the duplicate hash in `IosBackupUploadSource.contentHashOf`, then the upload op) |
| Takeout photo import | one archive member per `uploadFile` call |

Consequences: a file above 2 GiB cannot be uploaded at all (`ByteArray` is `Int`-sized); a large
video costs its full size in heap, several times over on desktop (client read, wire frame, proxy
copy); and the desktop UDS path caps one request at 256 MiB (`StreamFramer.MAX_FRAME_BYTES`).
[`media-processing-pipeline-sweep.md`](media-processing-pipeline-sweep.md) F2 already names the
phone half of this ("a large video is read whole … likely OOM"; verification owed).

⚠ **A multi-select pick multiplies it by N.** Drive used to start every picked upload at once, so
a 50-photo pick held 50 whole files in Control's heap together. `AddFileActionsViewModel` now caps
picked uploads at 3 in flight. That bounds the *count*, not the per-file cost, which is still this
doc's job.

**What is already fine.** The content *emit* reads the stored file 2 MiB at a time with bounded
concurrency and never sees the upload array (`SyncObserver`; residency
`O(4 × 2 MiB)`). The download side reassembles into a `.tenshu-partial` by ranged writes and moves it
into place (`FileContentManifestApplier`). So the store and the wire are streaming
already; the gap is the **ingest** in between.

## 1a. The consumer that is waiting: videos in the iPhone backup

The iPhone backup has had an *Include videos* switch since 2026-12-23
([`drive-synced-folders.md`](drive-synced-folders.md) open-Q4, §3.5a). On iPhone the proxy runs
**inside the app** (route 1), so the whole-file array is in a process iOS ends when it grows too
far, and the backup makes that array twice. The stopgap that shipped with the switch:

- A video **over 256 MiB is skipped, not attempted** (`IosPhotoLibrary.MAX_ORIGINAL_BYTES`), and
  the run's summary and the screen say so. About three copies can be alive at once, 768 MiB at
  the limit.
- **Videos are off by default.** Turning them on by default at turn-on (iPhone and Android) is
  decided in principle and **waits for P5**: a default that silently leaves out every long video
  is the wrong one to ship first.

What P5 owes that backup when it lifts the limit:

1. **The skipped videos sit behind the videos' watermark** (a skipped video moves it, so later
   ones are not listed again on every drain). Raising the constant offers none of them. P5 must
   offer, once, every video larger than the old limit in each selected folder, whatever the
   watermark says; they are told apart from backed-up ones by the ordinary content and path skip.
2. **The size no longer has to be known up front.** It is read today from an undocumented
   PhotoKit property (`tech-debt.md`, *"iPhone backup reads a video's size from an undocumented
   PhotoKit property"*); with a file on disk the size is the file's.
3. **Default-on at turn-on**, with a true three-way read of the stored choice (set, never set,
   could not be read), tested against the real preference store, plus the threat-model T-B-01
   amendment and the Photos setup sheet rule. Not before a long 4K video has gone through on a
   phone.

## 2. What the bytes are used for today

`uploadFile` uses `data` for six things. Each needs a different answer.

| Use | Today | Needs |
|---|---|---|
| Size for the quota gate | `data.size` | the size, **before** any write |
| Whole-file hash | `wholeFileHashOf(data)` — a chain over fixed 2 MiB pieces | a sequential fold at exactly that stride; three incremental forms already exist (§4 D2) |
| "Do we already hold exactly these bytes" (`heldContentId`) | stored `ContentHash` and `ContentId` match, no unsent-content marker for that id, and a windowed compare of the stored file against the array | source-vs-store compare by ranges, **before** the stored file is overwritten |
| Local write | `fileDatabase.writeByteArray(filePath, bytes)`, straight onto the final path | ranged writes into a per-operation temp in `incoming/`, then `moveFile` |
| Thumbnails and motion thumbnail | decoders take a `ByteArray` on every platform | see D4 — this is the part that is not uniformly solvable |
| Media metadata | `readMediaMetadata(bytes)`, indexes the array | a positional reader; MP4's `moov` may sit at the end of the file |

## 3. Goals and non-goals

**Goals.** (1) Peak proxy memory for an upload independent of file size, for the file's bytes
themselves. (2) No size cap below what the store and quota allow. (3) No schema change. (4) Every
existing behaviour pinned by the tests in §7 unchanged.

**Non-goals.** Resumable uploads; changing the emit, the manifest or the hash; streaming *into*
image decoders (an image is decoded whole by every platform codec — D4 bounds it instead).

## 4. Design

**D1 — an `UploadSource`, not a `ByteArray`.** `uploadFile` takes a small interface:
`size: Long` and `readRange(offset: Long, length: Int): ByteArray`. Implementations: an in-memory
one (every existing caller keeps working, bit for bit), a path/staged-file one (JVM), a descriptor
one (Android), a file-URL one (iOS). `UploadFile(data)` stays as an op — it is the right one when
the caller genuinely holds bytes.

⚠ **Not every source can seek or knows its size.** An Android provider may hand over a pipe, or a
cloud-backed descriptor whose length is unknown until it has been read. Such a source declares
itself *sequential* (`size == null`, no `readRange`). The proxy spools it once into the operation's
temp file (D2) while hashing. Every later step (the D3 compare, the quota gate, the D4 reads) then
reads that temp file, which is seekable. A sequential source therefore costs one temp copy on
disk, never a second read of the source, which it could not do.

⚠ **The spool is bounded by free disk, not by the quota.** The quota gate needs the D3 answer
first: an unchanged replacement must succeed on a full realm (`ReplaceQuotaGateTest`), and whether
it is unchanged is known only once the whole source has been hashed. So for a sequential source
the order is spool → D3 on the temp → quota gate on the spooled size → move. The temp is not
stored content, so it does not count against the quota; the spool aborts when it would leave less
than a fixed margin of free disk, which is what protects the device. A new upload (not a
replacement) can never be a no-op, so its spool may also stop as soon as its count exceeds what
the quota still allows.

**D2 — one sequential pass writes and hashes.** The source is read in 2 MiB strides; each stride is
written with `writeBytesRange` into a temp file and folded into `IncrementalSha256`. At the end
the hash is known and the temp is moved onto `filePath`. This is the download path's shape
reused. The fold lives in `core-common` beside `wholeFileHashOf` since P0 (§6a says which of the
private copies moved onto it and which did not).

⚠⚠ **The temp is unique per operation, and it lives outside the user-file namespace.** It goes in a
reserved `incoming/` directory beside the content root, on the same volume so the final move stays
a rename, named by a random operation id: never a fixed name, and never a suffix on `filePath`.
- *Unique:* two overlapping uploads or replacements of the same destination would otherwise write
  ranges into one file and interleave while each hashed only its own strides, so the file moved
  into place would match neither hash. The move is the commit point: the last move wins, and the
  file it puts in place is the one its hash describes.
- *Outside the namespace:* a file name is whatever the user chose, so no suffix is reserved. A
  user can upload `notes.tenshu-incoming-1234`, and a sweep matching a pattern under the content
  root would delete its stored bytes. No `FileDatabase` path maps into `incoming/`, so everything
  in it belongs to an upload operation.

A failed operation deletes its own temp, and a sweep clears `incoming/` of files left by a crash
(⚠ as built it goes by age, not "empties": §6b).

**D3 — the unchanged-overwrite no-op needs its own pre-pass.** An overwrite with identical bytes
must succeed on a full realm (`ReplaceQuotaGateTest`) and must not rewrite the file. That decision
needs the hash *before* the quota gate, and the gate must run before any write. So:

1. Replacing, the stored size equals `source.size`, the row carries a `ContentHash` and a
   `ContentId`, **and** no unsent-content marker exists for that `ContentId` → read the source
   once to hash it (no write), compare the hash to the stored one and then the bytes by ranges
   against the stored file. If identical, call `ensureContentOnRelay` for the kept `ContentId` (it
   re-emits under the same id when the relay cannot confirm it holds the content, which
   `UploadOverwriteReclamationTest` pins) and stop. ⚠⚠ The marker condition is the easy one to
   lose: a write interrupted between saving the row and journalling its bytes leaves row and bytes
   matching with nothing uploaded, and retrying the same overwrite is what finishes it. A byte
   compare alone would turn that retry into a no-op. These are `heldContentId`'s conditions and the
   no-op's relay check today; the refactor changes only where the compared bytes come from.
2. Otherwise → quota gate on `source.size`, then the D2 pass.

Only a same-size overwrite pays for two reads. Everything else is one. A sequential source (D1)
has no size up front, so it takes the spool-first order described there, and its D3 compare
reads the temp instead of the source.

**D4 — derived data is read from the stored file, under a decode budget.**
- *Media metadata:* `readMediaMetadata` gains a positional-reader form over
  `FileDatabase.readBytesRange`. It needs box headers plus the `moov` / `meta` payloads, and never
  reads `mdat` whole. ⚠ A HEIC/HEIF's EXIF item can live *inside* `mdat`: `readHeifExif` follows
  `iloc` to an absolute extent, and `aHeicYieldsTheCoordinateThatUsedToBeLost` pins the GPS and
  camera fields it yields. So the reader also does a bounded read of each extent `iloc` names for
  the EXIF item, wherever it sits. JPEG and PNG need only a prefix.
- *Video posters and motion thumbnails:* the decoders already accept something file-shaped —
  Android via a `MediaDataSource`, iOS via a temp path — so they move to a file-backed source over
  the stored file. JVM has no video decoder and stays as it is.
- *Images and PDFs:* every platform codec decodes from the whole encoded file. They keep doing so,
  from the stored file, **only below a budget** (proposed: 256 MiB encoded); above it the upload
  succeeds without stills. This is the one place the result differs from today — today such a
  file fails or exhausts the heap instead.
- ⚠⚠ **Skipped stills need a repair path, which does not exist yet.** The thumbnail backfill
  (`ThumbnailClassBackfill`) deliberately leaves out `LIST` and `LARGE`, because upload is assumed
  to have minted them, and iOS registers no backfill schedule (only Android and desktop call
  `registerThumbnailBackfillSchedule`). A file over the budget would therefore never get a default
  thumbnail, not get one late. So P3 also teaches the backfill to mint a missing `LIST`/`LARGE`
  when no decline sentinel is recorded for it, under the same budget, and registers the schedule
  on iOS. A file over the budget on every device gets a decline sentinel and shows the generic
  icon.

**D5 — desktop callers hand over a file, by staging it.** There is no JVM implementation of
`UploadSourceFile` / `ReplaceSourceFile` (`JvmFileServiceProxyImplementationFactory` handles only
`GetPreview`). It gets one, taking a **staged file name**, not an arbitrary path:

- Control cannot simply open the path the user picked in Drive. macOS consent is per binary, so
  Drive's file-dialog grant does not extend to Control
  ([`drive-upload-source-read.md`](drive-upload-source-read.md), the TCC paragraph), which is why
  that doc left desktop on `UploadFile(data)`.
- The Finder work already built the alternative: the client clones the file into the App Group
  container's staging directory and sends its name (`FileProviderStaging`, threat model T-C-16).
  The Drive desktop app and `FolderWatcher` use the same hand-off; on APFS the clone costs no
  extra disk.

This amends that doc's "leave desktop on `UploadFile(data)`" — the reason for it (no way to hand
Control a file) no longer holds.

**D6 — phones.** Android reads from the descriptor it is already handed, in strides, instead of
`readBytes()`. iOS reads from a file URL.

**D6a — iPhone: PhotoKit writes the original to a file, and everything reads that file.**
(Answers §8 question 3; read from the SDK header `PHAssetResourceManager.h`, not run.)

PhotoKit offers two ways to an original's bytes, and neither needs it in memory:

| | `writeDataForAssetResource:toFile:options:completionHandler:` | `requestDataForAssetResource:options:dataReceivedHandler:completionHandler:` |
|---|---|---|
| Delivers | the whole resource, written by PhotoKit to a file URL we name | chunks, pushed to a handler |
| Memory | none of ours | one chunk, if each is written out as it arrives (today they are appended to one buffer) |
| iCloud original | downloaded when `networkAccessAllowed` is set, as today | same |
| Cancel | ⚠ **none**: it returns `void`, there is no request id | `cancelDataRequest` |
| Progress | `progressHandler` covers the iCloud download only | every chunk |

**Proposed: the chunked request, written to a temp file as it arrives**, not `writeData…toFile`.
It is the same file at the end, and it keeps what the backup needs: Stop and an OS stop of the
job can cancel it (a multi-GB iCloud download that cannot be cancelled outlives the backup's
right to run), and the hash can be folded over the chunks as they pass, so the file is read once
less. `writeData…toFile` stays the fallback if the chunked path misbehaves on a device.

What follows from having a file:

- **The duplicate hash** (`IosBackupUploadSource.contentHashOf`) is the 2 MiB fold over the
  chunks while they are written (`foldContentHash`, which `PlatformContentHashTest` already pins
  to `wholeFileHashOf`). No second read of PhotoKit, and none of the file.
- **The upload op takes the file**, as the seekable `UploadSource` of D1 (`size` is the file's
  size, `readRange` a positional read). The asset is exported **once per backup** instead of
  read twice: the temp file made for the hash is the one handed to the upload, keyed by the
  asset's identifier for the length of that item, deleted when the item is done or skipped as a
  duplicate.
- ⚠ **Where the temp lives.** In the store's `incoming/` directory (D2), so that the D2 "write
  to temp, then move" can be a **rename of this file** rather than a second copy: the export is
  the temp. That halves peak disk (see the next point) and is why the iPhone source should be
  allowed to hand its file over to the op for keeps. It needs `incoming/` to be reachable from
  the app that exports, which on route 1 it is (same process, same container).
- ⚠⚠ **Peak disk is the cost that replaces peak memory.** Today: the stored copy plus the sealed
  chunks staged for the background session (below). With a separate export temp it would be
  three times the video for a while; with the rename it stays at two. A 4 GB video on a nearly
  full phone must fail before the export with "not enough space on this iPhone", from the same
  free-disk margin D1 defines for a spool, not half-way through.
- **The background upload session is unaffected, and that is worth saying.** It never sees
  plaintext or the original: `SyncObserver.emitFileContent` reads the **stored** file 2 MiB at a
  time, seals each chunk, stages the ciphertext as a small file in the App Group container, and
  the Swift side hands those files to the background `URLSession`
  (`BackgroundUrlSessionContentBlobStore`, `BackgroundUploadBridge`). `uploadTask(with:fromFile:)`
  is already file-based. So P5 changes how the original reaches the store and nothing after it;
  House Rule #1 is untouched.
- ⚠ **Staged ciphertext for a large video can be as large as the video.** `putChunk` returns once
  a chunk is staged, not once it is sent, so nothing in the emit waits for the session; how far
  staging runs ahead of sending for a 4 GB video was **not measured**. Whether the emit should
  wait when the staging directory holds more than a bound is a P5 design point (§8 question 8).
- **Posters and the motion thumbnail** read the stored file by path (`AVAsset` over a file URL),
  which is D4's "file-backed source" and already how iOS decodes video; they stop taking the
  array.
- **When the export runs is unchanged:** in a drain, as the read does today; what finishes in the
  background is the upload of chunks already staged.

## 5. What it costs

- **Disk, briefly:** an overwrite holds the old and the new file until the move.
- **A second read** for same-size overwrites (D3).
- **Stills above the budget arrive late** (D4), by the backfill extended in P3 rather than at
  upload; a file over the budget on every device keeps the generic icon.
- **A temp copy for sequential sources** (D1), and a reserved `incoming/` directory, swept by age at
  proxy start (D2).
- **Plaintext staging** on desktop for the Drive app and `FolderWatcher` too — same mitigations and
  the same residual as T-C-16, which needs a line saying the directory now serves three callers.

## 6. Phases

Each is shippable alone and leaves every caller working.

| | What | Lifts |
|---|---|---|
| P0 | `UploadSource` seam with only the in-memory implementation; the hash fold in `core-common`. No behaviour change. | nothing — it is the refactor the tests in §7 must survive |
| P1 | D2 + D3 in `uploadFile`; JVM source-file ops over staging (D5); the Finder bridge uses them. | the ingest's in-memory copy for Finder uploads (⚠ **not** the 2 GiB cap, see below) |
| P2 | Drive desktop app and `FolderWatcher` stage instead of sending bytes. | the 256 MiB UDS frame cap; the client-side copy |
| P3 | D4: positional metadata reader, file-backed poster/motion sources, the decode budget, the backfill minting a missing `LIST`/`LARGE`, and its schedule on iOS. | the 2 GiB cap; the last whole-file reads on desktop |
| P4 | Android descriptor streaming, including sequential sources (D1), + file-backed `MediaDataSource`. | F2 on Android |
| P5 | iOS (D6a): PhotoKit export to a temp file with the hash folded on the way, the file handed to the op, file-backed poster and motion sources; then what §1a lists (the once-only offer of videos over the old limit, default-on at turn-on). | F2 on iOS; the 256 MiB limit on backed-up videos |

### 6a. P0 as built (2026-12-23)

- `UploadSource` (`size`, `readRange`) and `InMemoryUploadSource` in
  `file-service-proxy/…/impl/UploadSource.kt`, module-internal for now. `uploadFile` has two
  overloads: the one taking a `ByteArray` wraps it, so no caller changed. ⚠ D1's *sequential*
  source (no size, no `readRange`) is **not expressed yet**: the interface is the seekable form
  only, and the sequential one arrives with the spool (P1/P4).
- **What already goes through the seam:** the size for the quota gate, the whole-file hash, and
  the compare with the stored copy. So D3's unchanged-overwrite no-op already works for a source
  that can only be read by range (`UploadSourceTest`).
- **What does not:** the local write, the stills, the metadata parse, the motion thumbnail and
  the no-emitter fallback take the file whole, through one function (`wholeFile`) that **refuses
  a source that is not in memory**, before anything is written. That function is the list of
  what P1 and P3 have left to replace.
- **The folds in `core-common`** (`WholeFileHash.kt`): `wholeFileHashOfRanges` (by position) and
  `wholeFileHashOfStream` (sequential, short reads gathered into full chunks), pinned against
  `wholeFileHashOf` by `WholeFileHashFoldsTest`. Now using them: `uploadFile`,
  `FileDatabase.wholeFileHashAt`, app-ingest's `foldContentHash` (and so Drive's
  `foldPlatformContentHash` and the iPhone backup), and the Windows sync root's `hashOf`.
- ⚠ **Left as they are, on purpose:** `SyncObserver.readWholeFileHash` folds whatever a short
  read returns where the shared fold answers "no hash", and what its caller does with each was
  not traced; `ReplacedCopies.hashAt` could use the positional fold (it is inline, so the `yield`
between chunks survives) and is a candidate for P1. The manifest applier and
  `StreamingContentSession` fold chunks they are decrypting anyway and have no read to share.

### 6b. P1's shared half as built (2026-12-23)

D2 and D3 in `uploadFile`, for any source that is not bytes in hand. ⚠ **No production caller
passes one yet**: the desktop source-file ops (P1's other half) and the iPhone export (P5) are
the first, so what follows is exercised by tests only (`StreamedUploadTest`).

- **Bytes in hand take the path they always took**: one hash over the array, one write of it.
  Only a streamed source goes through the temp file. Splitting it this way keeps every existing
  caller bit for bit, and keeps the web's store, whose ranged write rewrites the whole file, off
  a path that would make an upload quadratic there.
- **`IncomingFiles`** (`core-common`), reached through `FileDatabase.incomingFiles()`: positional
  write, size, `moveInto(name, toPath)`, delete, and `deleteWrittenBefore`. `null` on a store
  that has none, and then a streamed upload is refused before a byte is read.
  - Desktop and hub (`JvmFileDatabase`): a directory **beside** the root, `<root>.incoming`.
  - iPhone (`IosFileDatabase`): `files.incoming/` beside `files/` in the App Group container,
    given the same data-protection class and backup exclusion as `files/` at every open.
  - In memory (tests): a map of its own.
  - ⚠ **Android has none yet** (P4), nor has the web: both refuse a streamed source.
- **The order for a streamed source:** refuse what cannot work (no incoming area; a proxy whose
  only emit is the single whole-file block, §8 question 6) → the D3 pre-pass → the quota gate on
  `source.size` → one pass that writes each 2 MiB stride and folds it into the hash → inside the
  owned span, `moveInto` where the array write used to be. The hash on the row is the one folded
  while **writing**, whatever the pre-pass read.
- **D3 costs nothing unless it can succeed:** `heldContentId` now asks for the hash last, after
  the row's hash and id, the unsent marker and the stored size have all allowed the no-op. A
  replacement of another size reads its source once; one of the same size reads it twice when
  the bytes differ, and twice when they are the same (hash, then the compare with the stored
  copy) without writing anything.
- **Failure leaves nothing:** the temp is deleted however the upload ends, and until the move
  the stored file and its row are what they were. **The move replaces in one rename**
  (`Files.move` with `ATOMIC_MOVE`, `rename(2)` on iPhone), so the destination holds the old
  file or the new one and a move that fails keeps the old one; the delete-then-rename of
  `moveFile` is only the way out where a volume cannot rename atomically.
- ⚠⚠ **The row is read again right before the move.** Writing takes as long as the file is
  large, and everything decided before it (that a new file has no row; which content a
  replacement supersedes) can stop being true meanwhile: a peer's row syncs in, another upload
  of the same path finishes. A new upload then gets `AlreadyExistsError` as if the file had
  been there from the start, and a replacement whose target changed fails, in both cases with
  nothing moved (`StreamedUploadOverlapTest`). ⚠ The replacement's failure is untyped; its
  caller retries, which re-reads the row.
- ⚠ **On a Mac or a Windows PC the last writer owns the spelling.** With `/Report.pdf` stored,
  a streamed upload to `/report.pdf` leaves `report.pdf` on the disk, where bytes in hand write
  through and keep `Report.pdf`.
- ⚠ **The crash sweep is by age, never "empty it".** On iPhone several processes share
  `files.incoming/`, so emptying it at one app's start would delete a file another app is
  writing. A file nothing has written to for 24 hours is removed, when the file service starts
  and before each streamed upload. ⚠ For P5: "the export is the temp" must not let an export
  sit unwritten for a day before its upload starts, or another app's sweep removes it.
- ⚠ **Derived data is interim.** After the move, a streamed upload reads the **stored** file
  whole for its stills and metadata, and once more after the emit for the motion thumbnail
  (never held across the emit), when it is at most 256 MiB (the D4 budget), and makes none
  above it. ⚠⚠ That is still an array of the file's size, on a path meant to be bounded, and
  on iPhone an allocation that fails is an abort: **P5 must not route a video through this**;
  the positional metadata reader and the file-backed poster and motion sources come first.
  The backfill that would repair skipped stills is still P3.
- ⚠ **Not built here:** the sequential source and its spool (D1), and the free-disk margin. A
  streamed upload onto a full disk fails part-way with the store's own error and leaves no
  temp; the "not enough space" refusal up front belongs to P5, with its wording.

⚠ **The 2 GiB cap lifts in P3, not P1.** After P1, `uploadFile` still hands the whole file to
`renderThumbnails` and `readMediaMetadata(data)` before it saves the row, and a file above 2 GiB
cannot be one `ByteArray`. So P1 keeps the bridge's `too_large` refusal
([`desktop-macos-integration.md`](desktop-macos-integration.md) §5b): it removes the ingest copy,
not the cap. P3 replaces both readers (D4), and only then is the refusal
dropped. P3 is also what makes memory flat.

### 6c. P5, first step, as built (2026-12-24): the iPhone takes a file

What an iPhone upload needs before PhotoKit can hand it a file. **A picked file is streamed
from now on; a PhotoKit asset is not yet**, and `IosPhotoLibrary.MAX_ORIGINAL_BYTES` still stands.

- **A movie's metadata is read by range** (`readMovieMetadataByRange`, part of D4): the box
  headers are walked from the store and only `moov` is held (at most 64 MiB), so a streamed
  video says how long and how large it is whatever its size, on every platform. ⚠ It also steps
  over an `mdat` above 4 GiB, which the in-memory walker gives up on (§8 question 5): for a
  **streamed** upload that gap is closed; the in-memory reader is unchanged. A still is not read
  this way (a HEIC addresses its metadata from the start of the file), nor a movie with a
  top-level `meta` box anywhere, which the whole-file reader prefers to the movie's own; both
  keep the whole read under the 256 MiB budget.
- **The iPhone's poster comes from the stored file.** `IosGetPreviewImplementation` hands
  AVFoundation the stored file's path (`FileDatabase.localPath`) instead of reading the video
  into an array and writing it out again. Its cache key for a video is the path, size and write
  time, since the bytes are not there to hash. ⚠ And nothing else over 256 MiB is decoded
  there: it shows a stored class or none.
- **`stillsFromStoredFile`**: `UploadFileImplementation` is told where `GetPreview` can do
  that (iPhone only), and a streamed upload there reads nothing whole for its stills.
  ⚠⚠ `true` on a platform whose `GetPreview` reads the file into an array puts the whole-file
  read back.
- **No read for a motion thumbnail nothing renders.** A streamed upload read the stored file
  whole for the clip even without a renderer or for a file that is no video (every platform but
  Android). It asks first now.
- **A staged source** (`StagedUploadSource`, `IosUploadSourceReader.stage`): a writer that has
  already put the file into `IncomingFiles`, and hashed it while writing, hands it over, and
  the upload renames **that file** into place instead of writing a copy ("the export is the
  temp", §1a). It is the upload's from then on: removed if the upload is refused or changes
  nothing. ⚠⚠ Its hash is taken on trust and becomes `File.ContentHash`. ⚠ It is exempt from
  the age sweep of the upload that takes it, not from another process's (§6b).
- **A picked file is copied a chunk at a time** (`IosFileUploadSource.stage`), so Drive's
  picker no longer holds a picked video whole. A proxy with no content emitter still takes bytes.
  - **Refused before it is copied.** The reader is handed the upload's own refusals
    (`UploadFileImplementation.admit`: a taken destination, a missing folder, a full realm) and
    asks them with the size before it writes a byte; then it checks the disk, and refuses a
    copy that would leave less than 256 MiB free. ⚠ A replacement is not held to the quota
    there: one that changes nothing is taken on a full realm.
  - ⚠⚠ **File descriptors, not `NSFileHandle`**, for the read and for the write into
    `IncomingFiles`: `NSFileHandle` raises an Objective-C exception on a full disk or a source
    that went away, and Kotlin/Native cannot catch one, so the app would end with a partial
    copy left behind. ⚠ The disk refusal's wording is a plain English reason for now; its typed,
    translated form is owed with the PhotoKit export.
- ⚠ **A streamed file that is no movie is still read whole once** for what it says about
  itself (under the 256 MiB budget), on iPhone too.
- **Tested where it runs**: `StreamedPickerUploadTest` (`:tenshu-sdk-ios-drive`, simulator)
  uploads a real H.264 file through a whole runtime and tests the copy by itself. ⚠ The upload
  through the runtime shows that the path works, not that it was taken: the same file got its
  poster from bytes in memory before. ⚠ `:file-service-proxy`'s own simulator tests are switched
  off, so that test and `UploadMintsThumbnailClassesTest` are all that run the upload on
  Kotlin/Native, and the gate only compiles them (`iosTestCheck` runs them).

### 6d. P5, second step, as built (2026-12-24): PhotoKit exports to a file

A photo-library original is no longer held in memory by the backup: one 2 MiB stride is in
hand beside the chunk PhotoKit delivered, whose size PhotoKit does not state. ⚠⚠ **The
256 MiB limit is still enforced**, by the export itself now: nothing here has run on a phone,
and D6a was read from a header.

- **`IosPhotoLibrary.exportOriginal`** is D6a's chunked request: each chunk PhotoKit delivers
  is written into `IncomingFiles` in 2 MiB strides with the hash folded on the way
  (`WholeFileHashingWriter`), and a cancel reaches PhotoKit. A failure (PhotoKit's, the
  disk's, the ceiling) or a cancellation ends the request and removes the file. ⚠⚠ One lock
  is held around every write and around that removal: PhotoKit writes from its own queue, and
  a write landing after the removal would put the file back with nothing to name it.
  ⚠ Chunk order and completion-after-last-chunk are assumed of PhotoKit, as the in-memory read
  assumed them; the length written is not checked against the size PhotoKit states.
- **One export per item** (`PhotoExports`): the duplicate check's export is kept and is the
  file the upload takes, renamed into place (§6c). The original is fetched once where it was
  read twice. ⚠⚠ A kept export is a whole original on disk that no row names. It goes when
  the upload takes it, when a later export pushes it out (64 MiB are kept, the drain's own
  look-ahead, and the newest always), or after ten minutes unclaimed, which is what an asset
  the realm already holds comes to. A process that dies leaves it to the day-old sweep (§6b).
  ⚠ Per process: Drive and Photos each keep their own. ⚠ One export at a time per process: a
  stalled iCloud download holds up the next photo-library upload behind it.
- **The disk is asked first** (§8 question 8): an upload needs its size twice over (the stored
  copy, and the staged ciphertext while it uploads) and a duplicate check once, each with
  256 MiB left free, or the export is refused before PhotoKit is asked. An original of unknown
  size is held to the margin alone.
  **The summary says so for this refusal**: `BackupFailureKind.NOT_ENOUGH_DEVICE_SPACE`, worded
  in each platform's catalogue ("not enough free space on this device"). ⚠⚠ The cause does not
  cross the upload op, where the refusal is an untyped failure shown by its id; `PhotoExports`
  remembers it per asset when an upload's export or kept file is refused
  (`IosPhotoLibrary.wasShortOfSpace`, cleared when the item is next tried) and the drain asks
  after a failed upload (`BackupSource.shortOfDeviceSpace`). ⚠ Not seen on a device.
  ⚠ A disk that fills **during** a write (an original of unknown size, the staged chunks of an
  upload) is still an untyped failure shown by its id. ⚠ An item whose duplicate check fits
  and whose upload does not is exported again by every drain, to be refused again. ⚠ In-process only, which is
  what iPhone is; Android and desktop carry the copy and never raise the kind. ⚠ The item
  stays a failure and is tried again by the next drain: the user may have made room.
- ⚠ **The size is still read from the undocumented property** (§1a point 2) to refuse early.
  The export itself no longer needs it: an original that does not tell its size is exported
  and held to the ceiling as it arrives.
- **Tested**: `PhotoExportsTest` and `WholeFileHashingWriterTest`. ⚠⚠ `exportOriginal` itself
  is **not run by any test**: the simulator has no photo library an automated run may read.
  ⚠ `PhotoExportsTest` drives the cache with a stand-in export, so it does not show that the
  backup routes through it; and the gate compiles it without running it (`iosTestCheck` does).

**Still owed by P5**, in order:

1. **On a phone** (the maintainer's hands): with *Include videos* on, a video of a few hundred
   megabytes backs up and plays from another device; then, with the ceiling lifted in a debug
   build, a multi-GB video kept in iCloud alone, with memory watched in Xcode. Also how far the
   staged ciphertext runs ahead of the upload (§8 question 8), and the length written against
   the size PhotoKit states.
2. Lifting `MAX_ORIGINAL_BYTES` for the export, and the once-only offer of the videos it left
   out (§1a point 1).
3. Default-on at turn-on, with its three-way read and the threat-model line (§1a point 3).

### 6i. The iPhone backup's video limit is the upload's (2026-12-25)

Decided by the maintainer ahead of step 1 above: the phone check has not been made.

- `IosPhotoLibrary.MAX_EXPORT_BYTES` = `LargestUploadBytes` (a little under 8 GiB) is the
  export's ceiling and the backup's `maxVideoBytes`. `MAX_ORIGINAL_BYTES` (256 MiB) is now only
  what `readOriginalBytes` holds in memory. The screens say "Videos over 8 GB are left out."
- **The once-only offer (§1a point 1)** is in `SyncedFolderController`, for any source that
  states a `formerMaxVideoBytes`: while owed, each selected folder's videos are listed from the
  start as well, and those **known** to be larger than the old limit are offered, after the
  new videos. They never move the video watermark and a failure among them does not hold it.
  Each one dealt with is remembered (`drive.backup.videosOfferedAgain`), so one that keeps
  failing does not have the others exported again by every drain. Once a drain has dealt with
  every one, `drive.backup.videoLimitOffered` records the new limit and the extra listing stops.
  ⚠⚠ That row reads zero until written, and is never taken as lower than the old limit: from
  zero every backed-up video would be exported once more. Tested in `VideoWatermarkTest`
  (red without that floor and without the cursor guard). ⚠ Not tested: that a failure among
  them ends no streak; they are last in their folder, so nothing follows them to show it.
- ⚠ The in-memory read no longer reports "too large" for a video the export would take: that
  answer moves the watermark past a video for good.
- ⚠ A video whose size PhotoKit did not tell is not offered again: under the old limit it was
  read, and left out only if the read ran past 256 MiB. Offering every video of unknown size
  would export each one to tell it from a backed-up one.
- ⚠ Drive and Photos share the watermark and update separately: an older build of the other
  app still leaves out a video over 256 MiB and moves the watermark past it, after which the
  offer here has been made and is not repeated.
- ⚠⚠ **Not run on a phone**: no video of several gigabytes, none kept in iCloud alone. An
  export needs twice the video's size free on the phone. Default-on (§1a point 3) is not built.

### 6j. P4, first step, as built (2026-12-25): Android reads its descriptor by range

- **`AndroidFileDatabaseImpl` has an incoming area**: `<dataDir>/content.incoming`, beside the
  content root, so no logical path reaches it; moved into place by one rename. What a crashed
  upload left is cleared by age at start, by the shared code.
- **`AndroidFileUploadImplementation`** (both upload ops) hands the shared upload a
  `RangedUploadSource` over the descriptor (`pread`, asked again after a short read) when the
  descriptor is a plain file and the proxy has a content emitter. The file is then written and
  hashed in one pass and never whole in memory, up to `largestUploadBytes()`.
- ⚠ **A descriptor that is no plain file, or states no size, is still read whole** (a
  provider's pipe or socket: no size, no offset). D1's sequential source with a spool is not
  built. ⚠ So are both replace ops (`ReplaceSourceFile`, `ReplaceSourceFileBg`).
- The upload **takes** its descriptor out of the cache and closes it itself: a second one sent
  under the same uri during a long upload neither closes the first nor is closed with it.
- ⚠ The budget for what is read whole for stills is the smaller of 256 MiB and half the
  process's heap on Android (128 MiB on a 256 MiB heap): over the heap, the read would fail
  after the file is in place. ⚠⚠ So a video over that gets no poster at upload there.
- ⚠ A file's date falls back to the descriptor's own (`fstat`) when the app sent none; before,
  the descriptor was closed by then and the fallback never answered.
- ⚠⚠ **User-visible: a file over the stills budget gets no thumbnails at upload on Android**
  (D4; the budget is below). Before, such an upload held the whole file, which a phone's
  heap rarely allowed at that size. Stills from the stored file by path, the file-backed
  `MediaDataSource` and `GetPreview`'s own size check are the second step.
- Tested: the incoming area on the real store class (`AndroidFileDatabaseIncomingTest`, host),
  the ranged source's short reads and ended source (`RangedUploadSourceTest`). ⚠ No automated
  test reaches the descriptor path: `Os.fstat` and `Os.pread` exist on a device alone, and the
  smoke gate uploads nothing.
- **Tried on an emulator (2026-12-25, API 37.2 image, heap limit 192 MiB, so a stills budget
  of 96 MiB), through Drive's own picker (Downloads provider):** a 235 kB JPEG, a 6 MiB and a
  60 MiB movie, and a 300 MiB movie each arrived equal by SHA-256, with the incoming directory
  empty after. The JPEG and both movies under the budget got their stills, the movies their
  motion clip; the 300 MiB one got none, as designed. Control's Java heap peaked near 86 MiB
  on the 60 MiB movie (the whole read for stills) and stayed near 20 MiB on the 300 MiB one,
  which is over that process's whole heap limit. ⚠ Not tried: a phone, the Photo Picker and
  other providers, a pipe, backup's upload op, an upload interrupted midway, anything to a relay
  (the emulator's account has no storage plan).

### 6k. P4, second step, as built (2026-12-25): a video's stills and clip from the stored file

- **`AndroidGetPreviewImplementation` takes the store.** A video's poster is taken from the
  stored file by its path (`MediaMetadataRetriever.setDataSource(path)`), keyed in the preview
  cache by path, size and write time, at upload and on every later read. Anything else over
  the decode budget (the smaller of 256 MiB and half the heap) is not read: it shows what was
  stored for it. `AndroidFileDatabaseImpl.localPath` is the seam, as on iPhone.
- **`MotionThumbnailRenderer.renderStored(path)`**, with `rendersStoredFiles`: Android's
  renderer points its `MediaExtractor` at the path. The upload asks it by path for a streamed
  video where the renderer says it can; a renderer that takes an array only is handed one as
  before.
- **Android's upload sets `stillsFromStoredFile`.** A streamed video whose metadata reads by
  range (`ftyp` + `moov`) is then never read whole, at any size, and the §6j cost is gone for
  videos: a video over the budget gets its stills and its clip. ⚠ A photo, PDF or other file
  over the budget still gets none and no parsed metadata: those decoders take an array.
- ⚠ Still read whole on Android, each under the budget: a video whose metadata does not read
  by range (Matroska, WebM, AVI, a `moov` over 64 MiB), for a parse that finds nothing in the
  first three; a photo's or PDF's metadata, and its every rung through `GetData`; the motion
  clip made on view or by the backfill (`EnsureThumbnailClass`, `BackfillThumbnailClasses`),
  so a video over the budget whose upload made no clip gets none later; a descriptor that is
  no plain file.
- ⚠ A video's preview-cache key holds its path: a move or rename renders the poster again.
- Tested: the clip by path and nothing read whole, and the array-only renderer
  (`StreamedUploadTest`). ⚠ No automated test reaches the Android decoders.
- **Tried on the same emulator through Drive's picker:** a 300 MiB movie arrived equal by
  SHA-256 with all four stills and its motion clip, Control's Java heap between 20 and 26 MiB
  throughout; a 60 MiB movie the same, where §6j's whole read had peaked near 86 MiB; a JPEG
  as before. ⚠ Not tried: a phone, a long or 4K recording (the movies were a 4 s screen
  recording padded to size), a poster read back later through `File.Preview`.

### 6l. P4, third step, as built (2026-12-25): an overwrite on Android reads by range

- `AndroidFileReplaceImplementation` (`ReplaceSourceFile`, `ReplaceSourceFileBg`) hands its
  descriptor to `AndroidFileUploadImplementation.uploadFile(replaceExisting = true)`: one read
  of a descriptor for upload and overwrite, by range where it is a plain file, the
  descriptor taken from the cache and closed by the upload. ⚠ An overwrite with no date from
  the client is still stamped now, never with the descriptor's own (`dateFromDescriptor`).
- In Drive an overwrite is reached from a **folder upload's** conflict dialog alone; a single
  file's dialog offers *Keep both* and no overwrite.
- **Tried on the emulator:** a folder upload over a 300 MiB movie with a different 310 MiB one,
  *Overwrite* chosen: the stored file equal to the new one by SHA-256, its stills and clip made
  again, the incoming directory empty, Control's Java heap under 23 MiB against a limit of 192.
  ⚠ No automated test reaches it, as for §6j.
- ⚠ A streamed overwrite of anything but a movie read by range holds the new file whole
  (under the budget) **after** it has taken the old one's place: a failure there leaves new
  bytes under the old row. The read into memory this replaces failed before anything was
  written, though at far smaller sizes. ⚠ Not tried: a phone, `ReplaceSourceFile` (no
  screen of Drive's calls it on Android), an overwrite with unchanged bytes.

### 6e. P1's desktop half as built (2026-12-24): the Finder bridge hands over a file

A file dragged into Finder is no longer read into Control's memory: the bridge names the staged
file and the proxy reads it by range (§6b's streamed path).

- **The desktop has `UploadSourceFile` and `ReplaceSourceFile`**
  (`JvmSourceFileUploadImplementation`). The source reference is a **name**, resolved through
  `OfferedSourceFiles`, not a path (D5).
  ⚠⚠ **A name resolves only while its holder offers it**, for the length of one upload. The ops
  are reachable by every app Control admits, and the Finder staging directory also holds
  downloads; a staging name that resolved at any time would let an app have Control upload a
  file staged for another purpose. Threat model T-C-16, amended in the same change.
- **The bridge** (`ControlFileBridge`): `createFileFrom` and `modifyContentsFrom` offer the
  staged file and call the op. The "is this the same write asked again?" comparison hashes the
  staged file where it lies, and only when the size already matches. A conflict copy is
  uploaded from the staged file too.
- ⚠ **Wiring that fails silently**: the desktop factory's arguments for the ops default to
  `null`. Without the offered files the ops do not exist; without the upload's own collaborators
  they upload with no sync emit and no quota. `OfferedSourceFilesWiringTest` audits the module.
  A process with no `OfferedSourceFiles` fails a staged write instead of reading the file whole.
- ⚠⚠ **Control's own client needs a `FileUploader`.** The ops' client half pushes the source to
  the proxy before the call and throws with none bound, before the op is sent; the bridge then
  answers `internal`, which the extension retries without end. The desktop module binds one that
  does nothing (the proxy is in-process and opens the file itself), as iOS route 1 does.
- ⚠ **Not flat memory yet.** A file up to 256 MiB is still read whole once from the store for
  stills and metadata (§6c), and a second time for a video's motion class on Windows. And until
  sync has set the content emitter, `sourceOf` reads the staged file as one array (Q6's
  in-memory fallback), up to the 2 GiB refusal.
- ⚠ **A staged file that vanishes between the size check and the upload** is answered
  `internal`, where the bytes path said `invalid_request`. The extension stages again and retries.
- ⚠⚠ **User-visible: a Finder upload above 256 MiB gets no thumbnails at upload** (D4's budget,
  §8 question 1), where it got them before, up to 2 GiB. A movie still says how long and how
  large it is (§6c). The backfill that mints them later is P3.
- ⚠ **The 2 GiB refusal stays**, for a different reason than §6b gave: nothing above the
  budget is read whole any more, but no upload that large has been run through the proxy.
- **Tested**: `JvmSourceFileUploadTest` (the op, on a real file), `FileWriteBridgeRoundTripTest`
  (the bridge, on Drive's test harness: staged create, retry, collision and conflict),
  `UploadByNameIntegrationTest` (Control's own module graph and client: the uploader binding and
  the one shared `OfferedSourceFiles`), the wiring audit.
  ⚠⚠ No test runs the bridge on Control's real implementation chain: both harnesses replace
  `platformImplementationFactory`, so the argument list is guarded by the source-text audit alone.
  ⚠ Not run in a signed build against the real Finder extension.
- **Not built**: Linux's and Windows's integrations still read their uploads whole. The
  background ops, the Drive desktop app and `FolderWatcher` followed in P2 (§6f).

### 6f. P2 as built (2026-12-24): Drive on the desktop and the folder watcher hand over a file

Neither sends a file's bytes any more. That ends the client-side copy, the copy in Control's
request buffer, and the 256 MiB frame cap on a Drive upload.

- **Drive stages** (`DesktopFilesRepositoryPlatformDelegate`, all four uploads): it copies the
  picked file into `AppUploadStaging` (`<data root>/upload-staging/`, core-common) and sends
  the name to `UploadSourceFile` / `ReplaceSourceFile` or their background twins, which the
  desktop now implements too.
- **A staged name is the second kind `OfferedSourceFiles` resolves.** ⚠⚠ It resolves for as long
  as the file is there, not for a window: Drive is another process and cannot offer. What stands
  in for the window is the token (random, generated by the app), a directory that holds nothing
  but uploads, and removal when the upload ends. Threat model T-C-16, amended in the same change.
- **Who removes the copy: both.** The proxy when the op ends, whatever its outcome (the app may
  be gone); the app when its call returns, its handle is awaited or cancelled.
  ⚠⚠ A copy **abandoned** at the budget or by a cancel still finishes (a file copy does not
  answer an interrupt) and its name reaches nobody: `stageWithBudget` removes it when it lands.
  What a crash leaves is removed by a sweep once it is 24 hours old by arrival time. ⚠ The
  sweep runs at a process's first use and then at most hourly as the proxy opens uploads, so
  on an idle machine a leftover outlasts the 24 hours.
- ⚠ **Not the Finder directory.** That one also holds downloads, and its names are chosen by
  the extension; a name any app can send must not reach either.
- **The folder watcher offers, and stages nothing** (`ClientFolderWatcherIo`): it runs in
  Control, which may read the watched file, so the file is offered where it lies (§6e).
- ⚠⚠ **Drive and Control are installed and updated apart**, and the ops had no desktop
  implementation before §6e. No version gates it, because no shape changed: an older Control
  admits the session and answers the op with an `InternalError`. So on that one answer, for a
  file of at most 128 MiB, Drive asks again with the bytes (`wasNotTakenByName`). ⚠ Above that
  an older Control fails the upload, where before it worked up to the 256 MiB frame. ⚠ Any
  other internal failure of a by-name upload is retried the same way; a typed refusal
  (`AlreadyExistsError`, quota) is not. Remove the fallback when no Control without the ops is
  in use.
- ⚠ **A staging directory removed and made again is taken up again** by both processes. The
  path is checked on every use to be a real directory and not a link; it is not pinned to the
  directory first seen, unlike the Finder staging, because two processes share it.
- **A package** (`.key`, `.pages`: a directory) is refused when staged, as a source that
  cannot be read.
- ⚠ **Disk, not memory, is the new cost**: one more copy of the file for the length of the
  upload (a clone where the JDK and the filesystem make it one; not measured). Nothing checks
  free space first; a copy that fails is removed and the upload fails.
- ⚠ **The 2 GiB limit stays**, as in §6e, and is the op's own now (`MAX_SOURCE_BYTES`, of the
  file as opened): every app can name a file. Above 256 MiB an upload gets no thumbnails until
  P3's backfill.
- ⚠ The cloud-placeholder budget now bounds the **copy**.
- ⚠ **Windows**: no POSIX modes.
- ⚠ The watcher reads the live file where it read a snapshot: one appended to during the
  upload is stored at the length it had when opened. It still passes no source date.
- **Tested**: `AppUploadStagingTest` (names, links, a swapped directory, the sweep),
  `DesktopStagedUploadIntegrationTest` (the delegate's four uploads through a whole proxy, an
  empty staging directory after each, a refusal by its type, and the bytes fallback against a
  proxy that cannot find the name), `DesktopCloudFileReadTest` (an abandoned copy is removed),
  `UploadByNameIntegrationTest` (a staged name on Control's own graph; a path, a traversal and a
  spent name refused), `FolderWatcherSwitchReadIntegrationTest` (the watcher's upload).
  ⚠ The "nothing left staged" assertions hold if either remover works; the proxy's is proven
  alone where no app removes (`UploadByNameIntegrationTest`, `JvmSourceFileUploadTest`), the
  app's alone only by the cancelled upload.
  ⚠ Not run: two real processes over the socket, an actual older Control, a signed build (the
  App Group container), a file above a few hundred KB, Windows, Linux.

### 6g. P3, first step, as built (2026-12-24): the decode budget, and a default thumbnail no device made

A file reaches the store at any size now, and the readers behind it still took an array. This
step puts D4's budget in front of each of them on the desktop, and builds the repair D4 owes.
**The 2 GiB limit is not lifted here.**

- **The desktop `GetPreview` asks the file's size before it reads the file**
  (`JvmGetPreviewImplementation`, `MAX_DECODE_BYTES`, the upload's own 256 MiB). Over it, a
  read shows what was stored for the file, as for a file whose bytes are not here. ⚠⚠ **A mint
  fails; it does not decline.** The view mint (`EnsureThumbnailClass`) records a decline for
  good, and this file is not unrenderable, only too large to render this way; a failure is
  recorded by nobody, so each open of such a file asks once more, at the cost of a stat. The
  iPhone's already had the budget (§6c). ⚠ **Android's does not yet** (P4).
- **The thumbnail backfill mints nothing from a file over the budget**, whichever class: every
  render it has reads the file whole (`GetPreview`, and the clip encoder was handed
  `readBytes` of the video).
- **A movie on a platform with no frame decoder is not read whole at upload**
  (`UploadFileImplementation(videoStills = false)`, macOS and Linux): it said everything by
  range (§6c) and every rung would be declined. Before, each such upload up to 256 MiB cost an
  array of its size for nothing.
- ⭐ **The backfill repairs a `LIST` or `LARGE` no device made** (`ThumbnailClasses.DEFAULTS`).
  An upload makes these two unasked, so the pass had never looked for them; one whose upload
  could not (no decoder on that device, a render that failed, a file read by range there) had
  no thumbnail anywhere, for good. The first device that holds the bytes and can render them
  now makes both, with no device having to want anything, before any class one asked for.
  - ⚠⚠ **The relay is asked first** (`mintedElsewhere`). Presence is a local stat, and a device
    that holds a file's bytes and never pulled its thumbnail sees the same absence. Minted on
    that alone, every such thumbnail would be rendered and published a second time. Only a
    definite "not on the relay" lets one be made; an unreachable relay, or a run that has spent
    its questions, waits a tick.
  - A class found on the relay gets its own sidecar, `.elsewhere`
    (`ThumbnailCacheSidecars`), and is **never asked after again**. ⚠⚠ Deliberately not
    revalidated, unlike an eviction: a weekly re-ask of every kept answer spends each run's
    questions on the files at the head of the walk for good, and the files behind them are
    never asked at all (the first draft reused `.evicted` and did exactly that after a week).
    ⚠ So a default the relay later loses is not repaired by this pass.
  - ⚠ **50 questions a run of their own** (`MAX_DEFAULT_QUESTIONS_PER_RUN`), none taken from
    the eviction sentinels' revalidation, on a pass that runs daily. A device holding many
    originals whose thumbnails it never pulled works through them at 25 files a run.
    ⚠ A file the relay has no thumbnail for and whose render keeps *failing* is asked again
    every run; enough of them at the head of the walk hold the rest back.
  - A question that throws is no answer: nothing is minted on it and the pass goes on.
  - ⚠ **Where sync is off or the realm is locked the relay cannot say, so nothing is
    repaired there.** Only a proxy with no content plane at all mints without asking.
  - ⚠ **Two devices that ask at the same moment both hear "not there" and both mint**, as two
    backfilled heroes always could; the loser's chunks stay on the relay. Narrow, and now open
    to every file with a missing default.
  - ⚠ Not traced: a row whose new content id arrived before its bytes, on a device still
    holding the old bytes. The pass would mint the old picture under the new id; the hero
    rungs have had the same exposure since they were backfilled.
  - A render that declines is recorded and never asked again, as for every class. ⚠ So the
    first run on an existing library reads each file whose upload declined its stills (an
    undecodable image) once more, to decline it once more.
  - Where nothing can take a frame out of a video (`videoStills`, macOS and Linux), a video is
    neither asked after nor recorded: another device makes it. ⚠ Silent when unwired: the pass
    then asks the relay about every video before the render declines
    (`ThumbnailBackfillWiringTest`).
  - The marker stays the wanted set's. A run that could not ask the relay still writes it.
    ⚠ With no class wanted the pass used to return at once; it now walks every row daily, on
    Android and the desktop.
- ⚠⚠ **Not as D4 has it: the iPhone runs no backfill, still.** D4 registers the schedule on
  iOS. The pass is unregistered there by a recorded decision
  ([`drive-synced-thumbnails.md`](drive-synced-thumbnails.md) §15.9: route 1 runs one proxy per
  app under one device id, so sibling apps would run the pass at once), pinned by
  `ThumbnailBackfillWiringTest`, and that decision is not this phase's to reverse. An iPhone
  owes itself nothing (its uploads make stills from the stored file at any size, §6c); what is
  lost is the iPhone making a poster for a video another device uploaded. **Open**, and narrower
  since 2026-12-25: a Mac now makes that poster itself (`photos-video-support.md` §20), so a realm
  of Macs and iPhones no longer depends on the iPhone for it.
- ⚠⚠ **A file over the budget still gets no thumbnail from anything.** The budget is the same
  on every device that runs the pass, so the repair above serves files *under* it: a video a
  Mac uploaded and a phone or a Windows PC holds, a render that failed, an upload that died
  between the row and its stills. Over it, Android makes stills from the stored file in P4,
  at upload. ⚠ Such a file is skipped by the size gate each tick and gets **no** decline
  sidecar (D4 had one): a platform that learns to read it by path then picks it up.
- ⚠ **Not built:** the range reader for a still's metadata (a JPEG or HEIC over 256 MiB says
  nothing about itself); a poster by path on Windows (Media Foundation is handed an array) and
  on Android (P4).
- ⚠⚠ **Not built: lifting the 2 GiB limit.** Nothing in the upload holds such a file any more,
  but no file that large has been through the content emit, the relay and a fetch on a second
  device, and no reader on any platform has met one. That run comes before the limit goes.
- **Tested**: `BackfillThumbnailClassesOpTest` (nine cases on the real op: minted when the relay
  has none; not when it has, and not asked again a month on; not when it cannot say; not over
  the budget; not a video without a decoder; a decline asked once; the questions bounded, and
  apart from the eviction sentinels'; a question that throws), `ThumbnailClassBackfillTest`,
  `JvmGetPreviewImplementationThumbnailFallbackTest` (a file over the budget is not read; at
  the budget it is), `ThumbnailLadderParityTest` (over the budget is a failed render through
  the real dispatch, not a decline), `StreamedUploadTest` and `JvmSourceFileUploadTest` (a
  movie is not read whole where no still can come of it, from the op itself; a photo is; only
  a video asks for the decoder; the desktop preview is given the store), the wiring audit.
  ⚠ Not run: a real relay answering the question, a second device, Windows, Linux.

### 6h. P3, second step, as built (2026-12-24): the 2 GiB limit goes, to a little under 8 GiB

- **Files larger than an array were run through, before the limit went.** Two opt-in runs
  (`TENSHU_LARGE_CONTENT_GIB`), both on the real desktop store (`JvmFileDatabase`):
  - `ContentAboveTwoGibRun` (`:sync-service-proxy`), at 4.2 GiB: 4,509,719,981 bytes written by
    range, through the real content emit (2,151 chunks and a manifest, 31 s) into a directory
    standing in for the relay, then resolved by content id through the real fetch into a second
    store (54 s) and compared by hash. Each chunk opens with its own index, so an offset that
    wrapped at 2 GiB or 4 GiB is a different file.
  - `JvmSourceFileUploadTest.aFileLargerThanAnArray_isUploadedWhole`, at 7.8 GiB: through the
    real by-name op, from a sparse file with marks either side of 2 GiB, of 4 GiB and at the
    end; the row says the size.
  ⚠⚠ What they do not show: a relay (nothing is declared to the directory, so the limit below
  rests on reading the relay's code and on no run); a second machine; the upload and the emit in
  one process (the upload run has no emitter, the emit run a synthetic entity and none of the
  file service's rows); anything in the gate, where both return at once.
- **The limit is `LargestUploadBytes`: 4,032 chunks, 8,455,716,864 bytes.** ⚠⚠ Not the
  upload's limit, which holds no file, and not a limit anyone chose: the quota is the only one
  that should exist. A file's chunks and its manifests are declared to the relay in one
  description of at most 4,096 references (`MAX_REFS_PER_EDGE`); content never declared can
  never be freed, so a larger file would use its owner's quota for good after it was deleted.
  64 references are kept for manifests: a file shared into a realm carries one more for every
  key that realm has had (`SyncObserver.placeInRealm`).
  `LargestUploadMatchesTheDeclarationCapTest` holds the numbers together.
  **Lifting it is a client change**, a larger file as several content objects:
  [`file-large-file-segments.md`](file-large-file-segments.md), designed and not built.
- **Enforced in the upload itself** (`UploadFileImplementation.admit` and `uploadFile`), for
  every platform and source. ⚠ The iPhone's by-name upload took a file of any size before this.
  The desktop's three entry points check it too, before they stage or open anything.
- **A describe request is split by references as well as by descriptions**
  (`RestContentBlobStore.describe`). ⚠ It was split at 512 descriptions only, and the relay
  refuses a request over 8,192 references whole: three large files shared at once were enough.
- **Readers that took the file as one array, guarded:**
  - `GetData` (`File.Data`) refuses a file larger than an array with an error that says so,
    before the read. The read itself ends in an `OutOfMemoryError`, which no
    `catch (e: Exception)` sees. ⚠ On every platform: such a file syncs to phones.
  - **Finder opening a file that is not synced yet** copied it out as one array
    (`stageContents`). It is copied from the store by range now (`stageLocal`). ⚠ This is the
    state of every file just uploaded here, the largest ones longest.
    ⚠⚠ Many reads of a path are not one read of a file: an overwrite landing between two would
    hand Finder one file's head and another's tail. So the copy is hashed on the way and must
    be the row's content hash, or it is `unavailable`. A row with no hash, no row, or a folder
    takes the one whole read it always took.
  - The by-name op's in-memory fallback (a store with no incoming area) keeps one array's
    limit of its own: narrowed unchecked, 3 GiB is a negative length and 5 GiB uploads as 1 GiB.
  - The media index skips an original over 256 MiB. One throw there ended the whole pass, at
    the same file every time. ⚠ Such an image is then not indexed at all: over the budget it
    has no preview either (§6g). ⚠ No test.
  - Explorer serving a file that is not synced yet refuses one larger than an array. ⚠ No test.
    (Superseded by §6m: it is copied out by range.)
- **Question 5 is answered, not deferred:** the reader by range follows a 64-bit `mdat`, so a
  movie with samples past 4 GiB still says how long it is (`MovieMetadataPastFourGibTest`).
  The whole-file walker's limit is met only by an array, which cannot be that large.
- ⚠⚠ **Still limited, each for its own reason** (`tech-debt.md`, *"What a file above 2 GiB
  still cannot do"*):
  - ~~**Explorer (Windows) uploads stop at 2 GiB** (`readAll` reads the file whole), so a larger
    file it shows can be opened and not saved back.~~ Lifted by §6m (2026-12-25).
  - **The Linux mount** stops at a third of the heap, 2 GiB at most.
  - **A Finder upload holds the bridge's lock until its last chunk is on the relay**: hours for
    such a file on a home line, in which Finder's other requests wait.
  - **Drive's own preview, Open and Save a copy** read a personal file whole, across a socket
    whose frame is 256 MiB: broken above that today, at any upload limit.
  - **The web** saves through `getData` where no stream opens, and where the browser has no
    file picker always.
  - **Phones**: `File.Data` of such a file is refused; a streamed read works. Android's
    `GetPreview` has no size check of its own yet (P4), so a preview of one fails as an error.
  - **Staging in Drive on the desktop copies the file**: 8 GiB handed over needs 8 GiB free
    beside the store's own copy.
  - **The free plan's 5 GiB** is below the limit: the upload's own quota check refuses first.
- **Tested** in the gate: `StreamedUploadTest` (over the limit refused unread by the upload
  itself and by `admit`; at the limit taken), `JvmSourceFileUploadTest` (refused unread by the
  op; a one-array store refuses 3 GiB and 5 GiB), `GetDataRefusesAFileLargerThanAnArrayTest`,
  `FileProviderStagingTest` (a local file is staged by range; one replaced under the copy is
  refused), `RestContentRefusalTest` (a describe is split by references),
  `LargestUploadMatchesTheDeclarationCapTest`, `MovieMetadataPastFourGibTest`.
  ⚠ No test: that `stageContents` takes the by-range path in the running bridge; the relay
  accepting 4,096 references and refusing 4,097.
  ⚠ Not run: Finder with such a file, a signed build, Windows, Linux, a real relay, a phone
  receiving one.

### 6m. Explorer (Windows) as built (2026-12-25): a staged copy, uploaded by name

The Explorer folder (`ExplorerSyncRoot`, `desktop-windows-port.md` §7.10) read an upload
whole (`readAll` into a `ByteArrayOutputStream`, then `wholeFileHashOf` and the bytes overloads
of `uploadFile` / `replaceFile`), so a file above 2 GiB it showed could be opened and edited and
the edit was never uploaded (`TOO_LARGE`). That was ours, not the Cloud Files API's: its
hydration and its files are 64-bit throughout.

- **The upload is a staged copy, handed over by name** (`ExplorerUploadStaging`): copied off the
  unshared handle into a private directory (`<data root>/explorer-upload-staging/`), the
  whole-file hash folded on the way, then offered to `UploadSourceFile` / `ReplaceSourceFile`
  for that one upload (`OfferedSourceFiles.offering`, §6e) and read by range. A conflict copy
  goes up the same way. No shared code changed.
- **The limit is the desktop's `LargestUpload`** (`LargestSegmentedContentBytes`, as the Finder
  bridge's), checked before anything is copied; the op checks it again against its context.
- ⚠⚠ **Decision: the user's file is not held while it goes up.** The old path held it unshared
  (share mode 0) from the read until it was marked, which included the upload: up to 2 GiB that
  was already long, and at the segmented limit it would be hours in which the user cannot open
  their own file. Now it is held twice, briefly:
  1. to copy and hash it, re-read the realm's row and decide (`ExplorerWrites.decide`); a file
     the realm already holds is marked there, as before;
  2. after the upload, to finish (mark it, or for a conflict hand the path back) **only if it
     still hashes to what went up**, through the handle that then acts.

  The copy is the snapshot, so what reaches the realm is exactly what was hashed whatever the
  user does meanwhile. Why not offer the held handle instead of copying: the handle lives in a
  confined arena (`WindowsCloudFiles.withUnshared`) and cannot be read from the op's thread, and
  holding it would keep the file locked for the whole upload anyway.
- ⚠ **An edit saved while the upload runs** fails the second check: nothing is marked, and the
  next pass takes the newer edit. If the realm's row holds the bytes that went up, they become
  its base first (`rebaseOnUpload`: the placeholder's identity on a shared handle, which keeps
  it marked as holding a change, or the journal entry for an ordinary file), so it goes up as an
  edit and not as a conflict with itself. For a conflict copy there is no rebase: the newer edit
  becomes a second conflict copy, and nothing is lost.
- ⚠ **A file deleted or renamed while its upload runs** used to be impossible (it was held). The
  upload still lands; the finish fails, and the next pass shows the realm's copy again.
- **Cost: disk, not memory.** One copy of the file for the length of the upload, refused up
  front when the volume has less than its size plus 512 MiB free (retried later). The directory
  is emptied at each start before the root connects, so what a crash leaves goes then.
  The copy is one more place plaintext rests: threat model T-C-16, Windows paragraph, amended in
  the same change (no asset, relay or protocol change).
- **A not-yet-synced file above one array is served by range**: copied out of the store into the
  same directory with `ExplorerUploadStaging.rangeReader` (one positional read per 2 MiB),
  hashed on the way, and served only if the copy is the row's content hash, the version the
  placeholder names (§6h's reasoning for Finder's `stageLocal`: many reads of a path are not one
  read of a file). Then the range Windows asked for is delivered from the copy, at 64-bit
  offsets. At or below an array, the one whole read stays as it was.
  ⚠ Nothing reaches Windows until the copy is checked, so the first byte waits on a full local
  copy; not run against Windows' fetch timeout.
- ⚠ **Still as before:** the folder's pass waits for a write to return, so Explorer's other
  changes wait behind a long upload (as Finder's requests wait behind its lock, §6h).
- **Tested**: `ExplorerUploadStagingTest` (short reads folded at the right boundary; a failed
  copy leaves nothing; the sweep; the limit is `LargestSegmentedContentBytes`, past an array;
  2 GiB + 3 MiB copied and hashed by position with marks either side of 2 GiB, equal to the
  realm's fold; a short store read fails the copy; a range across 4 GiB delivered at its own
  offsets — the sizes generated, never allocated), `ExplorerStagedUploadIntegrationTest`
  (Control's own graph: a staged copy uploaded and replaced by name, the row's hash the one
  folded while copying, the name spent after its upload), `ExplorerUploadIsStreamedTest` (a
  source audit: `ExplorerSyncRoot` stages and uploads by name, and has no `readAll`,
  `ByteArrayOutputStream`, `wholeFileHashOf` or bytes upload).
  ⚠⚠ No test drives `ExplorerSyncRoot.write` itself (it needs the Cloud Files API); the two
  holds, the rebase and the not-yet-synced serving are guarded by the audit and review alone.
  ⚠ Not run: Windows with a file above 2 GiB, a real relay.

## 7. The safety net

A refactor of `uploadFile` is guarded by, in `file-service-proxy` unless noted:
`UploadOverwriteReclamationTest` (held-bytes no-op, unsent marker, the multi-window compare),
`ReplaceQuotaGateTest` (gate before write; unchanged replace on a full realm),
`UploadFileOperationTest`, `ReplaceFileOperationTest`, `UploadStampsMediaMetadataTest`,
`UploadMintsMotionThumbnailTest`, `FileCreatedAtTest`, `FileModificationEmitTest`,
`UploadMintsTheFullStillLadderTest` and `ThumbnailLadderParityTest` (jvmTest),
`PlatformContentHashTest` (drive-shared-logic: the streaming fold equals `wholeFileHashOf`), and
the bridge round trips in drive-shared-ui.

⚠ **Gap:** nothing exercises a large or streamed source on the Android or iOS source-file ops.
P4 and P5 need that test written first. P1 needs two new ones: two overlapping replacements of one
destination each leave a file matching its own hash (D2), and an interrupted-then-retried overwrite
with an unsent marker still emits (D3). P3 needs one for the backfill minting a skipped `LIST`.

## 8. Questions, and what was decided

All decided with the maintainer on 2026-12-23; the decision follows each question.

1. **The decode budget (D4).** Is "no stills at upload above 256 MiB encoded, backfill later"
   acceptable, and is that the right number? It is the only user-visible change, and it needs the
   backfill extension in P3 to hold. **Decided: yes, at 256 MiB.**
2. **Staging for the Drive desktop app (D5).** It widens what T-C-16's directory is used for.
   Alternative: keep the Drive app on `UploadFile(data)` and accept the 256 MiB cap there.
   **Decided: stage**, with the T-C-16 line in the same change (P2).
3. **iOS PhotoKit: answered (D6a).** An original can be had as a file without being held in
   memory, two ways; the proposal takes the chunked request written to a temp file, for its
   cancel. ⚠ Read from the SDK header, not run on a device: the first P5 step is a spike that
   exports a multi-GB iCloud-only video on a phone and watches memory.
4. **Android store write.** `AndroidFileDatabaseImpl.writeByteArray` silently writes nothing for a
   value that is not a `TByteArrayDto`. What `toTByteArray` yields on the Android proxy
   was not traced; P4 uses ranged writes and sidesteps it, but the silent no-op deserves its own
   look. **Decided: its own small investigation, not part of these phases.**
5. **MP4 above 4 GiB.** The box walker gives up on a 64-bit `largesize` with a non-zero high half
   (`MediaMetadata.kt`), so a `moov` after such an `mdat` is not found. Out of scope here;
   it becomes reachable once files that large can be uploaded. **Decided: out of scope;** it is
   recorded in `tech-debt.md` by the phase that first lets such a file in (P3).
   ⚠ Overtaken: the reader by range, which is the only one such a file meets, follows the
   64-bit size (§6h).
6. **The no-emitter fallback** (`emitPropertyBlock(value = bytes)` in `uploadFile`) takes the whole
   value. Proposed: keep it for the in-memory source only and fail a streamed source there.
   **Decided: as proposed.**

7. **Order of the phases (new, 2026-12-23).** The table runs desktop first (P1–P3), Android
   (P4), iPhone last (P5). The one consumer with a user-visible limit today is the iPhone backup
   (§1a). P0 and P1's `uploadFile` half (D2 + D3) are needed by every platform; after them, P5
   could go before P2–P4. **Decided: iPhone next after P0 and P1's shared half.** The table in §6
   keeps its numbering; the order built is P0, P1 (D2 + D3), P5, then P1's desktop half and P2–P4.
8. **Disk on the phone (new).** Is "two copies of a video on disk while it uploads" (stored +
   staged ciphertext) acceptable on iPhone, or must the emit be bounded for large files as part
   of P5 (D6a)? **Decided: two copies are accepted;** the export refuses up front when free space
   is short, and how far staging runs ahead of sending is measured on a phone before any bound is
   built.

## 9. Docs this would amend when built

`drive-upload-source-read.md` (desktop decision, Q3), `file-content-addressing.md` (the "hash
computed once over the in-memory upload bytes" note), `media-processing-pipeline-sweep.md` (F2 and
its P2), `desktop-macos-integration.md` §5b (the upload limit), `takeout-import-and-recall.md`
(the per-member `ByteArray`), `retention-quota-model.md` (the `FileDatabase` SPI list, if it gains
an API), threat model T-C-16, and for P5 `drive-synced-folders.md` open-Q4 (the 256 MiB limit),
threat model T-B-01 (default-on) and `tech-debt.md` (the undocumented size property).
