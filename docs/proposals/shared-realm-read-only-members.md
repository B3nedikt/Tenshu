# Shared-realm read-only members — "Can view" by default, "Can edit" opt-in (RO)

**Status:** **Proposal — design only, nothing built** (2026-11-10). Direction set by the
maintainer: a shared folder is **view-only for members by default**, and editing is something
the sharer **turns on per member**. Enforced in **two independent places**: the relay refuses a
viewer's writes, and clients refuse any block not authored by a device entitled to write. Open
decisions are in §8. Decided 2026-11-10: D6 with Q1 (b), D7 (a), D8 (no real shares, so no
legacy handling), Q4 (one mechanism, §4.3), Q3 ("edited by", D9), D10 (no device identity
crosses a share). Open: Q6, a folder-wide activity feed. **§10 (folded in 2026-12-07)** is the
selected design for content-plane manifests, T-R-09 residual 1 (*MA*): readers check a manifest's
bytes against a hash in the authored `SharedFile` row, so manifests need no signature. Its three
decisions were accepted 2026-12-07, and it amends D6 with a removal bound (`removedAtHlc`).

Related: [`shared-realm-membership-grant.md`](shared-realm-membership-grant.md) (GR; its §1
lists write tiers as a v1 non-goal, which this proposal lifts),
[`sync-entity-identity.md`](sync-entity-identity.md) §5b (the A1-signed revocation records,
which shares the credential-chain machinery in §4.3), threat model T-GR-06 and T-GR-08.

---

## 0. Summary

Today every member of a shared realm can write, and nobody but the relay can tell who wrote
what. This proposal adds two roles, **viewer** (default) and **editor**, carried in the
master-signed membership capability, so the relay and every client verify the same signed fact.

- **The relay** refuses pushes, tombstones and content uploads from a viewer's devices. It is
  cheap, and it stops a modified client, but it trusts the relay.
- **Clients** accept a shared-realm block only if it carries an author signature from a device
  whose credential chain ends at the realm master and grants write. That holds even against a
  hostile relay, and it makes authorship attributable to peers for the first time.

The owner's devices are always writers: they are the realm's accepted root of trust (threat
model T-GR-08, maintainer decision 2026-11-10).

## 1. What exists today

- **One symmetric key, no author.** A shared realm's blocks are sealed under keys derived from
  Kr (`DefaultSyncCryptoManager.deriveSharedRealmKeys`). Every member holds Kr. A `SyncBlock`
  carries `blockId, ownerId, hlc, encryptedPayload, targetEntityIdHash` and no author field
  (`services/sync/sync-service/.../SyncBlock.kt`). A `DeleteBlock` carries an HMAC under a Kr-derived key
  (`EnvelopeAuth.verifyTombstone`). Any member can therefore mint a block every peer accepts.
- ⚠ **The threat model overstated this.** A12 said member writes were "signed under each
  member's own A1" and so attributable. They are not: the only signatures on the write path are
  the relay JWTs (`PerRealmDeviceRelay`, `SharedRealmContentBlobStoreFactory`). The relay can
  attribute a push to a device; peers cannot. Corrected alongside this proposal.
- **The relay knows who is a member.** `member_admission` records every member device
  (`MembershipRegistry.isMemberDevice`, added for T-GR-08). It does not know any role.
- **The capability has no role.** `MembershipCapability.message` signs
  `tenshu-member-cap-v2 ‖ realmId ‖ memberAuthorityPub ‖ epoch ‖ issuedAt`
  (`services/sync/sync-service-common/.../MembershipGrant.kt`).
- **`Member.role`** (`OWNER` / `MEMBER`) is a realm-resident display record that any member can
  write. It can never be the enforcement source.
- **A joiner writes into the realm on accept.** `SharedRealmGrantManager.accept` saves the
  joiner's own `Member` row as the D4 acceptance signal. A viewer cannot do that (D7).

## 2. Goals and non-goals

**Goals**

1. A member is a **viewer** unless the owner made them an **editor**. New grants default to
   viewer.
2. A viewer's writes are refused by the relay **and** ignored by every honest client, each
   check sufficient on its own for its threat (§5).
3. Every shared-realm write is attributable to a device and, through its chain, to a member,
   verifiable by peers rather than only by the relay.
4. The owner can change a member's role later without removing and re-inviting them.
5. A viewer's app never queues a write it will be refused for. The refusal shows up as a clear
   "view-only" state, never a retry loop.

**Non-goals**

- Finer tiers (comment-only, upload-only, per-subfolder). Two roles first.
- Defending against a compromised **owner** device (accepted, T-GR-08).
- Undoing damage an **editor** already did. Editors stay trusted with content (T-GR-06), but
  are now attributable.
- Changing personal realms. Every personal-realm device is the same user.

## 3. Decisions

### D1. Two roles; owner devices are always writers

`VIEWER` (default) and `EDITOR` are member roles. The owner's devices (admitted through
`POST /sync/realm` and `/admit-device`) write by construction and carry no role.

### D2. The role lives in the master-signed capability

The capability gains a `role` field under a new domain tag, `tenshu-member-cap-v3`:
`LP(tag) ‖ LP(realmId) ‖ LP(memberAuthorityPub) ‖ LP(epoch) ‖ LP(issuedAt) ‖ LP(role)`.
It is signed by A1 as today. Both enforcement points read the role from here and nowhere else.
`Member.role` gains `VIEWER`/`EDITOR` for display only. The domain tag keeps v2/v3 unforgeably
distinct (the T-GR-07 rule).

### D3. Relay enforcement

At `/sync/realm-member/admit` the relay stores the role with the admission
(`member_admission.role`). On every realm-mutating route, a device that `isMemberDevice` and
whose admission role is `VIEWER` gets **403 `READ_ONLY_MEMBER`**:

- `/sync/push`
- `/sync/push-tombstone`
- `PUT /sync/content/{ref}`
- `/sync/content/declare`
- `/sync/content/reap`
- `POST /sync/grant/{address}`, where the realm is the grantor. Viewers can't invite.

