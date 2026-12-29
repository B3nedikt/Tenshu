# Share lifecycle — live folders, removal, leaving and ending a share (SL)

**Status:** **Decided, built through SL-7** (maintainer decisions 2026-11-23, §12). SL-0 to SL-7 are built (SL-5 as built:
§3.6; SL-6 as built: §6.4; SL-7 as built: §7.5), and so are the final review's fixes (§13). SL-1's relay guard is deployed
since 2026-11-25, and SL-6's and SL-7's relay and commerce since 2026-11-26 (test data only). The final review's fixes are
not deployed; SL-8 is unbuilt. ⚠⚠ Their deploy order: relay, then commerce, then clients (§13.9).
⚠⚠ SL-6's and SL-7's deploy order is relay, then commerce, then clients (§6.4, §7.5). ⚠⚠ SL-7's contested mint stays off
until the SL-7 relay runs (§7.5). ⚠⚠ SL-5's pre-ship production read (§9.4) passed on
2026-11-25 and is re-run at ship. ⚠ SL-3 changed §5.6's manifest address from the
key's generation to the key itself (§5.6). SL-4 needs no relay change, but its deletes only free bytes once that relay
is deployed. ⚠⚠ **Deploy order: the relay before any client
with SL-2** (§5.2). Extends Phase 4 of
[`drive-shared-realm-file-model.md`](drive-shared-realm-file-model.md) and is the "share lifecycle" step of
the build order in [`commerce-billing-plane.md`](commerce-billing-plane.md) §10.2. ⚠ The design sections (§1 to §12)
were written before the code; what the build changed on the wire, in the stores and in the clients is in the as-built
sections (§3.6, §4.7, §5.6, §6.4, §7.5, §13), which win where they disagree.

Read with: [`shared-realm-membership-grant.md`](shared-realm-membership-grant.md) (GR),
[`shared-realm-read-only-members.md`](shared-realm-read-only-members.md) (RO),
[`retention-quota-model.md`](retention-quota-model.md) §3.3b, threat model T-GR-02, T-GR-05 to T-GR-09,
T-CB-14 and T-CB-15, and the content-manifest anchoring proposal (MA, in an open PR when this was written).

Terminology: the invited person is a **member**. This track has **two roles, owner and member**, and a member
is read-only. The app says *People with access*, *Owner* and, once the relay guard is deployed, *Can view*
(§0.1). *Can edit* is not part of this track.

---

## 0. Summary

Sharing a folder today copies it once. Nothing after that first copy reaches a member, nothing can be
deleted from a share, and a removed member's app is never told. This design makes a share live, and gives
it an end.

The design rests on five choices:

1. **Every share is live.** A reconciler on the owner's devices makes the realm follow the personal folder
   (§3). It compares state, so offline devices and conflicting edits converge without an event log.
2. **A delete in a shared realm is an ordinary row write**, not a tombstone (§4). That avoids the missing
   tombstone path, and RO's authored blocks cover it with no extra work.
3. **Only a realm-master signature ends a member's access automatically** (§5). A `401` never deletes
   anything. A hostile relay cannot wipe a member's files.
4. **Stopping a share is one master-signed relay operation.** Access ends at once. The bytes are erased after
   a 7-day hold, and only then is the storage released (§6, §8).
5. **`SharedFile` is not reshaped and no service version moves** (§9). Installed apps keep working, with
   the degraded behaviour listed in §9.2.

### 0.1 The proposed defaults, tested

| Default | Verdict | Why |
|---|---|---|
| The folder stays live for new files, edits and deletes | ✅ **Right, for every share** (decided 2026-11-23) | Production has no realm with member history, so no opt-in or migration is needed. A share created before SL-5 ships becomes live on upgrade (§9.4). Two limits stay: a delete needs proof (§3.3), and deleting the shared folder itself pauses the share instead of emptying it (§3.5). |
| Only the owner writes | ✅ **Right, and enforced on `master`** | A **modified** member could sign up naming the realm id, receive a token bound to it, and write (§1.3). The relay now refuses every write from a member device (§4.4), in production since 2026-11-25. |
| On removal, the app deletes its local copy and says access ended, with no guarantee | ✅ **Right, with one condition** | The trigger must be a master-signed record. A `401` has several causes, including a relay wipe, so deleting on it would hand the relay a remote wipe. A lapsed or closed owner account must never delete a member's copy automatically (§5.3, §7.2). |
| Leave, delete-share and account closure are designed in this pass | ✅ **Right** | They share one mechanism. One simplification: **unshare and delete-share should be a single action, *Stop sharing*** (§6.2), because the realm is a copy of files the owner keeps. |
| App wording: People with access, Owner, Can view | ✅ **Right, with two roles** | Once the guard is deployed the app may show a member as *Can view*, with no per-member role behind it. ⚠ It must not ship in a client before that relay deploy. ⚠ It holds against an **honest relay**: a realm-key holder working with a hostile relay can still forge content until RO-2/RO-3 and manifest anchoring. It also never means "cannot keep a copy", because a member can save files. *Can edit* is not in this track. |

### 0.2 Three defects found while checking the code

- ⚠⚠ **A modified member can write into a share on an enforcing relay** (§1.3). Fixed, and deployed on
  2026-11-25.
- ⚠⚠ **A member invited after any removal cannot see the folder.** A removal rotates the realm key and a
  grant carries only the current key, so everything written earlier is unreadable to them. Measured: the
  new member's listing was empty, while a row written after the rotation arrived (§5.6). Fixed by SL-3 on `master`.
- ⚠ **The repeated `401`s are the removed member's device, and they are not a fixed 13-second poll** (§1.2).
  They are the client's doubling backoff, which settles at one request every 2 minutes **for ever**.

## 1. What the code does today

Read at `b14ba029f`, then rechecked at `53418f24f` after the relay guard and member open-and-save landed.
"Measured" means a throwaway system test against the in-process relay with real crypto, not committed.

### 1.1 Facts the design rests on

| Fact | Where | Consequence |
|---|---|---|
| Sharing mints a **random** `fileId` per file in one walk, with no record of which personal file it came from | `ShareFolderIntoRealmImplementation` | Two owner devices cannot agree on a new file's id. Existing shares have no path map |
| It saved rows first and **discarded** `shareContentToRealm`'s result | same | A failed copy left a row nobody can open (also MA §3.3). Fixed by SL-1 |
| `Placement(sharedRealmId, parentPath, name)` is written for the owner at share time | `TenshuFilesRepository.shareFolder` | The share's source folder is recoverable. It goes stale if that folder moves |
| A same-row save with a new `contentId` reaches a member, **who then reads the new bytes** even when holding the old ones | Measured | An edit needs no new mechanism |
| A rename in place reaches a member | Measured | Same |
| A row saved under a new parent appears there **and stays listed under the old one** | Measured; `SharedFileChildrenMembership` has no removal path | Moves and deletes need a reader change. Old apps show a stale entry |
| Tombstones are stamped with the **personal** owner and drained through the personal relay; a shared realm pulls only `/sync/changes` | `SyncObserver.enqueueTombstone`, `drainPendingTombstones`, `pullSharedRealms` | A shared-realm tombstone never reaches the share (`tech-debt.md`) |
| `SharedFile` emits **no content edges** and `shareContentToRealm` **describes nothing** | `drainSharedRealms`, `SyncObserver.shareContentToRealm` | Shared bytes are never reclaimed |
| The relay's byte drain **stops for the whole owner** while any content has an edge but no description and a stored manifest | `ContentReclaimJob.drain` | Edges without descriptions would stall reclamation for that realm |
| `push-tombstone` and `reap` cleared edges for any admitted device, and `declare` replaces a content's ref set | `SyncRouting`, `ContentRouting` | Closed for member devices by SL-1's guard, once deployed (§4.4) |
| Removal revokes at the relay **first**, then writes the revocation into the realm | `SharedRealmGrantManager.removeMember` | The removed member is cut off before the record could reach them, so **the stream can never tell them** |
| A removed member keeps its runtime, membership row, listing and cached bytes | Measured | §5 |
| `SharedRealmRestorer` rebuilds every realm from its stored membership at startup, on each sync tick and before a read | `SharedRealmRestorer` | Ending access must stop it, or the realm returns one tick after it is unregistered (§5.3) |
| Each per-realm device key is kept at rest, and only "Forget this device" clears it | `SyncManager.realmDeviceKey` | Ending access needs a per-realm removal (§5.3) |
| A grant for a realm with a stored membership is always taken for a re-key | `SharedRealmGrantManager.accept`, `pollPendingGrants` | A removed member invited again never binds the new authority and stays refused (T-GR-05 *Open*, §5.1) |
| Native Drive reads a shared file through a range stream into private `shared-open-*` temp files. Web still calls `readSharedFile` | `FilePreviewViewModel` (was `SharedFileViewModel`), `SharedFileStore` | A member's local plaintext has more than one home (§5.3) |
| A member can *Save a copy*, and *Open in another app* for passive types | `FilePreviewViewModel` (was `SharedFileViewModel`) | Those copies are outside Tenshu and cannot be removed (§5.4) |
| `FileDatabase` has no list or directory delete | `FileDatabase.kt` | Removing a realm's local bytes must walk its rows |
| Control polls grants every 30 s while it runs. A Drive runtime with no Control loop polls only from a sharing screen | `TenshuPendingRequestsRepository`, `SharedScreenViewModel` | A runtime with no Control loop misses acceptances, leave notices and key requests |
| A later personal re-emit or revive writes **new chunks under a fresh CEK** at the same manifest ref | `SyncObserver.emitFileContentNow` | A personal manifest can name chunks a realm copy does not hold (§4.3) |
| A content the relay has freed returns only through `EdgedPush.revive`. A describe or plain push gets `409` | `ContentRouting`, `applyFreedRules` | Restoring a deleted file needs a revive (§4.6) |
| The personal `FreedContentResolver` **deletes the row** when it has no local bytes | `FreedContentResolver.retire` | It must never be reused for a `SharedFile` |
| `deletionPointOf` returns any stored tombstone, with no version comparison, and a recreate does not clear it | `TombstoneRegistry` | A deletion point alone does not prove the current file was deleted (§3.3) |
| `realm_allowance` only grows, and **self-service account deletion removes its rows immediately** | `reserveRealmAllowance`, `eraseAccount` | The account→realm link is gone before any 30-day grace ends (§7.2) |
| An operator's close calls `closeAccount`, which leaves `realm_allowance` alone | `AdminRouting`, `closeAccount` | Closure must read closed accounts too, not only erased ones (§7.2) |
| An account witness is recorded only from a bearer token. Record proofs record none (⚠ `GET /sync/usage` records one since 2026-12-15) | `EntitlementEnforcement`, `reportableQuota` | A witness cannot show that a session-less device is still in use (§7.4) |

### 1.2 Where the repeated 401s come from

**They come from the removed member's device.** In the real two-account run the relay logged:

| Time | Event | Gap |
|---|---|---|
| 10:37:07.675 | `204 POST /sync/realm-member/revoke` | |
| 10:37:08.121 | `401 POST /sync/changes` | 0.4 s after the revoke |
| 10:37:11.143 | `401` | 3.0 s |
| 10:37:15.678 | `401` | 4.5 s |
| 10:37:24.751 | `401` | 9.1 s |
| 10:37:41.440 | `401` | 16.7 s |
| 10:38:13.855 | `401` | 32.4 s |

- The gaps double. This is `RejectionBackoff` (2 s doubling, capped at 120 s) plus tick alignment. "About
  13 seconds" was the mean of those five gaps.
- The relay log names no device, so this was confirmed directly. Reading each scheduler's per-realm backoff
  after a removal showed **the removed member blocked** (window 16 s, then 32 s), and **the owner and a
  remaining member not blocked**.
- An owner device would also have called `/sync/admit-device` to repair itself. None followed the revoke.

⇒ Left alone, each removed device probes once every 2 minutes per realm, indefinitely. Since restart restore
shipped, each probe also posts `/sync/realm-member/admit`, which a revoked authority gets `403` for. The load is
small. The real defect is that the app never learns why.

⚠ It must **stay a `401`**. An installed app applies backoff only to `401`, so answering `403` or `410` here
would turn every old removed device into a poll at full tick cadence.

### 1.3 A modified member could write

⚠⚠ **Closed by SL-1's guard (§4.4), in production since 2026-11-25.**

Commerce takes `ownerId` from the client at sign-in, and a member's device authenticates to the relay **as the
realm**. So a member can sign up naming the realm id, and the token commerce mints passes the relay's owner
check. Tested on an enforcing relay with the real commerce service:

| Step | Result |
|---|---|
| The member pushes a block with no credential | Refused, `402 entitlement_required` |
| The member signs up naming the realm id | Commerce mints a token for it |
| The member pushes the same block with that token | **Accepted** |

The test did not establish whether the owner's device then applied that row: it had not within 15 seconds. The
finding is the relay's acceptance. It lets a member spend relay storage, overwrite a manifest, and, once
edges exist, clear them with a `none` edge. No colluding relay is needed.

## 2. Rules

Each is pinned by a test in §11.

- **R1. The personal folder is the source.** Only owner devices write a share's files. The realm follows.
- **R2. A delete needs proof about the version that was published.** A row missing from a device's personal
  tree proves nothing, because that device may be behind. A deletion point counts only if it is newer than the
  personal version the realm row was published from (§3.3).
- **R3. Content first, then its description, then the row that names it.** A row never points at content not
  yet in the realm.
- **R4. A shared-realm delete is a row write.** It travels on `/sync/push`, so entitlement and RO's author
  check both apply. Shared realms still apply no tombstones (T-GR-08).
- **R5. Only owner devices change a realm.** The relay refuses every data-plane write from a member device,
  whatever credential it presents.
- **R6. Only a master signature removes a member's copy automatically.** Anything else asks the person.
- **R7. No `SharedFile` reshape and no service version bump in this track.** MA's reshape remains the one
  planned crossing (§9.3).

## 3. Live folders

### 3.1 The reconciler

`ShareReconciler` runs in the proxy on any owner device (it holds `OwnedRealmMaster`) for every realm it owns,
with the realm's `Placement` naming the source folder. It is triggered by personal `File` saves and deletes under a shared root, by the sync tick, and by a
completed personal pull. It compares two trees and writes the difference:

```
reconcile(personalFolder, realmFolderId):
  P = personal children by name       // skips trash, dot-segment and provisional rows
  R = live realm children by name     // parentFileId == realmFolderId, deduplicated (§3.4)

  for name in P ∩ R:   update the row if contentId or kind differs; recurse into folders
  for name in P − R:   if it was moved here (§3.2): re-parent the existing row
                       else: copy content (R3), then create the row with a derived id (§3.4)
  for name in R − P:   if its deletion point is newer than its published version (R2): soft-delete (§4.1)
                       else: leave it and mark the folder unresolved
```

- **It runs only after a complete personal pull**, so a move that arrives as a delete and a create across
  two pages is seen as one change. A pull that never completes means deletes wait. That failure is safe.
- **It runs only on the realm's current key.** Peers refuse a block sealed under a retired key after the
  retirement cutoff, and the writer would then believe it had published. Every pass first applies the gate
  `removeMember` already uses (`mustWaitForRotation`, `holdsCurrentKeyGeneration`).
- **It works in bounded batches and resumes.** Observers mark folders dirty, so a single edit does not walk
  the whole share. A full pass runs once per session per realm, at low priority.
- **A web owner session does not reconcile**, because the web runtime has no content-plane write path yet.
- **A share with no `Placement` has no known source** (its mount failed at share time). It shows as paused, like
  a missing root (§3.5).

### 3.2 Identity across renames and moves

A personal `File` is keyed by its path, so a move is a tombstone plus a create. Matching uses, in order:

1. the `MovedFileModification` or `RenamedFileModification` at the new path, whose old path maps to an
   unmatched realm row;
2. for a file, an unmatched realm row with the same `contentId`;
3. otherwise a delete and a create.

Moving a folder re-parents one row, because its children link by `parentFileId`. ⚠ Identity here is best
effort and content is exact. A missed match shows a member a removal and an addition, and loses nothing.

### 3.3 Why absence is not a delete

A device catching up on a large personal history sees a partial tree. A reconciler that treated "not in my
tree" as deleted would **empty the share for every member** from one lagging phone.

A stored deletion point is not enough either. A path deleted months ago and since re-created keeps its old
tombstone, so a device that has not yet received the new file would delete it from the share.

So each publish records a personal row, `SharePublication(realmId, fileId, sourcePath, sourceVersion)`, where
`sourceVersion` is the personal row's HLC (`TombstoneRegistry.versionOf`). It is keyed `"$realmId/$fileId"`,
because a `::` key would route it **into** the share.

- A row is soft-deleted only if `deletionPointOf(sourcePath) > sourceVersion`. That covers a direct tombstone
  and a folder's cascade, and is durable across restarts.
- A row with no `SharePublication` is never deleted. The first pass writes one for every row it matches by
  `(parent, name)`, so a share created before SL-5 needs no separate step.
- A device never republishes a personal version older than the recorded `sourceVersion`.

It costs one small personal row per shared file.

### 3.4 Two owner devices

Both may reconcile at once, so they must produce the same rows.

- A new row's id is derived rather than random:
  `fileId = hex(sha256("tenshu/share/file-id/v1" ‖ LP(realmId) ‖ LP(parentFileId) ‖ LP(name) ‖ LP(contentId or "folder")))`.
  It is hex, so it passes T-GR-09's single-segment rule. Existing random ids are matched by `(parent, name)`
  and never rewritten. ⚠ Since 2026-11-30 `ShareFolderIntoRealm` writes its rows under the same rule
  (`derivedSharedFileId`), so a share's first rows are no longer random either.
- If that id is already live elsewhere (a file moved away, then an identical file added at the old path),
  a counter joins the hash.
- If two live rows still share `(parent, name)`, the lowest `fileId` wins and the other is soft-deleted.
  Every device applies the same rule.
- **Conflicting edits.** The personal realm's LWW picks the winner and the realm follows it. A device holding
  the losing version may publish it briefly, and any device holding the winner corrects it on its next pass.
  The two cannot alternate once the personal rows have converged, and `sourceVersion` stops a stale device
  publishing over a newer one it has already seen recorded.

### 3.5 Behaviour by event

| Event | What happens |
|---|---|
| New file or folder, at any depth | Content copied by ref, then the row is written |
| Edit | New `contentId` copied, then the same row is updated. Old content is reclaimed by §4.3 |
| Rename or move inside the share | Same row, new `name` or `parentFileId` |
| Moved into the share | Published, as a new file |
| Moved out, or to Trash | Soft-deleted. Restoring it revives the same row where the id matches, including after its bytes were freed (§4.6) |
| Deleted | Soft-deleted, with the folder's cascade |
| **The shared folder itself is moved** | `MoveFile` updates the `Placement`. A device that misses this finds the root gone and pauses, as below |
| **The shared folder itself is deleted** | ⚠ **The share pauses.** Nothing is removed from members. The owner is asked to stop sharing or choose the folder again. A move and a delete look alike at the root, and the cost of guessing wrong is every member's copy |
| Owner device offline | Its edits wait in the personal queue. It cannot publish them (their manifest is not on the relay yet), so R3 holds. It reconciles after its next complete pull |
| Upload unfinished | No `contentId` yet, so the file is skipped until it has one |
| `402`, `507` or no commerce session | The row is not written. The share shows "*N* files are waiting" (§8.3) |

⚠ **A live folder publishes whatever lands in it**, including automatic uploads. Sharing a folder that
contains `/Backup`, or sits inside it, needs an explicit warning at share time. `/Trash` is never published.

### 3.6 As built (SL-5, 2026-11-25)

`ShareReconciler` in `:sync-service-proxy`, beside the sync cycle on owner devices, for every owned realm whose
`Placement` names a folder. The web runtime turns it off (`initSyncService(liveFolders = false)`, §3.1). Its guard tests are `ShareReconcilerTest`; the end-to-end run is
`SharedRealmLiveFolderSystemTest`.

