# Shared folders in your Drive: placements, in the app and in every file manager

**Status:** PL6 built (v1.1, 2026-12-08, §16): §9.3's Drive-app leftovers, the owner's badge, the §4.6 states on a
placed share's row and typed refusals, on Android, desktop and iOS (web: the badge and the refusals; it has no states
yet); run on Android emulators (v1.2, §17), where the waiting-for-an-account state never showed and, for a member with no
account, a stopped share was still placeable (§17.3); both fixed in v1.3 and on iOS route 1 in v1.4 (§17.5), run again on Android emulators, where both passed (§17.7); the iOS simulator run is §17.6. PL5 built (v1.0, 2026-12-07, §15): a member's placements in the Android picker, read-only, by file-bound
ids; its gate passed on an emulator (§17.1). PL4 built (v0.9, 2026-12-07, §14): a member's placements in Explorer, placeholders under the sync root,
read-only, removed by deleting the folder; no owner's badge yet, and not run on Windows (§14.1).
PL3 built (v0.8, 2026-12-07, §13): a member's placements in Finder, through the File Provider,
read-only, removed by deleting the folder, with Finder's own shared marks. PL2 built (v0.7, 2026-12-07, §12): a member's placements in the Linux mount, read-only, removed by
`rmdir` or *Remove from Tenshu Drive*, with shared emblems; gate met in the VM (§12.1, §17.2). PL1c's thumbnails built (v0.6, 2026-12-07, §11.7): a shared photo, video or PDF carries the owner's
`LIST`, `LARGE` and `XLARGE` thumbnails, and every platform draws them in the shared listing; gate passed on Android (§17.1).
PL1b's size and date built (v0.5, §10): shared files carry the owner's size and modified date, and every platform
lists them; gate passed on Android (§17.1). PL1 built (v0.4, §9): `placeSharedRealm`, the accept sheet, the *Shared with me* actions, and
member placements drawn, renamed, moved and removed in Drive's Files view, on Android, desktop, iOS and web. §7's PL1
gate passed on Android emulators (§9.4); iOS, desktop and web are not device-verified. What is left of PL1 is §9.3. (v0.2: a fact-check against the code, which found that shared
files carry no size, date or stills (§4.3), that ending a share already deletes its placement (§4.6), and that
`mountSharedRealm` checks nothing (§4.5)). Direction set by the maintainer: a share someone gave you
appears in your Drive as an ordinary folder only once you **place** it there, the way Google Drive, OneDrive, Dropbox
and iCloud Drive do it; accepting a share **asks** whether to add it now, and the same choice stays open later in
*Shared with me*. Open questions in §8.

**Scope:** what a member sees of a share they received, in Drive's own Files view and in each file-manager
integration (Finder, Explorer, the Linux mount, the Android picker), and what the owner sees of a folder they
share. It finishes the slice [`drive-shared-realm-file-model.md`](drive-shared-realm-file-model.md) deferred
("needs a personal-FS placement-rendering design first"), using that doc's `Placement` (D3) unchanged. Who may
write is [`shared-realm-read-only-members.md`](shared-realm-read-only-members.md)'s; how a share ends is
[`shared-realm-lifecycle.md`](shared-realm-lifecycle.md)'s. Each file-manager integration's own doc gets a phase
that points here: [`desktop-macos-integration.md`](desktop-macos-integration.md) (open question 3),
[`desktop-windows-port.md`](desktop-windows-port.md), [`desktop-linux-file-manager.md`](desktop-linux-file-manager.md)
(§8 Q4), [`cross-app-file-access.md`](cross-app-file-access.md).

---

## 0. Decisions

| # | Decision | Why |
|---|---|---|
| P-D1 | **A received share appears in your Drive only through a `Placement`.** No fixed virtual *Shared with me* folder in the file tree, on any surface. | It is what users know from every other sync service (§2). A fixed folder would be one more place to learn, and would be thrown away once placements exist. |
| P-D2 | **Accepting a share asks**: *Add to My Drive* or *Not now*. The same action stays on the share's row in *Shared with me*, and *Remove from My Drive* undoes it without leaving the share. | The user can defer the choice. One record, the `Placement`, serves both moments, so "now" and "later" are the same operation. |
| P-D3 | **Drive's own Files view renders placements first**, before any file manager does. | The app and the file managers must show one tree; a folder that exists in Finder and not in Drive is a bug report. |
| P-D4 | **A member's placement is read-only on every surface** until *Can edit* exists. | The relay refuses every member write today (threat model T-GR-10). Showing a writable folder whose writes are refused later is worse than a read-only one. |
| P-D5 | **Moving, renaming or removing a placement changes only that member's `Placement` row**, never the realm. Removing it in a file manager un-files the share; it does not leave it. | The placement is the member's own bookkeeping (D3). Leaving a share is a deliberate act in Drive, with its own confirmation (lifecycle §5). |
| P-D6 | **A placement ends with its membership**: removed, *Stop sharing*, leave, or account closure. The folder goes, with lifecycle §5.4's notice. | A folder that stays after access ended would show files the member can no longer get. |
| P-D7 | **The owner's placement is never drawn.** Its path is the owner's real folder; the surfaces only **badge** that folder as shared. | `shareFolder` already places the realm at the shared folder's own path (§3), and the live-folder reconciler follows that folder. Drawing the placement too would show it twice. |
| P-D8 | **Order: the Drive app (every platform, and web), then the Linux mount, macOS, Windows, the Android picker.** | P-D3; Linux is the cheapest file manager to shape (the FUSE tree is ours) and is the reference for the others. |

---

## 1. The short version

Sharing already works end to end, and on the owner's side it already reaches every file manager: sharing a folder
neither moves nor copies it (D5 of the file model), so it stays an ordinary personal folder, and the live-folder
reconciler (lifecycle SL-5) carries whatever lands in it, from any program, to the members. What is missing is the
**member's** side. A received share lives only in Drive's *Shared with me* tab, on every platform; no file manager
shows it.

This doc makes a received share a folder in the member's Drive, once they say so. Accepting asks *Add to My Drive*
(default: the top level, named as the owner named it) or *Not now*; the same choice stays on the share's row later.
The answer is a `Placement`, a record the model already has and syncs in the member's personal realm, so a share
placed on the phone is in Finder on the laptop too. Drive's Files view draws it first; then each file manager does,
read-only, with a shared badge, which the owner's shared folders get as well.

---

## 2. What the others do

From product knowledge, not re-checked for this doc; the details move, the pattern has held for years:

| | A share you received | A folder you shared |
|---|---|---|
| **Google Drive** | *Shared with me* is a separate view. *Add shortcut to Drive* puts it in *My Drive*, where you choose, and only then does the desktop app sync it. | a people icon |
| **OneDrive** | The same: *Add shortcut to My files*, then it syncs as an ordinary folder. | "Shared" status |
| **Dropbox** | Accepting adds the folder to your Dropbox, at the top by default, movable like your own. View-only shares sync read-only. | a shared-folder icon |
| **iCloud Drive** | Accepting puts it in your iCloud Drive with a shared badge. | a people badge |

The common shape, which P-D1 and P-D2 adopt: a received share enters your tree only by your act (accepting, or a
shortcut later); after that it is an ordinary folder that you can move or rename for yourself; shared folders carry a
badge. Nobody puts a fixed virtual *Shared with me* folder inside the synced folder; users know that name from the
web view, not from Finder or Explorer. The likely reason is the one P-D2 gives: the choice is the user's and can
wait, and one shortcut record serves both "now" and "later".

---

## 3. What exists

- **`Placement(sharedRealmId, parentPath, name)`** (`services/file/file-service/.../placement/Placement.kt`): a Syncable (eager)
  in the holder's **personal** realm, keyed by the realm id, so one placement per realm per account. It leaks
  nothing new (a realm id its holder has, a personal path, a name). Ops: `mountSharedRealm`, `listPlacements`.
- **The owner's placement.** `TenshuFilesRepository.shareFolder` creates the realm, fills it
  (`shareFolderIntoRealm`), then calls `mountSharedRealm` at the shared folder's **own** parent and name. The
  live-folder reconciler (`ShareReconciler`, lifecycle §3) makes the realm follow the personal folder that
  placement names, on the owner's devices.
- **No member placement.** Members never call `mountSharedRealm`; `sharedFolders()` filters placements to owned
  realms as a safety net, and its comment, the file model's §6 note and the JS SDK's `SharedFiles.kt` all still say
  "only owners hold placements" (PL1 corrects them). *Shared with me* is membership-driven (`SharedRealmMembership`,
  role member) and browses each realm through `listSharedFolder` / `readSharedFile`. A member device holds the
  realm's rows, and Control's verified copy of any file it streamed whole; there is no folder-level offline pin.
- **`mountSharedRealm` checks nothing**: it saves the row it is given, for any realm id.
- **`SharedFile` is thin**: realm, file id, parent, name, folder flag, content id. No size, no modified time, no
  stored stills (a shared file has no thumbnail rungs, `FileBytesPropertyWriter`), and *Shared with me* draws none.
- **Accepting** (`SharedScreenViewModel.onAcceptPendingGrant` / `onAcceptFromContact`) calls
  `membershipRepository.accept` and refreshes the tab. There is no step after it today.
- **Ending** (lifecycle SL-2, SL-6, SL-7): an honest member app removes its local copy when access ends, with the
  §5.4 notice; `EndedSharesMonitor` reports a folder this device lost. The `Placement` is **already deleted** then
  (`SharedRealmEnder.deletePersonalRows`, and the owner's `SharedRealmStopper.deleteCustody`), but locally, with no
  tombstone (lifecycle §5.3), so another device of the account, or a new one, can still pull the ended share's
  membership and placement; `sharedWithMe()` already excludes them through `getEndedSharedRealms`.
- **The reconciler is safe from member placements**: it acts only on realms this device holds an `OwnedRealmMaster`
  for, which a member never does (accept builds the realm with no master key), and it looks the placement up per
  owned realm. ⚠ That safety rests on the owner gate alone, which is why §4.5's op refuses owned realms. Any
  `Placement` save marks every owned realm for a re-check, so member placement edits cost owner devices a pass.
- **The file-manager integrations** all serve the default file system only: Finder (`ControlFileBridge`), Explorer
  (`ExplorerSyncRoot`), the Linux mount (`LinuxDriveMount`) and the Android picker (`DriveDocumentsSource`). iOS has
  no file-manager surface.

---

## 4. The model

### 4.1 Two kinds of placement

| | Owner's placement | Member's placement |
|---|---|---|
| Made by | sharing a folder (exists today) | *Add to My Drive* (new) |
| Its path is | the owner's real personal folder | nothing in the personal tree: a **virtual** folder |
| Its contents come from | the personal folder; the reconciler copies them into the realm | the realm's `SharedFile` tree, read through the shared-realm read ops |
| Drawn by the surfaces | **no** (P-D7): the folder at that path is drawn as itself, with a shared badge | **yes**, as a folder with a shared badge |
| Writable | yes: it is the owner's folder | no (P-D4) |

The rule a surface applies is positive, as `SharedRealmEnder.endedMemberRealms` reads it: a placement is drawn
only when the account holds a membership for its realm with **role member**, the realm is **not** in
`getEndedSharedRealms`, and the account does not own it. Anything else draws nothing. ⚠ An unreadable read is an
error, never "draw it" or "owns nothing" (`drive-manage-access-ux.md` §11): guessing "not owned" would draw an
owner's folder twice, and guessing "not ended" would show a share whose access is gone.

### 4.2 Adding: now or later

- **On accept**, a sheet after the accept succeeds: *"Add 'Trip' to My Drive?"*, with *Add* and *Not now*. *Add*
  places it at the top level (`parentPath = "/"`) under the name the realm's wrapper root gives (the name *Shared
  with me* shows). A *Choose a folder* link picks another parent.
