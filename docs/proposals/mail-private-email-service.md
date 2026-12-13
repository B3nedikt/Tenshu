# Private mail — a Proton-style mail service on Tenshu

**Status:** v0.42 (2026-12-13; v0.42 imports Thunderbird's mail read, unread, flagged or deleted as its folder index shows it (§3.9 *Importing mail*); v0.41 deletes the files of pieces another device removed (§3.8 *Owed*); v0.40 splits Thunderbird's mbox files at its own separators, which no blank line comes before (§3.9 *Importing mail*); v0.39 imports Gmail's drafts as the user's unsent drafts, which open, edit and send like any draft (§3.9 *Importing mail*); v0.38 reads imported mail again from its source piece when the reader improves (§3.9 *Reading imported mail again*); v0.37 removes the pieces of a message deleted for good that reach a device after the delete, so the relay frees their bytes (§3.8 *Owed*); v0.36 collects a long draft's superseded content versions while it is open, so autosave keeps one, not one per save (§3.8 *Owed*); v0.35 reads the last of WHATWG's single-byte charsets, IBM866, macintosh and x-mac-cyrillic (§3.2 *Reading internet mail*); v0.34 leaves the user's own addresses out of the search results and the open conversation's header, as the list does (§3.9 *The user's own addresses*); v0.33 imports the labels the user made in Gmail, from an English export (§3.9 *Importing mail*); v0.32 adds *Mark all as read* for a folder or label (§3.9 *What a folder shows*); v0.31 keeps Gmail's unread state on import (§3.9 *Importing mail*); v0.30 keeps the threads Gmail put Takeout's mail in (§3.9 *Importing mail*); v0.29 reads the East Asian charsets, Shift_JIS, EUC-JP, ISO-2022-JP, GBK and gb18030, Big5 and EUC-KR (§3.2 *Reading internet mail*); v0.28 reads the legacy single-byte charsets, Central European, Cyrillic, Greek, Turkish, Baltic, Hebrew, Arabic, Thai and Vietnamese (§3.2 *Reading internet mail*); v0.27 keeps the bytes of every imported message as its source piece, so a reader fix can read it again (§3.9 *Importing mail*); v0.26 recognises the user's own addresses (§3.9 *The user's own addresses*); v0.25 dates imported received mail by its own date, not the import's (§3.9 *Importing mail*); v0.24 files imported mail by Gmail's labels in any language and Thunderbird's flags (§3.9 *Importing mail*); v0.23 draws a message's own `cid:` images in its body (§3.9 *Showing an HTML body*); v0.22 drops invisible preheader padding from an HTML body's readings (§3.9 *Showing an HTML body*); v0.21 imports `.eml` and mbox files (§3.9 *Importing mail*); v0.20 adds the MIME reader for internet mail (§3.2 *Reading internet mail*); v0.19 publishes a draft's body when its composer closes (§3.8); v0.18 connects an image fetch only to an address its check passed (§3.9 *Showing an HTML body*); v0.17 can always load a contact's images (§3.9 *Showing an HTML body*); v0.16 loads a message's remote images when the user asks; v0.15 renders an HTML body from a sanitised document that loads nothing; v0.14 builds labels, Starred and user folders, in place at version 1 (§3.6 *Labels, starred and user folders*, §3.9); v0.13 moves long and HTML bodies and attachment bytes onto the realm's content plane, so every device of the user gets them, and reshapes `MailMessage` and `MailAttachment` **in place at version 1** by the maintainer's decision (§3.6 *Toward parity* item 1, §3.8); v0.12 corrects this line and the M0 row, records that the version-1 shape is in released builds (§3.6), and holds Mail out of any release until it reaches parity (§9); v0.11 adds a desktop Mail app, §3.9; v0.10 wires the service into Control, §3.6; v0.9 adds attachments, §3.8; v0.8 the click-throughs and the parity shape, §3.6). **M0's exit criterion is met on the local stack**: two paired users exchanged mail with an attachment in the desktop Mail app, and one of them on a second device (§3.9). Built and tested: the mail server (`:mail-server`,
§3.5), the message model and local operations (`:mail-service`, §3.6), and sending and collecting
between two contacts, end to end through the real server (§3.7), and attachments and long or
HTML bodies (§3.8): over the relay's share plane between users, and on the realm's content plane
between one user's devices. The service is **wired into the Control proxy** on Android, desktop, iOS and the web runtime (§3.6), and the Mail app runs on desktop only (§3.9).
⚠ **The mail server is not deployed**, so no build exchanges mail yet. ⚠ **Mail is held out of every release until it reaches parity with Proton** (§9). Everything from M1 on is proposal only; §10 lists the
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

**Reading internet mail** (step 5's parse; ⭐ the reader is built, 2026-12-11; the import calls it).
`MailMime.read` (`mail-service`, `org.tenshu.mail.mime`) turns a raw message into a
`MailMimeMessage`: the addresses, subject and date, the threading and list headers, a plain-text
and an HTML body, and every other part as an attachment, with its `Content-ID` for a `cid:`
image. It is common code because every device that drains the mailbox parses: Android, desktop,
iOS and the web runtime.
- ⚠⚠ **The input is the sender's.** The reader never throws on what a message contains, and its
  work is bounded by the input. Caps: 64 MiB read, 100 `References` (the root and the newest), multiparts 8 deep, 300 parts (counted while a
  multipart is scanned, so a body of bare delimiters holds no more), 256 KiB of headers per part
  (one unbroken line included). Each nesting level is one pass over its own bytes, and joined
  encoded words grow one buffer. What was cut is listed in `problems`, never dropped silently.
- ⚠⚠ **Every field is the sender's claim**: `From` is whatever the message says. Who sent it is
  known only from the edge's SPF/DKIM/DMARC verdict (step 1). The key of a received message must
  not come from `Message-ID` either (§3.6 *Toward parity* item 2).
- Which parts are the body: `text/plain` and `text/html` parts not marked as attachments and
  without a file name. Of a `multipart/alternative`, the last alternative of each kind, which
  RFC 2046 makes the sender's preferred. Body parts outside an alternative are joined, as a
  list's footer is. A forwarded message (`message/rfc822`) is an attachment, unread: its
  headers are not this message's. A part is `inline` only if it has a `Content-ID` a `cid:` can
  name and is not marked as an attachment: Apple Mail marks every attachment `inline`. An mbox
  `From ` line before the headers (exports) is skipped.
- Charsets: a label names the charset the WHATWG Encoding Standard says it does, as in a browser,
  so anything labelled ASCII or Latin-1 is read as Windows-1252 (it almost always is),
  ISO-8859-9 as Windows-1254, GB2312 as GBK and GBK as gb18030. Read: UTF-8, Windows-874 and 1250
  to 1258, ISO-8859-2 to -16, KOI8-R and KOI8-U, IBM866 (DOS Cyrillic), macintosh (Mac Roman)
  and x-mac-cyrillic; Shift_JIS (Windows-31J), EUC-JP, ISO-2022-JP,
  gb18030, Big5 (with HKSCS) and EUC-KR (with Windows' Unified Hangul Code). The tables are WHATWG's,
  generated into `MailMimeCharsets.kt` and `MailMimeCjkIndexes.kt` by
  `scripts/mail/gen-mime-charsets.py` (credited in `NOTICE`), and the decoders
  (`MailMimeCjk.kt`) follow WHATWG's. A label matches with case and everything but letters and
  digits ignored (`WIN-1251`, `iso88592`, `sjis`), plus the Microsoft code page names WHATWG leaves
  out (`cp936`, `cp949`). Bytes with no character are U+FFFD, and decoding goes on; where the
  standard puts bytes back, no byte is read more than three times, so decoding stays linear.
  An unknown label is read as UTF-8 and reported; so are the charsets WHATWG reads as one U+FFFD
  (ISO-2022-KR, ISO-2022-CN, HZ), UTF-16 and UTF-7. Where WHATWG's single-byte tables differ
  from older ones (a JVM's `x-MacCyrillic`, say), the reader follows WHATWG's.
  ⚠ One departure from WHATWG: ISO-2022-JP does not report an escape that follows another
  escape. The standard does, but a Japanese subject split into encoded words, each ending in
  ASCII, is exactly that once the reader joins them, and would read with a U+FFFD at every join.
  ⚠ The East Asian indexes are about 85,000 pointers. Stored as strings in a run-length form,
  which `MailMimeCjk.expand` turns into an array the first time a message needs that charset,
  they and their decoders add 139.6 KB to `mail-service`'s JVM jar and 145.8 KB to its JS klib
  (measured, 2026-12-11; the single-byte charsets added 10.0 KB and 12.4 KB). One character a
  pointer, without runs, they added 177.0 KB and 182.7 KB. iOS was not measured: Kotlin/Native
  keeps a string as UTF-16, about 120 KB for these. The web runtime could drop them: a
  browser's `TextDecoder` reads every one of these charsets, behind an `expect` that iOS and the
  JVM would answer with these tables (not built).
  ⚠⚠ The generator never cuts a table's strings between the two halves of a surrogate pair
  (fixed 2026-12-13). On Kotlin/JS a piece can end up a string constant of its own; half a pair
  alone becomes U+FFFD there, and every later pointer shifts. It read Big5 wrong on JS once an
  unrelated constant was added to `MailMime`, with the JVM unaffected.
  Unlabelled bytes and raw header bytes are UTF-8 if valid (RFC 6532), else Windows-1252.
  RFC 2047 words split mid-character are joined before decoding. RFC 2231 file names are read,
  continuations included. `format=flowed` is unwrapped.
- An attachment's name is its last path segment, never a path. Control and format characters are
  removed (a right-to-left override would show an `.exe` as a `.pdf`), and so are leading and
  trailing dots and spaces. Characters Windows refuses become `_`, a device name (`CON`) is
  prefixed, and the name is cut at 255 UTF-8 bytes on a character boundary.
- Its first caller is the import (§3.9 *Importing mail*), which writes the result as `mail` rows
  keyed by the bytes. Owed: the same for mail drained from the edge, keeping the raw bytes on
  the content plane so a reader fix can re-parse (§11), winmail.dat (TNEF),
  and PGP/MIME (M2b).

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
- Code: `servers/mail-server/` (`MailRouting.kt`, `SenderAuth.kt`, `MailRegistry`, `SqliteMailStore`).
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
message; a long or HTML body and the attachments are content pieces of the message's
`contentId` (§3.8), and labels live in rows of their own (§3.6 *Labels, starred and user
folders*). The reasoning, and what is still owed, is *Toward parity*, below.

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
| | `subject`, `preview`, `body` | Plain text; `preview` is the listing's collapsed first 200 characters. `body` is the whole body, or the start of an off-row one |
| | `bodyFormat` | `""` = `body` is the whole body; `text/plain` or `text/html` = the whole body is the content's **body piece** (§3.8) |
| | `contentId` | The off-row content of *this version* (the body piece, attachments), `""` = none; a new draft revision with off-row content takes a new id |
| | `attachmentCount`, `sizeBytes` | How many attachments this version of the content has (§3.8; the body piece is not one), and the whole size, body piece included |
| | `internetMessageId`, `inReplyTo`, `references` | Internet threading headers; `""` for Tenshu-to-Tenshu mail |
| | `security` | How it arrived: `LOCAL`, `CONTACT_SEALED`, and the edge's values to come |
| | `spamReason`, `listUnsubscribe`, `readReceiptTo` | Fixed at receipt; `""` = none |
| | `expiresAtEpochMs` | The **sender's** expiry, `0` = none |
| | `editedAtEpochMs`, `sentAtEpochMs` | Content stamps; `sentAt = 0` = an unsent draft, the only kind whose content may change |
| receipt | `receivedAtEpochMs` | When this user's device collected it; `0` for own mail |
| state | `folder` + `folderChangedAtEpochMs` | One of `INBOX`, `SENT`, `DRAFTS`, `ARCHIVE`, `TRASH`, the `labelId` of a user folder, or a folder a newer version knows |
| | `read` + `readChangedAtEpochMs` | |
| | `snoozedUntilEpochMs` + `snoozeChangedAtEpochMs` | `0` = not snoozed |
| | `category` + `categoryChangedAtEpochMs` + `categoryByUser` | The inbox category; a user's choice beats a classifier's |
| flags | `answered`, `forwarded` | Only ever become true |

**Folder rules** (`MailFolder.isAllowed`, the one copy the move operation refuses with and the
merger repairs with): Inbox holds only received mail, Sent only mail sent from here, an unsent
draft lives in Drafts or Trash, and Archive and Trash take anything that is not an unsent draft.
A well-formed folder this version does not know is placed like Archive and kept, never repaired
(*Toward parity*, below). A user folder is such a folder to these rules: the move operation
accepts one only while its `MailLabel` exists, and the merger judges it by form alone.

**Local operations:** `SaveMailDraft`, `MoveMailMessage`, `SetMailMessageRead`,
`DeleteMailMessage`, and for labels `CreateMailLabel`, `UpdateMailLabel`, `DeleteMailLabel`,
`ReorderMailLabel`, `ApplyMailLabel` and `RemoveMailLabel` (*Labels, starred and user folders*,
below). (Sending and the exchange with the server are §3.7.) Failures are typed `InvalidParameter`s, never sentences.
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
  the folder is the first of Trash, Spam, Inbox, Sent that it carries, else Archive. (As built,
  §3.9 *Importing mail*: Trash and Spam go to Trash, and Inbox stays in Archive.)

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
     `Workout` stream precedent (`services/health/health-service/.../Workout.kt`, a `dynamicProperty` with
     `Syncable(SyncStrategy.OnDemand)` plus a content-id slot), so they neither sync to every
     device nor bloat the store. Not sibling `Eager` rows: those fix listing reads but still sync
     every body everywhere. ⚠ `OnDemand` cannot be carried by a paged listing — fine for bytes a
     listing never shows.
   - ⚠⚠ **Whatever holds a draft's content carries the head's content stamps.** Merged
     independently by last-writer-wins, a body or attachment list could pair one device's subject
     with another's body, or a sent head with a draft body. Either reference the content by an id
     the head owns (a new draft revision = new content ids, decided by the head's merge), or give
     each piece the same stamps and order.
   - ⭐ **Built 2026-12-07** (as-built below and in §3.8). Raw MIME is not: nothing produces it
     before M1.
   - ⚠ Attachments cannot be shared by reference: the content plane is owner-scoped (§3.7). The
     collector re-homes the bytes into its own realm, and the 60 KiB envelope cannot carry HTML or
     attachments, so both travel by the `/share` route — a wire decision as much as a storage one.

   **As built.**
   - **The body piece is a `MailAttachment` row** with `kind = BODY`, key `contentId|body`, one
     per content version, `mimeType` `text/plain` or `text/html`. Reusing the attachment row
     means transit, `unavailable`, publishing, superseded-set removal and the delete cascade are
     one code path for both. ⚠ `attachmentCount` and every listing of attachments leave it out;
     completeness (`completePiecesOf`) requires it when `bodyFormat` says there is one.
   - **`SaveMailDraft` decides** (optional `htmlBody` parameter): a plain body of at most
     `MailBodyFormat.INLINE_MAX_CHARS` (8 Ki characters) stays on the row; a longer one, or any
     HTML body, is written whole as the body piece, at most `MailBodyFormat.MAX_BYTES` (2 MiB,
     apart from the 25 MiB of attachments), and the row keeps the start of its plain text
     (`MailHtml.toPlainText` for HTML), which search and the listing read locally.
   - ⚠⚠ **A changed off-row body is a new content version**: a new `contentId`, the body piece
     and every attachment row written again under it (the attachments' `blobId`s carried, so no
     bytes are copied). An unchanged body keeps the `contentId`, so an autosave that did not touch
     the body writes no piece, ⚠ on the device that minted that version only: anywhere else the
     save writes a copy, and the minting device collects its own superseded versions (*Owed*,
     §3.8, the autosave entry). `AddMailAttachment` and `RemoveMailAttachment` carry the body piece
     into the version they write. The merger gains `bodyFormat` in `CONTENT_ORDER`, so the format,
     the row's start of the body and the `contentId` always come from the same side
     (`MailMessageMergerTest.anOffRowBodyGoesWithItsContentId_whole`).
   - **The bytes are `MailAttachment.Bytes`**, a `dynamicProperty` with `Syncable(OnDemand)` +
     `PrimaryContent`, addressed by `MailAttachment.ContentRef` (= `blobId`) bound to
     `ContentReferencing.CONTENT_ID`; resolved by `GetMailAttachmentBytes`, written on a device by
     `MailAttachmentBytesPropertyWriter` (registered in every host). §3.8 has the publish and pull
     paths.
   - **The envelope is version 3** (§3.8).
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

6. ⭐ **Built 2026-12-07** (*Labels, starred and user folders*, below), except that a user's
   removal is a row and not a delete: the reason is there.
   **Labels are rows.** `MailLabel` (`labelId`, `name`, `color`, `kind` = `LABEL`/`FOLDER`,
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
7. ⭐ **Built 2026-12-07.** **User folders**: `folder` holds a system name or the `labelId` of a `FOLDER` label, and
   `isAllowed` treats one like Archive. A deleted folder leaves a dangling `folder`; the listing
   shows such mail under Archive.
8. **Deleting for good cascades**: one tombstone per content piece and per membership row, not
   only the head. ⭐ Built for content pieces (attachments and the body piece, with this device's
   bytes); the relay frees the content once the last row naming it is gone. ⭐ **Built 2026-12-07
   for the membership rows** too.
9. **Later, as their own row types**: filters, signatures, identities/aliases. Scheduled send is a
   `sendAt` on `MailOutboxEntry`, not on the message.

**No conversation row.** As in Proton, state stays on each message and the conversation is built
in the listing. What move, label and read do on a conversation is the conversation rule of §3.9.

**The sealed envelope** needs Cc, the HTML body and attachment references (by `/share`), and
`inReplyTo`: a `MAIL_ENVELOPE_VERSION` raise, safe now that older versions stay readable (above).
⚠⚠ Bcc never goes into an envelope every recipient opens: each Bcc recipient gets a copy sealed
for them alone.

#### Labels, starred and user folders (built 2026-12-07)

Items 6 to 8 of *Toward parity*, in place at version 1 (the ⚠⚠ paragraph of *Wired into Control*,
below). `MailMessage` is unchanged: labels live beside it, in two row types of their own, both
`Syncable(Eager, Merge)` and listed by maintained relations (`MailService.labels`,
`MailService.labelEntries`).

**`MailLabel`, one row per label or user folder**, keyed `labelId`:

| Field | Meaning |
|---|---|
| `labelId` | Minted by the client (`l-` and random hex). ⚠ Never shaped like a system name (`[A-Z][A-Z0-9_]*`) in any case, so `spam` is refused too, and never holds `|` |
| `kind` + `parentId` | `LABEL` or `FOLDER`, and the parent folder, `""` = top level. Fixed at creation |
| `name`, `color`, `notify` + `editedAtEpochMs` | The definition: at most 100 characters, `""` or `#RRGGBB`, Proton's per-folder notification switch |
| `order` + `orderChangedAtEpochMs` | The place among its siblings |

- A folder nests under a folder and a label under a label, at most three deep. A label whose
  parent is gone, or whose parents form a loop, is listed at the top level.
- **Starred is a system label**, `MailLabel.STARRED`: it has no `MailLabel` row, and needs none to
  be applied. There is no `starred` field.
- Reordering places a label between its new neighbours (the midpoint of their `order`), and
  renumbers the siblings only when no gap is left.

**`MailLabelEntry`, one row per (message, label)**, keyed `"$messageId|$labelId"`, the
`AlbumEntry` precedent:

| Field | Meaning |
|---|---|
| `messageId`, `labelId` | The pair |
| `sortKey` | The message's listing date (received, else sent, else edited), so a label view can sort without the message row |
| `applied` | Whether the label is on the message |
| `byUser` + `changedAtEpochMs` | Who wrote this state, and when; an automatic application has `byUser = false` and stamp `0` |

⚠⚠ **A user's removal is a row (`applied = false, byUser = true`), not a delete.** The brief said
delete + tombstone, and that cannot keep "user beats automatic": sync accepts a block newer than a
tombstone as a recreate (`docs/sync/design.md` §2.6), so a filter on another device applying the
label at its next collect would bring back what the user took off. The removal row outranks it by
the merger. The rows a removal leaves are small, and deleting the message or the label removes them.

**`MailLabelEntryMerger`** (`mergesOlderStates`): the state of the side greater by
`(byUser, changedAtEpochMs, applied)` wins whole. So a user's row beats an automatic one whatever
the stamps; between two user rows the later change wins; on a tie, applied beats removed.
`sortKey` is the larger of the two. **`MailLabelMerger`** (`mergesOlderStates`): `kind` and
`parentId` from the greater `(kind, parentId)`, which only matters if two devices minted the same
id; the definition whole by `(editedAt, name, color, notify)`; the place by `(orderChangedAt, order)`.
⚠ Every rule is a maximum over a total order, so two devices merging in opposite orders agree.
`MailLabelMergersTest` merges each case in every order; `MailLabelSyncSystemTest` runs it through
real sync on two and three devices, in every push order.

**Writer rules**, the two of the message row plus one:

1. A user's change is stamped past the clock and past the stored stamp.
2. A change that changes nothing writes nothing (applying an applied label, removing one that is
   not on, renaming to the same name, reordering a label already in place).
3. ⚠⚠ An automatic application (`applyMailLabelAutomatically`, the seam a filter at collect will
   call) writes only when there is **no row at all** for the pair. It never touches a user's row.

**Operations**, each failure a typed `InvalidParameter`:

| Operation | Refuses |
|---|---|
| `CreateMailLabel(labelId, kind, name, color, parentId?, notify)` | A bad id, kind, name or colour (`BAD_FORMAT`); a parent of another kind or that is gone, a label too deep, or a retry that changes kind or parent (`OUT_OF_RANGE`). A retry with the same kind and parent is a no-op |
| `UpdateMailLabel(labelId, name, color, notify)` | Starred (`OUT_OF_RANGE`), a label that is gone (`GONE`) |
| `DeleteMailLabel(labelId)` | Starred (`OUT_OF_RANGE`), a malformed id (`BAD_FORMAT`). Deletes the row and every membership row of the label, one tombstone each |
| `ReorderMailLabel(labelId, beforeLabelId?)` | A label that is gone (`GONE`), a `before` that is not a sibling (`OUT_OF_RANGE`); `null` = last |
| `ApplyMailLabel(messageId, labelId)` | A folder (`OUT_OF_RANGE`: a folder is moved into), a label or message that is gone (`GONE`) |
| `RemoveMailLabel(messageId, labelId)` | A malformed id (`BAD_FORMAT`) |

`starMailMessage` and `unstarMailMessage` are apply and remove with `STARRED`.
`MoveMailMessage` accepts a user folder that exists.

**Cascades.** `DeleteMailMessage` deletes the message's membership rows with one tombstone each.
`DeleteMailLabel` does the same for the label's. ⚠ **Deleting a user folder writes nothing to the
mail in it**: the `folder` of each message keeps the dangling id, and readers list it under
Archive (`MailFolder.listedAs`). A system-shaped value this version does not know (`SPAM` from a
newer version) is still shown by its own name; only a non-system-shaped id that is no longer a
folder reads as Archive. That is why a `labelId` must never look like a system name.

**Known limits.**

- ⚠ **A write racing a delete brings a row back**, because sync takes a later block over a
  tombstone as a recreate:
  - Applying a label on one device while another deletes the label, or deletes the message,
    leaves a membership row for something that is gone. Readers ignore an entry whose label is
    gone (`TenshuMailRepository`) or whose message is gone; nothing sweeps it yet.
  - Renaming or reordering a label on one device while another deletes it brings the label back,
    without its memberships. Reordering can renumber the siblings, so this can revive a label the
    user did not touch. The user can delete it again.
  - Owed: a sweep that deletes and tombstones entries whose message or label is absent.
- Mail in a deleted folder is listed as Archive, so "Move to Archive" skips it and the dangling id
  stays stored. Moving it anywhere else rewrites it.
- `sortKey` is fixed when the row is written, so a label on a draft keeps the draft's date at that
  time. Today's label view sorts by the message rows, not by it.
- No filters yet, so nothing calls the automatic seam outside tests.

#### Wired into Control (2026-11-25)

The service is in the proxy's schema list, so it ships in every app that runs a proxy: Control on
Android and desktop, the iOS route-1 runtime, the hub (it boots the desktop module), and the web
runtime.

- **Schema list:** `coreSchemaConfigurations()`; pinned in `PinnedServiceVersions`, in
  `SchemaShapeBaseline` (26 mail lines with labels, none reshaped) and in the property-kind
  baseline (the five relations).
- **Each `PlatformProxyModule`** registers `MailMessageMerger`, `MailLabelEntryMerger` and
  `MailLabelMerger`, calls `initMailService()`, and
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

⚠⚠ **Until Mail's first release, `MailMessage` is reshaped in place at version 1, with no bump and
no migration (decided 2026-12-07).** Released builds carry the version-1 shape (macOS 1.0.5 and
1.0.6, Linux 1.0.5; the iOS pin names `tenshu/mail/service` at 1), but no released build writes a
mail row: no mail server is deployed and the Mail app is in no release (§9). So no store anywhere
holds a row worth keeping, as when version 1 was first reshaped. Regenerate the schema baselines
with each reshape. ⚠⚠ The first release that ships the Mail app or a deployed mail server freezes
the shape: from then on every change to a stored row is a version bump with a `SchemaMigration`
(House Rule 9).

The content-plane slice (*Toward parity* item 1) is the first such reshape: `MailMessage` gained
`bodyFormat` (after `body`) and `MailAttachment` gained `kind` (after `position`).
`SchemaShapeBaseline` and the property-kind baseline were regenerated; `PinnedServiceVersions` did
not move.

- ⚠⚠ **The hazard this leaves:** a released Control decodes mail rows positionally as the old
  version 1, so a reshaped row written by a development build is misread or dropped there, and a
  version-1 store a development build opens is read wrongly the other way. Today that takes a
  development run of the Mail app on a realm a released build also syncs, which is accepted for
  internal testing.
- ⚠⚠ **Before any release that can write a mail row**, either bump `MailService` (so the
  released peers are fenced by the schema gate instead of misreading), or make sure no released
  client still carries the old version-1 shape. This is on top of the hazard below.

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

### 3.8 Attachments and off-row bodies (built 2026-11-25; on the content plane 2026-12-07)

The last piece of M0's exit criterion ("two paired users exchange mail with attachments"): **built
and tested** between two users with real cryptography over an in-memory mail server and share
plane (`MailAttachmentTest`), and reviewed once (threat model A46, T-ML-09, T-ML-10). ⚠ Like the rest of mail it has no server to talk to and no UI yet, and one part of the
design is **not** built — see *Owed* below.

| What | Where | Lifetime |
|------|-------|----------|
| Attachment details | `MailAttachment` rows in each user's own realm (`Syncable(Eager)`), listed by `MailService.attachments` | Durable, with the message |
| Piece bytes, on a device | In the proxy's file store under `/.mail/attachments/{blobId}`, once the device has them | With the message, on that device |
| Piece bytes, at rest | **On the content plane of the user's realm**: `MailAttachment.Bytes`, CEK-sealed chunks keyed by `blobId`, published by any device that holds them, pulled on demand by any other | Until the last row naming them is deleted, then the relay's grace period |
| Piece bytes, in transit | One **`/share`** record per piece on the sync relay, created by the sender (`K_share` fresh, `shareId` random), read anonymously | 30 days (D10) |

A **piece** is an attachment, a message's body piece (§3.6 *Toward parity* item 1), or an
imported message's source piece (§3.9 *Importing mail*): all are `MailAttachment` rows and are
kept and published the same way. ⚠⚠ Only `kind` `""` is an attachment: listed, counted by
`attachmentCount`, and sent. Every enumeration of a message's attachments asks for that kind,
never "every piece that is not the body", so a kind a newer version adds stays out of all three.
⚠ Only from this version on: a proxy built before the source piece selected "not the body", so
on such a device a synced imported message lists its source and has no complete pieces. That is
harmless while imported mail is never sent or edited and Mail is held out of releases (§9).

⚠⚠ **The share is the delivery log, never the durable copy** (`retention-quota-model.md` §2). A
device that only kept a pointer to the sender's share would lose the attachment when the share
expires, the sender revokes it, or the sender's account closes. So every device **fetches the
bytes and keeps its own copy**; nothing is ever shown from the share.

**The row.** `MailAttachment`: `attachmentId` (= `contentId|position`, or `contentId|body`),
`messageId`, `contentId`, `position`, `kind` (`""` = attachment, `BODY`, `SOURCE`), `blobId`, `fileName`,
`mimeType`, `sizeBytes`, `inlineCid`, the transit pointer (`shareId`, `shareKey`,
`shareExpiresAtEpochMs`) and `unavailable`; plus the named slot `ContentRef` (= `blobId`), the
content edge the relay keeps the bytes alive by. ⚠⚠ Every save sets it (`saveMailAttachmentRow`,
the one writer): a bare composite declares no content, and the relay would free bytes a row still
names.

#### The content plane (2026-12-07)

The durable copy of a piece is the realm's, not a device's:

- **Publishing.** `publishMailContent` hands every piece of every message's **current** content
  that this device holds whole, and has not published yet, to `ensureContentOnRelay` (rows
  drained first, then the bytes). It runs after `AddMailAttachment`, when a composer closes
  keeping its draft (`PublishMailDraft`, for that draft only), and at the start and end of every
  `SyncMail`, with or without a mail server. So a draft's attachments reach the user's other
  devices at once, its body when its composer closes or at the next `SyncMail` (an autosave
  publishes nothing: each one is a new version of the body, and publishing each would leave a
  blob per pause on the relay), and a received message's bytes as soon as the collecting device has fetched them from the share.
  ⚠ Idempotent across devices: content already resolvable is not uploaded again, only this row's
  edge is declared. A local marker (`/.mail/published/{blobId}`) keeps a device from asking again.
- **Pulling.** `GetMailAttachmentData` returns this device's copy, else resolves
  `MailAttachment.Bytes` on demand from the content plane and keeps it. So a device added after
  the 30-day window, a device offline past it, and a device opening a draft another device
  attached to all get the bytes (`MailContentPlaneSystemTest`). `ensureUploaded` pulls the same
  way, so the device that sends need not be the one that attached.
- **Freeing.** Deleting a message for good, or sending it (superseded sets), tombstones the rows;
  the relay frees a blob after the last row naming it is gone. One blob is named by every
  content version of a draft that carries it, so it lives while any does.
- **D12 stays:** recipients still fetch eagerly from the share in the run that collects the
  mail, which is what re-homes the bytes into the recipient's realm before the share expires.
  `unavailable` now means only that the transit copy is gone; a device of the user that already
  has the bytes, or the content plane, still serves them.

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

⚠⚠ **Uploading and posting can fall to two different devices.** Only a device with an account
session can post (§3.7), and a device uploads to the share only bytes it holds or can pull from
the content plane. So a device with no session still uploads the attachments it holds of every message still
owed, in every run and past any entry it cannot post; the share pointers sync with the rows, and
the device with the session posts. A device whose credential the server *refuses* uploads nothing
further in that run.

**The envelope is version 3**, with v1 and v2 readers kept (§3.7): each attachment travels as
`{share, key, name, mime, size, cid, expiresAt}` inside the sealed message, and an off-row body as
one more pointer, `bodyPart` (version 3), whose `body` is then the plain start of it. ⚠ A v1
envelope has no attachments and a v2 one no body part, whatever they carry. Every pointer is
validated in `openMail`, to the same rules the row uses, and a body part must be `text/plain` or
`text/html`, at most `MailBodyFormat.MAX_BYTES`, with no `cid`, so nothing the collector stores
can make it throw. ⚠ A sender writes version 3 **only for a message with a body part**, and
version 2 otherwise, with no `bodyPart` key at all: a contact whose app predates body parts reads
every message that has none, and keeps one that has (`Unsupported`) for an updated app. The
received `contentId` hashes the body part in only when there is one, so the ids of mail without
one are unchanged.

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

- ⭐ *Fixed 2026-12-07:* the bytes sync between a user's own devices (*The content plane*, above).
- ⭐ *Fixed 2026-12-12:* **delete-for-good reaches the pieces that arrive after it.** Piece rows
  another device wrote before it saw the delete (an attachment added, a long body edited) used to
  belong to no message and keep their bytes on the relay for good. Every `SyncMail` now runs
  `removeOrphanedAttachmentRows` first, with or without a mail server, and before the publish so
  none is published again. It removes a piece as a delete for good does (a tombstone each, so the
  relay drops its content edge, and the local bytes no remaining row of the message names) when:
  - its message is **not here and tombstoned**, read from sync's `SubtreeReapOrdering`
    (`deletionPointOf`, the recorded tombstone or reap point, the same on every device). ⚠⚠ Absent
    alone is not enough: absent also means "not arrived yet", and such a piece is kept;
  - and the piece is **older than that tombstone** (`versionOf`), the rule `docs/sync/design.md`
    §2.6 applies to a container's children. A newer piece belongs to the message **recreated** over
    the tombstone (imported or collected again, with ids derived from its bytes): its writer saved it
    before the message row, which is newer still and on its way. The orphans the sweep is for are
    always older: a message row written with them after the tombstone would have recreated the
    message, and they would not be orphans.

  ⚠⚠ A piece with **no version** is kept, unlike a local reap, which counts it as older. A
  slice-snapshot row has none until the log reaches it, and may be a recreated message's piece under
  the same derived id; the next `SyncMail` after its version is known removes it if it is an orphan.
  ⚠⚠ Each tombstone is stamped **at the message's tombstone** (`emitAt`), never now: a tombstone
  stamped now would outrank a recreated message's piece on every device, were this device wrong about
  it, while one at the deletion point removes only what the delete already covered.

  A host with no sync has no ordering to ask and removes nothing. Pinned by
  `MailOrphanedPiecesTest`, with sync's answers set by hand.
- ⭐ *Fixed 2026-12-13:* **bytes of removed pieces** go from every device, not only the one that
  removed them. A piece row also goes by another device's tombstone, which runs no code of mail's,
  so its file stayed for ever, and `FileDatabase` cannot list a directory to find it later. Now a
  store-wide observer (`RemovedMailBytesRecorder`, installed by `initMailService`) notes the file and
  the published marker of every piece row removed, by any path, in a device-local list
  (`/.mail/removed`), and every `SyncMail` (`sweepRemovedMailBytes`, before the publish, with or
  without a mail server) deletes in one transaction those that:
  - **no stored row names**. ⚠⚠ Never at the removal itself: a draft's copy keeps the `blobId`,
    two readings share their source, a re-import writes the same derived ids;
  - **no upload is still queued from** (`hasQueuedContentAt`), and were noted before that was asked;
  - **belong to no message the outbox still owes** (a `PENDING` entry). ⚠⚠ A row the delivery misses
    may come back, and the delivery needs its bytes (`theOutboxNeverPostsAMessageWithAShortSet`
    caught this).

  The marker goes when no row has its id, so the same row imported again declares its edge again.
  ⚠⚠ An import and a re-read take their derived ids off the list (`keepMailBytes`) **before**
  writing the bytes, which land before their rows: a sweep in between would take them. A row of
  theirs removed since loses its marker there too, or written again before the sweep it would
  never declare its freed edge. ⚠ Each note is an **append** (`writeBytesRange`), since it runs
  in every removal's lock and a burst of tombstones would otherwise rewrite the list per piece.
  A note that cannot be written is dropped (it costs disk, never mail).
  ⚠ Rare and left: a tombstone for the same derived bytes landing between an import's
  `keepMailBytes` and its rows, with a `SyncMail` in that gap, takes the import's bytes; a removed
  version's minted marker (`/.mail/minted/`) is not noted, a few bytes each. Pinned by `MailRemovedBytesTest`
  and, across two devices, `MailImportSyncSystemTest`.
- ⚠⚠ **The publish marker is per row, not per blob** (`publishedMarkerOf(attachmentId)`, fixed
  2026-12-13): the relay keeps content while some row declares it, and each row declares its own
  edge. Two rows can name one blob (a draft's attachment carried into its next version, an imported
  message's source under each reading); with a marker per blob the second row never declared, and
  removing the first freed bytes the second still named.
- ⚠ **The publish marker is local**: a device that published a blob does not publish it again,
  even if the relay has since freed it (every row naming it deleted, then a row naming the same
  blob written later). Rare, since a draft's rows are written again before the old ones go, and
  a version built on another device's never names that device's body blob (the autosave entry
  below).
- ⭐ *Fixed 2026-12-12:* **a long draft keeps one content version, not one per autosave.** Each
  save that changes an off-row body still mints a version (the head owns it), but the device that
  minted a version now collects it once its own message row has moved past it
  (`removeOwnSupersededVersions`): rows with tombstones, and the body bytes no remaining row
  names, so the relay frees them too. Safe while the draft is open because of two rules together:
  - **only the minting device collects**, noted locally (`/.mail/minted/<contentId>`), after its
    later-stamped row names the new version;
  - **no device builds on a version it did not mint as it is**, whatever the writer:
    - a save writes a copy, the body from what it was given and the attachment rows naming the
      same files;
    - a send of a version with a body piece writes such a copy first, then sends it. ⚠ A runtime
      with no file store (the web) cannot write one, so it refuses that send as not ready; a
      draft whose body is on the row still sends there;
    - adding or removing an attachment writes a new version anyway, and gives its body a blob of
      its own (`bodyToCarry`), from the bytes this device holds. The composer opens a draft only
      with its whole body, so a write from it has them; without them the write is refused as not
      ready.

  So the only message rows naming a collected version are the minting device's own earlier ones,
  which never win the merge again, and no other version names a body blob it frees. The
  stale-device case above (an older version, only the subject changed) now writes a copy, so it
  cannot name a collected version. Attachment blobs need no copy: a collected version names only
  files the current one names too.
  - ⚠ Only versions **with a body piece** are collected: a runtime with no file store (the web)
    keeps an inline version on a save, since it cannot mint one.
  - ⚠ Only versions naming **the same attachment files**, in order: a device still showing an
    older version may copy it and must find every file it names. A version from before an
    attachment change therefore stays until the draft is sent or deleted, as before.
  - ⚠⚠ Never an **imported draft's** version (one holding a source piece, §3.9 *Importing
    mail*): its ids are derived from the file, so two devices that each imported the file count
    it as minted. It stays until the draft is sent or deleted.
  - The first write on a device after another device's edit mints one copy; that is the cost.
  - ⚠ A save on a device that did not mint the version, of a draft whose attachment rows have not
    all arrived, is now refused as not ready where it used to keep the version. It lasts as long
    as the rows take to sync.
  - ⚠⚠ **Every device must carry this rule before any collects.** A build without it keeps another
    device's version on a subject-only save, and if that save wins, the version it names may be
    collected. Harmless while Mail is in no release; a build that ships Mail ships the rule.
  - ⚠ The notes leak when a draft is sent or deleted on another device: the minting device loses
    the rows by tombstone, not through `removeAttachmentRowsExcept`, so its note stays. One empty
    file per such draft.
  - Pinned by `MailBodyTest` (the eleven tests after
    `aChangedBodyIsANewContentVersion_carryingTheAttachments_andAnUnchangedOneIsNot`).
- ⚠ **Two devices sending one draft at once** can remove a body blob's only local copy:
  `removeAttachmentRowsExcept` keeps the blobs of the rows this device holds, and a merged head
  may name a version whose rows have not arrived yet. Rare; the same race predates body pieces
  for attachments.
- **The web runtime has no file store for mail** (`MailPlugin`, `attachments = null`): it cannot
  save an HTML or long body (`NOT_READY`) and cannot pull bytes. Its writer is registered, so
  that is a wiring change.
- **A delivery whose bytes are on no device and not on the content plane stays owed for ever.** If the only device holding a
  sent message's attachments is lost before it uploads, the outbox entry is never given up.
- **A crash between writing a file and its row leaves the file for good**: no row was ever
  removed, so nothing notes it, and `FileDatabase` cannot list a directory to find it. The bytes of
  removed pieces are swept (*Owed*, above).
- **Two devices that send one draft at once, with different attachments, can lose the sender's
  own rows**: each removes the other's set as superseded, and the merge then picks one. The
  recipients are unaffected (each got a complete message).
- **Rows of a message deleted for good that arrive afterwards** are removed by the next `SyncMail`
  when they are older than its tombstone (*Owed*, above); the message itself can still return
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
| `:mail-shared-logic` | Compose-free. `MailRepository` over the mail service, the thread-grouping rule (`MailThreads`), the search rule (`MailSearch`), and four view models. |
| `:mail-shared-ui` | Compose. Folders, the conversations of one folder, the search field and its results, the open conversation, and the composer. |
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
- ⚠⚠ **The conversation rule.** A row's actions, and an open conversation's, split in two:
  - **Move, read and delete** act on the thread's messages **in the folder being viewed** (in a
    label view, on the labelled ones). Archiving an Inbox conversation leaves the user's own
    replies in Sent.
  - **Label and star** act on **every message the row stands for**: in Inbox, Archive or a user
    folder that takes in the user's own replies in Sent, never a draft or anything in Trash;
    in Sent, Trash or a label view, what that row shows; in Drafts, the one draft. A conversation labelled from the Inbox is then whole in
    the label view. "Label as…" starts from the labels every one of those messages carries, and
    only the boxes the user changes act. Its *Also archive* switch is the move half, so it archives
    only what is in the folder being viewed.
  - Pinned by `MailLabelThreadsTest` and `MailLabelsAppTest`.
- **Mark all as read** (built 2026-12-12) is over the list whenever the folder or label being
  viewed has unread mail. It marks the messages the view's unread number counts
  (`MailActions.unreadInView`): in a folder the unread ones in it, in a label view the unread
  labelled ones outside Trash. It asks first, naming how many, because which messages were unread
  cannot be brought back. ⚠ It acts on the list as shown: mail that arrives meanwhile stays unread.
  - `setMailMessageRead` takes a list of ids, at most `SetMailMessageRead.MAX_MESSAGE_IDS` (500),
    and the repository sends a longer one in several calls. One call is one write batch. ⚠ An id
    with no message is skipped, not refused, so a message deleted on another device since the list
    was shown does not fail the rest; a message already as asked keeps its stamp. A failed call
    leaves the earlier calls' marks in place, and the bar then offers the rest.
  - Pinned by `MailServiceLocalTest`, `MailAppTest` and `MailScreenTest`.
- A system-shaped folder this version does not know (`SPAM` from a newer one) is listed in the
  sidebar by its own name, never hidden. A user folder is listed by its `MailLabel` name, nested
  under its parent; mail whose folder was deleted is listed under Archive (§3.6).

#### Labels and Starred

- The sidebar lists the system folders, **Starred**, the user folders (nested, each with an edit
  button) and the labels, each section with a button to add one. The editor renames, recolours,
  moves a label up or down, and deletes it after asking.
- A **label view** (Starred is one) lists a thread when a message of it outside Trash carries the
  label, and the row stands for those messages. Each row shows the folder its mail is in.
- A row has a star toggle and its labels as chips. An open conversation has a star toggle,
  "Label as…" and "Move to…" (every system folder that fits, and the user folders), and chips on
  each message.
- ⚠⚠ **A move takes what the folder can hold and leaves the rest** (`MailActions.allows`, the
  service's `MailFolder.isAllowed`): a label view, Archive or a user folder holds received mail
  and the user's own replies together, and moving such a set to Sent or Inbox moves only the
  messages that folder allows. The repository stops at the first refusal, so a move of the whole
  set would move part of it and then fail.
- "Label as…" takes the boxes as they were when it opened: a sync that changes the labels while it
  is open does not reset what the user ticked.
- Deleting the label or folder being viewed returns to the Inbox.

#### Reads and writes

- The messages relation is read whole and narrowed in memory. A listing never projects `body`;
  the open conversation projects it for every message and keeps one thread. ⚠ Correct at the size
  a mailbox is today. A thread index is what replaces it.
- Search (below) is the one other read that projects `body`, and only while a query stands.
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

#### Showing an HTML body (built 2026-12-10)

An open conversation renders an HTML body once it has read the whole of it. Until then it shows
the row's plain start, as before. Code: `MailHtml.toDocument` reads the body into a `MailDocument`
(`:mail-service`), and `MailDocumentView` renders that (`:mail-shared-ui`). The view never touches
the HTML itself.

- ⚠⚠ **The document is the sanitiser.** It holds text, paragraphs, headings (h1 to h6), lists with
  their bullets or numbers, quotes, preformatted text, rules, and bold, italic, underline, strike
  and code runs. Nothing else survives: no style sheet, no `style` or `class`, no frame, form or
  script, and no attribute but a link's `href` and an image's `alt` and `src`. An image's source
  is kept only when it is `https`, and is loaded only when the user asks (below); a `cid:` one
  is kept apart, as the `Content-ID` of a part of the message.
- ⚠⚠ **A link keeps its target only when it is `http` or `https`**, checked after removing white
  space and control characters as a browser does, so `java\nscript:` is caught, and invisible
  format characters (zero-width space, byte-order mark), so the target asked about is the one that
  opens. Every other scheme (`javascript:`, `data:`, `file:`, `cid:`, relative) leaves its text as
  plain text. `mailto:` is dropped too, until a click on one can open the composer. ⚠ So is a
  target with a user part (`https://bank.example@other.example/`), which reads as one host and
  opens another.
- ⚠⚠ **A click on a link asks first** (`LinkConfirmation`) and shows the host on its own line,
  then the whole target. The text of a link is the sender's and can name a different place from
  the one it opens. ⚠ A host in another script is shown as written, not as punycode.
- ⚠⚠ **No image is loaded until the user asks, for that message.** Until then an image is a
  placeholder with its `alt` text, and a line under the body says the images are not loaded, so
  the sender cannot tell the message was opened (§4, *Remote content is a tracking channel*), with
  a **Load images** button when any of them has an `https` source. A click fetches that message's
  (at most 50, four at a time, never another message's) through `MailImages` and draws them in
  place, at their own size up to 560 by 800 dp; an `http` or `data:` image stays a placeholder,
  and the line under the body says whether the images loaded or could not be. The
  open conversation keeps what it fetched, so a message scrolled away and back is not fetched
  again, and keeps at most 40 million pixels of images in all (160 MB); past that an image stays a
  placeholder. The choice for one message is not remembered: a conversation opened again asks
  again.
- An image whose source is `cid:` names a part of the same message, by its `Content-ID`
  (RFC 2392, percent-decoded, matched in any case). It is drawn **without asking**: its bytes are
  already on the user's realm, so drawing it fetches nothing and tells the sender nothing. The part
  is decoded within the same pixel bounds as a remote image and counts against the same 40 million
  pixels. A part drawn in the body is not listed again as an attachment; one that could not be
  drawn (a format the decoder cannot read, over the pixel budget) stays listed, so it can still be
  saved. ⚠⚠ A `cid:` source is never a `MailRun.imageSource`: those are the ones fetched from the
  sender's address, so it is a separate `imageCid` that only a part of the message can answer.
  ⚠⚠ **Only a part of the same message**: parts are kept by message and id, so a reply in the
  thread that names another message's `Content-ID` shows a placeholder, never that image. A part
  not on this device yet stays a placeholder; it is tried again when its row changes or the
  conversation is opened again.
- ⚠⚠ **A contact's images can always load** (**Always load from Ana**, beside **Load images**).
  The contact's key fingerprint goes into `MailPreferences.ImagesAlwaysFrom`, a `REALM`
  preference, so the choice follows the user to every device; their mail then loads its images
  when it opens, and a line under it says so with **Ask each time** to undo it. ⚠⚠ Only a contact
  can be trusted: a received message's sender fingerprint is the contact whose sealed message it
  was (`MailExchangeTest` pins that another contact cannot claim it), while an internet sender's
  address is whatever the message says, so internet senders are never offered this. ⚠ Until the
  list is read, and when it cannot be, nobody is on it, so an unknown answer never loads an image.
  ⚠⚠ A change reads the stored list just before writing it and adds or removes one contact, so a
  screen that never got the list cannot write it back empty; a change that did not land is taken
  back on screen. ⚠ The whole list is one row: two devices changing it at the same moment keep the
  later write.
- ⚠⚠ **What one fetch may do** (`DesktopMailImages`): `https` only, to a host whose every
  address is public (not this device, a private or link-local range, or an IPv6 form that carries
  an IPv4 address to a gateway: 6to4, NAT64), so a mail cannot make this device send requests into
  its own network (a router's admin page, a local service); never through a proxy, which would
  connect somewhere the check did not; no cookies, no `Referer`, a generic `User-Agent`; at most
  three redirects, each checked as the first request was; at most 5 MiB read, and 30 s for all of
  it, so a server sending a byte at a time is given up on; and an image of at most 16 million
  pixels decoded, read from its header before any pixel is, then kept at most 1,600 px on its
  longer side. ⚠⚠ The connection goes only to an address the check passed: the HTTP client's
  (OkHttp) one lookup of the host *is* the check, so a name that answers with a public address
  once and a private one next (DNS rebinding) is refused at the lookup the connection uses. The
  host is checked as the client reads it (percent-escapes decoded, full-width digits and dots
  mapped), since a host that comes out as a literal address is connected to with no lookup; and
  every socket the client opens refuses a non-public address as well, whatever route led to it.
  Closing the conversation cancels a request in flight. Decoding is Skia's alone, on a sender's bytes, as in any mail client that shows
  images.
- Tables are read cell by cell, in order. Mail uses tables mostly for layout, and a grid would
  give a contact's markup control over the screen's width.
- ⚠ **Bounded against a layout bomb.** Quotes and lists deeper than six are shown at six; past
  4,000 blocks the rest of the body runs on in the last block, a line per block, in the kind that
  block had; past 1,000 runs in a block the rest of its text is one plain run, never a styled or
  linked one; and more than one empty line in a row, or a break before any text, is dropped. Only
  a quoted block is measured twice (its bars need its height).
- ⚠⚠ **Linear in the body's length**, like `toPlainText`: tags, attributes and quoted values are
  each read once, with no search that runs to the end of the body, and nothing that has run on
  past the block cap is scanned again. `MailDocumentTest` pins the speed on 2 MiB of unclosed
  tags, quotes, comments and nesting, and on a run-on block that opens with a long blank stretch.
- ⚠ A line or block of nothing a reader can see (white space, format characters, the combining
  grapheme joiner) is empty, in both readings. Mailing tools pad a hidden preheader with such
  characters so the inbox shows no body text; kept, they were the message's whole preview.
- The message's `body` stays the plain-text reading. A reply quotes it and a search reads it.

#### Importing mail (built 2026-12-11)

*Import mail…* in the sidebar reads a file the user chooses: an mbox export (Gmail's Takeout,
Thunderbird, or Apple Mail's `Name.mbox` folder), told by its first bytes `From ` after any byte
order mark, or else one message (`.eml`). `MailImporter` reads the file in chunks, off the main
thread, and `MailMbox` splits it as it is read, so an export of many gigabytes is never held
whole. ⚠⚠ A `From ` line separates only when a header line follows it, and only at the start
of the file, after a blank line, or when it is an envelope (a bare `From`, or a sender and a date
with a time and a year). Thunderbird writes its separator straight after the message before, with
no blank line, and in an IMAP account's offline store often as a bare `From `; it also leaves a
body line that begins `From ` unescaped, which must not cut its message in two. Known limits:
a body line `From` alone, or a `From ` line after a blank line, followed by a line shaped like a
header (`Note: …`, a URL) still separates; and a body that really ends in a blank line loses it
where no blank line comes before the separator. Each message then goes to `ImportMailMessage` on its own,
which parses it with `MailMime` (§3.2 *Reading internet mail*) and writes it. The sidebar counts
as it goes, then says how many were imported, how many could not be, and how many were left out
as deleted.
- ⚠⚠ **The key is the file's bytes** (`importedMailMessageId`), never its `Message-ID`, which is
  anyone's to choose (T-ML-02). Importing the same file again, on any device, writes nothing: a
  message already here is left exactly as the user has filed it since.
- ⚠⚠ **Nothing about an imported message was checked.** Its row says `MailSecurity.IMPORTED`, and
  its parties are internet addresses, never a contact's fingerprint, so it can never pass as a
  contact's sealed mail or earn a contact's trust (*Always load from*). Its date is clamped to
  now, and is both when it was sent and when it was received. ⚠⚠ Never the import's own time:
  received mail lists and shows by `receivedAt`, so years of mail would all read as the minute
  of the import, and two devices importing one file would write different rows. A file with no
  `Date:` is dated by its import, so only such a file differs between devices; the merger keeps
  the earlier time.
- It is filed by what its exporter said of it (`MailExportMarks`), else in Archive, and is read
  unless Gmail said otherwise (below):
  - Gmail's Trash and Spam (`X-Gmail-Labels`) go to **Trash**: there is no Spam folder yet, and
    Trash keeps what it holds.
  - Gmail's Sent is the **user's own** mail (`MailOrigin.OWN`), listed by when it was sent and
    never offered to send again, in **Sent** unless it was also in the Inbox (mail to oneself),
    then in Archive.
  - Gmail's Drafts is the user's **unsent draft**, in **Drafts** (*Gmail's drafts*, below).
  - ⚠ Gmail's Inbox stays in **Archive**, against the click-through's proposed mapping above:
    years of old mail must not bury the mail that arrives.
  - Gmail's Starred, or Thunderbird's flag (`X-Mozilla-Status` `0x0004`), puts the Starred label
    on it, written as automatic (`byUser = false`), so a star the user later removes stays removed.
  - Gmail's `Unread` label imports the message unread, its read stamp `0`, so the user's own
    mark later wins on every device (`MailMessageMergerTest`). Where the exporter said nothing,
    it is read.
    - ⚠ Never unread in Trash: Gmail's Spam is mostly unread, and a count of it helps no one.
    - ⚠ `Unread` is matched in English only: no source names its translations, so mail from an
      export in another language imports read until a real localized export shows them.
    - ⚠ Thunderbird's read flag in the message (`X-Mozilla-Status` `0x0001`) is **not** used:
      in an IMAP account's offline store the field may keep the flags from when the message was
      downloaded, so years of read mail would import unread. Its index is (*Thunderbird's
      index*, below).
    - A large Takeout's unread mail gives Archive a large unread count; *Mark all as read*
      clears it (*What a folder shows*).
  - **Thunderbird's index** (`ThunderbirdIndex`, built 2026-12-13). Beside a folder's file `Name`
    Thunderbird keeps `Name.msf`, its index of the folder, in Mozilla's Mork text format. Where
    the chosen file has one, each message is imported with its flags there: unread without the
    read flag, starred with the flagged one, left out when deleted (`0x0008`, or `0x200000`
    marked deleted on an IMAP server that deletes by marking).
    - ⚠⚠ The index replaces the message's `X-Mozilla-Status`, which Thunderbird wrote once when
      it stored the message; the index is what it showed. Where there is no index, the field is
      used as before, its read flag still not.
    - ⚠⚠ **Except a deletion: either one leaves the message out.** Thunderbird marks a deleted
      message in the file at once and commits its index later, so a file read while Thunderbird
      runs, or after it crashed, can be ahead of the index. A deleted copy never comes back:
      undoing or moving writes a new copy at a new offset.
    - ⚠⚠ **A row is found by where the message starts in the file** (its `storeToken`, the
      offset of its separator line; `MailMbox.offset`; in an older profile `msgOffset`, the same
      offset in hexadecimal, until Thunderbird next touches the row), and used only when the `Message-ID` it
      records is the message's, so an index older than the file names no wrong message. A row
      with no `storeToken` (a local folder from before Thunderbird wrote one) is keyed by its
      offset in a local folder but by the message's UID in an IMAP one, so it is used only with
      a matching `Message-ID`. A message the index does not surely describe imports as if there
      were none.
    - An index that cannot be read, or is larger than 256 MiB, is no index. The reader never
      throws on what the file holds, stays linear in its size, keeps only the four columns it
      uses, and skips a transaction the file says was aborted. A row with no flags (a deleted
      message's, its cells cut) says nothing. Its shapes were checked against Thunderbird's own
      Mork writer and message database code, not yet against a real profile's index.
    - The flags reach the operation as `ImportMailMessage`'s `thunderbirdFlags`, read by the
      app, not the proxy: the proxy never sees the user's files. Only the desktop app reads an
      index today.
    - Pinned by `ThunderbirdIndexTest`, `MailMboxTest`, `MailImporterTest` and `MailImportTest`.
  - ⚠ A message Thunderbird had deleted (`0x0008`, kept in the file until the folder is
    compacted) is **left out**: the operation answers `ImportMailMessage.LEFT_OUT`, and the sidebar
    counts it apart from failures.
  - ⚠⚠ **Takeout writes the system labels in the account's language** (`Posteingang`,
    `Gesendet`, `Papierkorb` in German). They are matched, case-folded, against Gmail's names in
    73 languages (`GmailSystemLabels`, from got-your-back, Apache-2.0, credited in `NOTICE`). An
    English-only match would read every German system label as the user's own.
  - ⚠⚠ **An exporter's mark counts only where the exporter writes it**: Takeout's
    `X-Gmail-Labels` as one of the message's first two fields beside `X-GM-THRID`, Thunderbird's
    `X-Mozilla-Status` as its first. Every server and the sender write below that, so a sender
    who puts `X-Gmail-Labels: Sent` into a message cannot make it pass as the user's own, nor
    `X-Mozilla-Status: 0008` have it left out of the import.
  - **The labels the user made in Gmail become labels** (`GmailUserLabels`, built 2026-12-12),
    nested as Gmail nests them by `/`, and put on the message automatically (`byUser = false`),
    as the star is.
    - Left out: Gmail's system labels in any language, its pseudo-labels (`Opened`, `Unread`,
      `Archived`, `Important`, `Drafts`, `Chat`, and its categories by name, `Category Updates`),
      and what other mail clients wrote through IMAP (`IMAP_…` keywords, `[Imap]/…` folders).
      ⚠ A label of the user's with one of those names is left out with them; one that only
      starts like them (`Category Theory`) is kept.
    - ⚠⚠ **English exports only.** The pseudo-labels are known in English alone, and in another
      language each would become a label on most of the user's mail. The importer's scan of the
      first 1000 messages (`MailImporter.scan`) decides for the whole file: Gmail wrote it in
      English when one of them carries `Opened` or `Unread` where Takeout writes labels. Not
      `Inbox`, which other languages' Gmail call it too. ⚠ Decided per file, not per message: in
      a real export most labelled messages carry no other label that shows a language. The
      import is told with `ImportMailMessage`'s `gmailLabels`; without it no label is made. A
      file whose labels are in another language says so after the import
      (`ImportNote.LABELS_NOT_IMPORTED`): importing it again brings nothing.
    - A label the user already has, by the same name under the same parent (without case, as
      Gmail compares), is used rather than made again. A new one takes an id derived from its
      parent's id and its name (`importedLabelId`), so two devices importing one export make the
      same label, and goes last among its siblings. A label an import made and the user renamed
      is found by that id, so its Gmail mail still goes to it.
    - The labels are made before the message is written, so a failure leaves no message without
      them. A path deeper than labels nest (`MailLabel.MAX_DEPTH`) keeps the
      rest in its last name; a name a label may not have is left out.
    - A label the user deletes is made again only by mail not imported before: importing the
      same bytes again writes nothing.
    - Pinned by `MailMimeTest`, `MailImportTest`, `MailImporterTest` and `MailAppTest`.
    - Tried on a whole Gmail Takeout export (2026-12-12), an English-language account: the scan
      read it as English, and the labels made, and the messages they went on, matched one for
      one a count of the user's own labels taken from the file by a separate script. Nothing
      failed. The scan of that export found that most messages carrying a label of the user's
      carry no other label showing the export's language, which is why the decision is per file.
  - ⚠ The names are matched in every language at once, not only the export's: a user's own
    label that is another language's system name (`Gesendet` in an English account) is read as
    that system label. Narrowing to the export's language is owed.
- Its pieces are written as a draft's are (bytes, then the rows that name them) under ids derived
  from the key, so two devices importing one file write the same rows. They are published at
  once, so the user's other devices can open it. An HTML body is the body piece, with the plain
  text alternative (or a reading of the HTML) as the row's start. A plain body longer than the row
  holds is a piece, cut at its 2 MiB limit. A message with more attachments, or larger ones, than
  a message may hold is refused, and counted. ⚠ Publishing reads only the message's own rows:
  reading every piece row in the store per message made a large import quadratic.
- Its thread is a hash of the root of its `References` chain (the reader keeps the root however
  long the chain), else of what it replies to, else of its own id, so a reply joins the thread
  it names. A message can claim a place in any thread
  whose root id it knows; it can join one, never change a message in it.
- ⚠ **Takeout's mail keeps Gmail's threads.** Where Takeout's two fields lead the message (the
  same guard as its labels), its thread is a hash of its `X-GM-THRID` instead, in a domain of its
  own so it never equals a `References` root (`internetThreadId`). Gmail also joins mail by
  subject that names no other message, which `References` cannot see, so this keeps the user's
  conversations as Gmail showed them. Only a decimal id of at most 20 digits counts.
  - ⚠ A Gmail thread and a `References` thread are never merged: a reply that arrives later,
    not from Takeout, threads by its headers, so it does not join the imported conversation.
  - Mail imported before this keeps the thread it was given, since importing it again writes
    nothing. So a newer export of a conversation imported before this splits it in two: the old
    messages stay in their `References` thread, the new ones join the Gmail thread.
- Tried on real messages exported from a mail provider (2026-12-11): every one imported, its
  pieces read back byte for byte, and an mbox written from them split back unchanged. It found
  the preheader padding above.
- Tried on a whole Gmail Takeout export (2026-12-11), an English-language account:
  - The reader read every message, none too large and none failing.
  - `X-GM-THRID` and `X-Gmail-Labels` were the first two fields wherever Takeout wrote labels,
    where the forgery guard reads them.
  - The `Delivered-To` scan named the account's address.
  - An imported part filed and dated as designed.
  - It found HTML mail whose plain alternative is only blank lines, which left the row with no
    preview and nothing to search. ⚠ Such an alternative now gives way to the HTML
    (`ImportedBody`).
  - It confirmed the pseudo-labels owed below (`Unread`, `Opened`, `Category …`, `Important`,
    and `IMAP_…` keywords from IMAP clients).
- **Tried on a real Thunderbird profile** (2026-12-13: its IMAP accounts' offline stores and its
  local folders, read in place on the maintainer's Mac, results only).
  - ⚠⚠ It found the splitter requiring a blank line before a separator: it kept about one
    message in six whole, merging the rest into their neighbours, and cut messages at body lines
    beginning `From `. Fixed as above; Thunderbird's own separator count and the messages read
    now agree.
  - The reader itself read every message without an error; no subject came out with a U+FFFD.
    One message names UTF-7, which the reader does not know (WHATWG gives it no decoder).
  - ⚠ An IMAP offline store carries `X-Mozilla-Status` only on some messages, those under a
    `From - <date>` separator, not those under a bare one. Its read flag stays unused: the
    truth is in the folder's `.msf` index, which the import now reads (*Thunderbird's index*,
    above).
- ⚠⚠ **The bytes a message was read from are kept**, as its **source piece**, so a later fix
  to `MailMime` can read mail already imported instead of leaving it as the first reader saw it.
  - **How it is marked:** `MailAttachment.kind` = `SOURCE`, a new value of the field every piece
    already has. No field was added, so the stored row and its positional layout are unchanged
    and `SchemaShapeBaseline` has nothing to regenerate. The name is `message.eml` and the type
    `message/rfc822`, for a later *download original*; nothing offers it today.
  - ⚠⚠ **It is not an attachment.** `attachmentsOf` (proxy), the app's listing
    (`TenshuMailRepository`) and the test fixture each select `kind` `""`, not "not the body".
    So it is never listed, never counted in `attachmentCount`, never among the pieces a message
    is sent with (`completePiecesOf`), and never fetched from a share (it has none). It is not in
    the message's `sizeBytes` either: that is the size the message shows, and the source is a
    second copy of it. `GetMailAttachmentData` still serves it by its id, which is how a re-read
    gets it; nothing the app lists names that id.
  - **Its ids are derived from the file:** key `contentId|source`, blob `contentId-source`, with
    `contentId` = `importedMailContentId(messageId)`. Two devices importing one file write the
    same row and name the same bytes. Every imported message now has content, so a short plain
    message has a `contentId` too.
  - **Its size:** the reader's limit, `MailMime.MAX_BYTES` (64 MiB), is the only one. A larger
    file is refused whole before anything is read, as before, so no message is imported without
    its source and there is no third limit to reason about. The import already holds the file in
    memory; writing it costs a file of the same size on the device and on the content plane.
  - **Publishing: yes**, with the message's other pieces, at once. The source is the one copy a
    re-read can start from, so it is durable content (`retention-quota-model.md` §2), and the
    realm's content plane is where durable content lives: a copy kept only on the importing
    device would be lost with it, while the synced row went on naming bytes that are nowhere.
    `Bytes` is `OnDemand`, so the user's other devices fetch it only when something reads it;
    the cost is relay storage, about the size of the imported mail again (base64 attachments
    included), and it is not yet checked against the quota (D3, §3.8 *Owed*).
  - Importing the file again writes nothing: the message is already here, so no row, no file and
    nothing published (`MailImportTest.importingTheSameBytesAgainWritesNothingNew`).
  - Mail imported before this has no source piece, and stays as it was read. The re-read itself
    is below (*Reading imported mail again*). Owed: keeping the raw bytes of mail drained from the
    edge the same way (§3.2).
- **Gmail's drafts** (built 2026-12-13) import as the user's **unsent drafts**, in Drafts, which
  the composer opens, edits and sends like any draft. `GmailSystemLabels.DRAFTS` holds Gmail's
  name for its Drafts in the 63 languages got-your-back names it in (`Drafts`, `Entwürfe`,
  `Brouillons`), matched as the other system labels are and only where Takeout writes them.
  - The row: `MailOrigin.OWN`, `sentAt` and `receivedAt` `0`, so `MailMessage.isUnsentDraft`;
    `editedAt` the file's date, clamped as above, so Drafts lists it by when it was written.
    Always read: nothing arrived, so a draft is never counted unread, whatever Gmail's `Unread`
    says. Its parties are its To, Cc and Bcc; its `From` is the user, whom no draft names
    (`SaveMailDraft` refuses one).
  - ⚠ Its body is the **plain text, never the HTML**: the composer edits plain text only and
    refuses an HTML draft (`ComposeDone.FORMATTED`). A draft with only HTML gets the HTML's text
    reading; the markup stays in the source piece. A text longer than the row holds is a `TEXT`
    body piece, as for received mail.
  - Everything else is as for any import: the derived message id (importing the file again
    writes nothing, not even over the user's edits), the source piece, the attachments as the
    version's pieces, the star and the user's labels, `MailSecurity.IMPORTED`, Gmail's thread.
  - ⚠⚠ **Its content version has ids of its own** (`importedDraftContentId`), never a reading's:
    a build without this, or mail imported before it, reads the same file as received mail, with
    an HTML body under the same ids, and one id would name two payloads. Not being a reading's,
    a draft's version is never read again, and the exchange's sweep treats it as any message's
    version: where another device wrote a received reading of the same file, whichever version
    the row's merge keeps, the sweep collects the other's rows. The source piece is still the message's one (the same bytes either way).
  - Known limits: a draft deleted for good comes back as an editable unsent draft if a device
    imports the file again, even one the user had sent (as any import recreates over the
    tombstone). A user label in one language that is another language's name for Drafts is not
    kept as a label.
  - Gmail's Sent, Trash or Spam wins over its Drafts: a message also in Sent was sent, and a
    discarded draft goes to Trash as received mail, as before.
  - ⚠⚠ **Its content version counts as minted by the importing device** (`markMinted`), which
    wrote it, so that device keeps it on a save and sends it without a copy. Any other device
    copies it before building on it, as §3.8 requires.
  - ⚠⚠ **The imported version is never collected while the draft is open**
    (`removeOwnSupersededVersions` skips a version holding a source piece). Its ids are derived
    from the file, so two devices that each imported the file before either synced both minted
    it and may both keep it; a collection by one would take the body from under the other's
    later save. It goes, source piece included, when the draft is sent or deleted
    (`removeAttachmentRowsExcept`). Autosave still collects every version a save minted, so an
    open imported draft holds at most two: the imported one and the current one.
  - The list and search needed no change: both place a message by its folder and by `own` and
    `sentAt`, so an imported draft is a row of its own in Drafts, never counted into another
    folder's conversation (`MailThreads`), and a search finds it as a draft row (`MailSearch`).
  - Never read again from its source (*Reading imported mail again*): unsent, it is a draft the
    re-read skips; sent, its `sentAt` is the send's, no longer the file's date.
  - Pinned by `MailImportDraftTest`, and across two devices by `MailImportSyncSystemTest`.
- **Across two of the user's devices, through real sync** (`MailImportSyncSystemTest`,
  `:system-test-utils`, 2026-12-13): a message imported on one device reaches the other with its
  HTML body, its attachment and its source, all pulled from the content plane; one file imported
  on both devices before either syncs is one message with one set of pieces on both; a Gmail
  draft imported on one is edited on the other, which builds on a copy of the imported version;
  the edit reaches the first, which declares the copied attachment row's edge, and the editing
  device pulls the attachment it never held from the content plane; deleted for good there, the
  draft and every piece row go from both, and the first device's next `SyncMail` deletes its
  files (*Bytes of removed pieces*, §3.8 *Owed*, which this test found missing). ⚠ A live run with two dev Controls on the local stack was
  tried and not finished (the desktop automation could not type into either window), so the
  apps' wiring for these paths is checked by this test only, not by hand.
- Also owed:
  - The user's own Gmail labels from an export in another language: they wait for a real
    localized export, which would show its pseudo-labels.
  - An imported draft's recipients are internet addresses, which M0 cannot send to (§3.7) and
    the composer does not show: the send is refused until the user names a contact, and the
    composer's first save keeps only the contacts it names. They wait for internet sending.
  - The user's own sent mail in an export with no marks is the user's only when its address is
    on the list *before* the import (*The user's own addresses*, below).
  - One message exported twice in different bytes (a Thunderbird re-export after its status
    header changed, or an `.eml` and an mbox copy) is imported twice: the key is the bytes.
  - The import on a mobile shell.

#### Reading imported mail again (built 2026-12-13)

A fix to the reader (a charset, a header, how a body is chosen) reaches mail imported before it:
each `SyncMail` reads imported mail again from its source piece (`rereadImportedMail`), with or
without a mail server.
- ⚠⚠ **`MailMime.READER_VERSION` says which reader read a message, and moving it is the only
  trigger.** Bump it with any change to what a message reads as; a change that leaves every
  reading as it was needs none. It is in no row: the version is in the message's `contentId`,
  `importedMailContentId(messageId, readerVersion)` (version 1 keeps the id every import had).
- **What is read again:** a message whose `contentId` an older reader derives. ⚠ Not an unsent
  draft, which the user may be editing, and not content a newer reader wrote, which a device on
  an older build must leave alone. And only where the source's **whole** bytes are on this device
  (a file cut short would read as a message without its end): they are `OnDemand`, so a message
  whose source is elsewhere waits for the device that holds it.
- ⚠⚠ **Only a message dated by its file.** One with no date, or a date in the future, was dated
  by the importing device's clock, so two devices that imported it hold different `sentAt`. The
  merge orders content by `sentAt` before anything else, so an older reading from the device with
  the later clock could win back after this one removed its rows, leaving a message whose pieces
  are gone. Such a message keeps the reading it has.
- **A reading that comes out the same writes nothing**: the row's content fields and every piece's
  name, type and bytes are compared first, so a fix that touches a few messages re-publishes those
  few. A piece whose bytes are not here counts as different, and is written again.
- **A different reading is a new content version** under that reader's derived ids, built by the
  same code the import uses (`ImportedReading`), so the two never read a message differently:
  - the pieces, then the row's content fields: parties, subject, preview, body and its format,
    the counts and sizes, the internet ids and the list-unsubscribe and receipt addresses;
  - ⚠⚠ never the folder, labels, read state, snooze or category (the user's), and never the
    thread, origin or dates. A date read again would move the message, and `sentAt` orders the
    merge above everything else;
  - then the **older** readings' rows go, each with a tombstone, and the bytes no remaining row
    names, ⚠⚠ but only once every row of the new reading has declared its edge on the content
    plane and its bytes are up (`retireOlderReadings`). Before, the older rows' tombstones would
    free the older bytes while the newer ones were on this device alone. Not published yet, the
    older rows stay and a later run tries again. The source stays: every reading names the one
    source blob, `importedMailSourceBlobId`.
- ⚠⚠ **Only the device that read a message again removes its older reading; no sweep does.** Rows
  sync on their own, so a device can hold a newer reader's pieces while the message's row still
  names an older reading: swept there, they would go on every device and the newer row would land
  naming nothing. And a device that does not hold the newer bytes could free the older ones first.
  So the exchange's sweep (`removeSupersededAttachmentRows`) leaves two readings of one message
  alone (`isAnotherReading`), and the re-read keeps a newer reader's rows.
- ⚠⚠ **Devices converge on the newest reader.** Two devices with one reader write the same rows
  and bytes. A reading's `editedAt` is its `sentAt` plus the reader's version, so of two readings
  the newer reader's content wins the merge (`MailMessageMerger` orders content by `sentAt`, then
  `editedAt`), whichever device wrote last. A fresh import is stamped the same way.
- **A message that fails to be read again is skipped**, so the mail exchange after it still runs.
  A pass with a failure (an older reading not yet retired among them) runs again, up to three
  times, then is left as done.
- **Its cost is bounded per run:** about 32 MiB of source read per `SyncMail`
  (`REREAD_BUDGET_BYTES`), from where the last run stopped, kept in a local file
  (`/.mail/reread`) until a pass at this version is done.
- Pinned by `MailRereadTest`, with a version-1 reading written with an older reader's mistakes.
- Known limits:
  - A message whose source reaches this device only after its pass at a version is done waits
    for the next version, or for the device that imported it.
  - Undated and future-dated imported mail is never read again (above).
  - ⚠⚠ Every build must carry the sweep rule before `READER_VERSION` is first bumped: an older
    build's exchange sweep would remove a newer reading's rows on their way (the trap is on the
    constant).
  - A re-read writes the message's row in the background, so a delete for good on another device
    at the same moment can lose to it and the message returns. Its rows, newer than the
    tombstone, are then kept by the orphan sweep too.
  - A device importing a file while another, on an older build, imports the same file leaves the
    older reading's rows until a mail exchange's sweep removes them (`removeSupersededAttachmentRows`).

#### The user's own addresses (built 2026-12-11)

Without knowing which internet addresses are the user's, Mail got two things wrong:
- An export with no exporter's marks (a provider's `.eml` export, a Thunderbird folder) imports
  the user's own sent mail as received mail in Archive.
- A conversation row lists the user among the people in it ("To: Me, Ana"). Part of that is
  narrower and needs no list: a row counts the sender of the user's own messages as a
  participant (`MailThreads.row`), and the sender of the user's own message is the user. Fixed
  there: an own message adds its recipients to a row, never its sender.

**The list: a `REALM` preference, `mail.addresses.own`,** a sorted list of lower-cased addresses,
beside `ImagesAlwaysFrom` (`MailPreferences`), so it follows the user to every device.
- Not a row type yet. §3.6 *Toward parity* item 9 keeps identities and aliases for their own
  rows, and those will carry what a sending identity needs: a display name, a signature, a key,
  a mailbox. These addresses are none of that. They are only recognised, never sent from.
  When identities exist, their addresses join the recognised set, and this list stays for the
  addresses the user only ever used elsewhere.
- ⚠ The whole list is one row: two devices changing it at once keep the later write, as with
  `ImagesAlwaysFrom`.
- ⚠ The import's filing depends on the list a device holds, so two devices importing one file
  before the list has reached both can write the message differently, one as the user's and one
  as received; the merger keeps one. Importing on one device avoids it.

**What it changes, and only this:**
- **The import.** `ImportMailMessage` takes them as an optional parameter (`ownAddresses`,
  `MailOwnAddresses.encode`: space-separated, lower-cased, at most 100). A message whose `From`
  is one of them (the first `From` address, the one shown as the sender) is `MailOrigin.OWN`, in Sent, or in Archive when one of its recipients is also
  the user's (mail to oneself). ⚠ Only when the exporter said nothing: Gmail's labels decide for
  a Takeout message, so a message Gmail filed as Spam or Trash stays there whatever its `From`
  says (`ImportMailMessageImplementation.Filing`).
- **The listing, the search results and the conversation header.** A party whose address is on
  the list is left out of a row's names, a search result's names and the names under an open
  conversation's subject, so the user is never one of "the people". All three go through
  `MailThreads.withoutUser` (the header builds its people with `MailThreads.people`, the list's
  rule). A conversation the user is alone in (a note to self) is left with no names and reads
  "You". ⚠ Each message's own From and To lines inside an open conversation are not filtered:
  they say who the message was from and to, the user included.

⚠⚠ **`From` is the sender's word, so the list changes filing and wording, never trust.** Spam
that forges the user's own address as its sender is common (the "your account was hacked"
extortion mail). Such a message, imported from an export with no marks, would read as the user's
and sit in Sent. That is accepted, because nothing else follows from it:
- the row stays `MailSecurity.IMPORTED`, with internet parties;
- an own message already sent is never offered to send again, and is never a draft (its sent
  time is at least 1);
- the list is never a reason to load images, trust a sender, or skip a check.
A check that ever wants to know "did the user really send this" must not read this list.

**Filling it.** By hand (*Your addresses…* under *Import mail…*), and suggested by the import:
- Before importing, Mail reads the first 1,000 messages of the file (`MailImporter.likelyOwnAddress`,
  headers only, `MailMime.deliveredTo`) and counts the addresses in `Delivered-To` and
  `X-Original-To`. An address named by more than half of the messages that name one is the
  mailbox the export came from. If it is not on the list yet, Mail asks "Is this your address?"
  before it imports; *Yes* adds it, *No* imports without it, and closing the question imports
  nothing. ⚠ It asks, never adds on its own: those headers are written by servers along the
  way, and a file is not proof. ⚠ So a source must be readable twice (`MailImportSource`).
- ⚠ The import is keyed by the bytes, so adding an address *after* importing changes nothing
  already imported: importing the file again writes nothing. Refiling those messages would
  change their origin, which is content, and the merger takes content whole by its stamps; so
  it is not offered. The question comes before the import for that reason.

**Not in this:** sending from these addresses, which needs M1's mailbox and its identities; and
recognising the user in mail from contacts, which already knows by fingerprint.

Decided 2026-12-11: a preference now and identity rows later, and the import suggests from
`Delivered-To` and asks.

#### Search (built 2026-12-07)

A field above the conversation list searches the whole mailbox as the user types. Results replace
the folder's rows until the field is cleared or a folder is chosen.

**What matches**, as Proton does: the name and address of the sender and of every To and Cc
recipient, the subject, and the plain-text body (`MailSearch`, pinned by `MailSearchTest`). ⚠ Not
a Bcc recipient: the listing's summary carries To and Cc only, so a message the user Bcc'd someone
on is not found by that name.

- The query is split on whitespace into at most eight terms, and a message matches when **every**
  term occurs in it. Each term may be in a different field: `ana invoice` finds Ana's invoice.
- A term is a substring, compared after folding: case and the diacritics of Latin-script
  languages are ignored both ways, so `zoe` finds `Zoë`, `strasse` finds `Straße`, and decomposed
  text (`e` + U+0301) folds like precomposed. ⚠ The fold is a table, not Unicode normalisation:
  `commonMain` has no `Normalizer`. A precomposed character outside the table is compared as
  written, while a combining mark is always dropped, so `ạ` typed precomposed does not find it
  written decomposed.
- A term never matches across the end of one field and the start of the next.
- A name is the contact's name for a contact (the one the user gave, else the one it claimed),
  else what the message said. ⚠ A contact with neither is shown as *Contact* and a short key, and
  that label is not searched; nor is the key fingerprint.
- The preview is searched as well as the body, so a row that carries no body still matches on its
  first 200 characters.

**What a result is.** A conversation row exactly as a folder lists it (§3.9, *What a folder
shows*), labelled with that folder, and opened as that folder opens it:

- a matching draft in Drafts is a result of its own and opens in the composer, as in Drafts;
- every other thread with a match is **one** result, in the folder of its **newest match
  outside Trash** (in Trash only when every match is there). A match in Sent opens in the
  thread's Inbox, Archive or other folder row when it has one, because that row counts the
  user's own messages and shows the whole conversation; the Sent row shows only what was sent.
  Either way the row counts the match, so it is on screen when the result is opened.
- ⚠ An older match in another folder (Trash, say) is in the conversation but not necessarily on
  screen: the result is opened as its folder shows it.
- Results are newest first, by the row's newest message, as a folder listing sorts.

**How it runs** (`MailSearchViewModel`, pinned by `MailSearchViewModelTest` and two cases of
`MailScreenTest`): the field is debounced by 250 ms, so a burst of keystrokes is one answer.
While the field is not empty the view model holds **one** subscription to
`MailRepository.searchable()`, which projects the summary fields plus `body` and nothing else
large: refining a query reads no body again, and a message that arrives, moves or is deleted
changes the results. With the field empty nothing is read. The matching runs off the UI thread.

- A changed query keeps the last results on screen, under a progress bar, until its own answer
  arrives; the state says which query they answer (`answeredQuery`), so they are never presented
  as the new query's answer.
- Clearing the field, or choosing a folder, empties the results at once; an answer that arrives
  for a field already cleared is dropped. A cleared field retyped to the same query inside the
  debounce window is a new search (the generation of `drive-content-search.md` §11.3).
- A failed read emits nothing: a first query shows *Searching…*, a later one keeps the earlier
  results under the progress bar, and the reachability banner says why.

⚠⚠ **Device-local, and end-to-end safe.** The rows are the user's own, read from their own
Control; the matching runs in the Mail process. No query and no result leaves the device, and no
server is involved. Nothing is stored either: there is no index to keep in step or to withdraw.

**Why an in-memory filter, not an index.** Drive's text search is an FTS5 index
(`drive-content-search.md` §4, §10.3). It was not reused, for three reasons:

- It is a store of its own: a database file under the inference store's custody, kept in step by
  a pass, cleared on a realm reset, gated on consent. Mail would need its own copy of all of that
  for text the device already holds in plaintext rows it can read.
- Its key is a file's content id and a path; a mail message has neither, so `TextIndex` would need
  a second key space.
- Its tokenizer is `trigram`, under which diacritics are significant and a term shorter than
  three characters is a full scan anyway (§10.3). Proton's search, which this matches, ignores
  diacritics.

The filter is linear in the mailbox, per answer: every row's fields are folded and tested, and
every row's body crosses from Control to Mail. **Where it stops being acceptable:** measured on
the desktop JVM in a 4-core cloud container (`MailSearch.results`, synthetic messages with a
2 KiB body, best of three after warm-up), one answer takes about 25 ms for 1,000 messages, 210 ms
for 10,000 and 1.05 s for 50,000: about 21 µs a message, almost all of it folding the body. It
runs off the UI thread, but once per settled query and once per change to the mailbox while a
query stands. The read of every body from Control into Mail, once per search, was not measured. ⚠⚠ So the bound to plan for is **about 10,000 messages, or about 20 MB of
plain-text body**, whichever comes first. Past it, the fix is an index of its own in the Mail
process, keyed by message id, built from the same `searchable()` read and with the same
`MailSearch.fold`, so the matching rules above stay the contract. That and the thread index are
one piece of work: both replace "read the whole relation".

**Bodies off the row.** Search depends on `body` only as the plain-text body field on the head
row, and treats `""` as no body. When HTML and long bodies move to the content plane (§3.6,
*Toward parity*, item 1), the head keeps `preview` and a short plain-text body, which is what
search reads. ⚠ Text that lives only off the row (the rest of a long body, an HTML-only part) is
not searched. Searching it means reading `OnDemand` content, which a device may not hold: that is
the index's job, above, not this filter's.

No stored-row or wire shape changed: search reads fields the row already has.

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
  - So do a star on one and a move on the other, a mark-read on one and a user label applied on
    the other, and one label removed on one while another is applied on the other. These pass
    through two row types, the message and its membership rows (*Labels, starred and user
    folders*), and each device's message row and every membership row are asserted equal.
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

#### The bodies, labels and search run (2026-12-08)

The first run's setup, Alice and Bob on one Mac, after long bodies, labels and search landed.

What held, with nothing changed:

- An 8.5 KB plain-text body with one attachment: Bob's conversation showed every line, the last
  one included, and the saved attachment was byte-identical.
- A label, a user folder, a star and "Label as…" from the open conversation; Starred and the
  label view listed it with its chips. "Move to…" from the Inbox offered Archive, Trash and the
  user folder (no Sent, for received mail), and the conversation kept its star and label there.
- Search found the subject and a word near the start of the body. A word only in the body's
  tail found nothing, as *Bodies off the row* above says it must.

What it showed that no test had:

- ⚠⚠ **A conversation opened from Starred or a label view closed at once.** The repository lists
  the label entries as empty until Control answers (`quiet()` in `TenshuMailRepository.placing`), so the
  conversation's first answer counted no message in the view, and `ConversationViewModel` took
  that for *gone* and closed. An empty answer is *gone* now only after the conversation has
  shown a message, and it reads as loading until then;
  `a_conversation_opened_from_starred_outlives_a_first_answer_without_labels` feeds it such a
  first answer. The in-process test world never showed it: there the two answers arrive together.

#### Owed

- The sync-activity capsule the other apps show. The suite sync banner and the storage banner are in.
- Snooze, and the reading of `category`: the row carries them, nothing shows them.
- A search index, before a mailbox passes the bound in *Search*, above; a search of text that lives
  only off the row; and Bcc recipients in what a search matches.
- Filters, and with them the first caller of the automatic label seam; drag and drop into a folder
  or onto a label; per-folder notification, which the `notify` switch stores and nothing reads.
- An Android and an iOS shell, and with them an icon and a store listing.
- A thread index, before a mailbox is large.
- Opening an attachment in place; today it is saved to a file the user chooses.
- Remote images load per message when asked, or always for a contact the user chose
  (§3.9 *Showing an HTML body*). Owed: a mobile shell's own `MailImages`; a fetch
  through a proxy, so the sender does not learn the reader's IP (§4). A message's own `cid:`
  images are drawn without asking.
- Styles and colours in an HTML body are dropped, and tables are read cell by cell. A `mailto:`
  link is plain text; owed: open the composer from it.
- ⚠⚠ **An HTML draft is not opened in the composer** (`ComposeDone.FORMATTED`): the composer edits
  plain text, so its first autosave would write the text reading over the markup. Nothing in the
  app writes an HTML draft yet; `saveMailDraft(htmlBody = …)` is the service's. Owed: an HTML
  editor, or a choice to continue the draft as plain text.
- ⚠⚠ **A draft whose whole body is not on this device yet is not opened** (`ComposeDone.BODY_NOT_HERE`;
  the row's start of it would be saved back as the whole body). That is every long plain-text
  draft (an HTML one is refused first, `FORMATTED`) still open in a composer on another device,
  or closed there while that device could not reach the relay; it is published when that
  composer closes (`PublishMailDraft`, from the mailbox so that closing never waits on the
  upload), or else at that device's next `SyncMail`. The mailbox's problem line says so
  (`MailboxViewModel.composerClosed`).
- ⚠ **A whole body is read again on a timer, not when it arrives.** Publishing a body changes no
  row on the reading device, so the thread does not emit when it lands. An open conversation that
  could not read a whole body shows the row's start, marked as a start (`wholeBody = false`) once a
  read has come back without it, and reads again after 5 s, doubling to once a minute, while it is
  open and still shows that message: one Control call, and usually one content-plane request to
  the relay, per waiting body.
  Owed: a signal from the content plane when a piece arrives, which would replace the timer.
- More of the panes under test: `MailScreenTest` renders the mailbox, opening a conversation, leaving a
  composer, and the themed surface, and `LabelDialogsTest` the "Label as…" dialog. `MailDialogsTest`
  renders the attachment rows (name, size, Save writing the bytes through `MailFiles.save`, and the
  three ways a save fails), the delete-for-good confirmation, "Move to…" (the folders offered to
  received and to own mail, moving, Cancel), "Label as…" from the pane with *Also archive*, and the
  label editor (new label, new folder inside another, rename and notify, move up and down, and the
  delete confirmation for a label and a folder). Still unrendered: the composer's attachment rows
  and its pick-a-file path.
- A live run after any change to the exchange: both above were done once, by hand.
- Signing a paired device in to the account from Mail; today the notice points at Control.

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
| **M0** | `:mail-server` (built, §3.5); the message model (built, §3.6); send and collect (built, §3.7); wiring into Control (built, §3.6); the Mail app on desktop (built, §3.9) | two paired users exchange mail with attachments; no edge exists. ✅ Met on the local stack, 2026-11-25 (§3.9) |
| **M1** | `:mail-edge` inbound: MX, rspamd, seal-on-arrival, durable handoff; address registry | mail from Gmail and Outlook.com arrives on our domain; crash test shows no `250`-then-loss |
| **M2** | Outbound via smarthost, paid entitlement, rate limits, separate stream, DMARC enforcing | inbox placement at Gmail, Outlook.com and Yahoo measured and acceptable; threat-model A47 landed |
| **M3** | All platforms; device-local search (desktop built, §3.9 *Search*); remote-content blocking (desktop built, §3.9 *Showing an HTML body*); spam feedback from client | parity with M0–M2 everywhere |
| **M2b** | OpenPGP **receive**: per-address OpenPGP key, WKD publication, PGP/MIME + inline decryption and signature checks on the device (§12.2) | mail from Proton to a Tenshu address arrives encrypted without the sender doing anything; edge logs show ciphertext only |
| **M4** | OpenPGP **send** (§12.3); custom domains; IMAP/SMTP bridge in Control | each is separable; order by demand. OpenPGP send exits on the §12.5 matrix passing in both directions |
| **M5** | Own sending IPs (if volume justifies) | warm-up done, feedback programs enrolled |

⚠⚠ **No release work until parity (decided 2026-12-07).** Mail stays internal: no Android or iOS
shell, store listing, icon or entry in `scripts/lib/app-catalogue.sh` until it reaches roughly the
feature set a Proton user expects, and until it has been tested internally for longer. The
service itself is already in released builds (§3.6); this holds back the app and anything that
lets a released build write a mail row.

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
  winmail.dat). Parse defensively (`MailMime`, §3.2 *Reading internet mail*) and keep the original
  bytes so a parser fix can re-parse.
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