- **When it runs.** Only after a complete pull of the realm **and** of the personal realm, each started after the
  previous pass (§3.1). A realm is dirtied by a personal `File` change under its folder, and by any `SharedFile`,
  `SharePublication`, `Placement`, `RealmReclaim` or key change; every realm runs once per process. ⚠ *Changed from
  §3.1:* dirtiness is per realm, not per folder, so a pass walks the whole share. A pass writes at most 200 rows and
  the rest wait for the next cycle.
- **On the current key only.** A device whose current key already has a `RetainedRealmKey` row (behind a rotation)
  writes nothing, and neither does one whose runtime does not yet seal under the current key or open every retired key
  it holds: the gate SL-3's re-seal pass uses (`SyncObserver.sealsUnderCurrentKey`), which covers the moments just after
  this device finished an abandoned rotation and, on iOS route 1, before another app's rotation reached this process.
  ⚠ *Changed from §3.1:* it does not call `mustWaitForRotation`, which can itself rotate; the reconciler only reads.
- **Matching (§3.2).** In order: the row whose `SharePublication` names the path; the live row of the same name and
  kind in the matched folder (this is how a share made before SL-5 is **adopted**: matched, published, never
  duplicated; ⚠ an unpublished row that differs from this device's tree and that another device wrote is adopted only
  once it stayed the same across a later complete pull, since it may be a newer write whose publication is on its way); for a file whose publication's source is gone, the row of the same `contentId` (a move); for a folder,
  the row of the same name. ⚠ *Changed from §3.2:* the `Moved`/`RenamedFileModification` records are not used: they
  are keyed by a timestamp, with no index by path. A renamed folder is therefore a removal and an addition of the
  folder, while every file inside keeps its row, matched by content. New rows take §3.4's derived id
  (`ShareReconciler.derivedFileId`).
