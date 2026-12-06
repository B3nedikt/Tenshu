# Drive in the Linux file manager: a FUSE mount served by Control

**Status:** Draft v0.2, 2026-12-06 (v0.2: a review's findings: the authenticated cache, "last served at" for rename-over saves, grouped deletes, lazy hydration, thumbnails' plaintext and sizes, libfuse 3.17's soname). **Design only; nothing is built.** Every decision in §0 is a
recommendation awaiting the maintainer. The threat-model entry in §7 is a draft for the PR that builds F1,
not an amendment yet (House Rule #2 binds the code change, not this doc).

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
must measure; each names the phase that does. Nothing here is *Measured*.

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
volumes. ⚠ GLib's unix-mount code shows a non-hidden mount inside `$HOME` as a volume (*External*), so expect it
under *Other Locations* with an eject button; a hidden mount path avoids that (§8 Q1). Ejecting must read as the user switching the integration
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
`contentId`, whole or in part, with an LRU budget (default to be decided at F1; Windows has none because the
user frees space by hand). *Keep on this device* pins a file or folder out of eviction.

⚠⚠ **The cache and the staging files are encrypted and authenticated** (AES-GCM per chunk, the chunk's index and
the file's `contentId` or staging id as associated data), with a key wrapped by the A21 wrapping key Control
already keeps in the Secret Service (`desktop-linux-port.md` §9). Mode `0700` alone is not enough: any same-user
process can read and write Control's data directory while Control is stopped. Without authentication it could edit
a cached file, which a later open-for-write copies into staging and uploads, or plant a staging file that §3.8
uploads at the next start (§7 (b)). A chunk that fails authentication is dropped and fetched again; a staging file
that fails is not uploaded, and Control reports it. The cost is a cipher on every read; F1 measures it (§8 Q2).
Downloaded chunks are also checked against the file's content hash before they are served, so a stand-in cannot
reach the cache through the network path either.

Without the Nautilus extension (F4), *Keep on this device* has no menu. Until then: Drive's own UI offers it on a
file or folder, and an extended attribute on the mount (`user.tenshu.pinned=1`, settable with `setfattr`) does the
same for people who script (*Not verified* that Nautilus shows nothing odd for an xattr-aware file system).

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
`read`), keeps that record across restarts in the cache, and checks every replace against it. ⚠ `replaceFile` has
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
limit of every FUSE client and is noted, not solved.

### 3.8 Start, stop and crash

- **Start**: when the switch is on and the realm is open. If `~/Tenshu Drive` is already a dead mount (a previous
  Control crashed), unmount it lazily first (`fusermount3 -uz`).
- **Stop**: on quit, on switch-off, on logout. Open files with unsaved staging are uploaded first, with a bound on
  the wait; anything left stays in staging and is uploaded at the next start (as Windows' journal does).
- **Crash**: a dead mount reports *Transport endpoint is not connected* until the next start. libfuse's
  `-o auto_unmount` makes `fusermount3` unmount it when Control dies, which leaves the bare directory underneath
  instead, where a program may then write files that are never uploaded (next bullet). A trade-off to decide in F1:
  this doc leans to `auto_unmount`, because an error in every program is worse than an empty folder.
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

`tenshu-control` gains `Depends: fuse3` and the library: `libfuse3-3` on Ubuntu 24.04. ⚠ libfuse 3.17 changed
the soname to `libfuse3.so.4` (package `libfuse3-4`) and versioned `fuse_session_new`, so 26.04 is likely to need
`libfuse3-4 | libfuse3-3`, and the binding must load either soname and call the right symbol (*Not verified*, F0).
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
  point rather than the folder under it).

### 5.3 Thumbnails

⚠⚠ The same trap as Windows: Nautilus draws an image's icon by reading it, and reading downloads it. Two defences,
both needed:
- **Fill the freedesktop thumbnail cache.** Nautilus checks `~/.cache/thumbnails/<size>/<md5 of URI>.png` first,
  and uses it if its `Thumb::URI` and `Thumb::MTime` match the file (*External*, the freedesktop thumbnail
  specification). Control writes `normal` and `large` from the stored `File.Thumbnail` / `ThumbnailLarge` classes
  (128 and 256 px) when a folder is listed, and `x-large` and `xx-large` (512, 1024) upscaled from `large`, because
  Nautilus asks for those at high zoom and on HiDPI, and a miss runs a thumbnailer. ⚠ **Never `File.Preview`**, as
  on every other platform.
- **A file with no stored thumbnail gets a `fail/` entry**, the specification's way of saying a thumbnail was tried
  and cannot be made, so the thumbnailer is never run on it.
- Reporting the mount as remote would let Nautilus' default *thumbnails for local files only* skip it, but GLib
  decides that from a fixed list of mount types (`fuse.sshfs` and the like), so a mount of our own type is very
  likely local (*External*). The cache and the `fail/` entries carry it alone. X2's gate is that a folder of
  online-only photos stays online-only when opened.
- ⚠ Those thumbnails are plaintext in a user folder and outlive the mount; Control deletes the ones it wrote when
  the switch goes off (§7 (a)).

### 5.4 Trash

*Move to Trash* in Nautilus, on a file system other than the home one, tries to create `.Trash-<uid>` at the mount's
top (*External*, the freedesktop trash specification). Control refuses that `mkdir`. GIO then reports trash as not
supported and Nautilus asks whether to delete the file permanently (*Not verified*, X3). Saying yes is an `unlink`,
which Control turns into a move to the realm's `/Trash` (D-X3-1). So the wording overstates the loss, as Windows'
own dialog does for an online-only file, and the realm's `/Trash` is the safety net. The F4 extension can do better
only by replacing the menu item, which Nautilus extensions cannot (*Not verified*).

### 5.5 Indexers

GNOME's localsearch indexes the home folder **non-recursively** by default, plus the XDG folders (*External*), so
it lists the mount's top level and goes no deeper. It reads names and metadata, which §3.4 serves without a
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
threat-model change of its own, made in F4. Dolphin needs a separate KIO plugin, later still.

---

## 6. Phases

| Phase | Content | Gate |
|---|---|---|
| **F0** | Spike: mount from the JVM over FFM, one read-only file served from the content stream; answer §8's unknowns that need a machine. | A file in a realm opens in a text editor on the Ubuntu VM, and `cmp` matches the bytes; this doc's *Not verified* marks that F0 answers are replaced. |
| **F1** | Read path: the tree from the realm listing, ranged reads into the authenticated cache (§3.5), invalidation on change, start/stop/crash recovery, the switch, the bookmark. Threat-model amendment (§7 (a), (b)). | A realm browses in Nautilus; open downloads only what is read; a change on another device appears after refresh; `kill -9` of Control and a restart leave a working mount. |
| **F2** | Thumbnails into the freedesktop cache (§5.3). | A folder of 200 online-only photos shows thumbnails and the cache holds no photo's bytes afterwards. |
| **F3** | Write path (§3.6), Trash (§5.4), pinning by Drive's UI and xattr. Threat-model amendment (§7 (c)). | Create, edit (LibreOffice and gedit saves), rename, delete round-trip to another device; a concurrent edit makes a conflict copy. |
| **F4** | Nautilus extension (§5.6), with its gate arm and threat-model change. | Emblems and the two menu items, with a test that an unattested peer gets no bytes. |

F0 can run now. F1 onwards needs L3 (an installed, resident Control) and L5's autostart, because the mount needs
Control running, as Windows X1 needed W2 and W3.

---

## 7. Security posture (draft for F1 and F3)

A draft amendment to **T-C-21**, generalising it from *Windows Explorer integration* to *the desktop file-manager
integrations*, with a Linux paragraph. Actors: AD3 (same-user process). Applies only while the switch is on.

- **(a) Any same-user process can have Control decrypt any realm file**, by opening it under `~/Tenshu Drive`. As on
  Windows, this path does not pass the A14 gate; the kernel tells Control the opener's pid (`fuse_req_ctx`), which
  Control may log and does not check. **Different from Windows:** downloaded copies live in Control's private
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

Residual while on: **Medium** for (a) and (c), **Low** for (b); none while off. No asset (A1 to A4, A9), relay
surface or sync-protocol change; every byte comes through the same file-service path as every other read (House
Rule #1).

---

## 8. Open questions

- **Q1.** Mount point name and place: `~/Tenshu Drive` (visible, like `~/Dropbox`, found from a terminal, but shown
  as an ejectable volume and walked by backups) or a hidden one (`~/.local/share/tenshu/drive`, reached through the
  sidebar bookmark, no eject button, skipped by more backup tools). This doc leans to the visible one; F1 should
  look at both in Nautilus before deciding.
- **Q2.** What §3.5's authenticated cache costs in read throughput. It is required for §7 (b) either way; the
  question is only whether it needs optimising.
- **Q3.** Cache budget: a fixed default (e.g. 10 GiB), a share of free space, or none (Windows: none, the user
  frees by hand).
- **Q4.** Whether shared realms (folder sharing, `drive-shared-realm-file-model.md`) appear under the mount, as
  placements, or only the default file system's realm, as Windows shows. Windows' answer (only the default realm)
  is the recommended start.
- **Q5.** KDE. The mount works in Dolphin from F1; emblems there are a KIO overlay plugin, a separate phase not
  listed above.
