# Drive — Save to device: a file or a whole folder back onto the phone

**Status:** built on Android and iOS, 2026-12-28. Android device pass and the iOS runtime are in
§7. Web and the system file-manager route are not part of this (§8).

## 1. The gap

Drive on a phone could not put a file back onto the phone. *Make available offline* keeps the
bytes inside Tenshu, where no other app can reach them. *Save a copy* existed only for a file
shared **with** this account (`drive-content-preview.md` §2.1). There was no way to take one's own
file, several of them, or a folder out, short of opening each in another app.

*Save to device* closes that for the native phone apps: one file, a multi-selection, or a whole
folder with its tree. It is the Drive twin of Photos' *Save to device* (`photos-app.md` §45).

## 2. What it does

| | Android | iOS |
|---|---|---|
| Entry | file-actions sheet (file and folder), multi-select sheet | row menu (file and folder), file detail |
| Lands in | `Download/Tenshu Drive/…`, no dialog | wherever the user picks in the system export picker |
| Folder | recreated under that root | staged as a directory, exported as one |
| File date | the file's own, set on the copy | the file's own, set on the staged file |

iOS has no multi-select in the file list, so it has no bulk entry; a folder is its bulk form.

## 3. Rules

- ⚠⚠ **Bounded memory.** Every file is read through the content stream
  (`openStreamingContent`) in reads of at most `SHARED_FILE_READ_BYTES`. A folder of videos
  costs one read buffer, and on Android no read crosses the Binder cap.
  ⚠ The one exception is a file that opens no stream (a realm with no sync, an upload still
  waiting): it is read whole with `getRemoteFile`, because that is the only way to read it.
  ⚠ On Android a whole read is one inline Binder answer, so a large never-synced file can still
  fail there.
- ⚠⚠ **A short stream is no file.** Unless exactly `totalSize` bytes were written, the copy is
  removed and counted as failed. A truncated file must never pass as the real one.
- **A failure does not stop the rest**, and the result gives both numbers.
- ⚠ **The copy carries the file's own date** (`File.ContentModifiedAt`, else `CreatedAt`), not
  the day it was saved. That is the same complaint Photos §45 answers, for files.
- ⚠ **Every path segment goes through `safeSharedFileName`.** A name in the realm may hold
  characters a device file system refuses or reads as a path.
- **No entry where it cannot work** (the rule of `photos-app.md` §27.1): desktop binds no
  `DeviceExports` (Finder and the File Provider are its answer), Android 9 and earlier cannot add
  to Downloads without a permission Drive does not hold, and an iOS shell that installed no
  presenter has nowhere to hand files to.

## 4. Why Downloads on Android, and a picker on iOS

**Android.** A folder the user picks (a document-tree grant) cannot have a file's modification
time set through it, so every export would be dated today. A file this app adds to the Downloads
collection is its own: after publishing, `File.setLastModified` works and a rescan carries the
time into the collection. ⚠ Observed on API 37 only. On Android 10 itself (API 29) an app has
no direct path access even to its own Downloads files, so the stamp likely does nothing there
and the copy is dated today; the save itself is unaffected. So Android saves without a dialog, where every other download lands.
Each file is published as it completes, so a cancelled export leaves whole files and nothing
partial.

**iOS.** An app may write nowhere outside its container unasked. The export is staged in the
app's tmp directory, each file under its own date, and the whole set goes to
`UIDocumentPickerViewController(forExporting:asCopy:)` once. A staged directory arrives as a
directory, so a folder needs no zip.
⚠ Staging holds decrypted bytes on disk while the picker is open and needs free space for the
whole export. The staging directory is removed whatever the outcome, and one left by a killed
process is swept at the next launch and before each export.
⚠ A picker the user closes is *declined*, not failed: nothing is reported.

## 5. Shape

- `export/DeviceExport.kt` (`drive-shared-logic`): `DeviceExports` / `DeviceExportBatch` /
  `DeviceExportWriter` are the platform seam; `ExportSource` is the narrow read seam
  (`FilesRepository.asExportSource()`); `ExportToDevice` plans and copies.