- **Later**, each row in *Shared with me* carries *Add to My Drive* when there is no placement, and *Show in My
  Drive* plus *Remove from My Drive* when there is.
- The name is fixed when the placement is made and **stored**; the surfaces never recompute it. A clash with an
  existing entry at that path is settled at that moment (§8 Q1).
- ⚠ Right after accepting, the realm's wrapper root may not have synced in yet, so its name is unknown (*Shared with
  me* shows the same gap). The sheet names the share by its sharer until then (*"Add Anna's shared folder to My
  Drive?"*), and *Add* waits for the wrapper's name before saving the row; a share added before it arrives is
  saved once it does.
- A placement goes only under a **personal** folder: never inside another placement, and never inside a folder this
  account shares (§8 Q5).

### 4.3 Inside a placement

Every surface lists a placement's contents with `listSharedFolder(sharedRealmId, …)` and reads files with
`readSharedFile`, the paths *Shared with me* already uses. Paths below the placement are the realm's own tree under
the wrapper root.

⚠⚠ **That is enough for Drive's own list, not for a file manager.** A `SharedFile` carries no size, no modified
time and no stored stills (§3). The Linux mount's `getattr`, a File Provider item and an Explorer placeholder all
need a size and a date **without** downloading the file, and the file managers' thumbnails need stills. So PL2 to
PL4 need the realm's files to carry them, plus stills for shared files.

⚠ **Not the owner's `File.Size`.** The owner's `File` rows already hold a computed size and modified time, but they
live in the owner's **personal** realm, which no member can read: a placement names a realm, and the realm holds
only `SharedFile` rows. The owner's reconciler copies them across instead, from the personal `File` onto each
`SharedFile` it already writes, as **named slots** (`valueProperty`, the shape `File.Size` itself uses), not new
positional fields. That is not free: a named slot passes `SchemaShapeBaseline`, but an older build's full read of a
row with a slot it does not know reaches `error("Unknown relation schema type")` in `DbEntryMapper`'s property arm,
which is why `ContactService` bumped for exactly this (`contacts-app.md`). So the slots still owe a file-service
version bump (House Rule 9, a migration step with nothing to move), which fences older peers, and a
`PropertyKindBaseline` line. That is **PL1b**, built as §10 says (FileService v3). Stills for shared files are
**PL1c**; until it lands, every list draws shared files with their size and date but no thumbnail.

### 4.4 Read-only

Drive's Files view hides write actions inside a member placement (upload, new folder, rename, move, delete of its
contents); the placement folder itself keeps *Rename*, *Move* and *Remove from My Drive* (P-D5). Each file manager
refuses writes in its own terms (§5). When *Can edit* lands (`shared-realm-read-only-members.md`), an editor's
placement becomes writable and its writes go to the realm, not the personal tree; that is the read-only doc's
phase, not this one.

### 4.5 Moving, renaming, removing the placement

A move or rename of the placement folder, in Drive or a file manager, rewrites that member's `Placement` row
(`parentPath`, `name`) and nothing else. ⚠ It cannot go through `moveFile`: there is no personal file at a member
placement's path, so each surface recognises the placement's root and calls a **new proxy op** instead.

⚠⚠ **Not `mountSharedRealm`.** It checks nothing, and a call that lands on an **owned** realm re-points the owner's
live folder: the reconciler would then publish whatever personal folder sits at the new path to every member. So
PL1 adds one op, `placeSharedRealm(realmId, parentPath?, name?)`, that adds, moves or (with no location) removes a
member's placement, and **refuses** a realm this device holds an `OwnedRealmMaster` for, a realm with no
member-role membership, and a target inside a shared folder or another placement. It needs its permission entry,
and an older Control without it answers "not supported", which Drive shows as the actions being unavailable (the
schema-skew surface's rule), never as success.

Deleting the placement in a file manager removes it: the share stays in *Shared with me*, and *Add to My Drive* can
bring it back. ⚠ File managers delete a folder by deleting its contents first, which are refused as read-only, so
the removal has to be recognised before the folder is empty (§5).

### 4.6 When the share ends

When a membership ends (removed by the owner, *Stop sharing*, leaving, account closure), its placement is already
deleted with it on the device that observes the end (§3), and the surfaces drop the folder; the member sees
lifecycle §5.4's notice. Because that delete leaves no tombstone, other devices of the account can still hold the
row, so §4.1's rule (membership, role member, **not ended**) is what keeps them from drawing it. A placement with no
membership behind it, a sync arriving in the wrong order say, draws nothing until both are known, never an empty
folder, which would suggest the files are gone.

- **Waiting for an account.** The member's membership row is saved at accept, before the acceptance is delivered,
  and an acceptance can wait on *create an account* after a 402. A placement added then is drawn, read-only and
  empty until the realm's rows arrive, with the same *create an account to finish joining* state *Shared with me*
  shows; it is not hidden, because the user just chose to add it.
- **Marked unavailable** (`ShareAvailabilityTracker`, *Remove from this device*): the placement stays (it is the
  account's choice, on every device), and this device's surfaces draw it as unavailable, as *Shared with me* does.
- **Invited again later.** The placement is keyed by the realm and its end-time delete has no tombstone, so a device
  that never saw the end may bring an old placement back when the same realm is joined again. §4.1's check hides it
  while the share is ended; on re-joining, the old row is honoured only if this device saw no end for it, and
  otherwise deleted, so the share enters My Drive only by a new *Add*.

### 4.7 Across devices

The placement is a personal-realm row, so placing a share on one device places it on all of the account's devices
once they sync: added on the phone, it is in Finder on the laptop. What is **downloaded** stays per device:
Finder's and Explorer's own downloads, and Control's verified copy of what was streamed. ⚠ There is no offline pin
for a shared folder, and Linux's *Keep on this device* is a personal per-path policy; inside a placement it is not
offered until a shared-realm pin exists (§8 Q8).

### 4.8 The owner's side in the file managers

- **A shared badge** on every folder this account shares: Finder decoration, Explorer overlay or state, the Linux
  extension's emblem (a new `status` word), Drive's own list.
- **Renaming or moving the shared folder keeps the share**, from a file manager too. `MoveFile` re-points every
  placement at or under the moved path (`followSharedRoots`, lifecycle §3.5), and every integration renames through
  `moveFile` (the Linux mount, `ControlFileBridge`, `ExplorerSyncRoot` / `ExplorerLocalOps`). The same rule carries a
  **member's** placement along when the personal folder it sits in moves (§4.5). ⚠ It matches by path and ignores
  role: a personal folder later created at a placement's exact path would drag the placement when moved, so a
  surface never lets a personal entry and a placement share a path (§8 Q1). And a parent moved to Trash, or deleted
  for good, leaves a member's placement naming a path that is gone: it is drawn at the top level until moved
  (`followSharedRoots` returns early for Trash, and `deleteFile` never touches placements). ⚠ Deleting the shared folder, or
  moving it to Trash, **pauses** the share instead (members keep the last state): at the root a move and a delete
  look alike to a device that missed the move, and guessing wrong costs every member's copy. A file manager's
  *Move to Trash* is therefore a pause, and the badge should say so (§8 Q4).

---

## 5. Per surface

| Surface | A member's placement | Read-only, in its terms | Removing it | Owner's badge |
|---|---|---|---|---|
| **Drive app** (Android, desktop, iOS, web) | a folder row at `parentPath/name`, opening into the realm's tree | write actions hidden inside | *Remove from My Drive* | a shared icon on the row |
| **Linux mount** | a directory in the FUSE tree; `readdir`/`read` from the realm | `EROFS` on writes below it | ⚠ not by `rmdir` (the mount answers `ENOTEMPTY` for a folder with children, and `rm -r` stops at the refused child deletes): the extension's menu (*Remove from My Drive*), or the mount's held-delete window treating unlinks under a placement root followed by its `rmdir` as one removal | emblem via the extension's `status` |
| **macOS File Provider** | a folder item in the existing domain (preferred over a domain per realm: one sidebar entry, and moving between them stays inside one domain) | item capabilities without writing, adding or deleting | deleting the folder item | `NSFileProviderItemDecorating` |
| **Windows Explorer** | a folder of placeholders under the sync root | read-only placeholders; writes refused at the callback | deleting the folder | overlay or custom state |
| **Android picker** | a folder in the existing root | no write flags on its documents | not offered | none (the picker draws no badges) |
| **iOS** | the Drive app only (no Files-app provider) | | | |

Each file-manager row is that integration's own phase, with its own gate, and the threat-model amendment in the
same change (§6).

---

## 6. Security

- **The placement record** adds nothing: it is a personal-realm row of an existing type, holding a realm id its
  holder has, a path and a name, encrypted like every personal row. No relay surface or protocol change, and PL1
  needs no reshape. ⚠ PL1b's metadata (§4.3) did: named slots on `SharedFile`, with the FileService v3 bump (House
  Rule 9, §10). They are the owner's size and date, sealed under the realm's keys like the rest of the row, so a member
  learns nothing the file itself did not already tell them. Stills for shared files (PL1c) are new content in the realm.
- ⚠⚠ **`placeSharedRealm` is the one new write**, and it must refuse an owned realm (§4.5): it is the path by which a
  wrong ownership guess would re-point an owner's live folder and publish an unrelated personal folder to members.
- ⚠ **A file manager makes a member's received files reachable by any same-user process** while that integration's
  switch is on, exactly as it already does for the personal realm (T-C-21 (a) on Windows, macOS's File Provider
  entry, Linux (a)). The difference is whose content it is: a member now exposes, through their own machine, files
  someone else shared with them. That is the same trust the sharer already extends to the member's device (the
  member can read and keep the files), so it is recorded, not refused. Each surface's phase amends its own entry,
  in the same PR (House Rule 2).
