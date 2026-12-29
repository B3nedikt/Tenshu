# Web downloads: a folder or a selection as one archive

**Status:** built for Drive web and Photos web, 2026-12-28. Unit-tested and the archive checked
against real unzippers (§6). ⚠ Not run in a browser, hosted or standalone (§6).

## 1. What was wrong

- ⚠⚠ **Drive web's Download did nothing useful in the hosted flow.** `streamToDisk` treated a
  save picker that throws as a failure. Inside the apex every app is a cross-origin iframe, where
  the spec forbids file pickers (`SecurityError`), so in any Chromium browser the row menu's, the
  details pane's and the selection bar's Download ended in "Could not open the save dialog".
  Photos web already fell back; Drive did not.
- A multi-selection in Drive web saved file by file, one dialog each, and only when no folder was
  selected. A folder had no Download at all.
- Photos web had no download for a selection.

## 2. What it does now

| | One file | Several files | A folder |
|---|---|---|---|
| Drive web | saved as itself | one zip, `Tenshu Drive.zip` | one zip named after it, tree kept |
| Photos web | saved as itself | one zip, `Tenshu Photos.zip` | n/a |

- A refused picker is answered like a missing one: the in-memory download runs.
- Every file in an archive carries its own date: Drive's "Modified", Photos' capture date.
- ⚠⚠ Photos hands out an edited photo's rendition, never its original (`photos-editing.md`
  §12.4). The archive path uses the same `previewPathOf` as the single download.

## 3. Why a zip, assembled in the tab

- **The picker route is closed where it matters.** "Write the tree into a folder the user picks"
  needs `showDirectoryPicker`, which the hosted flow refuses for the same reason as §1.
- **Plain downloads cannot carry a folder or a date.** An anchor download has a name and nothing
  else.
- **The relay cannot build it.** It holds ciphertext only (House Rule 1), so there is no
  server-side zip to ask for.

`web/app-kit/src/archive.ts` is the one implementation, shared by both apps:

- **Store-only.** Photos, videos and PDFs are compressed already.
- **Streamed.** Sizes and CRC follow each file (data descriptor), so nothing is buffered to
  learn them. Where the save picker works, bytes go to disk a window at a time.
- ⚠ **Where it does not** (the hosted flow, Firefox, Safari), the whole archive is held in
  memory before the download starts, and briefly twice while the browser takes its copy.
  Reported as `streamed: false`.
- ⚠⚠ **No zip64.** One archive holds at most about 4 GiB and 65 534 files. Drive checks the
  listed sizes before reading a byte; Photos rows carry no size, so there the writer stops when
  the limit is reached and nothing is published. Either way the user is told to choose fewer.

## 4. Rules

- ⚠⚠ **The save dialog opens first, the listing runs after it.** The picker needs the click's
  transient activation, and walking a folder is the slow read that would let it expire.
- ⚠⚠ **A folder that cannot be listed ends the download.** An unread folder is not an empty one,
  and an archive missing a subtree would look complete. ⚠⚠ The list op (`FileSystem.list` in
  `:tenshu-sdk-js`) answers a failed read with **no rows**, never a rejection, so the check is
  the row's own count: a folder whose `itemCount` is above 0 and that lists nothing is a failure.
  ⚠ Not caught: a failed read of a folder that holds only empty folders.
- An empty folder is answered with "This folder is empty." before any dialog opens.
- **A write the sink refuses ends the download**, whichever byte it was.
- One download at a time in Drive; a second click while one runs does nothing.
- ⚠⚠ Photos resolves each selected photo to the row the grid holds **now** before reading it
  (`useSelection`'s `loaded`): a photo edited while selected must not download as its original.
  ⚠ A selected photo that has scrolled out of the loaded rows keeps the row it was picked with.
- **A file that never opens is left out and counted**; the message gives both numbers.
- ⚠⚠ **A file that breaks part-way ends the whole download.** Its bytes are already in the
  stream, and an archive holding a truncated file that looks whole is worse than none. This
  includes a stream that ends short of its own stated size.
- **Names cannot leave the archive**: no leading slash, no `..`, no characters a file system
  reads as a separator or drive. Two files that end up with one name get `name (1).ext`,
  compared without case.
- A file with no stream (not synced yet) is read whole in Drive, which is the only form it has.

## 5. Limits as built

- The 4 GiB ceiling above. A larger folder has to be downloaded in parts.
- In the hosted flow the archive lives in the tab's memory until it is handed over, so the
  practical ceiling there is what the tab can hold, well below 4 GiB on a phone.
- Empty folders are not in the archive: only files are walked.
- No progress display while the archive is built.
- macOS's command-line `unzip` cannot extract names with non-ASCII characters from any zip that
  marks them UTF-8; Finder's Archive Utility, Python and the other common tools can.
- The zip's legacy time field is local wall time in two-second steps. Tools that read only that
  field, not the UTC one beside it, show a date from the other half of the year an hour off.
  ⚠ macOS's Archive Utility (`ditto`) is one of them; Python and Info-ZIP read the UTC field.
- A tool that reads a zip as a stream, without seeking to its directory (`bsdtar` from a pipe,
  Java's `ZipInputStream`), cannot read these archives: a stored entry whose size follows its
  bytes has no findable end. Every tool that opens the file normally can.
- A shared folder's files (`SharedFolderBrowser`) are not covered.

## 6. Verification

- `archive.test.ts` (13): the archive is read back from its end record like an unzipper does
  (names, bytes, CRC, UTC date); path safety; name collisions; refused and cancelled pickers;
  a file that never opens; a file that breaks part-way; dialog before listing; listing failure
  and the size limit.
- An archive written by the same code was read with Python's `zipfile`, Info-ZIP (`unzip -t`,
  `zipinfo`) and macOS's `ditto`: names and contents right everywhere, dates right in the first
  two and subject to §5's hour in `ditto`.
- `downloadArchive.test.ts` (Drive, 7), `downloadMany.test.ts` (Photos, 3) and
  `selection.test.ts`: folder tree, listing failure both ways, the row refreshed after an edit, unsynced file, short stream, size limit, rendition path, partial count.
- `saveToDisk.test.ts`: a picker that refuses is `unsupported`, so the in-memory path runs.
- Typecheck, lint and the full vitest suites of `app-kit`, `drive` and `photos` pass.

**Not verified.** Nothing here ran in a real browser: not the hosted flow's refused picker, not
a real download landing on disk, not memory behaviour with a large folder.