- **`SharePublication` carries two more fields than §3.3 drew** (`identity-service`, a new personal type, no bump):
  - `rowVersion`, the realm row's version right after the write it describes. ⚠⚠ This is SL-5's entry precondition 1
    (§10.2). A device that has pulled another owner device's newer realm write (a restore, a delete, a rename) but not
    yet its personal cause would otherwise undo it from its stale personal tree, and the sweep would then free bytes
    a member still opens. So a row is changed only while it is no newer than its publication's `rowVersion`, or its
    newest write is this device's own (`SharePublications.explains`). Publications merge by the **highest**
    `rowVersion`, so the publication follows the realm row's own last-writer-wins winner.
  - `edged`, whether that write pushed a content edge (SL-4's residual, §10.2): a row written while its device still
    read the realm as `OFF` is described and re-emitted once the realm reclaims. An adopted row is recorded as unedged,
    since nothing says the write that made it pushed an edge.
- **Every write re-checks the row's version** against the one the pass planned from, right before it saves, so an
  ingest landing mid-pass (a content copy suspends) is never overwritten. A delete checks its whole subtree.
- **Delete (§3.3).** Only a published row whose source is gone from the tree (or replaced there by the other kind),
  where the latest deletion point of the source path or of any folder above it is newer than the publication's
  `sourceVersion`. ⚠⚠ Up to the top, not up to the shared folder's current path: a publication names the path the file had
  when it was published, so a file deleted around a rename of its folder would otherwise stay with members. **Restore**: a deleted row comes back only when the personal version is newer
  than the one its delete recorded. A **twin** (§3.4), a row left at the name and folder another kept row ends up at,
  is soft-deleted, ⚠⚠ chosen by the rows alone (the lower id wins whatever a device's publications say), only if it is
  published and explained like any other delete, and, where rows push edges, only once the kept row's edge went out.
- **Edit.** The new content is placed into the realm and, past `OFF`, described, before the row names it (R3). A copy
  or describe that fails holds the row and the realm stays dirty; nothing is dropped.
- **Pause (§3.5).** No `Placement`, the folder missing or not a folder, the folder under Trash, no root row in the
  realm, or **a different folder at that path** (the share's root publication records the folder's `CreatedAt`, which a
  move keeps and a new folder does not share; for a folder with no `CreatedAt`, a delete of its path since the share was
  published from it): the pass writes nothing. A read that fails is tried again, never taken
  for "gone". ⚠ The pause is silent so far: the owner is not yet asked to stop sharing or choose
  the folder again (§10.2). `MoveFile` rewrites the owner's `Placement` when the shared folder, or a folder above it,
  moves, except into Trash, which pauses.
- **The two passes that re-emit rows** (SL-4's backfill, SL-3's re-seal) now go through the same guard. The backfill's
  `WRITING` step re-reads each row right before it re-saves it and describes every content it re-emits (SL-4's
  residual for a row saved after the scan). The re-seal skips a row whose version moved since its walk read it, and
  the pass then stays open. Both carry the row's publication forward to the new write, so other owner devices read
  the re-emit as explained.
  ⚠⚠ *Not* "re-emit at the row's own version", the other option §10.2 named: a block's HLC names the device that
  wrote it (`HlcDivergenceTracker`, and RO-2's author check), and the re-seal must rise above the retired key's window
  (§5.6). What is left is in §10.2.
- **Consent at share time (T-SR-05).** *Manage access* says, before the first share and while it lasts, that files
  added later are shared too and that changes and deletes reach everyone with access. A folder that is, holds, or sits
  inside `/Backup` adds that photos backed up later are shared too. Android, desktop, iOS and web.
- A crash between a row write and its publication heals on the next pass: a matched row whose newest write is this
  device's own, and newer than its publication, gets its publication written again.
- `SharedRealmFiles.remove` has no other caller than the reconciler and the debug receiver, which stays for device
  checks. ⚠ A delete through the receiver is not published, so the reconciler leaves the row deleted (it reads its own
  write as explained, and the personal file brings no news); re-adding the file brings it back.

## 4. Deletes and reclaiming content

### 4.1 A delete is a row

A soft delete re-saves the row with `parentFileId = ".removed"`. Its `contentId` is cleared to `""` once the
realm's reclaim marker is `COMPLETE` (§4.3). Until then the row **keeps** its `contentId`, so its edge stands.

- `.removed` cannot collide with a real id, since ids are never dot-prefixed.
- It wins or loses by ordinary LWW, so **delete against edit needs no special case**: the reconciler rewrites
  whichever row the personal state says should exist.
- Readers filter on the row's **current** parent, which also fixes the stale listing after a move (§1.1).
- It uses no new field, so no version moves.

| Option | Why not |
|---|---|
| Per-realm tombstone path (`tech-debt.md`) | Any key holder can mint a valid tombstone (T-GR-08), so members could delete files until RO-3, and RO D4 would need extending to tombstones |
| A new `SharedFileRemoved` type | Works, but cannot clear the edge on the file's own holder, and adds a second row to keep in step |
| **A row write (chosen)** | Covered by entitlement now and by RO D4 later ("a shared-realm delete reaches peers as a sync block") |

⚠ The row keeps its name, so an old app's stale entry stays readable as a name. Its bytes go (§4.3).

### 4.2 Realm content edges

`SharedFile` starts emitting the edge `(holder, SharedFile.DATA_PROPERTY_ID, contentId | none)` on every
push. The relay already stores and orders these through `EdgedPush`.

⚠ `edgesOf` reads a value property and `contentId` is a field, so this needs a field-backed
`ContentReferencing` binding. It must not change the composite's positional shape. If
`SchemaShapeBaselineEnforcementTest` says it did, R7 has failed and the change must stop.

Every content copied into a realm is also **described** (`/sync/content/declare`) before its row is pushed
(R3), from the refs the owner device just copied. An edge with no description stalls the drain (§1.1). MA §4's
standing rule holds: a device describes only refs it emitted itself.

### 4.3 How bytes are freed

A soft delete or an edit moves the last edge to `none`. The relay's existing sweep then frees the content
**15 to 20 minutes** later, and held bytes stop counting against the quota. No new relay job is needed.

⚠⚠ **A realm turns reclamation on all at once, or not at all.** Edges are counted per holder. If a realm holds
the same content under one row with an edge and one legacy row without, removing the first frees bytes the
second still needs. A synced personal row, `RealmReclaim(realmId, state)`, drives it:

1. **Scan.** An owner device checks that every live leaf has a personal source. If any does not, the realm stays
   at `OFF`: it emits no edges and frees nothing until that leaf is gone. *Stop sharing* still frees it all.
   ⚠ It must not push an edge for such a leaf. An undescribed edge pauses the drain while queued bytes go
   uncharged, which would be free unlimited storage.
2. **Describe.** For each leaf, compare the realm's manifest with the personal one. If their chunk lists match,
   describe that list. If not, a later personal re-emit changed the chunks: **copy the personal chunks into the
   realm first**, then write its manifest and describe that set. Never describe a list the realm may not hold,
   and never describe from the realm's manifest alone, which a member and the relay could have forged (MA §4).
3. **Edges.** Set `WRITING` and push each leaf's edge.
4. **Complete.** Set `COMPLETE`. Any owner device then re-emits `.removed` rows with `contentId = ""`, which is
   the first moment an edge can drop to `none`. A device that has not yet seen the marker keeps `contentId`, so
   a stale device cannot free a twin's bytes.

### 4.4 The guard that ships first (deployed 2026-11-25)

The relay refuses these from a member device (`MembershipRegistry.isMemberDevice`), **whatever credential it
presents** (`refuseMemberWrite`, threat model T-GR-10):

- `POST /sync/push` and `POST /sync/push/probe`
- `PUT /sync/content/{ref}`, `POST /sync/content/declare` and `POST /sync/content/reap`
- `POST /sync/grant/{address}`, and the `/share` create, chunk and revoke routes
- `POST /sync/push-tombstone`. ⚠⚠ A member's tombstone is **never stored**: its target and HLC are the sender's
  choice, so a stored one would clear an edge or make the GC sweep drop the body of any row in the realm. At
  protocol 1, a `Device` tombstone naming the pusher with no cascade still retires that device. At protocol 2 a
  member uses `/sync/device-access/revoke`.

⚠ **It must be `402`**, because an installed app's realm drain stops its pass on `402` and `401`. A `403` would
retry every queued block on every tick.

An honest member holds no realm record, so an enforcing relay already answers its writes with `402`, and the
guard changes nothing for it. The owner writes every `Member` row (RO D7). This is the write half of RO D3 with no
per-member role, because every member is read-only.

⚠⚠ Deployed 2026-11-25, before any client release that relies on it (§12, item 11).

### 4.5 A lapsed owner

⚠ A soft delete is a push, so **an owner whose share has lapsed (`402`) cannot delete a single file from it**.
Accepted, because *Stop sharing* is master-signed and needs
no entitlement (§6.2), so an owner can always end exposure. The app must say this when a delete is waiting.

### 4.6 Restoring content the relay already freed

An owner can delete a file, wait 20 minutes, then restore it, revert an edit, or add identical content. The
relay then answers `409 content_freed`, and the shared drain has no handling for it.

- `shareContentToRealm` returns the refs it copied, and the row's push carries them as `EdgedPush.revive`. The
  `PUT`s take those refs out of the free queue, which is the condition `applyFreedRules` checks.
- The shared drain handles `409` by re-copying from the personal manifest and retrying with the revive.
- ⚠⚠ **It never reuses `FreedContentResolver`.** An owner has no bytes at the shared path, so that resolver
  would reach `NoLocalBytes` and delete the row.
- If the personal content is gone too, the block is dropped and the row is left as it was.

### 4.7 As built (SL-4, 2026-11-24)

- **Soft delete** is `SharedRealmFiles.remove` in `:sync-service-proxy`: the row and every row under it move to
  `SharedFile.REMOVED_PARENT`. Owner devices only. Its one caller until SL-5 is a debug-only Control receiver
  (`RemoveSharedFileReceiver`), because the reconciler is SL-5. `restore` is SL-5's other half: it copies the content
  first (R3), then rewrites the same row.
- **Readers** filter on the current parent in `ListSharedFolderImplementation`, and again in Drive's
  `browseSharedFolder`, because a new Drive can run against an older Control. `SharedRealmEnder` also walks the
  sentinel parent, so a removal deletes deleted rows too.
- ⚠ **The edge is not a schema binding** (§4.2 asked for a field-backed `ContentReferencing` one). Whether a shared
  file pushes an edge depends on its realm's marker, which no declaration can express, so `SharedFileContentEdges`
  answers for `SharedFile` before the schema is asked, both for the edge set and for refusing a task lane.
  `SharedFile`'s composite is untouched (R7). A lane is refused only while the edge is non-empty.
- **The marker** is `RealmReclaim(realmId, state)` in `:identity-service`, synced and merged by maximum
  (`RealmReclaimMerger`); `RealmReclaims.advance` never writes a lower state. New type only, so no version moves; the
  shape baseline pins it.
- **A fresh share starts `COMPLETE`**: `ShareFolderIntoRealm` describes every copy (`copyContentToRealm`), and
  `admitRealmRows` turns reclamation on when every copy was described and the realm is **fresh**: owned here, holding
  no row, and pulled completely at least once (a device catching up also holds no row). A share into any other realm
  leaves the marker to the backfill.
- ⚠⚠ **An `OFF` realm describes nothing** except inside the backfill, which scans every source first and then
  describes and turns edges on in one pass. Described content with no edge is the population a relay's first armed
  sweep seeds onto the clock (`ContentFreeing.seedClockOnce`), so a realm left `OFF` with descriptions would lose live
  files T after a relay is first armed. ⚠ In a realm past `OFF`, a copy whose describe failed fails the
  share, because its row would push an edge with no description.
- **The backfill** runs beside the tick on owner devices, an `OFF` realm at most every 10 minutes, and only once a
  complete pull of the realm has started since that process first looked at it: "every row" is read from this
  device's store, and a device still catching up would miss some. `WRITING` re-emits every **live** row naming
  content and moves to `COMPLETE` only once the realm's outbound queue is **empty**, so a lapsed share (`402`) stays at
  `WRITING`, where deletes keep their content. ⚠⚠ A live row is re-emitted only if a member on the current key can open
  its manifest (SL-3's rule, §5.6), so rows SL-3's re-seal holds back stay unsent, and the realm stays at `WRITING`
  until they can be opened.
- ⚠⚠ **A deleted row is never written again** (a design change from §4.1, which cleared its `contentId`). Re-saved
  after a rotation it would go out under the new key and hand its name to everyone invited since. At `COMPLETE` the
  relay drops its edges instead (`/sync/content/reap`), under its current name and every pre-rotation one, because a
  rotation renames every holder at the relay. Again on each interval, because another owner device may have deleted
  a row before it saw the marker. A row deleted once the realm is `COMPLETE` still writes `contentId = ""` in the
  delete itself. ⚠⚠ Deleted rows only: a live row's old name may be its content's only edge.
- ⚠⚠ **The reap is stamped with the deleted row's own version** (its latest write's HLC), never the reaping device's
  clock: every device sends the same `(holder, T)`, and a restore of the row is necessarily above it, so a reap can
  never drop a restored row's edge. ⚠ Not while the realm's queue holds anything (the delete, or a twin's push, may not
  have landed; a lapsed share answers pushes with `402` but not a reap).
- ⚠ A deleted row is neither described nor re-emitted by the backfill, and a leaf no member on the current key can
  open is not deleted at all (`remove` skips it): either write would send a name to members invited since a rotation.
- ⚠⚠ **A pass describes in one request** (`describeAllInRealm`): the backfill places every content first and then
  describes them together, and every share describes all its copies together in `admitRealmRows` once every copy
  landed, so a share that aborts on a later copy leaves no description with no edge, which nothing would sweep. A failure then
  leaves an `OFF` realm with no description at all, except past `ContentBlobStore.MAX_DESCRIBE_BATCH`, where the
  store splits the request and an earlier batch can land.
- ⚠ A missing original manifest is one the relay **answered** is absent (`hasChunk == false`); a failed read fails the
  step rather than re-sealing the original under the current key (§5.6), and a key-scoped copy whose read failed fails
  the describe rather than leaving it out of the set.
- **One copy path** (`SyncObserver.placeInRealm`) serves the share, the backfill's describe and the revive, and keeps
  SL-3's write-once original manifest (§5.6). Its refs name every chunk, the original and every key-scoped copy
  present, so a describe frees all of them with the content. Once SL-3's pass is recorded under the current key, an
  owner device describes every live content again, so the copies the pass wrote join their descriptions.
  ⚠ A realm manifest the relay lost is written again from the personal source when the backfill or a revive reaches
  that content: a repair, and harmless to members on an older key, who could not read the lost blob either.
- **Revive**: `drainSharedRealms` pushes through `pushEdged`; on `content_freed` it re-copies each freed content
  from the personal manifest and pushes once more with the refs as the revive. With no personal source the block is
  dropped and the row is left as it was. The relay's sweep, describe and revive were already per owner, so **the relay
  needed no change**.

## 5. Removing a member

### 5.1 How their app learns

A new additive relay route returns the records that are already master-signed:

```
POST /sync/realm-member/standing   { realmId, memberAuthorityPublicKey }
→ { masterPublicKey?, revocation?, realmDeletion?, erasesAt?, erased: bool }
```

It needs no authentication because the signatures are the credential. It reveals nothing a realm member
cannot already read in the realm's records, and the caller must know both the realm id and the authority key.
⚠⚠ *As built (SL-2):* the authority key is **required** (`400` without it), and the realm's master key comes back
**only together with a revocation of that authority**. `erased` is always `false` until SL-6 decides who may learn it.
Otherwise the route would tell anyone holding a realm id whether the realm exists or was erased.
⚠⚠ *As built (SL-6, §6.4):* the request may name the realm's `masterPublicKey` instead of, or beside, an authority key
(`400` only when both are absent). A stop record (`realmDeletion`, `erasesAt`, `erased`) is served only to a caller naming
the master key or an authority with member history in the realm, never a cancelled one; the master key comes back with
it. `cancelledThrough` goes only to a caller that named the master key.

The member's device verifies locally:

1. `ownerIdForMasterPublicKey(masterPublicKey) == realmId`, so the key is the realm's own;
2. the master signature over `MembershipRevocation.message(...)` (or `RealmDeletion`, §6.2);
3. the revocation names **this device's current** A26, read **after a complete personal pull**. A genuine
   revocation of an earlier grant must not end a later re-invitation, and a device that has been offline may
   still hold the old A26 while another of the member's devices has already re-joined. ⚠ No pull is waited for on
   a device whose personal realm never reached the relay: it has no other device (`drive-shared-placements.md` §17.5).
4. a `RealmDeletion` is **no older than this device's current capability** (`deletedAt >= issuedAt`, as built). One from
   before a cancelled stop must not end a later re-invitation (§6.2). ⚠ A capability stamped in the very millisecond of a
   stop counts as before it, as the relay's `/admit` refuses one issued at or before a cancelled stop; owner devices sign
   every grant past the newest stop they know (§6.4), so only an owner device that had not heard of the stop stamps one.

⚠⚠ **A re-invitation must not be read as a re-key.** A grant that ships an A26 private key other than the stored
one is held out of sight until the signed record decides, because it is one of two things:

- **The stored A26 was revoked:** it is a re-invitation. Access ends (§5.3), the grant becomes the normal consent
  card, and accepting binds under a **new** per-realm device key, because the relay ties a device id to the authority
  that admitted it.
- **It was not:** it is the leftover of a double grant, which the one-slot mailbox can deliver after the member joined.
  It is dropped. ⚠ Reading it as a new join would show a card for a folder they are in, and rebind them under an
  authority the owner's roster does not list.

⚠⚠ **A removal also revokes every other key still awaiting the removed person's acceptance**: a member invited again,
or the second grant of an invitee whose first is cancelled. The person is the member row's contact fingerprint, or for
an invitee who never accepted, their own wait's. Left valid, such a key could be accepted later, and the app's own check
compares times two owner devices stamped, which skewed clocks can get wrong. Another person's invitation stays.
⚠ These go **first**, and a refused one fails the removal before anything else is signed, so a retry starts clean.
⚠⚠ **Only on that evidence.** A key with no wait and no member row on the removing device may be another member whose
row it has not pulled yet (rows sync in the shared realm, waits in the owner's personal one), and revoking them would
delete their copy. So a double grant's leftover with no wait left stays valid (§10.2).
Each is best effort, and the next removal tries a failed one again.

### 5.2 When it asks

On a `401` from a shared realm with no master key, at the existing backoff's cadence and at most once an
hour once it has an answer. The answers mean:

| Answer | Action |
|---|---|
| Valid signed revocation or deletion | End access (§5.3) |
| Nothing | Keep everything. Show "Can't reach this folder right now". The re-admission that already follows a `401` repairs a device a relay wipe left unregistered |
| `realmErased: true` (unsigned; SL-7 as built, §7.5. `erased` itself is only ever true beside a signed deletion) | §7.2: keep the copy, say it is unavailable, offer *Remove from this device* |
| Route absent (old relay), or any failure | **Unknown**: keep everything, and keep a second grant out of sight. ⚠⚠ Never "Nothing": that answer drops a second grant as a leftover, and a genuine re-invitation after a removal is exactly such a grant. **So the relay deploys before any client with SL-2.** Until it does, a re-invitation stays hidden rather than lost |
| Forged or wrong signature | As "Nothing", counted in `EnvelopeRejections` |

⚠ A relay can withhold the record. The member then keeps a stale folder and receives nothing new. That is
availability, which a relay controls anyway.

### 5.3 What the app does

In order, under the grant-operations lock, and idempotent so a crash resumes it at the next start:

1. Save an `EndedShare(realmId, name, reason, endedAt, endedAuthority, revokedAt, learnedFromRecord, cleanedUp,
   dismissed)` row. It is the journal and the notice, and it is
   **device-local**, because each device deletes its own copy. ⚠⚠ From here
   `SharedRealmRestorer`, `SharedRealmJoinObserver` and `MemberSelfBindObserver` skip the realm, or the restorer
   would register it again on the next tick. Accepting a new invitation retires the notice, but the row is never
   deleted: it keeps the revocation time that rejects a grant signed before the removal.
2. `RealmRegistry.unregister(realmId)`. **Polling stops here.** Clear the realm's backoff entry and the
   in-memory guards in `MemberSelfBindObserver` and `SharedRealmJoinObserver`, or a later re-invitation in
   the same session would never bind.
3. Drop the realm's outbound queue, and remove its stored per-realm device key. `SyncManager` needs a per-realm
   removal for this.
4. Walk the realm's rows from `ROOT_PARENT` (and `.removed`, once SL-4 adds such rows). Delete each file's bytes at
   `/.shared/<realmId>/<fileId>`, then each row, then the realm's whole byte directory, so a partial download or a
   file whose row never arrived leaves no plaintext (`FileDatabase.deleteTree`).
5. Delete the personal rows: `SharedRealmMembership`, `MemberAuthorityKey`, `RetainedRealmKey`,
   `RealmGrantor`, `Placement`, **locally, with no tombstones**. ⚠⚠ *Changed in SL-2 review, against the first
   draft of this step:* these rows are keyed by realm id alone, so a tombstone stamped after another of the member's
   devices accepted a re-invitation would delete that invitation, and no pull ordering on the emitting device rules
   it out. Tombstones are not needed: the revocation refuses **every** device admitted under that authority, so each
   gets its own `401`, reads the record and ends itself. Cost: an offline device learns only when it next connects,
   which it had to do to receive a tombstone too.

⚠ iOS route 1 runs one runtime per app over one store. Each tick, a process drops any realm it still has registered
whose end another app's process recorded in that store, and deletes its byte directory again.

⚠ An in-flight download must not write bytes back after step 4. `FileContentManifestApplier` re-checks that
the realm is still registered before it promotes a file, and an open range stream ends.

**Drive's own temp files.** Native Drive keeps decrypted bytes in private `shared-open-*` files, which the proxy
cannot reach. When Drive sees an `EndedShare`, it closes that realm's open viewer and deletes every temp file of that
realm, whatever its age. The directory name carries a hash of the realm id, so a viewer killed a minute ago is found.

Control's own **verified copies** (`drive-streaming-preview.md` §3.6: a file a member streamed whole, kept so it opens
offline) and their `.tenshu-verified` records live in that same byte directory, so step 4 removes them. ⚠⚠ A local
stream stops on the realm's end count like a relay stream, and a realm that is no longer registered never serves its
copy, so the window between step 2 and step 4 shows nothing.

⚠ A file the member kept with *Save a copy* or handed to another app is **outside Tenshu and is not touched**.

### 5.4 What it shows

- **Member:** the folder leaves *Shared with me*. A notice reads: *"You no longer have access to Trip. Tenshu
  removed its copy from this device. Files you saved elsewhere aren't affected."* It never says the files are
  gone everywhere.
- **Owner, before confirming:** the dialog that shipped says files already on their devices *"stay there,
  because Tenshu can't delete them"*. ⚠ SL-2 makes that untrue for an honest app, so it changes on Android,
  desktop and iOS to: *"They won't be able to get anything more from this folder. Tenshu removes its copy when
  their app next connects, but they may have kept files they saved."* That is the honest limit (T-SR-05).

### 5.5 Offline and old apps

| Case | Result |
|---|---|
| Member offline at removal | Learns at next connection. The record stays at the relay |
| Member never reconnects | Keeps its copy. No system can prevent this |
| Member on an installed app | Keeps listing and cached bytes; polls once per 2 minutes per device. Updating the app fixes it on first `401` |
| Modified app | Ignores all of this and keeps what it has |

### 5.6 Rotation must re-seal the live folder

Before SL-3, a member invited after a rotation held only `Kr′` and could open no earlier row or manifest (§0.2).
Handing them the retired keys would expose the realm's whole history, including deleted names.

Instead, after a rotation an owner device **re-emits every live `SharedFile` row and writes a second copy of
each live manifest under `Kr′`**, at a **key-scoped** ref:
`keyScopedManifestRefOf(contentId, keyTag) = blob-sha256("tenshu/share/manifest/v1" ‖ LP(contentId) ‖ LP(keyTag))`,
with `keyTag = sha256(LP("tenshu/share/manifest-key/v1") ‖ LP(sharedIdentityKey))` of the key the copy is sealed under
(`ContentManifestRef.kt`).

⚠⚠ *Changed in SL-3, against this section's first draft:* the ref was scoped by the key's **generation number** and a
reader tried "the ref for its current generation, then the original". That cannot work for a member. A member's device
records no generation for the keys it has retired (`RetainedRealmKey` and `SharedRealmMembership` have no such field),
and the one generation it does know (`RealmGrantor.lastKeyGeneration`) is a separate row that syncs on its own. So a
member who joined at generation 1 and adopted `Kr2` before the owner finished the generation-2 pass found no copy at
generation 2 and could not open the original, sealed under the `Kr0` it never held. It lost every pre-rotation file
until the pass finished, although the generation-1 copy it could open was there. Recording the generation would reshape
`RetainedRealmKey`, which §9.1 and R7 rule out. Scoping by the key needs no new state: a reader names a copy for every
key it holds.

- ⚠⚠ **The original manifest is written once.** Re-key delivery is best effort, so a remaining member may
  not hold `Kr′` yet, or ever if their contact is not grantable. They keep reading through the original. The pass never
  writes it, and since the SL-3 review neither does `shareContentToRealm`: content already in the realm is shared again
  without touching it, gets a key-scoped copy if it opens only under an older key, and fails the share if it opens under
  no key this device holds (a device behind a rotation). SL-4 keeps the rule in its one copy path (`placeInRealm`,
  §4.7): when a personal re-emit changed the chunks, the original is rewritten only if it is under the current key;
  under a retired key the new set's manifest goes to the current key's key-scoped ref instead.
- A reader tries **the original first**, then the key-scoped copy for each key it holds, newest first
  (`SyncProcessor.fetchContentManifest`). Original-first means an unrotated realm, and every content written since the
  last rotation, costs no extra request. Each copy is opened under its own key only and must name the content it was
  asked for (`ifManifestOf`). The order is a cost choice, not a security one: which blob a hostile relay serves is its
  choice either way (T-R-09).
- The realm's **own** chunks are reused, so nothing is re-uploaded. The copy re-wraps their CEK. Cost: one small blob
  per live file per rotation. Since SL-4 each copy present joins its content's description, and an owner device
  re-describes every live content once the pass is recorded, so a copy is freed with its content (§4.7). ⚠ A realm
  still `OFF` describes nothing, so its copies stay undescribed, and the operator reclaim job must never run on a
  shared realm (`how-to/relay-content-reclaim.md` says so): it would delete the copies, and the pass, already recorded,
  would not write them again.
- It is resumable. A personal `RealmRewrap(realmId, keyId, keyGeneration)` row records the key a pass **finished**
  under. Any owner device that holds the realm's current key and finds no row naming it runs the pass again, so a pass
  one device began, or a rotation made by an app without SL-3, is finished by another. A copy already present is not
  written twice. The pass runs from the grant poll (every 30 s while the sync cycle runs), on the current key only
  (the gate `removeMember` uses), only once the realm's runtime seals under that key, and only after a complete pull of
  the realm that started once the pass was owed, and again before each later attempt. A pass whose emitter does not drain
  in time is not recorded. Nor is one over no rows, or one on a device whose runtime cannot open every retired key it
  holds (a keyring fixed before a `RetainedRealmKey` arrived): either would be a pass over part of the tree.
- ⚠⚠ A pass that cannot finish runs again on every poll. Each runtime remembers the rows it already re-sent under the
  key, so a repeat touches only what is still missing, rather than re-sending the share to every device every 30 s
  while holding the grant lock. The memory is per process: a restart re-sends each row once more.
- ⚠ The pass re-saves each row as this device holds it, at a fresh HLC. A change another owner device pushes after that
  pull and before this pass re-saves the row loses to the stale copy by LWW. Before SL-5 an owner changes an existing
  row only by SL-4's soft delete, so that is the exposure: a delete made during another owner device's pass can come
  back. SL-5's reconciler then deletes it again from the personal state.
- A leaf whose original cannot be fetched or opened is skipped, **and so is its row** (R3): a new member does not see a
  file it cannot open. The pass is then not recorded, and the next poll tries again.
- The new manifest is built from the realm's own manifest, because that is what names the realm's chunks. It
  carries the unanchored-manifest residual until MA.
- Live rows only: the walk starts at the realm root and keeps a child only when the row's own parent is the folder walked
  from. A row soft-deleted out of the tree (SL-4) or moved away stays in its old parent's children array, so without that
  check it would be re-emitted, and a later member would learn its name.
- It raises every live row above the retired key's window, which also stops a removed member backdating an
  overwrite of a live file.
- ⚠ A pass walks the whole share in one poll. That is fine for the shares that exist; a very large share holds the grant
  lock for one request per file.

## 6. Leaving and ending a share

### 6.1 A member leaves

1. Confirm: *"Leave Trip? It will be removed from your devices. You'd need a new invitation to get it back."*
2. Sign a leave notice with A26 (`tenshu-member-leave-v1`) and seal it to the owner, at a per-realm address
   (HKDF info `tenshu/grant/leave/v1`). It is queued durably **before** A26 is deleted.
3. Self-revoke each device at the relay through the existing `POST /sync/device-access/revoke` (`self`).
4. Run §5.3 with `reason = LEFT`. Their other devices end on their own `401`, since §5.3 emits no tombstones.

On the owner's next poll, the notice is checked against the A26 on the roster and runs the ordinary
`removeMember`, which rotates the key. ⚠ Until then the leaver's copy of `Kr` still decrypts new content if
a relay serves it. The self-revocation means an honest relay will not. This needs a grant poll on every owner
runtime. Control has one, and SL-1 adds it to runtimes without. `RealmRegistry.grantOps` already keeps two pollers
from racing the destructive mailbox pickup.

### 6.2 The owner stops sharing

**One action, *Stop sharing*, replaces both "unshare" and "delete-share".** Removing everyone while keeping
the realm stores a second copy nobody can read. The owner's personal files are never touched.

1. Confirm, naming how many people lose access.
2. Sign `RealmDeletion(realmId, deletedAt)` with the realm master under its own domain tag,
   `tenshu-realm-delete-v1` (the T-GR-07 rule).
3. `POST /sync/realm/delete`, with no JWT and no live entitlement: the signature is the authority. The relay
   checks it against the stored `masterPublicKey` and requires **evidence that this is a share** (below).
4. **At once:** the relay stores the record, purges every member device, and refuses further writes and member
   admissions to the realm. A write gets `402 realm_stopped`, which an installed drain stops on.
5. Each owner device saves an `EndedShare` with `reason = STOPPED` and the signed record, unregisters the realm, and
   **keeps its key custody rows** (below).
6. **After a 7-day hold:** a relay job runs `AccountErasure.eraseOwner`, and the record stays.
7. Once `standing` reports `erased: true`, an owner device deletes the custody rows with emitted tombstones.
8. Storage is released once the erasure has run (§8.2).
9. Members get a `401`, read the signed record from `standing`, and run §5.3 with `reason = STOPPED`.

⚠⚠ **Why the evidence and the hold.** The relay does not know which realms are shared, and a personal realm has
a master key too. Without them, one signed request from a stolen recovery phrase would erase a **personal** realm
at once, for good, past every closure brake. So the relay requires one of:

- `hasMemberHistory(realmId)`, or
- a commerce-signed `tenshu.drive.shared` record for this realm. Its signature is checked and its expiry is not,
  so a lapsed share can still be stopped.

A realm with neither gets `403 not_a_share`. A share that never had a member and never wrote under enforcement
holds nothing worth erasing. Someone holding A1 could manufacture this evidence, and could already delete the
realm's content file by file. The hold is what they cannot skip: a master-signed
`RealmDeletionCancel` (`tenshu-realm-delete-cancel-v1`) stops the erasure within it.

**Key custody through the hold.** ⚠⚠ The realm master key is random and lives only in `OwnedRealmMaster`, so the
recovery phrase cannot regenerate it. Deleting that row at stop would make the cancel impossible after a restart.

- **During the hold** each owner device keeps `OwnedRealmMaster`, its `SharedRealmMembership` (the wrapped `Kr`),
  `RetainedRealmKey`, `RealmKeyGeneration`, `GrantedMembership`, `Entitlement` and `Placement`. While the
  `EndedShare` exists they are inert: the restorer, the join observers, allowance renewal and every grant operation
  skip the realm. ⚠ `ownerMasterKeyPair` would otherwise re-register it as a side effect.
- **After the hold** the first owner device to see `erased: true` deletes those rows, and tombstones remove them from
  the owner's other devices. **The master key is then gone for good, and nothing needs it:** the erasure is final,
  `erased_realm` blocks re-creation, and the allowance release reuses the record already signed. An offline device
  deletes its copy when it next syncs.
- **Noticing a stop it did not start.** Each owner device asks `standing` once per session and once a day for each
  realm it owns, and on `402 realm_stopped`. It shows *Stopped, undo until 30 November* for the rest of the hold.

**Undo** signs `RealmDeletionCancel(realmId, deletedAt)` with the retained key.

- It names the exact deletion. The relay stops the erasure and records that `deletedAt`, then refuses that record or
  any older one. ⚠⚠ Otherwise anyone could undo the cancel by re-posting the deletion, which `standing` serves.
- **Previous members stay out.** The relay refuses any capability issued at or before `deletedAt`. Before the realm
  takes a write, the owner device signs a revocation for every authority in the realm's records and rotates `Kr`,
  re-keying nobody. Each person must be invited again.

- It needs the relay to answer. Offline, the app says so and keeps a durable retry; it does not show the
  share as ended until the relay confirms.
- Re-posting the live record changes nothing, and `erased_realm` blocks re-creation afterwards.
- `hasMemberHistory` does not block this. It guards closures, whose evidence is weaker (§7).
- ⚠⚠ **F1 must revisit this.** Once the realm can hold the only copy, *Stop sharing* would destroy the
  owner's files. F1 owes a step that brings them home first.

New relay state: `realm_end_record(realm_id, master_public_key, deleted_at, signature)`, kept with
`erased_realm` in `AccountErasure.KEPT_TABLES`. It holds no personal data and no content.

### 6.4 As built (SL-6, 2026-11-25)

**The records** (`services/sync/sync-service-common/.../RealmEnd.kt`): `RealmDeletion(realmId, deletedAt)` and
`RealmDeletionCancel(realmId, deletedAt)` signed by the realm master, and `MemberLeave(realmId, A26pub, leftAt)` signed
by A26, each its own length-prefixed tag (T-GR-07). The leave notice travels sealed to the owner at
`deriveLeaveAddress` (HKDF info `tenshu/grant/leave/v1`, owner first, as for acceptances).

**Relay** (`RealmEnds`, `RealmEndRouting`, wire spec in `sync-relay-api.md`):
- `POST /sync/realm/delete`: `202 {state, deletedAt, erasesAt}` while held, `200` once erased, `409 cancelled` with
  `cancelledThrough`, `409 stale_stop` with `floor`, `403 not_a_share`, `403 personal_realm`, `401` for a bad
  signature, `404` for an unknown realm.
- ⚠⚠ *Changed from §6.2 (independent review, 2026-11-25):* with an A29 issuer configured, the share evidence is **only**
  commerce's shared-folder record. Member history is not evidence there, because the master can mint it (a revocation
  needs only its signature), and a phrase thief could otherwise revoke a random key on a **personal** realm and stop it.
  The relay also refuses any realm an account's bearer token was presented for (`personal_realm`), and commerce issues
  no shared-folder record for a realm id that is an account's own. Member history stays the evidence on a dev relay with
  no issuer key.
- ⚠⚠ The relay records the capability time each member was admitted under and refuses a stop that is not newer
  (`stale_stop`): a member ends only on a deletion newer than its capability, and the signing device's clock or view can
  be behind. The client signs again past the floor. ⚠⚠ An admission with no capability on record (made by a relay
  image older than migration v3, before it or during a rollback) counts as issued at the relay's clock, pinned at the
  first stop that reads it (Codex); never as "no floor". ⚠ A legacy grant from a device whose clock ran ahead of the
  relay's by more than the grant's age can still out-date that floor: the member then keeps its copy (access already
  ended at the relay). ⚠⚠ A stop's floor read and its hold, and `/admit`'s capability record and last hold check, run
  under one per-realm lock (`RealmEnds.admitting`, Codex): otherwise an admission could slip its capability in after
  the floor read and pass its check before the hold, leaving a hold older than a capability in effect. ⚠ Re-posting during a
  hold returns the **first** stop unchanged, even with a newer `deletedAt`: a client takes `deletedAt` from the answer.
- `POST /sync/realm/delete/cancel`: `200` for the exact deletion held (idempotent), `410` once erased, `404`/`409`
  otherwise. ⚠ *Since the final review (§13.2, §13.6):* the `200` says `cancelledNow` (whether this request lifted the
  hold), and both routes answer `erased` for a held stop whose realm a closure erased.
- While held, every write made **as the realm** answers `402 realm_stopped` (owner devices too), and `/admit` answers
  `403`. After a cancel `/admit` refuses a capability issued at or before `cancelledThrough`. Reads are not refused, and a
  grant drop made under a personal login is not either.
- `realm_end_record` (relay migration v3) is kept by erasure with `erased_realm`. The hold sweep erases through
  `AccountErasure.eraseOwner`. Config `REALM_STOP_HOLD_MS` (7 days) and `REALM_STOP_SWEEP_INTERVAL_MS` (10 minutes).
- Admission rows are **kept** at a stop, so `standing` can still answer by authority; the devices are purged.
  ⚠⚠ A re-post of a held stop runs the purge again, and nothing else does: an owner device that learns of a hold from
  `standing` posts it again on every check of the hold, every 2 minutes until the relay answers it (Codex). Otherwise a
  first post that recorded the hold and then failed mid-purge with a 5xx, before the client could hand commerce its
  release mark, would leave a missed member device reading until the erasure.

**Commerce:** `POST /commerce/entitlement/realm/release` (no session: the signature is the authority) answers `200`,
`202`, `409`, `403 not_releasable`, `429` or `502` after asking the relay (rate-limited per caller IP), and a sweep (`ACCOUNT_CLOSURE_SWEEP_MINUTES`) asks
again for every pending release. ⚠⚠ The relay is asked **before** anything is stored: any fresh keypair signs a valid
deletion of its own made-up realm, so a request is kept only for a hold the relay confirmed (`202`) or an outage, and a
terminal `400`/`401`/`403` stores nothing and drops a kept mark (from the Codex review). A `404` is never final (a
rolled-back relay or a wrong URL answers it): a fresh request gets `502` and is not stored, so the client asks again, and
the sweep keeps a mark it already holds, a `200` frees only when its body
says `erased` for that stop, and a mark is cleared only for its own stop and never replaced by an older one
(independent review). A client takes commerce's `403` as final. `realm_release` and `released_realm` (commerce migration v3) hold no account id; the release deletes the
`realm_allowance` row in the same transaction. A renewal of a released realm answers `410 realm_released`.

**Clients:**
- ⚠ *Changed from §6.2 step 5:* the owner's state is **not** an `EndedShare`. It is a synced personal `RealmStop(realmId,
  deletedAt, signature, erasesAt, state)` (`holding → cancelling → restoring → cancelled`, or `erased → released`), merged
  by the newer stop and then the later step (`RealmStopMerger`). Synced, so every owner device stops treating the realm
  as live without waiting for its own `standing` check; the relay stays the truth. A member's notice is an `EndedShare`
  with `reason = stopped` (or `left`), and `revokedAt` holds the deletion's time, so a grant signed before the stop is a
  leftover.
- `RealmRegistry.isEnded` covers a stopped realm, so the restorer and both join observers leave it alone;
  `ownerMasterKeyPair` refuses it (every grant operation), and `SharedRealmEntitlements` renews nothing for it.
  ⚠⚠ Also while `restoring`: only `restoreAfterCancel` passes then (Codex). A removal mid-restore would rotate and
  re-key the old roster with capabilities newer than the cancelled stop, letting them back in before the restore revokes them.
- ⚠⚠ A stop another owner device made arrives as its synced `RealmStop` row, possibly while this device's runtime for the
  realm is up. Every sync cycle takes down a registered realm whose row is inert (not `restoring`, which re-registers it),
  and so does the `standing` check that finds nothing new (Codex): the restorer and the join observers only keep a
  stopped realm from coming up.
- ⚠⚠ A grant signs its capability at `max(now, newest stop of the realm this device knows + 1)`: after an undo the relay
  refuses any capability at or before the cancelled stop, and a stop from a fast clock would otherwise block invitations.
- ⚠⚠ An owner device never acts on the relay's unsigned word: a stop no newer than one it cancelled is nothing new, and
  `erased` counts only once posting its own signed deletion gets the stop route's `erased` answer for it.
- ⚠⚠ A stop is signed at `max(now, newest capability this device knows + 1, last stop + 1)`. Rule 4 of §5.1 ends a
  member only on a deletion newer than its capability, so an owner device whose clock is behind the granting one would
  otherwise sign a stop every member ignores. Found by the system test, whose clocks differ the same way.
- A share whose only invitees never accepted has no member history: the stop first revokes their waiting keys, which
  ends the exposure their grants carry and is the evidence the relay asks for.
- Each owner device asks `standing` once per session and once a day for each realm it owns, and on `402 realm_stopped`.
  ⚠ Nothing is restored on the relay's word alone: a cancel another device made reaches this one as its synced row.
- ⚠⚠ *Changed by the final review (§13.2):* only the device that chose *Undo* sends the cancel, and only the one whose
  cancel lifted the hold (`cancelledNow`) restores; another owner device takes a step over only after it stood still.
- Undo: `cancelling` is the durable retry. Once the relay confirms, `restoring` re-registers the realm, revokes every
  authority its records name and rotates (`restoreAfterCancel`), and only then is it `cancelled`. A crash between resumes.
- The release is handed to commerce at the stop (best effort), so commerce's own sweep finishes it once the relay erases.
  ⚠ A stop past its hold is asked about every 2 minutes until the relay reports the erasure, not on the daily schedule:
  the custody rows and the reserved allowance last until an owner device hears of it.
- ⚠⚠ Every owner device deletes its **own** copy: a row that reaches one already `released`, or `erased` with the master
  already tombstoned, is still finished there once per process (Codex), or that device would keep the realm's rows
  and files for good.
- After the erasure the first owner device to see it releases the allowance, deletes the realm's own rows locally, and
  deletes the custody rows **with** tombstones: the membership, retained keys, roster rows, waits, `Entitlement`,
  `Placement`, `RealmReclaim` and `RealmRewrap`, and `OwnedRealmMaster` last. ⚠⚠ `OwnedRealmMaster` stays until
  commerce confirms the release, retried every 2 minutes: the release names the master **public** key, which nothing
  else holds. A device with no commerce client deletes it at once. `RealmKeyGeneration` and `RealmKeyDelivery` rows
  have no relation to walk and stay; they hold key ids and times, no key.
- Leave: the notice is queued (`OutboundLeave`, synced, kept once delivered so the member's other devices show their
  end as a leave), the device revokes its own access with the `self` form of `/sync/device-access/revoke`, and the
  cleanup runs with `reason = left`. The owner's poll picks up a notice for each member and invitee it knows, records a
  verified one (`ReceivedLeave`) before the pickup is lost, and runs `removeMember`.
- The UI: *Leave* on a folder in *Shared with me*; *Stop sharing* on the folder's Share screen, naming how many people
  lose access; *Sharing stopped, undo until …* with *Undo* in its place. Android, desktop and iOS. ⚠ Not on the web.

### 6.3 Summary

| Action | Who | Authority | Key rotation | Realm erased | Member's copy |
|---|---|---|---|---|---|
| Remove member | Owner | Master-signed revocation | Yes | No | Deleted by their app |
| Leave | Member | A26 notice + device self-revoke | Yes, on owner's next poll | No | Deleted by their app |
| Stop sharing | Owner | Master-signed deletion | Not needed | After a 7-day hold | Deleted by their apps |
| Owner's account closes | Commerce | §7 | No | After grace | **Asks first** |

## 7. Account closure

### 7.1 A member closes their account

Commerce does not know which realms a member belongs to, and must not (T-GR-05). So:

- Closing from the app runs *Leave* for each membership, best effort.
- Closing from the web cannot. The member stays listed until the owner removes them, and their devices go
  quiet. The shared realm is untouched, since it is not theirs.

*As built (SL-7, 2026-11-26).* Control's deletion flow (`AccountDeletionViewModel`) calls `TenshuJoinedFolderLeaver`,
which reads `getSharedRealmMemberships` and runs `leaveSharedRealm` for each realm whose role is `member`, one at a time.
⚠⚠ **It runs right after commerce confirms the deletion, never before it**, although this section's first draft said
"first". Leave removes the folder's copy from the device, so leaving first would cost a user who mistyped the code and
then gave up their shared folders, for a deletion that never happened. Leaving afterwards still reaches the owner: the
leave notice's drop needs a live relay credential, and the device's cached token (72 h) or synced entitlement record
outlives the commerce session it came from. Only `Deleted` triggers it: `SignedOut` (a dead session, the answer a lost
confirm also gets) is not proof the account went. A folder that cannot be left does not stop the rest or undo the
deletion; the done step then says that some folders may still list the user, and a membership list that could not be read
says so instead (never "nothing was joined"). ⚠ The pass is `NonCancellable` and the screen holds Back while busy: past
the confirm the account is gone, and popping the screen must not abandon the folders half-left. Owned folders are skipped,
because their end is §7.2's. The explanation step now says what happens to folders shared with the user and by them.

### 7.2 An owner closes their account

T-CB-15 refuses to erase any realm that has had members, because commerce takes `ownerId` on the client's
word and a member authenticates as the realm. That rule stays for that evidence.

⭐ **A shared realm has better evidence.** `realm_allowance` exists only because someone proved control of
the realm's **master key** to commerce (`RealmAllowanceProof`). A stranger cannot create that row, and a
member holds no master key.

1. Commerce stores the proof on the `realm_allowance` row (master public key, signature, its signed fields,
   and the session hash in place of the token). Rows gain it at their next renewal.
2. The closure sweep reads **both** kinds of closure:
   - an operator's close leaves the row in `realm_allowance`, held by a closed account, and a reopen simply
     ends that;
   - ⚠⚠ **`eraseAccount` must move each row to `realm_closure_due(realm_id, proof, closed_at)` in the same
     transaction**, with no account id. Today it deletes the row, which would lose the realm before the grace
     period ends. This keeps the A30 link out of what survives.
3. Past the 30-day grace, commerce posts a closure record with `scope = shared_realm` and the proof.
4. The relay verifies the master signature against the realm's stored key, and only then bypasses
   `hasMemberHistory`. ⇒ **Nothing erases a shared realm without a master signature.**
5. If any account proves the master key during the grace, `reserveRealmAllowance` clears the due row and the
   share carries on. That is the owner's way back.
6. A realm with no stored proof is **kept**, as today.

**During the grace** the share takes no new writes once its record lapses (at most 7 days) and stays readable.
Commerce's re-posted record is cached by the relay and returned by `standing`, so members see *"This folder
will stop being available on 12 March."* The client verifies it against the A29 trust anchor. If the account
reopens, the record simply expires.

**After erasure** the member's app holds no master signature, so under R6 it **does not auto-delete**. It says
*"Trip is no longer available"* and offers *Remove from this device*. A false "erased" from a relay therefore
destroys nothing.

### 7.3 Closure paths

| Who closes | Evidence | Outcome |
|---|---|---|
| Owner, realm has `realm_allowance` with proof | Master signature | Erased after 30 days unless reclaimed |
| Owner, realm has no proof (never wrote under enforcement) | None | Kept (T-CB-15 residual 4 narrows to this) |
| Stranger naming a realm | `account_owner` claim only | Cannot erase |
| Member | Authenticates as the realm, holds no master key | Cannot erase |
| Owner stopped sharing first | `RealmDeletion` | Already gone |

### 7.4 Closing T-CB-15 residual 2: a stranger's open account blocks an erasure

`closedAccountsWithOwners` mints nothing while **any** open account is bound to the same `ownerId`, and
anyone can create such a binding. This affects personal realms, because a shared realm's erasure now rests on
the master proof.

**Fix: let the relay judge the rival claim.**

1. Commerce also mints when an open account shares the `ownerId`, marking the record `contested` and adding
   `heldUntil = min(closedAt + 90 d, the newest open claim's boundAt + 30 d)`. ⚠ *Superseded (decision 12.13):*
   `heldUntil = closedAt + 30 d`, the ordinary grace. No later claim extends it.
2. The relay keeps one new per-owner value, `latest_credential_issued_at`: the highest issue time (token `iat` or
   record `validFrom`) of any valid credential presented **by an admitted device of that realm**, on a write or
   on `GET /sync/usage`.
3. A contested closure is **held while `latest_credential_issued_at > closedAt`**. Commerce issues nothing to a
   closed account, so a credential issued after the closure proves an open account is really in use on this
   realm's devices. Both timestamps come from commerce's clock, so relay skew does not matter.
4. A stranger cannot raise that value, because presenting a credential as the realm needs an admitted device.
   The real owner raises it by using the app, including a session-less paired device on a synced record.
5. Otherwise the erasure waits only until `heldUntil`. The cap stops a stranger extending it by opening new
   accounts. *(As built: `heldUntil` is the grace's own end, decision 12.13, so there is nothing to extend.)*

⚠⚠ **Deploy order.** A relay without this rule ignores unknown claims and would erase on such a record. The
new mint stays behind a commerce flag, off until the relay is deployed.

⚠ Residual: an owner who signs in on a new account, but whose devices present no credential issued after the
closure for 90 days (as built: within the 30-day grace, decision 12.13), loses that realm. They had closed the original account, and this is the price of a stranger
not being able to hold data for ever.

### 7.5 As built (SL-7, 2026-11-26)

**The record** (`platform/core-common/.../EntitlementToken.kt`). The closure record gains three optional claims: `scope`
(`shared_realm`, absent for an account's own realm), the realm master's proof (`mpk`, `psig`, `psh`, `pbytes`, `piat`:
the public key, the signature and the four signed fields, the session as its hash, `RealmMasterProof`), and `held`
(`heldUntil`, seconds; set exactly on a **contested** record). `RealmAllowanceProof.messageForSessionHash` rebuilds the
signed bytes from the stored hash. ⚠⚠ A relay older than SL-7 ignores all three: a shared-realm record carries no
`wit`, so such a relay answers `not_witnessed` and keeps the realm, but a contested record erases there like any
closure (below).

**Commerce** (migration v4, additive):
- `realm_allowance` gains five nullable proof columns. A **granted** reservation stores the proof it was made on, so
  rows gain it at their next renewal; a call with no proof keeps the last one. ⚠ The token is never stored, only its
  hash, as in the signed message.
- ⚠⚠ `eraseAccount` moves each row that holds a proof to `realm_closure_due(realm_id, proof…, closed_at)` in the
  erasure's own transaction (the account's tombstone, its sessions and the move commit or fail together), keeping an earlier close's time, and deletes the rest. The due table has no account column (pinned by
  `theDueTableHoldsNoAccountId`), and its `closed_at` is rounded **up to the day** (UTC): to the millisecond it would join
  the row back to the pseudonymous account row. The grace runs from it, so an erasure comes up to a day later.
- ⚠⚠ `eraseAccount` takes each moved realm's own lock first, in the order a reservation takes them (realm, then
  account): otherwise a reclaim could commit between the move and the delete, leaving a due row beside a live allowance.
  `sharedRealmClosures` deletes any due row whose realm has an allowance row (the allowance decides). ⚠ That is also the
  **rollback case**: the SL-6 commerce image's reservation does not clear due rows, so a deletion under SL-7, a rollback,
  a reclaim and a roll-forward leave a stale due row, which the first SL-7 sweep now drops instead of erasing on it.
- The sweep (`AccountClosureMinter.mintAll`) mints three kinds of record: an account's own realm (unchanged), a
  **contested** one (below), and one per shared realm from `sharedRealmClosures()`: a row held by a closed account (an
  operator's close; a reopen ends it) and every due row (a self-service deletion), never a released realm and never a
  row with no proof. ⚠⚠ A shared-realm record lives **two sweep intervals** (2 h in production), not the 72 h of a
  personal one, so a record outlives a reclaim or a reopen only briefly. It carries a second record, `notice`, with
  `scope = shared_realm_notice`, the same realm and closure time and **no proof**: that is what members are shown,
  because `standing` is unauthenticated and posting the actionable record after the owner came back would erase the
  share (independent review). Nothing erases on a notice: the relay refuses its scope, and an older relay finds no
  witness on it.
- ⚠⚠ The sweep re-checks each shared realm right before posting it (`isSharedRealmClosureDue`): it mints everything
  first, and a reclaim that committed since must not be posted. ⚠⚠ The re-check, the post (bounded at 30 s) and, on a
  `200 reclaimed`, the release all run holding the realm's allowance lock (`holdingRealmAllowance`, a session advisory
  lock on the same key a reservation takes, with the release on that same connection so it cannot deadlock): a reclaim
  lands before the re-check or waits for the relay's answer and then finds the realm released, never in between
  (Codex).
- A **granted** `reserveRealmAllowance` deletes the realm's due row: the master key's holder is back. ⚠ A refused one
  (`shared_limit_reached`) leaves the erasure due (§10.2).
- A `200` whose body says `reclaimed` for a shared-realm record runs `completeRealmRelease`: the allowance row and the
  due row go, `released_realm` refuses the realm for good, and it is no longer minted. Any other reply frees nothing.
- **Contested** (§7.4): behind `ACCOUNT_CLOSURE_CONTESTED_MINT` (default `false`), a closed account whose owner an open
  account is also live-bound to gets a record with its witness and `heldUntil = closedAt + 30 d` (decision 12.13: the
  ordinary grace, never extended by a later binding). With the flag off such an owner gets no record, as before.

**Relay** (migration v4, additive: `owner_credential_issued(owner_id, latest_issued_at)`):
- ⚠⚠ Claims are read **by key** (`EntitlementToken.kt`'s flat-object parser): `scope`, `held` and `mpk` decide
  erasure, and the substring reader before took `"sub":"held"` for a hold. A duplicated or nested claim reads as no
  record.
- A scoped record is decided by its own evidence and never by the personal rules (`AccountClosureReclaimer`): an unknown
  `scope` keeps the realm; for `shared_realm` the proof must name **and** verify against the realm's **stored** master
  key, for this realm id, and the realm must have no account witness (a personal realm writes with a token; the rule
  *Stop sharing* uses). Only then is `hasMemberHistory` passed over. Every refusal answers `202 no_master_proof`.
- **Contested**: past grace, held while `latest_credential_issued_at` is more than a minute after `closedAt` (a token
  minted in the closing second must not hold it for good), else until
  `heldUntil`, answering `202 contested_held` (`heldUntil` null while a newer credential holds it). Then the ordinary
  brakes apply, the witness included. ⚠⚠ *Since 2026-12-15* the newer credential holds an **uncontested** personal
  record the same way: the returning owner's old closure becomes one as soon as their new account is bound elsewhere
  (threat model T-CB-15).
- `latest_credential_issued_at` is raised by a valid credential naming the owner, presented by a device authenticated
  as that owner: a token's `iat` on a write (gated or not) and on `GET /sync/usage`, and a signed record's `validFrom`
  on a write and on usage (the session-less paired device). ⚠⚠ Never by a member device of a shared realm, a blinded
  token, a credential naming another owner, or a call with no authenticated device. Only ever raised; erased with the
  owner. ⚠⚠ *Since 2026-12-15* a token on `/sync/usage` also records its account witness, which only a write did before:
  raising the issue time alone holds the older closures and leaves the newer account's own unwitnessed, so a realm whose
  accounts are all closed would be kept for ever. Never from a member device, whose token would mark the share personal.
- `standing` (`SharedRealmClosureNotices`): the **notice** carried by the newest shared-realm record whose proof the
  relay verified (itself verified, of that realm and closure time, with the notice scope) is kept **in memory** while
  it is valid, and served as `accountClosure` (with `closureErasesAt = closedAt + grace` and the realm's
  `masterPublicKey`) to a caller naming the master key or a **current** member authority. ⚠ *Narrowed by the final
  review (§13.10):* not to a revoked one, as a stop record is. `realmErased` (unsigned) says `erased_realm` holds the realm, and only to a caller naming the master key.
- ⚠ No `RELAY_PROTOCOL_VERSION` bump: new optional claims an older relay ignores, new optional response fields, and new
  `202` bodies on a route commerce already treats as "re-post later".

**Clients** (no synced row, no service version moved; `SchemaShapeBaseline` gains the four lines of the new
`ShareAvailability` composite):
- `MemberStanding.verifiedClosure` accepts only a members' **notice** (`scope = shared_realm_notice`, never the
  actionable record) that verifies under a trusted commerce A29 key
  (every trusted publisher but `tenshu.dev`, so a build-configured issuer counts while in force), is unexpired and names
  this realm. The date shown is the relay's `closureErasesAt` when it is not before
  `closedAt`, else `closedAt` plus 30 days.
- `ShareAvailabilityTracker` (in memory): each realm this device is a **member** of, never an owned one, is asked about
  once per session and once a day from the background grant poll, and the answer `SharedRealmEnder.assess` gets after a
  `401` feeds it too. *Closing* needs a verified record; *Unavailable* comes only from `realmErased`. ⚠⚠ Nothing deletes
  on either (R6).
- Ops `GetShareAvailability` and `RemoveUnavailableShare` (in `sync-service`, which holds the ender). The removal runs the
  ordinary member cleanup with `EndedShare.Reason.UNAVAILABLE`, its journal already dismissed so no "removed" notice
  shows, and is refused unless the tracker says *Unavailable* and the realm is held as a member with no
  `OwnedRealmMaster`. On an older Control the read fails and no notice shows; a failed read never clears a shown state.
- Drive on Android, desktop and iOS, English and German: a closing folder in *Shared with me* says *"This folder will
  stop being available on {date}."*; an unavailable one says *"{name} is no longer available"* with *Remove from this
  device* behind a confirmation. ⚠ Not on the web.

**Privacy notice** (decision 12.5): `web/apex/support-pages/privacy.ts` now says, in German, English and French, that
shared folders are erased with a closed account unless taken back first, that people shared with are told when, and
that copies they already opened stay on their devices until they remove them.

**Deploy order.** ⚠⚠ Relay, then commerce with `ACCOUNT_CLOSURE_CONTESTED_MINT=false`, then clients; turn the flag on
only once no relay older than SL-7 can receive a record (a relay rollback needs the flag off first). Both migrations
are additive, so the SL-6 images (`e8e3178a`) still start on the migrated databases; rolled back, commerce's old
`eraseAccount` deletes allowance rows again (a deletion made then is kept for ever, as before SL-7), and the old relay
keeps a shared-realm record's realm and leaves an erased owner's `owner_credential_issued` row until an SL-7 relay
handles that owner's next closure post.

## 8. Storage

### 8.1 How `realm_allowance` moves

| Event | Relay bytes | `realm_allowance` |
|---|---|---|
| Share created | None yet | 256 MiB at first write |
| Files added or edited | Grow | Grows on `507`, up to the hidden total |
| Edit | Old content freed in 15–20 min | Unchanged |
| File deleted | Freed in 15–20 min | **Unchanged** (reusable by this share) |
| Member removed or leaves | Unchanged | Unchanged |
| Stop sharing | Erased after the 7-day hold | **Released** once erased, and the realm can never reserve again |
| Plan downgraded | Unchanged | As built: shares over the total stop renewing |
| Owner closes account | Erased after grace | Self-service deletion: moved to `realm_closure_due`. Operator close: stays, held by the closed account. Gone, and `released_realm`, once the relay reports it erased (§7.5) |
| Another account proves the master key | Unchanged | Moves to that account |

### 8.2 It releases only on proven erasure

⚠⚠ **A client-reported shrink would be free unlimited storage.** The relay enforces quota only on writes, so
an owner could fill share A, report it as small, use the freed allowance to fill share B, and repeat.

So an allowance is a **high-water mark** until the realm is erased. To release:

1. The client sends the signed `RealmDeletion` to `POST /commerce/entitlement/realm/release`.
2. Commerce verifies the signature, marks the row as releasing, and re-posts the record to the relay's
   `/sync/realm/delete`, which is idempotent. It answers `202` during the hold, `200` once erased, and `409` if the
   owner cancelled, which clears the mark. Commerce's closure sweep repeats the post.
3. On `200` it deletes the row and writes `released_realm(realm_id)`, which holds no account id.
4. `reserveRealmAllowance` refuses a realm in `released_realm`. Otherwise one renewal from an owner device that
   has not yet heard about the deletion would permanently reserve storage for an erased realm.

So a client cannot release without the bytes really being gone. Commerce learns nothing new: it already knows
this account's realms and sizes in steps.

Cost: a share that held 40 GiB and now holds 5 keeps reserving 40 GiB of the hidden total until it is stopped.
A relay-attested usage figure could shrink it later and is not needed yet.

### 8.3 What the owner sees

Past the hidden total, or with no session, the reconciler stops at the first refused file. *People with access*
shows *"3 files aren't shared yet"* with the reason. Today this failure has no message at all (§10 of the
billing doc). The hidden total itself stays unadvertised.

## 9. Compatibility and migration

### 9.1 What changes on the wire

| Surface | Change | Version |
|---|---|---|
| `SharedFile` | **None** (a sentinel parent and an empty `contentId` are existing values) | None |
| New personal types: `EndedShare`, `RealmRewrap`, `RealmReclaim`, `SharePublication` | Additive; the baseline classes them `Unpinned` | **No bump.** Regenerate `SchemaShapeBaseline` |
| Relay: `/standing`, `/sync/realm/delete`, its cancel, `realm_end_record`, `latest_credential_issued_at` | Additive routes and state | **No `RELAY_PROTOCOL_VERSION` bump** (`RelayProtocol.kt`: additive routes need none). SL-6: relay schema 2 → 3, additive |
| New personal types: `RealmStop`, `OutboundLeave`, `ReceivedLeave` (SL-6) | Additive | **No bump.** Pinned in `SchemaShapeBaseline` |
| Relay: member guard (§4.4) | Refuses what no honest client sends, with the code it already handles | None |
| Key-scoped manifests (§5.6) | Extra blobs, read only by new clients. Their hash input's prefix joins `DERIVED_REF_DOMAINS` | None. ⚠ The prefix stops an upload of the public hash input from freezing a copy's address (409 to the owner). Only a key holder can compute that input, and with SL-1's guard only owner devices can write, so on an old relay the exposure is a current member blocking a later member from opening a file. It ships in the same relay deploy as SL-1's guard, which already precedes clients: **the deploy order does not change** |
| Closure record | New optional claims, behind a flag (§7.4) | Relay first |
| Commerce | `realm_allowance.proof`, `realm_closure_due`, `released_realm`, `/release` | Its own migration. SL-6: `realm_release` and `released_realm`, commerce schema 2 → 3 |

⚠ An older device drops a new personal type as unparseable and its cursor moves past it, so it never sees that
row after updating. Each type is safe when absent: no `SharePublication` means no delete, and no `RealmReclaim`
means edges stay. Owner devices re-emit `RealmReclaim` once per session, as
`MembershipRecords.reEmit` does. ⚠ *As built (SL-3):* `RealmRewrap` is not re-emitted. A device without it runs the pass
again, which writes no copy twice and re-sends the rows.

**Deploy order: relay, then commerce, then clients.**

### 9.2 Old and new apps in one realm

| Scenario | Result |
|---|---|
| Old member, file added | ✅ Appears |
| Old member, edit or rename | ✅ Works (measured) |
| Old member, move | ⚠ Listed in both folders |
| Old member, delete | ⚠ Name stays listed. Opening it gives no new bytes, and a cached copy stays |
| Old member, removed | ⚠ Keeps listing and cache; one request per 2 min |
| Old member, share stopped | ⚠ Same |
| Old member invited after a removal | ⚠ Still sees nothing until the app is updated, because it reads only the original manifest |
| Old remaining member after a removal | ✅ Reads everything through the original, which the pass never writes. The re-emitted rows are sealed under `Kr′`, so until it adopts `Kr′` it ignores them and keeps the rows it has (tested with a member that never gets `Kr′`) |
| Old **owner** device rotates (removes a member) | It re-seals nothing. A new owner device finds no `RealmRewrap` for the key and runs the pass (tested) |
| Removed member invited again, on an old app | ⚠ Stays refused until the app is updated (§5.1). It fails closed |
| Old **owner** device beside a new one | Does not reconcile, which is harmless. Its uploads are picked up by the new device |
| Only old owner devices | Nothing reconciles until one of them updates. The share then catches up |
| Old owner device after *Stop sharing* | Polls and fails to re-admit, within the 2-minute backoff |
| New member, old relay | `standing` is absent: treated as **Unknown** (§5.2), never "Nothing". Nothing is deleted, and a second grant stays out of sight |
| ⚠⚠ **New Drive on an old Control** (Android, desktop) | No version moves, so the session is admitted, and a missing op or relation would render as an **empty screen**. Every new read and action is an op that fails with the typed `UnsupportedOperationError`, which Drive turns into the existing "update Control" route (ADR 0025). It never renders as "no ended shares" or "not live" |

### 9.3 Relation to RO and MA

- **RO-1's per-member role is not needed in this track.** Every member is read-only and §4.4 enforces it with no
  role on the capability. RO-1's role, its `EDITOR` path and its protocol bump are built only if *Can edit* is
  ever offered.
- **RO-2/RO-3 are still needed** against a hostile relay. They sign the reconciler's rows like any write, and soft
  deletes need no special handling (D4). With owner-only writers, a valid author is an owner-device delegation.
- ⚠⚠ **One part of RO-1 moves to RO-2:** MA §3.4's time bound. A removed **owner device** still needs one, or a
  device catching up would refuse every row it ever wrote. A member needs none, because no member credential
  ever authorises a write.
- **MA-1** adds `contentHash` and `contentSize` to `SharedFile`. The reconciler fills them from the personal
  row, and a soft delete clears them. That reshape remains **the** planned file-service bump, so users cross
  one fence. R3 also gives MA the ordering it asks for in §3.3.
- ⚠ The soft-delete row is authored like any other, so the same bound applies to it.

### 9.4 Existing shares

**Every share is live, including one created before SL-5 ships** (decided 2026-11-23). There is no opt-in, no
snapshot state and no adoption step. The first reconciler pass treats an existing share like any other.

Evidence read from production on 2026-11-23: `member_admission` and `member_revocation` hold zero realms, and
`realm_allowance` is empty.

⚠⚠ **The assumption:** a share created before SL-5 ships becomes live on upgrade, so files added to its folder
since the first copy reach its members on the first pass. That is acceptable only while no real member exists.

**Pre-ship check for SL-5:** read `member_admission` and `member_revocation` in production, read-only. **If any
realm has member history, stop and ask the maintainer** before releasing it.
*Checked 2026-11-25* (read-only, by the coordinating session): `member_admission` 0 rows, `member_revocation` 0 rows,
`grant_mailbox` 0 rows (`admission_revocation`'s 6 rows are A33 device revocations, not membership). ⚠ Re-check at ship.

The share dialog says *"Files you add later are shared too."* Removal, leave, *Stop sharing*, §4's backfill and
§5.6's repair apply to every share.

## 10. Security

### 10.1 What a modified client can still do

| Actor | Can | Cannot |
|---|---|---|
| Removed member | Keep everything already fetched; read pre-rotation ciphertext if a relay serves it | Read anything sealed under `Kr′`; end anyone else's access |
| Current member, after SL-1 and before RO-3 | With a colluding relay, inject rows under `Kr` | Through an honest relay, with any credential: write rows, put content, clear edges, free or describe content |
| Member with a colluding relay | Withhold, roll back, or forge a manifest (T-R-09) | Forge a revocation, a deletion or a re-key |
| Hostile relay | Withhold the end record; show a false "unavailable" | **Delete a member's copy** (R6); forge an end record |
| Stranger | Open an account naming a realm | Erase it; write to it; hold its erasure past the cap (§7.4); ⚠⚠ freeze a share's renewals or its owner's way back by binding an account to its id (§13.1) |
| Holder of a realm's master key | Stop a share, or start the 7-day erasure of a realm by manufacturing share evidence | Skip the hold (§6.2) |
| Owner device | Everything, by accepted design (T-GR-08) | |

### 10.2 Residuals

- **A person invited later can read the names of files deleted since the last rotation**, because they pull
  the log under the current key. Rotating at invite time would close it. Recommended as a follow-up once §5.6
  exists (§12, item 8).
- A removed member colluding with the relay can backdate a row inside the retired key's window, which can
  resurrect a soft-deleted row, until RO-3.
- A leaver's key stays useful with a colluding relay until the owner's next poll (§6.1).
- A removed member's device keeps a copy if it never reconnects or is modified. This is stated in the UI and
  never presented as a guarantee.
- **SL-2: a `SharedFile` row whose parent row never arrived keeps its name and metadata** after a removal, because the
  cleanup walks from `ROOT_PARENT` and the store has no prefix scan. Its bytes still go, with the realm's whole byte
  directory. Cost: a folder or file name can stay in the local store of a removed member's device, unreadable by the
  app, until a data reset. Fix: a per-realm query on the `SharedFile` relation.
- **SL-2: a double grant's leftover key stays valid at the relay** once no wait names its person. An honest app drops
  it on a device that holds the journal, but a device set up after the removal (or a modified app) can accept it and be
  admitted. Cost: that device lists and opens what the member already had; it gets no key newer than the removal's
  rotation, so it reads nothing shared since. Fix: record the grantee on the owner's grant row (a reshape).
- **SL-2: an owner device whose clock is behind the one that removed the member cannot re-invite them.** The member's
  app reads a grant stamped at or before the signed revocation time as a leftover and drops it, and every resend from
  that device fails the same way. Cost: the re-invitation has to come from another owner device, or after the clock
  is fixed. The opposite skew is safe, because the waiting keys are revoked at the relay.
- **SL-2: a device set up after a removal replays it.** The removed member's personal rows are deleted locally, never
  tombstoned, so a newly paired or reinstalled device ingests them, is refused, reads the record and shows the notice
  again, with an empty folder name if it never synced. Cost: a stale but true notice; the relay admits nothing.
- **SL-2: after a personal data reset, a following device can hide a later invitation.** Its journal has no revocation
  time, and if the owner never revoked that key it never learns one, so a new grant for that realm stays neither shown
  nor accepted on that device. Other devices show it. Cost: accept it there instead.
- **SL-4: a live row's pre-rotation edges stand until it is deleted.** Holder wire names and property tags derive
  from the realm's volume key, so a rotation renames every holder at the relay. Only a deleted, cleared row's old names
  are reaped (§4.7), because a live row's old name may be its content's only edge. Cost: nothing while the row is live;
  an owner device stuck on a retired key that pushes again under an old name can stand an edge back up (a leak).
- **SL-4: an owner device that has not yet seen `WRITING` publishes a row with no edge.** Only a share into an
  existing realm during another device's backfill can do this before SL-5. If a twin of that row is then deleted, the
  content can be freed, and the row's next push revives it from the personal manifest. SL-5's reconciler must
  re-emit any row it published while it read the realm as `OFF`. ✅ *Closed by SL-5:* it does, from the publication's `edged`
  (§3.6), and an adopted row is recorded as unedged, so a row the share op wrote on such a device is re-emitted with its
  edge too (one block per file, once).
- **SL-4: the backfill trusts that a caught-up device holds every row.** A row whose block body the relay had already
  collected before an owner device was admitted never reaches that device, so its backfill cannot give the row an
  edge. If that device completes the marker and a twin of the row is later deleted, the content can be freed, and only a later push of that
  row brings it back (a revive from the personal manifest). No realm in production has been written yet (§9.4), so no such
  legacy row exists there. SL-3's re-emit of every live row on rotation also narrows it.
- **SL-4: a re-emit at a fresh HLC can overwrite a concurrent write from another owner device.** The backfill's
  `WRITING` re-emit saves each live row as this device holds it, stamped now, so it wins LWW over a write another owner
  device made that this one has not pulled yet: a delete can be undone. It waits for a complete pull of the realm,
  which narrows the window to writes made during the pass. (The `COMPLETE` step writes no row: it reaps at the deleted
  row's own version.) Latent until SL-5: today only a debug receiver writes or restores rows. ⚠⚠ **SL-5 entry
  precondition:** the reconciler and the backfill must not re-emit a row over a newer version they have not seen
  (re-check the stored version after the pull, or re-emit at the row's own version). SL-3's re-seal pass has the
  same race. ✅ *SL-5 (§3.6):* a write over a newer version this device **holds** is closed in all three: the
  reconciler acts only on a row its publication explains and re-checks the version before each save, the backfill
  re-reads the row before re-saving it, and the re-seal skips a row whose version moved since its walk. ⚠ Left: a
  write another owner device makes **during** the pass, not yet pulled, can still lose to the re-emit's fresh HLC.
  Re-emits send only live rows, so that loss is a delete coming back (its bytes kept, never freed), and both
  publications converge on the realm row's winner, so the next reconciler pass deletes it again from the personal
  state. A restore is never undone this way.
- **SL-4: "a complete pull" counts blocks this device could not open.** A device on a retired key passes the
  backfill's gate with rows missing. Reconcile with SL-3's key catch-up.
- **SL-4: a re-copy after a personal re-emit leaves the realm's old chunks undescribed.** They are never freed by the
  sweep: a leak, reachable only by the operator reclaim (`docs/how-to/relay-content-reclaim.md`).
- **SL-4: a row added while a backfill pass runs can push an edge with no description.** A copy made while the realm
  reads `OFF` is not described, and the pass describes only the contents its scan saw. If the pass reaches `WRITING`
  before that row is saved, the row's own push, or the pass's re-emit, sends an edge for undescribed content, and the
  realm's byte drain pauses (`ContentReclaimJob`'s edge-only-with-manifest stop) until something describes it, which
  nothing does. Reachable today only by sharing a second folder into an existing realm during its first pass. A leak
  and a stalled drain, never a loss. Fix with SL-5: describe every content whose row is saved while the realm is
  past `OFF`, or let the next pass re-describe. ✅ *Closed by SL-5:* `WRITING` describes every content it re-emits
  that no describe in this process covered, and the reconciler describes before each write past `OFF`.
- **SL-4: a row deleted while its realm is `OFF` leaks its content.** It is neither described nor re-emitted, so the
  relay holds no register for it, and nothing starts its clock unless a live row names the same content. A row deleted
  before a rotation and never written since has no version under the new key's wire id and is not reaped either.
  Both are leaks, never losses, freed by *Stop sharing*.
- **SL-4: a leaf held back by SL-3 cannot be deleted.** Writing it would send its name to members invited since the
  rotation. Members on the older key keep listing it until its manifest is re-sealed and it is deleted again.
  ⚠ *Since SL-5* every folder above it stays too: a deleted parent would leave the leaf live where no walk from the
  root reaches it (so neither the re-seal pass nor the reap finds it), and the folders' deletes would go out by name.
- **SL-4: a live leaf whose realm manifest disappears during `WRITING` holds the realm there.** It is unreadable, so
  it is not re-emitted, and the pass retries once per interval. Deletes keep their content meanwhile: a leak.
- **SL-4: a member's device keeps a deleted file it had opened** (its `/.shared/<realm>/<fileId>` bytes) until access
  ends. The listing drops it and no new bytes arrive.
- **SL-5: version comparisons mix two clocks on the writing device.** A realm row's version there is the later of its
  block's HLC and the personal tick taken when it was saved (`TombstoneRegistry.versionOf`). Under strong skew between
  the two, a publication can record a version above another owner device's later write, which then reads as
  explained, and the delete or restore it explained can be undone once. The next pass of the device holding the
  personal cause repeats it. The same mix already affects SL-4's reap stamp.
- **SL-5: a row re-emitted by an owner app without SL-5** (a re-seal or backfill there) carries no publication
  forward, so other SL-5 devices read it as unexplained and leave it alone until a device that wrote it, or the
  personal change that settles it, arrives. It fails safe: nothing is deleted, nothing is undone.
- **SL-5: a crash between a row write and its publication** leaves that row unexplained on other owner devices until
  the writing device's next pass, which reads its own last write as explained.
- **SL-5: the pause is silent.** A share whose folder is gone stops publishing and removes nothing, but the owner is not
  told, and is not offered *Stop sharing* or choosing the folder again. That prompt needs a new op (and the §9.2
  update route for an older Control), so it is a follow-up.
- **SL-5: identity is best effort.** A renamed folder is removed and added again (its files keep their rows), and an
  edit together with a move in one pass is a removal and an addition. Members lose nothing; an older app also keeps
  the stale entry (§9.2).
- **SL-5: adoption waits one complete pull, not for the publication itself.** A writer whose personal push lags its
  realm push by more than that (offline personal queue) can have its unpublished row adopted from a stale tree once.
  The writer's own next pass then republishes from its newer personal state.
- **SL-5: a re-send is not an authored change** (`SharePublications.authoredHere`, from the independent review). SL-4's
  backfill and SL-3's re-seal re-send a row only while its publication explains it, and a version a pass only re-sent
  never counts as this device's own write, so a device cannot publish its stale tree over another device's change it
  re-sent, which would have left members on the stale state. ⚠ Left: the record of re-sends is in memory, so a row with
  **no** publication that a pass re-sent before a restart reads as authored after it, and can be adopted from a stale
  tree once; the device holding the change corrects it. The re-seal's use of the check has no red test of its own (the
  system harness cannot hold another device's write unexplained mid-rotation); the backfill's has.
- **SL-5: a shared file deleted, or edited and renamed, before SL-5 reached its owner devices is never matched**, so it
  is never published and never deleted short of *Stop sharing*.
- **SL-5: check-then-save is not atomic.** A write landing between a row's last version check and its save (the re-seal
  pass, the reconciler) can still lose once; the next pass corrects it from the personal state.
- **SL-5: guard 1 on a partial tree.** A matching row's `sourceVersion` is refreshed only when the pass writes it or
  its path changed, so a delete-and-recreate or a move out and back can leave an old deletion point above it; a folder's
  delete takes every row under it without each one's own proof. Both need the file absent from a tree that completed a
  pull, so they cost a file, never a share.
- **SL-5: the root's identity is recorded on its first pass.** A share whose folder an owner app without SL-5 renamed,
  with a new folder made at the old path before any SL-5 pass, binds to the new folder. A shared folder moved out of
  Trash to a different path stays paused, since its `Placement` still names the old one. A folder with no `CreatedAt`
  moved back to a path it once had pauses too (the path was deleted since). Both fail safe.
- **SL-5: `CreatedAt` is the shared folder's identity at millisecond resolution.** Two folders created in the same
  millisecond (a folder upload makes several at once) read as the same one, so if the shared folder is deleted and the
  other moved into its path, the share follows it: its files reach members and the old files are deleted from them.
  Failing closed on every path delete instead would pause a share on a rename and rename back, or a trip through Trash,
  silently. A stable folder id would close it (a `File` reshape).
- **SL-5: nothing says when the live folder is waiting.** While an owner's share has lapsed (`402`) or is over quota
  (`507`), its rows stay queued: adds, edits and deletes do not reach members until the plan covers it again. The
  share-time notice states what sharing does, not this state; §3.5's "*N* files are waiting" and §4.5's "a delete is
  waiting" are not built. A follow-up, with the paused-share prompt above.
- **SL-5: a pass walks the whole share**, because dirtiness is per realm (§3.6), and a realm with an item it must retry
  (a failed copy) runs a pass after every complete pull until the copy lands.
- **SL-6: a member who left is removed only when an owner device polls.** Until then their other devices stay admitted,
  and the leaver's copy of `Kr` decrypts new content a colluding relay serves (§6.1). Without an owner contact the notice
  cannot be addressed at all; the member still leaves, and stays listed until the owner removes them.
- **SL-6: an owner device's erasure cleanup keeps `RealmKeyGeneration` and `RealmKeyDelivery` rows**, which hold key ids
  and times and no key, because nothing lists them per realm.
- **SL-6: a member offline past the erasure** learns of the stop only if its app can name the master key, which it reads
  from a `Member` row the owner signed. Otherwise it keeps its copy and says the folder can't be reached (§7.2's case).
- **SL-6: a removal that crashed between its revocation and its rotation is not finished by a leave.** A leave notice for
  a member already revoked is retired without calling `removeMember`, and nothing else retries a rotation that never
  started (pre-existing in GR-7: `mustWaitForRotation` recovers only a rotation cut short after the key was retired).
- **SL-6: an invitation made on one owner device, not yet synced to the device that undoes a stop, is not revoked by the
  undo** if the inviting device's clock put its capability after the cancelled stop. The relay refuses capabilities at
  or before the stop, and grants now sign past the newest stop each device knows, which closes it once the stop row has
  synced; the gap is a grant made in the seconds between.
- **SL-6: an old (pre-SL-6) owner device** drops `RealmStop` as unparseable (§9.1), re-registers a stopped realm and is
  refused `402` on each write, within its backoff. It never cancels or erases anything.
- **SL-6: the hold sweep erases under the relay's one realm-end lock**, so a stop or cancel waits while blobs are deleted
  (single-node relay).
- **SL-7: a share whose `realm_allowance` row holds no proof is kept for ever** when its account closes (T-CB-15 residual 4,
  narrowed to this). A row gains its proof only at a granted renewal, and a closed account renews nothing, so this is
  every share whose account closes before an SL-7 commerce renewed it once. Owner devices renew a share's record at its
  half-life (3.5 days of a 7-day record) on every sync cycle, so an active share gains its proof within days of the
  commerce deploy, from any owner device with a commerce session; a share made after the deploy has one from its first
  write. Production holds test data only. A realm that never wrote under enforcement has no row and never had storage
  reserved for it.
- **SL-7: an owner who returns during the grace on a plan whose shared total cannot hold the share does not stop its
  erasure.** Only a granted reservation clears the due row (§7.5), so the share is erased at the grace's end unless they
  upgrade first. Clearing it on the proof alone would leave a realm nobody pays for, for good.
- **SL-7: a contested closure waits only for the ordinary grace** (`heldUntil = closedAt + 30 d`, decision 12.13). Cost:
  an owner who signs in again on a new account must have one of the realm's own devices present a credential issued on
  that account (any write or usage check, more than a minute after the closure) before day 30, or that personal realm
  is erased. One who comes back on day 29 has a day.
- **SL-7 (decision 12.13, from the independent review): a second account bound to the same realm no longer keeps it on
  its own.** Today such a realm is kept for as long as the other account stays open (residual 2). With the contested
  mint on, a personal realm whose devices stay idle for the 30 days after the closure is erased even though another
  account of the same person is open. That is the price of residual 2's fix: commerce cannot tell that account from a
  stranger's. The flag stays off until the relay is deployed.
- **SL-7: a post that times out releases the realm's lock while the request may still reach the relay.** A reclaim in
  that moment is erased with the share. The post is bounded at 30 s, against a relay that answers in milliseconds.
- **SL-7: a shared-realm record captured from commerce's own post to the relay stays actionable for its two-sweep life**
  (2 h). Members are never handed one (they get the notice). The post is commerce-to-relay over TLS.
- **SL-7: §7.1 leaves only from the device that deleted the account, and only after a confirmed deletion.** The user's
  other devices keep their copies until the owner's removal reaches them, a confirm whose reply was lost (`SignedOut`)
  leaves nothing, and a device with no live relay credential left queues a leave notice the relay refuses (`402`), so its
  owner lists the user until they remove them, as after a deletion on the web.
- **SL-7: the in-memory commerce store's stale-due-row drop has no red test**: the in-memory store has no rollback
  path that reaches that state. The Postgres twin's has (`aDueRowBesideALiveAllowance_isNotListed_andGoes`).
- **SL-7: a credential issued after the closure holds a contested closure whoever it was issued to**, if one of the
  realm's own devices presents it: a session-less redemption mints a record for any `ownerId`. Only the realm's own
  devices can present one, so it is the owner holding their own realm.
- **SL-7: a device that was removed still counts.** `latest_credential_issued_at` keeps what a device presented while it
  was admitted. It was the owner's device then; a stranger never had one.
- **SL-7: the members' notice lives in the relay's memory.** After a relay restart members see no end date until
  commerce's next sweep (`ACCOUNT_CLOSURE_SWEEP_MINUTES`, 60 in production). The erasure itself does not depend on it.
- **SL-7: after the erasure, a member whose app cannot name the master key is told nothing new.** No member history
  survives an erasure, so only a caller naming the master key learns `realmErased` (the SL-6 case above). The app keeps
  its copy and says the folder can't be reached. A member who saw the notice during the grace learnt the key from it.
- **SL-7: `realmErased` is unsigned.** A hostile relay can make a member's app say the folder is no longer available
  and offer *Remove from this device*. Nothing is deleted unless the member confirms (R6).
- **SL-7: members learn that the owner's account closed, and when** (the record's `closed` time). Accepted in §7.2 as the
  price of the notice; the record names no account.