- **Read-only holds without the client.** P-D4 is a display rule; the enforcement stays where it is (the relay
  refuses member writes, T-GR-10), so a surface that fails to refuse a write produces a refused upload, not a
  changed realm.

---

## 7. Phases

| Phase | Content | Gate |
|---|---|---|
| **PL1** | Drive app, every platform and web: the accept sheet, the *Shared with me* actions, `placeSharedRealm` (§4.5), drawing member placements in Files by §4.1's rule, opening into the realm, move/rename/remove, read-only inside, the states of §4.6, the owner's badge; the comments and docs that say only owners hold placements (§3). | A share accepted on one device and added appears on a second device's Files view; *Not now* then *Add to My Drive* later gives the same result; a member's write is not offered; moving the personal folder a placement sits in carries it along; *Stop sharing* removes the folder on the member's devices, and a device that missed the end does not draw it; `placeSharedRealm` refuses an owned realm. |
| **PL1b** | Size and modified time for shared files (§4.3), as named slots on `SharedFile` (§8 Q7). Built, §10. | A placed share lists sizes and dates without a download, on a member device. |
| **PL1c** | Thumbnails for shared files (§4.3): `LIST`, `LARGE` and `XLARGE`, copied by the owner's reconciler (§11). | Photos in a placed share have thumbnails on a member device, with no download. |
| **PL2** | The Linux mount (desktop-linux-file-manager F6). Built, §12. | Browse and read a placed share in Nautilus; writes refused; `rmdir` of the placement un-files it; emblems for placements and the owner's shared folders; a rename of a shared folder in Nautilus keeps its share live (measured in §17.2). |
| **PL3** | macOS File Provider (after PL1b). Built, §13. | The same, in Finder. |
| **PL4** | Windows Explorer (after PL1b). Built, §14. | The same, in Explorer. |
| **PL5** | The Android picker. Built, §15. | A placed share's file opens from another app's *Open from…*. |
| **PL6** | §9.3's Drive-app leftovers: the owner's badge in Files, the §4.6 states on a placed share's row, typed refusals. Built, §16. | A folder the account shares shows the badge; a share added while waiting for an account says so, and one gone says so; a move into the Trash or into another share says why. |

---

## 8. Open questions

- **Q1. A name clash.** *Add* at the top level when a personal folder named *Trip* exists. Recommended: the placement
  takes *Trip (from Anna)*, using the sharer's contact name, like a conflict copy's suffix, and the user can rename
  it. A personal folder later created at a placement's path is refused that name by every surface (the mount
  answers `EEXIST`, Drive offers the suffix), because `followSharedRoots` matches by path (§4.8).
- **Q2. *Not now* reminders.** Whether *Shared with me* shows a quiet hint for shares not in My Drive, or nothing.
  Recommended: nothing beyond the row's action; the others do not nag.
- **Q3. A default without asking.** Whether a setting (*Add shares to My Drive automatically*) skips the sheet.
  Recommended: not in PL1; the sheet is one tap, and the setting can come once people ask.
- **Q4. A paused share in the file managers** (§4.8): the owner's folder moved to Trash, or gone, pauses its share.
  Recommended: the badge turns to a paused state on surfaces that can show one (Drive, Finder, the Linux extension),
  and Drive's own *Shared* view keeps asking the owner to stop sharing or choose the folder again (lifecycle §3.5).
- **Q5. Nesting.** A placement inside a folder the account shares would be invisible to the reconciler (it compares
  personal `File` rows, and a placement has none) but would look shared. Recommended: refused, with the parent picker
  greying out shared folders and placements.
- **Q6. More than one placement per realm.** The key allows one per account (D3, v1). Recommended: keep it; no other
  service offers two places for one share.
- **Q7. Where shared files' metadata comes from** (PL1b, §4.3): named slots on `SharedFile` (size and modified time,
  filled by the owner's reconciler from the personal `File`), or a metadata op over the realm's content records.
  **Decided and built (§10): the slots**, because every surface lists folders by rows and a second lookup per
  file is what `getattr` cannot afford. Stills follow the personal realm's stored classes, written by the reconciler
  (PL1c).
- **Q8. Keeping a shared folder on a device.** A per-device pin for a placement (Linux's *Keep on this device*,
  Finder's and Explorer's *Always keep*) needs a policy keyed by realm, not a personal path. Recommended: after PL2,
  and only once the file managers ask for it.

---

## 9. PL1 as built

### 9.1 What exists

- **`placeSharedRealm(realmId, parentPath?, name?)`** in the **sync** service, not the file service: its refusals need
  `OwnedRealmMaster`, the membership role and the ended-share journal, and `:file-service-proxy` keeps identity off
  its main classpath. With both location params it saves the member's `Placement`; with neither it removes it and
  **emits a tombstone**, so the account's other devices follow (a removal only this device knows about, unlike the
  end of a share, which each device observes). It refuses, under the grant lock: an owned realm, no member-role
  membership, an ended share, a target in the Trash, inside another placement or a shared folder (both are
  placements), at another placement's path, at a personal entry's path, and under a parent that does not exist.
  ⚠ A new op adds a pinned type and no reshape: the schema baseline records it, with no version bump.
  ⚠ A refusal reached Drive as the generic copy key (`SharedRealmGrantException` was untyped), acceptable only
  because Drive picks valid targets itself. Typed since PL6 (`PlaceSharedRealm.Refusal`, §16).
- **Drive** (`SharedScreenViewModel`): after an accept, the *Add 'Trip' to your Files?* dialog; each *Shared with me*
  row offers *Add to Files*, or *Show in Files* and *Remove from Files*. *Add* places at the top level under the
  wrapper's name, numbered when taken (`PlacementNames`, §8 Q1's numbering, not the sharer's name: Drive has no
  sharer name for a realm to hand). Before the name has synced in, *Add* waits and places once it arrives
  (`addWhenNamed`, ⚠ in memory: a restart in that window forgets the choice). Unreadable placements offer neither.
- **Files view**: member placements are drawn **above** the paged listing (`SharedPlacementRows`), never inside it, so
  the paging chain, its empty gate and its head-insert rule are untouched. At the top level it also draws a placement
  whose parent is gone (§4.8). Opening one browses the realm read-only (the existing shared browse screen).
- **Wording**: the labels say the tab's own name: **Files** / *Dateien* natively, **My files** / *Meine Dateien* on the
  web, whose tab is called that. This doc's "My Drive" is that tab.

### 9.2 PL1, second part: the row's own actions, iOS and web

- **Rename, Move, Remove from Files** on a placement row (`FilesScreenViewModel`, `SharedPlacementRows`). Rename reuses
  the file rename dialog's state and checks the name free first (a personal entry or another placement there), since
  Control's refusal is generic. Move is the move picker in placement mode (`MovePickerViewModel.placementRealmId`):
  it calls `placeSharedRealm` instead of `moveFile`, and offers no undo.
  ⚠ An orphan (§4.8) is drawn with the top level as its parent (`placementsShownIn`), so its rename and move start
  there: the recorded parent no longer exists, and `placeSharedRealm` refuses a parent that is not a folder.
- **Refreshing**: an open folder re-reads its placements every 30 s (`watchSharedPlacements`, the Shared screen's
  cadence) while it is shown. ⚠ Nothing pushes a change: a placement arrives by sync into a row no listing observes.
- **An empty folder** that draws placements shows no empty-state text under them.
- ⭐ **Never carried into a share** (`MoveFileImplementation.followSharedRoots`): moving a personal folder that holds a
  member's placement into a folder this account shares puts that placement at the top level instead, numbered if its
  name is taken there. Owner and member placements are told apart by the folder: an owner's names a real folder,
  which has just moved; a member's names none.
- **iOS** (SwiftUI over the same view models; `DriveMutationSurface.placementMovePicker`): the offer after accepting,
  the row actions in *Shared*, and the Files rows with their menu. ⚠ Route 1 serves the op only once the sync engine
  is up (`realmRegistry` is filled by `initSyncService`); a call before that is answered as unsupported, which Drive
  shows as an error, never as success.
- **Web** (`SharedFiles.memberPlacements` / `placeSharedFolder` / `removeSharedFolder` in the JS SDK, the apex
  `sharedFile.*` gateway, `web/drive` `placements.ts`): the same offer, row actions, rows, rename and move. ⚠ The
  JS `sharedWithMe` now drops ended shares, as native does.
- **Drive's manifest** declares its folder-sharing ops (create, grant, remove, stop, undo, accept, decline, leave,
  place). ⚠ Its sharing *reads* (memberships, members, invitations, ended shares) are still undeclared.

### 9.3 Owed

- ~~**The owner's badge**~~ and ~~the §4.6 states on the drawn row~~: built in PL6 (§16).
- ~~**Typed refusals**~~: built in PL6 (§16).
- ⚠ Drive places **one at a time** (`placementLock`), each picking its name after a fresh read, so two shares of one
  name added together get *Trip* and *Trip (2)*. A top level it cannot read places nothing and says so.
- Device-verified on Android only (§9.4); iOS, desktop and web are compiled and unit-tested only. Unit-tested in
  `PlaceSharedRealmTest`, `SharedScreenAddToDriveTest`, `SharedPlacementsInFolderTest`, `SharedPlacementActionsTest`,
  `MoveFollowsSharedRootTest`, `DriveMutationTest`, and the web `placements`, `SharedWithMeView`,
  `FileBrowserPlacements` and apex `sharedFile` suites.

### 9.4 Device run: the PL1 gate on Android (2026-12-07)

Three Android emulators against the local stack (`local-commerce-stack.sh`): an owner, and a member with **two** devices,
the second paired through *Show a code* / *Enter code instead* (the pairing URI pasted as text, no camera). Master at
the PL1 merge. Every clause of §7's PL1 gate held:

| Gate clause | Result |
|---|---|
| Accepting asks; *Not now* leaves *Add to Files* on the row | ✅ "Add Trip to your Files?"; the row kept the offer |
| Added on one device, appears on the second's Files view | ✅ within the 30 s re-read, the screen not reopened, drawn above the list with "Shared with you" |
| Opens read-only, and the owner's later writes show | ✅ no *Add* in the share; a subfolder the owner made appeared on the second device |
| Rename and move of the placement, on the other device too | ✅ *Trip* → *Italy*, then into a personal folder, both followed on the second device |
| Moving the personal folder it sits in carries it along | ✅ the folder renamed *Travel* → *Holidays*; *Italy* followed, on both devices |
| *Remove from Files* reaches the other device; adding again works | ✅ gone on the first device ~20 s later (the tombstone); re-added under the share's own name |
| *Stop sharing* removes it on the member's devices | ✅ gone at once on the online device, with the "no longer shared" notice |
| A device that missed the end does not draw it | ✅ the second device was paused through the stop; ~20 s after it resumed, the row was gone |

