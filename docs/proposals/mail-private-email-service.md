# Private mail — a Proton-style mail service on Tenshu

**Status:** v0.78 (2026-12-27; v0.78 builds step 2: Control finds an address's servers by its domain's MX records, its own autoconfig file and its `SRV` records (`DiscoverMailServers`, mail API 8), so a company domain on Google Workspace signs in at Google and one on Microsoft 365 is refused as Outlook is; and records that every step must work on iOS with Mail installed alone (§3.11 *Adding the accounts people have, free first*, *As built, step 2*, *On iOS*); v0.77 builds step 1 of that plan: the add-account dialog opens on a provider list, each provider that needs a step first shows a guide with a button to its own page, and a refused sign-in is worded for the provider (§3.11 *Adding the accounts people have, free first*, *As built*); v0.76 plans adding the accounts people already have at no cost first: a provider list as Gmail's app has, a guide per app-password provider, finding a domain's server by its MX records, Microsoft's free OAuth, and Gmail's paid assessment only when measured drop-off pays for it (§3.11 *Adding the accounts people have, free first*); v0.75 gives the iOS app Apple Mail's navigation: a Mailboxes list with Starred second and *New* rows, the Inbox pushed over it at launch, the search field in the mailbox (in the bottom toolbar on iOS 26) with recent searches and filter chips, and Settings in place of the tab bar (§3.9 *The iOS app*); v0.74 makes the search bar the list's top bar, with a full-screen search view on a phone, recent searches kept on the device and filter chips, and rebuilds the menu as a Material navigation drawer, with a rail on a tablet (§3.9 *On a phone and a tablet*, *Search*); v0.73 sends from an account through its own SMTP server, with the copy in its Sent read as the same row (§3.11 *Sending from an account*); v0.72 makes Mail's own read, star, move and delete on an account's mail on its server, the second half of two-way (§3.11 *Mail's changes on the server*); v0.71 brings deletions and moves on the server into Mail, the first half of two-way (§3.11 *Changes on the server*); v0.70 adds the desktop screen to add and remove those accounts (§3.11 *Accounts and the one-way mirror*); v0.69 adds accounts at other providers and mirrors their mail into the realm, one way, on desktop: the login stays on the device that added it (§3.11 *Accounts and the one-way mirror*); v0.68 builds the first piece of MA, the IMAP client: log in over TLS or `STARTTLS`, list the mailboxes, open one read-only and fetch its messages, our own code over a platform socket, tested against a real IMAP server (§3.11 *The IMAP client*); v0.67 hardens M1b-2 before launch: a DMARC pass holds only for the sender shown, the edge's memory budget counts what is held, and one unusable key no longer holds up a message for others (§3.10 *M1b-2 as built*, threat model T-ML-17); v0.66 builds M1b-2, `:mail-edge`: the proxy filter behind Postfix that checks each recipient against the registry, asks rspamd, refuses a message with more than one `From`, seals the message to every recipient's inbox key and commits all of them in one transaction with the registry re-checked, answering `250` only after it, every other failure a `4xx`; pinned over Postfix and rspamd in containers, with a crash test (§3.10 *M1b-2 as built*); v0.65 builds M1b-1's deployment of the mail server, proved on one machine's Docker, with no box yet: a Dockerfile, `deploy/ovh-mail` with Caddy logging no path, a data volume, nightly registry-only backups with a restore test, and per-client budgets on the anonymous read and ack (§3.10 *M1b-1 as built*); v0.64 adds a development-only iOS app over the shared view models, which checks for mail in the background when the system allows (§3.9 *The iOS app*, D15); v0.63 builds M1b-3, the registry bound to accounts: one canonical form shared by the server, the device and the edge, the local-part rules, reserved names, one address per account, and tombstones on release and on account closure, so an address is never reissued; the app's dialog offers `@tenshu.me` only and words each refusal (§3.10 *M1b-3 as built*); v0.62 rotates the inbox key: a new key and inbox, every receiving address registered again under it, the old inboxes still drained and never retired (§3.10 *Rotating the inbox key*); v0.61 runs the M1b-0 spike: Postfix's before-queue proxy wrote no message bytes to disk in a delivered, a refused, a timed-out, an idle, an oversize or a cut-off session, by fatrace, strace and a grep of every mount, with a computed verdict (§3.10 *M1b-0 as built*); v0.60 writes the M1b plan (§3.10 *M1b: the plan*): two boxes at OVH, a Postfix before-queue proxy into `:mail-edge`, addresses never reissued, DNS on Cloudflare, and the edge's logging policy, approved; v0.59 adds an internal Android shell, `:mail-android`, over the same shared UI, which lays itself out for a phone and a tablet (§3.9 *On a phone and a tablet*); v0.58 records the M1b decisions: user addresses on `tenshu.me` (D18), the edge on a machine of its own with a fixed IP (D19), and the address model's three steps (D20); v0.57 closes four M1a gaps in the desktop app: held mail is said after a check, the sender check is shown on internet mail, an address can be released, and Report spam / Not spam (D5 decided: nothing leaves the device); v0.56 lets the desktop app register an address to receive internet mail at, tried on the local stack (§3.10 *The inbox*); v0.55 acks internet mail only once its pieces are on the content plane, and backs off fetching held mail (§3.10 *Draining*); v0.54 polls the inbox on a jittered timer and when Mail opens, which completes M1a (§3.10 *When devices check*); v0.53 drains the internet inbox into the realm (§3.10 *Draining*); v0.52 adds the Spam folder (§3.10 *Spam and sender trust*, D14); v0.51 builds the inbox format and the test edge of M1a (§3.10 *What the edge stores*, *Build order*); v0.50 builds the mail server's inbox queue and chunk store of M1a (§3.10 *What the edge stores*); v0.49 builds the inbox key and the address registry of M1a (§3.10 *The inbox*); v0.48 lets a Gmail account be added as an IMAP account with an app password (§3.11, D17); v0.47 decides that a removed account's mail stays and that Gmail gets no OAuth for now (§3.11, D16, D17); v0.46 proposes adding the user's accounts at other providers, Gmail, Microsoft, Exchange and Proton through its Bridge (§3.11); v0.45 designs receiving internet mail on the device side, M1, and decides the phone apps' layout (§3.10, §9); v0.44 leaves out the copies an IMAP offline store keeps of mail gone from the server (§3.9 *Importing mail*); v0.43 reads Thunderbird's real indexes, whose lines break between an id and its value, tried on a real profile (§3.9 *Importing mail*); v0.42 imports Thunderbird's mail read, unread, flagged or deleted as its folder index shows it (§3.9 *Importing mail*); v0.41 deletes the files of pieces another device removed (§3.8 *Owed*); v0.40 splits Thunderbird's mbox files at its own separators, which no blank line comes before (§3.9 *Importing mail*); v0.39 imports Gmail's drafts as the user's unsent drafts, which open, edit and send like any draft (§3.9 *Importing mail*); v0.38 reads imported mail again from its source piece when the reader improves (§3.9 *Reading imported mail again*); v0.37 removes the pieces of a message deleted for good that reach a device after the delete, so the relay frees their bytes (§3.8 *Owed*); v0.36 collects a long draft's superseded content versions while it is open, so autosave keeps one, not one per save (§3.8 *Owed*); v0.35 reads the last of WHATWG's single-byte charsets, IBM866, macintosh and x-mac-cyrillic (§3.2 *Reading internet mail*); v0.34 leaves the user's own addresses out of the search results and the open conversation's header, as the list does (§3.9 *The user's own addresses*); v0.33 imports the labels the user made in Gmail, from an English export (§3.9 *Importing mail*); v0.32 adds *Mark all as read* for a folder or label (§3.9 *What a folder shows*); v0.31 keeps Gmail's unread state on import (§3.9 *Importing mail*); v0.30 keeps the threads Gmail put Takeout's mail in (§3.9 *Importing mail*); v0.29 reads the East Asian charsets, Shift_JIS, EUC-JP, ISO-2022-JP, GBK and gb18030, Big5 and EUC-KR (§3.2 *Reading internet mail*); v0.28 reads the legacy single-byte charsets, Central European, Cyrillic, Greek, Turkish, Baltic, Hebrew, Arabic, Thai and Vietnamese (§3.2 *Reading internet mail*); v0.27 keeps the bytes of every imported message as its source piece, so a reader fix can read it again (§3.9 *Importing mail*); v0.26 recognises the user's own addresses (§3.9 *The user's own addresses*); v0.25 dates imported received mail by its own date, not the import's (§3.9 *Importing mail*); v0.24 files imported mail by Gmail's labels in any language and Thunderbird's flags (§3.9 *Importing mail*); v0.23 draws a message's own `cid:` images in its body (§3.9 *Showing an HTML body*); v0.22 drops invisible preheader padding from an HTML body's readings (§3.9 *Showing an HTML body*); v0.21 imports `.eml` and mbox files (§3.9 *Importing mail*); v0.20 adds the MIME reader for internet mail (§3.2 *Reading internet mail*); v0.19 publishes a draft's body when its composer closes (§3.8); v0.18 connects an image fetch only to an address its check passed (§3.9 *Showing an HTML body*); v0.17 can always load a contact's images (§3.9 *Showing an HTML body*); v0.16 loads a message's remote images when the user asks; v0.15 renders an HTML body from a sanitised document that loads nothing; v0.14 builds labels, Starred and user folders, in place at version 1 (§3.6 *Labels, starred and user folders*, §3.9); v0.13 moves long and HTML bodies and attachment bytes onto the realm's content plane, so every device of the user gets them, and reshapes `MailMessage` and `MailAttachment` **in place at version 1** by the maintainer's decision (§3.6 *Toward parity* item 1, §3.8); v0.12 corrects this line and the M0 row, records that the version-1 shape is in released builds (§3.6), and holds Mail out of any release until it reaches parity (§9); v0.11 adds a desktop Mail app, §3.9; v0.10 wires the service into Control, §3.6; v0.9 adds attachments, §3.8; v0.8 the click-throughs and the parity shape, §3.6). **M0's exit criterion is met on the local stack**: two paired users exchanged mail with an attachment in the desktop Mail app, and one of them on a second device (§3.9). Built and tested: the mail server (`:mail-server`,
§3.5), the message model and local operations (`:mail-service`, §3.6), and sending and collecting
between two contacts, end to end through the real server (§3.7), and attachments and long or
HTML bodies (§3.8): over the relay's share plane between users, and on the realm's content plane
between one user's devices. The service is **wired into the Control proxy** on Android, desktop, iOS and the web runtime (§3.6), and the Mail app runs on desktop and, internally, on Android and, as a development build only, on iOS (§3.9).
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
- **Deployment:** a Dockerfile, `deploy/ovh-mail` (Caddy, a data volume, registry backups and a
  restore test) and rate limits on the anonymous read and ack are built (§3.10 *M1b-1 as built*);
  no box exists yet. **Not built:** CORS for web clients.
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
  §3.9 *Importing mail*: Trash goes to Trash, Spam to Spam (D14), and Inbox stays in Archive.)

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
- A UI beyond §3.9's: the desktop, Android and development-only iOS apps are the only callers of the operations.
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

### 3.9 The Mail app (desktop 2026-11-25, Android 2026-12-14; iOS, development only, 2026-12-14)

Mail is its own app, `app.tenshu.mail`, like Calendar and Contacts: four modules and an entry
in Control's catalogue.

| Module | What it is |
|---|---|
| `:mail-shared-logic` | Compose-free. `MailRepository` over the mail service, the thread-grouping rule (`MailThreads`), the search rule (`MailSearch`), and four view models. |
| `:mail-shared-ui` | Compose. Folders, the conversations of one folder, the search field and its results, the open conversation, and the composer. |
| `:mail-desktop` | The window and the Koin graph. |
| `:mail-android` | The activity and the Koin graph over Binder; internal (below). |

⚠⚠ **In no release.** `mail-ios` is a development build (*The iOS app*, below). Mail is not in
`scripts/lib/app-catalogue.sh`'s released list (`APPS`) or `store/android-release.json`, so no
release, archive or store script builds it, and the desktop and iOS apps have no icon
(`scripts/check-icons.py` says so). The Android app has a placeholder launcher glyph drawn in
its module, not one from the icon set. This is deliberate: the hazard in §3.6 (*a device on a
release without the mail service drops mail rows for good*) means no released build may write a
mail row until every released client carries the schema, and this app writes them.

⚠⚠ **The Android app has no Play key** (2026-12-14). Control admits only first-party packages
(threat model T-C-20), and every other app is admitted by its pinned Play key. Mail's package is
in `FirstPartySigning.UNLISTED_PACKAGES` instead: admitted by the side-channel key or by being
signed like Control, never by a Play key. So a debug Mail reaches a debug Control built on the same
machine, and a Play Control refuses a debug Mail (logcat: `ProxyService: Refused Binder caller`).
When Mail gets a Play listing it moves to the Play table with its key.

#### On a phone and a tablet (built 2026-12-14)

`:mail-shared-ui` has an Android target, and `MailScreen` lays itself out by the window's width
class (`mailLayoutFor`, pinned by `MailPhoneLayoutTest`, which renders each width in a real
window):

| Width | Layout |
|---|---|
| Expanded and up (≥ 840 dp): the desktop window, a tablet in landscape | The three panes: the menu, the list under a docked search bar, the open conversation. |
| Medium (600–839 dp): a tablet in portrait, a narrow window | A navigation rail (the drawer's button, *New message*, then Inbox, Starred, Drafts, Sent), the list (320 dp) under a docked search bar, and the open conversation; the whole menu in a drawer behind the rail's button. |
| Compact (< 600 dp): a phone | One screen at a time: the list under the search bar, which is the screen's top bar and holds the drawer's button, with a floating *New message* button; or the conversation or composer full screen under a back arrow. |

- ⚠ **A desktop window narrower than 840 dp now gets the tablet layout.** At that width the fixed
  sidebar and list (600 dp) left the conversation narrower than the list.
- **Back closes what is on top**: the drawer, then the open conversation or composer. Leaving a
  composer by back saves what was written first, as every other way out of it does (`go`); system
  back is `MailBackHandler`, a no-op on desktop.
- In a narrow pane the conversation's actions get a row of their own under the subject that
  scrolls sideways, and the composer's buttons wrap.
- **The menu** (`MailNavigation`, Material's navigation drawer, as Gmail and Proton draw theirs):
  the app's name in a drawer; Inbox, **Starred**, then the other system folders; the user's
  folders ending in *Create folder*; the labels ending in *Create label*; then what sets the
  mailbox up: other accounts, the user's addresses, receiving internet mail, and importing. Only
  the view being shown is highlighted, and its unread count stands at the end of its row. In a
  drawer it has no *New message* button: the floating button (the rail's, on a tablet) is that.
- ⚠ **Nothing in the menu acts on the list.** Checking for mail is pulling the list down (and an
  icon in the list's header where there is no touch). What a check found is a snackbar; what an
  import has to say, and a problem, is a dismissable line over the list, not at the foot of the
  menu.
- The list's header names the view and holds *Mark all as read*.
- **Files** go through the Storage Access Framework (`AndroidMailFiles`), with no storage
  permission. An imported file comes through a URI with no folder beside it, so Thunderbird's
  `.msf` index is not read and an IMAP offline copy is not told apart: such an import keeps every
  message, read state as the file says.
- ⚠⚠ **Remote images do not load on Android** (`AndroidMailImages.loadsRemote` is `false`): the
  app strips `INTERNET` like every Tenshu Android app, so all egress is Control's, and a direct
  fetch would give the sender the phone's IP address anyway. The message says its images are not
  loaded on this device and offers neither *Load images* nor *Always load*. `cid:` images are
  decoded (`BitmapFactory`, within the desktop's pixel and edge bounds). Owed: the fetch through
  Control and a proxy (*Owed*, below).
- Links open through Compose's `UriHandler`, which on Android starts the browser; the
  confirmation before a link opens is the same as on desktop.
- Not yet, from the layout decided in §9: swipe to archive or delete, and the sender's avatar on a
  row.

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

- The menu lists the system folders with **Starred** second, the user folders (nested, each with
  an edit button) and the labels, each section ending in a row that creates one. The editor renames, recolours,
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
- Deleting the label or folder being viewed on this device returns to the Inbox; one deleted on
  another device leaves the view (a label) or shows Archive (a folder).

#### Reads and writes

- The messages relation is read whole and narrowed in memory. A listing never projects `body`;
  the open conversation projects it for every message and keeps one thread. ⚠ Correct at the size
  a mailbox is today. A thread index is what replaces it: designed in
  `mail-mailbox-thread-index.md`, and its first phase (MR-1, 2026-12-16) built: Control keeps the
  index, and the row rules live once, in `MailThreadRules` (`:mail-service`). The app does not read
  the index until MR-2.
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
  - Gmail's Trash (`X-Gmail-Labels`) goes to **Trash**, and its Spam to **Spam** (D14, §3.10); a
    message in both goes to Trash.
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
    - ⚠ Never unread in Trash or Spam: Gmail's Spam is mostly unread, and a count of it helps no one.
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
      Mork writer and message database code.
    - **Tried on a real Thunderbird profile** (2026-12-13, its IMAP offline stores and local
      folders, read in place, results only).
      - ⚠⚠ It found the reader refusing every real index: Thunderbird breaks a long line between an
        entry's id and its value (its lines end with CRLF, which was already read), which the
        hand-written fixtures never did. Fixed (`aValueOnTheLineAfterItsIdIsRead`); since then every index reads.
      - Local folders: all but a few messages matched a row, and the unread count each folder's
        messages came to equals Thunderbird's own count for that folder wherever it keeps one.
      - IMAP offline stores: every message the index lists by its offset matched. The rest were
        copies the index no longer lists, nearly all by `Message-ID` at all, a few with their
        row naming a later copy or none: Thunderbird keeps a copy in the store, deleted or moved
        on the server, until it compacts the folder. Those the index lists nowhere are now left out
        (above): tried again on the same profile with every guard, the stores left out nearly all
        of what they held beyond the index's own messages, the guards kept a small share of it,
        the local folders left out nothing, and the unread counts were unchanged.
      - ⚠ In a few IMAP folders the messages came to more unread mail than the folder's own
        stored total, which said none. The count followed the rows' flags exactly: it is the
        stored total that disagrees with the rows, and the import follows the rows.
      - Thunderbird's largest index there read in well under a second.
    - ⚠⚠ **An IMAP account's offline store keeps copies of mail gone from the server**: deleted
      or moved there, a copy stays in the file until Thunderbird compacts the folder. In a file
      under the profile's `ImapMail` (`MailImportSource.isServerCopy`), a message the index
      surely no longer describes (`ThunderbirdIndex.isGone`) is **left out**, and counted apart in
      the sidebar (`MailImportSummary.notOnServer`). Decided by the maintainer, 2026-12-13.
      - ⚠⚠ **Every doubt keeps the message**, so mail still on the server is never taken for
        gone. Kept: a message past the furthest place any row names (stored after Thunderbird
        last saved its index: a crash, a copy taken while it ran, an index cut short); one at a
        place a row names; one with no `Message-ID`; one whose id any row names, with or without
        flags. Ids are compared without brackets, a comment after them, white space or case:
        Thunderbird stores the field almost as written, the reader takes its first id. An index
        that lists nothing (as while Thunderbird rebuilds one) leaves nothing out.
      - ⚠ A local folder leaves nothing out: there the file is the folder, and a message missing
        from its index is more likely an index behind the file than mail gone.
      - What remains: a folder named `ImapMail` that is not Thunderbird's (a backup holding an
        older index beside a newer file) is taken for one. A copy whose id the index lists at
        another place (an older copy of a message stored again) still imports.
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

The search bar over the conversation list searches the whole mailbox as the user types
(`MailSearchTopBar`, over the suite's `AppSearchBar`). On a phone it is the screen's top bar, as
Gmail's is: tapping it opens a full-screen search view, which offers the recent searches until
something is typed and then holds the chips and the results; its back arrow, or system Back,
closes it and empties the search, and a result read from it goes back to it. From a tablet's width
up the bar is docked over the list, its panel holds the recent searches, and the results take the
folder's rows' place until the field is cleared or a folder is chosen. Its placeholder says
*Search mail*, not the folder's name: every view is searched from, but all mail is searched, and
each result names its folder. On iOS the field is the system's (*The iOS app*, below).

- **Filter chips** (`MailSearchFilter`): *Unread*, *Starred*, *Has attachment*. Each narrows the
  matches, every chosen one must hold, and changing them is a new question like a changed query.
  ⚠ They refine a query and never search on their own: no terms still matches nothing.
- **Recent searches** (`MailRecentSearches`): up to eight, newest first, remembered when the query
  is submitted or a result is opened, never per keystroke; each can be removed, or all cleared.
  ⚠⚠ Kept in the Mail app's own storage on the device (Android's private preferences, the desktop
  user's Java preferences, iOS's `NSUserDefaults` in Mail's own container, never the App Group),
  **not in the realm**: they are never synced and no other device sees
  them. That is the point of keeping them there, and it means they are not encrypted beyond what
  the platform does for an app's own files.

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

#### The import run (2026-12-13)

One dev Control with a fresh local realm and the desktop Mail app, against the local stack, after
Thunderbird's index, Gmail's labels and drafts and the leaving-out of stale server copies landed.
Two made-up files, imported through *Import mail…*:

- A Thunderbird IMAP offline store (`ImapMail/<server>/INBOX` with its `.msf`): one message
  read and starred, one unread, one the index marks deleted on the server, one the index no
  longer lists, and one stored after the index's last place. The sidebar said *Imported: 3*,
  one deleted before the export, one no longer in the folder on the server. Archive held the
  three, unread and starred as the index said, the last one included.
- A Takeout mbox with Inbox, Unread, Sent, Drafts, Trash, Starred and a nested `Travel/2026`
  label: six imported. Sent, Drafts and Trash each held theirs, both Inbox messages were in
  Archive (as decided above), the unread one unread, and the nested label stood in the sidebar
  as `Travel` › `2026`, its chip on the starred message, which opened and read.

Nothing new: every piece did in the app what its tests say.

#### The iOS app (development only, 2026-12-14)

`ios/mail-ios` (`app.tenshu.mail.ios`, *Tenshu Mail*) over Mail's own framework,
`:tenshu-sdk-ios-mail`, born on route 1: `MailLocalRuntime` runs the production proxy graph in
the app's process over the shared App-Group replica, as Calendar and Contacts do. Unprovisioned,
it shows the shared *Set Up Tenshu Control* screen; a provisioned app that loses Control shows
the shared banner, and its repository is the honest `NotConnectedMailRepository` (empty reads,
every write refused with `CONTROL_NOT_RUNNING`), never a mock with mail in it.

**SwiftUI over the shared view models, not Compose (decided 2026-12-14).** Every route-1 iOS app
is native SwiftUI over its `-shared-logic` view models (`ios-proxy-architecture.md` §9.3, *share
view models + repos, native UI*); none hosts a `ComposeUIViewController`, so `:mail-shared-ui`
would have been the first Compose surface on iOS, with its own resources, its own text input and
its own navigation against UIKit's. Mail follows the others. What that costs, and how it is paid:

- `:mail-shared-logic` gains `iosArm64` and `iosSimulatorArm64` (no Android target until an
  Android shell, no `iosX64`, like the others). Its four view models are what the iOS app drives;
  `MailSurface` builds them, hands Swift folder ids, a body's blocks and which sentence a problem
  earns as plain values, and reads and writes the files the pickers choose.
- **Which sentence, decided once** (`MailCopy.kt`): `MailProblem.sentence` / `because` and
  `MailSyncSummary.sentence` / `saysHeld` choose the sentence; `:mail-shared-ui`'s `MailText.kt`
  and the iOS app's `MailWords.swift` hold only the words, the same English. ⚠ Named `sentence`,
  not `copy`: an Obj-C selector beginning with `copy` is an ARC ownership convention.
- **A body, drawn natively** (`MailReading`): an HTML body's `MailDocument`, or a plain-text body
  split at blank lines with its `>` quote depth, becomes paragraphs, headings, preformatted
  blocks, rules and spans (bold, italic, code, link). Bare `http`/`https` addresses in plain text
  become links. ⚠⚠ **The iOS app loads nothing from the network**: an image is a placeholder with
  its alt text, and there is no *load images* (no `MailImages` on iOS — the remote image is the
  sender's read receipt, and a proxy fetch (§4) is owed first). A link opens in the browser only
  after the user has seen where it goes, and only an `http`/`https` one; `mailto:` stays text.
- ⚠⚠ **Swift ends every view model it holds** (`MailSurface.close`, in each model's `deinit`):
  nothing on iOS clears a Kotlin view model, and an open conversation's whole-body retries would
  otherwise run for the life of the process.

**The phone layout** (§9, *The phone apps' layout*, with the platform's own navigation): Apple
Mail's, one navigation stack and no tab bar (2026-12-27). **Mailboxes** is the root: the system
folders with Starred second, as on Android, then the user's folders and labels, each section
ending in *New Folder* or *New Label* (a name only; colour and place are the other platforms'
editor's), and Settings in its toolbar. Mail opens on the Inbox pushed over it, so the screen a
user returns to most comes first and Mailboxes is one step back. A mailbox is one folder's or
label's conversations under a large title with its unread count beneath (`navigationSubtitle`,
iOS 26), with the sender's initial, swipe to archive or trash and to star or mark read, pull to
check for mail, *Mark All as Read* and *Check for Mail* in its `…` menu, and compose in the bottom
toolbar; a row pushes its conversation full-screen (value-based navigation over a path:
`navigationDestination(item:)` is iOS 17 and the app deploys to 16). **Search** is the mailbox's
own field (`.searchable`), on iOS 26 in the bottom toolbar beside compose as in Apple Mail, and
under the title before it. While the field is in use the list gives way to the recent searches,
then to the filter chips and the matches from all mail; a result read from it goes back to it, and
*Cancel* (the field's close button) ends the search. ⚠ A typed search still shows when the field
stops editing, because pushing a result can end the editing and the results must be there on
the way back. A debug build launched with `-mailWithoutControl` shows these screens empty over
the not-connected surface, with no runtime: how a simulator shows the layout without Control. A row in Drafts
opens the composer. The conversation carries the desktop pane's actions for its view (reply,
star, *Label as…*, *Move to…*, archive, mark unread, report spam, not spam, move back, trash,
delete for good with a confirmation). The composer is a sheet that a swipe cannot dismiss:
*Close* saves (an untouched one writes nothing), *Discard* asks. Settings holds import, the user's
own addresses, the addresses that receive internet mail, and the notices. The mailbox's view model
is owned above the stack, because Settings' import and addresses are that view model's.

**Files.** Attaching uses the document picker (`.fileImporter`): the file is read whole while the
picker's access holds (an attachment is bounded by the per-message limit). *Save* writes the
attachment's bytes to a fresh temporary file and hands it to the Files picker (`.fileMover`), so
the user chooses where it goes. Import takes any file from the picker — an mbox has no type of its
own — copies it into the app's temporary directory (the importer reads it twice, by path, after the
picker's access has ended), and removes the copy when the import ends. ⚠ **No Thunderbird
index**: the picker grants the one file, not the `.msf` beside it, so an IMAP offline store's
copies of mail gone from the server are imported on iOS; import such a profile on the desktop.

**Checking in the background (D15).** `MailBackgroundCheck` is a `BGAppRefreshTask`
(`app.tenshu.mail.refresh`, `UIBackgroundModes: fetch`), Fit's pattern: registered at launch,
armed whenever the app goes to the background and again at the start of every wake (a grant is
one-shot), asking for no earlier than 15 minutes. A wake installs the route-1 runtime from the
persisted joiner payload and runs one `SyncMail` (`MailLocalRuntime.runBackgroundCheck`) inside
`SharedReplicaEntries.withProtection`, then holds 10 s so its writes reach the relay. The system
chooses when, or whether, it runs; nothing keeps Mail awake and nothing pushes, so mail can be late
until the app is opened, which checks at once (`MailboxViewModel.init`). In the foreground the
in-process graph's `MailSyncTick` polls on the sync cycle, as Control does, when the build sets a
mail server.

⚠⚠ **A development build only.** The release hazard above holds on iOS too, so Mail is in no
`scripts/ios-archive.sh`, store listing or released app list. It is in `scripts/ios-smoke.sh`
(and so CI's `ios-apps` halves), `scripts/ios-build-sdk.sh`, `iosKotlinCheck`, `iosTestCheck`,
`generateXcodeProjects`, and in `scripts/lib/app-catalogue.sh`'s development list
(`TENSHU_DEV_APP_KEYS`), which `scripts/reinstall-all-apps.sh` installs on an iPhone and nothing
on the release path reads.

Owed on iOS, beyond the desktop list below: the icon (as everywhere), translations, label and
folder editing (made on the desktop, applied here), the composer's attachment and send paths
under a UI test, and the first on-device run of a background wake (the simulator never fires
one; `_simulateLaunchForTaskWithIdentifier:` is the debugger's way).

#### Owed

- The sync-activity capsule the other apps show. The suite sync banner and the storage banner are in.
- Snooze, and the reading of `category`: the row carries them, nothing shows them.
- A search index, before a mailbox passes the bound in *Search*, above; a search of text that lives
  only off the row; and Bcc recipients in what a search matches.
- Filters, and with them the first caller of the automatic label seam; drag and drop into a folder
  or onto a label; per-folder notification, which the `notify` switch stores and nothing reads.
- An icon from the icon set for every app, and a store listing. The Android shell (*On a phone and
  a tablet*, above) and the iOS shell (*The iOS app*, below) are built, internally.
- A thread index, before a mailbox is large (`mail-mailbox-thread-index.md`).
- Opening an attachment in place; today it is saved to a file the user chooses.
- Remote images load per message when asked, or always for a contact the user chose
  (§3.9 *Showing an HTML body*). Owed: remote images on Android, which has a `MailImages`
  that decodes `cid:` images and fetches nothing (§3.9 *On a phone and a tablet*); a fetch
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

### 3.10 Receiving internet mail (M1, proposed 2026-12-13)

The device side of §3.2: how mail the edge has accepted and sealed reaches the user's realm.
Decided by the maintainer, 2026-12-13 (D13 to D15, §10). **M1a is built** (each part below has an as-built note); of M1b, the edge, M1b-0 to M1b-3 are built and nothing is deployed (*M1b-2 as built*).

**What changes against M0.** M0 collects one mailbox per contact, each blob under 64 KiB, its
sender proved by the pair's secret (§3.7). Internet mail has no pair secret, no contact and no
size bound near 64 KiB, and the edge must never use the sync relay for it (D9), which rules
out the `/share` records M0's attachments travel by (§3.8).

#### The inbox

- **One inbox per user, for all of the user's addresses (D13).** The edge seals into the
  encrypted header which address the mail was sent to. A device polls once, not once per
  address, and the server cannot count mail per address. It replaces the per-contact polling
  §3.7 *Known limits* names.
- **The inbox key** (X25519, §3.4): the private half is realm data, synced like other realm
  keys; each key has an id, and a rotated-out key is kept so older mail still opens.
- **The inbox id** is a random capability, never the `ownerId` (§3.2). A device registers
  `address → (inbox public key, inbox id)` with the edge's address registry, under the
  account's entitlement token.
- ⚠⚠ **Only the edge may append to an inbox**, with a service credential of its own. Reading
  and acking stay anonymous, by the inbox id, as in §3.5. So a header no key of this device
  opens is not junk to delete: it is mail for a key that has not synced here yet.

**As built (M1a, 2026-12-13).**
- **The key: `MailInboxKey` rows** (`:mail-service`), one per key, keyed by a random 8-byte key
  id: the inbox id, the X25519 pair and when it was made. Listed by `MailService.inboxKeys`.
  ⚠⚠ Never deleted, and never changed once written. The current key is the newest
  (`MailInboxKey.currentOf`, ties by key id). Two devices that each make a first key before
  either has synced keep both rows: every device agrees on the newer, and a drain reads the
  inbox of every key row (`MailInboxKey.inboxIdsOf`), so mail sealed to either still opens. A
  new composite, added in place at version 1 (Mail is unreleased, §9); `SchemaShapeBaseline`
  regenerated.
- **Registering: `RegisterMailAddress(address)`**, which makes the key on its first call on any
  device (`ensureMailInboxKey`) and registers the address with `MailInboxRegistry`, the small
  interface the real edge replaces (M1b). Answers `registered`, `taken`, `offline`,
  `not-entitled` or `not-signed-in`; refuses a malformed address (`bad-format`) and a host with
  no mail server (`not-ready`). ⚠ It registers under whatever key is current **on this device**:
  when two devices each made a first key before either synced, or a device has not yet synced a
  rotated key, it names the older one. Mail sealed to it is still drained, because a drain reads
  every key's inbox. Rotation (below) registers each receiving address with the new key.
- **Releasing: `ReleaseMailAddress(address)`** (built 2026-12-14), the reverse. `POST
  /registry/release` under the entitlement token removes the address only for the account that
  holds it, and answers 204 either way, so another account learns nothing from it. Answers
  `released`, `offline`, `not-entitled` or `not-signed-in`; refuses as registering does. Mail
  already queued stays and is drained; the key stays. The app's dialog has a *Remove* button per
  address; a released address leaves the receiving list but stays one of the user's own, since what
  was sent to it is theirs. Pinned by `RegistryRoutingTest`, `MailInboxKeyTest` and
  `MailReceivingAddressTest`. ⚠ The dialog asks before removing. Since M1b-3 a released address
  is tombstoned; the user can take it back for 30 days, and nobody else ever gets it (*The address
  rules, per account*).
- **The app registers (built 2026-12-14).** The desktop Mail app's *Receive internet mail…*
  dialog takes an address, calls `RegisterMailAddress` and says how it ended, one sentence per
  answer (`AddressRegistration`). A registered address is listed from a `REALM` preference,
  `mail.addresses.receiving` (`MailPreferences.ReceivingAddresses`), and joins the user's own
  addresses (§3.9), since mail to it is the user's. The list only shows the registry, which is the
  truth: a failed list write is not reported. Mail's manifest declares the operation, behind a
  user gesture. ⚠ Which addresses a user may have is still M1b's (the domain and its accounts): in
  M1a any address can be typed, and the registry takes the first claim. Removal and rotation came
  later (above and below). Pinned by `MailReceivingAddressTest` (the real repository and operation:
  each of its answers, the refusal of a host with no mail server, and the two lists with the real
  preference service) and `MailScreenTest.an_address_is_registered_to_receive_internet_mail`.
- **Rotating the inbox key (built 2026-12-14): `RotateMailInboxKey(addresses)`.** Makes a new
  current `MailInboxKey` (a fresh X25519 pair, a random key id and a **random inbox id**, from the
  CSPRNG, never derived from the old key, the old inbox id or anything the relay knows) and
  registers each of `addresses` under it, one registry request each, in sorted order after
  normalising and removing duplicates. Answers `rotated`; `some-taken` when another account now
  holds one of the addresses, which is left as it is and the rest rotated; `offline`,
  `not-entitled` or `not-signed-in` when the registry stopped it part way. Refuses an entry that is
  not one address (`bad-format`) or more than `MAX_ADDRESSES` (`out-of-range`, the app's list cap,
  `MailOwnAddresses.MAX`) **before any key is made**, and a host with no mail server
  (`not-ready`). An empty list is allowed: only the key changes, for the next registration.
  - **The addresses come from the app, as a parameter.** The proxy cannot read the app's `REALM`
    preference `mail.addresses.receiving`: preferences belong to the preference service and the
    app, and no mail operation reads them. A proxy-side record was the other choice and was not taken: (1) the preference
    is already the synced list the user sees and edits, and a second synced record of the same
    thing, written by another layer, is a second truth that can disagree with it; (2) it would be
    a new row type for nothing the proxy needs at any other time, since the drain reads keys, not
    addresses; (3) the registry, not either list, is the truth of where mail goes, and the one
    question a proxy-side record could have answered for retiring an inbox ("does any address
    still name this key?") it could not answer reliably either (below). An address the app's list
    misses, because its list write failed after a registration, stays on the old key and its mail
    still arrives: the cost of the parameter is an incomplete rotation, never lost mail. The app
    reads the stored list just before the call and **refuses to rotate when it cannot read it**
    (`AddressRegistration.FAILED`), since a failed read's empty default would rotate the key and
    leave every address on the old one. It refuses an **empty** list too, which is what a device
    reads before its settings have synced; only the operation itself allows an empty list.
  - ⚠⚠ **The new key is the newest whatever this device's clock says**: stamped
    `max(now, current.createdAt + 1)`, or a device whose clock is behind the one that made the
    current key would make a key that never becomes current.
  - **A rotation the registry interrupts is finished by the next call, never started again.** The
    device keeps the new key's id in a device-local file (`/.mail/inbox-rotation-pending`, beside
    the drain's markers), written **before** the key is saved, until every address is registered:
    a crash between the two leaves a marker naming no key, which the next call ignores. One
    rotation runs at a time on a device (a lock), or two calls would each make a key and split the
    addresses between them. While it names a
    key this device holds, a call makes no new key and registers the addresses under the current
    one; without that, a registry out of reach would leave one more inbox behind on every try.
    Until then the new key is current, the addresses already moved name it and the rest the old
    one, and both inboxes are drained. ⚠ Device-local: another device's call starts its own
    rotation, which is just as complete once it ends. A runtime with no file store keeps no
    marker and makes a key on every call.
  - ⚠ **What it does not cover** (T-ML-15): a device still in the realm syncs the new key, so a
    lost or compromised device is removed from the realm before the user rotates; and the
    addresses move before the new key's row reaches the relay, so a device lost in that window
    takes the only copy of the key mail is then sealed to. Accepted for M1a, owed before a release.
  - ⚠⚠ **Old inboxes are never retired**, though the task that built rotation asked whether one
    drained empty with no address on it could be. It cannot be decided safely by any device:
    (a) a device that has not yet synced the new key, offline for any length of time, registers
    under the old one (`ensureMailInboxKey` names its current key), so "no address names it" can
    become false after any device concluded it was true; (b) the registry gives devices no way to
    read which key an address names, by design: lookup is the edge's alone (T-ML-13), and a device
    read would let any token holder turn an address into the inbox id that reads it; (c) an edge
    that looked an address up before the re-registration can append to the old inbox after it, so
    "drained empty" at one poll says nothing about the next; (d) the mail server keeps nothing
    per inbox to retire, an inbox nobody writes to lists as empty. Keeping them costs one
    anonymous list request per old key per poll, which grows by one per rotation; accepted, and a
    slower poll for old inboxes is the cheaper fix if it ever matters. The key rows stay anyway
    (never deleted).
  - **The app.** The *Receive internet mail…* dialog has *Rotate key* under the address field;
    it asks first (*Rotate the inbox key?*), and only the confirmation calls it, with every
    address of `mail.addresses.receiving`. One sentence per answer, as for registering. Mail's
    manifest declares the operation behind a user gesture.
  - **What it protects** (threat model T-ML-15): mail sealed **after** the rotation, from a leaked
    old private half. Not mail already sealed to the old key, and not the link between the old
    and new inbox in the mail server's view.
  - Pinned by `MailInboxKeyRotationTest` (the real proxy, `MailTestWorld`, `FakeInboxRegistry` and
    the test edge, real cryptography: every address names the new key; mail sealed to the old key
    before the rotation, and appended to it after, is drained and acked; a registry failure part
    way is completed by the next call under the same key, and only then does a call make a new
    one; a clock behind; a taken address; no addresses; the refusals), `MailReceivingAddressTest`
    (the real repository with the real preference service, and no rotation without a readable
    list) and `MailScreenTest.the_inbox_key_is_rotated_only_after_the_user_confirms`. Mutants
    killed: reusing no pending key (a third key), dropping the clock guard, keeping the marker
    after completion, stopping at a taken address, and draining only the current key's inbox.
- **The registry, in M1a, is the mail server's** (`servers/mail-server`, `RegistryRouting.kt`):
  `POST /registry` under the entitlement token, and `POST /registry/lookup` for the edge alone,
  under the **edge credential** (`X-Edge-Credential`, held as a SHA-256 hash in
  `EDGE_CREDENTIAL_SHA256`; `dev-edge` in dev mode). The address is in the body, never the path,
  so no access log holds it. ⚠⚠ An address belongs to the first account (by its token's account
  witness) that registers it; nothing checks that the account may have it at all. That is
  acceptable only while no real address exists: M1b's edge must bind addresses to accounts
  (threat model T-ML-12). M1b-3 does (*M1b-3 as built*).
- Pinned by `MailInboxKeyTest`, `RegistryRoutingTest` and `MailInboxEndToEndTest`. Threat model:
  A51, T-ML-12, T-ML-13, T-ML-15.

**Tried in the app (2026-12-14), on the local stack:** a fresh realm on a development Control,
signed in to the local commerce server, the desktop Mail app registering an address, and
`:mail-test-edge` delivering four synthetic messages (`scripts/local-commerce-stack.sh` now gives
its mail server an edge credential, `local-dev-edge`, and prints the command). One *Check for
mail* drained all four: three in the Inbox, unread, one with an attachment and one of 2 MiB in two
chunks; the one sent with `--spam` in Spam, read. The mail server held no message and no chunk
afterwards, so each was acked once its pieces were on the content plane. Received mail is listed
by its arrival time, as an imported message is by its own date.

#### What the edge stores

- A **header**, sealed to the inbox key, in the inbox's queue: a format version, the inbox key
  id, a **delivery id** the edge draws at random, the time of arrival, the SMTP envelope
  (`MAIL FROM`, the `RCPT TO` address), the SPF/DKIM/DMARC/ARC results, the spam score, a fresh
  content key, the raw message's size, chunk count and hash.
- The **raw message** (up to 25 MiB, D11) in a **chunk store on the mail server**, sealed under
  the content key, chunk by chunk, beside the header it belongs to. ⚠ New on the mail server:
  M0's mailbox caps a blob at 64 KiB.
- ⚠⚠ **`250` only after the header and every chunk are committed** (`synchronous=FULL`, §3.5).
- An ack deletes the header and its chunks. Unacked mail expires after 30 days, as M0's does.

**As built (M1a, 2026-12-13): the mail server's inbox.**
- **`InboxStore`** (`servers/mail-server`, `inbox/InboxStore.kt`; `SqliteInboxStore` over
  migration 3, `MemoryInboxStore` for dev and tests). Per inbox id, a queue of sealed headers
  and, beside each, its sealed chunks. The edge appends in two steps: `PUT
  /inbox/{inboxId}/stage/{stageId}/{index}` for each chunk, then `POST /inbox/{inboxId}` with the
  header, stage id and chunk count. ⚠⚠ The commit is one transaction: it checks that exactly
  chunks `0 until count` are staged, attaches them to the new header and queues it, or changes
  nothing (`409`). Only after it returns may the edge answer `250`. A staged chunk is invisible to
  readers; a stage nobody commits is swept after a day.
- Both append routes need the **edge credential** (`EdgeAuth`); a device's token opens neither.
  Reading (`GET /inbox/{inboxId}?after=`, 64 headers a page; `GET /inbox/{inboxId}/{seq}/{index}`
  for one chunk) and acking (`POST /inbox/{inboxId}/ack`) are anonymous by inbox id, as M0's
  mailboxes are. An inbox nobody wrote to lists as empty, so no prober learns which exist.
- **Caps.** A chunk is at most 1 MiB plus 1 KiB of framing, a message at most 26 chunks, a header
  16 KiB. An inbox holds at most `MAX_INBOX_MESSAGES` (default 1000) unacked messages, `MAX_INBOX_MIB` of
  them (default 1 GiB, decided by the maintainer 2026-12-15), and a bounded amount of uncommitted staged
  bytes; past any of them the edge gets `429`. Full for a large message is not full for a small one. ⚠ An edge that gets `429`
  must answer the sender with a temporary failure, never `250` (M1b).
- An ack deletes the header and its chunks in one transaction; unacked mail expires after 30
  days, swept with M0's mail.
- Pinned by `SqliteInboxStoreTest` (both backends, and a reopen) and `InboxRoutingTest`. Threat
  model: A52, T-ML-14.

**As built (M1a, 2026-12-13): the format, and the test edge.**
- **One format for both sides: `MailInboxWire`** (`:mail-service-common`). `sealInboxDelivery` is
  what the edge stores and `openInboxHeader` / `openInboxChunks` what a device opens; M1b's edge is
  to call the same functions. A header frame is a format byte, the key id in the clear (so a
  device knows which key to try), then the JSON header sealed to that inbox key
  (`sealToIdentity`, AAD = inbox id and key id, so a header moved to another inbox does not
  open). The header holds the delivery id (16 random bytes, hex), arrival time, `MAIL FROM`,
  `RCPT TO`, SPF/DKIM/DMARC/ARC, spam score and verdict, a fresh content key, and the raw size,
  chunk count and SHA-256. The raw message is cut into 1 MiB chunks, each sealed under the
  content key with AAD = delivery id, index and count, so a chunk cannot be moved to another
  message, reordered or dropped unseen; the joined bytes are checked against size and hash.
- A frame of a later format byte, or a header of a later `v`, opens as `Newer` (counted
  `deferred`, kept); a key id this device holds no key for as `NoKey`; anything that does not
  open or is malformed as `Unreadable`. None throws.
- **The row key is `deliveredMailMessageId(deliveryId)`**, a hash in its own domain. Only the edge
  chooses a delivery id, since only the edge may append.
- **The test edge.** `TestEdge` (`:mail-service-test-utils`, over `FakeMailInbox`, which keeps the
  server's semantics and can drop, replay or refuse) for the feature service's tests, and
  `:mail-test-edge`, a JVM tool against a real mail server:
  `./gradlew :mail-test-edge:run --args="--to ana@tenshu.example message.eml"` looks the address
  up, seals each file and appends it (`--dmarc fail`, `--spam`; `--server`, `--credential`
  default to a local dev-mode server). The verdicts are the caller's: there is no SMTP session.
- The device reads the inbox through `RestMailInboxClient` (anonymous, as M0's reads), wired as
  `MailTransport.inboxReader`.
- Pinned by `MailInboxWireTest` (real cryptography: round trip across chunks, wrong key or inbox,
  newer, tampered, missing and reordered chunks) and `MailInboxEndToEndTest` (the test edge's
  REST client and the device's against the real routes, a 2 MiB message across three chunks).

#### Draining

Any of the user's devices, for each header in the queue:

1. Open the header with the inbox key its id names.
2. Fetch the chunks; check the hash.
3. Keep the raw bytes as the message's **source piece** (§3.8), as the import does, so a
   reader fix can read the message again (§3.9 *Reading imported mail again*).
4. Read it with `MailMime` (§3.2 *Reading internet mail*).
5. Write the rows: Inbox (or Spam, below), unread, `MailOrigin.RECEIVED`, the sender an
   internet address entry, the authentication results kept on the message. ⚠ The row is
   durable before the ack, as in §3.7.
6. Ack.

- ⚠⚠ **A drained message is keyed by its delivery id**, never its `Message-ID`, which is the
  sender's (§3.6 *Toward parity* item 2). Two devices draining at once write the same rows,
  and a server replaying an old header changes nothing: a message already held is never
  rewritten (§3.7).

| A header that | Is | And on the server |
|---|---|---|
| Opens, chunks whole | written as above | acked once its pieces are on the content plane |
| Opens, already held | left as it is | acked once its pieces are on the content plane |
| No key here opens | not stored; counted | **kept**, for a device that has the key |
| Opens, a newer format version | not stored; counted as `deferred` | **kept**, for an app that can read it |
| Opens, chunks missing or a wrong hash | not stored; counted | kept until it expires |

The reader never fails on what a message contains: what it could not read is in `problems`.

- ⚠ The steps from the source piece on are the import's (§3.9 *Importing mail*): one receive
  path for the bytes, whatever brought them (an import file, the inbox, any later source).

**As built (M1a, 2026-12-13): draining.**
- **`MailInboxDrain`** (`:mail-service-proxy`, next to `MailCollector`) runs in `SyncMail` after the
  contacts' mail, inside the exchange lock. For every inbox id the user's key rows name
  (`MailInboxKey.inboxIdsOf`) it pages the headers (16 pages of 64 at most per run), opens each
  with the key its id names, and follows the table above exactly: `NoKey`, `Unreadable`, a chunk
  count that differs from the server's, a missing chunk or a wrong hash are counted `held` and
  kept; `Newer` is counted `deferred` and kept; a message already held is acked untouched.
  `MailSyncResult` gained `held` (in place at version 1); `received` and `deferred` count both
  halves, and `collectOutcome` is the contacts' half's unless that completed, then the inbox's.
- **One receive path.** The drain writes through `keepInternetMessage`, the import's own steps
  pulled out of `ImportMailMessage`: `ImportedReading` (the same `MailMime` reading and the same
  derived ids, under `importedMailContentId(deliveredMailMessageId(…), reader)`), the pieces,
  the raw bytes as the source piece, the piece rows; then the message row; then the ack. So a
  drained message is read again by `rereadImportedMail` like an imported one, and drained and
  imported copies of one `.eml` have the same content (`MailInboxDrainTest.drainedMailMatchesWhatTheImportWritesForTheSameEml`).
- **The row.** `MailOrigin.RECEIVED`, Inbox (or Spam when the edge suspects it, then read),
  unread, parties as internet addresses, `identity` the `RCPT TO`, `receivedAt` the edge's arrival
  time, `sentAt` the message's `Date` clamped to at most the arrival time (the arrival time when it
  has none). ⚠⚠ Every field from the header and the bytes alone, so two devices write equal rows.
  The authentication results are kept in `security` as `INTERNET;spf=…;dkim=…;dmarc=…;arc=…`
  (`MailSecurity.ofEdge`, unknown verdicts stored as `none`), which needed no reshape. ⚠⚠ A DMARC pass is
  stored only when the domain it was given for covers the sender the row shows (`dmarcResultFor`, *The sender
  check is shown*);
  `MailSecurity.isVerifiedSender` is true on `dmarc=pass` alone. `spamReason` holds the edge's
  score for suspected spam.
- ⚠⚠ **`X-GM-THRID` is ignored**: in a delivered message it is the sender's header, and honouring
  it would let anyone join a thread of the user's Gmail import. Export labels (`X-Gmail-Labels`,
  `X-Mozilla-Status`) are never read for delivered mail either: no import marks, no labels.
- **Did not survive contact with the code.** A message the import would refuse (more than 100
  attachments) is held, not acked, and so expires on the server after 30 days; a drained message
  without a `Date`, or with one after its arrival, is never read again by a newer reader, since
  `rereadImportedMail` reads only mail its `Date` dates.
- **Held mail is said (2026-12-14).** *Check for mail* ends its note with how many messages could
  not be opened on this device and that they stay on the server for up to 30 days, whatever else
  the run did (`MailSyncSummary.held`). ⚠ Only a check the user asks for says it: the timer's runs
  in Control report to nobody.
- **The sender check is shown (2026-12-14).** A received message from the edge shows one line
  under the sender, from `security` (`SenderCheck`): *Verified: sent from <domain>* on a DMARC pass
  and nothing less, naming the From domain, since DMARC vouches for that and never for the display
  name shown above it (decided once for every app, `senderCheckLine`); a warning naming the address when DMARC failed, or when there is no DMARC verdict, SPF
  failed and DKIM did not pass; otherwise *Not verified*. Below it the SPF, DKIM and DMARC results.
  A contact's, imported or own message shows no line. Pinned by `SenderCheckTest` and
  `MailScreenTest.a_message_from_the_internet_shows_what_the_sender_check_found`.
  ⚠⚠ **The pass is tied to the sender shown.** rspamd judges the `From` it reads, and the app shows the first
  mailbox of the first `From` `MailMime` reads. Anyone with a domain of their own can write a header the two
  read differently: `From: mallory@evil.example ceo@bank.example` gets a real pass for `evil.example`
  (measured, rspamd 3.8.1). So the sealed header carries the domain the pass is for (`dmarcDomain`, from
  rspamd's symbol), and the device keeps the pass only when that is the shown sender's domain or one above it;
  a pass that names no domain is none. The edge makes the same comparison before it seals, and seals no pass for a
  `From` that is not plainly one mailbox (*M1b-2 as built*). ⚠⚠ That half is for an app that ignores the field:
  one would show the pass, and store it in a row that wins the merge over an updated device's. With both,
  `INBOX_HEADER_VERSION` stays 1. A message read again by a newer reader keeps its pass only while it shows the same
  sender (`MailReread`). Pinned by `MailInboxDrainTest.aDmarcPassForAnotherDomain_showsNothingAsVerified`
  and, with real passes, `PostfixContainerTest`.
- **The ack waits for the content plane** (added at review). The inbox deletes on ack and is the
  only other copy of internet mail, so `SyncMail` acks after `publishMailContent`, and only the
  messages whose pieces **the relay says it has**, or whose row is gone (`MailInboxDrain.ackOwed`); a runtime
  with no content plane acks once the row is saved. ⚠⚠ Handed to the uploader is not enough: on mobile data it waits for
  Wi-Fi, and the device can be lost before that. The rest stay queued and are acked by a later
  run. A device-local marker, written after the row and removed at the ack, says this device wrote
  the message, so one the user deleted before its ack is not written again when its header is
  listed again. ⚠ A server that replays a header **after** the ack can still bring back a message
  the user deleted for good: the marker is gone by then, and the drain does not read tombstones.
- **Another device fills in for one that is gone** (`MailInboxDrain.fillIn`). A message's row syncs at once, its pieces
  later. When the relay still has none a day after the message arrived, whichever device drains next reads it from the
  inbox again, writes the same pieces (their ids are derived, so they are the same on every device) and publishes them.
  One with a newer reader writes its own reading, as *Reading imported mail again* does; an older one leaves it alone.
- **Mobile data.** Uploads wait for Wi-Fi unless the user chose otherwise, and a phone that never sees Wi-Fi would ack
  nothing. So the pieces of a message the mail server still holds, of up to 1 MiB (`MOBILE_DATA_MAIL_BYTES`, measured
  on the message as it came, or on the pieces this device holds whole when that one is not among them), are uploaded on mobile data as well (`ensureSmallContentOnRelay`, which only `SyncMail`
  calls, for the messages it owes an ack). ⚠ That is the one upload the user's Wi-Fi-only choice does not hold back:
  about twice the size of the mail they just downloaded over the same connection, as the message goes up as it came
  and in its decoded pieces. ⚠⚠ No other mail: an import, a draft's attachments and a message read again wait for
  Wi-Fi, since nobody holds anything for them and an import is a whole mailbox. ⚠ A pause still holds it, and so do
  the content plane's back-off and a refused credential. A full realm holds it too, but one piece is tried every ten
  minutes: "full" falls only when a write is accepted, and on such a phone these are the only writes. ⚠ A piece that
  is marked as handed over and still waits for Wi-Fi is sent this way too, which covers both an earlier version of the
  app and the first publish of each run, which knows of no ack yet. Pinned by `MailInboxDrainTest.anOrdinaryMessage_goesOnMobileDataToo_andIsAcked`
  and `EnsureContentOnRelayTest.smallContent_goesWhileTheWifiOnlyRuleHoldsEveryOtherUploadBack_andSaysWhetherItIsThere`.
- **Limits.** The ack asks for the pieces, not for the message's row, which was handed over before them. ⚠ A larger
  message still waits for Wi-Fi: on a device that stays on mobile data it is never acked, past the inbox's cap the
  senders are told to try again later, and after some days their mail is returned.
- **Held fetches back off.** A header that opens but whose chunks fail (missing, a wrong hash, a
  message the import refuses) is not fetched again for 1, then 2, 4, up to 64 runs
  (`HeldBackoff`, in memory, one per runtime on `MailSyncGate`), so one bad 25 MiB message is not
  downloaded on every poll for 30 days. It is still counted `held` on every run.
- **The edge refuses what every device would.** `sealInboxDelivery` checks the same well-formedness
  a device does when opening (envelope lengths, verdict lengths, an arrival time), so the edge fails
  before it answers `250` rather than queueing a header no device would store.
- Pinned by `MailInboxDrainTest` (real cryptography; every row of the table; two devices draining
  at once; a replayed header; a crash between the write and the ack; a delete before the ack; the
  ack waiting for the content plane; the held backoff; the wrong key under the right key id; a
  chunk count that disagrees; Spam; the forged Gmail thread id).

#### Spam and sender trust

- Mail the edge is sure is spam is refused in the SMTP session, never stored and never bounced
  afterwards (§11, backscatter).
- **Mail it suspects goes to a Spam folder (D14)**, a new system folder, added in place at
  version 1 since Mail is unreleased (§9). An import puts Gmail's Spam there too, instead of
  Trash (§3.9 *Importing mail*). Never unread, as Trash's mail is not.

  **As built (M1a, 2026-12-13).** `MailFolder.SPAM`, in `MailFolder.ALL`, takes what Archive
  takes (never an unsent draft). The import files Gmail's Spam there (`MailExportMarks.spam`;
  in both Spam and Trash, Trash). The desktop app lists it between Archive and Trash; like
  Trash, its row stands only for the messages in it, it lends no message to another folder's
  conversation, label views and a label's unread count leave it out, and search opens a thread
  there only when every match is there or in Trash. "Move to…" offers it for received mail, and
  "Move back" takes received mail out of it to the Inbox. **Report spam / Not spam (2026-12-14):**
  a conversation in the Inbox with received mail offers *Report spam*, which files the received
  messages in Spam, read (the user's own stay where they are); in Spam the move back is labelled
  *Not spam*. The messages are marked read before they move, so a failed move leaves them in the
  Inbox to try again. ⚠ Nothing is sent anywhere (D5) and nothing is learned: no sender list files later
  mail, because the drain writes each row from the header and the bytes alone, so two devices write
  equal rows (a synced rule read at drain time would break that). Pinned by `MailFolderTest`,
  `MailImportTest.gmailLabelsFileAMessageInAnyLanguage` and the app's `MailLabelThreadsTest`.
- A sender shows as **verified only on an aligned DMARC pass**. Otherwise `From` is the
  sender's claim (§3.2), and a failed check is shown on the message.

#### When devices check (D15)

Polling, for M1: Control checks the inbox on a jittered timer while online, and when Mail opens.
Push through APNs or FCM would put the inbox next to a device token at Apple or Google, and
needs its own design. ⚠ On iOS, background polling runs when the system allows, so mail can be
late there until the app is opened. As built for iOS: §3.9 *The iOS app*, *Checking in the background*.

**As built (M1a, 2026-12-13).** Draining is part of `SyncMail` (§3.10 *Draining*), so it rides
the timer that already runs it: `MailSyncTick`, which Control installs on desktop, Android and iOS
from the sync scheduler's cycle hook, runs only while the scheduler does, that is while Control is
online. Each run now waits `INTERVAL_MS` (60 s) plus a jitter drawn per run, up to `JITTER_MS`
(30 s), in `MailSyncGate.runIfDue`, so a user's devices, and many users after a server restart, do
not poll in step. Pinned by `MailSyncGateTest.eachRunWaitsTheIntervalPlusItsOwnJitter`. **When Mail
opens**, `MailboxViewModel` asks for a sync once (`refresh()` at the end of `init`), which runs
`SyncMail` at once, outside the timer; a failure there shows as the sync problem it is. ⚠ The
timer is the whole of the run, not only the inbox: one interval covers the outbox, the contacts'
mailboxes and the inbox together.

#### Build order

- **M1a, no edge:** the inbox key and its registration, the server's inbox, its chunk store and
  the edge-only append, and draining, tested end to end against a **test edge**: a tool that
  seals `.eml` files exactly as the edge would and appends them. Real exports then travel the
  whole receive path on desktop, with no SMTP.
- **M1b, the edge:** MX, rspamd, the address registry (`:mail-edge` built, *M1b-2 as built*). Its exit test is §9's: no `250` followed
  by lost mail. Decided for it (2026-12-14, D18 to D20): user addresses are `name@tenshu.me`; the
  edge runs on a machine of its own with a fixed IP; one address per account comes first, with
  a reserved-name list. Also owed by M1b, from M1a's review: refuse, or report no DMARC pass for,
  a message with more than one `From` (§3.10 *The sender check is shown*). The plan is below.
- ⚠⚠ The inbox key and the chunk store are new assets: the PR that builds them amends
  `threat-model.md` (House Rule 2).

#### M1b: the plan (proposed 2026-12-14)

The edge, and everything it needs to take real mail for `tenshu.me` (D18 to D20). M1a's device
side, the mail server's inbox and the sealed format are built and stay as they are: the edge calls
the same `sealInboxDelivery` and the same stage-and-commit routes the test edge does.

**Two facts shape it.**
- ⚠⚠ **The mail server has never been deployed.** When this plan was written it had no
  Dockerfile, deploy scripts, TLS front or backups. M1b deploys it first, because the edge has
  nothing to commit to without it. (M1b-1 built them; no box exists yet: *M1b-1 as built*.)
- ⚠⚠ **The plaintext exists only on the edge, in memory, for the length of one SMTP session.** No
  queue file, swap page, core dump, log line or spam-filter record may hold a message, a subject
  or an address beyond the session. This is what §4 lets us claim, and every choice below
  follows from it.

**The shape.** Two boxes at OVH, each from `deploy/ovh-host`, each with its own state, as the relay
and commerce boxes are:

| Box | Runs | Sees |
|---|---|---|
| `mail` (`deploy/ovh-mail`) | `:mail-server` behind Caddy (TLS), its SQLite on a data volume | ciphertext, the address registry and routing metadata (A46, A51's public halves, A52) |
| `mail-edge` (`deploy/ovh-mail-edge`) | Postfix (port 25), rspamd and its Redis, `:mail-edge` | plaintext, in memory, during the session |

The edge box gets the **Additional IP** (D19), with reverse DNS `mx.tenshu.me`.
- It has no swap, or encrypted swap. `deploy/ovh-host` makes a swapfile by default.
- Postfix's spool and `/tmp` are on tmpfs.
- Core dumps are off, for the kernel, systemd and the JVM: `-XX:-CreateCoredumpOnCrash`, and no heap dump on out-of-memory.
- The firewall is open on 25 alone, plus SSH as the other boxes have it. `deploy/ovh-host` opens 80 and 443 for every box today, so it gains a switch.

⚠⚠ **Two boxes protect stored mail, not future mail.** A compromised edge reads live mail from
then on, but nothing stored. A compromised mail box reads nothing stored either, but it holds the
registry. It can swap the key an address seals to (T-ML-12), so it too reads mail from
then on. Both boxes are therefore equally sensitive for future mail. What the split buys is that
no single box ever holds plaintext and the stored queue together.

**How a message passes the edge.**
1. **Postfix** takes the connection.
   - `postscreen` runs its protocol tests and DNS blocklists before any SMTP. Its after-220 "deep" tests are off: they are greylisting under another name, and would delay every first message from a sender.
   - STARTTLS, with no TLS session cache (`smtpd_tls_session_cache_database =`).
   - A 25 MiB size limit (D11), timeouts and connection-rate limits.
   - `notify_classes` is empty: Postfix's notices carry session transcripts and are queued to disk.
2. **Postfix hands the session to `:mail-edge` before its queue** (`smtpd_proxy_filter`).
   - Postfix relays every SMTP command and the message to the edge as they arrive, and passes the edge's replies back to the sender. The edge answers `RCPT` and `DATA` itself.
   - The edge never forwards the message on, so Postfix writes no queue file for it.
   - ⚠ Never `smtpd_proxy_options = speed_adjust`: that option buffers the message to a file first.
   - `smtpd_proxy_timeout` is 300 s, and the edge's own deadline sits below it. The default of 100 s is too short to stage 26 MiB on another box. A commit that finished after Postfix gave up would become a `451` and a duplicate.
   - The edge advertises XFORWARD, so it learns the real client address for SPF.
   - A milter or LMTP would not do: both go through Postfix's cleanup and queue, so the message would land on disk.
3. **Recipients.** The edge checks each `RCPT TO` against the registry while the session is still open.
   - An address that is not registered is refused with `550 5.1.1`, so nothing is accepted that must later bounce (backscatter, §11).
   - An address on another domain is refused as relaying.
   - A registry that cannot be reached answers `451`, never "unknown".
   - Many recipients are accepted in one transaction (RFC 5321 asks for at least 100). Their chunks are staged per inbox, and one **batch commit** commits every header in a single SQLite transaction. So `DATA` gets one honest answer for all of them, with no partial delivery and no duplicate on retry.
4. `:mail-edge` asks **rspamd** (`/checkv2`, over localhost) for SPF, DKIM, DMARC, ARC and the
   spam score.
   - Above the reject threshold it answers `550 5.7.1` in the session.
   - It refuses a message with more than one `From` header, or more than one mailbox in its `From` (RFC 7489 §6.6.1).
   - Otherwise it seals the message once per recipient with `sealInboxDelivery` (`MailInboxWire`), stages the chunks, batch-commits the headers (§3.10 *What the edge stores*), and only then answers `250`.
5. **Every failure before the commit is a `4xx`**, so the sender keeps the message and retries:
   - the mail server unreachable;
   - a `429` from a full inbox;
   - a registry that changed between `RCPT` and `DATA`;
   - rspamd unreachable.

   ⚠⚠ The only `5xx` answers are an unknown recipient, a message over the size limit, a message above the spam reject score, and a message with more than one `From`. Each is answered in the session, never after it.

**`abuse@` and `postmaster@` reach the operator through the same path** (RFC 2142): they are
registered to an operator inbox key and sealed like any other mail, so Postfix never delivers
locally and never queues.

**rspamd, configured to keep nothing.**
- These are off:
  - the controller's history (`history_redis` and `history_file`) and the web UI;
  - Bayes entirely, not only its autolearning;
  - `fuzzy_check` storage, `neural`, `reputation`, `replies` and `url_redirector` (which caches URLs taken from bodies);
  - greylisting;
  - DMARC aggregate reporting.
- **Why no DMARC reports:**
  - Its Redis would keep sender domains and IPs per day.
  - Sending them needs outbound mail, which M1b does not have.
  - With few users, the counts would tell a sender domain's owner how much its staff mails individual Tenshu users.
  - Receivers are not obliged to send them.
- **Redis** holds rate counters only, keyed by client IP, never by address.
- ⚠ Learning is ruled out by D5: nothing a user marks leaves their device, so the edge has nothing
  to learn from.

**The registry, bound to accounts (D20, step one).** The mail server's registry already ties an
address to the account that claimed it first. For `tenshu.me` it adds:
- **One canonical form, one shared function.** `canonicalMailAddress` in `:mail-service-common` replaces the two normalisers (`MailOwnAddresses.normalize` and `normalizeRegistryAddress`, which already claim the same rule). The edge, the registry and the device all call it.
  - It lower-cases the address.
  - It drops a `+tag`: `ana+news@` delivers to `ana@`.
  - It removes `.`, `_` and `-` from the local part, so `ana.b`, `ana_b`, `ana-b` and `anab` are one address and lookalikes cannot be claimed.
  - The edge seals `RCPT TO` as given, and also seals the registered address, so a device recognises `ana.b+news@` as its own.
- **Local-part rules:** 3 to 40 characters from `a-z 0-9 . _ -`, a letter or digit at each end, no two separators in a row. Only `tenshu.me` is claimable: the claimable domain is configuration, and the local stack and the test edge keep `tenshu.example`. Custom domains are M4 (D20).
- **Reserved names**, refused for everyone and checked on the canonical form, so `ad.min` and `a-buse` are reserved too. They are `abuse`, `postmaster`, `hostmaster`, `webmaster`, `admin`, `administrator`, `root`, `security`, `support`, `help`, `billing`, `noreply`, `mailerdaemon`, `info`, `privacy`, `legal` and `tenshu`, plus a list that grows without a code change.
- **One address per account.** A second claim from the same account is refused, as a new outcome `limit` in `RegisterMailAddress`, until aliases come. ⚠ Re-registering the account's own address under a new key is not a second claim: M1a's upsert does exactly that, and key rotation needs it.
- ⚠⚠ **An address is never handed to another account.** Releasing it, or closing the account, leaves a permanent tombstone of its canonical form. Mail to it is refused as unknown, and a claim of it answers `taken`, nothing more specific. (Since 2026-12-15 the account that gave it up can take it back for 30 days: *The address rules, per account*.) Gmail and Proton do the same: an address handed to someone else would receive the previous owner's password resets, whatever the waiting period. This replaces the "hold period" §3.10 *Releasing* left owed.
- **Account closure** tombstones the account's address. Today it stays registered, so mail to it would be accepted and expire unread. Commerce's closure path tells the mail server, under the commerce service's credential.
- **Who may claim:** any signed-in account. Receiving is free (§6), and a free account holds the entitlement token the registry asks for.

**DNS for `tenshu.me`** (in `deploy/cloudflare-dns`, as the other domains are):
- **Until the live test**, a **null MX** (`MX 0 .`, RFC 7505) with a short TTL. Without any MX, senders fall back to the domain's own address record (RFC 5321 §5) and retry for days. A null MX makes them fail at once, which is the honest answer while nothing can receive.
- **From M1b-5**, `MX 10 mx.tenshu.me`, with an `A` record pointing at the Additional IP. That record is DNS-only, never proxied.
- **Until M2 sends from the domain:**
  - SPF `v=spf1 -all`;
  - DMARC `p=reject` with a `rua` address on the operator's side, plus the authorisation record its domain must publish if that is not `tenshu.me`;
  - no DKIM key.

  Nobody can then send mail that passes as `tenshu.me` in the meantime.
- **MTA-STS** (served from `mta-sts.tenshu.me`) and **TLS-RPT**.
  - Start the policy in `mode: testing`, and turn on `enforce` only after TLS-RPT reports come back clean.
  - ⚠ A cached `enforce` policy and a lapsed certificate together refuse all mail until the cache expires.
- The edge's certificate for `mx.tenshu.me` comes from a DNS challenge through Cloudflare, since only port 25 is open. That puts a scoped DNS token on the edge box.

**Logging (§8, D6).**
- **The edge logs no address, subject or message id.** Postfix's own lines name both addresses (`NOQUEUE: reject: … from=<…> to=<…>`). So Postfix writes to stdout (`maillog_file = /dev/stdout`) through a filter that drops every address before anything reaches disk. What remains is the client IP and the session's outcome (accepted, or the code), kept 7 days.
- `postscreen`'s cache of client IPs expires within the same 7 days (`postscreen_cache_retention_time`).
- The container log driver rotates by the same 7 days.
- **On the mail box**, Caddy's logs drop paths, as `deploy/scaleway-dev/stack/Caddyfile` does. Inbox ids are in the paths, and an inbox id is a capability.
- ⚠ Approved by the maintainer as the counsel decision §8 owes. Receiving real mail is internet-facing: EECC registration and data protection for third-party senders apply from the first real message, so it was due **before M1b goes live**, not at M2.

**Backups.** The registry is backed up nightly, since losing it would let anyone re-claim
every address. The inbox queue is not. A restored queue would bring back mail that devices had
already drained and acked, which they then delete (§3.10). The cost of not backing it up is
bounded: losing the box loses mail not yet drained, usually minutes' worth, because devices
check every few minutes (D15).

**Steps.**

| Step | What | Exit |
|---|---|---|
| **M1b-0** | A spike on a throwaway VM: Postfix with `postscreen` and `smtpd_proxy_filter` to a stub that answers `250` without forwarding, configured as above | `fatrace` (or fanotify) over the whole filesystem shows no write of message bytes during a delivered, a refused, a timed-out and a cut-off session |
| **M1b-1** | Deploy the mail server: Dockerfile, `deploy/ovh-mail` over `deploy/ovh-host`, Caddy with path-free logs, a data volume, nightly registry backups with a restore test, rate limits on the anonymous read and ack | M1a's test edge delivers to it over the internet and a desktop drains it |
| **M1b-2** | `:mail-edge` (`servers/mail-edge`, JVM): the proxy-filter SMTP server, recipient checks, rspamd, sealing, the batch commit (a new mail-server route), the reply mapping above | over Postfix in a container: every reply above pinned by a test, a multi-recipient message delivered once to each, and a crash test showing no `250` followed by lost mail |
| **M1b-3** | The registry: the shared canonical form, local-part rules, reserved names, one address per account, tombstones on release and on closure; the app's dialog offers `@tenshu.me` only and words the new refusals | `RegistryRoutingTest`, the canonical form's tests and the app tests cover each rule; a released address cannot be claimed again |
| **M1b-4** | `deploy/ovh-mail-edge`: the box, the Additional IP and its reverse DNS, Postfix and rspamd configuration in the repo, the edge credential and DNS token from the secret store; `tenshu.me`'s DNS with the null MX | an SMTP session from outside reaches `postscreen`; TLS verified by an external checker; the box has no swap and writes no core |
| **M1b-5** | The live test (§9's exit): publish the MX and MTA-STS in testing | mail from Gmail, Outlook.com and a Proton account arrives on two devices; a message to an unknown address is refused in the session; killing the edge mid-`DATA` makes the sender retry, and nothing is lost |

M1b-0, M1b-1 and M1b-3 can run in parallel. M1b-2 needs M1b-0's answer, M1b-4 needs M1b-2, and
M1b-5 needs all of them.

**M1b-0 as built (2026-12-14).** The spike is `deploy/ovh-mail-edge/spike/`: the `main.cf` and
`master.cf` fragments, `stub.py` (the proxy filter, which reads `DATA` into memory and answers
`250`, refuses with `550`, hangs, or drops), `client.py`, and `run-spike.sh`, which reruns the
whole check and writes a report whose verdict is computed, not read off by hand. It ran twice:
first in a cloud container, then, after a review tightened the checks, end to end in a throwaway
VM (Ubuntu 24.04 server, kernel 6.8, root on ext4, so the spool was on disk, not tmpfs: any
spooling would have been a real disk write). The results below are the VM run's.
- **Postfix 3.8.6** (Ubuntu's `3.8.6-1ubuntu0.1`), configured as above: `postscreen` on 25 with
  its after-220 tests off and an empty `postscreen_access_list`, so loopback went through its
  tests; `smtpd_proxy_filter` with `smtpd_proxy_options` empty; `smtpd_proxy_timeout = 300s`;
  `notify_classes` empty; no TLS session cache; `maillog_file = /dev/stdout` through `postlogd`
  into a pipe. Spike-only: no chroot, a self-signed certificate, no DNSBL sites.
- **XFORWARD works with nothing set on Postfix's side:** the stub advertised it, and `smtpd` sent
  `NAME ADDR PORT HELO IDENT PROTO SOURCE` before every `MAIL`.
- **Measurement.** Three independent methods, each of which fails the run on its own:
  - ⭐ **`fatrace`** (fanotify) over every mount, write-type events only (modify, create, delete,
    move), so the greps' reads cannot fill its queue; about 10,600 events, no overflow reported;
  - **`strace -f`** on `postfix start-fg` and every child: opens for write, writes, renames, links,
    unlinks, mkdirs, truncates, with 64 KiB of each write's data, relative paths resolved;
  - **`grep`** for the session's marker over every file changed during it, and for every marker
    over every file after the run, on **every mounted filesystem** that can hold files (here `/`,
    `/boot`, `/boot/efi`, and the tmpfs mounts `/run`, `/run/lock`, `/run/user/…`, `/dev/shm`),
    leaving out only the trace output and the spike's own directory.

  The run fails if: a file holds a marker; a strace'd write to a file or to Postfix's log pipe
  carries one; Postfix's own log has a line with one; anything is written under a queue directory;
  a Postfix process writes any file outside the expected list below; or a session did not do what
  it was set up to do. That last check reads the logs: the stub's own reply text must reach the
  client, the stub must log the hang or the drop, and Postfix must log the timeout or the lost
  connection. Each of these checks was shown to fail on a planted fault before the run counted.
- **Results: every check passed in all nine sessions.** Each session carried its own marker in
  `Subject`, a header and the body; `postqueue -p` was empty after the run.
  - **delivered:** the stub's `250 … held in memory` reached the client; Postfix logged
    `NOQUEUE` and `proxy-accept`. Also over STARTTLS, and with a 20 MB message.
  - **refused:** the stub's `550 5.7.1` reached the client unchanged (`proxy-reject`).
  - **timed out:** ⚠ **`smtpd_proxy_timeout` was lowered to 10 s for this session only**, then put
    back to 300 s (a trap restores it if the script dies). The stub hung; Postfix logged `timeout
    talking to proxy` and answered `451 4.3.0 Error: queue file write error`.
  - **idle client:** the client sent half the message and went quiet; ⚠ **`smtpd_timeout` was
    lowered to 10 s for this session only**. Postfix logged `timeout after DATA` and answered
    `421 4.4.2 … Error: timeout exceeded`.
  - **cut off, by the client:** a reset after 32 KiB of `DATA`. Postfix logged `lost connection
    after DATA` and closed the proxy connection.
  - **cut off, by the stub:** Postfix logged `lost connection with proxy` and answered `451 4.3.0
    Error: queue file write error`.
  - **oversize:** a 30 MB message against `message_size_limit` (25 MiB): Postfix answered `552
    5.3.4 Error: message file too big`, which §3.10's reply mapping already wants.
  - ⚠ That `451` text says "queue file write error" though no queue file exists. It is Postfix's
    fixed wording for a failed proxy, and the right code (the sender retries); M1b-2 should not
    read anything into the text.
- **Expected writes, none of them message content** (the analyzer's allow list; fatrace and
  strace each saw them):
  - `/var/spool/postfix/pid/master.pid` and `/var/lib/postfix/master.lock`: `master`'s pid file
    and its lock against a second master, at start and stop.
  - `/var/spool/postfix/pid/pass.smtpd`: the lock `smtpd` processes take in turn to accept on
    the `pass` service; opened per process, holds no data.
  - `/var/lib/postfix/postscreen_cache.db`: `postscreen`'s cache of client IPs that passed its
    tests (an IP and timestamps per entry), the one §3.10 *Logging* bounds by
    `postscreen_cache_retention_time`.
  - `/var/lib/postfix/prng_exch`: `tlsmgr`'s random-seed exchange file, rewritten periodically
    with random bytes.
  - The `private/` and `public/` sockets, unlinked and recreated by `master` at start.
  - Creates in those files' directories, which fatrace reports against the directory.
- ⚠ **Postfix's log lines name both addresses** (`proxy-accept: … from=<…> to=<…>`,
  `proxy-reject: …`). They went only to the pipe here, and no marker, so no subject, appeared in
  them; the filter §3.10 *Logging* requires before anything reaches disk is needed for exactly
  these lines.
- **Not covered by the spike:** swap and core dumps (a box property, M1b-4's exit), a crash of
  `smtpd` itself, writes through `mmap` (invisible to fatrace and strace; only the grep sees them,
  and only in a file that survives; Postfix's one map-backed file here is the IP cache), and
  `postscreen`'s DNSBL path, which sees no message. The spool on tmpfs, as the real box has it, is
  covered by the every-mount grep, not by this run's layout. M1b-2 can rely on the answer: in this
  configuration (`smtpd_proxy_filter`, no `speed_adjust`), Postfix 3.8 wrote no message bytes in
  any of the outcomes above, so no setting had to be changed or traded.

**M1b-1 as built (2026-12-14).** The mail server's deployment, in `deploy/ovh-mail/` (runbook:
its `README.md`). ⚠⚠ **No box exists yet**: the Additional IP and `tenshu.me`'s DNS are still to
be ordered, so the step's exit, "M1a's test edge delivers to it over the internet and a desktop
drains it", is **not met**. What was proved instead is the whole deployment on one machine's
Docker (below).
- **The image.** `servers/mail-server/Dockerfile`, the relay's and commerce's shape: a `full`
  target that builds the fat jar in the image, and a `prebuilt` one that only copies it, which
  `deploy/build-mail-image.sh` assembles for amd64 on an arm Mac without emulation.
  - It runs as uid 10001, not root.
  - The JVM writes no core file (`-XX:-CreateCoredumpOnCrash`) and no heap dump: the heap holds ciphertext and the registry.
- **The box.** `deploy/ovh-mail` is `deploy/ovh-host` with `role = "mail"`: a `d2-2` in `GRA11`
  and a 50 GB data volume at `/mnt/mail_data`, sized for the queues (up to 1 GiB an inbox), not the registry.
  - The compose file (`stack/`) bind-mounts that volume as `/data` and fixes `DATABASE_URL` to `/data/mail.db`, so the in-memory store cannot be started by omission.
  - The mail container publishes no port: Caddy is the only way in.
  - Unlike the relay and commerce, nothing is copied from an older box: `install.sh` puts the stack, the scripts and the timers on it, and is also the redeploy.
  - It refuses a box with no data volume or no `deploy.env`, which it never writes.
  - ⚠ Caddy's hostname is `MAIL_HOST`. `MAIL_DOMAIN` is the server's: the domain addresses are claimed on (*M1b-3 as built*), passed through unset so it stays `tenshu.me`.
  - It reloads Caddy after `up`, since compose recreates no container for a changed bind-mounted Caddyfile.
  - The server is capped at 1 GB of memory (`MAIL_MEM_LIMIT`), the restore test's throwaway one at 512 MB, so neither can starve the other on a 4 GB box.
  - `mailnet` runs with IPv6 (a ULA /64), so an IPv6 client reaches Caddy as itself rather than through `docker-proxy` from the bridge gateway, and an AAAA record may follow once the box passes the checks there. Proved locally 2026-12-15: two IPv6 clients each got their own budget; with IPv6 off they shared one ([`server-logging.md`](../how-to/server-logging.md) *Client addresses over IPv6*).
- **Caddy, path-free.** Every route of this server carries an address or an inbox id in its path,
  both capabilities, so Caddy's access, error and default logs **delete the URI** outright, where
  the relay's rewrite known routes to templates.
  - ⚠⚠ The default logger (stdout, so `docker logs`) is filtered too. `reverse_proxy` logs a WARN carrying the whole request whenever a client drops a response half-way, which a phone losing signal mid-download does routinely.
  - Also dropped: every header (the edge credential and entitlement tokens are bearer secrets) and the source port.
  - No client address, full or cut (since 2026-12-15; the incident switch in [`server-logging.md`](../how-to/server-logging.md) is the one exception); logs are kept at most 7 days.
  - The server's own call log already names route templates only (§3.5).
  - `MailDeploymentFilesTest` pins this: all three `format filter`s delete the URI and the headers, no fourth `log` appears without one, and compose passes every variable `MailServerConfig` reads.
- **Rate limits on the anonymous routes.** Reading a mailbox or an inbox, fetching a chunk, and acking.
  - **Budgets:** 600 reads and 120 acks per client per minute by default (`READ_RATE_LIMIT_PER_MINUTE`, `ACK_RATE_LIMIT_PER_MINUTE`; `0` turns one off). Past them the answer is `429` with `Retry-After`.
  - **Where:** in the server, not Caddy, whose rate limiting is a plugin the stock image does not carry. They are the relay's size-bounded token buckets (`AnonymousRateLimits.kt`).
  - **Keying:** by the forwarded client address, an IPv6 address by its /64. The M0 mailbox and the M1 inbox share one read and one ack budget. The edge's own routes are not budgeted.
  - They bound load, not discovery: an id is 128 random bits.
  - ⚠ A drain the budget cuts off reports `offline` and resumes on the next poll, keeping what it wrote (`MailInboxDrain` acks a message it already holds). A full inbox, 1 GiB or 1,000 messages, therefore drains over several polls. So do several devices behind one NAT, which share a budget.
- **Backups: the registry, never the queues.** `backup-mail-registry.sh`, nightly at 03:57 UTC, to
  a bucket of its own from `deploy/ovh-project` (`mail_backup`, 30-day expiry, a key that can
  write and read it and delete nothing).
  1. In one read transaction on the live database, it creates every table and index in a new file, and copies the rows of every table but the queues (`mail_message`, `inbox_message`, `inbox_chunk`, `inbox_blob`).
  2. It copies `sqlite_sequence` too, and a real restore raises it (`deploy/ovh-mail/README.md`), so a restored server never reuses a sequence number, not even one given since the backup.
  3. It runs as the server's uid, so it can never leave a root-owned `-wal` or `-shm` the server then cannot open.
  4. It uploads with every kept table's row count as object metadata.

  The queue's ciphertext is never written anywhere, so the backup needs no free space the size of
  the queue, and holds none of it, not even in free pages.

  Every table that is not a queue is kept, so M1b-3's tombstones are backed up with no change.
  - ⚠ It refuses a database that is missing or not a mail server's.
  - ⚠ It refuses a registry under half the previous backup's rows, since a lost registry would let anyone claim every address again. A deliberate reset, or many accounts giving their addresses up at once, is exempted once, as on the relay.
  - ⚠ **A restore forgets what the registry took in since the backup** (up to a day): mail to an address registered since is refused for good, and anyone may claim it. Owed before launch: a backup often enough that the gap is minutes.
  - ⚠ The bucket holds addresses and inbox ids, which are read capabilities for the queue, so its key is as sensitive as the box.
- **The restore test.** `restore-test-mail-registry.sh`, nightly at 04:57 UTC, on the box:
  1. It downloads the newest backup, and fails if that is older than 36 hours, so a backup that stopped also pages.
  2. It checks `integrity_check`, the queues empty and the recorded row counts.
  3. It boots the box's own image on the file in a container with no network and an edge credential made up for the run.
  4. It asks for `/health`, and looks up a sampled address through `POST /registry/lookup`: the answer must name the inbox the file holds.

  It prints no address or inbox id.
- **The local proof.** `deploy/ovh-mail/local-proof.sh` runs the real compose file, Caddyfile,
  image and scripts on Docker.
  - **What it swaps:** `localhost` on Caddy's local CA for the domain, SeaweedFS's S3 gateway for the bucket, and an Ubuntu 24.04 container with the box's packages for the host.
  - ⚠ It changes one production setting, `DEV_MODE=true`, to register an address without a commerce token.

  **Result, 2026-12-14: all 32 checks pass** (arm64 Docker Desktop; `local-proof/report.txt` is
  git-ignored, the script reruns it). Among them:
  - the container answers `/health` through Caddy over TLS, and plain HTTP redirects;
  - M1a's test edge delivers a 400 KB message through Caddy with the edge credential; it lists, fetches, survives a restart of the server, and acks;
  - no plaintext of it is on the data volume;
  - the backup holds the registry row and no queued row, in 57 KB;
  - the restore test restores it and resolves the address through the restored server, and fails (`integrity_check`) when a newer corrupt object is planted;
  - at budgets lowered to 30 reads and 10 acks a minute, the 31st read and the 11th ack answer `429` with `Retry-After`, while the edge's stage still answers `204`;
  - Caddy's 71 access lines hold no URI, and no log holds an inbox id, the address, the key id or the edge credential.

  After the review fixes (the backup's one-transaction copy, the filtered default logger, the
  memory caps) it was rerun on 2026-12-14 and passed again, with 76 access lines. Its new check
  that Caddy's stdout holds no URI after a dropped download then saw no abort at all: through
  Docker Desktop's port forwarding the 400 KB chunk fits in buffers. The trigger now runs inside
  the stack's network with a 2 KB receive buffer, and a further check fails unless an abort was
  logged. Run 2026-12-15 on the tree merged with master: with the default logger's filter
  removed, the dropped download's WARN put an inbox id into Caddy's stdout and the run failed on
  it; with the filter, **all 34 checks pass**.

  ⚠⚠ The first run read the live database from the Mac's `sqlite3` while the server held it in
  Docker's VM. WAL's shared memory is not coherent across that boundary, and the server's next
  commits failed with I/O errors. The proof now reads the live file only from a container on the
  server's kernel. The box's backup does the same: same kernel, same ext4.
- **Not done here:** M1b-1's own exit, which needs the box (above); the box's first backup and
  restore test by hand, which `install.sh` prints; CORS for web clients, which nothing needs yet.

**M1b-3 as built (2026-12-14).** The registry rules above, on the mail server, the device and the
app. Nothing is deployed.
- **One canonical form: `canonicalMailAddress`** (`:mail-service-common`, `MailAddressRules.kt`).
  It takes `MailOwnAddresses.normalize`'s form (the one syntax rule, which the server's own
  `normalizeRegistryAddress` duplicated and is gone) and folds the local part as planned. The
  registry keys every row by it, and every route (claim, release, lookup) canonicalises first, so
  `ana.b+news@` reaches `anab@`'s row. The mail server now depends on `:mail-service-common` for
  this alone.
  - ⚠ The canonical form is the registry's, never a way to compare foreign addresses: at another
    provider `ana.b` and `anab` can be two people, so the user's own addresses (§3.9) stay compared
    as written. A device therefore recognises `ana.b+news@` as its own only once the edge seals
    the registered address beside `RCPT TO` (M1b-2 seals it; reading it on the device is owed).
- **The claim rules: `MailAddressRules.claimRefusal`**, the same function on the server and in the
  app. The length counts the folded name too, so `a.b` (which would hold `ab`) is too short. The
  reserved list is checked on the folded name; the server adds `RESERVED_ADDRESS_NAMES`
  (comma-separated, folded on load) without a code change.
- **The claimable domain is `MAIL_DOMAIN`:** `tenshu.me` by default, `tenshu.example` in
  `DEV_MODE`. The local stack runs without `DEV_MODE`, so `scripts/local-commerce-stack.sh` sets
  `MAIL_DOMAIN=tenshu.example`; no test claims a name on the real domain.
- **`POST /registry` answers** 204; 400 `address_not_allowed` (domain or rules); 422
  `address_reserved`; 409 `address_taken` (held, or tombstoned); 409 `address_limit` (one per
  account, and the answer names it); 409 `address_yearly_limit`. `RestMailInboxClient` maps them to new `MailRelayException.Kind`s and
  `RegisterMailAddress` to new outcomes, `limit` (with the held address behind a colon),
  `yearly-limit`, `reserved` and `not-allowed`. ⚠ New string values
  of an existing answer, not a reshape: an older app maps an unknown outcome to its generic
  failure. No realm row or schema shape changed, so no version bump (House Rule 9).
- **Tombstones:** `inbox_address_tombstone` (migration 4), the canonical form alone, no account
  and no time until migration 6 (*The address rules, per account*). Release and closure delete the
  row and write the tombstone in one transaction. A claim of a tombstoned address answers `taken`,
  but for the account that gave it up, and the edge's lookup finds nothing. ⚠ M1a's rows were keyed lower-cased only; a row whose key is not
  canonical can no longer be looked up. No mail server is deployed, so no such row exists outside
  a local database.
- **Account closure:** `POST /registry/closure` takes a closure record commerce signs for the mail
  server, verified strictly against the issuer key the server already holds (`ClosureAuth`, no `iat`
  leeway, as the relay). The record names the account by its `MailAccountKey`, which is the key the
  account registered under (`SenderAuth.requireAccount`), so no new secret and no account id reach
  the mail server. Commerce re-posts one per closed account every sweep to `MAIL_CLOSURE_URL`
  (`AccountClosureMinter.mintForMailServer`, `AccountClosureDelivery.toMailServer`); the route is
  idempotent.
  - ⚠⚠ **Contested closures included.** The relay's own records skip a closed account whose
    `ownerId` an open account is also bound to (the realm is still in use), and anyone can bind an
    open account to any `ownerId`. The registry keys by the account, not by the realm, so
    the mail sweep mints for every closed account, whatever `ACCOUNT_CLOSURE_CONTESTED_MINT` says.
  - ⚠⚠ That is safe only because each mail record carries its own scope,
    `AccountClosureScope.MAIL_ADDRESS`: the relay treats a scope it does not act on as a record that
    erases nothing (`AccountClosureReclaimer`), and the mail server takes no other scope, so no record
    minted for one server acts on the other.
  - ⚠⚠ Closure tombstones at once, not after the grace window, and reopening does not bring the
    address back by itself: the user registers it again, within 30 days. A record posted after a
    reopen (it lives the token TTL) tombstones it again.
  - ⚠ Owed to deploy (M1b-1 and the commerce box): `MAIL_CLOSURE_URL` in commerce's `deploy.env`,
    pointing at the mail box's `/registry/closure`. Unset, a closed account's address stays
    registered and its mail is accepted and expires unread.
- **A holder keeps its address when the rules change.** The claim rules gate new claims only: the
  account holding an address re-registers it under a new key (key rotation) even after the reserved
  list grew or the domain changed.
  - ⚠ The Android and desktop dialog checks a typed name against the app's own reserved list and offers
    one domain. Reserving a name someone holds, or changing the domain, would keep a holder that started
    fresh from typing its address there: let the dialog pass the held address first.
- **A rotation skips what the account does not hold.** `RotateMailInboxKey` sends `heldOnly`, which
  the registry answers with `address_taken` for any other address, and leaves it (outcome
  `some-taken`); read as offline it would stall the rotation at it for good
  (`MailInboxKeyRotationTest` `anAddressTheAccountDoesNotHold_isLeft_andTheRestRotate`; threat model
  T-ML-15).
- **The app:** the *Receive internet mail* dialog takes a name, shows `@tenshu.me` beside it, and
  says what the rules refuse as the name is typed, with *Register* off until it passes. Each of the
  registry's answers has its own sentence, and *Remove* says the user can take the address back for
  30 days, and nobody can after that. The domain is `MailRepository.receivingDomain`:
  `tenshu.me`, or `TENSHU_MAIL_DOMAIN` on the desktop shell for the local stack.
- ⚠ **A release tombstones a name, and the account may then claim another.** An account gets 30
  claims at once and then one more every 48 minutes (`CLAIMS_PER_ACCOUNT_PER_DAY`, `429`), whatever
  the answers, so it cannot ask for name after name to learn which are held. The holder pointing its
  address at a new key is not one. How many names it can use up is the yearly number, below.
- Pinned by `MailAddressRulesTest` (one test per rule), `RegistryRoutingTest` (every answer, the
  SQLite and the memory registry, closure records valid and not), `MailInboxEndToEndTest`
  (the refusals through the real client), `MailInboxKeyTest`, `MailReceivingAddressTest`,
  `MailScreenTest` (the dialog: the domain, the typed rules, each refusal, the removal wording) and
  `AccountClosureWiringTest` (every closed account, contested included, mail-scoped, reaches the mail server) and `AccountClosureReclaimerTest` (a mail-scoped record erases nothing at the relay). Threat model: surface
  #21 and T-ML-12, amended.

**The address rules, per account (decided by the maintainer and built 2026-12-15).** Two rules, and
the account key both need.
- **A released address can be taken back for 30 days**, by the account that released it or closed,
  by registering it again. Nobody else can register it, then or ever, and after the 30 days neither
  can that account. Someone who removed the wrong address is not locked out of every service that
  knows it, nor is someone whose account was reopened.
  - ⚠ Only the operator reopens an account. Whoever deletes theirs and signs up again with the same
    email has a new account, and the old address is nobody's.
  - The tombstone holds the account key and the time (migration 6) until the 30 days are over; the
    hourly sweep (`AddressRegistry.sweep`) then clears both, so nothing says whose it was. The rule
    reads the time itself: a late sweep changes no answer. A closure posted again changes no time.
  - ⚠ Taking one back is a claim: one address per account still holds, and a name reserved since
    is refused.
  - ⚠⚠ A key rotation takes nothing back (`heldOnly`). It registers the addresses the device has
    listed, and one that has not synced another device's *Remove* would otherwise bring the address
    back: receiving mail, and after the sync on nobody's list.
- **An account that asks for a second address is told which it has.** The receiving list belongs to a
  realm, the address to the account: after starting fresh the list is empty, and the address still
  names the old realm's inbox. So `address_limit` names the held address, before any answer about the
  asked one, and the app shows it and says to register it on this device.
  - ⚠⚠ The device never moves it on its own. It may not have synced the newest inbox key, and would
    undo a rotation; and the account may still be in use in the other realm.
  - ⚠ Until the user asks for an address, or after a name the rules refuse, nothing tells them. Mail goes
    to the old inbox meanwhile.
  - The same way out serves a user whose address was exchanged for another with a stolen token.
  - ⚠ `/registry/release` answers 204 for an address the account does not hold, so a second account
    signed in on the same realm can take the first one's off the list while its mail still arrives.
- **Three new addresses a year** (`MAX_NEW_ADDRESSES_PER_YEAR`, any 365 days; `0` is no limit): every
  new address uses up a name for good. Past it a claim answers 409 `address_yearly_limit`, and the
  app says one given up in the last 30 days can still be taken back, which is not a new one. The
  ledger, `address_claim`, holds the account key and the time, never the name, and drops a row after
  the year.
- ⚠⚠ **The account key is `MailAccountKey.of(accountId)`**, `sha256` of the account id in a domain of
  its own, not the witness: `AccountOwnerWitness` changes when an account starts fresh on a new
  `ownerId`, which gave it a second address, a new budget, and a first address no closure named.
  - It is the claim `mail` in the entitlement token, and ⚠⚠ **only in a token asked for with
    `purpose: "mail_address"`** (`POST /commerce/entitlement/token`). The relay sees the ordinary
    token, and a value that stays the same across an account's realms would let it link them.
  - The device fetches that token for each call (`MailAddressTokenProvider`), so it names the account
    signed in now, and shows it to `/registry` and `/registry/release` alone. It lives ten minutes
    (`EntitlementTokenMinter.MAIL_ADDRESS_TOKEN_SEC`), not the days of an ordinary one. Both refuse any other token: 403
    `entitlement_names_no_account`. Sending mail still carries the ordinary token and is counted by
    witness.
  - The mail closure record carries the same key.
  - ⚠ Commerce before clients: an older commerce service answers the purpose with 400, and the app
    then says the mail server cannot be reached, as it does whenever commerce cannot. Not signed in is
    a missing or refused session, or an account that now belongs to another realm. Ordinary requests send no `purpose`, so they work with
    either.
- No registry is deployed, so no row under an old key exists outside a local database.
- Pinned by `RegistryRoutingTest` (the rules on both registries, the 30 days, the year, start fresh,
  the sweep, a reopened database), `TokenRoutingTest.onlyATokenForTheAddressRegistryNamesTheAccount`,
  `EntitlementTokenClientTest`, `MailWiringTest` (one token names the account, on every platform, used
  once), `MailProxyWiringTest` (which route carries which token), `MailInboxEndToEndTest` (start fresh,
  and a rotation after a removal, through the real server), `MailInboxKeyTest`, `MailInboxKeyRotationTest` and `MailReceivingAddressTest`. Threat model: T-ML-12, surface #21, A29.

**M1b-2 as built (2026-12-15).** `:mail-edge` (`servers/mail-edge`, JVM, a fat jar
`mail-edge-all.jar`) and the mail server's batch commit. Tested over Postfix 3.8.6 and rspamd
3.8.1 in containers on one machine; no edge box exists yet (M1b-4).
- **Where it sits.** Postfix's `smtpd_proxy_filter` (the spike's `master.cf`) opens one
  connection per SMTP session to the edge on `127.0.0.1:10025` and relays the client's commands,
  with `XFORWARD` giving the real client's address and HELO name. The edge answers each one and
  Postfix passes its `RCPT` and end-of-`DATA` replies to the client verbatim. One thread per
  session, at most `MAX_SESSIONS` (200; past it `421 4.3.2`), and at most
  `MAX_CONCURRENT_DELIVERIES` (8) messages being checked and sealed at once.
- **Memory is bounded across sessions** (`MessageMemory.kt`). Every session charges the message it
  reads to one budget, `MESSAGE_MEMORY_BYTES` (256 MiB), in blocks of 64 KiB as it fills them; past it the
  message is read to its end, dropped and answered `452 4.3.1`. ⚠⚠ What is charged is what is held: a line
  kept as an object of its own costs far more than its length, and a message of empty lines would then take
  many times its charge. A session that ends in any way, a timeout included, gives its charge back. A `DATA` line is read in pieces of 64 KiB,
  so a line with no end grows nothing past the size limit, and the `From` check decodes only the
  header section, under the delivery permit. ⚠⚠ The heap is sized from it: `-Xmx` at least
  `2 × MESSAGE_MEMORY_BYTES + (3 × MAX_CONCURRENT_DELIVERIES + 8) × 25 MiB + 256 KiB × MAX_SESSIONS`, about 1.4 GiB at the
  defaults (M1b-4 sets it on the box).
- **The order of a delivery** (`Delivery.kt`):
  1. `RCPT`: the domain (`MAIL_DOMAIN`; a bare `postmaster` is `postmaster@` it), the recipient
     cap (100, RFC 5321's minimum), `canonicalMailAddress`, a registry lookup with the edge
     credential, and the flood cap (below). A second `RCPT` for an address already accepted under
     the same canonical form is answered `250` and gets no second copy. An address whose registered key nothing
     can be sealed to is deferred by itself (`451`); ⚠⚠ found while sealing it would hold up the message for
     everyone else it names. The registry refuses such a key (`isUsableInboxKey`). Only the registry's own `404`
     means unknown: any other server's is a `451`.
  2. `DATA` is read into memory, dot-unstuffed, never to disk. Past the size limit
     (`MAX_INBOX_MESSAGE_BYTES`, 25 MiB) the rest is read and dropped, then refused.
  3. The `From` check (`FromHeaderCheck`): more than one `From` header, or more than one mailbox in its list (quotes,
     comments, angle addresses and groups parsed), is refused. ⚠⚠ Nothing else is: a `From` that is not plainly
     one mailbox (two addresses with no comma, words after the address, an unclosed comment, a group, a name with
     an unquoted comma, nobody at all) is delivered with no DMARC pass, however rspamd read it, because real mail is
     often sloppy and a bounce's `From` may hold no address. ⚠ A pass given for another
     domain than the sender a device shows (`MailMime`'s reading, which is the device's) is sealed as a `fail`, so
     the header that took it earns the warning the bare forgery would; a bare CR that ends a line for rspamd alone comes out so. Then the attachment check: more than a device takes in
     (100) is refused, since a device would leave the message on the server until it expires. It counts
     the parts and decodes none: decoding a crafted message takes twenty times its size.
  4. rspamd's `/checkv2`, with the client's address, HELO, hostname, `MAIL FROM` and every
     recipient as headers. Its action decides (`reject` refuses, `soft reject` is a `451`,
     `add header` and `rewrite subject` mark the message as spam for the device, `no action` and
     `greylist` pass, a reply with no action or score is a `451`), and its symbols give the SPF, DKIM, DMARC and ARC verdicts the header carries, with the domain a DMARC pass is for.
  5. Per recipient: `sealInboxDelivery` to that recipient's inbox key, the chunks staged, then
     **one `POST /inbox/batch`** for all of them. `250 2.0.0 Ok: delivered` only when it answers
     committed. ⚠⚠ Every other way out drops what it staged (`DELETE /inbox/{id}/stage/{stage}`,
     best effort within 2 s): staged bytes count against the inbox's cap, and the sender's retry is
     a new session with new stage ids, so stages left behind by refused deliveries would fill a
     recipient's cap and refuse its real mail. A refused batch also drops every item's stage on the
     server, in its own transaction, and an inbox already at `MAX_INBOX_MESSAGES` or `MAX_INBOX_MIB`
     refuses staging, so a message that cannot be committed is not staged whole unless another delivery runs beside it.
  Steps 4 and 5 run under one deadline (`DELIVERY_DEADLINE_MS`, 240 s, under Postfix's 300 s proxy
  timeout), so a hung rspamd or mail server becomes a `451`, never Postfix's own timeout.
- **The batch commit** (`InboxBatchRouting.kt`, `InboxStore.commitBatch`). Edge credential only.
  The body lists, per recipient, the canonical address, inbox id, key id, stage id, sealed header
  and chunk count (at most 100 items, no inbox and stage twice). One SQLite transaction checks every
  item's chunks are staged, counts each inbox's queue **with the batch's own items** against
  `MAX_INBOX_MESSAGES` and `MAX_INBOX_MIB`, and re-reads every address's registry row: it must still name the same
  inbox id and key id. Then it queues every header, or, on any refusal, none: `409 chunks_missing`,
  `409 registry_changed` (a release or a rotation between `RCPT` and end of `DATA`) or `429
  inbox_full`. No migration: it writes the rows the single commit writes.
- **The registered address is sealed.** `InboxHeader` and `InboxEnvelope` gain `registered`, the
  canonical address the edge looked up, beside `RCPT TO` as written. An older reader drops the
  field, so `INBOX_HEADER_VERSION` stays 1. ⚠ **Owed:** the device does not read it yet, so
  `ana.b+news@` is still not recognised as the user's own (*M1b-3 as built*).
- **The replies, as pinned** (`SmtpReply.kt`; `SmtpReplyMappingTest`, and over Postfix
  `PostfixContainerTest`). The six refusals are the only `5xx` the edge answers about a message
  or a recipient:

  | Case | Reply | Who answers |
  |---|---|---|
  | unknown or tombstoned recipient | `550 5.1.1 Recipient address rejected: user unknown` | edge, at `RCPT` |
  | another domain | `554 5.7.1 <…>: Relay access denied` (Postfix); `550 5.7.1` if one reaches the edge | Postfix, before the edge |
  | over the size limit | `552 5.3.4 Message size exceeds fixed limit` | Postfix at `MAIL ... SIZE=` and in `DATA`; the edge for a message under Postfix's limit and over its own |
  | rspamd `reject` | `550 5.7.1 Message refused as spam` | edge, end of `DATA` |
  | more than one `From` | `550 5.7.1 Message refused: it must have exactly one From address` | edge, end of `DATA` |
  | a sender outside ASCII (`SMTPUTF8` is not offered) | `501 5.1.7 Bad sender address syntax` | edge, at `MAIL`; the client hears it at `RCPT`, where Postfix first asks the edge |
  | more than 100 attachments | `552 5.3.4 Message refused: too many attachments` | edge, end of `DATA` |
  | mail server or registry unreachable, rspamd unreachable, registry changed, deadline passed | `451 4.3.0 Temporary failure, try again later` | edge |
  | rspamd `soft reject` | `451 4.7.1 Try again later` | edge |
  | flood cap | `451 4.7.1 Too much mail for this recipient, try again later` | edge, at `RCPT` |
  | inbox full (at staging or the batch) | `452 4.2.2 Mailbox full, try again later` | edge |
  | the edge's message memory full (`MESSAGE_MEMORY_BYTES`) | `452 4.3.1 Insufficient system storage, try again later` | edge, end of `DATA` |
  | more than 100 recipients | `452 4.5.3 Too many recipients` | edge, at `RCPT` |
  | the edge gone mid-session | `451 4.3.0 Error: queue file write error` | Postfix |

  Protocol errors keep their usual codes (`503`, `501`, `500`, `502` for `VRFY`, `EXPN`, `BDAT`,
  `STARTTLS` and `AUTH`, which Postfix handles or never forwards; `554 5.5.1` for `DATA` with no
  recipient). A session idle past `IDLE_TIMEOUT_MS` gets `421 4.4.2`.
- **The flood cap** (`FloodCap.kt`; threat model T-ML-16): per client network (an IPv4 /24, an IPv6
  /48) and inbox id, at most `FLOOD_CAP_PER_HOUR` (200) messages and `FLOOD_CAP_MIB_PER_HOUR` (256) of
  them. `RCPT` holds a place and refuses what the declared `SIZE` would take past the bytes; the message's
  real size is counted once it was read, for all recipients or none. The end of the transaction settles both,
  counted when committed, or against the inbox the server called full and that one alone, so parallel sessions from one
  network cannot all pass the check before any of them is counted. In memory, never logged, forgotten on restart. ⚠ Not per sending domain, as the plan
  said: `MAIL FROM` is the sender's claim, and a cap on it would let anyone block a domain's mail to
  a user.
- **Logging** (`EdgeLog.kt`): one line per transaction and per recipient, `client=<ip>
  outcome=<code>`, and the exception's class name on an unexpected failure. Nothing else from the
  edge's code; `logback.xml`'s pattern also masks any address (to `***@domain`) and any 32-hex run
  (an inbox or delivery id) a library might print.
- ⚠ **rspamd over HTTP/1.1 only.** The JDK's client offers an `h2c` upgrade by default, and
  rspamd then reads an empty body and rejects every message (`COMPLETELY_EMPTY`): the first
  container run lost four tests to it. `RspamdClient` pins HTTP/1.1 and sends each recipient as
  its own `Rcpt` header (Ktor's client folds repeated headers into one, which rspamd reads as one
  address). The test rspamd in the JVM tests refuses an empty body or an `Upgrade` header, so
  removing the pin fails six end-to-end tests.
- **Tests.** `./gradlew :mail-edge:test`: `SmtpReplyMappingTest` (29, each reply against fakes),
  `MailEdgeEndToEndTest` (9, the real mail server module and SQLite on a port, a fake rspamd,
  multi-recipient delivered once to each and drained and opened), `MailEdgeCrashTest` (5: the edge
  as a child JVM killed with `SIGKILL` mid-`DATA`, during rspamd, during staging and after the
  commit before its reply, plus a control; none gives a `250` and loses mail, the last gives a
  duplicate on retry), `FromHeaderCheckTest` (5), `RspamdReplyTest` (5), `EdgeLoggingTest` (2: no
  address, subject, message id or inbox id in any captured line). `./gradlew :mail-server:test`
  adds `InboxBatchRoutingTest` (4 on each backend) and four batch tests in `SqliteInboxStoreTest`.
  Making the edge answer `250` before committing fails four of the five crash tests.
- **Over Postfix in a container** (`servers/mail-edge/postfix-test/run.sh`; needs Docker, about
  five minutes): one image with Postfix (the spike's `main.cf` and `master.cf`), rspamd and the edge,
  and one with the mail server on SQLite. `PostfixContainerTest` (14) sends through Postfix's port
  25: a message to three recipients delivered once to each, unknown recipient, relay, size declared
  and undeclared, two `From`s, GTUBE through the real rspamd, the recipient cap, a full inbox,
  rspamd killed, the mail server stopped, and the edge killed mid-`DATA` (Postfix answers `451`,
  the retry is delivered once), a DMARC pass and the headers that forge one (rspamd answers from the records
  in `rspamd-local.d/options.inc`), and a second message smuggled behind `LF.CRLF`. The script then greps every file on the edge box for the messages'
  marker (none; a planted file proves the grep finds one), checks no log line holds it, that the
  edge's lines hold no address, and that Postfix's queue is empty. Run on 2026-12-17: 14 of 14,
  verdict PASS.
- **Found for M1b-4** (none built here):
  - `smtpd_relay_restrictions = reject_unauth_destination`: Postfix's default answers another
    domain with `454`, a temporary failure, so a sender would retry for days.
  - The spike's `main.cf` settings the box must keep: `smtpd_forbid_bare_newline = normalize` (⚠⚠ off by default
    in 3.8: a provider that passes `LF.CRLF` on lets its user send a second message, with any sender there,
    inside the first, past SPF and DMARC), `smtpd_forbid_unauth_pipelining = yes` and `smtputf8_enable = no`.
  - `MAIL_SERVER_URL` must be `https` unless it is a loopback address, or the edge does not start: its credential
    goes with every request. `DEV_MODE` lifts that, for tests.
  - Postfix's `message_size_limit` must sit above the edge's limit plus Postfix's own `Received:`
    line, or a message near 25 MiB gets Postfix's refusal instead of the edge's (either is `552`).
  - rspamd's default log writes each message's `Message-ID` and addresses to
    `/var/log/rspamd/rspamd.log`; the keep-nothing configuration must include its logging.
  - Postfix's lines name both addresses, and its `RCPT` refusals quote the address: the log filter
    the plan describes is still owed.
  - TLS: the container test runs with `smtpd_tls_security_level = none`.
  - `abuse@` and `postmaster@` reach the operator only once an operator inbox is registered for
    them, and the reserved-name rule refuses that claim: an operator path into the registry is owed.
  - SPF, DKIM and DMARC were not checked against real DNS: rspamd's SPF and DMARC run over made-up records, and
    DKIM only as the mapping of its symbols (`RspamdReplyTest`).

**Threat-model amendment (House Rule 2), with M1b-2 and M1b-4:** (M1b-2's part is in, 2026-12-15:
A53, T-ML-16 for flooding, surface #21 for the edge and the batch commit, T-ML-12 re-rated, T-ML-13
and T-ML-14 amended. The edge box's own parts, its public port, `postscreen`, what it keeps at
rest, and the DNS token, come with M1b-4.)
- **A new asset A53: the edge's plaintext**, in memory during a session. It covers:
  - the edge credential and DNS token on the edge box;
  - what the edge box keeps at rest, which is IP counters in Redis, `postscreen`'s IP cache and filtered logs, and nothing else.

  (§4's sketch named this asset "A47", which the document text index already holds.)
- **T-ML-12, re-rated:** the mail box can swap an address's key, so it reads future mail as
  surely as the edge does (above).
- **T-ML-13 and surface #21, amended:**
  - the edge's public port;
  - the mail server's public front;
  - recipient checks at `RCPT` tell a prober which addresses exist, as every mail host's do, bounded by `postscreen` and rate limits.
- **New threats:**
  - inbox flooding from the internet: `MAX_INBOX_MESSAGES` would let a sender fill an inbox until real senders give up after their retry window, so the edge caps what one sending IP or domain may queue per inbox;
  - spoofing `tenshu.me` before M2 (answered by `-all` and `p=reject`);
  - lookalike claims (answered by the canonical form);
  - reissue of an address (answered by tombstones);
  - lawful intercept at the edge, which reaches live mail from an order onward and nothing stored (§4).

**Decided by the maintainer, 2026-12-14:** `tenshu.me`'s DNS is on Cloudflare, in
`deploy/cloudflare-dns`, and the logging policy above is approved as written.

**What to order.** The edge is a Public Cloud instance in the existing project, in `GRA11` beside
the relay. It is a `d2-4` (4 GB): Postfix, rspamd, Redis and a JVM, with no swap to fall back on.
Terraform creates it, as it does the other boxes. What is ordered by hand is the **Additional IP**,
in the same region, attached to the project. It is what survives a rebuilt instance, and what a
sender's reputation would attach to. Reverse DNS for it is set to `mx.tenshu.me` once the `A`
record exists. ⚠ Public Cloud blocks **outbound** port 25, which M1b does not need: inbound is
open, and M2 sends through a smarthost on its submission port (§5.1). Own sending IPs (M5) would
need that block lifted, or another product.

**Known limits.**
- A sender that retries after a lost `250` (the edge crashed between commit and reply) delivers
  twice. Each copy has its own delivery id, so the device shows both. This is the right side to
  fail on (§3.2). A device could later fold two copies whose bytes hash alike.
- Mail queued but not yet drained is lost with the mail box, since the queue has no backup.
- One recipient whose inbox is full defers the whole message for every recipient, since `DATA` has
  one reply. A recipient whose devices stay offline for days delays the others' copy until the
  sender gives up. The fix is to answer fullness at `RCPT`, from the registry lookup; not built.
- An edge that crashes between staging and commit leaves its stages to the mail server's sweep
  (`STAGE_TTL_MS`, a day).

### 3.11 Accounts at other providers (proposed 2026-12-13)

The user adds an existing Gmail, Outlook.com, Microsoft 365, Exchange or Proton account, and its
mail appears in Mail beside the Tenshu address's, as in Thunderbird or Apple Mail. Asked for by
the maintainer, 2026-12-13; nothing here is decided or built.

**What it changes elsewhere: little.** Receiving stays one path: raw bytes, a source piece,
`MailMime`, rows (§3.10 *Draining*). An account at another provider is one more thing that
brings bytes. The hard part is not the login.

#### Two-way, not a hand-off

The Tenshu inbox is a hand-off: fetch, save, ack, and the server forgets (§3.10). An account at
another provider stays in use there, in its web mail and its phone app, so **that provider's
server is the truth for that account's mail**, and Mail keeps a mirror in the realm:

- Read state, stars, moves, deletes and labels go **both ways**, with conflicts. Most of an IMAP
  client's code is this, not the protocol.
- Each message row carries **where it lives**: the account, the folder, and the server's id for
  it. On IMAP that is `UIDVALIDITY` and `UID`, which a move changes (`MOVE` and `UIDPLUS` report
  the new one); Gmail's `X-GM-MSGID` stays the same across its labels.
- ⚠⚠ **Keyed by the server's id**, never by `Message-ID` (the sender's claim, §3.6 *Toward
  parity* item 2) and never by the bytes alone: the same message in two folders is two places
  of one message on Gmail and two messages elsewhere.
- Changes are fetched with `CONDSTORE`/`QRESYNC` where the server has them, and pushed with
  `IDLE` while a device is up; elsewhere by polling.
- Gmail's labels map onto our labels (§3.6 *Labels, starred and user folders*), Gmail-style
  (`X-GM-LABELS`); other servers' folders onto user folders. The Spam folder (D14) maps to the
  account's own.
- ⚠ A deletion in Mail deletes at the provider (its Trash, as its own app would). Removing an
  account keeps the mail already in the realm, in Archive, unless the user also asks to delete
  it: it is the user's mail, and the realm is where it is durable (D16, decided).
- The mirror is durable realm content, so it counts against storage (D3).

#### On the user's devices, never on our servers

⚠⚠ **No Tenshu server ever logs in to another provider.** A server fetching the user's Gmail
would hold their credentials and read their mail in plaintext, which is exactly what this
platform's servers never do (House Rule 1, §4).

- **The login stays on the device that was given it** (proposed), in that device's secret
  store, not in the realm: a leaked refresh token opens the whole mailbox. The mail that device
  fetches reaches every other device through the realm, so one signed-in device is enough.
- **Sending from a device without the login** goes through the outbox as in §3.7: the row
  syncs, and a device holding the login sends it. With none online, it waits, and the composer
  says so.
- **One device syncs an account at a time**, by a lease in the realm (the device and a
  heartbeat), so two devices do not race the same writes. A lapsed lease passes to the next
  signed-in device.
- Logging in on more devices, or syncing the login through the realm for convenience, is a
  later choice and a threat-model amendment (a new asset: another provider's credential).

#### The providers

| Provider | Protocol | Login | What it asks of us |
|---|---|---|---|
| Outlook.com, Microsoft 365 | IMAP and SMTP | OAuth only: Microsoft turned basic authentication off | An app registration in Microsoft's identity platform, free. A work account may need its administrator's consent. |
| Exchange on premises | IMAP and SMTP where the administrator enabled them | Password or the organisation's OAuth | IMAP first. EWS or ActiveSync only on demand: Microsoft retired EWS for its cloud service, so it is on-premises only. |
| Gmail | IMAP and SMTP with Gmail's extensions, or the Gmail API | OAuth | ⚠⚠ Google classes full mail access as a **restricted scope**: a public app needs Google's verification and a **paid security assessment every year** (CASA). **Not for now (D17)**: the assessment costs more than Gmail is worth to us yet. Instead, Gmail is added as a generic IMAP account with an **app password** (below). |
| Proton | No IMAP for other apps, no supported API | Through **Proton Mail Bridge** | Bridge is Proton's desktop app, on paid plans: it serves IMAP and SMTP on `localhost`, so Proton is a generic IMAP account on desktop. ⚠ None on phones: only Proton's private API reaches it there, unsupported and a risk of locked accounts. Proton's encryption is OpenPGP, but its keys are reached only through that API, so M2b (§12.2) does not open it. |
| Any other IMAP server (Fastmail, a company's, iCloud with an app password) | IMAP and SMTP | Password or app password | Nothing beyond the generic client. |

**Gmail with an app password (D17).** An app password is a 16-character password Google makes
for one app; the user creates it in their Google account's security settings and enters it in
place of their real password, and Mail signs in with plain IMAP and SMTP. It costs us nothing:
no Google sign-in, review or assessment. Allowed, not promoted: the generic IMAP account
accepts Gmail with one, keeps Gmail's extensions (§3.11 *Two-way*), and Mail says how to make
one.
- ⚠ The user needs 2-Step Verification on. An account whose administrator turned app
  passwords off, or one in Google's Advanced Protection Program, has none: Mail says so rather
  than failing on a login error.
- ⚠ Google calls it less secure, hides the setting, and may remove it. A Google password change
  revokes it, so a refused login asks for a new one rather than retrying.
- ⚠ It opens the whole mailbox, like any IMAP password: it stays on the device (above).

#### What it gives, and what it does not

- **Sending to the internet without M2.** Mail from these accounts leaves through the
  provider's own servers, so it needs none of M2's smarthost, reputation or paid stream (§5,
  §6). It could come before M2.
- ⚠ **Not end-to-end.** The provider stores and reads this mail as before. Mail must say so on
  such an account, and never show it as protected the way Tenshu-to-Tenshu mail is (§4).

#### Order, if built

1. The generic IMAP and SMTP client on desktop, with the two-way mirror above: that is most of
   the work, and it covers other IMAP servers, Exchange with IMAP, and Proton through Bridge.
2. Microsoft's OAuth (Outlook.com, Microsoft 365).
3. Gmail with an app password, early, as a generic IMAP account; Gmail's OAuth only if D17 is reopened.
4. Phones, once the phone apps exist (§9): the same client, with polling where the system
   allows a background run.

#### Adding the accounts people have, free first (planned 2026-12-27)

The maintainer asked for the common providers to be supported at no cost where possible, and for a
note of where paying would make sense later. This is that plan; nothing in it is built yet.

**What Gmail's Android app does** (looked at 2026-12-27). *Add another account* opens *Set up
email*, a list: Google, *Outlook, Hotmail and Live*, Yahoo, *Exchange and Office 365*, Other.
The first four open the provider's own sign-in page inside the app (OAuth): no server settings,
no password typed into Gmail. *Other* asks for the address, guesses the rest, and offers *Manual
setup*. Mail's add-account screen should have the same shape: **pick the provider first**, and
let each provider's row lead to the way of signing in that provider accepts.

**What each way of signing in costs us.**

| Provider | Way in | Cost to us | What the user does |
|---|---|---|---|
| iCloud | App-specific password | Free | Makes one at appleid.apple.com; 2FA is always on |
| Yahoo, AOL | App password | Free | Makes one under *Account security* |
| Gmail | App password (D17) | Free | Needs 2-Step Verification; not for Advanced Protection or where a Workspace admin turned app passwords off |
| GMX, WEB.DE | Password over IMAP | Free | ⚠ Must first switch on *POP3/IMAP access* in the web mail's settings, off by default |
| Posteo, mailbox.org, Fastmail, a company's own server | Password or app password | Free | Nothing, or makes an app password |
| Outlook.com, Hotmail, Live, Microsoft 365 | OAuth (Microsoft turned passwords off) | **Free**: a registration in Microsoft Entra, a public client, no secret | Signs in on Microsoft's page; a work account may need its admin's consent |
| Gmail | OAuth, unverified | Free, ⚠ **100 users for the life of the project**, never reset, behind a *Google hasn't verified this app* warning | Clicks through the warning |
| Gmail | OAuth, verified | ⚠⚠ Google's verification plus a **security assessment every year** (CASA; `https://mail.google.com/` is a restricted scope). Labs quote per app: get a quote before deciding | Signs in on Google's page |
| Yahoo, AOL | OAuth | No fee, but ⚠ **gated**: a Mail API access form, Yahoo's approval and a commercial access agreement | Signs in on Yahoo's page |
| Proton | Proton Mail Bridge, desktop only | Free to us, the user's paid plan | As built |

**The plan, in order:**

1. **The provider list and a guide per provider** (free). Mail's add-account screen opens on
   Gmail's list: Google, Outlook and Hotmail, Yahoo, iCloud, Other. A provider that takes an app
   password gets a step that says why, opens that provider's own page for making one, and names
   what the user will see there. The GMX and WEB.DE step says to switch on IMAP first. A refused
   login is worded per provider ("this needs an app password, not your normal password") rather
   than as a wrong password. ⚠ Most of the friction is here, and it costs nothing to remove.
2. **Finding the server for any address** (free). In order: the built-in table
   (`MailAccountSetups`); then the domain's **MX records**, so an address at a company's own
   domain hosted by Google Workspace or Microsoft 365 is sent to that provider's row instead of
   failing on a guessed `imap.<domain>`; then the domain's own autoconfig file
   (`autoconfig.<domain>`, Thunderbird's format, which many hosts publish); then RFC 6186 `SRV`
   records; then the guess. ⚠ Thunderbird's provider database (ISPDB) would cover far more, but
   asking Mozilla's server tells Mozilla every domain a user adds: only as a snapshot shipped in the
   app, and only once its licence passes `oss-licences.md`.
3. **Microsoft's OAuth** (free). One app registration in Microsoft Entra for personal and work
   accounts, a public client with PKCE (no secret to ship), signed in through the system's
   browser: a loopback redirect on the desktop, an app link on Android,
   `ASWebAuthenticationSession` on iOS. IMAP with `XOAUTH2`. The refresh token is kept as the
   password is, on the device that was given it (*On the user's devices*), and the threat model's
   T-ML-18 is amended for it in the same change. ⚠ Microsoft's publisher verification (free, needs
   a partner programme id) so work accounts are not refused for an unverified app. ⚠⚠ New
   personal Outlook.com accounts are reported to refuse SMTP even with a valid token while IMAP
   works: sending falls back to Microsoft Graph's `sendMail` (also free) when SMTP refuses.
4. **Phones**: the same client and sign-ins on Android and iOS (*Order, if built* step 4).
5. **Gmail's OAuth, unverified, for testing only** (free, optional): the maintainer's and testers'
   own accounts, under the 100-user cap. ⚠ Never offered to the public: the cap counts every user
   the project ever had, and the warning screen is the opposite of trust. A project in *Testing*
   status is worse still: its tokens expire after seven days.

**As built (step 1, 2026-12-27).** `MailProvider` (in `:mail-shared-logic`) holds each provider's
domains, its way in (`PASSWORD`, `APP_PASSWORD`, `TURN_ON_IMAP`, `BRIDGE`, `NOT_YET`) and its help page;
`MailAccountSetups` reads it, and gains AOL and more Yahoo domains. The dialog's add half opens on
`MailProvider.listed`: Google, Outlook/Hotmail (shown, not choosable, saying why), Yahoo, iCloud, GMX,
WEB.DE, Other. A row leads to the form, headed by that provider's guide and a button that opens its
page in the user's browser; *All providers* goes back. ⚠ The **address** decides the provider over the
row picked, so an iCloud address typed under Other still gets iCloud's guide, and a Microsoft one is
still refused; a company's own domain under Google's or iCloud's row is signed in at that provider's
servers. *All providers* forgets what was typed, and Add works only with a form on screen. The
password field is labelled *App password* where that is what is wanted. A refused
sign-in names the provider and the likely cause (*takes an app password*, *check that IMAP is switched
on*) rather than a wrong password. Still desktop only, as the dialog is (`addsMailAccounts`).
Pinned by `MailAccountsScreenTest` and `MailAccountSetupsTest`. Steps 2 to 5 are not built.

**As built (step 2, 2026-12-27).** `DiscoverMailServers` (mail API 8; nothing stored changed, so
the data version stays 7) runs in Control: `MailServerDiscovery` over a platform `MailServerLookup`.
In order, the first answer wins: the domain's **MX** hosts naming Google, Microsoft, iCloud or
Fastmail; the domain's own autoconfig file at `https://autoconfig.<domain>/mail/config-v1.1.xml`,
then under `https://<domain>/.well-known/autoconfig/`; then `_imaps`/`_imap` and
`_submissions`/`_submission` `SRV` records. The answer is `key=value` lines
(`DiscoverMailServers.Answer`), read by `MailDiscovery.parse`.
- ⚠⚠ **Only the domain leaves the device**, to the system's DNS resolvers and to that domain's own
  web server: never the address (Thunderbird's `?emailaddress=` is left off), never to Mozilla or
  any third party. Thunderbird's provider database (ISPDB) is still not used (step 2 above).
- ⚠ What the domain answers is its owner's word, as a guessed `imap.<domain>` is: a server
  without TLS is dropped, the user sees the server before signing in, and the answer is used only
  while the address is still at the domain it was asked for.
- A domain whose servers are built in is never looked up; the form asks once the address has
  stayed unchanged for 0.7 s. A company domain whose MX is Microsoft's is refused with its own
  sentence, as Outlook.com is.
- Desktop: DNS through the JDK's provider (`JvmMailServerLookup`), which is why `control-desktop`'s
  runtime now lists `java.naming` and `jdk.naming.dns`; HTTPS with the JDK's certificate checks,
  redirects followed only to HTTPS, 64 KB at most. Tried against fastmail.com and gmail.com (MX)
  and mailbox.org (autoconfig). Other hosts answer `not-supported` and the form keeps its guess.
- Pinned by `MailServerDiscoveryTest`, `MailAccountSetupsTest` and `MailAccountsScreenTest`.

**On iOS, with Mail installed alone** (the maintainer, 2026-12-27). Every step here must work
on an iPhone that has only Tenshu Mail. That holds by construction where the code runs: on iOS a
first-party app runs Control's proxy code in its own process (route 1,
`ios-first-party-route-1-migration.md`), so `DiscoverMailServers`, the mirror and sending run inside
Mail. What iOS still owes is the platform parts, all of them per-app and none needing Control:
an `ImapConnector` (Network.framework), a `MailServerLookup` (`DNSServiceQueryRecord` for MX and
`SRV`, `URLSession` for the file), the login in Mail's own keychain, and, for step 3, Microsoft's
sign-in through `ASWebAuthenticationSession`. ⚠ None of them may be written to reach the Control
app, and the add-account screen must exist in the iOS app's SwiftUI too, over the same view model.

**Where paying would make sense later, and what decides it:**

- **Gmail's verification and the yearly assessment.** It is the one real cost, and Gmail is the
  largest provider. Measure first: how many add-account attempts are Gmail, and how many stop at
  the app-password step. Pay when that drop-off costs more than the assessment does. Before
  paying, ask an authorised lab and Google whether a client that keeps the mail on the user's
  devices, with our servers holding only ciphertext (House Rule 1), is assessed as a lighter case:
  people have asked Google this publicly and had no answer. Reopens D17.
- **Yahoo's OAuth.** No fee, but an approval and an agreement to sign. Apply once Yahoo users show
  up in numbers; app passwords work meanwhile.
- **Not paid for**: Microsoft (free), iCloud (no OAuth exists for mail), the password providers.

#### The IMAP client (built 2026-12-17)

The first piece of MA: a session with an IMAP server, in `:mail-service-proxy`'s
`org.tenshu.mail.proxy.imap`. It logs in, lists the mailboxes, opens one, and fetches what its
messages are (UID, flags, size, date, Gmail's id and labels where the server has them) and their
bytes. Nothing uses it yet: the accounts, the mirror and the screen to add an account come next.

- **Our own code, not a library** (decided 2026-12-17). The protocol (`ImapClient`, `ImapReader`)
  is in `commonMain`; only the socket is the platform's (`ImapConnector`, `JvmImapConnector` on
  the desktop). Jakarta Mail (Angus), the library the commerce server sends with, is
  `EPL-2.0 OR GPL-2.0 WITH Classpath-exception-2.0`, which `oss-licences.md` §4.1 has not
  allowed, and it runs only on the JVM, where §3.11 *Order* step 4 needs phones too.
- **It runs in Control**, the proxy, beside the Tenshu inbox drain (proposed for the mirror):
  Control already polls mail (§3.10 *When devices check*) and holds the device's secret store,
  where the login is to stay (§3.11 *On the user's devices*). The Mail app reaches it over IPC,
  as for everything else.
- ⚠⚠ **TLS checks the certificate and that it names the host** (`JvmImapConnector`); without the
  name check, any certificate a public CA signed would do. `ImapSecurity.NONE`, no TLS at all, is
  refused for any host but this machine, which is where Proton Mail Bridge listens.
- ⚠⚠ **`STARTTLS` never falls back to plaintext**: a server that does not offer it is refused,
  bytes the server sent before TLS began end the session (they would be read as if protected),
  and the capabilities are asked again over TLS.
- ⚠ **It reads only, so far**: mailboxes open with `EXAMINE`, messages are fetched with
  `BODY.PEEK[]`, and nothing here marks a message read or changes the server. Writing back is the
  two-way part of the mirror.
- ⚠⚠ **The server is another provider's, and bounded like any input from outside**
  (`ImapLimits`): one response holds at most one message-sized literal (64 MiB, what the MIME
  reader reads), 16 MiB of everything else, literals included, and 10,000 values; the replies to
  one command hold at most 64 MiB besides a message, so a large mailbox is fetched in UID ranges;
  lists nest at most 32 deep.
- ⚠⚠ **Any failure mid-response ends the session**, a limit, a timeout or a parse error: the
  reader is then inside the stream, and reading on would take a message's own bytes, which any
  sender of mail writes, as the server's replies.
- A server that logs the client in before TLS (`PREAUTH`) is refused when `STARTTLS` was asked for.
- A password or user name with a line break is never sent. `AUTHENTICATE PLAIN` is used where
  the server offers it, `LOGIN` where it does not, with a value that is not ASCII sent as a
  literal where the server takes one (quoted strings are 7-bit).
- `UID FETCH n:*` always names the newest message, even one below `n` (RFC 3501 §6.4.8): the
  client leaves those out, so asking for what is new returns only what is new.

**Tests.** `ImapClientTest` scripts the server's side for every path above (login, `STARTTLS`,
the bytes before TLS, `LIST` with modified UTF-7 names, `EXAMINE`, fetches, each limit, `BYE`).
`ImapClientServerTest` runs the client against GreenMail, a real IMAP server, in the test's JVM.
`JvmImapConnectorTlsTest` serves TLS with a certificate the test makes: one for the right name
connects, one a trusted CA signed for another name is refused, and an untrusted one is refused.
GreenMail and the certificate library are test dependencies only.

**Next.** Android's socket (`androidMain`), then the accounts in the realm with the login in
Control's secret store, the mirror into the mailbox (§3.11 *Two-way*), the screen to add an
account, writing back, and sending through the account's SMTP.

#### Accounts and the one-way mirror (built 2026-12-17)

The second piece of MA: an account is added, its login kept on this device, and its mail mirrored
into the realm, from the server to Mail only. Desktop only: the other platforms have no
`ImapConnector` yet, and answer `not-supported`.

- **`MailAccount`, one realm row per account** (`Syncable(Eager)`, last writer wins): a random
  id, the address, the server's host, port and security, the user name, and **which device holds
  the login** (`loginDeviceId`). ⚠⚠ **Never the password**, which stays in that device's secret
  store (`SecureStorageDelegate`, under `MailAccountLogins.keyOf`), as §3.11 *On the user's devices*
  decided. Every device sees the account and its mail; only that device signs in.
- **One device syncs an account: the one holding its login** (decided 2026-12-17). The lease
  §3.11 proposes is for when more than one device can hold a login, a later choice with its own
  threat-model amendment; until then there is nothing to lease.
- **`AddMailAccount` signs in before it saves anything**: it connects, logs in and lists the
  mailboxes, and keeps the row and the password only if all of that worked. It answers a
  wire-stable outcome (`added`, `auth-failed`, `unreachable`, `insecure`, `tls`, `timeout`,
  `failed`, `not-supported`), as `RegisterMailAddress` does.
- **`RemoveMailAccount`** deletes the row and moves the account's mail out of the Inbox into
  Archive, on the device it is removed on; the rows sync (D16: the mail stays). The device holding
  the login forgets the password: now if it is that device, else on its next mirror run, when it
  finds a login whose row is gone, and archives there too what it mirrored meanwhile. Add and
  remove take the mirror's gate, and a running mirror stops after its current mailbox for them.
- **A login is on one device only.** A device holding a login whose row names another device (the
  account added again there) forgets it on its next run. ⚠ So does a device whose own id changed (a
  re-pair, a data reset): its accounts stop mirroring until they are added again.
- **A message's id comes from where the server keeps it**, never from its `Message-ID` or bytes
  (§3.11 *Two-way*): the account, the mailbox, `UIDVALIDITY` and the UID, or Gmail's `X-GM-MSGID`,
  hashed (`accountMailMessageId`). A mirror run that repeats writes the same rows, and a Gmail
  message in two labels is one row. ⚠ Outside Gmail a message moved or a mailbox renamed on the
  server, and any mailbox whose `UIDVALIDITY` changes, are mirrored again under new ids, and the
  old rows stay: duplicates, until moves are mirrored. Proton Mail Bridge's `Labels/…` mailboxes are
  not mirrored, as they hold copies of mail kept in its folders.
- **What each run does, per mailbox**: the mail that is new since the last run, oldest first; then,
  going back from the oldest mirrored, a batch of older mail, so a large mailbox fills in over
  runs (window after window of UIDs while the budget lasts, as Gmail's are sparse); then the read
  and starred state of the newest mirrored mail, applied **only where the
  server's changed since the last run**, so a change made in Mail is not undone by a server that
  has not changed (until writing back exists, the two can differ). Bounded per run, in messages
  and bytes (`MailAccountMirror`). A message over what the MIME reader reads is skipped and
  counted, and so is one whose fetch ends the session (a size the server under-reported); a
  mailbox the server will not open is passed over. Any other failure stops that account's run
  only.
- **Where it is kept on this device**: per mailbox, its `UIDVALIDITY`, the newest and oldest UID
  mirrored and each mirrored UID's last-seen flags, in Control's file store
  (`/.mail/accounts/…`). It is a cache of the server's state, not the user's data: lost, the next
  run writes the same rows again. ⚠ Including mail the user deleted for good in Mail, which comes
  back, as it does after a new `UIDVALIDITY`.
- **Folders**: the server's special-use marks decide (RFC 6154): `INBOX` to Inbox, `\Sent` to Sent
  (as the user's own sent mail), `\Junk` to Spam, `\Trash` to Trash, `\Archive` and the user's own
  folders to Archive for now. On Gmail, All Mail (placed by its labels), Spam and Trash; Inbox and
  Sent instead when the user hid All Mail from IMAP. `\Drafts`, `\All`, `\Flagged` and `\Important` are not mirrored:
  drafts need writing back, and the others are views of mail another mailbox has.
- **Rows say where they came from**: `security` is `ACCOUNT;<accountId>`
  (`MailSecurity.ofAccount`), and `identity` the account's address. ⚠⚠ The provider stored and
  could read this mail: it is never shown as protected the way Tenshu-to-Tenshu mail is.
- **When it runs**: `MailAccountTick`, on Control's sync cycle every two minutes or so, whether or
  not a Tenshu mail server is configured. `MirrorMailAccounts` runs it on demand.

**Not yet**: user folders as Mail's folders, Gmail's own labels, `QRESYNC`, `IDLE`,
Android's socket and sending.

#### Changes on the server (built 2026-12-18)

The first half of two-way: what the user does in the provider's own apps reaches Mail.

- **Deleted on the server, gone from Mail**, on every device (`deleteMessageForGood`, the same
  path as Mail's own delete). A message moved on a server other than Gmail is a new UID in another
  mailbox: the new row is written and the old one goes, so it is one message, in its new folder.
- **Found without reading every UID each run**: the state keeps how many messages were below `top`
  (`MailAccountState.Mailbox.exists`). The count now, less what is new, says whether any were
  expunged; only then is the mailbox's UID list read (`UID FETCH n:* (UID)`, one small reply each).
- ⚠⚠ **Taken out only at the end of a run that reached every mailbox's new mail.** Gmail moves a
  message to Trash or Spam under the same `X-GM-MSGID`, so it is gone from All Mail before Trash is
  read: a row any mailbox still holds this run moves there instead (to Trash or Spam, or back out),
  and a run that ran out of budget first takes nothing out and finds the same next time. On Gmail
  the state keeps each UID's message id, as a row's id is built from it, and ⚠ a row whose id any
  mailbox's state still holds is never taken out: Trash may take a message a run before All Mail
  is found to have lost it. Mail mirrored before the ids were kept gets its id as its flags are
  read; until then its deletion on the server is not followed.
- ⚠ **No count, no deletion**: a mailbox whose server sends no `EXISTS` is skipped, never read as
  empty. A message that arrives between `EXAMINE` and the fetch (`UIDNEXT` tells) is counted in.
- ⚠ **Moves out of or into Trash and Spam only for mail newly arrived** in a mailbox mirrored
  before: older mail read again (a lost state, a new `UIDVALIDITY`, back-fill) leaves rows where
  the user put them in Mail.
- With All Mail hidden on Gmail, only Inbox and Sent are mirrored, so a message archived in Gmail
  is gone from both and goes from Mail. A mailbox that always refuses `EXAMINE` leaves the
  account's run incomplete, so nothing of that account is taken out. A new `UIDVALIDITY` still
  writes every message again under new ids, beside the old rows.
- **Gmail's Inbox and Archive**: the labels a message had in All Mail are kept per UID
  (`MailAccountState.Bits` folder bits); when they change, the row follows, ⚠ only if it is still
  where they had it, so a move the user made in Mail stays. Like read and starred, only for the
  newest `refreshNewest`.
- **A cap**: at most `deletionsPerRun` (500) rows a run, the rest on the next; the threat model's
  T-ML-19 records what a hostile server can do with it.
- ⚠ A moved message's row is new, so Mail's own labels on it do not follow (they would by
  `Message-ID`, which is the sender's claim). Its bytes are fetched again.

The other half, Mail's own changes reaching the server, is *Mail's changes on the server* below.

**The screen** (built 2026-12-18): *Other mail accounts…* in Mail's sidebar lists the accounts, each
with a *Remove* that asks first and says the mail stays in Archive. To add one the user types the
address and the password: a known provider's server is filled in (`MailAccountSetups`: Gmail,
iCloud, Yahoo, GMX, WEB.DE, Posteo, mailbox.org; Proton through Bridge on this computer), any other
is guessed as `imap.<domain>` over TLS, and the server settings fold out to be changed; a field the
user changed stays as they set it, the rest follows the address. No encryption is offered only for
loopback hosts, as the IMAP client allows. ⚠ Microsoft's own domains are refused up front with a
sentence of their own: Outlook.com takes no password over IMAP (the provider table above), and a
sign-in would fail as a wrong password. Only the desktop offers the screen (`addsMailAccounts`):
no other Control has an IMAP socket yet. It says when the
provider wants an app password, and always that the provider can read this mail. ⚠⚠ The password
is held only by the dialog and handed to `AddMailAccount`: never in the view model's state, cleared
once the account is added. A mirror runs at once after an add, so the mail starts to arrive.

#### Mail's changes on the server (built 2026-12-18)

The second half of two-way: what the user does in Mail to an account's mail is done on its server,
so the provider's own apps show it too.

- **A queue in the realm, `MailAccountChange`** (mail service v5, an empty migration step): the
  operation that made the change writes a row naming the account, what was done (`read`, `unread`,
  `star`, `unstar`, `move` with its folder, `delete`) and the messages, one row per account and
  operation, up to 500 messages. It is written on whichever device the user was on, which may hold no
  login; the row syncs, and the device holding the login makes the change at the start of its next
  mirror run (every two minutes or so, or when Mail asks), oldest first, then deletes the row.
- ⚠⚠ **Only the user's own operations queue a change**: `SetMailMessageRead`, `MoveMailMessage`,
  `DeleteMailMessage`, and `ApplyMailLabel`/`RemoveMailLabel` for Starred. The mirror's own writes
  (a change it copied from the server, a deletion the server made) and removing an account queue
  nothing, or the server's changes would be written back to it. That is also why the delete is
  queued in the operation and not in `deleteMessageForGood`, which the mirror uses.
- **Where a message is** comes from the login device's state (`MailAccountState`): each mirrored
  UID's row id. A message that device never mirrored (one it skipped, or mirrored while another
  device held the login) cannot be found, and its change is dropped.
- **What each change is on the server**:
  - Read and starred are `\Seen` and `\Flagged` (`UID STORE … FLAGS.SILENT`), on Gmail once for the
    message.
  - A move goes to the mailbox Mail mirrors into that folder: `INBOX`, the `\Trash` and `\Junk`
    mailboxes, and for Archive one marked `\Archive` or named Archive; a folder of the user's own is
    Archive there. ⚠ A server with no such mailbox (no Archive, often) is left as it was and the
    message stays where Mail put it. `UID MOVE` (RFC 6851), or `UID COPY` then deleting the one
    message where the server has `UIDPLUS` but no `MOVE`; with neither it is not moved.
  - On Gmail, Inbox and Archive are its `\Inbox` label set or taken off (`X-GM-LABELS`); Trash and
    Spam are moves into those mailboxes, and *Not spam* or a restore moves it back out.
  - **Deleted for good** in Mail is deleted for good on the server, as the provider's own "delete
    forever": out of its Trash where it is there, else moved to Trash and deleted there. ⚠ Only with
    `UIDPLUS`, which lets one message be deleted alone; without it the server is left as it was, as a
    plain `EXPUNGE` would also delete what another app marked deleted, and a message only moved to
    Trash would come back into Mail's Trash on the next run.
- ⚠⚠ **A mailbox whose `UIDVALIDITY` changed is not changed**: its UIDs now name other messages, and
  a delete would delete one of them. The change is dropped, and the run mirrors the mailbox afresh.
- **The run then reads the server as Mail left it**: the state is updated as the server is changed,
  so a flag pushed is the flag last seen, and a message moved leaves its old mailbox's count rather
  than reading as deleted there. ⚠ Outside Gmail a moved message has a new UID; where the server says
  it (`COPYUID`, `UIDPLUS`) the state keeps it under the row it was moved from
  (`MailAccountState.Mailbox.aliases`), so it is the same row, with its labels, and is not fetched
  again; a mailbox not mirrored yet starts at that UID. Without `COPYUID` it is written again under a
  new id and the old row goes, as for a move made on the server. A message another app had already
  deleted is not moved, and the run takes its row out.
- A change the server refuses (`NO`, `BAD`) is dropped; a session that breaks leaves the rest for the
  next run, and a change that broke it three times is dropped, so it cannot stop the account's mirror. At most `writesPerRun` (1000) messages a run. The user wins over a server change made
  meanwhile, as the queue is applied before the run reads the server. A removed account's queued
  changes are deleted with it; an account moved to another device keeps them, for that device.
- **Not yet**: `CONDSTORE`/`QRESYNC` for flags beyond the newest thousand, user folders and Gmail's
  own labels as folders and labels on the server, and saying in Mail that a change is still waiting
  for the device with the login.

#### Sending from an account (built 2026-12-18)

Mail sends from an account through that account's own SMTP server, signed in with the login the
device already holds, so a reply to mail at Gmail or Posteo goes out from that address and lands in
that account's Sent.

- **The account's SMTP server is on its row** (mail service v6, a migration step from v5):
  `MailAccount` gains `smtpHost`, `smtpPort` and `smtpSecurity`, all optional, and an account with
  none cannot send. `SetMailAccountSending` sets them on the device holding the login, and only after
  signing in to that server with the account's password (`NOT_HERE` elsewhere). The accounts dialog
  guesses the server from the address (`MailAccountSetups.guessSending`: the known providers, Proton
  Mail Bridge on `127.0.0.1:1025`, else `smtp.<domain>`:465 over TLS), and an account added before
  this has *Set up sending*. Adding an account with a password again keeps its SMTP server.
- **A draft names the account** (`SaveMailDraft.fromAccountId`): its identity becomes the account's
  address and a `FROM` party names it. Its recipients are internet addresses, To, Cc and Bcc; a
  contact's key is refused on such a draft, as an address is on Tenshu mail, never sent as the other.
  `replyToMessageId` on a new draft sets `In-Reply-To` and `References` (the parent's own and its id,
  the newest 20) from the message answered, so the other side threads the answer.
- **Sending is the §3.7 outbox**: `SendMailMessage` fixes the message into Sent with
  `security = ACCOUNT;<id>` and a `Message-ID` of its own (`<row id>@<the address's domain>`, fixed
  at this point so a second try sends the same message), and writes **one** outbox entry for the
  whole message, its recipient `ACCOUNT;<accountId>`. The Tenshu flush leaves such entries alone. The
  device holding the login sends them in its mirror run, after Mail's changes and before any mailbox
  is read (`MailAccountSender`), oldest first:
  - The MIME is written here (`MailMimeWriter`): text, or text and HTML, inline images and files,
    headers outside ASCII as RFC 2047 words, and **no `Bcc` header**: blind copies are envelope
    recipients only.
  - ⚠⚠ **All recipients or none**: a recipient the server refuses resets the transaction (`RSET`)
    before `DATA`, so nobody gets a message that silently left someone off. The entry is then
    `FAILED` with `refused` (any `5xx`) or `too-large`.
  - ⚠⚠ **Never sent twice**: on the server's `250` the message is noted in the account's state
    (`MailAccountState.awaited`, by its `Message-ID`) and the state saved **before** the entry is
    deleted; a run that stopped in between finds the note and only deletes the entry.
  - A temporary refusal (`4xx`) or a session that breaks before the message is handed over keeps the
    entry for the next run; after five it is `FAILED`, `gave-up`. A refused login or an unreachable
    server stops the account's sending for the run and keeps every entry: each message would fail the
    same way, and a session is used only once it is signed in.
  - ⚠⚠ **A session that breaks after the message was handed over** (a timeout waiting for the answer
    to the final dot) may have delivered it: the message is noted as sent, so a copy that arrives
    joins its row, and the entry is `FAILED`, `unknown`, for the user to check. It is never sent again
    on its own. An entry whose message or pieces
    are not on this device yet waits. A removed account's entries become `FAILED`, `no-account`.
- **The copy in Sent is the same row**: outside Gmail the message is `APPEND`ed to the mailbox Mail
  mirrors as Sent, marked read; Gmail keeps its own copy of what its SMTP sends. When the mirror reads
  a message whose `Message-ID` is noted, it takes it as an alias of the sent row
  (`MailAccountState.Mailbox.aliases`) and writes nothing new; a row deleted in Mail before then is
  not brought back by its copy, which stays on the server. Notes go after 30 days.
- ⚠ **The `EHLO` name is `[127.0.0.1]`**, never the machine's name, which would name the user's
  computer to every provider; the provider sees the account and the IP it connects from, as for any
  mail app.
- ⚠ **Not end-to-end**: the composer says so under the From picker, and the provider stores and reads
  the message as it does all of that account's mail (§4).
- **Limits.** A provider other than Gmail that also saves what its SMTP sends (Outlook.com does)
  gets the `APPEND`ed copy as a second one in its Sent; Mail still shows one row. A server that
  rewrites the `Message-ID` makes its copy a second row. A message read in Mail is answered from the
  account its mail came to only when Mail finds that address among the message's people; otherwise
  the user picks the account. Desktop only, as the mirror is.

**Tests.** `SmtpClientTest` scripts the server for each path above (`AUTH PLAIN` and `LOGIN`,
`STARTTLS` and the bytes before it, a refused recipient, `SIZE`, dot-stuffing).
`MailMimeWriterTest` reads what the writer writes back through Mail's own MIME reader.
`MailAccountSendTest` sends through GreenMail's SMTP: every recipient gets the message, Bcc in no
header, the Sent copy is read as the same row over later runs, an answer carries its threading
headers, and a removed account fails what it owed.

## 4. Security posture — the claims we may make

| Mail path | Server sees content? | Server sees metadata? | Claim |
|-----------|---------------------|-----------------------|-------|
| Tenshu → Tenshu | no | mail server: the sender's account witness, mailbox address, size, time (threat model T-ML-04). The relay: nothing for a message without attachments; with them, that this `ownerId` uploaded N attachments of these sizes, and the IPs that fetch them (T-ML-09) | end-to-end encrypted |
| Internet → Tenshu | edge, transiently | edge: from, to, time, subject (in the plaintext), sender IP | encrypted at rest; we can't read stored mail |
| Tenshu → internet | edge, until delivered | edge: from, to, time | encrypted at rest on our side; the recipient's provider reads it |
| OpenPGP user (e.g. Proton) → Tenshu | no | edge: envelope, sender IP | end-to-end encrypted (M2b, §12.2) |
| Tenshu → OpenPGP user | no | edge: envelope | end-to-end encrypted (M4, §12.3) |
| From an account at another provider (§3.11) | that provider, which stores it | that provider: everything | as that provider's mail; never shown as end-to-end |

⚠ **Subject lines are content.** Proton for a long time stored subjects unencrypted for
search. We don't need to: search is on the device, so the subject goes inside the sealed message.

⚠ **Remote content is a tracking channel.** Loading images reveals that the message was opened,
plus the reader's IP. Default to blocking remote content. A proxy that fetches images for the
user is a second plaintext-adjacent service that would need its own threat-model asset.

**Threat-model amendment owed with the code (House Rule 2), sketched here:** a new asset,
*A53, mail in transit at the mail edge* (sketched as A47, a number the document text index already holds) (inbound plaintext between `DATA` and seal; the outbound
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
| Domain(s) | a few €/year | `tenshu.me`, registered 2026-12-14, for user addresses only (D18) |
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

Owes counsel before M1b goes live, the first phase that receives real mail from the internet (the edge's logging policy is decided, §3.10 *M1b: the plan*):

- In the EU an email service is a *number-independent interpersonal communications service*
  under the EECC. National transpositions can require registration and impose
  lawful-intercept and data-retention duties that differ by member state, so where the company
  sits matters.
- What an intercept order can actually obtain: by §4, live mail at the edge from the order onward,
  never stored mail. The ToS and privacy policy must say exactly that.
- Logging policy at the edge (sender IPs, client IPs on submission). **Inbound decided
  2026-12-14** (§3.10 *M1b: the plan*): client IP and outcome only, 7 days, no address. Submission
  is M2's. Publish it.
- Abuse/takedown process and its interaction with account erasure (A28's tombstoning).

## 9. Phases

| Phase | Scope | Exit criterion |
|-------|-------|----------------|
| **M0** | `:mail-server` (built, §3.5); the message model (built, §3.6); send and collect (built, §3.7); wiring into Control (built, §3.6); the Mail app on desktop (built, §3.9) | two paired users exchange mail with attachments; no edge exists. ✅ Met on the local stack, 2026-11-25 (§3.9) |
| **M1** | `:mail-edge` inbound: MX, rspamd, seal-on-arrival, durable handoff; address registry; the device side in §3.10 (M1a without the edge, then M1b) | mail from Gmail and Outlook.com arrives on our domain; crash test shows no `250`-then-loss |
| **M2** | Outbound via smarthost, paid entitlement, rate limits, separate stream, DMARC enforcing | inbox placement at Gmail, Outlook.com and Yahoo measured and acceptable; threat-model A53 landed |
| **M3** | All platforms; device-local search (desktop built, §3.9 *Search*); remote-content blocking (desktop built, §3.9 *Showing an HTML body*); spam feedback from client | parity with M0–M2 everywhere |
| **M2b** | OpenPGP **receive**: per-address OpenPGP key, WKD publication, PGP/MIME + inline decryption and signature checks on the device (§12.2) | mail from Proton to a Tenshu address arrives encrypted without the sender doing anything; edge logs show ciphertext only |
| **M4** | OpenPGP **send** (§12.3); custom domains; IMAP/SMTP bridge in Control | each is separable; order by demand. OpenPGP send exits on the §12.5 matrix passing in both directions |
| **M5** | Own sending IPs (if volume justifies) | warm-up done, feedback programs enrolled |
| **MA** | Accounts at other providers (§3.11, proposed): IMAP and SMTP on the user's devices, two-way; Microsoft, Exchange, other IMAP, Proton through Bridge; no Gmail OAuth for now (D17) | an Outlook.com account read, filed and answered in Mail matches what Outlook's web mail shows, both ways; independent of M1 to M5 |

⚠⚠ **No release work until parity (decided 2026-12-07).** Mail stays internal: no released Android or
iOS shell, store listing, icon or entry in `scripts/lib/app-catalogue.sh`'s released list until it reaches roughly the
feature set a Proton user expects, and until it has been tested internally for longer. The
service itself is already in released builds (§3.6); this holds back the app and anything that
lets a released build write a mail row.

**The phone apps' layout (decided 2026-12-13).** Android follows the layout Gmail and Proton Mail
share, which users already know: a conversation list with the sender's avatar, swipe to archive
or delete, a drawer for folders and labels, a floating compose button, a full-screen reader and
composer. iOS keeps the same structure with the platform's own navigation. The logic is
`mail-shared-logic`'s, as on desktop; what is new is the UI. Building them internally is not
release work: the rule above still holds them out of every release. The Android app is built,
internally (§3.9 *On a phone and a tablet*, 2026-12-14); swipe and avatars are not yet. The iOS app
is built the same way (§3.9 *The iOS app*).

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
- **D5 — Spam feedback.** **Decided 2026-12-14: nothing leaves the device.** "Report spam" moves
  the message to Spam and tells the edge nothing: sending it back would hand the edge the plaintext
  again, which the inbox design exists to avoid. A learning filter, if one comes, runs on the
  user's devices (§3.10 *Spam and sender trust*).
- **D6 — Jurisdiction and logging policy** (§8).
- **D7 — OpenPGP library** (§12.4). Recommendation: one permissively licensed Rust library (rPGP)
  on every target, falling back to Bouncy Castle/PGPainless on JVM+Android if the K/N or JS bindings
  cost too much.
- **D8 — Reuse of Proton/Tuta code** (§13). Recommendation: permissive libraries as dependencies,
  GPL apps as reference reading only, no GPL code in the tree.
- **D13: One inbox or one per address.** **Decided 2026-12-13: one per user**, the address
  sealed inside (§3.10).
- **D14: Where suspected spam goes.** **Decided 2026-12-13: a Spam system folder** (§3.10).
- **D15: Push or poll for internet mail.** **Decided 2026-12-13: poll for M1**; push needs its
  own design (§3.10).
- **D16: An account removed.** **Decided 2026-12-13: its mail stays in the realm**, in Archive,
  unless the user also asks to delete it (§3.11).
- **D17: Gmail's restricted scope.** **Decided 2026-12-13: no OAuth for Gmail for now.** Google's
  yearly CASA assessment costs more than Gmail is worth to us yet; reopen when it is. A Gmail
  account may be added as a generic IMAP account with an app password, allowed but not
  promoted (decided 2026-12-13, §3.11).
- **D18: The domain users' addresses are on.** **Decided 2026-12-14: `tenshu.me`**, registered
  that day, and nothing else on it. Not `tenshu.app`, for three reasons: an address there reads as
  someone who works for Tenshu (and `support@` or `billing@` could be claimed); once users send,
  one spammer would damage the reputation of the domain that sends sign-in codes and receipts
  (§5.2); and user mail would have to share `tenshu.app`'s MX with the company's own mail, which
  Cloudflare routes today. Short, personal, and long trusted by filters (Proton's `proton.me` is
  the precedent); `tenshu.email` was the runner-up.
- **D19: Where the edge runs.** **Decided 2026-12-14: a machine of its own**, at the provider
  production already uses (OVH), with a **fixed IP** (an OVH Additional IP, which can move
  between OVH servers and datacentres but never to another provider), reverse DNS, and all of it
  in Terraform so it can be rebuilt. ⚠ Receiving needs no IP reputation; sending does, so the
  fixed IP starts to matter once user mail leaves from our own IPs (§5.1 sends through a
  smarthost first). Leaving OVH later costs a new IP's warm-up, not the domain's reputation. ⚠ Check the chosen product's port-25 policy before ordering (§5.1). A portable IP
  (an own RIPE block and AS number) is not worth it at this scale.
- **D20: Which addresses a user may have.** **Decided 2026-12-14: parity with Proton is the
  goal**, in three steps: **one address per account** with M1b (the registry binds it to the
  account, a reserved-name list keeps `admin`, `support`, `postmaster`, `abuse` and the like,
  plus character rules); **aliases** after it (the device side already registers several
  addresses to one inbox; it needs a per-plan limit); **custom domains** as a track of their own
  (proof of ownership by a DNS TXT record, MX checks, a signing key per domain once sending
  exists, help with SPF and DMARC; M4).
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
