# Drive in the Linux file manager: a FUSE mount served by Control

**Status:** v0.10, 2026-12-21 (v0.10: a first whole-feature review, §15: three write-path defects fixed, the rest
listed open; v0.9: **F6 built** as `drive-shared-placements.md` PL2, as-built in its §12: a member's
placements in the mount, read-only, removed by `rmdir` or the extension's *Remove from Tenshu Drive*, with a shared
emblem for them and the owner's shared folders; T-C-21 (e); v0.8: **F5 done**, §14: F1 to F4 re-run on the packaged suite, as a user installs
it; Control's package now depends on `fuse3` and libfuse; v0.7: **F4 built**, as-built in §13: the Nautilus extension over a same-user socket
that answers words, never bytes; *Keep on this device* and *Free up space*, with pinning built behind them; *Open in
Tenshu Drive*; the threat model's T-C-21 carries §7 (d); v0.6: **F3 built**, as-built in §12: the mount is writable, through authenticated
staging, with the conflict rule, grouped deletes to `/Trash` and crash recovery; pinning is not built; the threat
model's T-C-21 carries §7 (c) and staging under (b); v0.5: **F2 built**, as-built in §11: thumbnails written into the freedesktop cache
while a folder opens, thumbnailers refused; v0.4: **F1 built**, as-built in §10: the read-only mount behind Control's
Settings switch, the authenticated cache, invalidation, crash recovery; the threat model's T-C-21 carries §7 (a) and (b);
v0.3: **F0 done**, findings in §9; v0.2: a review's findings: the authenticated cache, "last served at" for
rename-over saves, grouped deletes, lazy hydration, thumbnails' plaintext and sizes, libfuse 3.17's soname).
Dolphin (§8 Q5) and the xattr route to pinning (§13.5) are not built.

**Scope:** how Tenshu Drive's realm shows up in Nautilus (GNOME Files) and the other Linux file managers, so
that any program can open, save, rename and delete realm files the way Finder and File Explorer already can.
Expands [`desktop-linux-port.md`](desktop-linux-port.md) §3.7, which named a FUSE mount as the likely route and
deferred it.

**Relates to:** [`desktop-windows-port.md`](desktop-windows-port.md) §7 (the Explorer integration, X0 to X4, whose
decisions this inherits); [`desktop-macos-integration.md`](desktop-macos-integration.md) §5 to §6a (the File
Provider); [`desktop-linux-port.md`](desktop-linux-port.md) §3.1 and §12 (the peer gate), §3.3 (the resident
Control), §13 (packaging); [`threat-model.md`](../sync/threat-model.md) A14, A20, T-C-11, T-C-16, T-C-21.

**How to read the evidence.** *Read*: taken from the cited file at `d22bd798e`. *External*: general knowledge of
Linux, libfuse and GNOME, not checked against a source for this doc. *Not verified*: an inference that a spike
must measure; each names the phase that does. *Measured*: seen in F0 on the Ubuntu 24.04 VM (§9).

---

## 0. Decisions

| # | Recommendation | Why, in one line |
|---|---|---|
| F-D1 | **A FUSE mount served by the resident Control**, at `~/Tenshu Drive`. Not a sync folder, not a GVfs backend (§2). | It is the only Linux route that gives what Finder and Explorer give: online-only files that download when opened, with no copy of the realm on disk. |
| F-D2 | **Our own thin FFM binding to the libfuse3 low-level API**, in `:linux-helpers`, as `:windows-helpers` binds CfAPI. jfuse is the fallback if X0 shows the binding costs more than a week (§4.1). | The low-level API is the one with inode numbers and cache invalidation, which pushed changes need; no new dependency to audit. |
| F-D3 | **Off by default**, switched on from Control's Settings: *Show Drive in the file manager*, like Windows' *Show Drive in File Explorer*. | Turning it on lets any same-user process read and write the realm (§7); that is the user's choice to make. |
| F-D4 | **The Explorer write decisions carry over unchanged**: a delete is a move to `/Trash` (D-X3-1), a delete inside `/Trash` is for good (D-X3-3), a conflict keeps both (D-X3-2). | The same user sees the same realm from Windows and Linux; the rules must not differ by OS. |
| F-D5 | **Thumbnails go into the freedesktop thumbnail cache, written by Control** from the stored classes, never by hydrating the file (§5.3). | Without it Nautilus downloads a folder of photos to draw its icons, the same trap Windows X2 closed with a handler. |
| F-D6 | **The local copy lives in Control's own private cache**, not in the mounted folder, **encrypted and authenticated** (§3.5). Nothing of the realm is readable through the folder, or from the cache, when Control is not running. | This is the one place Linux can do better than Windows: no plaintext in a user folder while the integration is idle, and no cache a same-user process can edit into an upload (§7). |
| F-D7 | **A Nautilus extension (emblems, *Keep on this device*, *Open in Tenshu Drive*) is a later phase, F4**, and needs its own peer-gate arm. | The mount works in every file manager without it; the extension runs inside Nautilus, which the §12 gate refuses today. |

---

## 1. The short version

Linux has no counterpart to the File Provider or the Cloud Files API: no system service that asks an app for a
file's bytes when someone opens a placeholder. What it does have is FUSE, which lets an ordinary process be a
file system. With it, Control answers the kernel's `lookup`, `readdir`, `read`, `write`, `rename` and `unlink`
for a folder in the user's home, from the realm listing it already holds and the content stream it already
serves.

The design is closer to Windows than to macOS: Control serves the requests in-process, with no bridge and no
staging hand-off (Windows §7.2 made the same choice for the same reasons). It is also **simpler** than Windows in
one large way: there is no local tree to keep in step with the realm. Windows creates placeholder files in a real
NTFS folder and reconciles them (`ExplorerMirror`, the mass-removal guard, case twins, the journal hashing every
copy before a delete). A FUSE file system has no tree of its own; every listing is answered live from the realm,
so a partial listing shows fewer files and deletes nothing.

What FUSE costs instead: every `stat` and `readdir` of every program that walks the folder reaches Control, so the
answers must come from memory and never wait on the network; any program that reads every file (a backup of
`$HOME`, §5.5) downloads the realm; and a crashed Control leaves either a dead mount or the bare directory
under it (§3.8).

---

## 2. What the others do, and why FUSE

There is no OneDrive client from Microsoft for Linux and none from Google for Drive. What exists falls into four
shapes (*External*):

| Shape | Who | What the user gets | For Tenshu |
|---|---|---|---|
| **Sync folder** plus a file manager extension | Dropbox, Nextcloud, MEGA, Insync, abraunegg/onedrive | A real folder, every file downloaded, emblems and a context menu from a Nautilus or Dolphin plugin talking to the client over a socket | Downloads the whole realm, against the retention and quota model (`retention-quota-model.md` §2), and leaves all of it as plaintext in a user folder permanently. Rejected as the default. |
| **Virtual files** in a sync folder | Nextcloud (experimental on Linux) | Stub files with a suffix that download when opened | The stub is not the file: programs see `photo.jpg.nextcloud`. Widely considered clumsy. Rejected. |
| **FUSE mount** | pCloud Drive, rclone `mount`, Cryptomator | A folder whose listings are metadata and whose contents are fetched on read, with a local cache | Matches Finder and Explorer: online-only by default, download on open, works in every program. **Chosen.** |
| **GVfs backend / KIO worker** | GNOME's own Google Drive (via Online Accounts), KDE's KIO | A `google-drive://` location, GNOME- or KDE-only, no offline | A C backend loaded into GNOME's own `gvfsd`, which would then need the realm's plaintext from Control through a gate that cannot tell `gvfsd` from any other same-user process. GIO programs see it natively; others only through `gvfsd-fuse` under `/run/user/$UID/gvfs`, which is a FUSE mount anyway. Rejected. |

Cryptomator is the closest precedent: an end-to-end encrypted vault, a Java program, mounted on Linux through
FUSE (via its own FFM library, jfuse). It shows the route works from the JVM and that users of an encrypted product
accept a mount.

---

## 3. Shape

### 3.1 Where it runs

In **Control**, for the reason Windows §7.2 gives: it is the resident process, it already holds the file-service
and the realm listing, and a mount served by Drive would vanish whenever Drive's window closed. The mount is
registered under Drive's name (folder icon, sidebar bookmark, §5.2) because that is the app the user thinks of.

### 3.2 Where it mounts

`~/Tenshu Drive`, created by Control if absent. Not under `/media` or `/run/media`, which are for removable
volumes. ⚠ GLib's unix-mount code shows a non-hidden mount inside `$HOME` as a volume: *Measured* (§9.4), the
UDisks2 volume monitor lists it and Nautilus' sidebar shows it with an eject button; a hidden mount path avoids that (§8 Q1). Ejecting must read as the user switching the integration
off for this session, not as a crash to recover from by remounting at once.

Mounted **without `allow_other`**, so only this user's processes see it, and root does not either
(*External*: the FUSE default). Other users on the machine get `EACCES` from the kernel before Control is asked.

### 3.3 Inodes and identity

The low-level API names files by inode number, not path. Control mints an inode per realm row and keeps the map in
memory for the life of the mount: `FileProviderIds` (macOS §5a D1) is the precedent and may be reusable, since its
job is the same, a stable id that survives a rename. Inodes are not persistent across mounts; FUSE does not require
it (*External*).

### 3.4 Reads

- `lookup`, `getattr`, `readdir`: answered from the realm listing held in memory, never by a network call. Sizes
  and dates are the realm's. A folder Control has not listed yet is listed on first `readdir`, and that one call
  may wait; nothing else does.