Not covered: the owner side of "refuses an owned realm" (no screen offers it; `PlaceSharedRealmTest` covers the op),
iOS, desktop and web, and a device that missed the end because the app was killed rather than the network dropped.

⚠ Seen in passing: a personal folder that holds only a placement still says **"0 items"** in its parent's listing, since
the count is of personal entries.

---

## 10. PL1b as built: size and modified date (2026-12-07)

- **Two named slots on `SharedFile`:** `SharedFile.Size` (`tenshu/file/sharedFile/size`) and `SharedFile.ModifiedAt`
  (`…/modifiedAt`), `valueProperty`s like `File.Size`. ModifiedAt is the owner's `contentModifiedAtOrCreated`, the
  file's own date, never the moment the row was written. A folder carries neither.
- **FileService v2 → v3**, with an empty `SchemaMigration` step: no stored position moved. ⚠ `:hub` is a schema peer
  deployed by hand: it is fenced until it runs a v3 build. The iOS pin (`PinnedServiceVersions`) moved with it. The bump fences a peer whose
  full read of a row with a slot it does not know would fail in `DbEntryMapper`. Both baselines regenerated (only the
  file-service version column moved, plus the two slot lines in `property-kind-baseline.txt`).
- **Who writes them:** `ShareFolderIntoRealm` at share time, and `ShareReconciler` on every row it writes, from the
  personal `File`. ⚠ A row whose slots differ from the personal file's is **rewritten**, with no content copied (the
  contentId is the same): that is how a row written before v3 gets them, once. `ShareReconcilerTest` pins that a
  second pass rewrites nothing.
- ⚠⚠ **A save replaces the stored row, slots included.** `SharedRealmFiles` rebuilds rows (soft delete, restore, the
  edge re-send) through `rebuiltEntity`, which carries the old row's slots; a rebuild without it would leave members
  a file with no size until the owner next changed it. `aSoftDelete_keepsTheRowsSizeAndDate` fails without it.
  ⚠⚠ The same holds for **`RealmRewrapPass`**, which re-saves every live row after a key rotation: it reads rows as
  entities, or every member would lose every size and date at the first removal. `SharedRealmRewrapSystemTest`'s
  `aMemberInvitedAfterARemoval_readsEveryLiveFile` fails without it.
- ⚠⚠ **`listSharedFolder` returns entities now**, so each row brings its slots (`isEntity = true`), and its Kotlin
  type is `TResult<TList<Data>>`. An entity does **not** implement `SharedFile`: read every listed row through
  `SharedFileRow.of`, which also reads the bare composites an older Control returns (with no metadata). The wire
  shape is unchanged, `listType(SharedFile.Schema)`, as for the personal listings that carry `File.Size`.
- **Readers:** Drive's shared browse (`SharedFolderEntry.size` / `.modifiedAt` / `.subLine`, drawn in Compose and in
  the iOS `SharedBrowseView`), Control's `ShareManager`, the JS SDK (`SharedEntryItem.size` / `.modified`) and the web
  `SharedFolderBrowser`.
- **Tested:** the reconciler (new row, edit, backfill once, created-date fallback, soft delete keeps the slots), the
  share-time write and listing (`ListSharedFolderOperationTest`), a member reading them after a real sync through the
  relay (`SharedFolderMemberContentSystemTest`), the client wire (`SharedFolderListingWireIntegrationTest`, through
  `BinarySerializer`), and the web list. §7's PL1b gate passed on an Android member device (§17.1); the other
  platforms are not device-verified.
- **Not done:** stills (PL1c).

---

## 11. PL1c: thumbnails for shared files

§11.1 to §11.6 are the design; **§11.7 is as built** and wins where they differ.

**What a member gets:** a photo, video or PDF inside a placed share shows its thumbnail in Drive on every platform,
with no download of the file, and the same thumbnails are what PL2 to PL4 hand a file manager. (Earlier sections say
"stills", the code's `ThumbnailClass.Still`: a stored thumbnail, as opposed to a video's `MOTION` clip.)

### 11.1 Which classes

`LIST` (100 px), `LARGE` (256 px) and `XLARGE` (1024 px), decided by the maintainer 2026-12-07. `XXLARGE` and `MOTION`
wait for a member surface that needs them; a full-screen viewer falls back to the file's bytes.

- `LIST` and `LARGE` are made **at upload** for every image, video and PDF, so the owner holds them whenever it holds
  the file.
- ⚠ `XLARGE` is made **later**, by the backfill (`ThumbnailClasses.kt`, `backfilled = true`), so whether the owner
  holds it changes without the file changing, and nothing on the personal row says so. The reconciler therefore
  **asks for it**: for a leaf whose row lacks `xlarge`, the pass tries to place it (an `Unsourced` answer is cheap,
  one manifest read), at most once per file per back-off window, recorded device-locally like the publications.
  Placing it rewrites the row's `Thumbnails` slot (§11.3), which is what tells members.

### 11.2 Same content ids, copied as they are

A class's content id is `sha256("thumbnail:$contentId:$class")` (`THUMBNAIL_CONTENT_NAMESPACE`), and a `SharedFile`
carries the owner's personal `contentId`, so the realm's thumbnail id **is** the personal one. `placeInRealm` already
copies by content id: it opens `manifestContentRef(id)`, re-wraps the CEK under the realm's volume key with the same
AAD, and copies the chunks by reference. Nothing is decrypted or re-encrypted (HR1 unchanged).

- ⚠⚠ **Their own property ids**, `tenshu/file/sharedFile/thumbnail/<class>`, never `DATA_PROPERTY_ID`: the member's
  applier writes by property, and a thumbnail under the data id would land on the file's own byte path with its
  verified-copy record.
- **Who copies:** `ShareFolderIntoRealm` (per leaf, after its data copy) and `ShareReconciler`'s placer, whenever it
  places a leaf's content, plus §11.1's later try for `XLARGE`. `placeRealmContent` / `reviveRealmContent` take the
  property id as a parameter.
- **A class the owner does not hold** (`Unsourced`: uploaded before the class existed, a format nothing renders, a
  backfill not yet run) is skipped, never a failure of the share.

### 11.3 The row says which thumbnails it has

A named slot `SharedFile.Thumbnails` (the classes placed, e.g. `"list,large,xlarge"`), written by whoever places them
and compared by the reconciler like PL1b's size and date. It exists for the edges:

- ⚠⚠ **Edges follow the slot, not the class list.** `SharedFileContentEdges.of` adds one edge per placed class
  (`regenerable = true`, cleared with `contentId`). An edge naming a thumbnail that was never described would pause
  the realm's byte drain (lifecycle §4.3 step 1), and a thumbnail copied with no edge is never freed until the realm
  is erased (quorumless doc §10.5). Both are leaks; the slot is what prevents them.
- ⚠ The edge code reads the **payload in hand** (`SyncObserver.edgesOfRow`, never a store re-read), so the slot is
  there exactly when the writer saved an entity carrying it. Since PL1b every `SharedFile` writer does (§10), and a
  writer that did not would drop the slot from the store too: one rule covers both.
- A soft delete clears `contentId`, so every edge of the row goes to `none` together.

### 11.4 The member side

- `RealmWriteBoundary.admitsManifest` admits the three thumbnail ids as well as the data id, for an admitted
  `SharedFile`.
- `FileBytesPropertyWriter` answers for them: content id by the same derivation, path
  `/.shared/$realm/.thumbnails/$fileId/$class`, under the realm's folder so ending the share removes them.
- **A read op, `ReadSharedThumbnail(realmId, fileId, class)`**, shaped like `ReadSharedFile`: resolve on demand, return
  the bytes or `null`. Its own app-manifest entry for Drive.
- **Drive:** the shared browse row picks the smallest class that covers its size, like `GetPreview`'s ladder, and
  loads it through the repository; iOS and web through the same op.

### 11.5 What it costs

- FileService v3 → v4: the new op and the `Thumbnails` slot (HR9), both baselines, the pinned version lists.
- ⚠ **Threat model:** a realm's content plane gains a second kind of blob. It is ciphertext under the same keys, and a
  member could already read the file the thumbnail is made from, so it tells a member nothing new; the relay sees up
  to three more blobs per file. Recorded as an amendment to the shared-realm asset in the same PR (HR2).
- A key rotation: the rewrap pass re-seals by content id, so the thumbnails join its walk. *Stop sharing*: the realm
  erase covers them.

### 11.6 Gate

PL1c's row of §7: photos in a placed share have thumbnails on a member device, with no download, sharp at 1024 px
once the owner's backfill has made them.

### 11.7 As built (2026-12-07)

- **Op and slot:** `readSharedThumbnail(realmId, fileId, thumbnailClass)` (`tenshu/file/system/readSharedThumbnail`)
  and `SharedFile.Thumbnails`, a comma-separated `TString` read through `SharedFileThumbnails` (encode, decode,
  `propertyId`, `bytePath`, `carriedBy`). FileService v4 → v5 with an empty migration step (v4 went to CS-3b's
  `File.TextOcr` first); both baselines moved only by the version column, the slot and the op. ⚠ `:hub` is fenced
  until it runs a v5 build, as at v3. The op
  answers `null` for a class that is unknown or not listed on the row, so it can never be turned into a read of
  anything but a listed thumbnail. ⚠ Not declared in `BundledAppManifestSource`, like `readSharedFile`.
- **Who copies:** `ShareFolderIntoRealm` copies each class best effort at share time and lists what it placed on the
  row. ⚠⚠ This is load-bearing, not a shortcut: the reconciler only runs on later sync cycles, so without it a fresh
  share lists no thumbnails until the owner's next sync. `ShareReconciler` places them with the data when the
  content changes, and otherwise places only the classes the row lacks; a row whose slot would not change is not
  written. The owner's edge backfill (`SharedRealmFiles`) places them before it describes a row, and its re-emit
  keeps only the classes it could describe.
- **⚠ The later try covers every class, not only `XLARGE`,** and only for a file a thumbnail can exist for
  (`SharedFileThumbnails.carriedBy`: image, video, PDF), so a text file never costs a manifest read. The back-off is
  **in memory**, keyed by realm, file, content and class: 1 min, doubling to 7 days. A due retry dirties the realm so
  a quiet realm still retries. A restart forgets it, which costs one manifest read per missing class; persisting it
  was not worth a store. ⚠⚠ It is pruned to the keys a pass considered **only after a walk that reached every row**:
  a walk cut at its write budget (200) would otherwise forget the back-off of every row past the cut, and a large
  share would ask for the same missing classes on every cycle (`aWalkCutAtItsBudget_keepsTheBackOffOfTheRowsPastTheCut`).
  A paused realm, or one this device no longer owns, forgets its entries, since nothing would ever ask them.