- **Final review: a stranger can still squat a realm id before its first reservation, only where creating it reserved
  nothing** (§13.1). Commerce refuses a shared-folder record for a realm id an account is bound to until it holds a row
  for it. ✅ *Narrowed:* the owner device now reserves the allowance as it creates the realm, before the id can reach
  anyone (before, the sync cycle's renewal reserved an unwritten realm within one cycle, so the window was short but
  real). Left: a realm created with no commerce session or with commerce unreachable reserves at its next renewal or
  first write, and a stranger who learns its id in between blocks that share's records; the owner shares the folder again into
  a new realm. Cost of the fix: a share that fails right after creation (D2) holds its first 256 MiB of the hidden total.
- **Final review: an undo step that stood still past the grace can be finished twice** (§13.2). A device whose own
  `cancelling` or `restoring` stayed put for 15 minutes (offline mid-undo) may be taken over by another owner device; if
  the first then comes back before it pulls the second's finished undo, both rotate. The first waits for a complete
  personal pull before restoring, which closes it unless its own push of the restore lags that pull. Two takers are
  staggered a grace apart by rank; two devices whose rosters disagree about their ranks can still meet.
- **Final review: the re-seal owed for rows queued across a rotation is remembered in memory** (§13.3). A restart before
  the device's own pass completes forgets it, and those rows stay sealed only under the retired key until the next
  rotation. A crash between the two is rare; members on the older key still read them.
