# Private mail — a Proton-style mail service on Tenshu

**Status:** v0.11 (2026-11-25; v0.11 adds a desktop Mail app, §3.9; v0.10 wires the service into Control, §3.6; v0.9 adds attachments, §3.8; v0.8 the click-throughs and the parity shape, §3.6). **M0 in progress.** Built and tested: the mail server (`:mail-server`,
§3.5), the message model and local operations (`:mail-service`, §3.6), and sending and collecting
between two contacts, end to end through the real server (§3.7), and attachments over the
relay's share plane (§3.8, first slice). The service is **wired into the Control proxy** on Android, desktop, iOS and the web runtime (§3.6).
**Not built:** any UI. ⚠ **The mail server is not deployed**, so no build exchanges mail yet. Everything from M1 on is proposal only; §10 lists the
decisions it needs. v0.2 adds OpenPGP interop (§12) and the licence position on Proton/Tuta code (§13). Companion docs: [`contact-invitation-handshake.md`](contact-invitation-handshake.md)
(the sealed-box and pairwise-address primitives this reuses),
[`commerce-billing-plane.md`](commerce-billing-plane.md) (the plane split and the
`ownerId↔account` unlinkability this must not break),
[`../how-to/set-up-otp-email.md`](../how-to/set-up-otp-email.md) (the SPF/DKIM/DMARC work we have
already done once), [`retention-quota-model.md`](retention-quota-model.md) (mail is durable content),
[`hosting-provider-economics.md`](hosting-provider-economics.md) (the box prices §7 builds on).

> ⚠⚠ **Mail from the internet is not end-to-end encrypted, and cannot be.** Gmail delivers
> plaintext over SMTP; whatever accepts it sees it. The honest claim is Proton's: *zero-access at
> rest* — encrypted on arrival to a key we do not hold. Only Tenshu↔Tenshu (and PGP-interop) mail
> is E2EE. Every user-facing sentence about privacy has to keep these two apart (§4).

> ⚠⚠ **The service that touches plaintext is never the relay.** House Rule 1 is about
> `:sync-relay-server`, and this proposal keeps it true by adding a separate *mail edge* plane
> (§3), in the same way `:commerce-service` holds identity outside the relay.

---

## 1. What we would be building

A mail app (`mail-*`, the usual `-shared-logic` / `-shared-ui` / shells split) over a `mail`
feature service, giving a user `name@<our domain>` (and later their own domain) with:

- mail between Tenshu users that is end-to-end encrypted;
- mail to and from the rest of the internet, encrypted at rest to the user's own key;
- attachments in the content plane, search on the device, every device in sync.

Proton is the reference point for the security model. We are **not** trying to match its feature
set. §9's phases stop at a point where the product is useful and the operational load is still
small.

## 2. What already exists

Most of the cryptography and transport is already built. The new work is SMTP, MIME and the
operation of a mail system.

| Need | Existing piece | Gap |
|------|----------------|-----|
| Per-user keypair, multi-device | A13 device/realm keys, pairing, sync | A dedicated *mail inbox key* (§3.4) |
| Async delivery to a recipient | Sealed box + pairwise addresses (`contact-invitation-handshake.md`) | A multi-message mailbox, on its own server (§3.5, D9) |
| Knowing a contact's keys | Contact service, invitation handshake | No directory: you can E2EE-mail only people you've exchanged invitations with (D1) |
| Large attachments | Content-addressed content plane, chunked `PUT`s | None structural |
| Durable storage + quota | Retention/quota model, paid storage plans | Mail counts against quota; the delivery mailbox is *not* durable storage (§3.2) |
| Outbound SMTP + DNS auth | `SmtpEmailSender`, the OTP DKIM/SPF/DMARC setup | A separate sending stream (§5.2) |
| Paid gating | Commerce entitlements | A `mail.send-external` entitlement (§6) |
| Local search / indexing | Inference indexer, local replica | A full-text index for mail bodies |

## 3. Architecture

### 3.1 Four planes, two new

| Plane | Sees | Never sees |
|-------|------|------------|
| Relay (**unchanged, and not involved in mail**) | sync ciphertext | any mail, any mail address |
| Commerce (unchanged) | billing identity, entitlements | mail content, mail addresses' traffic |
| **Mail server** (new: `:mail-server`, JVM; §3.5) | sealed mail in transit, mailbox addresses, a per-account sender key, sizes and times | plaintext, recipients, devices, realms |
| **Mail edge** (new: `:mail-edge`, JVM) | inbound plaintext *transiently*, envelope metadata, outbound plaintext *transiently*, the address→inbox-mailbox map | stored mail, private keys |

The mail edge is an MX server (inbound), a submission endpoint (outbound) and an
address registry. It is the only component that speaks SMTP to the internet. It keeps no mail
once a message is handed off, apart from the outbound retry queue (§3.3).

### 3.2 Inbound: internet → user

1. The sender's MTA connects to our MX. The edge does SPF/DKIM/DMARC/ARC checks and spam scoring
   (rspamd) **on the plaintext, before encryption** — this is the only moment anything can.
2. It looks up the recipient address → the user's **inbox public key** and **inbox mailbox id**.
3. It encrypts the whole RFC 5322 message, plus the spam verdict, to the inbox key (sealed box).
4. It stores the result in the mail server's mailbox, **durably**, and only then answers `250` to the sender.
   ⚠ Answering `250` before the write is durable means a crash loses mail the sender believes was
   delivered — the one failure email users never forgive.
5. Any of the user's devices drains the mailbox, decrypts, parses MIME, writes the message into
   the user's realm as `mail` schema rows (attachments → content plane), and acks. The mail
   server deletes the mailbox entry. The realm copy is the durable one; the mailbox is a delivery log.
   ⚠⚠ This is exactly the durable-vs-delivery-log distinction of `retention-quota-model.md` §2.

⚠⚠ **The address map must never name an `ownerId`.** The edge knows `alice@…`. If the inbox
mailbox id were the `ownerId`, the edge alone would link a real address to a data-plane identity,
which `commerce-billing-plane.md` works to prevent. So the inbox mailbox id is a random capability
(like an `inviteId`), and the mail server's drain is anonymous: whoever knows the id may read and
ack (§3.5). Linking `alice@…` to a sync identity then needs the mail side **and** the relay, joined
on client IP and timing (threat model T-ML-04).

### 3.3 Outbound: user → internet

The client decides per recipient:

- **Tenshu contact with known keys** → sealed to the recipient's inbox key and posted straight
  to their mailbox on the mail server. The edge is never involved, so this is E2EE.
- **Anyone else** → the client submits the plaintext over TLS to the edge's submission endpoint,
  authenticated by an entitlement token. The edge DKIM-signs it and sends it, through the
  smarthost (§5.1). Its retry queue holds the plaintext until delivery or a final bounce.
  ⚠ That queue is plaintext at rest on our box. Encrypt it at rest and keep it short (≤ 5 days, the
  usual MTA give-up).
- **OpenPGP recipient** (key found via WKD, Autocrypt or a keyserver, and trusted per §12.3) →
  encrypted and signed by the client, then submitted. The edge sees only PGP ciphertext and the
  envelope (M4, §12).

The sent copy is written to the user's realm by the client, not by the edge.

### 3.4 Keys

- **Inbox key** (X25519): its public half is registered with the edge; the private half lives in
  the realm, synced like other realm keys. Rotation: register the new public key, then keep old
  private keys so old mail still decrypts.
- **DKIM keys** are ours and held by the edge. They are an operational secret, not a user asset.
- ⚠ **Losing realm keys loses all mail.** Recovery (`threat-model.md`, recovery assets) carries
  more weight here than for Drive: there is no "re-upload from the original" for received mail.

### 3.5 M0 delivery: Tenshu↔Tenshu through the mail server

M0 has no mail edge. A message goes from the sender's device to a mailbox on the **mail server**,
and from there into the recipient's own realm. The sync relay is not involved.

**The mail server (`:mail-server` — built, tested, not deployed).** A standalone Ktor server with
its own SQLite database:

| Route | Auth | Behaviour |
|-------|------|-----------|
| `POST /mail/{address}` | entitlement token (`X-Entitlement`) | appends a sealed blob (≤ 64 KiB); returns its `seq` |
| `GET /mail/{address}?after=` | none; the address is the capability | lists queued blobs oldest first, 64 per call; **deletes nothing** |
| `POST /mail/{address}/ack` | none; the address is the capability | deletes the named `seq`s |

- **Append, read, ack.** The recipient acks only after the message is durable in its own realm, so
  a crash in between re-reads it. ⚠⚠ The relay's grant mailbox could not have been reused: it holds
  one blob per address, overwrites it, and deletes on read — each of which loses mail.
- **Sender authentication is the commerce-signed entitlement token alone**, verified offline
  against the issuer's public key (`EntitlementTokenVerifier`, `:core-common`). The server knows no
  device, realm or `ownerId` registry. A free-tier token is enough: this gate is anti-abuse, not
  the paid `mail.send-external` entitlement of §6.
  - ⚠ The token is a bearer credential; nothing here proves the caller owns the account.
  - ⚠ A paired second device has no commerce session and so no token: **it can read mail but not
    send** until this server also accepts the `X-Entitlement-Proof` record the relay accepts.
- **The per-sender cap is counted under the token's account witness**, not its `ownerId`, so the
  database at rest does not name a sync identity. The `ownerId` is still inside the token in
  transit; it is neither stored nor logged.
- **Limits.** Unread mail expires after 30 days. A sender may have 256 messages queued, an address
  128.
- **No account-closure hook.** Rows expire within 30 days and a closed account gets no new token,
  so its queued mail is gone inside the same 30 days closure allows the realm
  (`retention-quota-model.md` P3).
- **`synchronous=FULL`.** A sender told "stored" keeps no copy to resend, so a commit must survive
  power loss, not only a process crash.