- **Restore and delete:** a soft delete drops the slot with the content, so the edges go with them.
  `SharedRealmFiles.restore` writes the row back with no thumbnails; the reconciler's restore places them with the
  data. ⚠⚠ **The reconciler places every thumbnail with `rewriteChunks = true`** (`thumbnailPlacer`). A thumbnail
  has no revive: its edge is regenerable, so the relay un-frees a freed one on the row's push and leaves its refs in
  the deletion queue, and only a PUT (or GET) takes a ref out. A placement that found the realm's manifest and wrote
  nothing would list a class the sweep then deletes. The re-PUT costs a class's bytes again only where its manifest
  survived, since new content has none. The backfill and the share-time copy keep `false`.
  ⚠⚠ `RealmRewrapPass` re-seals each listed class by content id and **drops a class it cannot re-seal** from the
  re-saved row, since an edge for content the new key never described would pause the drain.
- **Readers:** Drive's `SharedFolderEntry.thumbnails` and `thumbnailClassFor(px)` (the smallest listed class that
  covers the row, else the largest), `SharedBrowseViewModel.thumbnail` (cached per file and class across the
  listing's re-reads), the Compose row (40 dp) and iOS `SharedThumbnailIcon` (28 pt). Web: `SharedEntryItem.thumbnails`
  and `SharedFiles.readSharedThumbnail` in the JS SDK, the apex `sharedFile.readThumbnail` handler, and
  `SharedFileThumbnail` in the web `SharedFolderBrowser`, which reads the smallest listed class once the row is in
  view. ⚠ No surface ever falls back to the file's bytes for a row with no thumbnail: it draws the icon.
  ⚠ Both client caches are keyed by file and class, not content, so a member sees an edited photo's old thumbnail
  until the screen is opened again; Drive's is also unbounded for the screen's life.
- **Reserved name:** a `fileId` may never be `.thumbnails` (`SharedFileThumbnails.DIRECTORY`), the folder the
  thumbnails live in; `RealmWriteBoundary` refuses such a row.
- **Share-time copy:** filtered by kind before de-duplicating by content, so two files sharing content get its
  thumbnails if either is a photo, video or PDF.
- **Tested:** the reconciler (placement with the data, missing classes only, a non-carrier asks nothing, the back-off
  and its retry), the backfill, the edges (one per listed class, none for a bare composite), a soft delete dropping them, a member reading each class
  after a real sync through the relay with the file itself never downloaded (`SharedFolderMemberContentSystemTest`),
  the Drive view model, and the web row. §11.6's gate passed on an Android member device (§17.1), less the 1024 px
  check; the other platforms are not device-verified.

---

## 12. PL2 as built: the Linux mount (2026-12-07)

The mount is `desktop-linux-file-manager.md`'s; this is its phase F6.

- **Where the rows come from.** `LinuxDriveMount` lays a second listing beside the personal realm's: the member's
  placements and each realm's tree under it (`LinuxDrivePlacements`). §4.1's rule, positive: a placement is drawn only
  for a realm with a **member** membership, no owner membership, and not in `getEndedSharedRealms`. It is drawn at its
  recorded path, at the top level when that parent is gone (as `placementsShownIn`), and not at all where a personal
  entry has the same path (that entry wins; the clash is logged once). A realm with no wrapper root yet is drawn as an
  empty folder (§4.6). Sizes and dates are PL1b's slots; a row without them lists as empty until the owner backfills it.
  ⚠ Both rules are applied again against every new personal listing, not only at each read of the placements
  (`LinuxDrivePlacements.beside`): between two reads a personal folder can arrive at a placement's path, which would
  share its inode and show personal files inside the read-only folder, or a placement's parent can go, which would
  drop the share until a read succeeds.
- **⚠⚠ A read that fails changes nothing.** Memberships, ended shares and placements are read together, and if any
  fails, what was drawn stays: guessing from an error would hide a share or show one whose access has gone. A realm
  whose tree cannot be read keeps its last rows, moved to where its placement is now.
- **⚠ Polled, not pushed:** every 30 s (Drive's cadence, §9.2), and at once after the mount itself renames, moves to
  the Trash or removes a placement, or renames a folder that may hold one. A placement or a change made elsewhere
  shows within 30 s. Every poll walks each placed realm with `listSharedFolder`, one call per folder; a realm is
  cut at 200 000 rows.
- **Reads** go through the same content stream, by `(SharedFile.ID, compositeKey(realm, fileId), DATA_PROPERTY_ID)`,
  bracketed by two reads of the row's folder listing, as a personal read is by two row reads: the content id moves on
  every overwrite, so the same id before and after means the stream served that content. They are cached under
  `shared:<realm>:<content id>`, ⚠ never the personal `id:` key of the same content: a personal row leaving the
  listing drops its key from the cache, and must not take a shared file's bytes with it.
- **Thumbnails** are the realm's stored classes (`readSharedThumbnail`, PL1c): `LARGE` where the row lists it, as the
  personal path asks for, else `XLARGE`, else `LIST`. A row listing none gets the failed entry and the icon.
- **Read-only (P-D4).** Creating, writing, truncating, making a folder or renaming anything inside answers `EROFS`;
  setting a date answers success and changes nothing (`cp -p`, `touch`). Renaming a personal file into a placement,
  or over one, is refused too.
- **Removing it (P-D5).** `rmdir` of the placement folder calls `placeSharedRealm(realm, null, null)`. A file manager
  empties a folder before removing it, so a delete **inside** is answered and hidden, not sent: it waits for that
  `rmdir`, and when none comes within 3 s of the last such delete, every one is undone and the files come back. So
  `rm -r`, and Nautilus' *Delete*, un-file the share; an `rm` of one file inside looks done and is undone 3 s later.
  ⚠⚠ When Control refuses the un-filing, the held deletes come back with the kernel told only **after** the `rmdir`
  is answered, outside `ops`: the kernel holds the placement's lock across that call, so a note sent before would
  wait on it forever and wedge the mount.
  ⚠ `rm -r` of a **personal** folder that holds a placement un-files that placement too, since it empties the
  placement on the way. Drive only moves such a placement to the top level (§4.8); a delete through the mount is the
  user removing everything below the folder, so un-filing is the reading that matches.
- **Moving or renaming it** calls `placeSharedRealm(realm, parent, name)`, never `moveFile` (§4.5). The mount refuses
  first, in its own terms: into a placement `EROFS`, over an existing entry `EEXIST`, into the Trash or into a folder
  this account shares `EPERM`. Control's own refusals answer `EPERM` (untyped until PL6; §16 types them, and the
  mount still answers `EPERM` for each).
- **The Nautilus extension** (`tenshu-drive.py`). The `status` word gains a flag after a comma: `,placement` for a
  placement folder, `,read-only` inside one, and `,shared` for a folder this account shares. A placement or a shared
  folder gets `emblem-tenshu-shared`. Nothing shared with you offers *Keep on This Device*, since there is no offline
  pin for a share (§4.7; `keep` answers `not-offered`), or *Open in Tenshu Drive*, which opens personal files. A
  placement offers *Remove from Tenshu Drive*, the socket's new `unplace` verb, which works however full the folder is.
  ⚠ The label names the mount, not Drive's *Files* tab: in Nautilus, *Files* is Nautilus itself.
- **Threat model:** T-C-21 (e).
- **Tested:** `LinuxDrivePlacementsTest` covers which placements are drawn, orphans, clashes, a parent that is a file,
  the tree, an empty realm, a failed listing, odd and duplicate names, a cycle, the cache key, and `beside`.
  `LinuxDriveExtensionSocketTest` covers the `unplace` verb confined to the mount. The mount's own handling (the
  refusals, the held deletes, the moves) has no unit test, like the rest of `LinuxDriveMount`; it is checked in the
  VM (§12.1).

### 12.1 VM run (2026-12-07)

Two accounts on the local stack, each with its own Control, Drive and mount, in the Linux test VM (Ubuntu 24.04,
GNOME, Nautilus 46). The owner shared a 199-photo folder that has a `Day 1/` subfolder; the member redeemed the invite,
both sides ticked the codes, the owner granted access, and the member accepted and chose *Add to Files*.

- **Drawn.** Within one 30 s poll of *Add to Files*, `~/Member Drive/F2 Photos` listed the 200 entries, sizes and
  dates as the owner's. `cmp` of three photos and `Day 1/notes.txt` against the owner's mount: identical. A file the
  owner wrote afterwards was readable by the member ~10 s later.
- **Read-only.** Append, create, `mkdir`, `cp` in and `mv` inside all answered `EROFS`; `touch` succeeded and changed
  nothing; moving the placement into itself was refused by `mv` before the mount saw it.
- **Held delete.** `rm` of one photo inside answered success and hid it; 5 s later it was back.
- **Rename.** `mv "F2 Photos" Travel/Holiday` moved the placement: Drive's *Files* showed `/Travel/Holiday`, *Shared
  with you*, and the mount still listed all 200 entries after the next poll. ⚠ Drive's row for `Travel` read *0 items*:
  its count leaves placements out (Drive's, not the mount's).
- **Un-file.** `rm -r Travel/Holiday` took 0.6 s, and the placement stayed gone across the next poll. The owner's folder
  kept all its entries; the member's *Shared with me* still listed the share with *Add to Files*, and the owner still
  listed the member. After *Add to Files* again, Nautilus' *Remove from Tenshu Drive* removed it the same way.
- **Nautilus.** The placement and the owner's shared folder both carried `emblem-tenshu-shared`. Thumbnails were drawn
  for photos still online, with no read of their bytes. A file inside offered no Tenshu item; the placement offered
  *Free Up Space* (which emptied the cache of the three photos read) and *Remove from Tenshu Drive*.
  ⚠ Copying a new emblem by hand into `~/.local/share/icons/hicolor` needs that folder's `icon-theme.cache` rebuilt
  (`gtk4-update-icon-cache --ignore-theme-index`); a stale cache hides the new emblem with only a log line. The package
  installs into `/usr/share/icons/hicolor`, whose cache dpkg's trigger rebuilds.

## 13. PL3 as built: Finder (2026-12-07)

The File Provider is `desktop-macos-integration.md`'s; its bridge serves the placements beside the personal realm.

- **One read, two surfaces.** PL2's read moved into `LinuxDrivePlacements.read` (§4.1's rule, the realm trees, a failed
  read keeping what was drawn) and `LinuxDrivePlacements.beside` (a placement whose parent has gone goes to the top
  level; one whose path a personal entry holds is not drawn). The Linux mount and the File Provider both call them.