- **Final review: an owner device ends a share erased by closure on the relay's unsigned `realmErased`** (§13.6). A
  hostile relay can make the owner's devices drop the share's custody rows, which it could cause anyway by erasing
  what it holds; the owner's personal folder is the source (R1). It signs nothing on it, so members gain no record to
  act on (R6).
- **Final review: a `SharedFile` saved while its realm has no runtime is not emitted at all** (§13.8). It stays a local
  row until the realm runs again here, and the reconciler's next pass writes it again then; nothing is lost.
- **Undo protects against a mistake or a hurried attacker, not a determined holder of the recovery phrase.** That
  person can also tombstone or overwrite the owner's personal rows, including the retained master key. This is the
  root of trust the threat model already accepts (T-GR-08).

### 10.3 Threat-model amendments the implementation owes (House Rule 2)

| Phase | Entry | Change |
|---|---|---|
| SL-1 | T-GR-06, T-GR-08, **T-GR-10** | ✅ Landed with the relay guard. A member device cannot write to a realm with any credential |
| SL-2 | **T-GR-11**, T-GR-05 | Ending access: only a master signature deletes a local copy. Relay withholding as the residual. Closes T-GR-05's *Open* re-invitation item |
| SL-3 | T-GR-02, T-R-09 | ✅ Landed. Rotation re-seals live content. The "new member" gap is closed. What the relay learns from key-scoped refs |
| SL-4 | T-GR-09, T-SR-05 | ✅ Realm content edges, soft deletes and the backfill rule |
| SL-5 | T-SR-05 | ✅ A live folder keeps disclosing after the first share; consent at share time |
| SL-6 | T-GR-07, **T-GR-12**, A6 | ✅ Landed. `tenshu-realm-delete-v1`, its cancel tag, `tenshu-member-leave-v1`, `realm_end_record`, the share-evidence rule and the hold |
| SL-7 | T-CB-14, T-CB-15, A6 | ✅ Landed. The master-proof closure and residual 2's fix, including `latest_credential_issued_at`. Residual 4 narrows |
| Final review | T-CB-14, T-GR-12, T-GR-05, T-GR-02 | ✅ Landed (§13). A stranger's binding no longer freezes a share; undo restores on one device; queued rows are re-sealed; a closure's erasure ends the owner's copy; a re-invitation is never spent as a re-key |