Allowed for viewers: `/sync/changes` (including recording the viewer's signed tip),
`/sync/log`, content `GET`, grant pickup, and self-removal (§D6). The check sits beside the
T-GR-08 guard and reuses `isMemberDevice`.

⚠⚠ *Built ahead for every member, 2026-11-23 (threat model T-GR-10, `refuseMemberWrite`):* no member device can
write yet, since no role exists to allow it, and the answer is **`402`**. An installed client's drain stops on
`402` but retries a `403` per block on every tick. RO-1 must let `EDITOR` through this guard, and may move a
viewer to `403 READ_ONLY_MEMBER` only once every supported client treats that as terminal (D5).

### D4. Client enforcement — authored blocks

Every block emitted into a **shared** realm wraps its payload, **inside the encryption**, in
a new composite `AuthoredPayload(authorDeviceId, authorSignature, inner)`. `authorSignature` is
Ed25519 by the device's realm signing key over
`LP("tenshu/sync/authored-block/v1") ‖ syncBlockCanonical ‖ SHA-256(innerPayloadBytes)`, so it
binds the envelope fields (owner, block id, HLC, target) as well as the content.

- **The `SyncBlock` envelope does not change.** Only clients need the author; the relay never
  reads it.
- It is a distinct payload type, recovered from its wire tag like `FileContentManifestPayload`.
  Personal realms never emit it, so their blocks and stores are untouched.
- **No tombstone change either.** Shared realms don't pull `/sync/tombstones` (T-GR-08); a
  shared-realm delete reaches peers as a sync block, which this covers. If shared realms ever
  pull tombstones, they need authoring first (the T-GR-08 trap).

The signing key is the per-realm device key for members, and A4 for the owner's devices (the
key their relay registration already uses).

A receiver accepts a shared-realm block only if:

1. the signature verifies under `authorDeviceId`'s key; **and**
2. that key has a valid **writer credential** (§4.3): an owner-device delegation, or an editor
   chain `A1 → capability(role = EDITOR) → device binding`, not revoked. The chain is checked
   with the same `MembershipChainVerifier` the relay runs today.

Otherwise the block is dropped and counted in `EnvelopeRejections` under a new kind, `AUTHOR`.
The check runs right after the bound open and **before** `observe(hlc)` and before anything is
written: the same order `decryptAndParse` already uses. A shared-realm block whose payload is
not an `AuthoredPayload` counts as unauthored.

### D5. A viewer's own client refuses writes before queuing

A shared-realm write on a viewer device fails locally with a typed `ReadOnlyMemberError` before
it reaches the outbound queue, and Drive hides the edit affordances for that folder. The drain
treats a relay `403 READ_ONLY_MEMBER` as **terminal**: it drops the item and surfaces it once.
It never retries: a refused write that re-enqueues is the 401-storm shape in `tech-debt.md`.

### D6. Changing a role

- **Upgrade** (viewer → editor): the owner mints a new capability at `epoch + 1` with
  `role = EDITOR` and delivers it through the existing sealed grant mailbox. The member's
  devices re-run `/sync/realm-member/admit`. The relay keeps the highest epoch per authority.
- **Downgrade** (editor → viewer): the owner mints a `VIEWER` capability at `epoch + 1`. The
  higher epoch supersedes the editor one at the relay and at clients. **No Kr rotation**, since
  the member may still read. Removal stays as it is (revocation plus Kr rotation, GR D6).
- **Self-removal** stays allowed for viewers. It is the T-GR-08 "may revoke only itself" rule,
  and moves to the explicit revocation route when §5b ships.
- **Which blocks the old role still covers** (decided 2026-11-10, Q1 (b)). Signatures prove
  *who* wrote, not *when*: an HLC is author-chosen, so "authored before the downgrade" cannot be
  checked from the block alone. So the downgrade capability carries **`downgradedAtHlc`**, the
  owner's realm HLC when it was minted. Clients reject that member's editor-signed blocks above
  it. A downgraded editor can therefore backdate only up to what the owner had seen.
  ⚠ Accepted residual: an edit the editor made offline just before the downgrade, which the
  owner had not yet received, can be dropped.
- **A removal gets the same bound** (decided 2026-12-07, §10.3.4). D4's "not revoked" had none, so a
  device verifying later (a joiner catching up, a reinstall) would refuse every row a since-removed
  editor ever wrote. The revocation record carries an A1-signed **`removedAtHlc`**, and a writer
  credential authorises a block only if every clock it merges at is at or below its bound
  (`downgradedAtHlc`, `removedAtHlc`, or none while it stands). Both bounds are minted as
  `min(owner's realm HLC, owner's wall clock)` so an editor cannot inflate them (§10.3.7, I3/I4).

### D7. The acceptance signal moves out of the realm (decided 2026-11-10, option (a))

*Built 2026-11-11, ahead of RO-1 — as-built in [`shared-realm-membership-records.md`](shared-realm-membership-records.md) §10.*

A viewer cannot write its own `Member` row. The relay sees ciphertext, so it can't make an
exception for one entity type. So acceptance travels **back through the grant mailbox**, as a
sealed acceptance to the owner (the pairing-response shape), at a second address derived from
the same handshake secret (a distinct HKDF `info`). The **owner writes the member's `Member`
row**. That is better anyway: the member list becomes owner-attested rather than self-asserted.
Editors use the same path for uniformity.

Options considered:

- **(b) The relay admits one write at join.** Rejected: the relay can't see what is written, so
  a modified client gets one arbitrary write.
- **(c) No signal.** Rejected: the list could only show "invited".
- **(d) Ask the relay which grants have admitted devices.** Rejected: the relay could claim an
  acceptance that never happened.
- **(e) The relay keeps the A26-signed `MemberDeviceBinding` from `/sync/realm-member/admit`;
  the owner fetches and verifies it.** The serious alternative: unforgeable, and no new joiner
  protocol. Not chosen because it needs the relay to store bindings and can carry only signed
  fields, no display name.
- **(f) Over the contact service's mailbox.** No gain over (a); couples joining to contacts.

### D8. Existing grants — none to carry (decided 2026-11-10)

The maintainer confirmed there are **no real shares** to preserve. So there is no legacy path:

- v3 **replaces** v2 at every mint and verify site, with no dual-accept window. That is the
  T-GR-07 / F4 precedent, which also shipped with 0 `member_admission` rows.
- No v2-means-editor rule, and no data migration of grants, admissions or `Member` rows.
- Every grant is minted v3, `VIEWER` unless the owner picks "Can edit".

⚠ If real shares exist by the time RO-1 ships, this decision must be revisited. Check production
`member_admission` / `member_revocation` row counts first, as F4 did.

### D9. Drive shows who edited (decided 2026-11-10, Q3)

In a shared folder, Drive shows the **member** who made each change, in two places:

- **File rows:** the last editor ("Edited by Bob"), next to the existing modified time.
- **The file's Activity list** (`FileActivity`, the details screen, from `FileModification`):
  every entry gains its author. No separate per-file list, since it would show the same events
  twice.

Two rules:

- ⚠⚠ **The author comes from the verified `AuthoredPayload` (D4), never from
  `FileModification`'s device field.** That field is written by the writer, so in a shared
  folder it is a claim, not a fact. An entry whose stated device differs from the verified
  author is shown as unverified, never under someone else's name. Until RO-3 enforces, entries
  without a verified author show no author at all.
- **Resolve to the member, not the device.** `FileActivity.deviceLabel` resolves against the
  viewer's own `Device` rows, so another member's device falls back to a raw id. In a shared
  folder the label is the member's owner-written `Member` name (D7), reached through the
  device's `WriterCredential`. The device name is added only for the viewer's own devices.
  No raw-id fallback for anyone else's device (today's `deviceLabel` fallback).

Owner devices resolve to the owner's **share name** (D10). Personal realms are unchanged.

### D10. No device identity crosses a share (decided 2026-11-10)

A member learns the owner, and every other member, **only by their public share name**, never
by a device name or a device id that links to their personal realm.

- **Owner devices get per-realm device keys** in a shared realm, as members already do (GR D2).
  Today `SharedRealmBootstrapper.admitKnownDevices` registers them with their **personal** A4,
  so the device ids members see in `peerTips`, and would see in `WriterCredential`s and
  `authorDeviceId`, are the owner's personal device ids. With per-realm keys, every id inside a
  share is realm-local and unlinkable. The master signs a delegation over the per-realm key, as
  `/admit-device` does today. No shares exist, so there is nothing to migrate (D8).
  ⭐ This also closes the A12 residual "a device's single A4 authenticates to two `ownerId`
  streams ⇒ the relay can build a co-membership graph" for owners, which was the deferred
  mitigation there.
- **The owner's `Member` row carries the owner's share name.** It is the name shown to members
  (D9) and chosen when sharing. Today `ensureOwnerMemberRow` writes `displayName = ""`.
- **Shared-realm writes carry realm-local ids only.** Checked 2026-11-10:
  - *File history does not leak.* `FileModification` rows are keyed by personal path and stay in
    the personal realm. Shared folders hold `SharedFile` rows, which have no device field, and
    `ShareFolderIntoRealm` is their only writer today.
  - ⚠⚠ *The block HLC does leak.* `SyncObserver.generateSyncBlock` routes a shared-realm entity
    to its realm but stamps it with the **personal** `syncManager.hlcManager`, whose node id is
    the personal device id. It is clear on the envelope, seen by the relay and every member, for
    owners and members alike (threat model T-GR-05, amended). Fix: tick the realm's
    `HLCManager(realm.deviceId)`, which today exists only on the ingest side. ⚠ The HLC device id
    also drives own-echo detection and LWW tie-breaks, so the change needs its own tests. For
    owners it is only realm-local once they have per-realm keys (above).
- **Display:** never show another principal's device name or id. Their share name only.

## 4. Wire, schema and key material

### 4.1 Versions (House Rule 9)

- **Capability v3** is a relay wire change: `RELAY_PROTOCOL_VERSION` **2 → 3**. ⚠ Not 1 → 2: protocol 2 is
  already taken, by device-access revocation (`sync-entity-identity.md` §5b R2b, where a `Device`
  tombstone became plain data). Per D8 the relay
  stops accepting v2 capabilities, so a client still on protocol 1 cannot admit a member. That
  is acceptable while there are no shares; clients move in lockstep as usual.
- **`AuthoredPayload`** is a new payload type, inside the ciphertext. No existing composite
  changes shape, so there is no `SyncBlock` / `DeleteBlock` reshape, no relay change, and no
  personal-realm migration. It still lands with what House Rule 9 asks of a new type: the
  `SchemaShapeBaseline` regeneration, plus whatever version step
  `SchemaShapeBaselineEnforcementTest` names. Older clients cannot parse it, which is fine with
  no shares (D8) and lockstep clients.
  ⚠ Putting the author on the envelope instead was the first draft's choice. It would have
  reshaped `SyncBlock` / `DeleteBlock` for **every** realm, a House Rule 9 migration for personal
  data, to expose a field nothing on the relay reads.
- **`removedAtHlc`** (D6, §10.3.4) joins `MembershipRevocation` under a new domain tag. The relay
  rebuilds and verifies that record from the `/revoke` body, so it changes the route's body and auth
  message: it is in the same protocol **2 → 3** scope as capability v3.
- **`member_admission.role`**: a new column, no backfill (D8: no rows to carry). It is still a
  relay schema change, so it needs the relay's own table-version step.

### 4.2 Personal realms

Personal realms neither emit nor check author fields. All their devices are one user, and
their tombstones already verify under the personal key. This keeps the cost to shared realms.

### 4.3 Writer credentials reach clients

The relay registry is not client-visible, so a verifier needs the chain in-realm. Each writing
device publishes, once, a self-certifying **`WriterCredential`** record into the realm:

- for an owner device: the master-signed device delegation;
- for an editor device: the capability plus the device binding.

It is verified by its chain, not by who pushed it, so it needs no prior credential.

**One mechanism with §5b (decided 2026-11-10, Q4).** "One" means one **verifier** and one
**revocation source**, not one data structure:

- **`WriterCredential`s stay self-certifying records**: a set, order-free, needing no freshness.
- **Every check of them**, writer or device, consults **one revocation source**: §5b's
  **append-only set of A1-signed removal and downgrade records**, synced in the realm. Each is
  self-certifying and order-free; supersession is by epoch.

*Amended 2026-11-10:* the maintainer shrank §5b's R6. The linear, versioned, compare-and-swap
roster chain with fork detection is dropped for this append-only record set. Accepted trade-off:
no freshness guarantee, so a relay can withhold a revocation or downgrade record and a client
keeps trusting the old credential until it arrives. The chain could not fully prevent
withholding either.

Why not one structure: credentials and revocations stay separate sets, so adding an editor or a
device never touches the revocation records, and personal realms never carry a shared-realm-only
concern. Why not two mechanisms: two security-critical verifiers drift. The only gain would be
shipping independently.

## 5. Threat model impact

| Threat | Today | After RO-1 (relay) | After RO-3 (clients) |
|---|---|---|---|
| Viewer edits or deletes via modified client | possible (T-GR-06) | refused by the relay | ignored by clients too |
| Hostile relay injects a block into a shared realm | accepted if Kr-sealed | unchanged | dropped: no valid author |
| Relay + viewer collude | possible | possible | dropped |
| Editor corrupts content | possible, relay-attributable only | unchanged | still possible, **peer-attributable** |
| Owner device compromised | full compromise | unchanged (accepted) | unchanged (accepted) |
| Viewer evicts devices (T-GR-08) | stopgap guard | viewer can't push tombstones at all | — |
| Key holder + relay forge a content-plane manifest (T-R-09) | possible | **still possible** | still possible until MA-2 (§10), then refused |