- **Not built:** a Dockerfile, deploy scripts, a Caddy front, backups, CORS for web clients, and
  rate limits on the anonymous read and ack.
- Code: `mail-server/` (`MailRouting.kt`, `SenderAuth.kt`, `MailRegistry`, `SqliteMailStore`).
  Threat model: A46, surface #21, §8.27. Run it locally with `./gradlew :mail-server:run` (dev
  mode, port 8083, in-memory).

**Why a separate server, not routes on the relay (D9, decided 2026-11-24).** The first cut put
these routes on `:sync-relay-server`. It was moved out before anything shipped, for five reasons:

1. **Blast radius.** The relay is one SQLite writer. Mail bodies in that database compete with
   sync writes, and a mail flood or mail bug degrades sync for everyone — worse from M1, when
   internet mail lands in the same queue.
2. **Metadata.** On the relay one service sees both "this owner sent to mailbox X" and "this
   owner's device polls mailbox X". Apart, the mail server sees an account witness and an address,
   the relay sees an `ownerId`, and joining them takes both.
3. **Regulation.** ⚖️ Mail is the part that becomes a regulated communications service (§8).
   Keeping it a separate service keeps the sync relay outside that scope more cleanly. Counsel to
   confirm.
4. **Release cadence.** The relay is the most carefully versioned piece of the platform; mail will
   change quickly. A relay migration, once deployed, is permanent.
5. **M1 needs it anyway.** The edge must store a message durably before answering `250`; a queue
   on the mail side does that without a call to the relay in the SMTP path.

What it costs: a second deployable, a second server address in every client, and sender
authentication that cannot use the device JWT (the device registry lives in the relay).

**The client side** — addresses, sealing, the sender check, sending and collecting — is built,
and described in §3.7.

### 3.6 The message model (`:mail-service`)

**The parity shape, built 2026-11-24** (it replaced the first, simpler row the same day, before
any store held one): one message row with every field Proton-level mail needs on the row a folder
listing reads, so later features add rows rather than reshape this one. Exactly one folder per
message; labels, the HTML body and attachments live in rows of their own (not built). The
reasoning, and what is still owed, is *Toward parity*, below.

**One composite, `MailMessage`**, in the user's own realm (`Syncable(Eager)`), listed by
`MailService.messages`. This row is the durable copy of a message; §3.5's mailbox is only how it
got here. ⚠⚠ Every writer builds it from `MailMessageValues` (`existing.values().copy(…)`), so a
replace-write cannot drop a field the writer does not know about.

| Half | Fields | Meaning |
|------|--------|---------|
| key | `messageId` | The client's own id for a message written here; for a received one, a hash (below) |
| content | `threadId` | The conversation. A new one takes its first message's id; a reply copies it |
| | `origin` | `OWN` or `RECEIVED` — ⚠ the test for "mine", never inferred from the parties |
| | `identity` | Which of the user's own addresses; `""` = M0's pairwise contact address |
| | `parties` | Sender and recipients as `MailParty` entries (role; contact fingerprint *or* internet address; display name), one canonically encoded string (`MailParty.encode`) |
| | `subject`, `preview`, `body` | Plain text; `preview` is the listing's collapsed first 200 characters |
| | `contentId` | The off-row content of *this version* (HTML, MIME, attachments), `""` = none; a new draft revision with off-row content takes a new id |
| | `attachmentCount`, `sizeBytes` | How many `MailAttachment` rows this version of the content has (§3.8), and the whole size |
| | `internetMessageId`, `inReplyTo`, `references` | Internet threading headers; `""` for Tenshu-to-Tenshu mail |
| | `security` | How it arrived: `LOCAL`, `CONTACT_SEALED`, and the edge's values to come |
| | `spamReason`, `listUnsubscribe`, `readReceiptTo` | Fixed at receipt; `""` = none |
| | `expiresAtEpochMs` | The **sender's** expiry, `0` = none |
| | `editedAtEpochMs`, `sentAtEpochMs` | Content stamps; `sentAt = 0` = an unsent draft, the only kind whose content may change |
| receipt | `receivedAtEpochMs` | When this user's device collected it; `0` for own mail |
| state | `folder` + `folderChangedAtEpochMs` | One of `INBOX`, `SENT`, `DRAFTS`, `ARCHIVE`, `TRASH`, or a folder a newer version knows |
| | `read` + `readChangedAtEpochMs` | |
| | `snoozedUntilEpochMs` + `snoozeChangedAtEpochMs` | `0` = not snoozed |
| | `category` + `categoryChangedAtEpochMs` + `categoryByUser` | The inbox category; a user's choice beats a classifier's |
| flags | `answered`, `forwarded` | Only ever become true |

**Folder rules** (`MailFolder.isAllowed`, the one copy the move operation refuses with and the
merger repairs with): Inbox holds only received mail, Sent only mail sent from here, an unsent
draft lives in Drafts or Trash, and Archive and Trash take anything that is not an unsent draft.
A well-formed folder this version does not know is placed like Archive and kept, never repaired
(*Toward parity*, below).

**Local operations:** `SaveMailDraft`, `MoveMailMessage`, `SetMailMessageRead`,
`DeleteMailMessage`. (Sending and the exchange with the server are §3.7.) Failures are typed `InvalidParameter`s, never sentences.
`DeleteMailMessage` is "delete for good" and emits the tombstone; "move to Trash" is a move.

#### ⚠⚠ Why the row has independent stamps and its own merger

Both of a user's devices can collect the same new message before either has synced (§3.5's read
deletes nothing, on purpose). Suppose the phone archives it, and the laptop's freshly-collected
copy — inbox, unread — syncs afterwards with a later clock. **Under last-writer-wins the archived
message is back in the inbox, unread.** A plain flat row cannot avoid this; it needs to know
*which part* of the row a device actually changed.

So the row carries content stamps (`editedAtEpochMs`, `sentAtEpochMs`) and one stamp per state
register, and `MailMessageMerger` (`:mail-service-proxy`) resolves two states of one message by
them:

- **Content** comes whole from one side: a sent message beats a draft of it, and between two
  drafts the later edit wins. Never field by field. Off-row content travels with it by `contentId`.
- **Each state register comes from the side with the greater stamp for that register** — folder,
  read, snooze, category — so a snooze on one device and a mark-read on another both survive. A
  collected message carries every register stamp at `0`, so any state the user set beats it.
- **Category: a user's choice beats a classifier's** whatever the stamps, then the later.
- **`answered` and `forwarded`** are true if either side's is.
- **`receivedAt`** is the earlier of the two.
- **The folder is repaired** if it does not fit the winning content. One device can send a draft
  while another moves that draft out of Trash; the result must not be a sent message in Drafts.

Every rule is a maximum over a total order (the content order runs over every content field), so
two devices merging in opposite order agree. The tests run each case both ways round and the
three-device cases in every order.

Two rules follow for every writer of this row, and the operations obey both:

1. **A state change is stamped past the clock and past the newest stamp anywhere on the row**,
   not just past its own register's. A device with a slow clock would otherwise write a change
   that loses to state it has already seen.
2. **A change that changes nothing writes nothing.** A no-op stamped "now" would outrank another
   device's real change and undo it.

The alternative considered was a second row for the state (the `ReminderState` shape). It makes
the duplicate-collect case trivially safe, but a folder listing then needs a join across two row
types, and folder listings are the hot read. The stamp-and-merger form keeps one row.

#### The key of a received message

`receivedMailMessageId(senderFingerprint, wireMessageId)` = a hash of both. ⚠⚠ The id inside a
sealed message is the sender's choice; keyed by it alone, any contact could name the row of a
message from someone else, or of one of the user's own drafts, and overwrite it. The fingerprint
comes from the user's own contact row, never from the message. It is deterministic, so two devices
collecting the same message write the same row, and a replayed message overwrites itself
(threat model T-ML-02).

#### Known limits of the simple model

- **The body is in the row.** A folder listing reads whole rows, bodies included. Bodies are
  capped at 64 KiB by the mailbox, but a large mailbox will want the body in a sibling row or a
  deferred property. That is a reshape.
- **Threads are the sender's word.** `threadId` is unguessable, not verified: anyone who received
  a message of a thread can add to it (T-ML-08). The client must generate ids with at least 128
  bits of randomness.
- **Stamps are wall clocks.** A device with a fast clock wins state ties it should have lost.
- **Delete-for-good against a concurrent change** follows the platform's tombstone rules, not this
  merger.
- **Co-recipients learn each other's fingerprints**, as a To: line always has.

#### What the Proton click-through showed (2026-11-24)

Walked on Proton Mail for Android, on a fresh account: a label and a folder made and applied, then
a mail sent to a Gmail address and answered from there. Proton's conversation-mode setting was
left at its default.

**Folders: exactly one per message — the model already agrees.** "Move to…" takes a message out of
where it was. User folders nest (a parent folder) and each carries its own notification switch.
Starred and All mail are views, not folders.

**Labels: a separate, any-number set, orthogonal to the folder.** Labelling left the message in
Inbox; moving it to a folder kept the label, and the label view then shows it with a small folder
icon for where it actually lives. The "Label as" sheet has an *Also archive?* switch, so the
Gmail-style "label and file it" is one step. ⚠ This is the one finding the row cannot absorb: a
label set on `MailMessage` is a reshape — `MailService` version bump plus its `SchemaMigration`
(House Rule 9), and the merger has to say how two devices' label edits combine.

**Inbox categories are folder values.** Primary, Social, Promotions and Newsletters appear in
"Move to…" beside Archive, Spam and Trash. If we copy them they are more `folder` strings, which
the string column was kept open for — no reshape.

**Threads: grouped in the list, filed per message.**

- A folder listing shows **one row per thread**, with a message count, every participant including
  the user, and the newest message's time.