House Rule 1 holds: every new relay surface handles signatures, public keys and opaque ids, and the relay
decrypts nothing.

## 11. Phases

Each ships alone. Each guard test must fail when its guard is removed (House Rule 7).

| Phase | Ships | Depends on |
|---|---|---|
| **SL-0** | ✅ Done 2026-11-23: §12 decisions and the production share count (§9.4) | — |
| **SL-1** | ✅ Relay member write guard (§4.4), deployed 2026-11-25. ✅ A background grant poll on every owner and member runtime. ✅ Share reports failed copies | — |
| **SL-2** | ✅ `standing`; the member learns of removal, stops polling, deletes its copy, shows the notice; a re-invitation binds (§5). `realmDeletion` and `erasesAt` wait for SL-6 | SL-1 |
| **SL-3** | ✅ Rotation re-emits live rows and writes key-scoped manifests (§5.6) | — |
| **SL-4** | ✅ Readers filter on the current parent; descriptions, edges and the `RealmReclaim` backfill; soft delete; revive (§4, as built §4.7) | SL-1 on the relay |
| **SL-5** | ✅ The reconciler, live for every share; ✅ the share-time notice (§3.6). The pre-ship production check (§9.4) passed 2026-11-25, **re-run at ship** | SL-3, SL-4 |
| **SL-6** | ✅ Leave; *Stop sharing*; allowance release (§6, §8.2; as built §6.4). Relay and commerce deployed 2026-11-26 (`e8e3178a`) | SL-2 |
| **SL-7** | ✅ Owner closure by master proof; T-CB-15 residual 2, its mint behind a flag (§7; as built §7.5), **not deployed** | SL-6 |
| **SL-8** | The real run below | All |

⚠ **Bytes must be reclaimable before folders go live.** SL-5 without SL-4 would grow every share with each edit
and never free it, until the hidden total stops the owner.

### Tests each phase owes

**SL-1.** *Shipped with the guard:* `MemberDeviceTombstoneGuardTest` and
`withEnforcement_aMemberHoldingATokenNamingTheRealm_cannotWriteIntoIt`. *Shipped after it:*
`SharedRealmBackgroundPollSystemTest` (an owner with no screen open processes a waiting acceptance, and a member adopts a
rotated key), `BackgroundGrantPollTest`, and `aFailedContentCopyIsReported_andLeavesNoRowNobodyCouldOpen`.

*As built.* The poll runs from the sync cycle every 30 seconds, and a poll anyone else ran restarts that interval, so
Control's own loop does not double the requests. It skips a locked device, a device with no grantable contact, and any tick
where a grant operation holds the lock. ⚠⚠ It runs beside the tick, never inside it, because a grant operation can wait for a
tick (*Forget this device* waits for its tombstone to be pushed). ⚠ It has no timeout, because the mailbox read is destructive
and cancelling after it could lose a grant. On iOS route 1, where each app has its own runtime over one store, every poll also
moves running realms onto the stored key, so a rotation in one app reaches the others.

A share checks that **every** file is on the relay before its first copy, because a realm's first write reserves shared-folder
allowance. Trying again after a failure fills the same realm (`FolderShareAttempts`). ⚠ That memory is per process. If the app
dies between the failure and the retry, the failed realm stays, holding its reservation and any copied chunks, with no
`Placement` and nothing that reclaims it yet.

**SL-2.** Removed member: polling stops, listing is empty, bytes are gone, the notice shows, and no `401` follows.
A `401` with no record deletes nothing. A forged, wrong-realm or earlier-grant revocation deletes nothing. A lagging device
holding an old A26 does not cancel a re-invitation made on another device. A crash at each cleanup step resumes. A download
in flight does not restore bytes, and an open stream ends. **The restorer does not bring an ended realm back**, on a tick or
after a restart. The stored device key is gone. A re-invitation in the same session binds and reads, including one that
arrives **before** the app learned of the removal. Drive's temp files for that realm are gone. A saved copy survives.

*As built (SL-2).* `SharedRealmRemovalSystemTest`, `SharedRealmEnderTest`, `MemberStandingTest`,
`MemberStandingRoutingTest`, `aDownloadRunningWhenAccessEnds_leavesNoBytes_atAnyPoint`, the stream tests,
`EndedSharesMonitorTest` and `SharedScreenEndedShareTest` cover the list above. ⚠ The lagging-device test holds
**every** route of the personal stream (`GetSyncLog`, `GetSyncLogBefore`, `GetChanges`, `GetTombstones`): a tick pulls
the personal stream before it reaches the `401`, so a test that holds less never lags.
Checked on two Android emulators against the local enforcing stack: the member's open viewer closed within
seconds of the removal, the notice showed, the relay logged no `401` after the second `standing` call, Drive's
decrypted temp copy was gone, and no live row named the folder, the file or its content once the notice was
dismissed.
*Review fixes (SL-2).* `aReinvitationAfterARestart_keepsThisDevicesKey` (a re-accept on the same device keeps its
device key), `aRealmEndedByAnotherProcess_isDroppedHere` (iOS route 1), `aPollBetweenTwoGrants_endsWithOneMemberUnderTheFirstGrant`
(removal revokes the leftover key), `theDeviceThatReadTheRecord_deletesLocallyAndEmitsNothing`, `MemberStandingWireTest`
(an old relay is unknown), `readingTheEnds_startsTheChecks`, and the route tests for the required authority.
⚠ **Deleted names can stay in SQLite's free pages and WAL** until they are overwritten, because the store does
not set `secure_delete`. File content never enters that database. A removal does not scrub it.
⚠ The notice ships on Android, desktop and iOS. Drive on the web deletes its copy but shows no notice yet.

**SL-3.** A member invited after a removal reads every live file. A remaining member who has **not** received `Kr′` still
reads everything it could. The removed member can open nothing re-sealed. A pass interrupted on one owner device is
finished by another.

*As built (SL-3).* `SharedRealmRewrapSystemTest` covers the list above on a two-level share, plus: a member who adopted the
**newest** key before its pass finished opens every pre-rotation file through the copy under its older key; a file whose
manifest cannot be re-sealed is not re-emitted and the pass stays open until it can be; a copy served for other content is
refused; an owner device behind a rotation records nothing, and a recovery rotation is then re-sealed under the new key;
a row soft-deleted before the rotation (moved to `.removed`) never reaches a later member, because the walk keeps a child
only when its own parent is the folder walked from (the children array never drops a member). From the Fable review: a pass that
cannot finish re-sends nothing twice (`aFileWhoseManifestCannotBeReSealed…` counts the blocks), sharing content again
after a rotation leaves the original alone, and a realm with no rows here records no pass.
`KeyScopedManifestRefTest` pins the address and `aKeyScopedManifestRefPreimageDoesNotFreezeTheCopy` the relay prefix.
Each guard was removed in turn and a test went red, except three. The pass's check that the realm's runtime is on the
current key: no harness state reaches it, because the poll re-keys running realms and finishes a recovery before the
pass. Its emitter barrier: a red test needs the emitter to time out, or the process killed between two saves. Its
wait for a complete realm pull (added from the independent review): the system harness cannot hold one device's realm
pull while letting its personal pull through. `PullProgressWiringTest` pins the mark the gate reads, per key, and its
re-arming after each attempt. The keyring-completeness check has no red test either: a runtime registered before one of
its realm's `RetainedRealmKey` rows arrived is not reachable in the harness.
⚠ No service version moved: `RealmRewrap` is a new type, so `SchemaShapeBaseline` gains two lines and nothing else.
Both items SL-3 left for whichever of SL-3 and SL-4 landed second are built in SL-4 (§4.7): each key-scoped copy is
described with its content, and a deleted row's pre-rotation holder names are reaped.

**SL-4.** A deleted file's bytes leave the relay after the sweep, and its quota is released. Two rows sharing a content
keep it until the last goes. A legacy twin keeps its bytes when the other row is deleted, including a delete made during
the backfill. A personal re-emit with new chunks never leaves a realm describing chunks it does not hold. A realm with an
unsourced leaf emits no edges, so upload-delete loops stay charged. **A file restored after its content was freed reaches
members**, and a `SharedFile` row is never retired by the freed path. An old-client fixture still parses every row.