- `DeviceExportController`: app-scoped, single-flight. ⚠ Not a ViewModel: the sheet that starts
  an export closes at once and a folder takes as long as its download does.
- `FilesRepository.exportStamp(path)`: the raw date and stated size, one row read per file.
- Android: `AndroidDeviceExports` (MediaStore Downloads), the row in `FileActionsBottomSheet` and
  `MultiSelectBottomSheet`, the progress card and result snackbar in `App.kt`.
- iOS: `IosDeviceExports` (staging), `DriveExportSurface`, `DeviceExport.swift` (picker, progress
  bar, result alert), entries in `FilesView.rowMenu` and `FileDetailView`.
- No schema change: nothing stored or synced is touched.

## 6. Limits as built

- ⚠ **Empty folders are not recreated.** Only files are walked (`listFilesRecursively`).
- ⚠ **The app must stay in front.** The loop runs in Drive's process with no foreground service;
  Android may stop a backgrounded Drive mid-export, and iOS suspends it. Files already published
  stay; the rest is simply not there. A long folder export is not resumable.
- Saving twice saves twice: Android's collection renames the second copy (`name (1).ext`).
- A folder shared **with** this account and placed in Files is not walked; only personal files
  are. Its files still have *Save a copy* in the viewer.
- Android names the destination in the result; nothing opens it. iOS's result does not name the
  place, the picker did.
- One `exportStamp` read per file is an extra round trip each. Fine for a user action;
  a listing that projects the date would remove it for big folders.
- The total is the number of files, not bytes, so one large video moves the bar by one step.

## 7. Verification

- `ExportToDeviceTest` (13): whole file in bounded reads under its own date; a folder keeps its
  shape and a sibling with the same prefix stays out; a short stream leaves no file and the rest
  still save; a missing file; a declined picker; a failed hand-over; an empty folder; nowhere to
  save reads nothing; unsafe names are reduced; a file with no stream is read whole and a
  streamed one never is; an unlistable folder is a failure; colliding names get their own
  paths; a whole read is refused for a large file and for a size mismatch.
- Device results are recorded in §7.1.

### 7.1 Device pass

**Android emulator (API 37, `Medium_Phone`), local realm with no sync, 2026-12-28.**

- One file from the actions sheet: `Download/Tenshu Drive/Holiday.txt`, 21 bytes, dated
  22 Dec (the file's date, not the 28th). Snackbar: *Saved to Download/Tenshu Drive: 1*.
- A folder of 30 images: `Download/Tenshu Drive/Geo/…`, 30 files, each dated 15 Dec. The
  progress card showed *Saving 28 of 30 to this device* with Cancel.
- A selection of one folder and one file from the expanded sheet: 31 saved, selection cleared.
- Saving the same file twice gave `Holiday (1).txt`.

Two defects this pass found, both fixed:

- ⚠⚠ **A realm with no sync opens no content stream** (*"Content stream unavailable, file not
  synced yet"*), so the first build could save nothing there. A file with no stream is now read
  whole (`ExportSource.readWhole`), which is the only form such a file has.
- ⚠⚠ **An action from the expanded selection sheet froze the screen**: the emptied selection
  left the sheet expanded over a transparent full-screen box. An emptied selection now puts the
  sheet down (`App.kt`). This was reachable before by any action that clears the selection
  from the expanded sheet; Save to device was the first row there that does.

**Not verified.** The streamed path on a device (a synced realm, large files, the bounded
reads over Binder) is covered only by `ExportToDeviceTest`. Nothing was run on a real phone.
**iOS compiles and nothing more**: staging, the picker, dates after the picker's copy, and a
folder arriving as a folder are all unobserved.

## 8. Not in this

- **Web.** Folders and selections download as one zip there: `drive-web-download.md`.
- **The system file manager.** Appearing in iOS Files (`cross-app-file-access.md` D-E / P5) and
  folder grants in Android's provider would give folder export through the OS's own UI. Both are
  separate decisions with their own costs.
- **Desktop.** Covered by the File Provider on macOS; a save dialog for the others is separate.