- **Which messages a row counts depends on the folder.** Inbox counted the whole conversation (2),
  the user's sent original included, because the reply was in Inbox; Sent showed the same
  conversation as one row of only the sent message, no count. So a thread has no folder of its
  own: each message keeps its own, and a listing groups whatever it matched, then shows the rest
  of the thread inside it.
- The conversation screen collapses older messages to a sender/recipient/time line, opens the
  newest, and hides quoted text behind a "…" button. Its action bar (unread, delete, move, label)
  acts on the conversation.

What that asks of us, none of it a reshape: a listing that groups by `threadId` and pulls in the
thread's other messages across folders; and a decision on what move, label and read mean on a
conversation — every message of it, or only those in the folder being viewed. ⚠ Proton's rule
there was not tested.

#### What the Gmail click-through showed (2026-11-24)

Walked on Gmail for Android on an established account, with the same test conversation; nothing
was changed there.

- **Threads: the same as Proton.** One row per conversation, a count, every participant including
  "me", the newest time. Mute and Mark as important act on the conversation.
- **Labels: Gmail has no folders at all.** *Label as* is one checklist in which **Inbox is just
  another label** (unticking it is archiving), and nesting is a `/` in a label's name. The
  Android app offers no way to create a label there.
- **For our model:** Gmail is the any-number-labels model with a mailbox built from labels;
  Proton is one folder plus labels. We follow Proton (one `folder`, labels as rows), and a Gmail
  import maps Inbox/Sent/Trash/Spam to folders and every other label to a label. ⚠ A Gmail
  message can carry several "folder-like" labels at once (Inbox *and* a user label); on import
  the folder is the first of Trash, Spam, Inbox, Sent that it carries, else Archive.

#### Toward parity: the shape to reach before the service ships (proposed, 2026-11-24)

**Not built.** The target is feature parity with Proton, so the question is which reshapes parity
eventually forces, and when to pay for them. Reviewed once against the code (2026-11-24); the
review's corrections are folded in below.

**When: before the service joined a schema list.** Version 1 was reshaped in place while no store
anywhere held a `MailMessage`. ⚠ That window is closed: the service is wired into Control
(*Wired into Control*, below), so from the first release that carries it every item still owed
here is its own bump and `SchemaMigration`, kept forever (House Rule 9).

⚠⚠ **The hard part is merge semantics, not shape.** `MailMessageMerger` takes content *whole*
from one side, by `(sentAt, editedAt)`, and state whole by the state stamp. Every split below must
keep those guarantees, or it reintroduces the lost-update bugs the two-stamp design exists to
prevent.

**Two behaviour fixes came first, and are made (2026-11-24):**

- **Unknown folders survive.** `MailFolder.isAllowed` used to refuse any folder it did not know,
  and the merger then rewrote the row to `defaultFor(…)`: a client one version behind would have
  moved `SPAM` or user-folder mail back to Inbox and synced that out. Now a folder this version
  does not know is judged only by its form (`MailFolder.isWellFormed`: non-empty, ≤ 256
  characters, no whitespace, not a respelling of a known folder) and placed like Archive. ⚠ Form
  only, never existence: the merger cannot look up whether a user folder still exists and still
  converge. The move operation still accepts only the folders this version knows.
- **An envelope bump no longer deletes older mail.** `openMail` used to read
  `version < MAIL_ENVELOPE_VERSION` as `NotGenuine`, and not-genuine mail is deleted from the
  server (§3.7). It now reads every version in `[MIN_MAIL_ENVELOPE_VERSION, MAIL_ENVELOPE_VERSION]`,
  one `readEnvelope` branch each, the relay's own `[min, current]` rule.
  `MailWireTest.everyVersionInTheReadWindowStillOpens` opens a sample of each version, so a raise
  without a reader fails. ⚠ Readers ignore unknown fields, so a field an older reader must not drop
  needs a raise: older devices then see `Unsupported` and keep the message.

**The reshapes of `MailMessage`, first.** ⭐ **Built 2026-11-24, in place at version 1:** every
field below is on the row (the table at the top of §3.6), with the merger rules for it. What is
still owed is marked *owed*:

1. **The body and attachments leave the head row, and keep its content stamps.** Parity means
   HTML bodies and large attachments, and a listing reads whole rows (*Known limits*, above).
   - The head keeps what a listing shows, plus `preview`, `hasAttachments` and `size`, and a short
     plain-text body small enough to stay eager (search needs the bytes locally).
   - The HTML body, raw MIME and attachments go on the content plane as `OnDemand` content, the
     `Workout` stream precedent (`health-service/.../Workout.kt`, a `dynamicProperty` with
     `Syncable(SyncStrategy.OnDemand)` plus a content-id slot), so they neither sync to every
     device nor bloat the store. Not sibling `Eager` rows: those fix listing reads but still sync
     every body everywhere. ⚠ `OnDemand` cannot be carried by a paged listing — fine for bytes a
     listing never shows.
   - ⚠⚠ **Whatever holds a draft's content carries the head's content stamps.** Merged
     independently by last-writer-wins, a body or attachment list could pair one device's subject
     with another's body, or a sent head with a draft body. Either reference the content by an id
     the head owns (a new draft revision = new content ids, decided by the head's merge), or give
     each piece the same stamps and order.
   - *Owed:* the off-row content itself — `OnDemand` rows keyed by `contentId`, and the writer
     that mints a new `contentId` per draft revision. The head row carries the slot already.
   - ⚠ Attachments cannot be shared by reference: the content plane is owner-scoped (§3.7). The
     collector re-homes the bytes into its own realm, and the 60 KiB envelope cannot carry HTML or
     attachments, so both travel by the `/share` route — a wire decision as much as a storage one.
2. **Parties become structured, and "mine" stops being `fromFingerprint == ""`.**
   - Recipients become a list of entries: `role` (to/cc/bcc/reply-to), a contact `fingerprint`
     *or* an internet `address`, `displayName`. ⚠ The merger must read it with
     `resolveListField` (ADR 0024), and `CONTENT_ORDER` needs a total order over it.
   - The sender becomes the same kind of entry, because mail from the internet (M1) has no
     fingerprint.
   - An explicit **origin** (`OWN` / `RECEIVED`) and the **sending identity** (which of the user's
     addresses) replace the empty-fingerprint test that `isOwn`, `isAllowed` and `defaultFor` use
     today; with several own addresses and internet senders it no longer holds.
   - Built as `MailParty` entries in one canonically encoded string, not a `list(of = …)` field:
     a composite list field needs its own row key and per-entry keys, and a merger must read it
     with `resolveListField` (ADR 0024). The parties are fixed with each version of the content
     and never merged entry by entry, so one string the content order can compare is enough.
     ⚠ The encoding is stored: changing `MailParty.encode` is a reshape.
   - Sending refuses (`OUT_OF_RANGE`) any party M0 cannot deliver — Cc, Bcc, Reply-To, internet
     addresses — rather than leaving it off.
   - ⚠⚠ **The key of SMTP mail is undefined.** `receivedMailMessageId` needs a fingerprint. A key
     taken from the attacker-chosen `Message-ID` reopens the overwrite hole the fingerprint closes
     (T-ML-02); it must be derived from something the edge or the device controls.
3. **Fields fixed at receipt, added now because later they are reshapes:** security state (E2EE,
   PGP, TLS, DKIM/DMARC result), spam reason, `List-Unsubscribe`, read-receipt request, and the
   internet threading headers `internetMessageId`, `inReplyTo`, `references` (M1 can only thread
   SMTP mail through them; `threadId` stays our own id, derived from them).
4. **State gets more than one stamp.** State is taken whole by one stamp, so a snooze on one
   device and a mark-read on another would lose one of them. Give independent user choices
   independent stamps — built for folder, read, snooze and category. A state change is stamped
   past the newest stamp anywhere on the row, not only its own register's. Also on the state side: answered and
   forwarded flags. ⚠ `expiresAt` is the *sender's* content, not state.
5. **Inbox category is its own field**, `category`, beside `folder = INBOX`, with
   user-beats-classifier precedence (the `PlaceRoleMerger` rule), not just a stamp. As `folder`
   values instead, "Inbox" would be a union of four folders in every listing.

These have to be in the version-1 shape even though some only add fields: mail's replace-writes
and the merger rebuild the row from its known fields, so a later add-on `valueProperty` slot would
be dropped on every write.

**New row types — no deadline, but decide "not a field" now:**

6. **Labels are rows.** `MailLabel` (`labelId`, `name`, `color`, `kind` = `LABEL`/`FOLDER`,
   `parentId`, `notify`, `order`) defines labels *and* user folders, which gives Proton's nesting
   and per-folder notification switch.
   - Membership is a row per pair keyed `"$messageId|$labelId"`, the `AlbumEntry` precedent
     (`photo-service`), removed by delete + tombstone. A set field on `MailMessage` would merge as a
     union with no removal, so it is ruled out.
   - It carries a denormalised **sort key** (the message's date), or a label view sorted
     newest-first cannot page — `AlbumEntry.position` plays that role.
   - ⚠⚠ It needs its own merger. A label applied automatically at collect (a filter) by a second
     device would revive one the user removed — the duplicate-collect bug again. Keep the
     automatic/user distinction in the row, user wins.
   - Starred is a system label, as in Proton — no `starred` field.
7. **User folders**: `folder` holds a system name or the `labelId` of a `FOLDER` label, and
   `isAllowed` treats one like Archive. A deleted folder leaves a dangling `folder`; the listing
   shows such mail under Archive.
8. **Deleting for good cascades**: one tombstone per content piece and per membership row, not
   only the head.
9. **Later, as their own row types**: filters, signatures, identities/aliases. Scheduled send is a
   `sendAt` on `MailOutboxEntry`, not on the message.

**No conversation row.** As in Proton, state stays on each message and the conversation is built
in the listing. What move, label and read do on a conversation is owed as behaviour, not shape.

**The sealed envelope** needs Cc, the HTML body and attachment references (by `/share`), and
`inReplyTo`: a `MAIL_ENVELOPE_VERSION` raise, safe now that older versions stay readable (above).
⚠⚠ Bcc never goes into an envelope every recipient opens: each Bcc recipient gets a copy sealed
for them alone.

#### Wired into Control (2026-11-25)

The service is in the proxy's schema list, so it ships in every app that runs a proxy: Control on
Android and desktop, the iOS route-1 runtime, the hub (it boots the desktop module), and the web
runtime.

- **Schema list:** `coreSchemaConfigurations()`; pinned in `PinnedServiceVersions`, in
  `SchemaShapeBaseline` (16 types, none reshaped) and in the property-kind baseline (the three
  relations).
- **Each `PlatformProxyModule`** registers `MailMessageMerger`, calls `initMailService()`, and
  builds the components at dispatch (`mailProxyComponents`, `MailProxyWiring.kt`): the wall
  clock, the tombstone emitter, the A13 keypair supplier, the entitlement token the relay's
  writes carry, the proxy's `FileDatabase`, and the relay's share plane (`RestShareRelayClient` +
  `RestShareReader`). `MailWiringTest` scans all three for the merger, the init call, the factory
  arm, the sync hook and its gate, and the share reader, because a missing one compiles and
  passes every other test. ⚠ It does not check the clock, the emitter, the keypair or the token.
- **`SyncMail` runs from the sync cycle** (`MailSyncTick`): beside the tick, at most once a
  minute. ⚠ Installed only when a mail server is configured.
- ⚠⚠ **One exchange at a time per runtime** (`MailSyncGate`, one per proxy). A host installs its
  cycle hooks once per *client session*, on a scheduler every session shares, so per-session
  state would start one `SyncMail` per bound app on each tick: each posting the same outbox
  entry and uploading the same attachment to a share of its own. The gate is shared by every
  session's tick, and `SyncMail` itself holds it, so a run a mail screen starts while another is
  going returns `busy` and does nothing.
- **The web runtime** (`MailPlugin`) holds the schema, the merger and the local operations, and
  **no transport and no attachments**: a message sent from a browser is queued in the outbox,
  which syncs, and another of the user's devices delivers it. Giving the browser a transport
  needs the mail server's host in the apex page's `connect-src`.

⚠⚠ **No mail server is deployed, so no build exchanges mail yet.** The mail server's origin is the
build setting `tenshu.mailUrl` (`RelayConfig.MAIL_URL`; on desktop also `TENSHU_MAIL_URL` or
`-Dtenshu.mailUrl` at run time), and its default is **empty**. With it empty, every local
operation works, sending queues, and `SyncMail` reports `not-configured`. There is no deploy
module for `:mail-server` in `deploy/`.

⚠⚠ **The version-1 shape is frozen by the first release that carries this.** From then on a change
to a stored row is a `MailService` version bump and a `SchemaMigration` (House Rule 9).

Still owed:

- ⚠⚠ **A device on a release without the mail service drops mail rows for good.** Sync does not
  fence a peer for a service it has never heard of (`SchemaPullFence`): the rows fail to parse,
  are dropped, and the lane cursor moves past them, and nothing re-pulls them when the app
  updates. Harmless while nothing writes a mail row; **before the first build that can write
  one, every released client must already carry this schema**, or the service needs a backfill.
  The hub is such a peer too, once one is deployed.
- Deploy `:mail-server` and set `tenshu.mailUrl` in the release builds. Until then development
  runs against a local one: `scripts/local-commerce-stack.sh` starts it beside the relay and
  commerce, verifying senders against the same issuer key, and
  `scripts/run-control-desktop-local-commerce.sh` points Control at it
  ([`how-to/commerce-dry-run.md`](../how-to/commerce-dry-run.md)).
- A UI on Android and iOS: the desktop app of §3.9 is the only caller of the operations.
- The Android smoke gate (House Rule 8) and `./gradlew iosTestCheck` on each change here.
- The apps' consent surface (`BundledAppManifestSource`), with the first app that dispatches a
  mail operation; it cannot be declared before a caller exists.

### 3.7 Sending and collecting (built)

Mail between two Tenshu contacts, through §3.5's server, into §3.6's rows. Code:
`MailWire.kt` (`:mail-service-common`), `MailExchange.kt`, `MailSendImplementations.kt` and
`RestMailRelayClient.kt` (`:mail-service-proxy`).

#### On the wire

```
address = HKDF(seed ‖ senderKey ‖ recipientKey, "tenshu/mail/address/v1", 16)
authKey = HKDF(seed ‖ senderKey ‖ recipientKey, "tenshu/mail/auth/v1",    32)
inner   = AEAD(authKey, envelope, aad = address)
sealed  = sealToIdentity(recipientKey, inner, info = "tenshu/mail/message/v1", aad = address)
```

- **`seed`** is the secret the two contacts' invitation handshake left with both
  (`TenshuIdentity.grantSeed`). No server holds it. ⚠ A contact with no seed cannot be mailed
  until the two handshake again.
- **Keys** are the contacts' A13 keys. M0 seals to A13 itself; the dedicated inbox key of §3.4
  arrives with M1.
- **Directional.** Sender and recipient enter in order, so a pair has two mailboxes and two keys,
  and a message cannot be handed back to its author as though the other had written it.
- **The envelope** is JSON: a version, the sender's message id, the thread id, the recipients'
  fingerprints, subject, body and send time. It may be at most 60 KiB, so the sealed message stays
  under the server's 64 KiB cap; the end-to-end test checks the two limits agree.

⚠⚠ **The inner layer is the sender check, and the outer one is not.** A sealed box is anonymous:
anyone holding the recipient's *public* key and the address can make one, and the mail server sees
every address. The inner layer needs `authKey`, which takes the pair's secret. A reader treats a
blob as mail from a contact **only** if the inner layer opens under that contact's key — and the
sender it records is that contact, never a field of the message (threat model T-ML-03).

#### Sending is two steps

1. **`SendMailMessage` — a local write, no network.** It fixes the draft (sets `sentAt`, moves it
   to Sent) and writes one `MailOutboxEntry` per recipient. Every check comes before the first
   write, so a refused send leaves the draft untouched. It refuses: an unknown message; anything
   that is not a draft in Drafts; no recipients; a recipient who is not a mailable contact; a
   message too large to send. Sending an already-sent message succeeds and changes nothing.
2. **`SyncMail` — the network part.** It posts each owed copy and deletes the entry once the
   server has stored it.

So a message sent on a plane is delivered when the device is next online. The outbox row syncs, so
another of the user's devices can finish a delivery; a copy posted twice is inert (below).

| What stops a post | What happens |
|---|---|
| Server unreachable | The run stops; everything stays owed |
| This device has no credential (a paired device with no account session) | **No request is made.** Every copy stays owed, the run goes on to the end and uploads the attachments this device holds (§3.8), and reports `not-signed-in`. ⚠ Collecting still runs |
| The server refuses the credential (401, 402, 403) | The run stops and reports `not-entitled`; everything stays owed, and nothing further is uploaded: the token is the account's, so no device of this user could post it. ⚠ Collecting still runs |
| Mailbox or sender cap reached (429) | That copy stays owed; other recipients are still tried |
| Too large for the server (413) | The entry becomes `FAILED`, and is not retried |
| The recipient is no longer a contact | The entry becomes `FAILED` |
| The message was deleted, or the recipient taken off it | The entry is dropped: deleting before delivery unsends |

⚠⚠ **Entries are written before the message is fixed, and an entry whose message is still a draft
is never delivered.** After a crash between the two writes, the other order would leave a message
marked "sent" that is owed to nobody. This order leaves entries naming a draft, which the flush
skips and a second send repairs.

#### Collecting

`SyncMail` reads the mailbox of every mailable contact (one `GET` per contact per run, more for a
long queue), and for each blob:

| The blob is | It is | And on the server |
|---|---|---|
| Genuine mail from that contact, not seen before | written as an Inbox row, unread, state stamp `0` | deleted |
| Genuine, and already held | left exactly as it is | deleted |
| Not genuine (forged, garbage, malformed) | never stored or shown; counted as `rejected` | deleted, so junk cannot fill a mailbox |
| Genuine, in a newer envelope version | not stored; counted as `deferred` | **kept**, for an app that can read it |

- **A row is saved before its message is acknowledged.** The server deletes on ack.
- **A message already held is never rewritten**, so a server replaying mail cannot put a message
  the user filed back in the inbox. The same message collected by *another* device is the merger's
  job (§3.6).
- **The sender's send time is clamped** to the moment of collection. A time in the future would
  pin a message to the top of the inbox.
- **The two halves fail independently.** A device that cannot send — no credential, or a locked
  key — reports that, and a device with no credential still collects.

`SyncMail` does not fail for an unreachable server, a missing credential or a forged message. Those
are outcomes, reported in its `MailSyncResult` as counts and two wire-stable outcome codes.

- **`not-signed-in` is reported only while it holds something up**: a sent copy to a mailable
  contact is still owed after the run. A paired device with nothing to send reports `complete`.
- **`pending` is counted from the store after the run**, so it includes the copies this device
  left for want of a credential or of attachment bytes.
- ⚠⚠ **A delivered entry leaves the other devices by its tombstone**, and that needs the sync
  runtime's tombstone index to cover rows an *app* session saved, not only the session that built
  the runtime (`TombstoneForALaterSessionsRowTest` in `:sync-service-proxy`). Before that was
  fixed, an entry queued from the Mail app on one device stayed on it after another device had
  delivered it. The same held for any row an app session wrote: a message or an attachment row
  deleted on another device.

#### Verification

- Two and three users with real cryptography, an in-memory server with the real one's semantics
  (`MailExchangeTest`).
- The same feature service through its real HTTP client and **the real server's routes**, with real
  entitlement tokens (`MailServerEndToEndTest`, in `:mail-server`).
- The wire format alone, including the forgery cases (`MailWireTest`).

#### Known limits

- **No delivery receipt.** A message the server drops is lost silently (T-ML-02).
- **A paired second device cannot post** until the server accepts the entitlement proof (§3.5).
  What it sends is delivered by a device of the same user that has an account session, once the
  rows have synced; with none online, it waits.
- **Message sizes are not padded**, and one mailbox per pair per direction is a stable identifier
  to the server (T-ML-04).
- **Polling cost grows with contacts.** The single per-user inbox of §3.2 removes that, and belongs
  to M1 because the edge needs it.
- **A message deleted for good can return** if another device had already read it from the server
  and writes it afterwards.
- **The check proves the sender to the recipient, not to anyone else.** Both contacts hold the
  key, so a recipient could have written any message it shows. That is deliberate (deniability),
  and means a message is not evidence to a third party.

### 3.8 Attachments (first slice built, 2026-11-25)

The last piece of M0's exit criterion ("two paired users exchange mail with attachments"): **built
and tested** between two users with real cryptography over an in-memory mail server and share
plane (`MailAttachmentTest`), and reviewed once (threat model A46, T-ML-09, T-ML-10). ⚠ Like the rest of mail it has no server to talk to and no UI yet, and one part of the
design is **not** built — see *Owed* below.

| What | Where | Lifetime |
|------|-------|----------|
| Attachment details | `MailAttachment` rows in each user's own realm (`Syncable(Eager)`), listed by `MailService.attachments` | Durable, with the message |
| Attachment bytes, at rest | **On each device that has them**, in the proxy's file store under `/.mail/attachments/{blobId}` | With the message, on that device |
| Attachment bytes, in transit | One **`/share`** record per attachment on the sync relay, created by the sender (`K_share` fresh, `shareId` random), read anonymously | 30 days (D10) |

⚠⚠ **The share is the delivery log, never the durable copy** (`retention-quota-model.md` §2). A
device that only kept a pointer to the sender's share would lose the attachment when the share
expires, the sender revokes it, or the sender's account closes. So every device **fetches the
bytes and keeps its own copy**; nothing is ever shown from the share.

**The row.** `MailAttachment`: `attachmentId` (= `contentId|position`), `messageId`, `contentId`,
`position`, `blobId`, `fileName`, `mimeType`, `sizeBytes`, `inlineCid`, the transit pointer
(`shareId`, `shareKey`, `shareExpiresAtEpochMs`) and `unavailable`. A new row type: no
`MailMessage` reshape.

- ⚠⚠ **A message's attachments are the rows of its current `contentId`**, never "every row naming
  the message". Changing a draft's attachments (`AddMailAttachment`, `RemoveMailAttachment`) mints
  a new `contentId` and writes the **whole set** again under it. So when two devices change a
  draft at once, each leaves a complete set and the merger's whole-content rule picks one whole.
- ⚠⚠ **The message row counts its attachments** (`attachmentCount`), because the rows reach a
  device by sync on their own. Sending, the outbox flush, and attaching or removing all require
  the **complete** set (`completeAttachmentsOf`) and otherwise wait (`NOT_READY`, or the delivery
  stays owed): a message is never sent, or posted to one recipient, with fewer attachments than
  it names. A text edit carries the count and the size across from the row, never recounts them
  from the rows that happen to be here.
- **Superseded sets stay until the message is sent or deleted**, because until then another
  device's edit may still win the merge and name them. `SendMailMessage` and `DeleteMailMessage`
  remove them, one tombstone per row, with the bytes only they named; and every `SyncMail`
  removes the rows a fixed message no longer names, which is how a losing edit's rows go when
  they reach a device late.
- **A received attachment's ids are derived from its content**: `contentId` is a hash of the
  message id and every pointer, `blobId` is `contentId-position`. Two devices that collect the
  same message write the same rows; two copies of one message id with different attachments —
  which a sender can post — are two sets, and the merge of the message row picks one whole.
- **`unavailable`** means the share is gone or served bytes that do not open; it says nothing
  about a device that already holds the bytes.

**Sending** stays a local write: `SendMailMessage` checks the limits (D11: 25 MiB and 100
attachments per message, also enforced when attaching) and that the whole set is on this device
— the message row counts the attachments' bytes, so a set that has not finished syncing is
refused (`NOT_READY`) rather than sent short. The upload happens in `SyncMail`, **before** the
message is posted: a message never goes out pointing at a share that is not there. One share per
attachment serves every recipient. A device that holds the rows and not the bytes leaves the
delivery to the one that has them.

⚠⚠ **Uploading and posting can fall to two different devices.** The bytes are on the device that
attached them and nowhere else (*Owed*), and only a device with an account session can post
(§3.7). So a device with no session still uploads the attachments it holds of every message still
owed, in every run and past any entry it cannot post; the share pointers sync with the rows, and
the device with the session posts. A device whose credential the server *refuses* uploads nothing
further in that run.

**The envelope is version 2**, with a v1 reader kept (§3.7): each attachment travels as
`{share, key, name, mime, size, cid, expiresAt}` inside the sealed message. ⚠ A v1 envelope has
no attachments whatever it carries. Every pointer is validated in `openMail`, to the same rules
the row uses, so nothing the collector stores can make it throw.

**Collecting** writes the rows with the message, then fetches **in the same `SyncMail` run** (D12),
up to 50 MiB a run. Each chunk is verified by its AEAD frame, and the total against the size the
*message* declared.

- ⚠⚠ **The chunk count is the sender's word** and is bounded before anything is sized or fetched
  by it: exactly as many chunks as a file of that size is uploaded in, none empty (threat model
  T-ML-10). Unbounded, one pointer made every sync run out of memory.
- **"Here" means the whole file.** A local file of another size is a write that was cut short: it
  is fetched again, never served, and never uploaded.
- ⚠⚠ **The relay decides what is gone, never the device's clock.** A share the relay answers `410`
  for, or that does not verify, marks the attachment `unavailable` — which syncs to every device,
  so a clock a month fast must not be able to write it. `shareExpiresAtEpochMs` is for display.
- A share the relay answers with an **error** for is skipped and tried next run; only an
  unreachable relay ends the run. One share that always errors cannot starve the rest.
- A failed upload **revokes** the share it started. Rows are re-read after every suspension
  before they are written, so a row removed meanwhile stays removed.

**New shared pieces:** `ShareReader` + `fetchShare` and `uploadShareBytes` in
`:sync-service-common` (the Kotlin twin of the web viewer's reader — one copy of the
open-and-verify logic), and `RestShareReader` in `:sync-service-proxy`. ⚠ The reader sends **no**
credential, on purpose: a JWT would tell the relay which device opened which share.

**Decisions, taken 2026-11-25 as recommended:**

- **D10 — Transit lifetime: 30 days.** A device that has not synced in 30 days gets the message
  with `unavailable` attachments.
- **D11 — Size limit: 25 MiB of attachments per message**, Proton's and Gmail's figure.
- **D12 — Recipients fetch eagerly**, on each device, in the run that collects the mail.

**Owed:**

- ⚠⚠ **The bytes do not sync between a user's own devices.** The design's at-rest home is the
  content plane of the user's realm (an `OnDemand` property, the `Workout.Streams` precedent);
  what is built keeps the bytes in each device's own file store. Every device with the row
  fetches from the share itself, so within the 30 days all of a user's devices get a copy — but a
  device added later, or one offline past the window, never does, and a draft's attachments exist
  only on the device that attached them.
- **A delivery whose bytes are on no device stays owed for ever.** If the only device holding a
  sent message's attachments is lost before it uploads, the outbox entry is never given up.
- **Bytes are only cleaned up on the device that sent or deleted.** The other devices get the
  tombstones and keep the files under `/.mail/attachments/`: `FileDatabase` cannot list a
  directory, so there is nothing to sweep by. A crash between writing a file and its row leaves
  one too.
- **Two devices that send one draft at once, with different attachments, can lose the sender's
  own rows**: each removes the other's set as superseded, and the merge then picks one. The
  recipients are unaffected (each got a complete message).
- **Rows of a message deleted for good that arrive afterwards stay**, as the message itself can
  (§3.7).
- **On the web, the "is it here" check reads the file**: `IndexedDbFileDatabase` has no cheap
  size.
- **Storage accounting**: neither the sender's transit copy nor a device's kept copy is checked
  against the storage quota (D3).
- **Nothing revokes a share early** when the sender deletes the message (threat model T-ML-09).
- **Attaching reads the whole file into memory**, and so does a fetch: fine at 25 MiB, not a
  design for larger limits.

### 3.9 The Mail app (desktop only, 2026-11-25)

Mail is its own app, `app.tenshu.mail`, like Calendar and Contacts: three modules and an entry
in Control's catalogue.

| Module | What it is |
|---|---|
| `:mail-shared-logic` | Compose-free. `MailRepository` over the mail service, the thread-grouping rule (`MailThreads`), and three view models. |
| `:mail-shared-ui` | Compose. Folders, the conversations of one folder, the open conversation, and the composer. |
| `:mail-desktop` | The window and the Koin graph. |

⚠⚠ **Desktop only, and in no release.** There is no `mail-android` or `mail-ios`; the modules have
one JVM target each. Mail is not in `scripts/lib/app-catalogue.sh`, so no release, store or smoke
script builds it, and it has no icon (`scripts/check-icons.py` says so). Its catalogue entry
carries a Mac binding alone. This is deliberate: the hazard in §3.6 (*a device on a release
without the mail service drops mail rows for good*) means no released build may write a mail row
until every released client carries the schema, and this app writes them.

#### What a folder shows

A thread has no folder; each message has its own. So a conversation row is built per folder
(`MailThreads`, pinned by `MailThreadsTest`), following what the Proton and Gmail click-throughs
showed:

- A thread has a row in a folder when at least one of its messages is there.
- In **Drafts** every draft is a row of its own. A draft is opened to be written, and two drafts
  of one thread grouped into a row would leave one of them unreachable.
- In **Sent and Trash** the row stands for the messages in that folder only.
- In **every other folder** (Inbox, Archive, one this version does not know) it stands for the
  whole conversation except what is in Drafts or Trash. That is what puts the user's own reply
  into the Inbox conversation it answers.
- A row is unread only for an unread message **in that folder**.
- ⚠ A row's actions, and an open conversation's, act on the thread's messages **in the folder
  being viewed**. Archiving an Inbox conversation leaves the user's own replies in Sent.
- A folder this version does not know is listed in the sidebar by its own name, never hidden.

#### Reads and writes

- The messages relation is read whole and narrowed in memory. A listing never projects `body`;
  the open conversation projects it for every message and keeps one thread. ⚠ Correct at the size
  a mailbox is today. A thread index is what replaces it.
- A message's attachments are the rows of its current `contentId` (§3.8), read with both keys.
- Names come from the contact service: the name the user gave the person, else the one the
  contact claimed, else a short form of the key.
- A recipient is **picked from the contacts**, never typed: an address this version could not
  deliver to is not offered.
- The draft's id is minted once per composer, because the composer needs it to attach a file and
  the operation returns nothing. Once, so a save that was written but not acknowledged is not a
  second draft on retry.
- A composer opened and closed leaves no draft. From the first change on it saves 1.5 s after the
  last one, and every route away from it (another conversation, a new message) goes through its
  own close, and so does closing the window: it stays open if the save fails.
- ⚠⚠ A draft that cannot be read **closes the composer**. It is never shown as empty fields: the
  next save would write the blanks over a draft that merely failed to load, or recreate one
  deleted on another device.
- A read of the messages that fails emits nothing, so a mailbox does not go blank and an open
  conversation does not close because one read did.
- Sending is the local write (§3.7). The composer closes on it; the mailbox then starts the
  exchange that delivers, and what is still owed shows on the message from the outbox rows.
- A failure reaches the screen as an error copy key and, for a refused parameter, the service's
  reason code. The words are the app's.

#### The live run (2026-11-26)

Two users on one Mac, each a dev Control with its own data root and socket directory, against
`scripts/local-commerce-stack.sh` (relay, commerce, mail server):

1. Each Control: start fresh, then sign up at the local commerce (the code is in its log).
2. Alice creates an invite in Contacts; Bob redeems the link in Drive (*Shared*, *Redeem an
   invite*); both confirm the same six digits.
3. Alice writes Bob a message in Mail with one attached file and sends it. Mail reports
   *1 delivered*; the mail server logs one `POST /mail/{address}`, the relay one `POST /share`
   and one chunk.
4. Bob checks for mail: *1 received*, unread in the Inbox, from "Alice". He opens it and saves
   the attachment, which is byte-identical to the file Alice attached.
5. Bob replies. In Alice's Inbox the conversation shows her message and his reply as one thread.

What it showed that no test had:

- ⚠ The window had no themed surface, so the theme's text was drawn on the window's own
  background. Fixed before the run; a Compose test of the panes is still owed.
- The notice about the last exchange sat above the folder list and moved every folder down a
  row when it appeared. It is below the list now.
- ⚠⚠ **Every dev Control must be given `TENSHU_DATA_DIR` and `TENSHU_IPC_DIR`.** Without the
  first it shares the installed Control's Keychain wrap key, which a failed read replaces
  (`wrapKeyServiceFor`).

#### The second-device run (2026-11-26)

One user on two devices: Alice's second dev Control joined her realm by pairing (*Add a device*,
*Show a code* on the first, the code pasted into the second), Bob as before. Mail ran on all three.

What held, with nothing changed:

- Bob's message reached both of Alice's devices. One collected it; the other got the row through
  the realm and fetched the attachment from the transit share on its next exchange. All copies
  byte-identical.
- Read state, a move to Archive, a new draft and an edit to it each showed on the other device
  within seconds. The contact was there on the paired device too.

What it showed that no test had:

- ⚠⚠ **A paired device has no account session**, so the mail server refuses its posts. Mail said
  *"Your plan does not include sending mail"* while the message went out through the first
  device 40 seconds later. It is `not-signed-in` now, with its own sentence, and such a device
  posts nothing (§3.7).
- ⚠⚠ **A delivered copy's outbox entry stayed on the device that wrote it.** The delivering
  device's tombstone arrived and deleted nothing: a row saved through an app's session was never
  in the receiving device's tombstone index (§3.7, *Known limits*; the fix is in sync, and is not
  mail's alone). The stale entry was refused every minute and stopped the flush before the next
  message, whose attachment only that device held, so that message could not leave from either
  device. After the fix it went out on the next exchange: the paired device uploaded, the first
  one posted.
- ⚠⚠ **`MailMessageMerger` was never called on a device.** `MailMessage` declared the default
  conflict strategy, and sync asks a merger only for `ConflictStrategy.Merge`; every case in
  `MailMessageMergerTest` passed and whole rows were resolved by last writer wins. The trait
  declares `Merge` now and `syncIsToldToMergeMailMessages` reads it the way sync does.
  `MailMessageMergeSyncSystemTest` (`:system-test-utils`) drives two and three devices' changes
  through the real operations, the relay and ingest, in both arrival orders, and goes red if the
  trait goes back to the default. ⚠ What it found is the first bullet of *What the fixes leave
  open*, below.
- A composer left open did not show an edit made on the other device, and *Send* would then
  have sent text other than what was on screen. While nothing is unsaved the composer follows the
  stored draft, and closes if the draft was sent or deleted elsewhere (`ComposeViewModel.follow`).
- After *Send*, a message still waiting read *"0 received, 0 delivered"*. A run that leaves
  copies owed says how many are waiting.

⚠ What the fixes leave open:

- **`not-signed-in` cannot tell a paired device from an unreachable account server.** A host's
  token provider answers `null` for both, so a signed-in device that has no token yet during an
  account-server outage reports it too. The sentence covers both; telling them apart needs the
  provider to say which.
- **A message changed on two devices converges on every device, whatever order the changes
  reach the relay in.** Measured by `MailMessageMergeSyncSystemTest`, which runs each case with
  the earlier change pushed first and with the later one pushed first:
  - A mark-read on the phone and an archive on the tablet both survive on both.
  - A message collected by two devices is filed, read, and carries the earlier receipt on both,
    including when the freshly collected copy is the one pushed first.
  - With three devices, where A archives and pushes last, B marks read and pushes first, and C
    pulls B's block before A's, all three end archived and read. No device writes the row again
    and none sends its merged row on: each reaches the same row from the two blocks.
  - A block that arrives older and adds nothing is merged, compared with the stored row, and not
    saved: a device's own earlier block coming back after a peer's later one writes nothing
    (`aDevicesOwnOlderBlockComingBack_isNotWrittenToTheRowAgain`).
  - Where the earlier change loses (two moves of one message, two edits of one draft), the later
    one wins whole on both devices, in both orders.

  ⚠⚠ This rests on `MailMessageMerger` declaring `mergesOlderStates`. A device pulls its own
  pushed block back, so a peer's earlier change can arrive older than the last block ingested for
  the row; sync merges such a block only for a merger that declares its merge is the same
  whichever side is newer, and drops it otherwise (`docs/sync/design.md` §4.2). A rule added to
  the merger that prefers `incoming` would break the declaration silently on devices and loudly
  in `MailMessageMergerTest`, which runs every case both ways round.
  ⚠ What it does not cover: a block a device never receives. That device catches up with the next
  write of the row by a device that holds the change. Nor a device on a build from before this
  rule: it still drops the older block, so it can disagree with its peers about a message until
  the message is next changed. No version bump is owed for the rule, because no stored or wire
  shape changed.
- **A copy that no device with a credential ever posts keeps its shares alive.** A device with no
  credential uploads, and renews at expiry, the attachments of every copy it still owes; nothing
  caps that by age.

⚠ Not re-run by hand after the fixes: a message written on the paired device and delivered by
the first, to see its outbox entry leave the paired device. `TombstoneForALaterSessionsRowTest`
covers the cause. ⚠ An entry stranded before the fix stays: its tombstone was already consumed.

#### Owed

- The sync-activity capsule the other apps show. The suite sync banner and the storage banner are in.
- A search, labels, snooze, and the reading of `category`: the row carries them, nothing shows them.
- An Android and an iOS shell, and with them an icon and a store listing.
- A thread index, before a mailbox is large.
- Opening an attachment in place; today it is saved to a file the user chooses.
- More of the panes under test: `MailScreenTest` renders the mailbox, opening a conversation, leaving a
  composer, and the themed surface. The attachment rows and the dialogs are not rendered by any test.
- A live run after any change to the exchange: both above were done once, by hand.
- A composer that closes because its draft was sent or deleted elsewhere says nothing about why.
- Signing a paired device in to the account from Mail; today the notice points at Control.
- A sync-level test of two devices changing different registers of one message.

## 4. Security posture — the claims we may make

| Mail path | Server sees content? | Server sees metadata? | Claim |
|-----------|---------------------|-----------------------|-------|
| Tenshu → Tenshu | no | mail server: the sender's account witness, mailbox address, size, time (threat model T-ML-04). The relay: nothing for a message without attachments; with them, that this `ownerId` uploaded N attachments of these sizes, and the IPs that fetch them (T-ML-09) | end-to-end encrypted |
| Internet → Tenshu | edge, transiently | edge: from, to, time, subject (in the plaintext), sender IP | encrypted at rest; we can't read stored mail |
| Tenshu → internet | edge, until delivered | edge: from, to, time | encrypted at rest on our side; the recipient's provider reads it |
| OpenPGP user (e.g. Proton) → Tenshu | no | edge: envelope, sender IP | end-to-end encrypted (M2b, §12.2) |
| Tenshu → OpenPGP user | no | edge: envelope | end-to-end encrypted (M4, §12.3) |

⚠ **Subject lines are content.** Proton for a long time stored subjects unencrypted for
search. We don't need to: search is on the device, so the subject goes inside the sealed message.

⚠ **Remote content is a tracking channel.** Loading images reveals that the message was opened,
plus the reader's IP. Default to blocking remote content. A proxy that fetches images for the
user is a second plaintext-adjacent service that would need its own threat-model asset.

**Threat-model amendment owed with the code (House Rule 2), sketched here:** a new asset,
*A47 — mail in transit at the mail edge* (inbound plaintext between `DATA` and seal; the outbound
queue; the address↔inbox-mailbox map; DKIM keys), with threats for edge compromise (read live
mail from then on, not stored mail), a lawful-intercept order (same), address-map leakage, and
sending-key theft (spoofing as our domain).

## 5. Deliverability

Inbound is easy: anyone can run an MX. Outbound reputation is the hard part, and it is decided
mostly by spam complaints, not by infrastructure.

### 5.1 Smarthost first, own IPs later

- **M2–M3: send through a smarthost** that permits mailbox-provider traffic. Transactional APIs
  (Scaleway TEM, SES, Postmark) are built for app mail and generally prohibit or closely police
  person-to-person mailbox traffic. Read their terms before assuming. Relays sold to hosting
  providers exist for exactly this (MailChannels is the known example). We inherit their reputation
  and must obey their outbound policy and suspensions.
- **Own IPs** only once volume is steady and the abuse controls of §6 have been proven: warm-up
  over weeks, reverse DNS, enrolment in the feedback programs (Google Postmaster Tools, Microsoft
  SNDS + JMRP, Yahoo CFL — **all free**). ⚠ Check port-25 policy and IP-range reputation at the
  hosting provider first. Cloud ranges are often on policy blocklists, and some providers block 25
  outright.

### 5.2 Separate streams

⚠⚠ **User mail never shares an IP, provider account or sending subdomain with the OTP stream.**
One spammer on a shared stream means sign-up codes stop arriving, and
`commerce-otp-delivery-feedback.md` is the record of how invisible that failure is.

### 5.3 Table stakes

Aligned SPF + DKIM + DMARC (`p=quarantine` → `reject`), TLS everywhere, MTA-STS + TLS-RPT,
`List-Unsubscribe` where it applies, complaint rate held well under Gmail's published 0.3%
ceiling (aim < 0.1%). BIMI is optional and needs a trademark plus a paid certificate; skip it.

### 5.4 Microsoft

Outlook/Hotmail is the recipient most likely to junk a small, new sender silently. Budget for
support tickets with their sender-support team, and test with real Outlook.com accounts at every
phase. Don't infer Outlook placement from Gmail placement.

## 6. Abuse

⚠⚠ **The biggest operational risk is our own users.** A free account that can send to the internet
is a spam account within days of launch, and complaints burn the shared reputation for everyone.

- Sending to the internet is a **paid entitlement** (`mail.send-external`) from day one (D2).
  Receiving and Tenshu↔Tenshu stay free.
- Per-account rate limits (per hour/day, and on distinct recipients), stricter for new accounts.
- Outbound scoring on the edge (it sees the plaintext anyway), with automatic holds above a
  threshold.
- A human abuse inbox (`abuse@`, required by RFC 2142 and by every feedback program), with a
  response target.
- Account suspension goes through commerce's lifecycle, so it can't drift from billing.

## 7. Cost model

All figures are rough, ex-VAT, late 2026. ⚠ Vendor prices move and several are quote-only, so
re-check before committing.

### 7.1 One-off

| Item | Order of magnitude | Notes |
|------|--------------------|-------|
| Engineering M0–M3 | 4–8 engineer-months | the dominant one-off cost |
| Legal review (§8) | low thousands to ~€15k | registration, ToS, privacy policy, intercept/retention position |
| Domain(s) | ≈ €0 extra | the existing domain or a dedicated subdomain |
| Warm-up period | weeks of calendar time | not money, but it gates launch |

### 7.2 Recurring, fixed

| Item | €/month | Notes |
|------|---------|-------|
| Mail server host (the ciphertext queue of §3.5; one small VM, from M0) | 10–20 | same class as the relay box |
| Mail edge hosts (2 × small VM for MX redundancy + submission) | 30–60 | same class as the existing relay/commerce boxes (`hosting-provider-economics.md`) |
| Smarthost, entry tier | ≈ 10–100 | MailChannels lists a ≈ $80–100/mo hosting tier at 40k mails/mo and a cheaper API tier; quote-dependent |
| DNSBL feed for commercial use (e.g. Spamhaus DQS) | ≈ 0–100 | the free tiers exclude commercial use; quote-based |
| Microsoft / Google / Yahoo feedback programs | **0** | all free |
| Sender certification (Validity) | **skip** | reportedly ≈ $10k–50k/yr, quote-only; not needed at our scale |
| Monitoring, backups | ≈ 10 | |
| **Cash subtotal** | **≈ €100–300** | |

### 7.3 Recurring, variable (per active mailbox)

| Item | Per user/month | Notes |
|------|----------------|-------|
| Outbound sends (≈ 100–300/mo for a typical person) | ≈ €0.20–0.75 at smarthost list prices | drops sharply on own IPs |
| Mail storage (a few GB, growing) | already priced in the storage plan | counts against Drive quota |
| Relay mailbox churn | negligible | messages live minutes to days |

### 7.4 The real cost: people

⚠⚠ **Mail is an on-call service.** Lost inbound mail and blocked outbound are urgent in a way a
slow Drive sync is not. Abuse handling, blocklist delisting and Microsoft tickets come to roughly
**0.25–0.5 FTE** in steady state, and that is the line that decides viability. Valued at a modest
salary, that's €2–5k/month, which dwarfs §7.2.

### 7.5 How many users for it to be viable

Assuming mail is sold as an add-on (or a premium-tier bump) worth ≈ **€2–3/month** in margin
after variable costs:

| What must be covered | Monthly cost | Paying mail users needed |
|----------------------|--------------|--------------------------|
| Cash only (§7.2), founder does ops unpaid | €100–300 | **≈ 50–150** |
| Cash + 0.25 FTE | ≈ €2.5–3.5k | **≈ 1,000–1,500** |
| Cash + 0.5 FTE | ≈ €4.5–5.5k | **≈ 2,000–2,500** |
| Plus paying back the build (≈ 6 eng-months over 3 years) | +€1.5–2.5k | **+≈ 700–1,000** |

Being small doesn't hurt deliverability: at low volume, mailbox providers mostly score you on
authentication and complaint rate. Being small with one abusive user does. So the number that
matters early isn't the user count; it is keeping external sending paid-only.

## 8. Legal ⚖️

Owes counsel before M2 (the first internet-facing phase):

- In the EU an email service is a *number-independent interpersonal communications service*
  under the EECC. National transpositions can require registration and impose
  lawful-intercept and data-retention duties that differ by member state, so where the company
  sits matters.
- What an intercept order can actually obtain: by §4, live mail at the edge from the order onward,
  never stored mail. The ToS and privacy policy must say exactly that.
- Logging policy at the edge (sender IPs, client IPs on submission). Decide it deliberately, and
  publish it.
- Abuse/takedown process and its interaction with account erasure (A28's tombstoning).

## 9. Phases

| Phase | Scope | Exit criterion |
|-------|-------|----------------|
| **M0** | `:mail-server` (built, §3.5); the message model (built, §3.6); send and collect (built, §3.7); wiring into Control and an inbox UI on one platform (not built) | two paired users exchange mail with attachments; no edge exists |
| **M1** | `:mail-edge` inbound: MX, rspamd, seal-on-arrival, durable handoff; address registry | mail from Gmail and Outlook.com arrives on our domain; crash test shows no `250`-then-loss |
| **M2** | Outbound via smarthost, paid entitlement, rate limits, separate stream, DMARC enforcing | inbox placement at Gmail, Outlook.com and Yahoo measured and acceptable; threat-model A47 landed |
| **M3** | All platforms; device-local search; remote-content blocking; spam feedback from client | parity with M0–M2 everywhere |
| **M2b** | OpenPGP **receive**: per-address OpenPGP key, WKD publication, PGP/MIME + inline decryption and signature checks on the device (§12.2) | mail from Proton to a Tenshu address arrives encrypted without the sender doing anything; edge logs show ciphertext only |
| **M4** | OpenPGP **send** (§12.3); custom domains; IMAP/SMTP bridge in Control | each is separable; order by demand. OpenPGP send exits on the §12.5 matrix passing in both directions |
| **M5** | Own sending IPs (if volume justifies) | warm-up done, feedback programs enrolled |

### 9.1 Why this order: vertical slices, not backend first

- **The schema and the mailbox semantics come first.** They are the long-lived contract:
  once released, every reshape needs a version bump and a migration (House Rule 9). The edge, by
  contrast, is a replaceable stateless box. M0 proves the contract on Tenshu↔Tenshu mail, where
  no plaintext-touching server exists yet. Its backend is the mail server of §3.5, which holds
  ciphertext only.
- **Each phase is backend + one client, end to end.** An edge with no client to drain it, or a
  client with nothing to talk to, proves nothing. Use one platform (desktop JVM for iteration
  speed) until M3. The logic sits in `mail-shared-logic`, so further platforms are mostly UI and
  platform glue.
- **Inbound before outbound.** Receiving carries no reputation risk. Sending is where abuse and
  deliverability bite, so it ships last, behind the paid entitlement.
- **Start the calendar-bound work in parallel with M0:** counsel (§8), the sending domain and its
  DMARC record, and the smarthost's account and acceptance review. These take weeks of elapsed
  time and little effort, and M2 cannot start without them.
- **M2b can run in parallel with M2.** It is client-side plus static WKD files, with no
  dependency on outbound sending.

## 10. Decisions owed

- **D1 — Directory.** Keep "no directory" (E2EE only with contacts from the invitation handshake;
  everyone else gets the at-rest path), or publish inbox public keys per address (a directory,
  which the contact design deliberately avoided)? Recommendation: no directory in M0–M3; the edge
  can still seal internet mail to a key without anyone being able to *look up* that key.
- **D2 — Paid-only external sending from day one.** Recommendation: yes (§6).
- **D3 — Mail storage and Drive quota.** One pool or separate allowances?
- **D4 — Draining a mailbox without naming the owner.** **Decided with D9:** the drain is
  anonymous and capability-addressed (§3.5). What stays open is the IP-and-timing link (T-ML-04).
- **D9 — Where the mailbox lives.** **Decided 2026-11-24: its own server**, not the sync relay.
  Reasons and costs in §3.5.
- **D5 — Spam feedback.** "Mark as spam" sends the message back to the edge to train it, which
  re-exposes plaintext with the user's consent. Or the filter stays client-side only.
- **D6 — Jurisdiction and logging policy** (§8).
- **D7 — OpenPGP library** (§12.4). Recommendation: one permissively licensed Rust library (rPGP)
  on every target, falling back to Bouncy Castle/PGPainless on JVM+Android if the K/N or JS bindings
  cost too much.
- **D8 — Reuse of Proton/Tuta code** (§13). Recommendation: permissive libraries as dependencies,
  GPL apps as reference reading only, no GPL code in the tree.
- **D10–D12 — Attachments.** **Decided 2026-11-25:** 30-day transit, 25 MiB per message, eager fetch on each device (§3.8).

## 11. Pitfalls, collected

- ⚠⚠ Answering `250` before the sealed message is durable (§3.2).
- ⚠⚠ Inbox mailbox id = `ownerId` (§3.2).
- ⚠⚠ Sharing a sending stream with OTP (§5.2).
- ⚠⚠ Free accounts sending to the internet (§6).
- ⚠⚠ Putting mail routes or mail rows on the sync relay (§3.5, D9).
- ⚠ Treating the mail server's mailbox as storage — it is the delivery log; the realm is storage.
- ⚠ Rendering untrusted HTML without a strict sanitiser: mail HTML is an XSS surface on web and
  a layout-bomb surface in Compose.
- ⚠ Real-world MIME is broken in every way the RFCs forbid (bad charsets, mis-nested multiparts,
  winmail.dat). Parse defensively and keep the original bytes so a parser fix can re-parse.
- ⚠ Backscatter: bounce only during the SMTP session, never by sending a new message to an
  unverified `MAIL FROM`.
- ⚠ Large mailboxes: imports of tens of thousands of messages collide with the store resident-set
  ceiling (`bounded-store-cache.md`) and need paged listings from the start.
- ⚠⚠ Efail-class exfiltration in decrypted mail (§12.6).
- ⚠⚠ Copying code out of Proton's or Tuta's GPL apps (§13).
- ⚠ Schema: a new service starts at version 1 and joins `SchemaShapeBaseline` via
  `:system-test-utils` the day it exists (House Rule 9).

## 12. OpenPGP interop

### 12.1 Who it reaches

| Provider / client | Protocol | Encrypted interop |
|-------------------|----------|-------------------|
| **Proton** | OpenPGP, internally and externally | **yes — the reason to do this** |
| Mailbox.org, Posteo and similar | OpenPGP, opt-in | yes, for users who enabled it |
| Thunderbird (built-in), GnuPG, Mailvelope, Android key apps | OpenPGP | yes; a technical audience |
| Delta Chat, Autocrypt clients | OpenPGP via Autocrypt | yes |
| **Tuta** | its own protocol (TutaCrypt), not OpenPGP | **no** — only its password-protected links, which arrive as a link |
| Gmail, Outlook | S/MIME, enterprise only | not pursued |

PGP use in general is small. It is worth doing because Proton is OpenPGP end to end, and because
the receive half (§12.2) is cheap.

### 12.2 Receive (M2b, ≈ 3–6 weeks)

- **A per-address OpenPGP key**: v4, Ed25519 signing + Curve25519 encryption subkey. Generated
  on a device, private half in the realm next to the inbox key, never on the edge. It is a
  separate key from the inbox key (§3.4), not derived from it, so a flaw in one format can't reach
  the other.
- **WKD** (Web Key Directory) on our domain serves the public keys, advanced method
  (`openpgpkey.<domain>`). Publishing to keys.openpgp.org is optional and needs the user's consent:
  it is a public statement that the address exists.
- ⚠ **Check Proton's behaviour before relying on it.** We believe Proton looks up WKD for external
  recipients and encrypts automatically when it finds a key. Verify that against a real Proton
  account at M2b; if it needs the sender to trust the key manually, the exit criterion changes.
- **Decrypt on the device**: PGP/MIME (RFC 3156) and inline PGP; check signatures and show
  the result; keep the original ciphertext so a parser fix can re-process it. The edge can't
  spam-score an encrypted body, only the envelope. In practice spam rarely arrives encrypted.

### 12.3 Send (M4, ≈ 4–8 weeks)

- **Key discovery**, in order: a key already pinned for the contact, Autocrypt headers on mail
  received from them, the recipient domain's WKD, then keyservers. ⚠ Don't use Proton's own
  key-lookup API: it is not a published standard, and WKD covers Proton addresses anyway (verify
  at M4).
- **Trust is the bulk of the work.** Pin on first use; warn loudly when a pinned key changes;
  decide what an unpinned key found by lookup means (encrypt, but show as unverified). Most of
  this phase is UX, not cryptography.
- Sign everything sent; encrypt the subject with protected headers
  (`draft-ietf-lamps-header-protection`). ⚠ Clients render protected subjects differently, so
  test what the recipient sees.

### 12.4 Library (D7)

No mature pure-Kotlin OpenPGP implementation exists, and we ship on JVM, Android, iOS (K/N) and
JS.

| Option | Licence | Targets | Cost |
|--------|---------|---------|------|
| **rPGP** (Rust) | MIT / Apache-2.0 | all, via FFI on JVM/Android/iOS and wasm on web | one implementation everywhere; Rust toolchain in the build; bindings to write |
| Bouncy Castle + PGPainless | MIT-style / Apache-2.0 | JVM, Android only | mature; still leaves iOS and web |
| GopenPGP (Proton) | MIT | via gomobile on Android/iOS | Proton-tested behaviour; a Go runtime inside each iOS framework alongside K/N |
| OpenPGP.js (Proton-maintained) | **LGPL-3.0** | web | the obvious web choice; ⚠ the first LGPL-only component in our tree (`oss-licences.md` §4) |
| Sequoia (Rust) | **LGPL-2.0+** | all | strong implementation; same LGPL question |

⚠⚠ **More than one implementation means more than one set of interop bugs.** Whatever is
chosen, §12.5's matrix runs on every platform, not just one.

⚠ **The standard has split.** RFC 9580 (v6 keys) and GnuPG's LibrePGP have diverged. Generate v4
keys, accept v6 where the library supports it, and revisit later.

### 12.5 Interop matrix

Proton (web + mobile), Thunderbird, GnuPG on the command line, Mailvelope, Delta Chat, in both
directions: encrypted, signed, encrypted+signed, with attachments, with a protected subject, and
with a key that has rotated. This test matrix is the recurring cost. It never really finishes.

### 12.6 Pitfalls specific to OpenPGP

- ⚠⚠ **Efail-class exfiltration.** Refuse ciphertext without an integrity check (no MDC/AEAD →
  don't render). Never load remote content in decrypted mail. Never render an encrypted part and
  a plaintext part as one message.
- ⚠ **No forward secrecy.** A stolen OpenPGP private key reads every past message encrypted to it.
  It is one more reason to treat realm-key custody (§3.4) as the critical asset.
- ⚠ **Key loss = mail loss**, as for the inbox key.

## 13. Reusing Proton and Tuta code

Tenshu is **Apache-2.0**, and `oss-licences.md` §4 records that nothing GPL or LGPL-only ships
today.

| Source | Licence (as we understand it; re-check per repo) | Position |
|--------|-------------------------------------------------|----------|
| Proton apps (web, Android, iOS, Bridge) | GPL-3.0 | **read, don't copy** |
| Tuta apps | GPL-3.0 | **read, don't copy** |
| Proton/Tuta servers | not published | n/a |
| GopenPGP, Proton's go-crypto fork | MIT, BSD-3 | usable as dependencies |
| OpenPGP.js | LGPL-3.0 | usable as a dependency only after a §4.1 decision in `oss-licences.md` |

- ⚠⚠ **Copying GPL code makes that part of Tenshu GPL.** Vendoring a function, porting a file
  line by line, or translating it to Kotlin all count as derivative work. That would conflict with
  Apache-2.0 for anyone building on Tenshu. ⚖️ GPLv3 is also widely considered incompatible with
  App Store terms. Proton can ship its own GPL apps to the App Store because it holds the
  copyright; we wouldn't hold it for code we copied.
- **Reading is fine.** Protocols, formats, and the behaviour we need to match aren't
  copyrightable. The safe practice: read their code to understand behaviour, then write ours
  against the RFCs, and cite the RFC (not their file) in our comments. Copy no code or code
  structure, and don't keep their source open while writing ours.
- **Their behaviour is what we test against.** Interop is proven by the §12.5 matrix against
  their running apps, not by sharing code.
- **Trademarks:** "works with Proton Mail" (descriptive) is fine; their names or logos in our
  branding are not.
- ⚖️ Ask counsel to confirm the read-don't-copy rule and the LGPL position on web before M2b.