- **Where they come in.** `FileProviderShared` holds the last read and lays it against the personal listing. It is read
  again on every walk of the change feed (`listAll`, `currentAnchor`, `changesSince`), which the extension makes every
  30 s while Finder looks, and once before the first request that resolves an identifier (a restart forgets them,
  while the identifiers are journalled). ⚠⚠ A feed walk waits until every placement has been read, answering
  `unavailable` until then: its prune would otherwise retire every journalled shared identifier, and Finder would drop
  each share's downloaded copies and list it again under new ones. Bounded at two minutes from the start, so a realm
  that cannot be listed at all is left out (and its identifiers retired) rather than holding the feed for good. ⚠ A row the realm gives no date (a
  placement's own folder) is dated once per run: a date taken per read is in every item's version, and would report
  every placement changed on every walk. Shared items live in the personal realm's **path space**,
  so `FileProviderIds` mints, moves and retires their identifiers like any other: no new identifier scheme, and no
  domain change (§5a D3). A personal folder's listing includes any placement filed in it; a placement's listing is the
  realm's.
- **Items say what they are.** A bridge item gains `access`: `placement`, `read-only` (inside one) or `shared` (a
  folder this account shares, §4.8). It is in the item's version, so a share starting or ending reaches Finder, and
  the extension's `presentationRevision` moved to 3. ⚠ Absent for everything else, so an older extension reads exactly
  what it did. It would offer writes inside a placement, which the daemon refuses; and since it maps an unknown code
  to "server unreachable", which backs the whole domain off, the extension now sends `refusals` and Control answers
  one that does not with `too_large` instead (`refusalFor`): "this item cannot sync", never retried.
- **Read-only (P-D4), twice.** The extension gives an item inside a placement reading only (and evicting, for files);
  the placement folder adds renaming, reparenting and deleting, never adding. The daemon refuses anyway: a create,
  write or move into or inside a placement, and a delete inside one, answer `read_only`, which the extension reports
  as `NSFileWriteNoPermissionError`, never retried. A personal item may not take a placement's path (`already_exists`,
  §8 Q1).
- **Moving or renaming it** calls `placeSharedRealm(realm, parent, name)` (§4.5), and the identifier follows. Refused
  first, in the bridge's terms: inside a placement `read_only`; into the Trash or into a folder this account shares
  `not_permitted`; onto a taken path `already_exists`. Control's own refusals are `not_permitted`. The destination
  folder counts as there even if the last listing predates it (made a moment ago in Finder): Control has accepted it.
- **Deleting it** un-files it (`placeSharedRealm(realm, null, null)`, P-D5). Unlike the Linux mount there is no held
  delete: the File Provider deletes a folder as one call, not child by child.
- **Reads** stage the file through the realm's content stream by its file id, bracketed by two listings of its folder
  (the content id moves on every overwrite). **Thumbnails** are the realm's stored classes, the smallest that covers
  the request, else the largest held; `XLARGE` is fine here, since reading a shared class declares nothing (§5a D4's
  caution is about the personal realm's wanted classes).
- **Finder's marks** are its own: `isShared`, and `isSharedByCurrentUser` for the owner's folders, rather than a
  custom decoration.
- **Threat model:** T-C-15 and T-C-16, *A member's placements*.
- **Tested:** `FileProviderSharedTest` covers what is drawn where, the items' `access`, a failed read keeping what was
  shown, the write refusals, the placement's move (identifiers kept, refusals, Control's refusal, a destination newer
  than the listing) and its removal, the feed waiting for every placement, and the thumbnail class;
  `ControlFileBridgeTest` the item's `access` and version and the refusal an older extension gets; the existing bridge
  round trips are unchanged. Finder itself: §13.1.


### 13.1 Finder: owed

Not run on a Mac. By the maintainer's call PL3 merged on its tests: the only Mac at hand runs the maintainer's own
account, and a check needs this build installed over it with that account a member of a share. ⚠ So nothing about
Finder itself is established: that the shared marks show, that the capabilities hide the write actions, what Finder
does with a `read_only` refusal, that a deleted placement folder un-files it, and the thumbnails. The gate is §7's
row: browse and read a placed share in Finder, writes refused, delete the placement to un-file it, the shared marks on
both sides, and a rename keeping the share live.

## 14. PL4 as built: Explorer (2026-12-07)

The sync root is `desktop-windows-port.md` §7.8's; its passes lay the placements beside the personal realm.

- **The same read.** Every pass reads the placements again (`FileProviderShared`, as Finder's: `LinuxDrivePlacements.read`
  and `beside`, a failed read keeping the last one), and their rows join the realm's in `ExplorerMirror.plan`, which
  draws them as placeholders like any other row (`Remote.shared`). ⚠ A pass runs on every change of the **personal**
  listing and every 60 s: a change inside a shared realm reaches Explorer within the minute, as Finder's poll does.
- **The identity says what it shows.** A shared placeholder's FileIdentity is the personal one plus the realm, the file
  id, its parent's id and whether it is the placement itself, after a NUL in the version line. ⚠ Still version 1, on
  purpose: a Control from before PL4 reads such an identity as one of its own placeholders at a path its realm does not
  have, and removes it. A new version would read as *not ours*, and the write path would upload the user's "own" file.
  ⚠ What such a Control does not remove is the user's: a file saved or made inside a placement is uploaded by it to the
  personal realm at that path, and a personal folder there hides the placement (`beside`).
- **Reads** come from the shared realm's content stream by the file id, in Windows' ranges, bracketed by two listings of
  its folder (`readRange`, the same check as Finder's copy): an overwrite since fails the fetch, and the next pass
  replaces the placeholder. *Always keep* and *Free up space* work on them as on any placeholder. **Thumbnails** (the X2
  handler) read the identity, list the file's folder for the classes the realm holds, and answer the smallest that
  covers.
- **Read-only (P-D4).** CfAPI cannot refuse a create or an edit before it happens, so read-only is kept after it:
  - the write path never uploads anything at or inside a shared row (`ExplorerWrites`): a file saved or made there, or
    an edited copy, stays on this PC only, and the Settings line says so (*it is in a folder shared with you, which is
    read-only*). ⚠ Only while the share is drawn there: once it is un-filed, moved elsewhere or ended, what is left is
    the user's own, and uploads at that path like any file made in the folder;
  - a delete or rename inside a placement is never carried anywhere: the next pass puts the folder back as the realm
    has it, and nothing personal is moved into one (`ExplorerLocalOps`).
  - ⚠ Shared files are **not** created `READONLY`. The flag refuses the write access that freeing a copy and re-identifying
    one after a move ask for (`withUnsharedFile`), so *Free up space* failed on every shared file and a moved placement
    dropped its downloaded copies.
- **Case.** The placements are laid case-sensitively; NTFS is not. A placement differing from a personal entry only in
  case is not drawn (`ExplorerMirror.sharedBeside`), so neither hides the other; the personal entry wins, as in `beside`.
- **Cost.** A read lists every placed realm's whole tree, so a pass reads the placements again only every 30 s, or right
  after a placement changed here. ⚠ A thumbnail and a fetch each list the file's folder (a fetch twice): a folder of many
  photos costs a listing per thumbnail.
- **The placement folder** deleted (to the Recycle Bin or for good) un-files it (`placeSharedRealm(realm, null, null)`,
  P-D5); renamed or moved, it is placed again, and the placeholders under it are re-identified, so downloaded copies
  stay. Refused, and put back by the mirror: inside another placement, into the Trash, into a folder this account
  shares, onto a taken path, or into a folder the realm does not have. Deleting the personal folder a placement sits
  in to the Recycle Bin is one notice, for that folder: it goes to the Trash, and the placement is drawn at the top
  level, as in Drive (§4.8). ⚠ Deleted for good (Shift+Delete), Explorer sends a notice per entry, so the placement is
  un-filed as well.
- ⚠⚠ **A realm whose tree has not been read is left alone.** After a start whose first read fails, or for a realm whose
  listing fails with nothing earlier to keep, its placeholders and downloaded copies are guarded from the mirror, not
  removed as gone (`FileProviderShared.isUnread`).
- **Not built:** the owner's badge (§4.8, *overlay or custom state*): the manifest's `CustomStateHandler` is still the
  null CLSID. And a downloaded shared copy that an uninstall turned into an ordinary file is never adopted back (§7.9's
  adoption needs a content hash, which a shared row does not carry), so it reads *Sync pending* until deleted.
- **Threat model:** T-C-21 (d).
- **Tested:** `ExplorerPlacementsTest`: the identity (and how an older Control reads it), un-filing, placing again and
  every refusal, nothing inside carried, nothing personal moved in, nothing uploaded from a placement and the Settings
  line's list, and the mirror drawing shared rows.

### 14.1 Explorer: owed

Not run on Windows. The gate is §7's row, in Explorer: browse and open a placed share, a save refused, an edit or a new
file kept local with the Settings line saying so, delete the placement folder to un-file it, a rename keeping the share
live, and a thumbnail of a never-downloaded shared photo.

## 15. PL5 as built: the Android picker (2026-12-07)

The picker is `cross-app-file-access.md` P3's (`DriveDocumentsProvider` over the common `DriveDocumentsSource`); the
shared half is `SharedDocuments`, common too, so its rules are tested on the JVM.

- **The same rule, moved to common code.** §4.1's `shown` is `MemberPlacements` now (`:control-shared` commonMain),
  with the thumbnail-class rule; the Linux mount, Finder, Explorer and the picker all call it.
- **Where a placement is listed.** A personal folder's listing adds the placements drawn in it: by its own children (a
  personal entry at the path wins) and, at the top level, every placement whose parent folder is known to be gone.
  ⚠ Unknown is not gone: a parent that cannot be read fails the top listing's extra rather than moving a placement.
  ⚠ A read of the placements that fails, or takes longer than 10 s, shows the folder without them: the picker asks
  again on every visit, so there is no earlier read worth keeping.
- **File-bound ids.** `shared:<realm>` is the placement, `shared:<realm>/<parent id>/<file id>` anything in it. ⚠ Unlike
  a personal id (a path) they name the file, so a grant an app holds survives a move or rename of the placement, and
  never opens a different file. A placement opens into its realm's wrapper root; names a folder cannot hold, and a name
  taken by a sibling, are not drawn, as on the desktop, and a row not drawn is not served by id either.