*As built (SL-4).* `SharedRealmDeleteSystemTest` runs owner and member against the relay's SQLite content plane with
its clock moved past T, and covers the list above: the deleted file's chunks leave the relay and its stored total
drops; two rows sharing a content keep it until the last goes; a legacy twin keeps its bytes when the other is deleted
before the backfill, and when it is deleted **during** it while the realm's pushes are refused (`402`), which also pins
that `COMPLETE` waits for an empty queue; a re-emitted personal content leaves the realm describing exactly the set it
holds; an unsourced leaf keeps every edge off; a file restored after the sweep revives and reaches the member; and a
freed file with no personal source drops its block and keeps its row. `SharedFileContentEdgesTest` pins the edge per
state, the lane refusal, the merger and an old client parsing a deleted row. `ListSharedFolderCurrentParentTest` pins
the reader. Each guard was removed in turn and turned at least one of these red, except one: `placeInRealm` treating
only an answered "not there" as an absent manifest, and a share describing nothing until every copy landed, have no red
test, because the harness cannot fail a single read or a single copy.
Checked on two Android emulators, two accounts, against the local enforcing stack with the sweep armed and T = 1 min
(`TENSHU_LOCAL_SWEEP_MODE=armed`): a fresh share pushed its edge and description at once, the owner's delete (through
`RemoveSharedFileReceiver`) emptied the member's folder within seconds, and the sweep then freed the realm's content and
deleted both its blobs, while the owner's personal copy stayed.

**SL-5.** New, edited, renamed, moved and deleted files at depth reach a member. **A lagging device with a partial tree
deletes nothing.** **A path re-created after an old delete is not soft-deleted by a device that has not received it.** A move
split across two pull pages keeps its `fileId`. Two owner devices adding the same file produce one row. Conflicting edits
converge on the personal winner. A device on a retired key publishes nothing. Deleting the root removes nothing from members.
A share created before SL-5 goes live on its first pass, with its rows matched rather than duplicated. A failed content copy
writes no row. New Drive on an old Control shows the update route, never an empty list.

*As built (SL-5).* `ShareReconcilerTest` drives the reconciler with versions, deletion points and pulls set by hand, at the
states a running system reaches only by luck: a device missing part of the tree deletes nothing; a path re-created after an
old delete is kept by a device that has not received it; another device's restore, rename or delete is not undone by a
device still missing its cause; an ingest landing between the plan and a write, or a delete, is not overwritten; no pass runs
before complete pulls of both streams (so a move split across two pull pages is one change); a device behind a rotation publishes nothing; a failed copy writes no row and is tried
again; deleting the shared folder pauses the share; a share made before SL-5 is adopted, including a file edited since; a row
written while the realm read `OFF` is described and re-emitted once it reclaims; and the backfill's `WRITING` step describes a
row saved after its scan, holds back one it cannot describe, and re-sends the row as stored. `MoveFollowsSharedRootTest` pins
the `Placement` following a moved folder and not following it into Trash. `SharedRealmLiveFolderSystemTest` runs owner and
member against the in-process relay: an add, edit, rename, move, folder move and delete at depth, and a move to Trash and back,
each reach the member with the row it had; a share made before SL-5 goes live with its rows unchanged; deleting the shared
folder keeps the member's copy; and SL-3's re-seal pass re-sends neither a row over a write that landed mid-pass nor the stale
copy its folder's listing read. ⚠ That last one is a bug SL-5's test found in SL-3: a folder's listing is read before the walk
descends into an earlier sibling, so the pass could re-send a row older than the one stored. Each guard was removed in turn and
turned at least one of these red. "Two owner devices adding the same file produce one row" is pinned at the id
(`derivedFileId` is the same on every device); the stepped harness cannot make two devices create before either pushes.
"Conflicting edits converge on the personal winner" follows from the personal row's own LWW and has no test of its own.
"New Drive on an old Control" needs nothing: SL-5 adds no op, relation or read.
Checked on two Android emulators, two accounts (free plan), against the local enforcing stack with the sweep armed
(`TENSHU_LOCAL_SWEEP_MODE=armed`, T = 1 min). The steps ran through `LiveFolderDeviceReceiver`, a debug-only Control
receiver that calls the same file, contact and sync operations Drive calls, so no taps: the owner shared `/trip` with a
folder two levels deep; the member read every file's exact bytes; then an add at depth, an edit, a rename, a move to the
root, a folder move, a delete at depth, and a move to Trash and back each reached the member within about 16 s, every one
keeping its row id (the restore came back as the same row, bytes exact). The sweep freed the deleted and the replaced
content with no edge left undescribed (`pausedOnEdgeOnly=0`). Deleting `/trip` itself paused the share, and the member's
listing stayed byte-for-byte the same.

**SL-6.** Leave reaches the owner and rotates, including after the leaver went offline. *Stop sharing* ends every member's
access at once and erases the realm after the hold, on a lapsed account too. A forged deletion is refused. A valid signature
on a **personal** realm with no share evidence is refused. **An owner who restarts during the hold can still cancel**, and the
data stays. After a cancel, re-posting the old deletion is refused, a previous member cannot re-admit or read anything new, and
a replayed deletion does not remove a later re-invited member's copy. The restorer and grant operations leave a stopped realm
alone during the hold. After the erasure the master key is gone from every owner device that syncs. Release without an erased
realm is refused, and a stale renewal cannot reserve a released realm. The personal files are byte-identical afterwards.

*Review fixes (SL-6, 2026-11-25).* From the Codex passes and the independent review: `memberHistoryTheMasterMinted_isNoEvidence_onARelayThatTrustsAnIssuer`, `aPersonalRealm_isNeverStopped_evenWithAShareRecord`, `aShareOwnersPersonalToken_neverWitnessesTheShare_whichStillStops`, `aStopNoNewerThanAnAdmittedCapability_isStale_andNamesTheFloor` and `AdmittedCapabilityFloorTest` (relay); `anotherAccountsPersonalRealmCannotBeRegisteredAsAShare`, `anOldCancelledDeletion_cannotDropANewerStopsMark`, `aSweepAnswered404_keepsTheMark`, `a200ThatDoesNotSayErased_freesNothing`, `theSessionlessRoute_isRateLimitedPerCaller`, `aSelfSignedDeletionTheRelayRefuses_storesNothing` and `aRenewalRacingTheReleaseNeverReservesAReleasedRealm` (commerce, the last against Postgres); `SharedRealmStopperTest` (a cancelled stop re-served as erased or held changes nothing, an unconfirmed `erased` deletes nothing) and `anInvitationAfterUndoingAStopFromAFastClock_isAdmitted` (client). Each guard was removed in turn and turned one of these red, except: commerce's two guards against an older deletion replacing a newer stop's mark (route and store) cover each other, and removing both goes red; the Postgres race test catches a missing lock only some of the time, being a race; and the leave pickup's roster filter, the grant refusal during `RESTORING` and the sweep's per-realm `try` have no red test (the harness cannot hold one owner device's roster back, interleave a grant with a restore, or fail one realm's erasure).

*Device run (SL-6, 2026-11-25).* Two Android emulators, two accounts, against the local enforcing stack with the hold at
2 and then 10 minutes. A member left: the notice said so at once, no plaintext stayed in Control's or Drive's storage, and
the owner picked up the notice 9 s later and revoked the member at the relay; a re-invitation then joined and read the
file. *Stop sharing* (the dialog naming one person) ended the member's access with the *no longer shared* notice and
closed its open viewer; *Undo* cancelled at the relay, revoked the member, left the folder shared with nobody, and the
relay refused the old member's re-admission (`403`); a second stop ran out its hold, the relay erased the realm, commerce
released the allowance, the folder left the owner's shared folders, and the owner's own file opened unchanged. The run
found two defects, fixed before this text: the release client was never wired into the platform DI, and an owner device
asked about a stop past its hold only once a day.

*As built (SL-6).* `SharedRealmStopAndLeaveSystemTest` runs owner and member against the in-process relay with real
crypto: a member who leaves and never syncs again is removed on the owner's next poll, which rotates the key; an owner
cannot leave; *Stop sharing* ends the member's access with a `stopped` notice, keeps the master key and the bytes
through the hold, leaves the realm to the restorer and refuses a grant into it, and after the hold the realm is erased
and the owner's custody rows go while its personal file is byte-identical; an undo restores the share, revokes the
member, rotates, refuses a re-post of the cancelled deletion and erases nothing, and a later invitation joins and reads;
a realm with no share evidence cannot be stopped; a share whose only invitee never accepted can be; and after the
erasure the master key stays until commerce confirms the release, then goes. Unit tests:
`MemberStandingStopTest` (signature, realm, the newer-than-capability rule, a cancel signature never passing as a
deletion), `RealmEndMessagesTest`, `LeaveNoticeVerificationTest`, `SharedRealmEnderTest` (a stop ends as `stopped`, an
older or forged one ends nothing, a leave ends only its own key, the owner's revocation of a leaver shows as a leave),
`RealmStopRowsTest` (the merger, renewal refused while stopped). Relay and commerce: `RealmEndRoutingTest`,
`SqliteRealmEndStoreTest`, `RealmReleaseRoutingTest`, `PostgresRealmAllowanceTest`.
Each guard was removed in turn and turned a test red, except: the relay's hold-time re-check in `sweep` (it duplicates
the store's due filter on purpose; removing both goes red), the relay's lock between a cancel and the sweep (no
concurrency test), commerce's sweep thread wiring, and on the client the ordering that saves a verified leave notice
before the removal and queues the member's notice before its key is deleted (the harness cannot fail one pickup or kill
the process between two saves), and *Leave*'s explicit refusal on an owner device, which is redundant by construction:
an owner holds no member key, so the next check refuses it too. *An owner who restarts during the hold can still cancel* is covered by construction (the
custody rows and the signed `RealmStop` are durable and nothing reads in-memory state) but not by a restart in the
harness. Not covered: a replayed deletion against a member re-invited after a cancel, end to end (the rule is pinned in
`MemberStandingStopTest` and `aStopOlderThanTheKey_endsNothing`), and a lapsed owner account (the relay ignores expiry
of the share record, pinned in `RealmEndRoutingTest`).

**SL-7.** A realm with a master proof is erased after grace and one without is kept, for both an operator close and a
self-service deletion. A stranger's account and a member's device cannot cause it. Self-service deletion keeps the due row
with no account id. Reclaiming or reopening in the grace period cancels it. A stranger's open account delays a personal
erasure only up to the cap. A returning owner holds it, including from a session-less device using a synced record.