Amendments, landing with the code (House Rule 2):

- T-GR-06 narrows to editors.
- A12's attribution claim is corrected (done with this proposal).
- A new entry for the authored-block check, and its residual: an editor's pre-downgrade blocks,
  pending §8 Q1.

⚠⚠ **Authored blocks alone do not cover content-plane manifests.** A manifest is a content blob,
not a `SyncBlock`, and is authenticated only by the realm key. Readers refuse a manifest whose
`fileId` differs from the id they asked for (T-R-09, 2026-11-22), which stops a relay with no keys
swapping two files. It does not stop a **viewer, or a removed member holding a retired key**, working
with the relay to forge a manifest with the right `fileId`. **§10 closes it**: the authored
`SharedFile` row carries the content's hash and size, and readers check the bytes against them. It
protects nothing before RO-3 enforces.

## 6. Phases

| Phase | What ships | Enforcement |
|---|---|---|
| **RO-0** | Sign-off on D6–D8 and Q1–Q4 | — |
| **RO-1** | ~~D10 owner per-realm device keys + realm-local ids~~ and ~~D7 mailbox acceptance~~ (both built ahead, with device-access revocation); capability v3 with role; `member_admission.role`; D3 relay refusals; D5 local refusal + terminal 403; Drive "Can view" default / "Can edit" toggle; D6's `removedAtHlc` (§10.3.4); relay protocol **2 → 3** | relay |
| **RO-2** | Authored blocks emitted by every writer; `WriterCredential` publication; client verification in **count-only** mode (`EnvelopeRejections.AUTHOR`, nothing dropped) | relay (clients measure) |
| **RO-3** | Clients **drop** unauthored or unauthorised shared-realm blocks; relay protocol min raised so every supported client emits | relay + clients |
| **RO-4** | Role change UI (D6); D9 "edited by" on file rows and in Activity (needs RO-2's verified authors) | relay + clients |
| *RO-5 (optional)* | Folder-wide activity feed (Q6) | — |

The manifest work rides on these phases: MA-1 ships in the same release as RO-2, and MA-2 enforces
after RO-3 (§10.8).

RO-1 alone delivers the user-visible feature with relay trust. RO-2 then RO-3 add the guarantee
that survives a hostile relay. The count-only phase exists so a missed emit path shows up as a
counter, not as silently dropped edits.

## 7. Audit — every path that writes into a shared realm from a member device

Each must be refused for viewers (D5) and signed for editors (D4) before RO-3 enforces:

- [x] `SharedRealmGrantManager.accept` → own `Member` row — gone: D7 is built, so the owner writes every `Member` row
- [ ] Drive file create / rename / move / delete inside a shared folder
- [ ] content `PUT` / `declare` / `reap` from a member (`SharedRealmContentBlobStoreFactory`)
- [ ] ⚠⚠ content-plane **manifests** (`emitFileContent`, `shareContentToRealm`): not `SyncBlock`s, so
      RO-2/RO-3 do not sign or verify them. Readers must check them against the authored row (§10)
      before RO-3 can claim a viewer cannot change file bytes (§5, T-R-09)
- [ ] derived data minted on a member device for shared files: thumbnails
      (`drive-synced-thumbnails.md`), previews, inference labels. A viewer's device must keep
      these local, never push them into the realm.
- [ ] any observer that `saveData`s into a shared realm's store on `SYNC_INGEST`
- [ ] tips (`/sync/changes`): allowed; carry realm-local ids once D10 lands
- [ ] D10: every field in a shared realm that names a device (`FileModification`, `Member`,
      tips, credentials) holds a realm-local id, never a personal one

## 8. Open questions

- **Q1 — a downgraded editor's earlier blocks.** *Decided: (b)* (D6). Options were:
  - (a) keep every block signed under the editor credential (simple; a downgraded editor can
    backdate);
  - (b) the downgrade carries the owner's observed realm HLC, and clients reject editor blocks
    above it (bounded by what the owner had seen);
  - (c) blocks accepted before the downgrade arrived stay, and later arrivals are dropped
    (order-dependent across peers).

- **Q2 — legacy grants:** *decided* (D8). There are none.
- **Q3 — "edited by":** *decided* (D9).
- **Q6 — a folder-wide activity feed** ("Bob changed 3 files this week") in the shared folder's
  screen. A per-file list can't answer that. Same verified-author source as D9; optional RO-5.
- **Q4 — one mechanism with §5b:** *decided* (§4.3). One verifier and one revocation source, the
  append-only A1-signed records; credentials stay separate self-certifying records.
- **Q5 — where the author fields live:** *resolved in the draft* (D4): inside the encrypted
  payload as `AuthoredPayload`, not on the envelope.

## 9. Not changed

- Kr custody, rotation on removal, and the grant mailbox.
- Personal realms.
- The relay's realm-agnostic data plane: the role check is a gate on who may write, not a
  separate endpoint family.

## 10. Content-manifest anchoring (MA): file bytes against a hostile relay

**Design only, nothing built** (2026-11-22; folded in here 2026-12-07, decisions in §10.11 accepted
the same day). Closes, once built with RO-3, residual 1 of the 2026-11-22 manifest-substitution
amendment to threat model **T-R-09**. It depends on D4, D6 and §4.3 and is only meaningful beside
them, which is why it lives in this doc. Background:
[`sync-envelope-authentication.md`](sync-envelope-authentication.md) §3.2 and §3.5,
[`file-content-addressing.md`](file-content-addressing.md) §3.4.

### 10.0 Summary and recommendation

A reader now refuses a manifest whose `fileId` differs from the content it asked for. A holder of the
shared realm key, working with the relay, can still seal a manifest with the **right** `fileId` that
lists chunks of their choosing.

**Recommendation: do not sign manifests. Treat a manifest as an untrusted locator, and check it against
a content anchor in the authored row.** The anchor is `(contentId, contentHash, contentSize)`. A
`SharedFile` already carries the id. It gains the other two, and RO-2/RO-3 sign the row they sit in.

| Question | Answer | Section |
|---|---|---|
| What is signed, by which credential? | The `SharedFile` row, by D4's `AuthoredPayload`, with the writer's per-realm device key. No new signature, key or credential. | §10.3.1 |
| How does a non-author re-wrap on share? | It does not need the author. It re-wraps the CEK as today, computes per-chunk digests in memory, and signs its own `SharedFile` row, whose anchor comes from the personal `File` row. | §10.3.3 |
| How is a manifest from before a downgrade or removal judged? | It is not judged by time at all. Any manifest whose bytes fold to the row's hash is valid, whoever sealed it. The **row** is judged by time, with D6's bound. | §10.3.4 |
| Does binding `wholeFileHash` to a row close the gap without a signature? | For a file read to its end, yes, once RO-3 enforces. Not for a seek or a prefix, which members' video and text previews use. So shared manifests also carry per-chunk digests that fold to the row's hash, still with no new signature. | §10.3.6, §10.4 |
| Migration? | `SharedFile` reshapes (file service 3 → 4, §10.7), and new shared manifests use a new subtype. Stored personal manifests never change. MA needs no relay change of its own; the removal bound it asks of RO-1 travels in RO-1's protocol 2 → 3. | §10.6, §10.7 |

⚠⚠ **This adds no protection before RO-3.** Until clients drop unauthored blocks, the same key holder
can rewrite the row as well as the manifest. T-R-09 residual 1 stays **High** until MA-2 ships.

⚠⚠ **D6 needed one change for this to work (§10.3.4), now made there.** D4 refuses a block from a revoked credential, with
no time bound for a *removal*. Read literally, every file a removed editor ever wrote disappears on the
next device that verifies it. A removal needs the same HLC bound a downgrade already has.

⚠⚠ **An anchor is only as good as the ingest path that stores it.** The design rests on the four ingest
rules in §10.3.7. I1 and I2 are built (threat model T-GR-09). I3 and I4 are owed before MA-2 claims anything.

### 10.1 The gap

An honest relay now refuses every write from a member device (T-GR-10), so each attack below needs the
relay's cooperation.

| Attacker | Today (after the `fileId` check) | After MA-2 + RO-3 |
|---|---|---|
| Relay alone, no keys | Can swap, withhold or corrupt. A swap is refused. | Unchanged: refused or unavailable |
| Viewer + relay | **Forges any shared file's bytes** | Refused: no authored row vouches for them |
| Removed viewer holding a retired key + relay | **Forges**: the retired keyring has no time rule on manifests | Refused, same reason |
| Downgraded or removed editor + relay | **Forges** | Must backdate a *row* inside D6's window (residual R1, §10.9) |
| Current editor | Can change content (T-GR-06) | Still can, now attributable |
| Owner device compromised | Full compromise | Unchanged, accepted (T-GR-08) |

Personal realms are out of scope. Every key holder is one of the user's own devices, rows there are not
authored, and the personal realm never rotates keys (threat model, "CORRECTED 2026-08-21"), so a revoked
device is contained only by losing relay access. An anchor would not change what such a device can forge.

### 10.2 Code facts that shaped the design

Re-read on master at `53418f24f` (2026-11-23). Two later changes are folded into the rows below
(2026-12-07): PL1b's `SharedFile.Size`/`ModifiedAt` slots and new `SharedFile` writers, and CS-3a's
synced extracted text.

| Fact | Consequence |
|---|---|
| `File.ContentHash` is the same `IncrementalSha256` chain as the manifest's `wholeFileHash`, stamped once at upload (`UploadFileImplementation`) | A personal row already commits to its bytes |
| `SharedFile` has `contentId` but no hash or size, and `FileBytesPropertyWriter.resolveContentHash` answers only for a `File` | The shared-realm gap is two missing fields |
| New bytes always mint a new `contentId`; an unchanged overwrite keeps it | `contentId → hash` never legitimately changes |
| A re-emit (`ContentRepair`, a revive) mints a **fresh CEK and new chunk refs** under the same id, with no row write | A row cannot commit to ciphertext, only to plaintext |
| `shareContentToRealm` rewrites `wrappedCek` and `propertyId`, and works with no plaintext on the device | An author's signature over the manifest could not survive a share |
| D10: no device identity crosses a share | Nor may a personal device's signature be carried into a realm |
| `SharedFile.Data` is the only content-bearing property written into a shared realm (`Member` and `MembershipRecord` carry no content; a shared file has no thumbnail rungs). Still true after CS-3a: synced extracted text is a slot on the personal `File` only, and `FileBytesPropertyWriterTest.aTextSlotOnASharedFile_hasNoAddress` pins it | One anchor covers every shared-realm manifest. ⚠ **Standing rule:** a second content-bearing slot on `SharedFile` (shared text, shared rungs) needs its own anchor in the row, or it reopens T-R-09 for its bytes |
| `SharedFile` is written by `ShareFolderIntoRealm`, by `ShareReconciler` (which also rewrites an older row once to add PL1b's slots), and re-saved whole by `SharedRealmFiles`' rebuilds and `RealmRewrapPass`'s key-rotation re-save, some of which read a bare composite. The same pass writes a key-scoped copy of each manifest (`KeyScopedManifests.ensureCopy`), a third manifest writer beside the emit and the share | Every one of those writers must carry `contentHash`/`contentSize` across, the trap PL1b already hit for its own slots (`drive-shared-placements.md` §4.3). A re-save that drops them turns the file unreadable at MA-2 |
| PL1b gave `SharedFile` a `Size` **slot** (`tenshu/file/sharedFile/size`) for listings, at file service v3 | It is display data, not the anchor. It does ride in the same signed block (a member reads it after a real relay sync, `SharedFolderMemberContentSystemTest`), but a bare-composite re-save can drop a slot, and the anchor must not be droppable (§10.3.1). MA-1 keeps `contentSize` as a field; whether the slot can then be derived from it is MA-1's call |
| `StreamingContentSession` folds the hash only for a reader going in order, and compares it with the **manifest's own** hash; the chunk key also comes from the manifest | A forged manifest passes its own stream check |
| Members stream shared files (`SharedFileViewModel`): video through a seeking player, and text as a 128 KiB prefix | Neither reaches the last chunk, so a whole-file hash cannot protect them |
| `ReadSharedFile` returns whatever is at `/.shared/<realm>/<fileId>` after the resolve, **even if the manifest was refused** | A refusal can silently serve older bytes (§10.3.2) |
| `describe` replaces a content's whole ref set; the backfill is personal-only and `shareContentToRealm` describes nothing | A forged ref list has no route to `describe` in a shared realm today (§10.4) |
| `SyncObserver.resolveContent` and `shareContentToRealm` parse manifests with a bare `BinaryParser`, skipping `PayloadUpcaster` | Reshaping `FileContentManifestPayload` in place would break those paths on stored manifests (§10.6) |

### 10.3 Design

#### 10.3.1 What is signed, and by which credential

```
SharedFile (file service v4) gains two optional trailing fields:
  contentHash : string   // IncrementalSha256 chain of the plaintext, lower-case hex
  contentSize : int      // plaintext length in bytes
```

Both are absent on a folder and on a row from before MA-1. They are **fields**, not value properties
(named slots). Either kind travels in the same entity block, under the same D4 signature and LWW save,
so that is not the reason (corrected 2026-12-07). The reason is the re-save path: several `SharedFile`
writers read the row as a bare composite and save it whole (§10.2), and a bare read drops slots, the trap
PL1b's own slots hit. A positional field cannot be dropped that way, so `contentId`, hash and size cannot
come apart.

The signature is exactly D4's, unchanged:

```
authorSignature = Ed25519(device realm key,
    LP("tenshu/sync/authored-block/v1") ‖ syncBlockCanonical ‖ SHA-256(innerPayloadBytes))
```

The row is inside `innerPayloadBytes`, so the signature covers the anchor together with the block's owner,
HLC, target and author. It does not by itself tie the row's own key to the realm it arrived in: rule I1
(§10.3.7) does that. The verifying key is the writer credential of §4.3. **The manifest stays a plain AEAD
under the realm identity key and carries no signature.**

#### 10.3.2 The reader rule

Applies to every read of shared-realm content. `resolveContentAnchor` is one read of one row, replacing
the separate `resolveContentId` and `resolveContentHash` calls so the pair cannot straddle a write.

```
anchor = resolveContentAnchor(entityId, propertyId)     // refuse if null or incomplete
manifest.fileId        == anchor.contentId              // the existing ifManifestOf
manifest.propertyId    == propertyId
manifest.wholeFileHash == anchor.contentHash
manifest.totalSize     == anchor.contentSize
manifest.chunkCount    == max(1, ceil(anchor.contentSize / chunk stride))
then reassemble as today; promote only if the fold of the BYTES == anchor.contentHash
```

- The comparisons are not the security check, because a forger can copy the row's hash into a manifest.
  **The fold over the decrypted bytes is the check.** The comparisons only stop a wrong manifest before
  any chunk is fetched.
- **A forged manifest must not exhaust the device.** `getChunk` reads a whole body, and `apply` checks the
  size only after its loop. The read caps each ciphertext at the chunk stride plus AEAD overhead, and
  aborts as soon as the plaintext passes `contentSize`.
- `propertyId` is compared because `apply` chooses its output path from the manifest's own value, and
  only the stream path checks it today.
- **`apply` takes the anchor and derives its path from it**, rather than re-reading the row after the
  check. Otherwise a row write between the two reads promotes bytes verified for one content onto
  another's path.
- **A refusal follows the T-R-09 rule.** The file is unavailable, nothing is written, and it is not read
  as a missing manifest: no `ContentRepair`, no re-upload, no delete. It counts in `EnvelopeRejections`
  under a new kind, `MANIFEST_ANCHOR`.
- ⚠⚠ **A refusal must not serve older bytes.** `ReadSharedFile` reads a path keyed by `fileId` alone, so
  after a refused update it returns the previous version as if current. The local path becomes keyed by
  `(fileId, contentId)` in both `FileBytesPropertyWriter.resolveExternalPath` and `ReadSharedFile`, which
  spell it separately today. A file at that path has then passed the gate for that content, by
  construction.

#### 10.3.3 Sharing when the sharer is not the original author

The sharer is often not the uploader. It may be another of the user's devices, and it may never have
held the plaintext. Nothing here needs the original author:

1. **Pre-flight.** `requireContentAddressed` also requires the personal row's `ContentHash` and `Size`.
2. **Row.** Each leaf `SharedFile` copies its anchor from the personal `File` row, never from the manifest.
3. **Re-wrap.** `shareContentToRealm` takes the expected anchor and compares the personal manifest's hash
   and size with it **before copying any chunk**. On a mismatch it returns `false`. It then copies chunks
   and re-wraps the CEK as today. While copying, it decrypts each chunk **in memory** to compute its digest
   (§10.3.6), folds the digests in order, and writes no manifest unless they reach the anchor's hash. Copies
   can still overlap, because a digest depends only on its own chunk, and no plaintext reaches disk.
4. **Signature.** The `SharedFile` row is signed by the sharer's per-realm key, like any write. What it
   asserts is "this realm's file is this content", which is what the sharer knows. No personal device
   identity enters the realm (D10).
5. **Failure is reported.** `ShareFolderIntoRealm` discards `shareContentToRealm`'s result today, so a
   failed copy leaves a row members can never open. The op must surface it.

A viewer never reaches this path (D5), and the relay refuses its content writes (D3).

#### 10.3.4 Downgrades, removals and retired keys

A manifest has no HLC and does not need one, because its validity no longer depends on who sealed it:

| Manifest | Row | Verdict |
|---|---|---|
| Sealed under a retired key, bytes fold to the row's hash | Valid | **Accepted.** This is every file written before a rotation |
| Sealed by a removed member, bytes fold to the row's hash | Valid | **Accepted, harmless.** They re-published the same bytes |
| Sealed by anyone, bytes do not fold | Valid | **Refused** |
| Anything | Refused by RO-3 at ingest | Never reaches the store |

So the retired keyring stays on manifests with no time rule, and that stops being a hole: opening a
manifest no longer confers any trust.

**The row is what gets judged by time**, under two rules that must both pass:

- **D-c** (`sync-envelope-authentication.md` §3.5): a block under a retired key needs
  `hlc.physicalTime < retiredAt + 5 min`.
- **The credential's bound** (D6): an editor-signed block is accepted only at or below the bound.

⚠⚠ **Required amendment to RO.** D6 gives a downgrade a bound (`downgradedAtHlc`). A **removal** has none:
`MembershipRevocation` signs a wall-clock `revokedAt` and no HLC, and D4 requires the credential to be
"not revoked". Taken literally, a new member catching up, or a reinstalled device, would refuse every row
a since-removed editor wrote, and those files would vanish. The fix is one rule for both:

```
a writer credential authorises a block iff EVERY clock it merges at is <= bound
  bound = downgradedAtHlc  for a downgrade
        = removedAtHlc     for a removal (new, A1-signed)
        = none             while the credential stands
  minted as min(the owner's realm HLC, the owner's wall clock)
```

`removedAtHlc` joins the revocation record under a new domain tag in RO-1, beside capability v3, and an
owner device's delegation needs the same bound. D8's "no real shares" means nothing has to be carried.
Rules I3 and I4 (§10.3.7) explain the "every clock" and the `min`.

#### 10.3.5 Re-emit and repair

An anchor names plaintext, so a re-emit under a new CEK and new chunks stays valid with no row write.

`resolveContentHash` must now answer for a `SharedFile`, and a shared-realm emit must set
`verifyWhileStreaming` and write the per-chunk digests, so a device holding wrong bytes publishes nothing
instead of publishing a manifest every reader refuses. The re-wrap after a key rotation is built
(`RealmRewrapPass` with `KeyScopedManifests.ensureCopy`, `shared-realm-lifecycle.md` SL-3). Its KDoc
already names this residual. It leaves the anchor valid, but the key-scoped copy must carry
`chunkDigests` across, and the reader rule (§10.3.2) must cover a manifest read at the key-scoped ref
as well as the plain one.

⚠ `ContentRepair` lists `SharedFile.DATA_PROPERTY_ID` but finds its path through `File.Field.PATH`, which
a `SharedFile` does not have, so a shared file is not actually repaired today. MA neither depends on that
nor fixes it. Whoever makes it work inherits the two requirements above.

#### 10.3.6 Streams

A member's player seeks and a text preview stops early, so neither can wait for a whole-file fold. The
existing hash chain already commits to per-chunk digests, so a shared manifest carries them:

```
d_i = sha256(plaintext chunk i)
H_0 = 32 zero bytes;   H_i = sha256(H_{i-1} ‖ d_i);   H_n must equal anchor.contentHash
```

- **At open:** the list has exactly `chunkCount` digests and folds to the row's hash, with no bytes
  fetched, and `totalSize` equals the row's `contentSize`.
- **On every chunk:** `sha256(plaintext) == d_i` before any byte of it is returned. A seek to chunk K needs
  only `d_K`.
- **No digests, no stream.** A shared-realm stream over a manifest without a valid list refuses to open,
  on both the content-addressed and legacy branches. The session's in-order gate stays as a second check.

The cost is 32 bytes per 2 MiB chunk and one SHA-256 per chunk read. The wire type is in §10.6.

#### 10.3.7 The ingest rules this design rests on

The anchor is trusted because it is in a row that passed ingest, so ingest must hold these. Each has or
gets a guard test that goes red when the rule is removed.

- **I1. A realm writes only inside itself (built, T-GR-09).** A shared-realm processor applies a row only
  if its `DataId` key carries that realm's `"$realmId::"` prefix, and a `SharedFile`'s `realmId` field must
  equal it. A valid signature in realm X says nothing about realm Y, or about the personal realm.
- **I2. Shared-file bytes arrive only through a manifest (built, T-GR-09).** A shared-realm processor
  applies no property blocks. That path has neither a fold nor an LWW comparison, so it would make §10.3.2's
  gate optional.
- **I3. Every clock is judged (owed).** The credential bound applies to every clock a block merges at, as D-c
  already does for retired keys: a `DeltaBatchPayload` applies each delta at its own inner HLC. Refusing
  batches in shared realms is equally acceptable, since their emitter is personal-only.
- **I4. A bound cannot be inflated (owed).** An HLC is author-chosen and `HLCManager.update` follows the largest
  it has seen. An editor who gets a far-future block to the owner just before a downgrade would otherwise
  raise the owner's clock, and so the bound. So the bound is minted as
  `min(realm HLC, owner's wall clock)`, and a shared-realm block further ahead than the ten minutes of
  `sync-envelope-authentication.md` D-b is refused before `observe`.

### 10.4 What the row hash closes, and what it does not

| Path | Row hash alone | Status |
|---|---|---|
| Whole-file read (`resolveContentManifest` → `apply`, `ReadSharedFile`) | **Closed**, given RO-3 | MA-2 |
| Stream read to its end (a saved copy, an image, a PDF) | **Closed** once the in-order gate compares with the row's hash | MA-2 |
| Stream with a seek or a prefix (video, text preview) | **Not closed**: it never reaches the fold | Per-chunk digests (§10.3.6), MA-2 |
| Legacy entity-block manifest (a leaf with empty `contentId`) | No anchor | Refused at MA-2. No current writer mints one |
| Property block carrying file bytes | It never meets the gate | Closed by rule I2 |
| Chunk-ref readers (`contentChunkRefs`, `resolveContent`) | **Not closed**: a list cannot be checked without fetching the bytes | Availability only (below) |

⚠ **The chunk-ref readers stay unauthenticated.** A forged list can make `resolveContent` answer
RESOLVABLE, and a `describe` from it would replace the content's real refs, leaving those chunks
reclaimable. Today no path does this for a shared realm (§10.2), and a colluding relay can delete those
bytes directly anyway. **Standing rule: a shared-realm device may `describe` only refs it emitted itself,
or refs from a manifest whose bytes it has folded to the anchor.** Whoever adds shared-content description
inherits this rule.

### 10.5 Alternatives considered

**A. An author signature on every manifest (the framing T-R-09 first suggested). Rejected.**

- It needs its own time rule. A manifest has no HLC, so one must be added, and a former editor can
  backdate it just as they can a block.
- ⚠ **It is strictly weaker than a signed row.** A former editor could sign a backdated manifest for any
  content and hand it to the relay with **nothing in the ordered log**: no row, no LWW contest, no
  attribution visible to peers. An anchored forgery must be a row every peer receives.
- Every re-emit and share would need a fresh signature from a current writer, adding a signing step to
  paths that today write no row.
- A signature cannot survive the share's re-wrap (§10.2), so it would only ever prove "the last writer to
  touch this", which the row already says.
- Its one real advantage is authenticating the chunk-ref list without fetching bytes. §10.4 shows nothing
  needs that today.

**B. Row commits to the ciphertext (a root over chunk hashes). Rejected.** Every repair changes the
ciphertext, so every repair would become a row write by a current writer. That breaks `ContentRepair`'s
no-entity-write design.

**C. Bind the manifest with AEAD associated data.** Stops a keyless relay, which `ifManifestOf` already
does. Does nothing against a key holder.

**D. Both a signature and an anchor.** The signature would add nothing the anchor does not already give.

### 10.6 The digest-carrying manifest type

- ⚠⚠ **Add a new payload type, do not reshape the old one.** A subtype with
  `parent = FileContentManifestPayload.Schema` and one extra `chunkDigests` byte array keeps every
  `as? FileContentManifestPayload` working and leaves stored manifests untouched. An in-place reshape would
  misparse them on the two `BinaryParser` paths that skip the upcaster (§10.2).
- Only shared-realm emits and shares write it. Personal manifests stay as they are, so a personal upload
  keeps its one hash pass, and each share pays one AEAD open and SHA-256 per chunk instead (§10.3.3).
- A client too old to parse the subtype reads it as unreadable, so a stale re-emit could replace it with a
  plain manifest. That is safe: whole-file reads still verify, and streams refuse to open.

### 10.7 Migration

**Stored manifests: none are reshaped.** Personal manifests keep their shape and keys for good. A shared
manifest from before MA still verifies for a whole-file read, but cannot back a stream until it is
republished with digests (below).

**`SharedFile` (House Rule 9).** Two new fields are a positional reshape of a service-owned type:

- Bump `service(FileService.ID, version = 4)` (it is at 3 since PL1b) and register
  `schemaMigration(FileService.ID, fromVersion = 3)` taking v3 rows to v4 with both fields absent.
  Regenerate both baselines and the iOS/web `PinnedServiceVersions`.
- Do **not** bump `TENSHU_STORAGE_FORMAT_VERSION`: that constant is `:core`'s alone.
- ⚠ A service bump fences stale clients on every realm once a device writes at the new version, not only
  on shares. **Ship MA-1 in the same release as RO-2**, so users cross one fence rather than two.

**Relay: nothing for the anchor, one item for RO-1.** The anchor lives inside the ciphertext, and MA moves
no route, envelope or ref format. House Rule 1 holds. ⚠ `removedAtHlc` is different: the relay rebuilds and
verifies `MembershipRevocation` from the `/revoke` body, so a new signed field changes that route's body
and auth message. It belongs in RO-1's `RELAY_PROTOCOL_VERSION` 2 → 3 scope and must be listed in §4.1.

**Existing shared rows.** D8 records that no real shares exist, and tells us to re-check before relying
on it. **MA-0 reads the production `member_admission` and `member_revocation` counts.**

- If zero: nothing to do. An unanchored leaf is simply refused at MA-2.
- If not: an owner device backfills, looking up the personal `File` by `contentId`, re-saving the
  `SharedFile` with that row's hash and size, and republishing its manifest with digests through §10.3.3. A
  leaf whose personal source is gone stays refused until the owner re-shares it. ⚠ **Never stamp a hash read from the realm's current manifest**: that would launder
  a forgery into an authored row.

### 10.8 Phases

| Phase | Ships | Enforcement | Depends on |
|---|---|---|---|
| **MA-0** | ~~Decisions in §10.11~~ (decided 2026-12-07) and ~~the §10.3.4 amendment into D6~~ (made); `member_admission` count check still owed | — | — |
| *MA-P (built)* | Ingest rules I1 and I2 with guard tests (T-GR-09). I3 and I4 land with the credential bound in RO-2/RO-3 | Clients | — |
| **MA-1** | `SharedFile` at file service v4 and its migration; the digest-carrying manifest; share and re-emit stamp, check and write both; reader runs §10.3.2 and §10.3.6 **count-only** (`MANIFEST_ANCHOR`, nothing dropped) | None | RO-1 (`removedAtHlc`); same release as RO-2 |
| **MA-2** | Reader **refuses**; streams verify each chunk; local path keyed by content; ciphertext cap; T-R-09 and §5 amended | Clients | RO-3 with I3 and I4; `MANIFEST_ANCHOR` and `AUTHOR` both zero on the maintainer's devices |
| **MA-3** | Device verification across Android, desktop and iOS with a real two-account share, including a seek in a shared video | — | MA-2 |

⚠ A row merged during RO-2's count-only window was never dropped, so it stays in the local store after
RO-3. The zero-counter entry condition on MA-2 is what makes that safe. If real shares exist by then,
MA-2 must re-verify stored rows instead of relying on the counter.

### 10.9 Threat-model impact

The binding amendment lands with MA-2 (House Rule 2). Until then T-R-09 carries only a pointer here.

Residuals after MA-2 + RO-3, all four ingest rules holding:

- **R1. A former editor can backdate a row within D6's bound, with the relay's help.** Such a row can
  win LWW over a file last written before that bound, and its anchor would then vouch for bytes of their
  choosing. This is the block residual D6 already accepted, and it now visibly covers file **bytes**. It
  needs a credential that once could write, and it is an authored row, so it is attributable to that
  member. **Medium.**
- **R2. A relay can withhold or roll back.** It can hide the newest row, so a reader sees older authored
  content, or withhold a manifest so the file is unavailable (T-T-04). Availability was never claimed.
  **Low.**
- **R3. Chunk-ref lists are unauthenticated** (§10.4). No shared-realm path acts on them today. **Low**,
  conditional on the standing rule.
- **Viewer + relay, and removed viewer + relay: closed.** T-R-09 residual 1 falls from **High** to the R1
  case alone.

Nothing new reaches the relay. The hash and size are inside the row's ciphertext, and members who can read
the row can read the file.

### 10.10 Tests the implementation owes

Each guard must be proven by removing it and watching the test go red (House Rule 7):

- A viewer's key and a fake relay forge a manifest with the right `fileId` and the row's hash: the bytes
  are refused, nothing lands at the path, and no repair or re-upload starts.
- The same forgery under a **retired** key, with a time well after the removal.
- A legitimate manifest under a retired key still opens. A re-emit with a fresh CEK still opens.
- A refused update does **not** return the previous version's bytes from `ReadSharedFile`.
- A share from a device that holds no plaintext produces a row and manifest a joiner can read.
- A share whose personal manifest disagrees with the personal row copies no chunk and reports failure.
- A removed editor's row below `removedAtHlc` still ingests on a fresh device; one above it is dropped.
- A forged chunk is refused on a **seek** straight to it and in a **prefix** read, with no earlier chunk read.
- A digest list that does not fold to the row's hash, or a manifest with none, refuses to open a stream on
  both branches. A legitimate shared video still seeks.
- I1 and I2 are pinned by `SharedRealmIngestBoundaryTest`.
- I3: a batch dated below the bound carrying a delta above it applies nothing above the bound.
- I4: a far-future block seen by the owner before a downgrade does not raise the minted bound.
- A forged manifest naming an oversized blob aborts without holding it, and a row write during `apply`
  cannot promote verified bytes onto another content's path.

### 10.11 Decisions (all three accepted by the maintainer, 2026-12-07)

1. **Accept R1?** **Decided: yes.**, consistent with D6 Q1 (b). Closing it needs a signed checkpoint of
   realm state at each removal, which is a much larger design.
2. **Add `removedAtHlc` to the revocation record in RO-1?** **Decided: yes.** Without it D4 either
   erases a removed editor's history or leaves their signing key unbounded.
3. **Refuse a shared stream over a manifest without digests?** **Decided: yes.** Only a share made before
   MA-1 can have one, and the backfill republishes it. An unverified stream would be the one path where
   "Can view" is not a guarantee about bytes.