- `open` for read, or for read-write: no download yet (§3.6 downloads on the first write).
- `read(offset, size)`: served from the local cache if the range is there, else from the **content stream**
  (`openContentStream`, the same seekable stream Explorer's `FETCH_DATA` uses), and written into the cache as it
  passes. So a video player seeking into an online-only file downloads what it plays, not the whole file.
- ⚠⚠ **`getattr` and `readdir` must never hydrate.** File indexers (GNOME's localsearch) and `find` walk folders;
  a walk that downloads is a disaster on a metered connection. Only `read` fetches. ⚠ A program that *reads*
  every file (a backup of `$HOME`, §5.5) still downloads the realm, and nothing in the file system can tell it from
  a user opening each file.
- Offline, a read of a range that is not cached fails with `EIO` after a short timeout. The program shows its own
  error; there is nothing better to return (*External*: rclone and pCloud do the same).

### 3.5 The cache

A directory in Control's private data (`DesktopAppPaths`, mode `0700`), holding each downloaded file by
content identity, whole or in part, with an LRU budget (5 GiB, or a quarter of the free space where that is less,
§8 Q3; Windows has none because the user frees space by hand). *Keep on this device* pins a file or folder out of
eviction (built in F4, §13.2). As built in F1: §10.2.

⚠⚠ **The cache and the staging files are encrypted and authenticated** (AES-GCM per chunk, the chunk's index and
the file's `contentId` or staging id as associated data), with a key wrapped by the A21 wrapping key Control
already keeps in the Secret Service (`desktop-linux-port.md` §9). Mode `0700` alone is not enough: any same-user
process can read and write Control's data directory while Control is stopped. Without authentication it could edit
a cached file, which a later open-for-write copies into staging and uploads, or plant a staging file that §3.8
uploads at the next start (§7 (b)). A chunk that fails authentication is dropped and fetched again; a staging file
that fails is not uploaded, and Control reports it. The cost is a cipher on every read; F1 measures it (§8 Q2).
Downloaded chunks are also checked against the file's content hash before they are served, so a stand-in cannot
reach the cache through the network path either.

*Keep on this device* is the Nautilus extension's menu item (F4, §13). The other routes this section once named, an
item in Drive's own UI and an extended attribute on the mount (`user.tenshu.pinned=1`), are not built (§13.5); the
extension's socket is the one way in, and a script can speak it (§13.1).

### 3.6 Writes

A FUSE file system sees every write as it happens, so the Windows folder-scan machinery (`ExplorerWrites`,
`ExplorerLocalOps`, the 3 s settle and the notices) is replaced by the operations themselves:

| Operation | What Control does |
|---|---|
| `create` + `write` + `release` | Writes go to a staging file in the cache; on `release`, after a short settle, upload as a new file (`uploadFile`). |
| `open` for write on an existing file | Nothing yet. On the **first write**, hydrate it whole into staging (a ranged write to an online-only file needs the rest of its bytes); with `O_TRUNC`, start from empty and download nothing. On `release`, upload only if the bytes changed: `replaceFile` if the realm still holds the version the path was **last served at** (below), else a conflict copy (F-D4, D-X3-2). |
| `rename` | `moveFile`. A rename **over** an existing name is the editor save pattern (write a temp file, rename it over the original): it replaces the target, and the conflict check is against the version the **target path** was last served at, not the version it holds now. |
| `unlink` | Move to `/Trash/<contentId>-<name>` (D-X3-1); inside `/Trash`, `deleteFile` for good (D-X3-3). Grouped, see below. |
| `mkdir` / `rmdir` | `createFolder` / move to `/Trash`, structure kept. |
| `truncate`, `fsync`, `flush`, `fallocate` | Act on the staging file; `fsync` does not upload, `release` does. |
| `setattr` (times, mode) | Times on a file with no pending write change nothing in the realm (`touch`, `cp -p`); mode bits are accepted and not stored. |
| `symlink`, `link` | Refused (`EPERM`); the realm has neither. |
| `copy_file_range` | Not implemented, so the kernel falls back to read and write. |

**"Last served at."** ⚠⚠ An editor reads a file, closes it, and minutes later writes a temp file and renames it
over the original. By then the target holds whatever the realm holds now, so checking against it would always
pass and silently overwrite a change made on another device meanwhile. Windows needed `ExplorerJournal` for the
same reason. So Control records, per path, the realm version it last served there (on `open` or on the first
`read`), keeps that record across restarts in the cache (as built: in staging, §12.2), and checks every replace against it. ⚠ `replaceFile` has
no expected-version precondition (*Read*, `ExplorerSyncRoot.kt` around line 656), so a window remains between the
check and the write, as on Windows.

**Deletes are grouped.** `rm -rf` and Nautilus' permanent delete unlink every file before the `rmdir`. Carried one
by one, a folder would arrive in `/Trash` as loose files that cannot be restored as a folder. So unlinks are held
until their folder has been quiet for 3 s (Windows' window, §7.10); if the folder itself went in that time, the
folder moves to `/Trash` whole, otherwise each file does.

Notes:
- **Editor temp files** (`.goutputstream-*` from GLib, `.~lock.*#` from LibreOffice, `*.swp`, `*~`,
  `*.crdownload`, `.#*`) live in staging only and are never uploaded unless they survive under a real name; the
  list from Windows §7.10 is the start, plus GLib's own (*External*).
- ⚠ **The upload ceiling is the file-service's**: `uploadFile` takes one `ByteArray`, so a file over 2 GiB is
  refused (`too_large`, macOS §5b). Under FUSE the refusal would reach the program as `EFBIG` on `release`, which
  most programs ignore because `close` rarely fails. So the limit is checked earlier: the `write` that crosses
  2 GiB fails with `EFBIG`, and a realm file already over 2 GiB cannot be opened for writing at all.
- The mount is case-sensitive like the realm (ext4 is), so Windows' case-twin rules (`ExplorerMirror.shown`) do not
  apply: both twins show.

### 3.7 Changes from other devices

When the realm listing emits, Control updates its in-memory tree and tells the kernel to drop what it cached:
`fuse_lowlevel_notify_delete` for a name that went, `fuse_lowlevel_notify_inval_entry` for one that appeared or
moved, and `fuse_lowlevel_notify_inval_inode` for a file whose content changed (*External*). A cached file whose `contentId`
changed is dropped from the local cache unless it is open for write, in which case the write path's conflict rule
takes it on `release`.

Nautilus watches folders through inotify, which does not see changes inside FUSE file systems made by the file
system itself (*External*); `notify_delete` may raise an inotify delete event (*Not verified*, X1), which would
cover removals. Otherwise an open Nautilus window may show a stale listing until it is refreshed. GIO falls
back to polling for some file system types, not necessarily for FUSE ones (*Not verified*, X1). This is a known
limit of every FUSE client and is noted, not solved. ⚠ *Measured* (§10.3): `notify_delete` does **not** refresh
an open Nautilus 46 window; F5 does, and a window opened afterwards is right.

### 3.8 Start, stop and crash

- **Start**: when the switch is on and the realm is open. Control reads the mount point's state from
  `/proc/self/mounts` and the directory (`LinuxFuseMount.inspect`, §9.6): a dead mount of ours (a previous Control
  crashed) is unmounted lazily first (`fusermount3 -uz`); a live one of ours, another file system's mount, or a
  non-empty directory is refused, and said so in the status. As built (§10.4): the switch **stays on** through a
  refusal, the status names the reason, and the start is retried every 30 s, because each reason is the user's to
  clear.
- **Eject** (the sidebar button, or `fusermount3 -u`): the user switching it off for this session. Nothing remounts
  until Control's next start, or until the switch is turned off and on.
- **Stop**: on quit, on switch-off, on logout. Open files with unsaved staging are uploaded first, with a bound on
  the wait; anything left stays in staging and is uploaded at the next start (as Windows' journal does).
- **Crash**: a dead mount reports *Transport endpoint is not connected* until the next start (*Measured*, §9.6).
  libfuse's `-o auto_unmount` should make `fusermount3` unmount it when Control dies, but ⚠ **on libfuse 3.14 it
  did not**, in four set-ups (§9.6), so the trade-off v0.2 left to F1 is settled by measurement for now: the dead
  mount stays until Control's next start clears it. That is also the safer side: nothing can be written into the
  bare directory while a dead mount covers it. F1 retries `auto_unmount` on 3.17 before relying on either.
- ⚠ The empty folder under the mount point is an ordinary user directory while nothing is mounted. Files a program
  writes there are hidden by the next mount, and **never uploaded** (§7, (b)). Control notices a non-empty mount
  point at start and says so in its status, rather than mounting silently over the user's files.

---

## 4. Building it

### 4.1 The binding

`:linux-helpers` already holds the Linux FFM code (`LinuxPeerSocket`, `LinuxProc`; *Read*). It gains
`LinuxFuse`: the libfuse3 low-level session (`fuse_session_new`, `fuse_session_mount`, `fuse_session_loop_mt`), the
operations table as FFM upcall stubs, and the two invalidation calls. It follows `:windows-helpers`' toolchain
split: compiled against the FFM JDK, emitting JVM-17 bytecode.

Why not a library:
- **jnr-fuse** binds libfuse2, which Ubuntu desktops no longer install by default since 22.04 (*External*).
- **jfuse** (Cryptomator) binds libfuse3 over FFM and is the strongest candidate. It uses the high-level, path-based
  API as far as this doc knows (*Not verified*), and its license (likely MIT) must be checked before use.
  X0 decides: if the own binding is more than about a week, jfuse instead.

⚠ Upcalls arrive on libfuse's worker threads and must not block on the network beyond a request's own timeout;
the CfAPI lesson (Windows §7.5) applies unchanged.

### 4.2 Packaging

`tenshu-control` declares `Depends: fuse3, libfuse3-3 | libfuse3-4` (written in F5, §14.1: the mount loads libfuse
at run time, so the packaging's `ldd` pass cannot find it). ⚠ libfuse 3.17 changed the soname to `libfuse3.so.4`
(package `libfuse3-4`) and versioned `fuse_session_new`: the `libfuse3-4` alternative lets the package install on a
3.17-only system, where the binding is still **unverified** (§10.6), and the switch is hidden if the library fails to
load. ⚠ F0 measured only
3.14 (`libfuse3.so.3`, §9.1); `LinuxFuse` tries `.so.3` then `.so.4` but calls the unversioned symbol, so 3.17 is
**unverified** and F1's gate on 26.04.
`fusermount3` is the setuid helper that lets a user mount. No change to D4's install layout: nothing new is setuid
of ours.

⚠ F-D1 holds for the `.deb` only. A Snap or Flatpak (linux-port L6) needs `/dev/fuse` and the host's
`fusermount3` through its sandbox, an assessment of its own.

### 4.3 What carries over from Windows

| From | Carries over | Changes |
|---|---|---|
| D-X3-1, D-X3-2, D-X3-3 | As decisions, unchanged | |
| Conflict copy naming, `name (conflict, <computer>).ext` | Yes | |
| Editor temp-file list (§7.10) | Yes | Plus GLib and Linux editors' names |
| `ExplorerJournal` (the version a local copy was made from) | The idea; per open file, in memory, plus staging that survives a restart | No folder to reconcile |
| `ExplorerMirror`, mass-removal guard, case twins, hash-before-delete | **No.** There is no local tree. | |
| Thumbnail handler (X2) | The rule: stored classes only, never `File.Preview` | A cache writer instead of a COM server (§5.3) |
| Unlink grouping (X3b's 3 s quiet window) | Yes, for folder deletes | Per folder, from the operations, not from notices |
| The switch and its status (X4, `ExplorerStatus`) | Yes, shared copy | Linux wording |

---

## 5. Nautilus

### 5.1 What works with no extension

Everything a file system gives: browsing, opening, saving, drag and drop, rename, delete, search by name, in
Nautilus, Dolphin, Thunar, Nemo, the GTK and KDE file pickers, and the terminal.

### 5.2 The sidebar and the icon

- A GTK bookmark (`~/.config/gtk-3.0/bookmarks`, a `file://` URI and the label *Tenshu Drive*) puts it in Nautilus'
  sidebar, which is the Linux answer to Explorer's navigation-pane entry. Written on switch-on, removed on
  switch-off, leaving other bookmarks alone.
- The folder's icon: GIO's `metadata::custom-icon` on the mount point (*Not verified* that it shows on a mount
  point rather than the folder under it; F1).
- Without the bookmark the mount already shows in the sidebar, as a volume named by `fsname`, truncated to
  *Tenshu Dr…* at the default width (*Measured*, §9.4). The bookmark and the volume entry would then both show.
  **Decided in F1: no bookmark.** The volume entry is the sidebar entry, and its eject button is the session's
  off switch (§3.8, §10.4).

### 5.3 Thumbnails

⚠⚠ The same trap as Windows: Nautilus draws an image's icon by reading it, and reading downloads it. Two defences,
both needed:
- **Fill the freedesktop thumbnail cache.** Nautilus checks `~/.cache/thumbnails/<size>/<md5 of URI>.png` first,
  and uses it if its `Thumb::URI` and `Thumb::MTime` match the file (*External*, the freedesktop thumbnail
  specification). Control writes `normal` and `large` from the stored `File.Thumbnail` / `ThumbnailLarge` classes
  (128 and 256 px) when a folder is listed, and `x-large` and `xx-large` (512, 1024) upscaled from `large`, because
  Nautilus asks for those at high zoom and on HiDPI, and a miss runs a thumbnailer. ⚠ **Never `File.Preview`**, as
  on every other platform.
- ⚠⚠ **Measured** (§9.5): opening a folder of 13 photos had `gdk-pixbuf-thumbnailer` read **every byte of every
  one** (53,442,869 bytes, exactly the folder), and write only `x-large`, the size Nautilus' default zoom asks
  for on that display. A second visit with the cache warm read nothing through the thumbnailer. So the cache works
  as a defence, and the `x-large` entries are not optional.
- ⚠ Nautilus itself reads the **first 32 KiB** of each file on **every** visit, cache or not, to sniff its type
  (§9.5). For an online-only folder that is one ranged fetch per file per visit. F1 serves file heads from the
  cache (or sets `keep_cache` so the kernel's page cache answers the second visit), and measures which.
- **A file with no stored thumbnail gets a `fail/` entry**, the specification's way of saying a thumbnail was tried
  and cannot be made, so the thumbnailer is never run on it.
- Reporting the mount as remote would let Nautilus' default *thumbnails for local files only* skip it, but GLib
  decides that from a fixed list of mount types (`fuse.sshfs` and the like), so a mount of our own type is very
  likely local (*External*). The cache and the `fail/` entries carry it alone. X2's gate is that a folder of
  online-only photos stays online-only when opened.
- As built (§11): written while the folder's open is held, so they are there when GLib looks; a thumbnailer is
  refused the file (`EACCES`), so no race can download a photo to draw it.
- ⚠ Those thumbnails are plaintext in a user folder and outlive the mount; Control deletes the ones it wrote when
  the switch goes off (§7 (a)).

### 5.4 Trash

*Move to Trash* in Nautilus, on a file system other than the home one, tries to create `.Trash-<uid>` at the mount's
top (*External*, the freedesktop trash specification). Control refuses that `mkdir`: on the read-only F0 mount
`gio trash` failed with *Unable to find or create trash directory …/.Trash-501* (*Measured*, §9.7). Nautilus
then asks whether to delete the file permanently (*Not verified* that its dialog says so on this error; F3). Saying yes is an `unlink`,
which Control turns into a move to the realm's `/Trash` (D-X3-1). So the wording overstates the loss, as Windows'
own dialog does for an online-only file, and the realm's `/Trash` is the safety net. The F4 extension can do better
only by replacing the menu item, which Nautilus extensions cannot (*Not verified*).

### 5.5 Indexers

GNOME's localsearch indexes the home folder **non-recursively** by default, plus the XDG folders, so it lists the
mount's top level and goes no deeper: *Measured* (§9.7), it recorded `~/Tenshu Drive` itself and opened no file. It reads names and metadata, which §3.4 serves without a
download. A user who adds the mount to its locations would have it extract text from every file, downloading the
realm. Control serves a **synthetic** `.trackerignore` at the mount's top: an entry of the file system only, never
a realm file, never uploaded (*Not verified* that localsearch still honours it). F1 measures what an indexer walk
costs.

**Backups** (Déjà Dup, `rsync ~`, `tar ~`) read every file under `$HOME` and would download the realm through the
mount. Déjà Dup excludes nothing of ours by default (*Not verified*). Mitigations, none complete: a hidden mount
path many tools skip (§8 Q1); `rsync -x` and `tar --one-file-system` stay off other file systems; a note in the
switch's help text. F1 measures what Déjà Dup does.

### 5.6 The extension (F4)

Emblems for online-only, downloaded and syncing; *Keep on this device* and *Free up space*; *Open in Tenshu
Drive*. Written against `nautilus-python`, talking to Control. ⚠⚠ The §12 peer gate admits only processes running
a launcher under `/opt/tenshu`, and Nautilus is not one; `bridge.sock` serves no file methods on Linux (threat
model, Linux peer gate sub-amendment). So F4 needs a **narrow** method set reachable from an unattested peer:
status of a path and pin or unpin of a path, nothing that returns bytes or names outside the mount. That is a
threat-model change of its own, made in F4. Dolphin needs a separate KIO plugin, later still. **As built: §13**; the
narrow set is a socket of its own, not a method set on `bridge.sock`.

---

## 6. Phases

| Phase | Content | Gate |
|---|---|---|
| **F0** ✅ | Spike: mount from the JVM over FFM, one read-only file served from the content stream; answer §8's unknowns that need a machine. | A file in a realm opens in a text editor on the Ubuntu VM, and `cmp` matches the bytes; this doc's *Not verified* marks that F0 answers are replaced. **Met** (§9). |
| **F1** ✅ | Read path: the tree from the realm listing, ranged reads into the authenticated cache (§3.5), invalidation on change, start/stop/crash recovery, the switch, the bookmark. Threat-model amendment (§7 (a), (b)). | A realm browses in Nautilus; open downloads only what is read; a change on another device appears after refresh; `kill -9` of Control and a restart leave a working mount. **Met** (§10), on arm64 and libfuse 3.14; no bookmark (§5.2). |
| **F2** ✅ | Thumbnails into the freedesktop cache (§5.3). | A folder of 200 online-only photos shows thumbnails and the cache holds no photo's bytes afterwards. **Met** (§11), with the stills local; a pull of stills from the relay was not measured (§11.4). |
| **F3** ✅ | Write path (§3.6), Trash (§5.4), pinning by Drive's UI and xattr. Threat-model amendment (§7 (c)). | Create, edit (LibreOffice and gedit saves), rename, delete round-trip to another device; a concurrent edit makes a conflict copy. **Met** (§12) for everything but pinning (not built, §12.5), with the round-trip seen reaching the relay, not pulled on a second device (§12.4). |
| **F4** ✅ | Nautilus extension (§5.6), with its gate arm and threat-model change; F3's pinning, behind *Keep on this device*. | Emblems and the two menu items, with a test that an unattested peer gets no bytes. **Met** (§13), in Nautilus 46 from a dev install; packaged in F5. |
| **F5** ✅ | The packaged run: the suite's `.deb`s built from master (plus §14.1's fix), installed under `/opt/tenshu`, and F1 to F4's gates run against the installed apps, not Gradle's. | Every earlier gate passes on the installed suite, with an attested Drive receiving the open. **Met** (§14); found the missing libfuse dependency. |
| **F6** | A member's placements (`drive-shared-placements.md` PL2, built, its §12): drawn read-only from the shared realm, removed by `rmdir` or *Remove from Tenshu Drive*, moved as the placement; shared emblems. Threat-model amendment (T-C-21 (e)). | That doc's PL2 gate. |

F0 can run now. F1 onwards needs L3 (an installed, resident Control) and L5's autostart, because the mount needs
Control running, as Windows X1 needed W2 and W3.

---

## 7. Security posture (amended through F4)

A draft amendment to **T-C-21**, generalising it from *Windows Explorer integration* to *the desktop file-manager
integrations*, with a Linux paragraph. Actors: AD3 (same-user process). Applies only while the switch is on.
(a) and (b) are in [`threat-model.md`](../sync/threat-model.md) under T-C-21 as of F1 (the *Linux file manager
sub-amendment*), (c) and staging under (b) since F3 (§12), and (d) since F4 (§13).

- **(a) Any same-user process can have Control decrypt any realm file**, by opening it under `~/Tenshu Drive`. As on
  Windows, this path does not pass the A14 gate; the kernel tells Control the opener (`fuse_req_ctx`), which
  Control may log and does not check. ⚠ Its `pid` is the opening **thread**'s id; the process is the `Tgid` in
  `/proc/<pid>/status` (*Measured*, §9.3), so a log keyed on it names threads that `ps` does not list. **Different from Windows:** downloaded copies live in Control's private
  cache, encrypted (§3.5), not in the folder, so with Control stopped (or the switch off) nothing of the realm's
  content is readable through the mount point or from the cache, short of taking the wrapping key from an unlocked
  keyring (T-C-17, Linux). ⚠ **Thumbnails are the exception**: the ones Control writes into
  `~/.cache/thumbnails` (§5.3) are plaintext pictures of realm files in a user folder while the switch is on, and
  are deleted when it goes off. Other OS users are refused by the kernel (no `allow_other`).
- **(b) A stand-in, while Control is not running.** Windows' (b) exists because CfAPI lets any process connect to
  Tenshu's sync root. FUSE has no registration, so three routes exist on Linux:
  - a same-user process mounts its own file system at `~/Tenshu Drive`, or writes files into the empty directory.
    Either looks like Tenshu's folder to the user but **does not reach the realm**: Control's start refuses to mount
    over another mount, reports a non-empty mount point instead of uploading its contents, and never reads the
    directory beneath its own mount. Deception of the user only.
  - it edits Control's cache or staging files, which sit in a same-user directory (mode `0700` does not stop the same
    user). That **would** reach the realm: an edited cached file copied into staging on the next write, or a
    planted staging file uploaded at the next start (§3.8). Defense: the cache and staging are authenticated with a
    key from the keyring (§3.5), so a file that fails is dropped, not uploaded; downloaded chunks are checked against
    the content hash. Bounded by the keyring's own exposure (T-C-17).
  Residual **Medium** until §3.5's authentication is built (F1 must not ship without it), **Low** after it.
- **(c) Writes reach the realm (F3)**, exactly as Windows' (c): any same-user process can add, change, rename or
  trash realm files through the mount, and delete for good inside `/Trash`. The defences carry over: conflict
  copies instead of overwrites of another version, temp files never uploaded, deletes become moves.

- **(d) The extension's socket (F4).** Nautilus is not a launcher under `/opt/tenshu`, so the §5.6 extension cannot
  pass the peer gate. It talks to a socket of its own, `drive-mount.sock` beside Control's others (mode `0600`, and a
  peer whose `SO_PEERCRED` uid is not this user's is closed with nothing written). Any same-user process can speak it.
  It answers **words, never bytes or names**: a residency word per path, the outcome of a keep, free or open, and
  whether Drive is running; it takes only paths under the mount. What a caller can do with it is less than (a) and
  (c) already allow: learn which files are local (it can list and read them anyway), have Control download a kept
  folder whole (reading it does as much), drop cached copies (they are fetched again), or have Drive open a realm
  file's preview, the one new effect, a steer of the user's screen bounded as T-C-22's.

Residual while on: **Medium** for (a) and (c), **Low** for (b) and (d); none while off. No asset (A1 to A4, A9), relay
surface or sync-protocol change; every byte comes through the same file-service path as every other read (House
Rule #1).

---

## 8. Open questions

- **Q1.** Mount point name and place: `~/Tenshu Drive` (visible, like `~/Dropbox`, found from a terminal, but shown
  as an ejectable volume and walked by backups) or a hidden one (`~/.local/share/tenshu/drive`, reached through the
  sidebar bookmark, no eject button, skipped by more backup tools). **Decided in F1: `~/Tenshu Drive`, no
  bookmark** (§5.2). `TENSHU_DRIVE_MOUNT` overrides it, for a second Control on one machine.
- **Q2.** What §3.5's authenticated cache costs in read throughput. It is required for §7 (b) either way; the
  question is only whether it needs optimising. **Measured in F1** (§10.2): 20 MB from the cache in 303 ms, from
  the network in 824 ms; 1249 ms from the cache before the decrypted chunks were kept in memory.
- **Q3.** Cache budget: a fixed default (e.g. 10 GiB), a share of free space, or none (Windows: none, the user
  frees by hand). **Decided in F1:** 5 GiB, or a quarter of the free space where that is less, never under 64 MiB.
- **Q4.** Whether shared realms (folder sharing, `drive-shared-realm-file-model.md`) appear under the mount, as
  placements, or only the default file system's realm, as Windows shows. **Decided 2026-12-07:** as the member's
  placements, read-only, after Drive's own Files view draws them; the design for every surface is
  [`drive-shared-placements.md`](drive-shared-placements.md), and the mount is its phase PL2 (F6 here).
- **Q5.** KDE. The mount works in Dolphin from F1; emblems there are a KIO overlay plugin, a separate phase not
  listed above.

---

## 9. F0 findings

Measured 2026-12-06 on the Lima VM: Ubuntu 24.04 arm64, GNOME on Wayland, Nautilus 46.4, `fuse3` and `libfuse3-3`
3.14.0, JDK 25. Control ran from source against the local stack, with a realm of 15 seeded files (a 20 MB one
among them, and a folder of 13 photos).

What was built: `LinuxFuse.kt` in `:linux-helpers` (the low-level libfuse3 session over FFM: lookup, getattr,
open, read, release, opendir, readdir, releasedir, the three invalidation calls, and mount-point inspection), its
tests (`LinuxFuseTest`, run in the VM: 96 tests in the module, 0 failures), and `LinuxDriveMount` in
`:control-shared`, a spike mount of the default realm that Control starts only when `TENSHU_DRIVE_MOUNT` names a
mount point. It is read-only and serves no thumbnails; F1 replaces it.

### 9.1 The binding

- The own binding is about 600 lines of Kotlin, well inside §4.1's "more than about a week, jfuse instead"
  threshold, so jfuse is not needed.
- Struct layouts, read with a C probe against the 3.14 headers on aarch64: `struct stat` is 128 bytes (dev 0, ino 8,
  mode 16, nlink 20 as u32, uid 24, gid 28, size 48, blksize 56 as i32, blocks 64, atim 72, mtim 88, ctim 104);
  `fuse_entry_param` puts the attributes at 16 and the two timeouts after them; `fuse_file_info` is 40 bytes with
  `flags` at 0 and `fh` at 16; `fuse_ctx` has uid 0, gid 4, pid 8; the operations table is 352 bytes.
- ⚠ The **x86-64** `stat` layout in `LinuxFuse.kt` (144 bytes, nlink 16 as u64, mode 24) is from the kernel ABI,
  **not measured**. F1's gate includes a run on an x86-64 machine before shipping there.
- Reads are answered asynchronously: the upcall keeps the request and returns, and `fuse_reply_buf` is called
  from Control's IO scope. The single-threaded `fuse_session_loop` was enough for the spike; §4.1's
  `fuse_session_loop_mt` is for F1, when slow ranged fetches must not hold up lookups.

### 9.2 Content

- Every seeded file read back through the mount matched its source hash, and so did a 64-byte read from the middle
  of the 20 MB file. Writes fail with *Read-only file system*.
- With sync off (the relay refusing), every read was served from the local copy. With sync on, all 15 were served
  through `SyncService.openContentStream` / `readContentRange` (58 content `GET`s at the relay). The gate's
  `cmp` is met on both paths.

### 9.3 The caller

`fuse_ctx.pid` is the opening **thread** (55696 for a `cat` whose process was 55690); `/proc/<pid>/status`'s
`Tgid` gives the process. `FuseCaller.processId()` does that lookup. §7 (a) carries the consequence.

### 9.4 What GIO and Nautilus see

- `gio info -f`: `filesystem::type` *fuse*, `filesystem::remote` FALSE. So §5.3's expectation holds: Nautilus
  treats the mount as local and thumbnails it.
- The UDisks2 volume monitor lists the mount, and Nautilus' sidebar shows it under its `fsname` with an eject
  button (§3.2, §5.2).
- `statfs` is not implemented, so free space reads as 0; F1 answers it from the cache budget (§8 Q3).
- The root showed a 1970 modification time, because the spike's root has none. F1 gives the root the newest child's
  time, or the mount's start time.

### 9.5 Thumbnails

Opening the 13-photo folder for the first time: `gdk-pixbuf-thumbnailer` opened all 13 and read 53,442,869 bytes
in 415 reads, the folder's exact size, and wrote 13 entries into `~/.cache/thumbnails/x-large` and nothing into
`normal` or `large`. Nautilus itself read the first 32 KiB of 10 of them. On a second visit the thumbnailer read
nothing; Nautilus read the same 32 KiB of the same 10 again. §5.3 carries both.

### 9.6 Start, stop and crash

- `kill -9` of Control leaves a dead mount: every access fails with *Transport endpoint is not connected*. A
  restarted Control found it in `/proc/self/mounts` with our subtype, saw the directory fail to open, unmounted it
  lazily and mounted again.
- ⚠ `stat` of a dead mount's root still **succeeds** for a while, answered from the kernel's attribute cache, so
  liveness is tested by opening the directory, not by `stat`.
- A file planted in the bare directory made Control refuse to mount (*not empty*), as §3.8 says it must.
- ⚠ `auto_unmount` did not unmount after `kill -9` with Control under a systemd user unit, under the same with
  `KillMode=process`, as a plain child JVM, or with no `subtype`. The cause was not isolated (the setuid
  `fusermount3` helper that should notice the closed `/dev/fuse` descriptor may not be getting it from a JVM).
  `FuseMountOptions.autoUnmount` stays, off by default.
- An external `fusermount3 -u` ends the session cleanly. ⚠ Right after mounting it can fail with *EBUSY* for a
  moment, while the file manager's volume monitor is still looking at the new mount; the tests retry for up to 5 s,
  and F1's stop must too.

### 9.7 Trash and the indexer

- `gio trash` on the read-only mount: *Unable to find or create trash directory …/.Trash-501*. The dialog
  Nautilus shows for it is F3's to see, on the writable mount.
- localsearch, with its default configuration, recorded the mount point as an entry of `$HOME` and opened no file.

### 9.8 Not answered by F0

- Whether `notify_delete` refreshes an open Nautilus window (§3.7): **no** (§10.3).
- x86-64 layouts (§9.1) and libfuse 3.17's `.so.4` (§4.2): still open after F1 (§10.6).
- Déjà Dup's behaviour on the mount (§5.5), and the icon on a mount point (§5.2): still open; the icon is moot
  without a bookmark.

---

## 10. F1 as built

Measured 2026-12-06 on the same VM as §9, Control from source against the local stack, the same 15-file realm.

### 10.1 What was built

- `LinuxDriveMount` (`:control-shared`, desktop): the default realm as a **read-only** mount. The tree, sizes and
  dates come from the realm listing in memory; the root's time is the mount's start. `statfs` reports the realm's
  total size and no free space, read-only (`LinuxFuse` gained `statfs`, its measured layout in the code).
- `LinuxDriveCache`: the authenticated cache (§10.2).
- `LinuxDriveIntegration`: the switch, the status, the retries and eject (§10.4). Control's Settings shows *Show
  Drive in the file manager* on Linux when libfuse3 loads; it is off by default (F-D3), and its line says what the
  mount is doing or why it is not mounted.
- `LinuxFuse.mount` gained `onEnded(closedByUs)`, so Control can tell an eject from its own stop.
- The threat-model amendment (§7 (a), (b)).

### 10.2 The cache

- Chunks of 1 MiB, each AES-256-GCM with a fresh 12-byte nonce; associated data is the content identity, the file
  size and the chunk index, so a chunk copied to another place or file does not open there (`LinuxDriveCacheTest`).
  A chunk that fails to open, or opens to the wrong length, is deleted and fetched again.
- The key is 32 random bytes in the device's secret store (`LINUX_DRIVE_CACHE_KEY`, A21), not wrapped by a second
  key: the secret store is the wrapping. A key made at start means any chunks on disk were made under a lost one,
  so the cache is deleted first.
- File and folder names are an HMAC of the identity, so the directory does not list what the user has.
- **Identity** is the row's content hash, else its content id, else its path and content version, so a change of
  bytes is a change of identity; a **blank** hash or id counts as none (rows from before content addressing carry
  an empty id, and "" would be one identity for all of them). ⚠ The content stream is opened by **path**, and the
  listing can lag the replica, so the open is bracketed by two fresh reads of the row: the same identity on both
  sides (content ids are minted anew on every overwrite) ties the stream to that content, and its size must match
  too. A file whose content moved on fails its read and the program opens it again. The bytes themselves are checked by the content stream's
  own per-chunk integrity gate, not again by the cache.
- The last 8 decrypted chunks stay in Control's heap: the kernel reads 128 KiB at a time, and decrypting each 1 MiB
  chunk eight times cost 1249 ms for 20 MB; with them, 303 ms (about 66 MB/s). A cold read of the same file took
  824 ms and 11 content `GET`s.
- A 64-byte read from the middle of the 20 MB file cost 2 `GET`s and left one chunk (1,048,605 bytes on disk). All
  15 files read back with matching hashes; a repeat with the page cache dropped made no `GET`.
- Switching off deletes the cache; quitting keeps it.

### 10.3 Changes

- A folder made in Drive desktop appeared in the mount within a second (`listing changed: 0 gone, 1 new`).
- A file deleted in Drive went from the mount, and its cached chunks were dropped (3 cache folders to 2). An
  identity no row names and no open file holds is dropped.
- ⚠ An open Nautilus window kept showing the deleted file (still after 10 s); F5 refreshed it. So §3.7's limit is
  real for removals too.

### 10.4 Start, stop, crash, eject

- After `kill -9` of Control the mount read *Transport endpoint is not connected*; the restarted Control cleared it
  and mounted again, and the cache survived (the key persisted): the 20 MB file came back with no `GET`.
- Nautilus shows the mount as the volume *Tenshu Dr…* with an eject button, and draws thumbnails (still by reading
  the files, F2). Eject ended the session (`onEnded(false)`); Control logged it and did not remount.
- Off unmounts, deletes the cache, and removes the mount point if it is empty, so no empty *Tenshu Drive* folder
  is left to look like Drive with nothing in it. Clicked in the VM after an eject: the status line read *Ejected*,
  off removed the cache and `~/Tenshu Drive`, and on mounted again within seconds (*Shown at …*).

### 10.5 Not built in F1

- The synthetic `.trackerignore` (§5.5): localsearch's default walk does not go below the mount's top (§9.7), so
  it waits for a measurement that needs it.
- `keep_cache` for Nautilus' 32 KiB sniffs (§5.3): the first chunk of each sniffed file is in the cache after the
  first visit, so later visits make no `GET`. F2 measures whether the kernel's page cache is still worth it.
- `fuse_session_loop_mt` (§9.1): reads are answered off the loop thread, so a slow fetch does not hold up lookups.
- Shared realms (§8 Q4): only the default realm is mounted, as on Windows.
- Ranged reads of a file that is only on this machine (not synced yet): the file service reads it whole, so such a
  file is served only up to 256 MiB, and a larger one fails its reads until it has synced.

### 10.6 Not verified in F1

- **x86-64** (§9.1's `stat` layout, and `statvfs`) and **libfuse 3.17** (`.so.4`): F1 ran only on arm64 with 3.14.
  Both are a gate before the switch ships on those machines.
- Déjà Dup on the mount (§5.5).

---

## 11. F2 as built

Measured 2026-12-06 on the same VM, with 200 generated 3000×2000 JPEGs uploaded through Control (so their still
classes were minted on this device and are local).

### 11.1 What was built

- `LinuxThumbnails` (`:control-shared`, desktop): writes `normal`, `large`, `x-large` and `xx-large` entries from the
  stored `LARGE` class (256 px, `LIST` where there is no `LARGE`), scaled down only where a size is smaller, PNG with
  `Thumb::URI`, `Thumb::MTime` and `Thumb::Size`, mode `0600`, written to a temporary name and renamed. A file with no
  still gets a failed entry in GNOME's `fail/gnome-thumbnail-factory`, marked as Control's, and is asked again after an
  hour (a still can arrive after its file). The URI is spelled as GLib
  spells it (`g_filename_to_uri`, measured: `A-Z a-z 0-9 !$&'()*+,-.:=@_~ /` stay, every other byte is `%XX`).
- `LinuxFuse`: `FuseFileSystem.listingOpened` lets a directory open wait, off the loop thread, for at most
  `LISTING_WAIT_MILLIS` (5 s); the listing is still the one taken when the open arrived.
- `LinuxDriveMount`: opening a folder writes the entries of its photos, videos and PDFs that are not current, 8 stills
  at a time, and holds the open until they are written. A file settled this run is not looked at again until its
  version changes. A file that leaves the realm or changes loses its entries, and so, at the next start, does one that
  left while Control was not running; a file that changes while its still is being fetched does not get them back.
- A thumbnailer is refused the file (`EACCES`). ⚠ It is recognised by its **program name** from
  `/proc/<pid>/cmdline`: `/proc/<pid>/comm` is cut to 15 characters (`gdk-pixbuf-thum`, `totem-video-thu`, measured),
  which the first build matched against and missed.
- Switching off, and Control starting with the switch off, deletes every entry whose URI is under the mount, whoever
  wrote it.

### 11.2 The gate

- First visit of the 200-photo folder in Nautilus: every photo drew its thumbnail at once, Nautilus **opened no file**
  (not even its 32 KiB type sniff, §5.3), there were 0 content `GET`s, and the mount's cache did not grow. Control wrote
  800 entries in 0.4 s.
- A cold listing (no entries at all) answered in 342 ms; after a restart, with every entry current, 82 ms; a repeat,
  3 ms.

### 11.3 The race guard

- `gdk-pixbuf-thumbnailer` run by hand on a mount file: *Permission denied*, and Control logged the refusal.
- With one photo's entries deleted while Control still counted it as done, Nautilus ran the thumbnailer in its sandbox:
  refused, and GNOME wrote a failed entry. Control's next settling of that file wrote the real entries and deleted
  GNOME's failed one (a failed entry Control did not mark is never taken as settled).
- Switching off deleted 813 entries, including 13 the system thumbnailer had written in F0.

### 11.4 Not verified in F2

- **Stills that must be pulled from the relay** (a realm filled from another device): every still was local. Each
  missing still is one small pull, the same path Finder's and Explorer's thumbnails take; past the 5 s hold the folder
  shows generic icons for the rest until it is opened again, and still downloads no original.
- Videos and PDFs: built on the same stored classes, not opened in Nautilus.
- GTK's file chooser and other file managers (Dolphin, Thunar): they read the same cache, not checked.
- ⚠ Any program that lists a folder of photos, `ls` included, has their stills fetched. On a metered connection that is
  small per file but not nothing; nothing distinguishes a file manager from `ls`.

---

## 12. F3 as built

Measured 2026-12-06 on the same VM (Ubuntu 24.04, libfuse 3.14, GLib 2.80, LibreOffice Writer from the Ubuntu archive), against the local stack.

### 12.1 What was built

- `LinuxFuse`: the change upcalls (`create`, `write`, `setattr`, `mkdir`, `unlink`, `rmdir`, `rename`, `flush`, `fsync`;
  `symlink` and `link` answer `EPERM`), each answered through a `FuseReply` from any thread, with libfuse's write buffer
  and `fuse_file_info` copied before the upcall returns. `FuseMountOptions.readOnly` (default on) keeps F1's `ro` mount;
  off, files are `0644` and folders `0755`. `RENAME_EXCHANGE` is refused (`EINVAL`), `RENAME_NOREPLACE` honoured.
- `LinuxDriveStaging` (`:control-shared`, desktop): a written file's new bytes in 1 MiB chunks under the staging key,
  sealed with a record once its last writer closes it (§12.2, §7 (b)).
- `LinuxDriveMount` takes the writes:
  - **Open for write** fetches nothing; the first write that keeps old bytes copies the file into staging whole (from
    the cache, else the content stream). `O_TRUNC`, or a truncate to 0, starts empty.
  - **The upload** goes 1 s after the last writer closes: `uploadFile` where the realm has nothing, `replaceFile` where
    it still holds the version last served at that path, else a conflict copy `name (conflict, <hostname>).ext` beside
    it, while the path keeps the realm's version. A truncate by name (`truncate -s`), with nothing open, is a change of
    its own and goes the same way.
  - **Temp names** (`LinuxDriveWrites.isTemporary`: Windows' list plus `.goutputstream-*`, `.#*`, `*~`, Vim's `.*.sw?`)
    are never uploaded; renamed to a real name they are, and a rename over an existing file is checked against what
    was last served at the **target** (§3.6). A file only this mount has is dropped from staging when deleted.
    ⚠ A file with such a name is **kept on this device**: sealed in staging at its close like any other write, drawn
    again at the next start, and shown as not synced (§13.1's `unsynced`). The list cannot tell an editor's
    `.goutputstream-*` from a user's own `thesis.part`, so neither is thrown away; what a crashed program left
    behind stays until it is deleted in the mount. Switching the mount off keeps staging, and so these.
  - **An upload the realm refuses for good** (`LinuxDriveWrites.isLastingRefusal`: the plan has no room,
    `over_quota`; the folder to write into is not there, `not_found`) is **held**, not tried again every 30 s: its
    bytes stay sealed in staging, the file stays drawn and readable, the log says so once, and the extension shows
    it as not synced. It is tried again (a) at the next start, (b) when it is written or renamed again, (c) for
    room: on each new listing and every 30 s, **only if** the plan's figures now have room for it (where the
    figures are not known, on each new listing), (d) for a missing folder: on each new listing, unless a file
    stands where the folder would be. ⚠ Never unconditionally by the clock: each try reads the whole file into the
    heap. Every other failure (the relay unreachable, a row not caught up) is still tried again after 30 s.
  - **A write is never refused for room at the time it is made.** The figures lag (another device's bytes, the
    queue), and refusing a save that would have fit loses more than holding one that does not. What says "full"
    beforehand is `statfs`; a realm write that answers `over_quota` inside a call is `ENOSPC`, not `EIO`
    (`LinuxDriveWrites.errnoOf`). ⚠ No call the mount answers synchronously reaches the quota check today (the
    upload is after the close), so that errno is the rule, not something a program was seen to get.
  - **An open for writing that writes nothing** (`touch`, an editor that opens read-write and saves elsewhere) is
    forgotten when its last handle closes, with its staging directory (`dropUnused`).
  - **Renames, folders and deletes** go to the realm when they happen, one realm write at a time in the order they
    came. A delete outside `/Trash` is held until the mount has been quiet for 3 s (at most a minute from the first),
    then moved to `/Trash/<contentId>-<name>`; a folder removed in that time moves whole, an empty one too (the
    listing lags, so "empty" is not proof). A held delete under a folder that is renamed follows the folder.
    Inside `/Trash` a delete is for good. A folder that a rename replaces goes to `/Trash` as well, never
    `deleteFile`; and a folder that leaves its path whole takes the deletes held under it along (§15.1).
  - Each such change is laid over every listing as a patch until a listing shows it (2 min at most), because the
    listing lags the replica. ⚠⚠ A folder move's patch carries the moved rows and is laid down **before** the realm
    move: a listing during the move held the folder at neither path, and one arriving before the inodes were carried
    gave the new path a fresh inode while the kernel held the old one (measured: the renamed folder read as missing,
    then as *Not a directory*).
  - ⚠⚠ No kernel notification is sent while a change the kernel asked for is unanswered, nor under the tree lock or
    the realm-write lock: the kernel holds the folder's lock across `unlink` and `rename`, and a notification about
    that folder waits for the same lock.
  - `statfs` reports the staging volume's free space (F1's 0 free would make file managers refuse every copy), or
    what the plan has room for where that is less and known: the limit less what the relay holds and what is queued
    to reach it, 0 while the relay refuses writes (`StorageCapacityHolder`, the figures the file-service measures an
    upload against). With no plan, or before the figures are known, the disk's: an upload is then local-first.
  - `.Trash` and `.Trash-<uid>` are refused at the top (`EPERM`, §5.4).
- `LinuxDriveIntegration` mounts writable with staging at `drive-mount-staging`, next to the cache. Switching off
  deletes the cache, **not** staging: an edit not uploaded yet waits there, encrypted, for the next start.
- ⚠ **The write limit is a third of Control's heap**, not 2 GiB (§3.6): the upload holds the whole file in the heap,
  so a file past `min(2 GiB, heap / 3)` fails its crossing write with `EFBIG`, and one already larger cannot be opened
  for writing unless emptied. With a 3 GiB heap (the JVM default on the VM), that is 1 GiB. One upload's bytes are
  in the heap at a time (§15.1).

### 12.2 Staging and "last served at"

- Chunks as the cache's, keyed by a random id per staged file; Control remembers each chunk's GCM tag, so a chunk
  swapped for another (an older one of the same file included) or removed fails before upload
  (`LinuxDriveStagingTest`). A record names the path, the version the edit was made from and the size, and lets the
  next start upload it under the conflict rule. A file still open when Control stops is not sealed, and goes.
- The version served at each path (20,000 paths, most recent kept) is one sealed file in staging, saved 5 s after a
  change and at stop. A read open records it; an upload through the mount records its own result. A write open does
  **not**, so `O_TRUNC` over a file another device changed meanwhile still meets the check. A **read** through a
  handle open for writing does, with the version that handle was opened on: the program has those bytes, as one that
  opened to read has. A handle opened with `O_TRUNC` reads only its own staged bytes, so it never records.
- Where nothing was ever served at a path (a `cp` over a file never opened, an rsync), the check is against the
  version the path held when the edit began: a blind overwrite is what the user asked for.
- ⚠⚠ **What the check does not cover.** "Last served" is per path, not per program: an editor reads v1, another device
  makes v2, anything else (a preview, an indexer) reads the file, and the editor's save replaces v2. Two moves skip it
  outright and send the realm's version to `/Trash` instead: renaming a file that is already in the realm over another (an
  editor whose temp name is not on the temp list, uploaded before its rename), and a delete then create of the same
  name. Windows has the same limits (its journal is per path too); the Trash is the net.
- After a conflict copy, an edit that began during that upload has no version of its own and becomes a conflict copy
  too. A write open of a file sealed at its last close unseals it, so a crash mid-write drops that edit rather than
  leaving a record whose chunks changed.

### 12.3 The gate

- **gedit's save**, by the GLib call it makes (`gio save`: a `.goutputstream-*` temp, written, synced, renamed over):
  only the target was uploaded, the temp never; `cat` showed the new text.
- **LibreOffice** (`soffice --headless --convert-to odt`, twice over the same name): it writes `lu*.tmp`, holds a
  `.~lock.lo.odt#`, and renames the temp over the document. Only `lo.odt` was uploaded, both times, and read back with
  the second text; the temp and the lock were dropped from staging, never uploaded.
- **Create, append, `cp`, `mv`, nested `mkdir`**: each reached the realm, and read back from the realm after a restart.
- **Conflict**: a file read at v1, then replaced in the realm by bytes this mount never served, then saved over by the
  editor: the edit became `note (conflict, lima-tenshu-linux).txt`, and `note.txt` kept the realm's.
- **Deletes**: `rm` moved the file to `/Trash/<contentId>-renamed.txt`; `rm -r sub` (four unlinks and rmdirs) moved
  `sub` to `/Trash` **whole**, as one folder.
- **Crash**: `kill -9` of Control 0.4 s after a save, with another file held open mid-write. At the next start the
  saved file uploaded (*"was written before Control stopped; uploading it"*); the open one was dropped as never
  completed.
- **Refusals**: `ln -s` *Operation not permitted*; `mkdir ~/Tenshu Drive/.Trash-501` *Operation not permitted*; a
  `pwrite` at 5 GiB *File too large*.
- **Sizes**: `cp -r` of 50 photos (65 MB) returned in 1.2 s, uploads following; a 60 MB `cp` in 0.7 s, `cmp` equal; an
  append to a photo with no local copy hydrated it and uploaded 4 bytes more.
- The relay saw the edits leave the device: 24 content `PUT`s, 73 pushes and 9 tombstone pushes over the run.

### 12.4 Not verified in F3

- **Another device pulling the edits**: the relay received them (§12.3), but no second device was paired to read them back.
- **Nautilus' own UI**: its *Move to Trash* dialog after the refused `.Trash-<uid>` (§5.4), drag and drop, and its
  *New Folder* naming; and gedit and LibreOffice as GUI programs rather than the calls they make.
- A concurrent edit made **on another device** while the file was open here (the conflict was made through the mount,
  §12.3); the rule only compares versions, so the source should not matter.
- `fallocate` and `copy_file_range`, which this mount leaves to the kernel's fallbacks.

### 12.5 Not built

- **Pinning** (keep on this device, by Drive's UI and `user.tenshu.pinned=1`): left for a later phase. The cache's LRU
  is the only residency today.

---

## 13. F4 as built

The Nautilus extension (§5.6), and the pinning F3 left (§12.5) behind its *Keep on this device*.

### 13.1 What was built

- **A socket of its own** (`LinuxDriveExtensionSocket`): `drive-mount.sock` in Control's IPC directory, mode `0600`,
  open while the mount is. A peer whose `SO_PEERCRED` uid is not this user's, or whose credentials cannot be read, is
  closed with nothing written. It is not `bridge.sock` and runs no peer gate: Nautilus could not pass one (§5.6). A
  request is NUL-ended fields and one more NUL; six verbs, `hello` (the mount point), `status`, `keep`, `free` (up to
  1000 paths each), `drive` (is Drive connected to Control) and `open` (one path). Every answer is a word per path;
  no bytes, no names, and a path outside the mount is answered `outside` (threat model T-C-21, Linux (d)).
- **Residency words**, from the mount (`LinuxDriveMount.statusOf`): `online` (no byte here), `local` (every byte in
  the cache), `keeping` (kept, not all here yet), `kept`, `syncing` (a write not in the realm yet), `unsynced` (only on
  this device and not on its way: a temporary name, or an upload held because the realm refused it, §12.1), `none`
  (a folder not kept, which shows no emblem).
- **Pinning** (`LinuxDrivePins`): kept paths, a folder covering what is under it, held in staging as a sealed record
  (`pins`, the staging key and its own associated data, so a same-user edit fails and keeps nothing). Pins follow
  renames and are dropped by deletes made through the mount, and are deleted with the cache when the switch goes off.
  The cache never evicts a kept file's chunks (`LinuxDriveCache.keep`), and a downloader in the mount fetches every
  kept file whole: on keep and on every refresh while anything is kept. A file that fails waits 30 s, doubling to
  30 min; a file written here and not uploaded yet fails until its upload gives it new content, which is tried at once.
  A file freed mid-download stops there. *Free up space* drops the cached copies under a path,
  unpins it, and is refused for a path kept by a folder above it (`kept-by-folder`), which would be fetched straight
  back; a file open through the mount keeps its copy.
- **The extension** (`packaging/linux/control/nautilus/tenshu-drive.py`, `nautilus-python` 4): emblems (a cloud for
  online, an outlined check for local, a filled one for kept, the stock `emblem-synchronizing` while keeping or
  syncing, re-asked every 2 s until settled, a struck-through grey cloud for `unsynced`, which offers none of the
  menu items); *Keep on This Device*, *Free Up Space* and *Open in Tenshu Drive* in the
  context menu, each shown only where it would do something. The `.deb` installs it with its emblems in hicolor
  and `Recommends: python3-nautilus` (Ubuntu does not install that by default).
- **Open in Tenshu Drive**: the extension starts Drive from its `.desktop` file when `drive` answers `not-running`
  (from the click, so the desktop lets it come to the front), then asks `open`. Control waits up to 20 s for Drive to
  connect and pushes it an `OpenTargetRequest` for the file's `DataId`, the cross-app open's own message
  (`control-cross-app-open.md`); Drive shows the preview and raises its window.
- ⚠⚠ **A fix outside Linux**: `coreCommonModule`'s interactor provider replaced the push handler a desktop app wired
  with `wireClientPushDispatch` by one that passes stream elements only, so every desktop app dropped every
  cross-app open pushed to it, on macOS and Windows too. It now sets its handler only where none is wired
  (`ClientPushDispatchSurvivesCoreModuleTest`).

### 13.2 The gate

- **Emblems** in Nautilus 46 (Ubuntu 24.04 arm64): online, local and kept files each showed theirs; a fresh file
  written into a kept folder went from syncing to kept in 2 s.
- **The menu**: *Keep on This Device* on an online file downloaded it and its emblem turned kept; on a folder, the
  folder's files downloaded in about 1 s. *Free Up Space* turned them online again. Pins survived a Control restart.
  Refusals over the socket: `kept-by-folder`, `outside`, an unknown verb.
- **Open in Tenshu Drive** on a file whose Drive was running brought Drive to the front on that file's preview.
- **An unattested peer gets no bytes**: `LinuxDriveExtensionSocketTest` connects a real socket whose peer check says
  another user, and reads zero bytes before it is closed; the verb table answers one word per path and never a name.
  On the VM, another OS user was refused at `connect` (`EACCES`, the file's mode), and with the file opened up to
  `0666` by hand was closed with 0 bytes, logged as a peer that is not this user's.

### 13.3 Pinning, in the cache

Kept bytes are **not** counted against the cache budget (§8 Q3): keeping a folder larger than the budget downloads
all of it, as on Windows, where kept is the user's own call. The budget evicts only what is not kept.

### 13.4 Not verified in F4

- ~~The packaged `.deb`~~ and ~~the attested Drive receiving the open~~: both run in F5 (§14).
- **Many files at once**: each emblem is one round trip on Nautilus' thread; a folder of thousands was not timed.
- **Dolphin** (§8 Q5): no emblems or menu; the mount itself works there.
- **Busy peers**: the socket serves eight connections, with no idle timeout; a same-user process holding all eight
  leaves Nautilus without emblems until it lets go. Nothing it gets beyond that.

### 13.5 Not built

- The **xattr** (`user.tenshu.pinned`) and a **Drive UI** item for keeping: the socket is the one route.
- **Pins follow renames made through this mount only**; a file moved on another device loses its pin here. A file
  just written here reads `online` once uploaded, as the bytes written are not in the cache.
- ⚠ **A file kept by itself loses its pin to saves that delete it first**: vim's default renames the original to a
  backup (the pin follows the backup), and a save that unlinks then creates drops it with the delete. GLib's
  temp-then-rename (gedit, Nautilus) keeps it, and a file kept by a folder above it is unaffected.

---

## 14. F5: the packaged run

F1 to F4 were verified with Control and Drive run from Gradle, which hides what packaging changes (a jlinked
runtime, the image's native libraries, `/opt/tenshu` as the peer gate's identity, files the package installs). F5
builds the suite's `.deb`s from master plus §14.1's fix with `scripts/linux-package.sh`, installs them under `/opt/tenshu` as a user
would, and runs every earlier gate against the installed apps. Ubuntu 24.04 arm64, Nautilus 46, libfuse 3.14, the
suite at 1.0.6, on the F-series test realm against the local stack.

### 14.1 Found and fixed

- ⚠ **Control's package did not depend on libfuse or `fusermount3`.** The mount loads `libfuse3.so.3` (or `.so.4`) at
  run time through FFM, so the packaging's `ldd` pass never sees it, and §4.2's `Depends` was never written. The VM
  passed only because Ubuntu's desktop has `fuse3` already (`gvfs-fuse` pulls it). `tenshu-control` now declares
  `fuse3, libfuse3-3 | libfuse3-4`.

### 14.2 The gate, on the installed suite

- **Peer gate**: the installed Drive connected and was attested by its install path (`peer attested: drive`), so the
  open below needed no harness patch. Control's socket came up at mode `0600` beside `bridge.sock`.
- **F1**: the realm mounted (368 rows) under the installed Control and its jlinked runtime; a 60 MB file read whole,
  twice, with one hash. `kill -9` of Control: the dead mount answered nothing, and the next start cleared it and
  mounted again.
- **F2**: five photos' thumbnails deleted (20 entries over the four sizes), and the folder listed after a restart:
  all 20 written again from the stored stills, so the image's own Skia renders them.
- **F3**: `mkdir`, a create, `gio save`, `cp`, `mv`, and an `rm` of a file never uploaded; the saved and moved files
  uploaded, the removed one was dropped and never uploaded.
- **F4**: the package's extension (`/usr/share/nautilus-python/extensions`) and emblems (hicolor) drew the cloud on
  online files; its menu offered *Keep on This Device* and *Open in Tenshu Drive* (not *Free Up Space*, which has
  nothing to free there); keep and free of a folder over the socket worked; *Open in Tenshu Drive* from the menu
  brought the installed Drive to the front on the file's preview. `app.tenshu.drive.desktop`, which the extension
  starts Drive from, resolves to `/opt/tenshu/drive/bin/TenshuDrive`.

### 14.3 Not verified in F5

- **A fresh install**: `python3-nautilus` and `fuse3` were already on the VM, so neither `Recommends` nor the new
  `Depends` was seen pulling a package in. The fields are in the built package (`dpkg-deb -f`).
- **Starting Drive from the menu**: the run used a test data root, which a Drive started from its `.desktop` file
  does not get, so the launch path was checked only as far as the file resolving.
- Still open from §10.6: x86-64 and libfuse 3.17.

---

## 15. Review, 2026-12-21

The first read of the whole feature, F0 to F6, after the phases were each checked on their own. Until then
`LinuxDriveMount` had no test of its own: its rules were only ever watched on the VM, on a realm of 15 to 368 rows.
It has one now (§15.3).

### 15.1 Found and fixed

- ⚠⚠ **A held delete names a path, and the path can be taken before the delete is carried out.**
  `rm -rf build && mv build.new build` within the 3 s hold: the rename carried out the delete held at `/build` and
  left the ones held for `/build/a`, `/build/b` in place. When the hold ran out they were carried out against the
  **new** folder's files of the same names, which went to `/Trash`; until then the same paths were hidden in the
  mount. Now a folder that leaves its path whole takes everything held under it along, and the patches that hid
  those paths go with it (`LinuxDriveHeldDeletes`, `trash`). The timed flush takes its set under the realm-write
  lock, so a rename cannot slip between the taking and the carrying out.
- ⚠⚠ **A rename over a folder deleted the folder for good, recursively.** The `ENOTEMPTY` check reads the tree as
  drawn, where a file whose delete is still held is hidden and a file another device just added is not listed yet,
  so "empty" passed and `deleteFile` took what was in it past the Trash. It needs a rename onto the folder itself
  (`mv -T`, or a program's `rename`); `mv e d` moves into `d`. The replaced folder now goes to `/Trash` like every
  other folder that looks empty (§12.1).
- ⚠⚠ **Every pending upload held its whole file in the heap at once.** The bytes were read before the wait for the
  realm-write lock, so three or four large files closed together, each up to a third of the heap, ran Control out of
  memory; sealed, they were all read again at the next start, which failed the same way. One upload's bytes are
  read at a time now (`uploads`).

- **A start waited for its first listing without end.** Found by the harness (§15.3), not by the review: in about
  1 start in 300 of a fresh test graph the first listing never answers, and `start()` blocked Control's start on
  it. The listing is now asked again after 5 s, then 30 s, then 120 s, and a start that still has none fails and is
  retried by `LinuxDriveIntegration` like any other failed start. 5 of 5 unanswered listings answered when asked a
  second time; 1,500 starts in a row with the bound had none left waiting. ⚠ Why the first one is lost is open
  (§15.2).

Found by the same review, confirmed from the code and with a test that failed first (`LinuxDriveMountTest`):

- **A refused upload was retried every 30 s without end**, over quota included, each try reading the whole file
  into the heap, with only a log line; `statfs` reported the disk, not the plan, and quota was answered as `EIO`.
  An upload refused for good is now held with its bytes and tried again when something changed that could help;
  `statfs` reports the plan's room where it is less; quota is `ENOSPC` (§12.1 has the rules).
- **An open for writing that never wrote** (`touch` on an existing file) left its `Pending` for the life of the
  mount: the next save was checked against the version of that open (a false conflict copy), and a file another
  device then deleted stayed drawn. It is forgotten at its last close now, with its staging directory.
- **A read through a read-write handle was not "served".** A program that opened `O_RDWR`, read, and saved by
  temp-file-and-rename after another device changed the file had no base on record, so the save went over the
  newer version. The read records the version now (§12.2).
- **A user's own file with a temp name** (`thesis.part`, `data.tmp`) was never uploaded and was gone at the next
  start, with no notice. It is still never uploaded under that name, and is now kept on this device across restarts
  and shown as not synced (§12.1).

Found by those tests under load (the full gate, then 8 to 20 busy loops beside the test), neither by the review:

- **A file closed just before a stop was not there at the next start.** A close seals from a coroutine of its own,
  and `stop()` cancelled the scope without waiting for it; where the upload at stop also failed (or was held),
  nothing was sealed and the edit was gone. `stop()` now seals whatever is still to upload. Seen 1 run in 6
  under load, as `anUploadHeldForRoom_isTriedAtTheNextStart`.
- **A write whose upload job was replaced while uploading was never uploaded.** `scheduleCommit` cancelled the job
  under way and started the next at once; the next found the write still `COMMITTING`, returned, and the first then
  put the write back with no job left. It needs a rename or a close to land just as the settle wait ends (an
  editor's save can). The new job now waits for the one it replaces. Seen 1 run in 9 under load, as the read-write
  save test with no upload and no log line.

Checked by `LinuxDriveHeldDeletesTest` (the held-delete rules) and, each through the mount and into a realm, by
`LinuxDriveMountTest` (§15.3): the folder removed and replaced inside the hold, the folder renamed onto an emptied
one, and three uploads set off together. Each of those three tests goes red with its fix taken out (for the first,
the half in `LinuxDriveHeldDeletes` is the one the test needs: with only `trash`'s half taken out it stays green).
⚠ **None of the three was watched on a real mount**: the test VM no longer exists.

### 15.2 Found and open

From reading, none reproduced, except the two the harness met (marked).

- **The not-synced emblem and the held upload were never seen in Nautilus or against a relay.** The harness shows
  the word the socket answers and the plan's figures as a test sets them; the emblem's drawing, the menu without its
  items, and a real `507` from the relay (`relayRejected`) are unwatched.
- **A file held for room is not announced** beyond the log line and the emblem: no notification, nothing in
  Control's status. A user without Nautilus sees a file that looks like any other.
- **Temp-named files are never cleaned up**: a program that crashes leaves its `.~lock.*#` or `*.tmp` in staging
  (encrypted, on this device only) until someone deletes it in the mount.
- **Every create, delete and rename rebuilds the whole tree** on the one FUSE loop thread; `rm -r` of thousands of
  files in a large realm is unmeasured.
- **A listing that is empty but not failed** drops the whole cache, kept files included (they download again; no
  realm data or pin is lost).
- **A row with neither content hash nor content id** reads as "not in the realm": `EIO` on read, a delete that
  answers and removes nothing. Whether such rows exist after the release reset is not known.
- **A commit that landed but was not recorded** (Control killed, or the 10 s stop budget) uploads the same bytes
  again at the next start, as a conflict copy.
- **A file whose content stream cannot be opened fails its read with `EIO`, though §9.2 and §10.6 say its local
  bytes are served.** `openStream` answers "no stream" only where `bracketed` returns null, and it never does: a
  stream that does not open throws. So the whole-file read of bytes that are "only on this machine" in `fetch` is
  never reached. Seen in the harness, where no stream opens (§15.3). Whether production has a file with local bytes
  and no stream (uploaded with the relay unreachable) was not checked.
- **A rename of a folder onto an emptied one answered `EIO` once**, in the full gate, 0.19 s into
  `aFolderRenamedOntoAnEmptiedOneInsideTheHold_sendsWhatWasInItToTheTrash`. The mount's log of that run was not
  kept, and it did not happen again in about 40 runs under load with the log kept. Unexplained; a realm move that
  answers "not caught up yet" is one way.
- **A first listing can stay unanswered.** In a fresh test graph, when the graph before it was taken down right
  after a listing's collector was cancelled, the next graph's first `flow().first()` over the file tree got no
  answer in 1 to 5 of 1,200 graphs; never with no collector before it, and it needs no mount. The cause is not
  found, and neither is whether it can happen in one long-lived Control. `start()` asks again (§15.1); `watch()`
  collects with no such bound.
- **A rename over a realm file is two steps**: the target is in `/Trash` before the move, and stays there when the
  move fails.
- **The mount log names realm paths in plaintext** on disk, and is not removed at switch-off, though the cache
  hashes its directory names so as not to.
- **x86-64 is released with the mount switch shown**, against §10.6's gate; libfuse 3.17 is still unverified.
- §3.5 says the cache checks chunks against the content hash; §10.2 says it does not. §10.2 is the code.

### 15.3 The mount without FUSE

`LinuxDriveMountTest` drives `LinuxDriveMount` with no FUSE device, so it runs wherever the desktop tests do, macOS
included. The test plays the kernel: it calls the mount's `FuseFileSystem` methods (`lookup`, `create`, `write`,
`release`, `unlink`, `rename`, ...) and reads the answers and, afterwards, the realm. The mount runs over the
file-service of the desktop integration graph (`startAppIntegrationKoin`), with a real cache and real staging in a
temporary directory. Three things had to be put in the mount's hands for that:

- **The kernel** (`LinuxDriveKernel`): the mount point's check, the mount, and the three notifications. `Fuse` is
  libfuse through `LinuxFuseMount`, and the default. The test's mounts nothing and records what the kernel would have
  been told. Everything else in `start()` is the same code either way.
- **The waits** (`LinuxDriveWaits`): the 1 s settle before an upload, the 30 s before a failed upload is tried again,
  and the 3 s delete hold are three named waits. `Timed` delays, and is the default. The test ends each wait itself,
  so "inside the hold" and "after it" are states it sets rather than races against a shortened timer.
  ⚠ `DELETE_LONGEST_HOLD_MILLIS` and the patches' two minutes still read the clock.
- **An answer with no kernel behind it**: `FuseReply`'s and `FuseRead`'s constructors and `FuseAnswer` are public in
  `:linux-helpers`. A `-test-utils` module could not have reached `internal` declarations either, and the module has
  no test-fixtures source set; the three types are plain data with no FFM type in them.

`LinuxDriveMount.join()` waits for a stopped mount's coroutines; a test calls it so that nothing of one test's mount
runs into the next test's graph.

`LinuxDriveUploadWatch` is the one seam that only a test uses: it is told when an upload's bytes are in the heap and
when they are let go, which is how "one at a time" is observed without measuring the heap.

⚠⚠ **What it does not show.**
- Anything the kernel does between a program and those calls: which calls an `open` or a `rename` becomes, the page
  cache, and the locks the kernel holds across a call, which are the reason for the notification rule (§12.1). Only a
  real mount shows those (§12.3).
- **Reads from the relay.** The integration graph has no realm to sync with, so no content stream opens in it. A read
  of a realm file is answered only from the cache, which the test fills as an earlier read would have.
- Placements (PL2): the graph has no executor for the shared-realm reads, so the mount logs that and draws none.