*As built (SL-7).* Relay: `OwnerClosureByProofTest` drives the decision with real Ed25519: a shared realm with members is
erased past grace on its master's proof and kept within it; a record with no proof, one signed by another key, one
naming the stored key but not signed by it, one the master signed for another realm, one altered after signing, one for
a realm an account's token was presented for (personal), and one with an unknown scope (even with the operator release
listing it) all keep the realm; the notice is kept only once the proof verified and goes with the erasure. Contested:
held until its cap and then erased; held past the cap while a credential issued after the closure was presented; a
credential issued before the closure holds nothing; past the cap the witness still decides. `OwnerClosureRoutingTest`
runs the routes: an owner device's token on a write and on usage, and a session-less device's synced record on both,
raise `latest_credential_issued_at`; a member device, a blinded token, a credential naming another owner and a call
with no device raise nothing; a returning owner holds a contested closure past its cap over HTTP, and a stranger's
account holds it only until the cap; `standing` shows a member the closure and its end date, tells a stranger nothing,
never shows a record the relay refused, and past the erasure says `realmErased` only to a caller naming the master key.
`SqliteCredentialIssuanceStoreTest` pins the value durable, only raised and owner-scoped. Commerce:
`OwnerClosureStoreTest` (both stores, the Postgres half against a real database) pins the operator close and the
reopen, the move at a self-service deletion with its closure time, the due table's columns (no account id), a share
with no proof kept by either close, the proof gained at a renewal and kept by one without, a granted reservation clearing
the due row and a refused one leaving it, the release, and the contested listing. `OwnerClosureMintingTest` pins the
shared record (scope, proof, no witness, the closure's own time), the flag off by default, `heldUntil` at the grace's
end whatever the bindings (decision 12.13), and that only a `200` saying `reclaimed` for a shared record releases it.
`theProofAGrantWasMadeOn_isKept_andVerifiesAgainstTheRealmsKey` checks the stored proof verifies as the relay checks it.
Each server guard was removed in turn (39 mutations, scripted) and turned at least one of these red. Four pairs back
each other up and went red only together: `SqliteCredentialIssuanceStore`'s cached check and its SQL `WHERE`; the closure
listing's released-realm filter and the release deleting the due row; the five proof columns' `NOT NULL` checks; and,
on the client, as below. `observeProof`'s own owner check repeats its callers' and was not mutated alone.
Client: `MemberStandingClosureTest` (a record signed by anyone but the issuer, with no trusted key, for another realm,
with a personal or unknown scope, or expired is nothing; a relay time before the closure is replaced by 30 days),
`ShareAvailabilityTest` (a forged or another realm's closure shows nothing; the relay's `realmErased` deletes nothing,
even after a `401`; the daily check asks only about member realms, once a day; removal is refused for a folder still
available and for an owned one, and an unavailable one is removed with no notice) and
`SharedScreenShareAvailabilityTest` (the closing date, removal offered only when unavailable and only after the user
confirms, an unanswered read keeps the last answer). Each client guard was removed in turn and turned one of these red,
except two that back each other up (the tracker forgetting a removed realm, and its member-only filter): removing both
goes red. Not covered: the two row states have no Compose UI test, only the ViewModel's.
§7.1, in Control: `JoinedFolderLeaverTest` (only member folders are left, one that fails does not stop the rest, and an
unreadable membership list is not "nothing joined"), `AccountDeletionViewModelTest` (Leave runs once on `Deleted` and
never on a wrong code, a dead session or an unticked confirm; a folder not left is reported and never undoes the deletion;
an unreadable list is reported as unchecked; popping the screen midway does not cancel the pass) and
`AccountDeletionScreenTest` (the two shared-folder lines, and each outcome line only when it applies). Each guard was
removed in turn and turned one of these red. Not covered: `TenshuJoinedFolderLeaver`'s own mapping of the two ops'
`TResult`s onto the pure rule, which needs a live client.

### SL-8: the real run

Repeat the enforcing local stack run (real commerce, real relay, real apps) with **one owner and two members across
Android, iOS and Mac**, each role on a different platform in turn:

1. Share a nested folder. Both members read exact bytes.
2. Add, edit, rename, move and delete at depth, from two owner devices, one of them offline for part of it.
3. Confirm the deleted bytes leave the relay and the storage figures are right.
4. Remove member 1. Their app says so, stops polling, and holds no plaintext (checked on disk per platform).
5. Invite a third person after that removal. They read everything current.
6. Member 2 leaves. The owner's next sync rotates the key.
7. *Stop sharing*. Access ends at once, and with a shortened hold the realm is erased and the allowance released.
8. Close an owner account on a second share and walk the grace period with a shortened window.
9. Keep one device on the current release throughout, to check §9.2 for real.

#### As run (2026-11-26, master `0c1d0d79`)

**Setup.** `scripts/local-commerce-stack.sh --reset` on 0.0.0.0:28080–28083 with `REALM_STOP_HOLD_MS` 3 min, stop sweep
15 s, content sweep armed (60 s grace, 30 s interval), `ACCOUNT_CLOSURE_GRACE_MS` 5 min, commerce sweeps every minute. The
stack script now forwards the closure settings (`TENSHU_LOCAL_ACCOUNT_CLOSURE_GRACE_MS`, `…_RECLAIM`, `…_CONTESTED_MINT`
and commerce's `ACCOUNT_CLOSURE_RELAY_URL`), without which step 8 cannot run locally. Owner on Android, member 1 on iOS
(simulator, `scripts/ios-smoke.sh --build-only` builds with `TENSHU_DEV_RELAY`), members 2 and 3 on Android; all
Android emulators ran one `-read-only` AVD.

**Not run, and why.**
- *Mac:* the dev desktop Control (`run-control-desktop-local-commerce.sh` with its own `TENSHU_DEV_ROOT`) raised a macOS
  system prompt (probably Keychain access for `java`) that blocks background input; the third person ran on Android.
- *Two owner devices / an offline owner (step 2's second half, review items a and b):* only one owner device was set
  up; the host was too short of memory for a fourth device (an emulator died under ~22 GB of swap mid-run).
- *Step 9:* there is no release tag to build the "current release" from.
- *The erasure at the end of step 8* falls after local midnight (see D14), and the stranger-`ownerId` probe (review item
  d) was not run live: both are covered by the hardening PR's tests.

| Step | Result | Evidence |
|---|---|---|
| 1 Nested share, exact bytes | ✅ | Android member: `photo-raw.bin` (300 000 random bytes) sha256 equal; text files exact on Android and iOS. |
| 2 Edits at depth | ⚠ | Add and delete reached members; **move and rename only after Control restarted** (D12). The first add waited on D9. |
| 3 Bytes leave, figures right | ✅ | Relay sweep freed 303 297 B (owner) and 303 308 B (share) within ~1 min of the delete; owner shows "13 KB of 5 GB". |
| 4 Remove member 1 (iOS) | ✅ | Notice within seconds; `files/.shared/<realm>/` emptied, no plaintext under the simulator's data dir; no member calls after; owner re-sealed 6 rows 29 s later. |
| 5 Third person after removal | ✅ | Member 3 reads the current tree (renamed, moved, added files), text exact. |
| 6 Member leaves, owner rotates | ✅ | Leave notice; relay revoke; owner `RealmRewrapPass` 38 s later; no plaintext left (the same grep finds the owner's). Re-invite after leave works (after D8). |
| 7 Stop sharing / Undo / erase | ✅ | Member 401 within 1 s and notice; Undo → `delete/cancel` 200, shared with nobody, re-sealed; second stop erased at hold end (0 blocks left), commerce `Holding` → `Released`. |
| 8 Owner closure | ⚠ | Self-service deletion in Control; two closure records `202` within grace; member sees *"This folder will stop being available on Nov 27, 1:05 AM"*. Re-signing in did not clear the due closure within minutes (D15). Erasure not observed (D14). |

**Defects found** (ranked; D1–D15 numbering is this run's):
- **D9 (high)** A share whose first invite failed (content not yet on the relay) keeps its `ShareReconciler` paused
  ("its shared folder is gone") after the retry succeeds; nothing the owner changes reaches members until Control restarts.
- **D12 (high)** Moving or renaming a file inside a shared folder triggers no reconciler pass; members get it only after a
  Control restart (adds and deletes do trigger). `MoveFileImplementation` saves through `saveData`, so the suspect is
  guard 3 (`pulledSinceLastPass`) on an idle shared runtime, not the dirty marking.
- **D8 (medium, Android + iOS)** A grant that arrives while the Shared screen is open is never shown; the offer appears
  only after Drive is relaunched (`pollPendingGrants` runs on init). The grant is not lost.
- **D15 (medium)** After an owner account is deleted and the owner signs in again on the same device, the share's
  closure keeps being delivered (members keep the "will stop being available" notice) until the next allowance
  renewal; the deletion screen says the folders "are kept" if you sign in again.
- **D1 (medium)** Sharing before the content upload finishes shows *"Couldn't share this folder:
  Unknown(copyKey=ErrorCopyKey(value=error_unexpected))"*: the real message is lost across IPC.
- **D5 / D10 (medium, UX)** Manage access and member folder listings do not refresh: grantable contacts after a
  handshake, roster after a leave, "Sharing stopped … Undo" after the erasure, and new shared rows on a member.
- **D7 (medium, iOS)** After genesis with "I'll do this later" on the recovery phrase, Drive shows *Set Up Tenshu
  Control* until Control's main UI has been opened once.
- **D14 (test)** The due row's day-rounded `closed_at` moves a shortened-grace erasure to the next day; the harness
  needs a way to observe it (or the rounding needs a test-only override).
- **D2–D4, D6, D11 (low)** A paused realm left by the failed share; *Create > File* is a TODO; the add sheet's Upload rows
  only react on the icon; pending invitee listed twice; repeated `dropping MembershipRecord block … unverifiable` logs.

⚠ The run had iOS only as a **member**. The 2026-11-27 screenshot round then found that **an iOS owner could not
share at all**: Drive's in-process runtime had no commerce session (Control keeps it in its app-private Keychain
bucket), so the share realm's allowance was never requested and its first write got `402`. Fixed by
`CommerceSessionBridge` (Control publishes the session token into the shared group; Drive uses it only for the realm
allowance; threat model A4 route-1 custody amendment of 2026-11-27). Checked the same day on the local enforcing stack:
an iOS-simulator owner shared a folder from Drive to an Android member (allowance `200`, no `402`), the member read the
photo's exact bytes (sha256 equal), and Control's session survived a relaunch. ⚠ On route 1, let Control register the
realm before Drive first opens: a Drive elected as the runtime first gets `401` until Control has signed in.

## 12. Decisions (maintainer, 2026-11-23)

All decided. Items 4 to 6 are the legal ones, decided by the maintainer as counsel.

1. **Every share is live by default.** *Replaces the proposed opt-in.* The feature is not in use, so there is no
   migration, snapshot state or prompt. Cost: a share created before SL-5 ships becomes live on upgrade, guarded by
   SL-5's pre-ship check (§9.4).
2. **Deleting the shared folder pauses the share rather than emptying it.** *Accepted.* Cost: members keep the last
   state until the owner answers.
3. **Unshare and delete-share are one action, *Stop sharing*.** *Accepted.* Cost: no "keep the realm, remove everyone"
   state, which has no use until F1, and F1 must add its bring-home step.
4. ⚖️ **A member's copy is deleted automatically only on a master signature.** *Accepted.* Cost: after an owner's account
   closure a member's cached copy stays until they remove it. That copy was lawfully received, the app tells them it
   is unavailable, and the alternative lets a relay wipe devices.
5. ⚖️ **An owner's closure erases their shared realms after 30 days, on the stored master proof.** *Accepted.* It
   replaces "kept indefinitely", which overruns the privacy notice's 30 days. Cost: members lose the folder, with
   notice during the grace. The privacy notice should add that people you shared with may keep copies they already
   opened.
6. ⚖️ **Keep `realm_end_record` for as long as the service runs.** *Accepted*, on the same Art. 6(1)(f) basis as
   `erased_realm`: a pseudonymous id, a time and a signature, needed so a member can later prove their access ended.
   Cost: one line in the privacy notice.
7. **An allowance is a high-water mark until the share is stopped.** *Accepted.* Cost: a share that shrank keeps its
   reservation. Any cheaper shrink is an unlimited-storage hole unless the relay attests usage.
8. **Do not rotate the key when inviting to a share with deleted files, for now.** *Accepted.* Revisit after SL-3 makes
   rotation cheap. Cost of waiting: a new member can read the **names** of files deleted since the last rotation.
9. **Cap a stranger's hold on an erasure at 90 days (§7.4).** *Accepted.* Cost: an owner who returns on a new account,
   but whose devices present no newly issued credential for 90 days, loses that realm. ⚠ *Superseded by 13.*
10. **Hold a stopped share's bytes for 7 days before erasing them.** *Accepted.* Access ends immediately either way.
    Cost: the bytes, the reserved allowance and the owner's copy of the realm master key last up to 7 more days. The
    key is deleted once the relay confirms the erasure. It brakes a mistake or a hurried attacker, and a determined
    holder of the recovery phrase can defeat it (§10.2).
11. **Ship SL-1's relay guard ahead of everything else, as a security fix.** *Accepted.* It is merged and **deliberately
    not deployed**. It goes live with the next relay deploy, which must come before the next client release. *(Deployed
    2026-11-25.)*
12. **Two roles in this track: owner and read-only member.** *Decided.* From the maintainer's side this is mostly a UI
    question: the guard enforces read-only for every member, so no per-member role is needed. *Can edit* is not part of
    this track, and RO-1's role is needed only if editing is ever offered. Once the guard is deployed the app may say
    *Can view*. ⚠ That holds against an honest relay. A realm-key holder working with a hostile relay still needs
    RO-2/RO-3 and manifest anchoring.
13. **(2026-11-26) A contested closure waits for the ordinary grace, no longer.** *Decided, simplifying 9.* Past the
    30-day grace the relay erases unless one of the realm's own devices has presented a credential issued after the
    closure (`heldUntil = closedAt + 30 d`); no later binding extends it, and there is no 90-day cap to reach. Commerce
    cannot tell the owner's second account from a stranger's, because the binding is the client's word and the free plan
    is free, so "is the realm funded" is no evidence; the realm's own devices are. Cost: an owner who comes back on a
    new account late in the grace has only what is left of it for one device to sync.

## 13. As built: the final review's fixes (2026-11-26)

An adversarial review of SL-0 to SL-7 as merged found no must-fix and the should-fix list below. Each fix has a test that
fails without it; every guard was removed alone and the test went red (the mutation table is in the PR).

### 13.1 A stranger cannot freeze a share (commerce)

⚠⚠ *Was live in production.* `POST /commerce/entitlement/realm` refused any realm id an account is bound to
(`accountIdsForOwner`, the SL-6 review's guard against a phrase thief registering a personal realm as a share). Binding is
the client's word at sign-in, so anyone who learned a shared realm's id could sign up naming it, and every renewal then
answered `403 invalid_realm_proof`: the record lapsed, the relay answered `402`, the live folder stopped, and under SL-7 a
returning owner could not clear the due row. Now the refusal applies only while commerce does **not** already know the
realm as a share: no `realm_allowance`, `realm_closure_due` or `released_realm` row (`CommerceStore.isKnownShare`).
Every one of those exists only because someone proved the master key for a shared folder, so a later binding is no
evidence the realm is personal. ⚠ Nothing opens for a personal realm: it can have such a row only if one was reserved
while no account was bound to it, which the guard never prevented, and the relay's own rule (an account witness makes a
realm personal, `403 personal_realm`) still guards a stop and a closure. ⚠⚠ And the owner device reserves the allowance as it creates the realm (`SharedRealmBootstrapper`,
`SharedRealmEntitlements.reserveAtCreation`), so commerce knows the realm as a share before its id can reach anyone.
Residual in §10.2. Pinned by `aStrangerBindingAnAccountToAShare_cannotFreezeItsRenewals`,
`aStrangerBindingADueSharesId_cannotStopTheOwnerTakingItBack`,
`aRealmIsAKnownShare_fromItsFirstReservation_throughItsClosure_andItsRelease` (both stores) and
`createSharedRealm_reservesItsAllowance_beforeTheIdLeavesTheDevice`.

### 13.2 An undo restores on one device

A `cancelling` or `restoring` row is synced, and could reach another owner device before the restoring device's rotation
rows; that device took it for its own step and rotated again from the same key, forking it. Now:
- The relay's cancel `200` says `cancelledNow`: `true` only for the request that lifted the hold (`RealmEnds.CancelOutcome
  .ALREADY_CANCELLED` otherwise). Additive; an older relay's answer is taken as `true`, as before.
- `SharedRealmStopper` keeps, in memory, the undo steps this device owns: its own `cancelling` (it chose *Undo*) and its own
  `restoring` (its cancel lifted the hold). A fresh own step restores at once, so *Undo* still finishes in the call.
- Any other device's step is taken over only after it stood still for `(1 + rank)` × `UNDO_TAKEOVER_GRACE_MS` (15 minutes),
  where `rank` is this device's place among the account's `Device` rows by id, and then a complete personal pull begun
  after that still shows it; taken over, an `already cancelled` answer then means nobody restored. ⚠⚠ The rank is from
  this PR's own review: two devices taking over the same step cross one grace together and would both restore;
  staggered, the second's pull brings the first's finished undo, and a dead first device is covered a grace later. An own step older than the grace (offline mid-undo) restores only after a complete pull begun at the
  confirmation. A restart makes a device's own step a takeover, finished after the same wait.
Pinned by `twoOwnerDevices_onlyTheOneWhoseCancelLiftedTheHold_restores`, `twoOwnerDevicesBothUndoing_onlyTheFirstConfirmedRestores`,
`aStuckRestoringRow_isTakenOver_onlyAfterTheGraceAndALaterCompletePull`, `aStuckCancellingRow_isTakenOver_andRestoredAfterItsOwnPull`
`aStaleOwnUndo_restoresOnlyAfterACompletePull` and `twoDevicesTakingOverAStuckStep_areStaggeredByRank`.

### 13.3 Rows queued across a rotation are re-sealed

Rows one owner device queued (a `402`, a `507`, a hold, or offline) drained under the retired key after another owner
device rotated and recorded its pass (`RealmRewrap`), and the pass never ran again: a member invited later could open none
of them. Now a runtime registered under a new key while the realm's outbound queue holds blocks is marked
`RealmRuntime.queuedAcrossRotation`, and `finishRewraps` runs the pass on that device whatever `RealmRewrap` says, until
one completes there. The tick pulls the personal realm (where the new key arrives) before it drains a shared one, so the
mark is set before the old blocks go. ⚠ The registry keeps the keys a realm last ran under, and an owed mark, across
`unregister`: a stop takes every owner device's runtime down, and the restore another device makes rotates, so the
runtime comes back with no predecessor (from the review). Pinned by
`rowsQueuedAcrossAnotherOwnerDevicesRotation_reachAMemberInvitedLater` and
`aRuntimeBackUnderANewKeyWithBlocksQueued_owesTheReSeal_evenAcrossAnUnregister`.

### 13.4 The closure sweep survives an exception (commerce)

`AccountClosureDelivery.runForever` caught nothing and `mintAll` ran outside every `runCatching`: one exception (the store
unreachable while minting) ended the daemon thread, and with it every later closure, its erasures and releases, while the
API stayed up. The loop now reports the exception's class (never its message: a record is a delete capability) and sweeps
again, and `mintAll` guards each kind of closure and each row on its own, so a failure that repeats every sweep (one
malformed row) skips that row rather than every closure. `main` builds the sweep through `AccountClosureDelivery.overStore`, whose wiring (`stillDue`, `holdingRealm`; the
constructor's defaults are "always due" and "no lock") is pinned by `AccountClosureWiringTest`.

### 13.5 The Postgres guards run in the gate

Every commerce Postgres suite returns at once and passes without `COMMERCE_TEST_DATABASE_URL`, and no script set it.
`scripts/run-gate.sh` now starts a throwaway `postgres:16-alpine` for any line that reaches `:commerce-service`
(`scripts/lib/commerce-postgres.sh`), and fails red when it cannot (no Docker), unless `TENSHU_GATE_SKIP_POSTGRES=1` says
so. It also sets `TENSHU_GATE_REQUIRES_COMMERCE_DB`, which turns `PostgresSuitesRunTest` red if the URL does not reach
the test JVM.

### 13.6 The owner side of an erasure by closure

An owner device whose share a closure erased on its master proof (its personal realm surviving) kept the custody rows,
showed the share as live and retried for good: the relay serves no stop record for such a realm, only `realmErased`.
- **Relay:** `RealmEnds.stop` and `.cancel` answer `erased` for a held stop whose realm `isErased`, without storing it: the
  record stays held, so the sweep still comes for the bytes a closure may have left. ⚠⚠ A **cancelled** record stays cancelled: marked erased, `standing` would serve its signed
  deletion and members would delete their copies on a stop the owner undid, where a closure only ever asks them (R6).
- **Owner device:** with no stop row (or a cancelled one), `realmErased` ends the share there as a released stop does: a
  `RealmStop` saved `released` (synced, so every owner device ends its copy), then the usual cleanup. ⚠⚠⚠ **Nothing is
  signed and nothing is asked** (from this PR's own review): a deletion signed on the relay's unsigned word would go to
  commerce's release, which forwards it to the relay for a realm it has not released, handing a lying relay a genuine
  master-signed stop that `standing` would serve to members, who delete their copies on it. Commerce released the realm
  itself when the relay reported the erasure. A held stop ends on the stop route's own `erased` for its deletion.
  Residual in §10.2.

### 13.7 A re-invitation is never spent as a re-key

A device whose access ended deletes its member key locally, and a synced membership row can come back without it. A grant
shipping a member key was then read as a pure re-key (`shipsAnotherAuthority` answered `false` with no key stored), and the
destructive pickup spent the re-invitation. Now shipping a member key where none is stored counts as another authority;
with no stored key there is nothing to judge, so the grant goes to the leftover rule and joins. The new op
`GetEndedSharedRealms` (`sync-service`, one baseline line, no version moves) names the member realms `isEnded` keeps down,
and Drive leaves them out of *Shared with me* (an older Control: every membership is listed, as before). ⚠ Cost: on a
member device whose membership row synced before its member key, a double grant's leftover arriving in that moment is
read as an invitation (§10.2's leftover residual). Pinned by `aMembershipRowThatCameBackWithoutItsKey_doesNotSpendAReinvitation`
and `anEndedFolderWhoseMembershipCameBack_isNamedEnded_untilANewKeyArrives`.

### 13.8 No personal-stream fallback

`RealmRegistry.realmForDataId` routed a key `"<realm id>::…"` whose realm had no runtime (mid-stop, ending, not yet
restored) to the personal realm, so a `SharedFile` saved then was sealed into the owner's personal stream. A key whose
namespace has a realm id's shape (64 lowercase hex) and no runtime now routes nowhere (`isUnroutable`); the block, delta,
describe and content paths refuse it. A namespace of any other shape stays personal. Pinned by
`aSaveForAnUnregisteredSharedRealm_isEmittedNowhere`. Tombstones too (`WireIdResolver.resolve` answers nothing for such a
key, from the review): a delete of such a row is not named under the personal key.

### 13.9 Deploy order, and the rollback runbook

⚠⚠ **Relay, then commerce, then clients.** The relay's `cancelledNow` and the `erased` answers come first; an older relay
leaves two devices able to both restore, as before. Commerce's fix is independent of both and is the urgent one (§13.1).
No migration in this round: no stored shape changes on the relay or in commerce, no service version moves.

⚠⚠ **Before rolling commerce forward after a rollback past SL-7, purge `realm_closure_due`** (`DELETE FROM
realm_closure_due;`). The SL-6 image's reservation does not clear due rows and its `eraseAccount` deletes allowance rows,
so a share deleted under SL-7, reclaimed during the rollback and deleted again would come back due with the **first**
deletion's time and be erased although its owner returned in between. The purge fails safe: a share deleted before the
rollback is kept for ever, as before SL-7, until its owner's next deletion. (`sharedRealmClosures` already drops a due row
beside a live allowance, §7.5; this is the case it cannot see.) Also in `how-to/deploy-commerce.md`.

### 13.10 Smaller fixes

- *Leave* and *Remove from this device* no longer stamp `revokedAt` with this device's clock, which the leftover rule
  compares with times owner devices signed: a leave records none and learns the owner's revocation time from the signed
  record (a grant meanwhile stays out of sight), and a removal as unavailable records the grant's own capability time.
- `ShareAvailabilityTracker` reads a closing notice against its record's expiry, asks again when it expires, and backs
  off a check the relay did not answer (2 minutes, doubling, at most an hour) rather than asking every tick.
- The cancel route's `410` is no longer acted on directly: only the stop route's `erased` for the row's own deletion
  deletes the copy and custody (§6.4's rule); otherwise the hold stands and the next cycle asks.
- `standing` serves the closure notice to the master key and current members only, never a revoked authority (decided):
  a removed member's access already ended, and the notice would tell them when the owner's account closed. A removed
  member's app names the master key too, so a revoked authority named beside it refuses the notice as well. ⚠ A modified
  app that names the master key alone still learns it: that key is no secret from anyone who was ever a member.

### 13.11 The SL-8 run's defects (the real-device run on `0c1d0d79`, its record in the SL-8 branch)

Fixed here, each with a test that fails without it:
- **D9 and D12, one cause: the reconciler's guard 3 kept a stale pull count.** Its mark held the realm runtime's pull count,
  but a realm that re-registers (a re-admission, a grant's register, a rotation, an undo's restore) gets a new runtime
  whose count starts again at 0. Every pass then waited until the new runtime had pulled as often as the old one: on an
  idle device, minutes to most of an hour, and only a Control restart cleared it. That is the stalled first add after the
  failed share (D9) and the move and rename that waited for a restart (D12). The mark now names the runtime it was read
  from; a new runtime takes a fresh mark. ⚠⚠ The reclaim backfill (`SharedRealmFiles.caughtUp`) had the same mark and the
  same stall, fixed the same way (from this round's review; `aReRegisteredRuntime_doesNotHoldTheBackfillBack`). ⚠ The
  pause itself was already re-checked when the retried share's rows and
  mount landed (pinned too). Pinned by `aReRegisteredRuntime_doesNotHoldPassesBack_untilItPulledAsOftenAsTheOldOne` and
  `aShareThatFailedAndWasRetried_isNotLeftPaused`; the system run of a rename and a move after the backfill settled
  (`aRenameAndAMove_afterTheBackfillSettled_reachTheMember`) was green before and after: the stepped harness never
  re-registers mid-run.
- **D8:** an open *Shared* screen re-polls the grant mailbox and *Shared with me* every 30 s (Control's own cadence)
  while it is shown, so a grant posted meanwhile becomes a card without a relaunch.
- **D15:** an owner device renews each owned share's record once under every commerce session it has not renewed under
  in this process, whatever the half-life. A sign-in after a self-service deletion thus proves the master key at once,
  and the granted reservation clears the due row. ⚠ Not for a record renewed within the hour: every process starts with
  no memory of sessions, and on iOS every first-party app runs this, so without the floor each launch of any of them
  renewed every share (from the review). Cost: at most one renewal per owned share per hour, per process.
- **D1:** `ShareFolderIntoRealm` refuses a folder whose content is not on the relay yet as an `InvalidParameter`
  (`Refusal.isContentNotUploaded`, no new composite), and Drive shows the minted key `error_share_content_uploading`
  (*"Some files in this folder are still uploading…"*) instead of the error object turned into a string. Every error on
  *Manage access* (share, grant, removal, stop and undo) is now a catalogue key, never a string (from the review).
- **D5, D6, D10:** an open *Manage access* re-reads the roster (a member who left), the stop's state (an erased share no
  longer offers *Undo*) and the grantable contacts every 30 s and when a handshake completes; a pending invitee is listed
  once; an open shared folder re-reads its listing every 10 s. Each runs only while its screen is shown (`LaunchedEffect`,
  SwiftUI `.task`).
- **D7 (iOS):** Control provisions the route-1 material when onboarding completes too, so Drive no longer shows *Set Up
  Tenshu Control* after a genesis whose phrase step was deferred, and the once-per-process guard is set only once a
  publish succeeds, so a call made before the keys were ready leaves the next foreground free to try. ⚠ Swift only: no
  test, built by `ios-smoke.sh`.
- **D3, D4:** Drive's add sheet no longer offers *Create > File*, which did nothing, and each row takes a tap across its
  whole width.

Left, as residuals:
- **D2:** a share that fails leaves its realm, which the next attempt on that folder reuses (`FolderShareAttempts`); a
  folder never shared again leaves an empty realm and no allowance (nothing was written).
- ✅ **D14, fixed since:** `ACCOUNT_CLOSURE_DUE_ROUNDING_MS` (commerce, **dev mode only**, at most a day; forwarded by
  compose and by `local-commerce-stack.sh` as `TENSHU_LOCAL_ACCOUNT_CLOSURE_DUE_ROUNDING_MS`) rounds the due row's closure
  time to less than a day, so a shortened-grace local run sees its erasure the same day. In production the value is
  ignored and the day keeps the row unlinkable. Pinned by `aDevRounding_roundsTheDueRowsClosureTimeToIt` (both stores)
  and `theDueRounding_isHonouredInDevModeOnly_andNeverPastADay`.
- **D11:** the repeated `dropping MembershipRecord block … unverifiable` lines are log noise, not a defect.
- **The open screens poll.** *Shared* and *Manage access* each read the grant mailbox every 30 s while shown, beside
  Control's own 30 s poll: two or three mailbox reads per 30 s with both open. Nothing pushes these changes yet.
- ✅ Drive's mapping of the share refusal to its key (`shareFailureCopyKey`) is pinned since (`ShareFailureCopyKeyTest`).