- ⚠⚠ **Every request checks the realm** against the current placements (a member's, not owned, not ended; cached
  10 s, since the picker asks for each row's thumbnail on its own): a new request on a grant fails once the share ends
  or the placement is removed, and an id naming any other realm is `NOT_FOUND`. ⚠ A file an app already has open keeps
  reading, as a personal file does. ⚠ The check is the realm's, not §4.1's whole rule: a placement hidden by a personal
  entry at its path, or by a name no folder can hold, still serves the ids an app was granted before.
- **Bytes and pictures.** A file opens through the shared realm's content stream, by range, behind the same proxy
  descriptor. A thumbnail is offered only where the realm holds a stored class, and is the smallest that covers the
  request, never the original.
- **Read-only** needs nothing new: the picker offers no write at all (D-H).
- **Threat model:** A5's picker amendment, *a member's placements*.
- **Tested:** `SharedDocumentsTest`: where placements are listed (and which never are), the realm's tree, opening and
  thumbnails, a grant ending with the share, malformed ids, and the cached read. `DriveDocumentsSourceTest` is
  unchanged.

### 15.1 The picker: owed

Run on an Android emulator (§17.1): a placed share's file opened from another app's *Open from…*, with its thumbnail,
and stopped opening once the share ended. Not run on a phone.

## 16. PL6 as built: the Drive app's leftovers (2026-12-08)

§9.3's three owed items, in Drive's own Files view.

- **Typed refusals.** `placeSharedRealm` throws a `PlaceSharedRealm.Refusal` for each refusal the user can act on: an
  `InvalidParameter` naming the param at fault and a reason (`TRASH`, `INSIDE_SHARE`, `NAME_TAKEN`, `BAD_NAME`,
  `PARENT_GONE`, `ENDED`), the `ShareFolderIntoRealm.Refusal` pattern, so no new composite and no service bump. The
  three reasons it needed are new members of `InvalidParameter.Reasons` (`place-not-allowed`, `inside-share`, `taken`). An owned
  realm or one with no member's membership stays untyped: Drive never offers either, so either is a caller's defect.
  Drive maps a taken name and a bad name to the `AlreadyExists` / `InvalidName` every surface already words, and the
  other four to `RepositoryError.PlacementRefused`, worded by `DriveErrorKeys.PLACEMENT_*` (the move picker, the
  placement's error line, *Shared with me*). A rename the share's end refuses closes the dialog, says so on the
  row's error line and reads the rows again.
  The web SDK names the refusal in `error.refusal` (`placementFailureKey`). ⚠ An older Control's refusals are untyped
  and keep the generic sentence; a newer Control's reach an older Drive as an invalid parameter, the same sentence.
- **The §4.6 states.** `memberPlacements` fills `SharedFolderModel.awaitingAccount` (a pending acceptance that
  needs an account) and `unavailable` (`ShareAvailabilityTracker`), and the row's subtitle says *Shows as invited
  until you create an account* (§17.5; it said *Opens once you create an account* until v1.3) or *No longer available*; gone wins over waiting. ⚠ Decoration: a read that fails (an older
  Control has neither op) draws the row plain, never hides it. ⚠ Web has neither state: its SDK reads neither op,
  as its *Shared with me* does not (`drive-web-parity.md`).
- **The owner's badge.** `FilesScreenViewModel.ownerSharedPaths` is `FilesRepository.ownerBadgePaths()`: the
  `sharedFolders()` paths less any share whose sharing was **stopped** and is held for undo (`getRealmStops`, not
  cancelled), which keeps its placement and membership for days while Manage Access shows it stopped. Read with the
  placements on their 30 s cadence; a failed read keeps the last answer (web too, as React Query does; only a first read
  that fails draws none). A folder at one of those paths draws a *Shared* glyph: in the slot a folder never uses for
  the offline glyph (Compose), at the row's trailing edge and the tile's lower corner (iOS, clear of the grid's
  overflow button), on the folder glyph (web). ⚠ Unknown stops (an older Control) badge every owned folder.
- **Not here:** Q4's *paused* badge for a share whose folder went to the Trash (§4.8). Its placement still names the
  old path, so the folder in the Trash carries no badge at all.
- ⚠ **Cost:** an open folder's 30 s read is now about seven local IPC reads (memberships and placements read twice, by
  `sharedFolders` and `memberPlacements`, plus the two state reads and the stops). All are local rows.
- **Tested:** `PlaceSharedRealmTest` (each refusal's kind, and that the carriers are distinct), `PlacementRefusalTest`
  (Drive's mapping, and the badge's stopped-share filter), `SharedPlacementActionsTest` (the move picker's wording, a rename refused by the end, Control's
  taken name in the dialog, the owner's paths), `SharedFolderStatesTest` (the row's states and the badge, list and
  grid), web `placementRefusal` and `FileBrowserPlacements`.

### 16.1 PL6: owed

Android: run in §17.1, where the waiting-for-an-account state never showed (§17.3 (1)) and no typed refusal was
produced: the run's device state offered none, and `ENDED` never fired (§17.3 (2)). Desktop, iOS and web: not device-verified.

## 17. Device runs (2026-12-08)

Master at the PL6 merge, against `local-commerce-stack.sh` on private ports (`TENSHU_LOCAL_REALM_STOP_HOLD_MS=120000`,
`TENSHU_LOCAL_ACCOUNT_CLOSURE_GRACE_MS=300000`, so a stop is held 2 minutes and a closed account is erased after 5).
Two Android emulators (API 37, one read-only image): an owner with a free account sharing *Trip* (six photos) and
*Work* (two), and a member who accepted both **with no account** and created one 25 minutes in. The Linux VM reused
§12.1's two-account harness. ⚠ The emulator image carried an old Control realm, so both emulators first booted with the
same realm keys (the owner's contact row held its own key, and it picked up its own grant): clear both apps' data on a
read-only image before a two-device run.

### 17.1 Android: PL1b, PL1c, PL5 and PL6

| Gate clause | Result |
|---|---|
| PL1b: a placed share lists sizes and dates without a download, on a member device | ✅ the owner's sizes and times on all six rows. The member's store held ~140 KB of rows and no file content |
| PL1c: photos in a placed share have thumbnails on a member device, with no download | ✅ every row drew its thumbnail, with no original fetched; the viewer opened one full screen. Not checked on its own: sharpness at 1024 px |
| PL5: a placed share's file opens from another app's *Open from…*, with its thumbnail | ✅ the system picker (`OPEN_DOCUMENT`, `image/*`) → *Tenshu Drive* → *Trip*: six thumbnails, and Google Photos opened one from its preview |
| PL5: it stops opening once the share ends | ✅ a picker left open on *Work* through *Stop sharing*: its thumbnails went blank and Photos said "Media not found". ⚠ This held through the relay, which refuses the member's device from the stop on: the member had no account then and had not ended the share itself (§17.3 (2)), so §15's own *not ended* check was not exercised |
| PL6: a folder the account shares shows the badge | ✅ list and grid. *Work*'s badge went the moment its sharing was stopped (held for undo); *Trip*'s stayed |
| PL6: a share added while waiting for an account says so | ✗ never shown, though the member accepted and added both with no account: §17.3 (1) |
| PL6: one gone says so | ✅ the owner's account closed: a second after the relay erased it, *Trip*'s row read *Shared with you. No longer available*, and *Shared with me* offered *Remove from this device* |
| PL6: a move into the Trash or into another share says why | Not reached on this run: the picker lists only personal folders, never a placement, and the member had no `/Trash` and shared no folder of its own (it lists both when they exist, and a move there gets `TRASH` / `INSIDE_SHARE`). ✗ A move of an **ended** share succeeded twice instead of being refused: §17.3 (2) |

### 17.2 Linux: the last PL2 clause

§7's PL2 row had one clause never measured: a rename of a shared folder in the file manager keeps its share live. The
owner renamed *F2 Photos* to *F2 Holiday* in the mount with `gio rename` (the call Nautilus makes) and wrote a file into
it 5 s later. The member's mount showed that file 14 s after it was written, under the placement's own name, with
`Day 1/notes.txt` byte-identical on both sides. The extension's socket answered `shared` for the renamed folder (its
emblem), `placement` for the member's placement and `read-only` inside it. ✅ With §12.1, the PL2 gate is met.

### 17.3 Found

1. ⚠⚠ **Accepting with no account opens the share, never tells the owner, and says nothing.** The relay admits a
   member's device by its capability chain alone, so the share opened and read at once. The acceptance back to the
   owner is a grant drop under the member's personal JWT, and a personal realm is not registered on the relay until
   it has an account (`RealmRegistrar`), so the relay answers `401`, and `deliverOutboundAcceptances` marks `needsAccount` on a `402` only. The row stays unmarked, so
   neither *Shared with me*'s "Create a free account to join this folder" nor §16's *Opens once you create an account*
   is ever drawn, and the owner reads "Invited, waiting for them to accept" until the member makes an account (then
   both acceptances went out within a second). Both sentences are also wrong on this path: the share already opens.
   Owed: Control marks the row from its own account state (personal realm not registered), never from a `401` alone,
   which a relay that lost the device or a replaced identity answers too; and the two sentences say what is actually
   waiting (the owner learning of the join). Fixed: §17.5 (1).
2. ⚠⚠ **A member with no account never ends a stopped share.** `SharedRealmEnder.assess` acts on a stop only after a
   complete *personal* pull that began after the stop was seen, and a device with no account never pulls its personal
   realm. *Work* stayed drawn after the relay had erased it, and `placeSharedRealm` moved it into a folder and back:
   `ENDED` is refused only once the device itself has ended the share, so it was never produced. Fixed: §17.5 (2).
3. ⚠ **After the account, the end still took a Control restart.** By design the first standing check after a stop is
   seen never ends anything (`assess` records a sighting and waits for a personal pull that begins later), and the
   next check waits for another `401`. The relay logged the member's checks at 11:19:04, 1 s after the stop's
   2-minute hold ran out and 10 s before its sweep erased the realm, and at 11:21:05, after the sweep (which drops the
   member's admission, so only a check naming the master key still gets the stop record). From the account at 11:23
   to 11:32 the member's sync got a `401` every 2 minutes and asked nothing; a Control restart asked at once and ended
   *Work*, with the "no longer shared" notice. Restarting clears `onRefused`'s in-memory wait, which an answered
   *not ended* sets to `ANSWERED_ASK_INTERVAL_MS` (an hour). Owed: which answer set it, and whether an account-holding
   member who checks only after the sweep waits that hour too. Addressed, not proven: §17.5 (3).

### 17.4 Not run

iOS (PL1, PL6) was not run that day; it ran on 2026-12-09 (§17.6). Desktop, web, Finder (PL3) and Explorer (PL4)
were not in scope.

### 17.5 Fixed (v1.3, 2026-12-08)

1. **The acceptance's want of an account.** `deliverOutboundAcceptances` marks `needsAccount` on a `402`, and now on a
   `401` too when this device's personal realm never reached the relay (`SyncManager.personalRealmOnRelay()`: the
   registrar's latch, or a personal pull). ⚠⚠ Never on a `401` alone. The two sentences now say what waits: *Create a
   free account so the owner sees that you joined. You can already open this folder, but until then you show as
   invited.*, and on the row *Shared with you. Shows as invited until you create an account*. True on both paths: the
   relay gates the grant drop on an entitlement, never the member's admission. Test:
   `GrantSharedRealmSystemTest.anAcceptanceFromADeviceNeverOnTheRelay_…`.
2. **A no-account member ends a stopped share.** `SharedRealmEnder.assess` waits for a personal pull only while
   `personalRealmOnRelay()`. The wait exists for another of the user's devices, whose newer invitation arrives by that
   pull; a personal realm never on the relay has no other device and never pulls. Test:
   `SharedRealmEnderTest.aDeviceWithNoAccount_endsAStopWithoutWaitingForAPersonalPull`.
3. **The hour.** The device run did not show which answer set the wait. The relay logged no check between the
   member's first `401` at 11:17:48 and 11:19:04, so a wait was probably already running when the stop came. Two
   changes close both ways the hour could arise:
   - A *no record* answer now backs off from 2 minutes, doubling up to the hour
     (`SharedRealmEnder.answeredAskInterval`), so a stop that follows one is seen within minutes.
   - A stop or revocation once seen for the current key is kept through a later answer without one, instead of being
     dropped and the hour started. The relay's sweep erases a stopped realm, and a key's genuine record is never
     undone: a cancel re-invites under a new key, which the check after the pull catches.
   The back-off starts afresh once the realm serves the device again (`RealmRegistry.onMemberServed`) or access ends.
   ⚠ A kept stop can end access the owner then restored: a cancel revokes every key, so access is gone either way,
   but the notice says *stopped* rather than *removed*. Tests: `SharedRealmEnderTest.anAnsweredRefusalBacksOffFromMinutesToHourly`,
   `aRealmServingTheDeviceAgain_resetsTheBackOff` and `aStopSeenBeforeTheSweep_outlivesAnAnswerWithNoRecord`.
   ⚠ Not run again on a device.

**iOS route 1 (v1.4).** An app's own runtime holds no account state, so Control publishes its
`personalRealmOnRelay()` beside the route-1 key material (`RealmKeyMaterial.personalRealmOnRelay`, the
`personal-realm-on-relay` item) and `FirstPartyLocalRuntime.adopt` sets the app's latch from it. ⚠⚠ Material without the
item (an older Control) reads as on the relay, the direction that ends nothing early. ⚠⚠ The same item sets the app's
`joinedFundedRealm`, so with no account its personal push gate is shut, as Control's is; it opens on the storage
figures once an account exists (§17.6 (1)). ⚠ Control saves the entitlement in its own process, which trips no
observer in the app's, so the app re-reads it at each foreground (`EntitlementStorageProvider.rederive`, registered in
`FirstPartyLocalRuntime.assembleBase`): a running app's writes stay queued until the user next brings it forward, not
until it relaunches. Test: `RouteOneEntitlementForegroundTest`. ⚠ Control publishes it once per process, so after an
account is made the item can say `"0"` until Control's next launch; the pull cursor (`lastSyncTimestamp`) is a row of the
shared replica, so the first personal pull by Control or the app flips `personalRealmOnRelay()` for both. Until that
pull an app may still skip the pull wait or mark an acceptance, a window of one sync tick. Tests:
`DriveLocalRuntimeTest.aControlWithNoAccount_leavesTheAppsPersonalRealmOffTheRelay` and its five siblings,
`RealmKeyMaterialOnRelayTest`. Run on a simulator with a member: §17.6.

### 17.6 iOS device run (2026-12-09)

Master at the route-1 relay-state merge, the same stack (2-minute stop hold, 15 s sweep). The owner: an Android
emulator with a free account sharing *Holiday* (three photos and a PDF). The member: an iPhone simulator, Control
started fresh with **no account**, the invitation pasted into Drive's *Redeem Invite*. ⚠ Harness: the iOS build bakes
Control's relay, commerce and mail URLs from `TENSHU_RELAY_URL` / `TENSHU_COMMERCE_URL` / `TENSHU_MAIL_URL` at build
time, while Drive reads its relay only from the launch environment (`SIMCTL_CHILD_TENSHU_DEV_RELAY`); without it Drive
talks to the production relay, and the *not connected* banner it then shows is not a finding.

| Gate clause | Result |
|---|---|
| PL1: a placed share lists sizes and dates, on a member device | ✅ all four rows with the owner's sizes and times; the *Shared with me* row read *Shared folder* for a second before the name arrived |
| PL1c: thumbnails with no download | ✅ the three photos and the PDF's first page; a photo opened full screen |
| PL6: a share added while waiting for an account says so | ✅ the row in *Files*: *Shared with you. Shows as invited until you create an account*. iOS has no *Shared with me* card for it; the row is the only place it shows. The owner's row stayed *Invited, waiting for them to accept* |
| PL6: a stopped share ends, with no restart and no hour | ✅ the owner stopped at 09:31:07 and the member's next change request got a `401` at 09:31:09. The sweep erased the realm at 09:33:08, past the 2-minute hold. By 09:34 the open folder had emptied, the placement had left *Files* and *Shared with me* read *Holiday is no longer shared with you. Tenshu removed its copy from this device.* |
| The acceptance with no account | ✅ as §17.5 (1): the grant drop got `401` three times in 46 s (09:29:55, 09:30:10, 09:30:41), was marked, and stopped |

Found and fixed:

1. ⚠⚠ **A route-1 app with no account pushed its personal realm and said the device was disconnected.**
   `FirstPartyLocalRuntime.adopt` set `joinedFundedRealm = true` whatever the material said, and that latch opens
   `StorageSyncGate.shouldSync()` on its own. Drive pushed its personal realm (ten `401`s on `POST /sync/push` in its
   first minute), the scheduler's registration back-off read that as an unrecognised device, and the banner said
   *This device isn't connected to your account any more*. Control, on the same phone, pushes nothing. Now both
   latches come from the material: with no account the gate is shut and the banner reads *Not syncing. This device
   has no storage plan…*. No push `401` followed in the 9 minutes after the relaunch. Tests:
   `DriveLocalRuntimeTest.aControlWithNoAccount_leavesTheAppsPersonalRealmOffTheRelay`,
   `aControlOnTheRelay_holdsThePersonalPushGateOpen` and `materialWithoutTheState_holdsThePersonalPushGateOpen`.
2. Not chased: three `401`s on `GET /sync/content/{ref}` at Drive's launch, before the share was accepted, and a
   `401` on `POST /sync/changes` as the member was admitted (09:29:55). Neither left anything on screen.
3. Small: once the owner's contact was saved and before access was granted, the owner's share screen listed the
   contact with no state line.

4. Not reproduced: when the share ended with *Holiday* open, the folder emptied but its back button turned grey and
   did nothing; only an edge swipe got out. The second run below did not reproduce it (back worked in the ended
   folder, and in an ordinary folder under the offline banner). Cause unknown.

Not run: the moves into the Trash or into another share.

#### 17.6.1 The member creates an account afterwards (2026-12-09, second run)

Master with the foreground entitlement re-read (§17.5, *iOS route 1*), the same stack, a fresh iPhone simulator as the
member with no account, *Holiday* accepted and added to *Files* (14:36). Then Control → Settings → Storage → sign up
(14:39:20): commerce answered register, verify, mint and token with `200`, and Storage read *Free, 0 B of 5 GB*.
⚠ Harness: a Control launch without the `SIMCTL_CHILD_TENSHU_*` variables reached no local relay (its push drew a
`402` from elsewhere); launch Control with them, as Drive. Typing the invitation through the simulator dropped
characters; pasting it worked.

| Gate clause | Result |
|---|---|
| Drive starts its personal pushes at the next foreground, with no relaunch | ✅ once the realm existed: at 14:46:57 Drive logged *pending-blocks push recovered: queue drained*, its usage reads got `200` and the banner was gone |
| The owner sees the member join | ✅ the owner's row went from *Invited, waiting for them to accept* to *Member*; the share realm went from two devices to three (14:45:58, `POST /sync/realm-member/admit`) |
| PL6: a stopped share ends with the folder open | ✅ stopped at 14:48:08; by 14:50:41 the open folder read *This folder is empty*, and back returned to *Files*, where the placement had gone |

Found, then withdrawn:

5. ✅ **Withdrawn: a harness artefact, not a defect.** This run recorded that Control sent the relay nothing from
   the sign-up (14:39:20) to its relaunch (14:45:58), and that Drive's pushes meanwhile drew `401`s from a realm the
   relay did not have. But the Control that took the sign-up had been started with a plain `simctl launch` and no
   `SIMCTL_CHILD_TENSHU_DEV_RELAY`, so it synced against a relay other than the local one (the harness note above),
   and the relaunch at 14:45:58 was the first Control here to reach the local relay. Re-run the same day on a fresh
   simulator, with Control launched with the variables and signed up while it ran: commerce answered verify, mint
   and token at 15:14:42, and in the same second Control's usage read drew a `401`, the 401 repair created the realm
   (`POST /sync/realm` `201`, 200 ms later) and six `POST /sync/push` followed. The running process registers its
   realm at once. Both sides now say when they wait: `SyncScheduler` logs each change of its personal push
   permission with the clause that holds it (*personal pushes held (storage gate shut, ...)*), and
   `RealmRegistrar.ensureRegistered` logs each new reason it skips genesis (*genesis skipped: already registered
   (latch)* after the repair had set the latch), once per reason rather than per tick.

### 17.7 Android re-run of §17.5's fixes (2026-12-11)

Master at `2c585faf1`, the local stack, two `Medium_Phone` emulators with the image's Tenshu apps removed first (the
image holds Control and Drive with data, so two boots of it are clones with one realm's keys). The owner signed up;
the member never did until the third clause. The owner shared *Trip* (one photo) with the member, who accepted with no
account and added it to *Files*.

| Clause | Result |
|---|---|
| §17.5 (1): accepting with no account says the owner is still waiting | ✅ the acceptance drew three `401`s and no `402`, and was marked: *Shared with me* read *Create a free account so the owner sees that you joined. You can already open this folder, but until then you show as invited.*, with *Open Control*, and the *Files* row *Shared with you. Shows as invited until you create an account*. The share opened at once and listed the owner's photo. The owner read *Invited, waiting for them to accept* |
| §17.5 (2): a member with no account ends a stopped share | ✅ stopped at 15:09:58; the member's standing check at 15:09:59, and by 15:10:28 *Trip* had left its *Files*, with no restart, and *Shared with me* read *Trip is no longer shared with you. Tenshu removed its copy from this device.* On 2026-12-08 it was never ended |
| An account made later sends the held acceptance | ✅ a second share, *Work*, accepted with no account; the account at 15:13:34 created the member's realm in the same second (`POST /sync/realm` `201`, by the 401 repair), both held acceptances went out at 15:13:39 and 15:13:40 (`204`), the owner's *Work* sheet read *Member*, and the member's row *Shared with you* |
| §17.5 (3): with an account, a stop ends with no restart | ✅ stopped at 15:14:47; standing checks at 15:14:48 and 15:14:51, and *Work* left the member's *Files* by 15:15:19, with the same notice. ⚠ The first check came a second after the stop, before the sweep, so this does not exercise §17.3 (3)'s case of a member whose first check comes only after the sweep: the back-off and the kept stop are still proven by their tests alone |

Not reached: §17.1's refusals of a move into the Trash or another share, and of an ended share (an ended share's
placement is deleted with it, as above, so it cannot be moved).

