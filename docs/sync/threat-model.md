# Threat Model — Tenshu Sync

**Status:** Draft v0.3
**Scope:** Whole system — pairing, ongoing sync, identity, relay, client-side storage, client
app surface, the Rei trust chain (publications / issues / evaluations), shared realms, and
desktop deployment (Control as a system-tray daemon + IPC peer-credential checks + the macOS
native-bridge surface backing the Drive File Provider).
**F-Droid repository sub-amendment (2026-12-12, [`android-direct-apk-distribution.md`](../proposals/android-direct-apk-distribution.md) D6):** adds asset **A50** (the index-signing key of Tenshu's own F-Droid repository) and threats **T-FR-01/02** (§8.23), and widens attack surface #20 to `scripts/fdroid-repo.sh`. The repository lists the same A43-signed APKs as the download pages, so an update is still guarded by A43 alone; A50 decides only what an F-Droid client is *offered*.
**iOS shared-custody sub-amendment (2026-12-10, [`ios-standalone-first-launch.md`](../proposals/ios-standalone-first-launch.md) §4.2/§6, S1):** amends **A4** and **A9** custody on iOS. Control's whole custody bucket (`ControlCustodyKeychain`: device id, the A4 pair, `REALM_DEVICE_KEYS`, the A9 recovery phrase and its unlock/biometric wrappers, owner id, relay latches, the bucket's wrap key, and the commerce/mock-account items under the same service) moves from Control's **private** Keychain group into the shared first-party group (`app.tenshu.shared`, team-prefixed on device), by copy, verify, then delete; anything short of a finished move leaves it where it was. ⚠⚠ **New device-exposure delta: every first-party app's process can now read A9 with no prompt** while it sits in its own slot — the default, headless onboarding — because the wrap key is not gated (`AFTER_FIRST_UNLOCK_THIS_DEVICE_ONLY`), and A9 derives A1. (Once a passphrase or Face ID lock is set up, `setUpLocalUnlock`/`setUpBiometricUnlock` delete that slot and A9 is only in the credential-wrapped one.) The Face ID unlock key is a separate service (`app.tenshu.control.ios.biometric-unlock`) and stays in Control's private group, so the biometric wrapper stays Control-only. So beyond what Decision C (A4) already grants them (all realm content and metadata via `RealmKeyMaterial`, plus A4), a compromised first-party app can now perform A1 operations: sign revocations and admissions, act as the realm's genesis device. Accepted under Decision C (one team, one signing identity; a compromised first-party binary already reads every byte). Gating the shared wrap key instead would break headless genesis and background autoload (`onboarding-low-friction.md` §4). Unchanged: `ThisDeviceOnly` (never iCloud Keychain or device transfer), the relay sees ciphertext only (House Rule #1), no key leaves the device, no sync-protocol or stored-shape change. Purpose: a later phase lets any first-party app run genesis, so App Review's standalone rule (4.2.3(i)) is met without a second device identity per phone.
**iOS in-app genesis sub-amendment (2026-12-10, [`ios-standalone-first-launch.md`](../proposals/ios-standalone-first-launch.md) §9.3, S2b):** amends **A1**, **A4** and **A9** custody on iOS. Any first-party app can now run genesis (`StandaloneCustodian.mint`) or republish the bridge (`republish`) itself when Control is absent: **A9 is generated, A1 derived, and the A4 pair minted in that app's process**, written into the shared custody bucket of the sub-amendment above, then the app's graph is closed and A1 dropped from memory. A9 never leaves custody into the app (§4.4 v0.10, §9.10: the outcome carries no phrase, nothing shows it, its words are never logged); Tenshu Control shows it as the first step of turning on sync, behind its re-auth. A purge waits while any app holds a live claim, so a genesis's store is never wiped under it. No new exposure beyond the shared-custody sub-amendment (every first-party app could already read A9 there and derive A1); what is new is that an app *writes* custody. Guarded so that no phone gets two identities: an add-only claim item in the shared group (one minter at a time; the bridge is never published after a takeover), refusal over present custody or a forget under way, and custody written only in the shared group (a refused grouped write throws; never app-local). Control's own genesis, recovery and joining by pairing obey the same rule (§9.9): refused while custody holds an identity Control's own manager has not loaded, and a genesis or recovery holds the claim (none when no shared group resolved, where custody is Control's own); the window left is an app minting during a wait that outlasts the claim (pairing, or a relay step before custody is written). A realm locked in Control (a passphrase or Face ID wrapper) is never opened by an app. Unchanged: `ThisDeviceOnly`, House Rule #1, no key leaves the device, no sync-protocol or stored-shape change; genesis is the same local-first `CreateRealm` as Control's.

**A4-lifecycle sub-amendment (2026-11-12, [`admission-revocation-names-the-capability.md`](../proposals/admission-revocation-names-the-capability.md) §7i.5):** amends **A4** — Forget this device replaces the A4 pair in the running process (new key ⇒ new id, old pair dropped and zeroed), persists the new key before using it (a failed persist is reported, never held in memory alone), and tears down the pairing sessions and shared-realm runtimes of the forgotten identity. No relay, wire or stored-shape change (House Rule #1).
**Admission-stamp sub-amendment (2026-11-25):** amends **T-K-02** and adds **T-DA-07** (§8.17) — a delegated (A33) admission can no longer move, or stand in for, the admission stamp of a device that is already registered, and an admission whose new device is its own approver is refused. Corrects the 2026-08-18 claim that a pairing joiner cannot refresh its own stamp, which delegated admission made false. Relay only; no wire or stored-shape change.
**Web-disconnect sub-amendment (2026-11-16, [`web-control-plane.md`](../proposals/web-control-plane.md) §3.2):** amends **A1/A4** on web — a disconnect persists a purge marker first and clears the session record last; an interrupted disconnect is resumed at the next boot, and a failed resume keeps the marker and reads `locked`. No relay, wire or stored-shape change.
**v0.3 amendment ([`tenshu-rei.md`](../proposals/tenshu-rei.md)):** introduces six new assets
(A11–A16) and three new threat groups — desktop client (T-C-11–13), Rei trust chain (§8.8),
and shared realms (§8.9). Threats sized at proposal-level granularity; per House Rule #2,
each implementation phase will tighten or supersede the corresponding entry.
**App-registration sub-amendment ([`control-app-registration.md`](../proposals/control-app-registration.md)):**
adds asset A18 (the App Registration set) and threat T-C-14 (a forged local client cannot
self-register, because the `RegisterApp` write is reachable only after the IPC handshake's
code-signing check). Landed with the `AppRegistration` / `AppGrant` schemas + `RegisterApp` /
`RemoveApp` / `SetAppGrant` operations in `:core`.
**Desktop macOS File Provider sub-amendment ([`desktop-macos-integration.md`](../proposals/desktop-macos-integration.md)):**
adds asset A20 (the daemon's native JSON-bridge surface + its group-container sockets) and threats
T-C-15 / T-C-16 — a same-user process driving the bridge's File Provider file read/write methods, and
the File Provider extension's transient plaintext materialisation. Two new local components handle
plaintext daemon-side or transiently (the tray agent, the File Provider `.appex`); the bridge inherits
A14's gate, which **is enforcing on desktop as of 2026-07-28**
([`desktop-ipc-client-identity.md`](../proposals/desktop-ipc-client-identity.md) P3 — the bridge file
methods were ungated through Phases 2–3, see T-C-15). The relay still sees ciphertext only:
every bridge method runs the same proxy/file-service path (I1, House Rule #1). Landed with the macOS
Phases 2–3 read/write bridge methods (`NativeBridgeServer.registerFileMethods` / `registerFileWriteMethods`).
PL3 (2026-12-07, [`drive-shared-placements.md`](../proposals/drive-shared-placements.md) §13) amends **T-C-15** and
**T-C-16**: a member's placements are items of the domain, read-only. No asset (A1–A4 / A9), relay surface, stored
shape or sync-protocol change.
**Android IPC caller-admission sub-amendment (2026-10-29, `docs/tech-debt.md` "The IPC surfaces
authenticate a peer but never authorize it" #1):** adds **T-C-20**, the Android twin of T-C-11, and
amends T-C-19. Before it, Control's exported `ProxyService` served any installed app: a
zero-permission app could bind, announce, and read and write the whole realm. Control now admits a
Binder caller only when its package is one of the ten first-party names **and** it is signed by that
app's pinned Play key or by Control's own key; every app checks Control's signer the same way before
binding it and before honouring a callback. No asset (A1–A4 / A9), relay surface or sync-protocol
change; device-local only (House Rule #1).
**Android content-root sub-amendment (2026-11-22, [ADR 0028](../adr/0028-android-content-root.md)):**
amends **T-C-20**. An admitted first-party client is bounded to file content: a logical path cannot
name Control's object store, and a `fileId` a client wrote is never opened. No asset (A1–A4 / A9),
relay surface or sync-protocol change; device-local only (House Rule #1).
**Side-channel signer sub-amendment (2026-10-31, `docs/how-to/android-release.md` "Releasing outside
Play"):** amends **T-C-20**. The signer rule gains a third accepted certificate, the side-channel key
(one key of ours for every copy not delivered by Play), pinned in
`FirstPartySigning.SIDE_CHANNEL_SIGNING_CERT_SHA256` so a Play-installed app and a downloaded one
admit each other. The slot was empty until the key existed (an empty slot admits nothing new); it is pinned since 2026-11-06. No
asset (A1–A4 / A9), relay surface or sync-protocol change; device-local only (House Rule #1).
**Direct-release distribution sub-amendment (2026-11-04, [`android-direct-apk-distribution.md`](../proposals/android-direct-apk-distribution.md)
Phase 1 items 3/4/9):** adds assets **A43** (the side-channel signing key, a trust anchor under ops
custody) and **A44** (the release bucket, its publish key and the committed release manifest — an
**macOS direct-release sub-amendment (2026-11-06, [`desktop-macos-distribution.md`](../proposals/desktop-macos-distribution.md) §2.7):** widens **A44** to the notarized Developer ID `.dmg` of the ten desktop apps and the committed `store/macos-release.json`, in the same bucket under the same publish key, widens attack surface #20, and adds threat group §8.24 (T-MD-01–02). No asset (A1–A4 / A9), relay surface or sync-protocol change: public installers on Cloudflare R2, nothing user-owned (House Rule #1).
**Client-side gate sub-amendment (2026-11-06, [`desktop-ipc-client-identity.md`](../proposals/desktop-ipc-client-identity.md) §11):** amends **A14** — the binding now runs in both directions: every desktop app attests the process serving `ipc.sock` as Tenshu Control (`app.tenshu.control.ios`, a compiled-in team) before writing to it. **T-MD-01**'s residual drops to Medium. No asset (A1–A4 / A9), relay surface or sync-protocol change; device-local only (House Rule #1).
**Windows direct-release sub-amendment (2026-11-17, [`desktop-windows-port.md`](../proposals/desktop-windows-port.md) §5.1, D6):** adds asset **A45** (the Windows release-signing certificate, self-signed, which every tester's PC is told to trust), widens **A44** to the signed `.msix` of Control and Drive, the public `.cer` and the committed `store/windows-release.json`, in the same bucket under the same publish key, widens attack surface #20, and adds threat group §8.25 (T-WD-01–04). No asset (A1–A4 / A9), relay surface or sync-protocol change: public installers on Cloudflare R2, nothing user-owned (House Rule #1).
**Linux key-at-rest sub-amendment (2026-11-29, [`desktop-linux-port.md`](../proposals/desktop-linux-port.md) §3.2, §9):** amends **A15**, **A21**, **T-C-13** and **T-C-17**. A Linux Control now keeps A21's wrapping key in the login keyring through the freedesktop Secret Service. ⚠⚠ That keyring has no per-application access list and no per-access prompt: any process in the user's session can ask an unlocked keyring for the item, and offline it is only as strong as the keyring password. A locked keyring is never read as "no key yet". Without a usable Secret Service the secrets stay in memory, and the app says so; the Argon2id file of A15 / T-C-13 is still not built. Device-local only: no relay, wire or stored-row change (House Rule #1 unaffected).
**Linux saved-secrets witness sub-amendment (2026-11-30, [`desktop-linux-port.md`](../proposals/desktop-linux-port.md) §9.2, §9.4):** amends **A21** and **T-C-17**. On Linux the saved `secrets.enc` is the witness for the wrapping key: with it on disk, the key is the one that opens it, a keyring that cannot be reached is not read as a first run, and an open keyring without that key mints **nothing** (the key may sit in another desktop's keyring). Giving the old setup up is the user's explicit step. Device-local only: no relay, wire or stored-row change (House Rule #1 unaffected).
**Linux peer gate sub-amendment (2026-11-30, [`desktop-linux-port.md`](../proposals/desktop-linux-port.md) §3.1, §12, D4):** amends **A14**, **A20** carve-out (b), **T-C-11** and **T-C-15**. Linux gets its own peer verifier, in both directions: the identity of a peer is the root-owned install path of the binary the connecting process runs (`/opt/tenshu/<app>/bin/<launcher>`). ⚠⚠ It is weaker than the macOS and Windows gates and is recorded as such: it stops an impostor binary, not a same-user process that borrows a genuine launcher. `bridge.sock` does not serve the plaintext file methods on Linux. Rests provisionally on that proposal's D4 and Q1. No Linux build ships. Device-local only: no asset A1–A4 / A9, relay surface or sync-protocol change (House Rule #1 unaffected).
**Semantic-permissions sub-amendment (2026-11-20, [`core-semantic-permissions.md`](../proposals/core-semantic-permissions.md) SP-D5–D8):** adds threat group §8.26 (T-SP-01–03). Records the decided per-app boundary (a `Principal` set by the transport and a `RequestGuard` at the executor's entry) as **not yet in force**, the manifest id-collision risk of SP-D6's encoding (corrected the same day to **Low**, and refused by the registry), and a fixed defect: concurrent replies on one serializer could deliver one app's reply bytes to another app on Android. No asset (A1–A4 / A9), relay surface or sync-protocol change (House Rule #1).
**OCR-for-scans note (2026-12-04, [`drive-content-search.md`](../proposals/drive-content-search.md) §18):** no new asset and no change to A1–A4, A9 or the sync protocol. A47's text and A48's mentions may now come from **pixels**: on macOS, Vision reads a scanned PDF's pages in-process (no network, no model download) while `TEXT_IN_IMAGES` is on for the realm and the device, in addition to `TEXT_IN_DOCUMENTS`. Such text is stored with `source = ocr`, hidden from `filesContaining` the moment `TEXT_IN_IMAGES` is not on, and deleted from the index on its explicit off; on a realm-wide off its A48 rows are tombstoned too, found by their producer's `+ocr` mark, so any device with the document index deletes them. ⚠ Until one runs a pass or readiness check, Mia can still count them. A PDF with a text layer has its A48 rows from that layer only, unmarked (CS5-D10). Since CS-5b (§19) the same switch reads **images** too, through the same pass and the same rules; an image's A48 rows are written only when a total is found (a receipt), and images are bounded at 32 MiB and 60 megapixels before decode. A new parser of untrusted bytes joins the proxy: the JBIG2 ImageIO plugin PDFBox renders scans with (pure Java; the same CS-D3 budgets and the same lack of per-page interruption apply).

**Amount-mentions sub-amendment (2026-12-02, [`core-chain-aggregates.md`](../proposals/core-chain-aggregates.md) §5.2, A2):** adds asset **A48** (`AmountMention` rows: a sum of money found in a document, with up to 160 characters of the line it sits on) and threat **T-C-24** (§8.4). ⚠⚠ **The first document text that is realm data**: A47's text never leaves the device that indexed it; a mention's line syncs to every device of the realm. Sealed like every row (A2), so House Rule #1 is unchanged and the relay sees ciphertext blocks; no asset A1–A4 / A9 and no sync-protocol change. **Writer added 2026-12-02 (A3):** the document pass writes mentions; this entry was re-read against it, and T-C-24 (c) and (e) now describe what is built.

**iOS document index note (2026-12-05, [`drive-content-search.md`](../proposals/drive-content-search.md) §21):** no new asset and no change to A1–A4, A9 or the sync protocol. A47 gains a copy **at rest on iOS**: an FTS5 database in **Drive's** private container (`Application Support/drive-private`, never the App Group), excluded from backup (if the exclusion fails nothing is stored), behind an `InferenceStoreCustody` whose stamp names the realm by owner and shared-store epoch and clears the index before any pass or query of another realm reads it; a sign-out erases it, by path when no graph is up. Only Drive's graph binds it, so on iOS A47 is held and served by Drive's process alone (route 1, Decision C at A4). A48 rows are written from Drive's process too, under the same rules as elsewhere. A new parser of untrusted bytes runs in **Drive's** process: PDFKit, with the CS-D3 budgets checked between pages and no interruption within one.

**iOS OCR note (2026-12-06, [`drive-content-search.md`](../proposals/drive-content-search.md) §23):** no new asset and no change to A1–A4, A9 or the sync protocol. The §18/§19 note now holds on iOS too: while `TEXT_IN_IMAGES` is on for the realm and the device, Drive's process reads a scanned PDF's pages and the images in Drive with Vision, in-process and on-device (no network, no model download), into the A47 index at rest in Drive's container, and writes A48 rows under the same rules. A new parser of untrusted bytes runs in **Drive's** process: ImageIO. It is given an image only after the file is under 32 MiB and its header declares at most 60 megapixels, and it hands back at most 3000 pixels on the long edge; a PNG is decoded whole first, so its peak is bounded by the pixel cap alone (about 240 MB). PDFKit (above) now also draws scanned pages, capped at 3000 pixels on the long edge, 30 pages and 60 s per document.

**Android PDF note (2026-12-04, [`drive-content-search.md`](../proposals/drive-content-search.md) §20):** no new asset and no change to A1–A4, A9 or the sync protocol. On Android 15 and later, A47's text and A48's mentions may now come from PDFs read on the phone, under the same `TEXT_IN_DOCUMENTS` consent as on desktop. A new parser of untrusted bytes runs in Control's process: the framework's PDF engine, behind `PdfRenderer`, with the same CS-D3 budgets and the same lack of per-page interruption. The decrypted bytes are handed to it through an anonymous in-memory file, never a file on disk.

**Synced-text sub-amendment (2026-12-07, [`drive-content-search.md`](../proposals/drive-content-search.md) §24):** adds asset **A49** (a document's extracted text, synced as derived content on the content plane) and threat **T-C-25** (§8.4). ⚠⚠ This is the CS-D6 surface the content-search sub-amendment below excluded: **the relay now stores one more per-file ciphertext** (once published), under an id derived from the file's content id, with one more edge register per `File` row from the day the slot exists. No change to A1–A4, A9 or the sync protocol's envelope; `RELAY_PROTOCOL_VERSION` does not move. Built in slices: the first adds the slot and its address; the second has the document pass publish a text layer's text and index marked contents from it (`ExtractedTextMark`, inference-service v9). The third adds the realm-wide withdrawal (CS3-D6) and drops local copies on any off. CS-3b adds the OCR slot (`File.TextOcr`, file-service v4) behind `TEXT_IN_IMAGES`, withdrawn alone under a realm-wide off of that switch (§24.10): one more edge register per `File` row.

**Office documents note (2026-12-07, [`drive-content-search.md`](../proposals/drive-content-search.md) §25):** no new asset and no change to A1–A4, A9 or the sync protocol. A47's text and A48's mentions may now come from Word, Excel, PowerPoint and OpenDocument files, under the same `TEXT_IN_DOCUMENTS` consent, on every platform with an index; text read from them is published to the A49 text-layer slot like a PDF's. New parsers of untrusted bytes run in Control's process (Drive's on iOS), all in `commonMain` Kotlin: the ZIP directory reader (`:zip-archive`), a DEFLATE decoder (`inflateRaw`) that stops at a caller-set limit whatever the archive claims, and an XML text scanner that processes no DTD, so no declared entity is expanded and no external one fetched. Budgets: a file over 32 MiB is refused, each part is inflated to at most 8 MiB, a document's parts cost at most 32 MiB together (each what it inflates to or what is read for it, whichever is more), at most 4 096 parts and 1 Mi characters are kept. Encrypted documents are refused, never read.

**Web search-inside-documents sub-amendment (2026-12-11, [`drive-content-search.md`](../proposals/drive-content-search.md) §27, CS-6a):** amends **A47**, **A49** and **T-C-25** (new item (g)). A browser is now a device that holds A49 and A47: with both halves of `TEXT_IN_DOCUMENTS` on (and of `TEXT_IN_IMAGES` for the OCR slot), the web runtime fetches the published text of marked contents when Drive or Mia searches, through the same on-demand resolver every platform uses, and indexes it in an `InMemoryTextIndex` that lives in the apex tab's memory only. ⚠⚠ **The resolver writes the decrypted blob into the origin's file store, so the web reseals it** (`SealedTextFileDatabase`): every path under `/.text/` and `/.text-withdrawn/` is AEAD-sealed, with the path as associated data, under a key derived by HKDF from the realm's shared volume key (`tenshu/web/extracted-text-cache/v1`); with no key in memory nothing is written (a write deletes the path instead) and nothing reads. The seal is worth exactly what the realm key's custody on the web is worth: wrapped under the WebAuthn-PRF key once a passkey is registered, and in the same origin's IndexedDB before that, like the rest of the browser's realm data. Cleared on either switch off (the indexer's own withdrawal clears the index and deletes the cached blobs), on *Disconnect this browser* and on a realm reset (`purgeRealmStorage`). No change to A1–A4, A9, the wire or stored shapes, or the sync protocol; no service version moves (`ExtractedTextMark` was already in the web's synced schema). The browser publishes nothing (CS-6b, below, changes that), but under a realm-wide off it withdraws marked blobs it can place, as any device does (CS3-D6).

**Web publishing sub-amendment (2026-12-11, [`drive-content-search.md`](../proposals/drive-content-search.md) §27.7, CS-6b):** amends **A47**, **A48**, **A49** and **T-C-25** (new item (h)). A browser now also **writes** A49 and A48: with both halves of `TEXT_IN_DOCUMENTS` on, it reads the plain-text and Office files whose bytes its own file store holds (an upload, read at once; or a file opened here, read by the next search's load), with the common-code readers every native device runs (`TextExtractors.Default`; no PDF and no OCR in a browser), and publishes their text through the native `DocumentIndexer` (blob, then mark; only where no mark stands or its blob is missing), and writes the amounts it finds as A48 rows. Nothing new is read: those bytes already sit in the clear in the origin's IndexedDB (`tenshu-sdk-files`), and the local copy of the published blob goes through the CS-6a seal (`SealedTextFileDatabase`) before it reaches IndexedDB; the sync plane reads it opened and seals it for the relay as every content emit is sealed. A new place parses untrusted bytes: the CS-4 Office readers (`:zip-archive`'s ZIP reader and `inflateRaw`, the XML scanner) now also run in the apex tab, as Kotlin/JS (memory-safe), under their own budgets plus a browser cap of 8 MiB on what a reader is handed; the worst a hostile file can do there is hold the tab. The blob is published uncompressed (format 1; the web has no synchronous deflate), so the relay sees the raw text length for a browser's publish (T-C-25 (a)). No change to A1–A4, A9, the wire or stored shapes, or the sync protocol; no service version moves.

**Content-search sub-amendment (2026-12-01, [`drive-content-search.md`](../proposals/drive-content-search.md) §5, §10):** adds asset **A47** (the device-local document text index, and the snippets `filesContaining` returns) and threat **T-C-23** (§8.4). Two things are new on a device: a **plaintext derivative of A5 at rest** in Control's own storage on Android, desktop and a hub, and **document content on the IPC wire in a search result** — the first inference-service operation that returns content rather than a path. No asset (A1–A4 / A9), relay surface or sync-protocol change: nothing here is synced or written to the content plane, so the relay observes nothing it did not before (House Rule #1). ⚠⚠ The proposal's CS-D6 (extracted text synced as a derivative of the content) is **not** built and is **not** covered by this amendment: it changes what the relay stores per file and owes its own.
**Mail-server sub-amendment (2026-11-24, [`mail-private-email-service.md`](../proposals/mail-private-email-service.md) §3.5–§3.7):** adds asset **A46** (sealed mail queued on the mail server), surface **#21** (the `:mail-server` routes) and threat group **§8.27 (T-ML-01–08; T-ML-09–10 added by the amendment below; T-ML-11 by the content-plane one)**. ⚠ `:mail-server` is a **new server, separate from the relay**: the relay gains no route, table or protocol change, and holds no mail. The server and the client that sends and collects through it are built and tested together; neither is deployed or wired into an app. Mail reuses each contact's handshake secret (`TenshuIdentity.grantSeed`, A24) as key material for a second purpose, under its own HKDF labels.

**Mail attachments sub-amendment (2026-11-25, [`mail-private-email-service.md`](../proposals/mail-private-email-service.md) §3.8):** amends **A46** and **T-ML-04**, and adds **T-ML-09** and **T-ML-10**. ⚠⚠ **It corrects the paragraph above: the relay now holds mail attachments in transit.** No relay route, table or protocol change — an attachment is an ordinary Mode-A share (A17) on the existing `/share` routes — but the statement that the relay "holds no mail" is no longer true: it holds each attachment's **ciphertext** for up to 30 days, and learns which `ownerId` uploaded it. The share's id and `K_share` travel inside the sealed message (A46), not in a URL. The client is wired into the Control proxy (2026-11-25) and adds no asset or route by that; `:mail-server` is **not deployed**, so no build exchanges mail yet.

**Mail content-plane sub-amendment (2026-12-07, [`mail-private-email-service.md`](../proposals/mail-private-email-service.md) §3.6 *Toward parity* item 1, §3.8):** amends **A46**, **T-ML-09** and **T-ML-10**, and adds **T-ML-11**. ⚠⚠ **The relay's content plane now durably stores mail.** A long or HTML message body and every attachment's bytes are `OnDemand` content of the user's realm (`MailAttachment.Bytes`): CEK-sealed chunks, exactly as Drive file content (A5), kept **until every row naming them is deleted, plus the grace period T**, not 30 days. No relay route, table or protocol change: it is the existing content plane and the existing refcount by declared content edge. A received message's bytes enter the recipient's realm the same way, once one of the recipient's devices has fetched them from the share. The envelope gains one pointer for an off-row body (version 3), validated like an attachment pointer.

**Shared-realm write-scope sub-amendment (2026-11-22):** adds **T-GR-09**, the client ingest rule that confines what a shared realm's stream may write on a device. Client-only: no asset (A1–A4 / A9), wire shape, stored shape or relay change (House Rule #1).

**Member write guard sub-amendment (2026-11-23):** adds **T-GR-10**: the relay refuses every write into a shared realm from a member device, whatever credential it presents. Amends **T-GR-06** and **T-GR-08**, and closes T-GR-08's admit/revoke race. No asset (A1–A4 / A9), envelope or stored shape changes, and no `RELAY_PROTOCOL_VERSION` bump: the refusal is the `402` installed clients already handle.
**Member removal sub-amendment (2026-11-24, [`shared-realm-lifecycle.md`](../proposals/shared-realm-lifecycle.md) SL-2):** adds **T-GR-11**: a member's app deletes its copy of a shared folder only on a record signed by the realm master. Adds the unauthenticated `POST /sync/realm-member/standing` and the device-local `EndedShare` row. Closes **T-GR-05**'s *Open* re-invitation item. No asset (A1–A4 / A9) or envelope change, and no `RELAY_PROTOCOL_VERSION` bump: an older relay answers `404`, which reads as **unknown**, never as "no record". ⚠⚠ The relay deploys before any client with SL-2.
**Live shared folder sub-amendment (2026-11-25, [`shared-realm-lifecycle.md`](../proposals/shared-realm-lifecycle.md) SL-5):** amends **T-SR-05**. A shared folder now stays live: an owner device's reconciler publishes every later add, edit, rename, move and delete in the folder to the realm, as ordinary rows, so sharing discloses what the folder will hold as well as what it holds. *Manage access* says so before the first share, and warns when the folder holds the camera backup. A realm row is deleted only on a personal deletion point newer than what was published (a new personal type, `SharePublication`, records it), never because a device lacks a file. No asset (A1–A4 / A9), envelope, relay or stored shape changes, no service version and no `RELAY_PROTOCOL_VERSION` bump.
**Shared-realm delete sub-amendment (2026-11-24, [`shared-realm-lifecycle.md`](../proposals/shared-realm-lifecycle.md) SL-4):** amends **T-GR-09** and **T-SR-05**. A delete in a shared realm is an ordinary row write that moves the row to a sentinel parent, and readers list a row only under its current parent. Shared files push content edges once their realm's synced `RealmReclaim` marker allows it, so the relay's existing sweep frees a deleted file's bytes. No asset (A1–A4 / A9), envelope or stored shape changes, no service version and no `RELAY_PROTOCOL_VERSION` bump: the relay code is unchanged, and a new personal type is the only addition.
**Rotation re-seal sub-amendment (2026-11-24, [`shared-realm-lifecycle.md`](../proposals/shared-realm-lifecycle.md) SL-3):** amends **T-GR-02**: after a removal's rotation an owner device re-emits the realm's live rows under the new key and writes a **key-scoped** copy of each live manifest, so a member invited after a removal reads the current folder, and nobody is handed a retired key. Amends **T-R-09** with a third derived-ref prefix and states what the relay learns from the new refs. No asset (A1–A4 / A9), envelope or stored shape changes, no service version moves (one new personal type, `RealmRewrap`), and no `RELAY_PROTOCOL_VERSION` bump.
**Leave and stop sub-amendment (2026-11-25, [`shared-realm-lifecycle.md`](../proposals/shared-realm-lifecycle.md) SL-6):** adds **T-GR-12**: a share ends only on a record its own realm master signed (*Stop sharing*) or on a notice its own member signed (*Leave*). Adds the master-signed `POST /sync/realm/delete` and `/sync/realm/delete/cancel`, the relay's `realm_end_record` (kept after erasure, with `erased_realm`), the share-evidence rule and the 7-day hold, and three tags (`tenshu-realm-delete-v1`, `tenshu-realm-delete-cancel-v1`, `tenshu-member-leave-v1`) under **T-GR-07**'s rule. Amends **A6** (the relay learns that and when a realm was stopped) and commerce's `released_realm`. No asset (A1–A4 / A9) or envelope change, no service version moves (new personal types `RealmStop`, `OutboundLeave`, `ReceivedLeave` only), and no `RELAY_PROTOCOL_VERSION` bump: the routes are additive, and a write into a stopped realm is refused with the `402` an installed drain already stops on. ⚠⚠ Deploy order: relay, then commerce, then clients.
**Share lifecycle final review sub-amendment (2026-11-26, [`shared-realm-lifecycle.md`](../proposals/shared-realm-lifecycle.md) §13):** amends **T-CB-14** (a stranger who binds an account to a share's id no longer freezes its renewals or its owner's way back: commerce's personal-realm refusal applies only before it knows the realm as a share), **T-GR-12** (an undo restores on the one owner device whose cancel lifted the hold, told by the relay's new `cancelledNow`; a held stop whose realm a closure erased is `erased` to the stop and the cancel, a cancelled record staying cancelled; an owner device ends a share erased by closure on `realmErased`, and acts on the cancel's `410` only once the stop route confirms; `standing` serves the closure notice to current members only), **T-GR-05** (a re-invitation is never spent as a re-key on a device holding a membership row without its member key) and **T-GR-02** (rows an owner device queued across another device's rotation are re-sealed under the new key). A save keyed to a shared realm with no runtime is no longer sealed into the personal stream. No asset (A1–A4 / A9), envelope or stored shape changes, no service version moves (one new read op, `GetEndedSharedRealms`), and no `RELAY_PROTOCOL_VERSION` bump: `cancelledNow` is an additive response field. ⚠⚠ Deploy order: relay, then commerce, then clients.
**Member verified copy sub-amendment (2026-11-24, [`drive-streaming-preview.md`](../proposals/drive-streaming-preview.md) §3.6):** amends **T-GR-11** and **A5**. A member's Control now keeps the shared file it streamed whole, under `/.shared/<realmId>/`, with a record naming the content id its whole-file hash matched, and serves the next open from it, so a member opens a file offline. Device-local only: no asset (A1–A4 / A9), wire or relay change. ⚠⚠ A copy is served only through its realm's own runtime and only while the row still names that content; it goes with the realm's byte directory when access ends. ⚠ **A5, personal files ([`drive-content-preview.md`](../proposals/drive-content-preview.md) §2.1):** the one viewer renders a personal image or PDF from the same transient private file as a shared one (`SharedFileStore`, app-private, deleted when the viewer goes and swept after an hour). An image used to be decoded in memory only.
**Background grant poll sub-amendment (2026-11-23, [`shared-realm-lifecycle.md`](../proposals/shared-realm-lifecycle.md) SL-1):** amends **T-GR-05**'s timing residual. Every runtime with a grantable contact now reads its grant mailbox from the sync cycle. No asset (A1–A4 / A9), route, envelope or stored shape changes.
**Settings-topic sub-amendment (2026-11-24, [`control-settings-topics.md`](../proposals/control-settings-topics.md) ST-1):** adds **T-C-22**, the `openTarget` channel, which `control-cross-app-open.md` §4 owed since TT-1, with its new settings topics: a closed allowlist of setup pages, opened only for the app in front. No asset (A1–A4 / A9), relay surface or sync-protocol change; device-local only (House Rule #1).
**Faces on Windows and Linux sub-amendment (2026-12-12, [`photos-ai-windows.md`](../proposals/photos-ai-windows.md) §3):**
amends **A40** (*Faces on Windows and Linux*): every desktop without Vision runs People with YuNet on ONNX Runtime in
Control's own process, under the macOS paragraph's custody — device-local templates in `faces.log`, never synced, only
typed names sync. No asset (A1–A4 / A9), relay surface, stored shape or sync-protocol change (House Rule #1).
**Linux file manager sub-amendment (2026-12-06, [`desktop-linux-file-manager.md`](../proposals/desktop-linux-file-manager.md) §7, F1):**
adds a Linux paragraph to **T-C-21**. With the (off-by-default) *Show Drive in the file manager* switch on, Control serves
the default realm as a read-only FUSE mount at `~/Tenshu Drive`: the kernel asks Control for a file's bytes whenever **any**
same-user process reads it, a path that does not pass the A14 gate. Unlike Windows, downloaded bytes are kept only in
Control's private cache, encrypted and authenticated under a key in the device's secret store (A21), never as plaintext in
a folder. F2 (same day) adds the one exception: freedesktop thumbnails, plaintext pictures from the stored still classes,
in `~/.cache/thumbnails` while the switch is on, deleted when it goes off. F3 (same day) makes the mount writable: (c)
added, and (b) extended to the staging where writes wait, authenticated before anything is uploaded from it. F4
(2026-12-07) adds (d): the Nautilus extension's socket, which admits any same-user process (no peer gate) and answers
words, never bytes or names. PL2 (2026-12-07, [`drive-shared-placements.md`](../proposals/drive-shared-placements.md)
§12) adds (e): a member's placements in the mount, read-only. No asset
(A1–A4 / A9), relay surface or sync-protocol change; the bytes come through the same content stream and file-service
writes as every other client's (House Rule #1).
**Windows Explorer sub-amendment (2026-11-10, [`desktop-windows-port.md`](../proposals/desktop-windows-port.md) §7.8, X1):**
adds **T-C-21** and a Windows paragraph to **T-C-16**. With the (off-by-default) *Show Drive in File Explorer*
switch on, Control hosts a Cloud Files sync root: the OS asks Control to decrypt and serve a file whenever **any**
same-user process opens its placeholder — a path that does not pass the A14 gate — and downloaded files stay
plaintext in an ordinary NTFS folder until freed. No asset (A1–A4 / A9), relay surface or sync-protocol change; the
bytes come through the same file-service path as every other read (House Rule #1). PL4 (2026-12-07,
[`drive-shared-placements.md`](../proposals/drive-shared-placements.md) §14) adds (d): a member's placements in the
folder, read-only. No asset, relay surface, stored shape or sync-protocol change.
**install trust root** for a fresh install), attack surface #20 (app distribution outside Play) and
threat group §8.23 (T-DA-01–05), and qualifies **TA4** for copies downloaded from tenshu.app. A41/A42
are left to `sync-push-wake.md`, whose draft appendix holds them. No asset (A1–A4 / A9), relay surface
or sync-protocol change: the bucket is Cloudflare R2 holding public APKs, and nothing user-owned
passes through it (House Rule #1).
**Contact-invitation sub-amendment ([`contact-invitation-handshake.md`](../proposals/contact-invitation-handshake.md) §9):**
adds assets A24/A25 (the contact graph & identity keyring; the invitation capability & handshake
state), attack surface #11 (the cross-user invitation handshake), and threat group §8.13
(T-CI-01–09). Landed with the CI-3 implementation (the `/sync/invite/*` mailbox + the five
`:contact-service` handshake operations). A22/A23 stay reserved for the logging-facade draft
(`core-logging-facade.md` §7), which numbers around this amendment.
**Membership-grant sub-amendment ([`shared-realm-membership-grant.md`](../proposals/shared-realm-membership-grant.md) §5):**
adds assets A26/A27 (the per-(member, realm) member-authority keypair; the membership capability
& sealed grant payload), attack surface #12 (the cross-user membership-grant relay surface), and
threat group §8.14 (T-GR-01–06). Landed with the GR-2 relay implementation (the `/sync/grant/*`
mailbox + `/sync/realm-member/admit` + `/sync/realm-member/revoke`). **GR-7 sub-amendment (Kr
rotation, landed):** removal now rotates `Kr` → `Kr′` and re-keys the remaining members, dropping
the T-GR-02 residual from Medium to **Low**. It rests on a new retained-keyring asset — the
`RetainedRealmKey` row (a retired `Kr` wrapped to the member's A13, A1-class personal-realm state),
which the decrypt path trial-decrypts against so the ADR-0017 "no bulk re-encryption" invariant
holds (see `shared-realm-membership-grant.md` §13.4 / §13.5). No relay/protocol change — the re-key
rides the existing `/sync/grant/*` mailbox. **GR-6 sub-amendment:** durable owner-side custody of
the realm master (A1) + the granted-member roster, and the grantee-side quarantined [PendingGrant]
store — all in personal-realm state, no relay/protocol change (see the A1/A26/A27 notes below +
T-GR-02).
**F4 sub-amendment (message confusion, 2026-08-21,
[`admission-revocation-names-the-capability.md`](../proposals/admission-revocation-names-the-capability.md) §7f):**
adds **T-GR-07** and corrects a false claim inside T-GR-02. The three membership messages were
untagged bare concatenations, and capability/revocation shared a shape exactly — so a capability
signature *was* a valid revocation signature, which the relay sees one of on every admit. Closed by
domain-separation tags; **this is a relay wire change** (`RELAY_PROTOCOL_VERSION` 1 → 2, min stays
1). ⚠ Assets A26/A27 are otherwise unchanged — no new asset, no new surface.
**Member-eviction sub-amendment (2026-11-09):** adds **T-GR-08** — a member device could revoke any
device of its realm at the relay through a `Device` tombstone. Closed relay-side: a member device's
`Device` tombstone revokes only the pusher. No wire, schema or protocol change; no client change.
**Commerce↔relay bridge sub-amendment ([`commerce-billing-plane.md`](../proposals/commerce-billing-plane.md) §6):**
adds assets A28/A29/A30 (the commerce identity & payment set; the A29 entitlement signing keypair;
the minimal-variant `account↔ownerId` link), attack surface #13 (the commerce↔relay entitlement
bridge), invariant **I-CB-1** (plane unlinkability), and threat group §8.15 (T-CB-01–06). Landed
with the §8 Phase 1 slice — the entitlement-token contract + the relay's verify-only token verifier
(`ENTITLEMENT_ISSUER_PUBKEY`) + the `:commerce-service` issuance endpoints. **§8 Phase 2a (write-gating)
landed** (`ENTITLEMENT_ENFORCE`, opt-in): the relay now gates writes (`/sync/push`, content-blob `PUT`,
share + grant drops) on a valid, live, **owner-bound** token and rejects with a typed `402`/`403`,
making the T-CB-02 owner-binding check load-bearing; reads stay ungated (§9 Q5). **§8 Phase 2b
(per-owner quota, `507 over_quota` on content `PUT`) + Phase 2c (client token-fetch + `X-Entitlement`
presentation) landed.** **Commerce accounts/sessions + Stripe
([`commerce-accounts-and-sessions.md`](../proposals/commerce-accounts-and-sessions.md)):** A28
graduated from a whitelist config to a **persisted PII store** (durable Postgres: accounts, email-OTP,
sessions, entitlement ledger, statutory invoices) with the account endpoints and — with Phase 4 — the
**Stripe** rail; the account endpoints (`/commerce/account/{register,verify,claim,session}`,
`/commerce/entitlement/redeem`) + Stripe (`/commerce/checkout`, `/commerce/portal`,
`/commerce/webhook/stripe`) join surface #13, the internal **admin console** (`admin.tenshu.app`,
MFA-enforced; read + lifecycle mutation + a bounded `ownerId`-free export) is surface #15 on
A28/A30, and Stripe-webhook forgery is **T-CB-07**. The web
account surface makes surface #13 **browser-reachable for one configured origin** — opt-in via
`WEB_APP_ORIGIN`, credentials off, redirect targets derived server-side (**T-CB-09**, **T-CB-10**).
Each slice tightens the §8.15 residuals as it lands (House Rule #2, per-phase). v1 ships the **minimal** variant
(`ownerId`-bound token), blinding-ready for the strong-variant upgrade (Q1: blind RSA) that eliminates
A30.

**EPC rendezvous sub-amendment ([`ios-proxy-architecture.md`](../proposals/ios-proxy-architecture.md) §5, Phase 3):**
adds asset **A31** (the EPC rendezvous channel state + the out-of-band pairing capability), attack
surface **#14** (the app↔proxy `/sync/epc` rendezvous mailbox), and threat group §8.16
(T-RDV-01–06). Landed with the Phase-3a relay surface (the `/sync/epc/{sessionId}` mailbox + store +
admission gate). The EPC session keys themselves are ephemeral channel state (A8 class). No new
decrypt code lands server-side — the relay stores and serves opaque sealed frames addressed by an
HKDF-derived mailbox id, gating session creation behind a realm device's JWT (the admission gate).
O2 (edge App Attest) is resolved **no**: the admission story is JWT-gating + caps only, keeping the
relay vendor-neutral with no Apple dependency (T-RDV-03 residual Medium, DoS-only).

**Delegated-admission sub-amendment ([`delegated-device-admission-authority.md`](../proposals/delegated-device-admission-authority.md) §4/§5, P2):**
adds asset **A33** (the per-device admission capability keypair + capability-cert chain), attack
surface **#16** (the chain-verified pairing-response path + `/sync/admission/revoke` + the per-owner
admission revocation list), and threat group §8.17 (T-DA-01–05). Landed with the P2 relay slice:
`POST /sync/pairing/response` accepts an optional `admissionCertChain` — when present the delegation
is signed by the *admitting device's* A33 key and the relay walks the chain to the realm's stored
master key (the `MembershipChainVerifier` posture generalised to N links) and checks the revocation
list; when absent the original A1-signature path is unchanged. Client-side minting/consumption
landed with **P3** (approve signs with A1 or A33 per the §9 fallback; every approve mints the
joiner a chained A33 via the encrypted pairing blob). **P4 (migration + re-root)** adds two
synced, realm-encrypted row types — `AdmissionKeyAnnouncement` (a device's locally-minted A33
*public* key, A4-signed) and `AdmissionCertGrant` (the A1-holder's depth-1 chain) — no relay or
protocol change, and **no A33 private key ever syncs** (the naive migration alternative — syncing
freshly-minted keypairs realm-wide — was rejected: a stolen device could then impersonate every
other device's admission identity). Adds T-DA-06. **P5 (revocation UX, final phase)** wires the client side of the P2
ledger: removing a device master-signs `AdmissionRevocation`s for the device **and its whole
`admittedByDeviceId` lineage subtree** (Q3 conservative — the automatic P4 re-root must not
launder a compromised admitter's descendants; subtree members lose minting power but stay
listed for individual removal), best-effort alongside the existing tombstone/epoch flow;
Manage devices surfaces the lineage ("Added by …"). No new asset or surface.

**F0 + F1′ sub-amendment ([`admission-revocation-names-the-capability.md`](../proposals/admission-revocation-names-the-capability.md)
§7b.3, 2026-08-19) — a revocation names the capability, not the device-at-an-epoch.** P5 above
revokes by `(deviceId, epoch)` and the verifier matches `revocation.epoch >= cert.mintedAtEpoch`. Two
consequences drove this change, one of them a live incident:

* ⚠⚠ **The epoch was load-bearing but not durable.** A re-mint cleared a revocation only because a
  *fresher epoch* outran the comparison, so a `seededRealmEpoch` lost to a process restart made a
  device mint **below** the revocation naming it — observed on hardware as a 403 "Admission
  capability has been revoked" on an ordinary pairing (§7b.1).
* **The predicate is wider than its purpose.** It cannot say *this capability, not the next one*, so
  it over-revokes by construction.

**F0** captures the A33 **public** key at admission on the `Device` row (`admissionPublicKey`,
identity-service v2). The admitter *mints* that keypair, so no new key material and no new message
exist — only the public half, already visible to the relay in every chain it verifies, is now
recorded. **F1′** adds `AdmissionRevocation.deviceA33PublicKey` and a **second domain tag**
(`tenshu-admit-revoke-v2`); `AdmissionChainVerifier.isRevoked` matches keys exactly when both sides
carry one and falls back to the epoch rule otherwise.

⚠ **Two new residuals, both deliberate:**
1. **The epoch rule survives for pre-F0 devices** — they carry no captured key, so their revocations
   remain coarse and the incident class above remains reachable *for them* until §7 F5 retires the
   fallback. Bounded and shrinking: it is the population admitted before v2.
2. ⚠⚠ **The signed messages are unprefixed concatenations**, so under a *shared* domain tag a
   device-scoped message for one device is byte-identical to a key-scoped one for another, with
   `deviceId` chosen by the joining device. The distinct v2 tag closes that pair; it does **not**
   close the class for any future message shape added to `AdmissionCapability.kt`. Recorded as a
   hardening item (proposal §7d) rather than fixed here, because length-prefixing changes the signed
   bytes of already-issued master-signed records.

House Rule #1 is unaffected: the relay stores one additional opaque public key beside a revocation
it already stored, mints nothing, and decrypts nothing. **No new asset, no new attack surface** — A33
and surface #16 already cover the capability and the revocation endpoint.

**§7d + B1 + F5b + S1 sub-amendment — every signed message tagged and length-prefixed, no keyless revocation
([`admission-revocation-names-the-capability.md`](../proposals/admission-revocation-names-the-capability.md)
§7d/§7g, 2026-10-28, rides the protocol-1 re-cut).** Closes both residuals the F0 + F1′ amendment above
left open, on the fresh realms the complete production reset creates:

1. ⭐ **Every message an A1, A33, A4 or shared-realm-master key signs starts with LP(a fixed, unique
   tag) and is length-prefixed.** First the admission/membership family (§7d): the six messages — the A33
   cert, the A33 revocation, the A4-signed admission-key announcement, and the three membership
   messages (capability, device binding, revocation) — are now
   `LP(tag) ‖ LP(field₁) ‖ … ‖ LP(fieldₙ)` with `LP(x) = u32be(|x|) ‖ x`, every field included
   (`lengthPrefixedSignedMessage`). The encoding is injective: a field boundary can no longer move
   without changing the signed bytes, so the attacker-chosen-`deviceId` collision class is closed for
   every message in the family, not just the one pair a distinct tag used to separate. Tags moved with
   the encoding — `tenshu-admit-cap-v2`, `tenshu-admit-revoke-v3`, `tenshu-admit-announce-v2`,
   `tenshu-member-{cap,bind,revoke}-v2`; the old suffixes (incl. `tenshu-admit-revoke-v1`/`-v2`) are
   retired and never reused, so a signature from a pre-prefix build fails as a plain mismatch.
   ⚠⚠ **Then the pairing/realm family (B1, pre-existing, found in review of this change):** the
   new-device delegation (`K ‖ deviceId ‖ epoch(8)`), realm bootstrap, recovery claim, A4-signed
   offer-response and A4-signed HLC tip were untagged bare concatenations signed by the *same* keys.
   A root cert C split as `K = C[0:|C|−12]`, `deviceId = "\0\0\0\b"`, `epoch = C[−8:]` **was** a
   delegation, so any holder of a cert (the relay; any shared-realm member) could replay its A1
   signature at the unauthenticated `POST /sync/admit-device` and register a junk device — which
   stalls tombstone GC for the realm and leaves the owner nothing to remove it by; and in the forward
   direction a joiner grinding its A33 key, or any device writing a `Device.publicKey` A1 later
   re-admits (`ReadmitDevice`, `admitKnownDevices`), could steer an approved delegation into a valid
   unrevocable A1-signed cert. Now: `tenshu-admit-delegation-v1`, `tenshu-realm-bootstrap-v1`,
   `tenshu-recovery-claim-v1`, `tenshu-offer-response-v1`, `tenshu-hlc-tip-v1`, one shared builder
   each, used by every client signer and the relay. Two further walls: a delegation is only ever built
   over a 32-byte key (and `ReadmitDevice` / `admitKnownDevices` refuse any other `Device.publicKey`),
   and every relay route that registers a device (`/pairing/request`, `/pairing/response`, the
   approved offer-response, `/admit-device`, `/realm`, `/recovery-claim`, `/realm-member/admit`) or
   names a key (`/admission/revoke`) requires 32-byte keys and a `deviceId` of 1–256 characters from
   `[A-Za-z0-9_-]` (every real id was then a UUID or 64-hex; since workstream B below, exactly the
   key's derived id). The other things an A4 key signs are not LP but
   start with a printable byte, which no LP message can: JWS inputs (`eyJ…`) and the hub offer
   (`tenshu/pairing/hub-offer/v1` ‖ LP fields). **T-DA-02's "no cross-protocol signature
   reuse" holds from this amendment on, not before.**
2. ⭐ **F5b — a revocation always names a key.** `AdmissionRevocation.deviceA33PublicKey` is required,
   the relay's `admission_revocation.device_a33_public_key` is `NOT NULL`, `POST /sync/admission/revoke`
   400s a keyless body, and `AdmissionChainVerifier` has **one** rule: same device and same A33 key,
   exactly. The epoch fallback is gone. §7g measured both ways of removing it as unsafe *on a realm
   holding keyless revocations* (fail-open, or fail-closed for 3 of 4 devices); a realm cut after the
   reset holds none, which is the precondition §7g.5 named. ⚠ The revocation's `epoch` (and the cert's
   `mintedAtEpoch`) stay **signed but unread** — reserved, like the membership `epoch` (T-GR-07's F4
   note). A device with no known A33 key (none captured on its row, announced, or granted) is
   **skipped** by the client's relay strip rather than revoked by an epoch rule. ⚠⚠ That "known" is
   the revoker's view, built from rows a device writes about *itself* (whole-row LWW, no authorship
   check), so a malicious device can blank or garble its own `admissionPublicKey` and leave nothing
   to name — which item 3 closes.
3. ⚠⚠ **SUPERSEDED in part by §7j (2026-11-11) — read this item as history for its ancestor half.**
   The relay now consults the removal ledger for the chain's **approver** (`chain[0]`) only
   (`RejectRemovedApprover` → 403 `admission-revoked`); a removed *ancestor* link is no longer a
   refusal, because that rule locked a realm with no A1 holder out of admission for good (every device
   the removed one had admitted was refused). Sleepers are now handled by the removal UI listing the
   removed device's admittees (§8.17 sub-amendment). ~~Key-scoped revocation still covers every link.~~
   ⚠⚠ Superseded by §7j.10 (same day): revocation, too, is checked for the approver alone, and removal
   revokes only the removed device's own key — a device is a member or removed.
   What follows is S1 as it shipped:
   ⭐ **S1 — a chain through a removed device is refused, key-independently.** The relay passes its
   F2′ removal ledger into `AdmissionChainVerifier` (`isRemovedDevice`), and any chain with a link
   whose `deviceId` was removed is refused (`RejectRemovedLink` → 403) — at post time **and again at
   delivery**. A queued registration (join peek, offer fetch) carries its raw admission chain, and the
   relay re-runs the full chain verification before it lands — against the removal ledger **and** the
   key-scoped revocation list. So a removed or revoked admitter's last delegations cannot register
   their joiners inside the TTL. (Revocations matter here too: a revoker strips by key at once while
   the removal tombstone lands later, and a Q3 subtree member is revoked without ever being removed.)
   F2′ guarantees a removed id never returns, so every chain **still running through** a removed
   device D loses its minting power, whatever keys the revoker did or did not see.
   ⚠⚠ **Intended wider consequence — it is not only the compromise case.** The ledger records every
   applied `Device` tombstone, whoever pushed it. A device that retires itself (`ForgetThisDevice`
   pushes the same tombstone as a removal) or is removed by a delegated, non-A1 device is in the
   ledger too, and every chain through it is refused from then on. The devices it admitted stay
   registered and keep syncing, but they can no longer admit others: the relay answers 403
   `admission-revoked: An admitter in this device's admission chain was …` (`revoked or removed`).
   They admit again once an A1 holder re-roots them with a fresh `[S ← A1]` cert. P4 does that
   without user action for any chain deeper than one (the device re-announces each session), but only
   once an A1-holding device is online to mint. This is deliberate: the relay cannot tell an honest retirement from a
   compromised device that retired itself to launder its sleepers, so it treats both the same.
   ⚠⚠ **Residual — re-rooted sleepers.** P4's automatic re-root (`AdmissionMigrationObserver.maybeMint`)
   gives any device that announces a key and has a `Device` row a fresh depth-1 cert `[S ← A1]`. A
   sleeper S admitted by a malicious D is re-rooted the same way, after which no chain of S's runs
   through D, and removing D does not touch S: the client's subtree strip walks the self-written
   `admittedByDeviceId`, which S can blank. S keeps minting power until it is **removed
   individually** (it is a listed device, with its own row). Refusing the re-root was considered and
   not taken: the lineage it would key on is self-written, and §7b.2 makes an A1 re-mint the designed
   way back for legitimately revoked subtree members. `tech-debt.md` *"Re-rooted sleepers survive their
   admitter's removal"* carries the open design question.
4. ⚠⚠ **S2 — `strips()`'s `deviceId` conjunct is load-bearing.** Because keys are learned from
   attacker-writable rows, a device can copy a victim's A33 key into its own row; revoking the
   attacker then names the victim's key. Only the `deviceId` match keeps that from stripping the
   victim. Pinned by `KeyScopedRevocationTest.aRevocationNamingAnotherDevicesKeyDoesNotStripIt`.

⚠ No version bump and no protocol range: every format and `RELAY_PROTOCOL_VERSION` restart at 1 in
the same re-cut (`core-schema-evolution.md` Appendix A), and client and relay ship together. The relay's
SQL baseline marker moved to `2026-10-reset-b`, so a database cut before the in-place `NOT NULL` edit
is refused rather than kept with a nullable column. House Rule #1 unaffected: the relay stores the same
columns, now with a non-null key, and verifies no new kind of thing. No new asset, no new surface.

**Workstream B sub-amendment — a device id is a function of its key
([`admission-revocation-names-the-capability.md`](../proposals/admission-revocation-names-the-capability.md)
§7i, 2026-10-29, rides the protocol-1 re-cut).** Until now a `deviceId` was a random UUID the device
minted for itself (`SyncManagerImpl`, `generateId`), and the only thing binding it to an A4 key was
the admitter's signature over the pair. Whoever signed an admission — A1, *any* A33 holder in the
chain, a shared-realm master, or the A1-holding device doing a genesis or recovery — chose the id
freely. Two consequences, both now closed:

* **Squatting.** A compromised admitter (or a malicious device re-admitting from a `Device` row it
  wrote, `ReadmitDevice` / `admitKnownDevices`) could register a key it controls under **another
  device's id**. The relay's registry is keyed `(ownerId, deviceId)`, so the squat *replaced* the
  victim's key: its JWTs started failing, and every later check keyed on the id — the F2′ removal
  ledger, S1's `isRemovedDevice` chain refusal, S2's `strips()` `deviceId` conjunct, block authorship
  by `deviceId` — then applied to the attacker's key under the victim's name.
* **Reuse after removal.** F2′ promises *"a removed identity never returns"*, but the identity it
  recorded was a free string: the same holder could return under a fresh id, and a *different* key
  could later be admitted under the removed id's name the moment the ledger was lost or bypassed.

**Now:** `deviceId = lowerhex(SHA-256(LP("tenshu-device-id-v1") ‖ LP(publicKey)))[0:32]`
(`deviceIdForPublicKey`, `:sync-service-common`), where `publicKey` is the key registered for it —
the device's A4, or on a shared realm it joined as a member the per-realm device key (D2
unlinkability holds: a fresh key is a fresh, unlinkable id; the per-realm ids were already
`hex(SHA-256(key))`, untagged, and now use the same tagged rule). Every relay route that registers a
device re-derives it **before** the admission / master signature is verified, the realm is looked
up, any challenge is spent or any state is written (a route's own caller authentication — the
JWT, the offer responder's A4 signature — may come first) —
`/sync/realm`, `/sync/admit-device`, `/sync/pairing/request`, `/sync/pairing/response`, the approved
`/sync/pairing/offer-response`, `/sync/recovery-claim`, `/sync/realm-member/admit` — and refuses a
mismatch with `400 device-id-not-key-derived` (`RegistrationInputRules.isKeyDerivedDeviceId`). Every
client admitter refuses too, before it signs anything: `PairingAdmission.admit` (join and offer flows
— it also mints the A33 cert naming the id), `ReadmitDevice`, `SharedRealmBootstrapper.admitKnownDevices`.
So the F2′ ledger now means *"this key never returns"*, an id cannot carry a second key, and the
relay checks the binding without trusting anyone — House Rule #1 is untouched (a hash of a public
key the relay already stores).

⚠ **What it does not do.** (i) An id is not secret and not unguessable — it is a hash of a public
key the relay already holds; nothing relied on ids being private. (ii) Ids are 128 bits: forging a
victim's id is a second preimage (2^128); a collision between two keys the attacker made himself
(2^64) gains him nothing. (iii) **The id changes with the key.** There is no A4 rotation
(`tech-debt.md` *"Public-Key Rotation Without Re-Pairing — Deferred"*), and an unreadable stored key
blob mints a new key — that device now comes back as a stranger and is admitted again, the honest
outcome for a key that is gone. ⚠⚠ But the **old id is orphaned**: before, the re-admission reused
the persisted id and "register or replace" overwrote the key; now the old `(ownerId, oldId)` stays in
the relay registry and the old `Device` row stays synced until someone removes it — and that id
counts in the tombstone-GC ack quorum and the content-reclamation barrier, so it stalls both for the
realm. Remove the stale device from Manage devices. A future rotation design must therefore
re-admit **and retire the old id**, not re-key an id.
(iv) A cert chain's *link* ids are not re-derived (a link names its A33 key, not its A4), and synced
`Device` rows are not checked on merge; both are written only by admitted devices, every
registration they could feed is checked at the relay, and the one A1 signer that reads a row's
`(deviceId, publicKey)` pair without registering it — `AdmissionMigrationObserver.maybeMint`, which
mints a P4 re-root cert — refuses a row whose id is not its key's. No new asset, no new surface, no wire field
added or removed; `RELAY_PROTOCOL_VERSION` stays 1 — clients and relay ship together on the reset.

**Offer-flow pairing sub-amendment ([`sync-pairing-inverted-direction.md`](../proposals/sync-pairing-inverted-direction.md) §4, P2; extended P3/P4):**
the inverted pairing direction — the *new* device (offerer) displays a `tenshu://offer` QR carrying
its ephemeral X25519 public key + the pairing secret; an *existing* realm device (responder) scans
it and posts a single signed, sealed **offer-response** keyed by `SHA-256(pairingSecret)` to the new
`POST`/`GET /sync/pairing/offer-response` rendezvous. No new asset (the ephemeral keys/secret/SAS
are A8 class, the payload is the improvements-§11 `PairingPayload` unchanged) and no new crypto;
extends attack surface #1 (the offer QR + role-host URI forms) and #3 (the hash-keyed
`PairingOfferStore`), and adds **T-P-06/T-P-07/T-P-08** to §8.1 (the proposal's T-P1..T-P3,
renumbered to follow the section's sequence). Notable *improvement*: the passive-QR-observer threat
(T-P-01) **closes for confidentiality** in this direction — the offerer's private key never leaves
the offerer, so a photographed QR yields no decryption capability, only the T-P-08 DoS. Landed with
the P2 relay slice (store + endpoints + `MasterDelegationVerifier.offerResponseMessage`); the
client-side offerer/responder ops land with P3/P4. **P3/P4 as-built delta (maintainer-approved,
awaiting doc ratification):** because the offer flow has no `PairingRequest` to carry the offerer's
Ed25519 device signing key to the responder, the offer QR is extended with a `g=` (signing key) +
`d=` (offerer device id) field, and the approved offer-response POST carries a master/A33
delegation over `offererSigningKey || offererDeviceId || epoch` (the tagged
`pairingDelegationMessage`, §7d/B1 above) that the relay verifies (reusing the
shared `verifyAdmissionDelegation` helper — the same logic as `POST /sync/pairing/response`) and
then registers the offerer in `KnownDevicesStore` — since 2026-10-28 **when the offerer fetches the
approval** (`GET /sync/pairing/offer-response`, re-checking the removal ledger), not when it is
posted, so an approval that expires unfetched leaves no never-acking device in the tombstone-GC
quorum (the join flow's peek design, T-P-16). This closes the otherwise-fatal gap where the
offerer's first JWT-authed sync would 401. The offerer's signing key now transiting the QR is A4
*public* material (surface #1); it grants no capability by itself and the SAS still gates key
substitution.

**Co-resident EPC auto-connect sub-amendment (2026-07-17, Fit `ControlAutoConnect`) — ⚠ RETIRED
2026-11-05.** It allowed a first-party app on the **same device and Team ID** as Control to take the
EPC app-pairing invite (`tenshu://epc/pair#…`) from the shared `app.tenshu.shared` Keychain group,
and consume it **without the TA5 SAS compare**. The justification was that the Keychain group is an
Apple-gated local channel with no untrusted hop. **Deleted, with its only shipping consumer.** Fit's
`ControlAutoConnect` fired only when route 1 was *not* provisioned and Control's "Connect an app"
sheet was open. The co-resident case is route 1's (Decision C, A4 above,
[`ios-first-party-route-1-migration.md`](../proposals/ios-first-party-route-1-migration.md) §8):
first-party apps adopt the shared-Keychain key material, with no EPC channel. A shared-Keychain read
also cannot reach a Control on another device, so it was never the remote-proxy path either. The C3
`epc-session` **presence token**, the other payload of that Keychain item, is no longer minted
either. **What remains, and the posture it carries now:**
- Control's "Connect an app" host still writes its live invite into the `epc-session` item
  (`ControlSurface.publishEpcInvite`). The invite is A8-class, one-shot and short-lived, and the
  item is device-bound (`…ThisDeviceOnly`) and readable only by same-Team apps (TA2 + TA4). It is
  still deleted on every identity-destroying event (`clearDriveSession`).
- **No shipping code path consumes an EPC invite without the SAS.** The only remaining reader of the
  Keychain copy is drive-ios's DEV_HARNESS `-epcAutoConnectFromControl`, which a shipping build does
  not compile. Every EPC pairing, same-device or cross-device, runs the full QR/paste + SAS ceremony
  (TA5).
- Reinstating a SAS-less Keychain consumer needs a new amendment here, not a revival of this one.

The relay surface is unchanged, and there is no new or removed asset.

**Hub headless-pairing sub-amendment (2026-07-24, hub proposal §11, H2):** the printed-static-key
offer variant for devices with no display — the hub's **printed label** (`tenshu://hub?d=…&g=…&s=…`)
carries its device id, its long-term Ed25519 verify key (`g` = its A4 device key, printed rather
than QR-displayed), and a **long-lived** 128-bit pairing secret. While armed, the hub posts a
fresh ephemeral X25519 key signed by the static key to the new unauthenticated
`POST /sync/pairing/hub-offer` mailbox (keyed by `SHA-256(secret)` — since 2026-10-28 a
domain-separated hash of it, fetched by `POST …/hub-offer/fetch` with the key in the body, T-P-17;
re-post replaces,
fetch consumes, ≤7-min TTL); the phone verifies the signature **against the physically scanned
label** — the printed key plays the anti-MITM role the QR-carried ephemeral key plays in the
standard offer flow, and **replaces the SAS** the hub cannot render. The return leg reuses the
existing offer-response mailbox unchanged, under the **session-scoped** hash
`SHA-256(secret || ephemeralPub)` so the single-use offer-response semantics survive re-arms of
the long-lived printed secret. Signing the *ephemeral* key (not sealing to a static X25519 key)
preserves forward secrecy: a recorded exchange plus a later-extracted static private key still
cannot decrypt the `PairingPayload`. No new asset class (the printed secret/label are A8-class
rendezvous material; the static key is A4); extends surface #1 (the `tenshu://hub` printed form)
and #3 (the hub-offer mailbox — public material + a signature the relay cannot even verify, House
Rule #1 trivially intact); adds **T-P-09..T-P-12** to §8.1.

**Smart-home actuation sub-amendment (2026-07-25, [`home-device-service.md`](../proposals/home-device-service.md) HD-1, HD-D7 actuation half):**
realm-synced rows can now cause **physical effects** — a hub consumes `DeviceCommand` rows and
drives real actuators (lights, plugs; simulated in HD-1, radio-backed from HD-2). No new
*authority* class: the command channel is realm-key-sealed sync rows authored by realm devices,
which are already fully trusted peers (the H4 posture note), and the relay sees ciphertext only
(House Rule #1 untouched — no new endpoint, no relay change). What IS new is the consequence
class, so two hub-side mechanisms become **load-bearing and test-pinned**: the durable
consumed-command journal written *before* execution (at-most-once under re-delivery and hub
restart) and the **2-minute staleness window** (`DeviceCommand.STALE_WINDOW_MS` — deliberately
much tighter than hub management's 15 min: a command replayed from a stale sync backlog must
never flip lights hours after the gesture). Adds attack surface **#17** and threat group
**§8.19 (T-HD-01..03)**. The **RF half is explicitly deferred to HD-2** (untrusted
Zigbee-airspace ingest of device names/attributes, permit-join as the admission gate, the
zigbee2mqtt network key at rest) and lands with that slice's bridge.

**Smart-home RF sub-amendment (2026-07-25, `home-device-service.md` HD-2, HD-D7 RF half):**
the hub now drives a **real radio** through a zigbee2mqtt sidecar, so device names and
attributes chosen by whoever is within radio range become realm rows rendered in every app,
and the hub can open the household's Zigbee network to new joiners. Still no relay change and
no new *network* surface (the sidecar is reached over **loopback**; the hub remains an
outbound-only MQTT client and listens for nothing), so House Rule #1 and the §11 no-listener
decision are untouched. Adds surface **#17b** and threat group **§8.20 (T-HD-04..07)**:
air-sourced text is sanitised and length-bounded at ingest (control characters *replaced*, not
dropped; 64-char fields, 16-key/512-char extras, 512-device inventory), device identity keys
off the **IEEE address** so a hostile name cannot hijack another row, permit-join is explicit,
clamped to 5 minutes and rides the ordinary command channel (so the consumed journal and the
2-minute staleness window make a replayed "open the network" inert), the Zigbee network key is
declared same-at-rest-class as the H3 replica (LUKS), and the local broker binds to
`127.0.0.1` only. Adversary note: HD-2 is the first place where **radio proximity** matters —
AD1/AD2 within a few tens of metres gain capabilities they did not have; no new adversary
class is introduced (§9's AD1–AD5 coverage is unchanged).

**Desktop store-signature sub-amendment (2026-11-05,
[`desktop-ipc-client-identity.md`](../proposals/desktop-ipc-client-identity.md) §10):** A14 gains a
second admission route for our own apps when Apple has re-signed them for the Mac App Store or
TestFlight. Those copies carry Apple's leaf certificate, so the team-OU pin rejected them. Such a
peer must now satisfy `anchor apple generic` + a store marker + the identifier, **and** its signed
team identifier must be ours. The marker alone admits any store app and is never sufficient. No new
asset, no relay or wire change, no schema change. A14's residual gains the two-read window.

**Pairing-metadata sub-amendment (F7, 2026-10-28,
[`relay-metadata-minimisation.md`](../proposals/relay-metadata-minimisation.md) §5 F7):** the join
flow now sends the relay a domain-separated **hash** of the pairing secret instead of the secret, on
every route (request, request list, response, peek, ack); the joiner's and the hub's **device names
travel sealed** under a key HKDF-derived from the respective pairing secret; the joiner's poll moved
from `GET /sync/pairing/response?pairingSecret=` to `POST /sync/pairing/response/peek` (body);
join-flow responses gained the offer flow's 7-minute TTL and 24-hour consumed marker. Resolves the
A6-vs-T-R-02 contradiction on device names in A6's favour, corrects T-P-06, and adds **T-P-16**
(the fix) and **T-P-17** (the hub's stable rendezvous hash, accepted). Relay wire change, **in place
before release** — no `RELAY_PROTOCOL_VERSION` bump, no service-version bump, no schema-shape change.

**Join-flow SAS v2 sub-amendment (2026-10-03):** the join flow's SAS now covers the joiner's
Ed25519 signing key (A4), its `deviceId` and its device name as well as the two X25519 keys
(`deriveJoinPairingSas`, HKDF info `tenshu/pairing/sas/v2`), closing the gap T-P-14 left open: a
relay that rewrites any of them before the host's first poll now makes the two screens disagree.
**Lockstep, no version field, no fallback:** a v1 device and a v2 device show different codes, and
every join-flow code screen says to update both. No new asset, no relay or wire change, no schema
change. The offer flow keeps v1 on purpose (its signing key rides the QR). Rewrites T-P-02, T-P-03
and T-P-14's residual.

**Join-flow approve-binding sub-amendment (2026-10-02):** a **defect, found by reading and fixed in
the same change** — not a design change. The join flow's stated defence for T-P-02/T-P-03 is the
SAS; the host derived it from one relay response (`GetPendingPairingRequests`) and then admitted
from a *second* one (`ApprovePairingRequest` re-fetched the request list and took the ECDH key, the
signing key and the device name from the first entry with a matching `deviceId`, without the
pairing-secret filter). Nothing bound the two, so the SAS did not cover the keys the admission used.
The host now **pins what it showed** and admits only from the pin; approve makes no request-list
fetch at all. No new asset (the pin is A8-class, in-memory, dies with the session), no new surface,
no relay or wire change, no schema change. Rewrites the defence text of **T-P-02** and **T-P-03**
and adds **T-P-14** to §8.1. Every other flow was checked for the same shape (T-P-14 records each
verdict). The offer and hub flows do not have it. ⚠ **The contact handshake's inviter-side
completion did** — the prompt's code came from one relay response and the key stored from another
— and is bound to the shown claim in the same change: **T-CI-10** in §8.13. Its residual (the
claim moving by merge under an open prompt) closed on 2026-10-04 with contact-service v2: the
client now sends the fingerprint it showed.

**1.0.1 re-cut sub-amendment (2026-11-05, [`core-schema-evolution.md`](../proposals/core-schema-evolution.md)
Appendix A.6):** the last pre-release reset deleted the code that tolerated keys, manifests and
peers written by older builds of our own. Three of those deletions touch this contract, and each one
**narrows** what a device accepts. Nothing new is accepted.
- **Pairing key-blob (A8 channel, A1/A2/A13 delivery; §8.1).** `PairingKeyBlob.unpack` accepts exactly
  three shapes, by length:
  - **64 bytes**: `sharedIdentityKey | sharedVolumeKey`, still sent when the host's realm key is not
    available (locked host);
  - **128 bytes**: plus A13;
  - **≥ 196 bytes (v2)**: plus the A33 key pair and its cert chain. A v2 tail that does not parse
    falls back to the 128-byte prefix, as before.

  Any other size is now **refused before anything is installed**: `PairingKeyInstaller` throws a
  typed error and writes no key, cursor or latch. Before this change, any other size was installed
  whole as the shared identity key, a pre-SR-3b.4 shape no 1.0.1 host sends. A forged or truncated
  blob could not have passed the ECDH-AEAD anyway; the change removes a path that installed a key
  of the wrong shape.
- **Chunk keys (A5, the CEK amendment in §8.3).** A manifest with no `wrappedCek`, or whose CEK no
  held volume key unwraps, is now **undecryptable**: the chunk decryptor gets no key and every read
  is a clean "not available". Chunks are **never** decrypted under `sharedVolumeKey` directly any
  more. The fallback existed for pre-Phase-0 manifests, which nothing writes.
- **Realm genesis.** `POST /sync/realm` no longer carries the `formatVersion` transition field. The
  relay never read it; its gate is `relayProtocolVersion` (E2e). No relay change.

Also in the re-cut, with no change to this contract:
- **Desktop IPC (A14/T-C-11):** pre-hello and pre-revision peers are refused and the connection closed,
  rather than served on the legacy wire.
- **Relay and commerce SQL:** squashed to one baseline (marker `2026-11-reset`). A database from
  before the reset is refused at boot. The stored columns are unchanged: House Rule #1 still holds,
  and the relay stores the same ciphertext and metadata as before.

No new asset, threat or surface.

## 1. Purpose

State the security properties the system must preserve, the attackers it must preserve them against,
and the assumptions those properties depend on. This document is the contract between protocol
design, implementation, and security review. If the code and this document disagree, one of them is
wrong.

## 2. Core Security Stance

**Only the user and their un-compromised devices are trusted.**

Concretely, this has three consequences that the rest of the document keeps coming back to:

- **The relay is in the adversary set.** Tenshu operates it as an operational fact, but the protocol
  must not assume it is honest. A compromised, coerced, or malicious backend must not reduce the
  security of user data below its encrypted-at-rest baseline.
- **Transport security is for availability, not confidentiality.** TLS and platform certificate
  trust help against casual wire-level attackers, but cryptographic end-to-end protections must hold
  even if TLS is subverted (rogue CA, MITM at a relay operator).
- **Authentication is cryptographic, not password-based.** A password or session token is only
  evidence that a request came from an authenticated session; it is never evidence that the device
  holding it is trusted to read data.

## 3. Security Invariants

Every threat below is evaluated against whether these invariants continue to hold.

- **I1. Confidentiality.** No party outside the user's realm device set can read user data,
  regardless of what they control on the network, the relay, or the storage layer.
  **Carve-out (Mode-A link sharing):** data the user has explicitly published via a share link
  (A17) is readable by any party holding the link, by capability. The carve-out scope is the
  one shared file under that one share, and is bounded by revocation (its retention window —
  see T-S-03). It is the user's deliberate publication act, not a protocol leak.
- **I2. Integrity.** Blocks accepted as authentic by a device originated from a realm device that
  was a member at the time of signing. Modifications by the relay or a non-member are detected.
- **I3. Authorship.** Each block is attributable to a specific signing device. Forged authorship is
  detected.
- **I4. Forward secrecy on revocation.** A device that is revoked from the realm cannot read any
  data created *after* its revocation, even if it retains a copy of every key it ever held.
- **I5. Bounded disclosure on new pairing.** A newly-paired device has access only to what the
  approving user explicitly granted (by default: forward-only).
- **I6. No silent censorship.** A relay that drops or withholds blocks is detectable by the affected
  devices within bounded time.
- **I7. Recoverability from declared loss.** A user who retains their recovery code can regain
  access to a user-controlled subset of their data, even after losing every device. The subset is
  defined by a **recovery manifest** the user manages in the control app: the master identity is
  always included; each volume is opt-in. A user who does not retain their recovery code cannot be
  recovered by any party.
  *Amendment ([`onboarding-low-friction.md`](../proposals/onboarding-low-friction.md) §9.1):*
  the redesigned first-run flow generates the recovery phrase silently and defers user-visible
  capture to a "Set up account recovery" Settings entry (§7.4). I7 still holds in the steady
  state — once the phrase is captured or a second device is paired, recoverability matches the
  pre-redesign invariant. During the deferral window (single device, phrase not captured), loss
  of that one device is unrecoverable: see T-OB-01 in §10.
- **I8. Local minimisation.** Plaintext keys and plaintext user data exist on a client device only
  while in active use; they never hit platform backups, logs, crash reports, or shared caches.
- **I9. No headless escalation.** An operation may run with no user present (OS-scheduled
  background context: no foreground UI, possibly a cold proxy boot) only if its author
  explicitly opted in by carrying the `HeadlessSafe` trait. Operations that require an
  interactive flow — recovery claim, pairing approval, recovery-phrase / key-derivation
  entry, a "tap approve" — never carry it and are therefore unschedulable *by
  construction*, not by convention.
  *Amendment (Phase 5, [`core-background-processing.md`](../proposals/core-background-processing.md)
  §3.2 / §6.4):* introduced with the `ScheduleService`. Enforced **fail-closed**: an op is
  unschedulable *unless* opted in (an allowlist), so a UI-requiring op added later defaults
  to unschedulable rather than slipping through a denylist someone forgot to update. Checked
  at `ScheduleService.schedule(...)` **and** re-checked by the in-process drain loop before
  dispatch (defence in depth — covers wire-deserialised / older-build `ScheduleItem`s whose
  op reference is dynamic). The complete Layer-3 attack surface is auditable as one grep:
  `isHeadlessSafe`.
- **I-CB-1. Plane unlinkability** *(commerce↔relay bridge, `commerce-billing-plane.md` §6).* The
  commerce plane's identity/payment records (A28) cannot be joined to a relay realm (`ownerId`) or
  to ciphertext metadata. *Strong variant (the target):* holds even against compromise of **both**
  planes — the entitlement token is blinded at issuance, so neither commerce ("Alice paid for tier
  T") nor the relay ("some `ownerId` presented a valid tier-T token") — nor both colluding — can
  link Alice to a realm. *Minimal variant (v1 carve-out, `ownerId`-bound token):* holds against
  compromise of **either** plane alone, **not both** — the `account↔ownerId` link (A30) is the
  documented de-anonymisation vector. The relay stays ciphertext-only in **both** variants (House
  Rule #1); I-CB-1 is about the *identity* link, which a forged or breached entitlement still
  cannot turn into content access (I1 is independent — a token grants write-quota, never decryption).

## 4. Trust Assumptions

Explicit yes/no list. If any of these is wrong, the threat model breaks and parts of this document
become invalid.

Trusted:

- **TA1.** Platform CSPRNGs are unbiased and unpredictable to an attacker.
- **TA2.** Platform keystores (iOS Keychain, Android Keystore, macOS Keychain, Windows DPAPI, Linux
  Secret Service) resist attackers who do not have root on the device.
- **TA3.** Chosen cryptographic primitives (X25519, HKDF-SHA-256, XChaCha20-Poly1305, Ed25519,
  SHA-256, BIP-39 or equivalent for mnemonics) are not broken during the lifetime of encrypted data.
- **TA4.** Code-signing and app distribution (App Store review, signed installers) prevent an
  attacker from silently swapping a trusted Tenshu client binary for a malicious one.
  ⚠ **Qualified for the direct Android channel (2026-11-04, §8.23):** an *update* of a downloaded
  APK is protected by Android's signer continuity (only A43 can produce one), but a *fresh* install
  has no prior signer to match, so it trusts whatever key signed the bytes the release bucket (A44)
  served. For that one case TA4 rests on A44's integrity and on the user checking the published
  certificate digest, not on a store's review.
- **TA5.** A human can correctly compare a 6-digit short authentication string (SAS) between two
  screens.

Explicitly not trusted:

- The relay operator, or anyone with access to relay storage or relay network terminators.
- The network path, including any TLS terminator.
- Any device that has been revoked from the realm.
- Any device that is not a current realm device, including devices that were legitimately paired
  but then compromised and not yet revoked.
- The signed metadata of a device (device name, advertised platform) — these are user-facing labels,
  not authenticators.

## 5. Assets

- **A1. Master Identity Private Key.** Root of trust for the user's realm device set. Used to sign
  a device's admission to the realm. Full compromise = attacker can create new realm devices
  indistinguishable from legitimate ones. Held in memory while the user is signed in. On Android
  and Desktop, A1 is re-derived from the recovery code on each session and never persisted at
  rest. On Web (per [`docs/web/architecture.md`](../web/architecture.md) §4.4), the apex
  additionally caches A1 at rest in IndexedDB, wrapped under a WebAuthn-PRF-derived key (Phase 5,
  `MasterKeyWrapper` + `tenshu-sdk-master-keys`), so daily unlock doesn't require the recovery
  code; the wrap key never leaves the authenticator. Browsers without PRF support fall back to
  the desktop/Android lifecycle (in-memory only, recovery code on each session). The wrapped blob
  additionally carries the 24-word phrase's **BIP-39 entropy** (32 bytes, inside the same
  XChaCha20-Poly1305 envelope — the v2 `MasterKeyWrapper` payload) so the web "set up account
  recovery" flow (`Recovery.revealPhrase`, low-friction onboarding §7.4) can re-display the phrase
  after a PRF unlock without re-entry. This adds **no new trust boundary**: the entropy is the
  seed A1 itself derives from, and a wrap-key holder who can open the blob already obtains A1 —
  so carrying the entropy alongside it does not widen what an unwrap discloses. The entropy is
  never persisted in the clear and lives in memory only for the session (web-side
  `JsRuntime.currentEntropy`, same lifecycle as the in-memory master keypair). Joiner devices
  never hold it (they receive derived keys via pairing, not the phrase); v1 (pre-entropy) blobs
  stay valid and reveal resolves `unavailable` until a passkey re-registration upgrades them.
  ⚠⚠ *"Same lifecycle as the in-memory master keypair"* is the invariant, and until **2026-09-14**
  the code met it at neither end. `Recovery.claim` seated the master keypair (via
  `SyncManagerImpl.initialize`) but discarded the entropy it had just decoded, so a recovered
  browser could not reveal its own phrase and wrote a v1 blob at its next passkey registration —
  the pre-v2 state reached by a new route. `claim` now seats it on success, and only when the
  phrase derives the seated keypair. The set of writers should track the set of paths that seat a
  master keypair; that correspondence is the invariant, not the four call sites that currently
  implement it.
  ⚠⚠ **It is not an exact correspondence, deliberately.** A v2 blob carries exactly 32 entropy
  bytes (`MasterKeyWrapper.ENTROPY_SIZE`), and BIP-39 admits 12/15/18/21/24-word phrases yielding
  16/20/24/28/32. A realm whose phrase is shorter than 24 words therefore seats a master keypair
  **without** seating entropy *on the `claim` path*: `claim` declines it, because wrapping a shorter
  one would throw inside `registerPasskey` *after* the WebAuthn credential is persisted.
  ⚠⚠ **The other two setters have no such check, so the behaviour is path-dependent, and the other
  paths are the unsafe ones.** `Session.unlockWithPhrase` and `Realm.create` seat whatever
  `Bip39.decode` returns; for a short-phrase realm `revealPhrase` then *succeeds*, and it is the next
  PRF passkey registration that throws on the 32-byte requirement, after the credential is stored.
  That hazard predates this change and is not fixed by it — `docs/tech-debt.md`, "A phrase shorter
  than 24 words crashes passkey registration on two of three paths". ⚠ Every *production* caller of `Bip39.generateMnemonic()`
  takes its 32-byte default (24 words), so in practice this is a phrase brought in from elsewhere —
  but the function accepts a smaller `entropySize`, so it is not structurally impossible to create
  such a realm.
  ⚠⚠ **The clearing end is still open, and web does not reach the *sealed* state described
  below.** Nothing nulls `currentEntropy` on any path: it outlives both "Lock now" and "Disconnect
  this browser" for the life of the page. Nor would nulling it be enough — sealed means the
  in-memory master-key material is gone, which is `SyncManager.lock()`, and **web dispatches
  `LockRealm` from nowhere**, so A1 and the derived sync keys stay resident either way; each tab
  also owns a separate runtime, so a clear in one leaves the others holding it. Treat the
  sealed-state sentence below as describing Android and desktop until that is fixed —
  `docs/tech-debt.md`, "Web's Lock now does not lock the realm — A1 stays resident", carries all
  three parts.
  A **user-initiated lock** (`SyncManager.lock()` behind the `LockRealm` op — Control's "Lock now")
  purges the in-memory A1 / A13 / derived-key material (and the session recovery phrase) on demand,
  returning the device to the *sealed* state (re-unlock needs the passphrase/biometric wrapper). This
  only **shrinks** A1's in-memory exposure window — the persisted unlock wrapper and the device
  signing key (A4) are untouched, so it adds no new trust boundary and changes no at-rest custody.
  *Amendment (default-headless autoload, [`control-keep-device-unlocked.md`](../proposals/control-keep-device-unlocked.md) §5, Ph1):*
  the "re-derived from the recovery code on each session, never persisted at rest" framing above
  described the state when onboarding **forced a passphrase floor**. That floor is now **optional**.
  On a fresh Android/Desktop realm the default is **headless autoload**: the recovery phrase (the
  seed A1 derives from) is sealed via `SecureStorageDelegate` under the platform's non-exportable,
  hardware-backed keystore key — `AndroidSecureStorageDelegate` under an AndroidKeyStore AES-256-GCM
  key (**StrongBox-preferred**, TEE fallback, no `setUserAuthenticationRequired`), `DesktopSecureStorageDelegate`
  under `DesktopMasterKeyStore` (A21) — and is **not** additionally wrapped behind a user passphrase.
  The OS releases the key **without user interaction after the first device unlock post-boot** (FBE +
  after-first-unlock accessibility), so the realm boots enabled and background sync resumes on its own
  after a reboot with no app-level unlock or notification. Default at-rest protection is therefore
  *device credential (FBE) + app sandbox + hardware keystore* — the **competitor-standard** posture
  (iOS `AfterFirstUnlock`, Android non-auth Keystore) and the same one the web already ships (A1 cached
  at rest under a WebAuthn-PRF key, above). This is **not a new at-rest exposure**: the seed already sat
  keystore-sealed via `storeSecret` before any wrapper was set; the change is that the default no longer
  *also* requires a passphrase. The expert **"Encrypt on unlock only"** hard mode (a later phase) restores
  the passphrase/biometric wrapper (`setUpUnlock`), returning A1 to the sealed-until-unlock lifecycle
  (background sync pauses when locked). The Ph1 **"Require unlock" soft app-lock** is **UI-only** — a
  biometric/device-credential prompt gating *viewing* Control's UI; it never touches key material (keys
  stay headless), so it adds **no cryptographic protection**, only a casual-access / shoulder-surf barrier
  (the WhatsApp/Dropbox app-lock posture). Residual covered by T-K-06 below; the recovery code (never at
  rest by default) + device-revocation remain the backstops for a lost device. ⚠ **Corrected
  2026-08-21:** the parenthetical here read *"GR-7 `Kr` rotation"*, which is **shared-realm** rotation
  — the personal realm has none (see T-K-01). The backstop for a lost *personal-realm* device is the
  relay-side revocation alone.
- **A2. Volume Keys.** Symmetric keys encrypting user data. ⚠⚠ **As-built 2026-08-21: there is ONE
  volume key, and it is not scoped per volume or per epoch.** This entry read *"scoped per volume and
  per epoch"*, which describes a design that was never built: `deriveKeys(phrase)` is
  `Argon2id(entropy) → HKDF → sharedIdentityKey + sharedVolumeKey`, so the volume key is a
  deterministic function of A9 and there is no per-epoch or per-volume dimension to it.
- **A3. Realm Epoch Keys.** ⚠⚠ **Not built, and DECLINED 2026-08-21 — see T-K-01.** The entry read
  *"generation marker used to rotate volume access on revocation"*; no such key exists (the only
  `epochKey` in the tree is `RealmSchemaEpochWriter`, an unrelated schema namespace). The realm
  *epoch* that does exist is a tombstone count used for admission ordering, not a key. Retained as a
  numbered asset so the id stays stable and the decline stays visible.
- **A4. Device Signing Keys.** Per-device Ed25519 keypair. Every block a device publishes is signed
  by its signing key. The device's `deviceId` is **derived from its A4 public key**
  (`deviceIdForPublicKey`; *workstream B sub-amendment*), and the relay refuses any registration
  whose id is not its key's. The relay's `KnownDevicesStore` registers the **A4 pubkey** (not the A8
  pairing pubkey) for each `(ownerId, deviceId)`; this is the value JWT verification on
  `/sync/push` and per-block signature verification on `/sync/changes` resolve against. Pairing
  carries A4 to the relay via `PairingRequest.signingPublicKey`, separate from the
  `PairingRequest.publicKey` field that holds the A8 ECDH key for SAS derivation —
  conflating the two registers the wrong key and breaks JWT auth on every later push.
  *Amendment (Control-on-iOS C4c, [`ios-control-handover.md`](../proposals/ios-control-handover.md) §C4):*
  A4 is now **persisted at rest** via `SecureStorageDelegate` (`SyncManagerImpl.getDeviceSigningKeyPair`
  stores `Base64(pub)|Base64(priv)` in the *secret* bucket — `AndroidSecureStorageDelegate` under the
  AndroidKeyStore, `DesktopSecureStorageDelegate` under `DesktopMasterKeyStore` (A21), iOS
  `IosSecureStorageDelegate` AEAD-sealed (A32)). Before this, A4 was regenerated on every process
  start, so each launch re-registered a fresh pubkey with the relay. The custody bound is therefore
  the platform secret store's (A21/A32); the private key never leaves the device and is excluded from
  iCloud / device transfer where the platform supports it. Residuals: (i) the *first* start after the
  change still rotates A4 once (nothing was persisted before) and re-registers — no worse than the
  prior every-launch behaviour, and the relay re-admits via the master capability, not the stale A4
  entry; (ii) stale `KnownDevicesStore` entries from the pre-persistence era accumulate harmlessly
  (relay auth gates on the *current* JWT, not the orphaned pubkey) — server-side stale-entry GC is a
  noted operational follow-up, not a security gap. The blob is stored in the **per-app** secret bucket.
  *Further amendment (Control-on-iOS C4e-3c, route-1 key hand-off, [`ios-control-handover.md`](../proposals/ios-control-handover.md) §"Route-1 write key custody"):*
  the deferred shared-Keychain custody has now landed. On iOS, route-1 in-process collapse gives the
  co-resident first-party **Drive** app the keys it needs to encrypt + upload sync blocks *itself* while
  it is foreground (so a user-made write syncs instantly rather than waiting for a suspended Control to
  wake — §11.2/§11.5). Control publishes its **A4 device signing key *and* the realm `derivedKeys`**
  (`sharedIdentityKey` for metadata blocks + `sharedVolumeKey` for content chunks) into the **shared
  `app.tenshu.shared` Keychain group** (`RealmKeyMaterialBridge`, items `AfterFirstUnlockThisDeviceOnly`,
  device-bound, excluded from iCloud); Drive reads them cross-app. **This is a deliberate key-custody
  decision** (maintainer-approved, durable shared-Keychain over the ephemeral-hand-off and
  keep-writes-in-Control alternatives): it makes Drive a **key-holding realm device for the first-party
  same-device case only** — the "Drive is keyless" property is preserved for **route 2** (remote proxy /
  third-party apps, which never receive keys and stay on keyless EPC). **Relay exposure is unchanged
  (House Rule #1):** the relay still sees one device identity (A4) and ciphertext blocks; it cannot tell
  which co-resident app authored a block, and no new key reaches it. **New device-exposure delta:** A4
  *and* the realm content keys now sit at rest in a location **two first-party apps** read, and a Drive
  compromise now exposes realm keys where before Drive held none. On a single device this is largely
  academic (both apps share one compromised box; AD3 same-user malware / AD1 disk theft could already
  reach Control's secret bucket), and the trust extension stays **within the user's own first-party app
  group** (one Apple team on-device; bare ad-hoc group on the simulator, C3). The realm
  `derivedKeys` were already persisted per-app on a host/joiner (recovery wrappers / `JOINER_PAYLOAD`);
  this extends that custody to a *second* first-party app, it does not create a new persistence class.
  ⚠ A4 / `derivedKeys` are now **realm key material at rest readable by Drive** — revocation on member
  removal / realm reset must `RealmKeyMaterialBridge.clear()` alongside the existing wrapper purge.
  *Further amendment ([`ios-drive-parity.md`](../proposals/ios-drive-parity.md) P5):* the bridge now
  also carries **A13, the realm's X25519 encryption keypair** — required for the sharing cluster on
  route-1 Drive (contact-invite sealing, shared-realm key unwrap); without it those write-paths fail
  loudly ("Identity key (A13) unavailable"). Same custody boundary and lifecycle as the rest of the
  material (published while unlocked, cleared by `clearDriveSession()`/deprovision, persisted in
  Drive's sealed joiner payload — the slot every pairing joiner already carries A13 in).
  *Further amendment (route-1 adoption in production, [`ios-drive-parity.md`](../proposals/ios-drive-parity.md) P1c):*
  Drive's runtime now **adopts** the handed-off material on launch through the standard joiner path
  (`SyncManagerImpl.initializeWithKeys`), which persists a *second at-rest copy* of the derived keys +
  A4 in **Drive's own per-app secret bucket** (`JOINER_PAYLOAD` / `DEVICE_SIGNING_KEY`, sealed under
  Drive's `IosSecureStorageDelegate` wrap key) — the same persistence class every joiner device already
  has, inside the custody boundary the paragraph above amended. No new readable location beyond
  Drive itself; no relay change. The revocation duty above now extends to Drive's per-app copies —
  **implemented (P2a)**: `ControlSurface.clearDriveSession()` clears the bridge alongside the
  `epc-session` item (the presence token it once held is retired, 2026-11-05), and Drive's shipping gate detects the vanished material on its next
  launch/foreground probe and runs `DriveLocalRuntime.deprovision()` — seals the running graph
  (`SyncManager.lock()`) and purges Drive's at-rest custody (joiner payload, A4 blob, ownerId,
  deviceId + realm latches). On "Forget this device" (`wipeDeviceState`) the clear runs **first**,
  before the device-row retirement wait and the store wipe: cleared last, a sibling that rebuilt
  during the wipe — or after a wipe killed partway — re-adopted the identity being retired; cleared
  first, an interrupted wipe errs toward deprovision. *(S0b,
  [`ios-shared-store-sqlite.md`](../proposals/ios-shared-store-sqlite.md) B.14 (191), 2026-10-23;
  every build since B.22, 2026-11-05: the forget wipes the SQLite shared store for every app
  **before** Control's custody purge, and keeps Control's custody when that wipe did not finish,
  answering "not finished": D3's order, never custody gone over a store still present. The bridge
  is still cleared first, so the apps deprovision as before.)* Residual: the sealed old graph's process-lifetime window (same as
  Control's own "Lock now"); a *relay-revoked* device is additionally closed server-side (its JWT
  stops verifying once purged). ⚠ "Lock now" deliberately does NOT clear the bridge — durable
  custody while Control is locked is the point of route 1; only identity-destroying events clear it.
  *Further amendment (iOS owner sharing, 2026-11-27):* Control also publishes its **commerce session
  token** into the shared group (`CommerceSessionBridge`, service `app.tenshu.commerce.session`, same
  `AfterFirstUnlockThisDeviceOnly`, device-bound items). Without it a co-resident first-party app
  could not share a folder at all: the share realm's allowance (`RealmAllowanceProof`) is granted only
  to a signed-in session, Control keeps its session in its **app-private** bucket, and Drive's share
  realm got `402` on its first write. **Only Control writes it** (an explicit `publishesCommerceSession`
  binding, set in Control's own module). **Every route-1 first-party runtime reads it** — all of them
  declare `app.tenshu.shared` and share the platform module — but only as the fallback session of
  `CommerceRealmEntitlementIssuer` (the realm-allowance request, re-asked on renewal every sync cycle);
  their own `PublisherClient` stays signed out, so no account, billing or deletion surface in them uses
  it, and a process signed in on its own never takes the bridged token. **New device-exposure delta:**
  a compromise of **any** first-party app now also exposes a bearer credential for the user's commerce
  account. With it an attacker can open the billing portal, start a checkout, mint a plan record and
  *request* an account deletion (confirming one still needs the emailed code). Sign-out is local only:
  commerce has no revoke route, so a token already copied out stays valid until its server-side expiry
  (`SESSION_TTL_HOURS`, 30 days). Within Decision C's first-party custody boundary this sits beside
  what those apps already hold (the realm's content keys and A4); no relay or protocol change.
  Lifecycle: reconciled at every Control start (published for a signed-in device, cleared when Control
  has none); cleared on sign-out, account deletion, an unreadable stored session, and with the rest of
  the bridge by `clearDriveSession()` on every identity-destroying event — "Forget this device" also
  removes Control's own session, so the next start cannot republish it. ⚠ Residual: uninstalling
  Control leaves the item in the shared group (Keychain items outlive an uninstall) until the token
  expires; the other apps keep using it for allowance renewals only.

  *Further amendment (first-party route-1 migration, [`ios-first-party-route-1-migration.md`](../proposals/ios-first-party-route-1-migration.md) P2 — key-scope decision **C**):*
  the same route-1 custody now extends beyond Drive to **Fit** (`FitLocalRuntime`, whole-blob
  key material via the same `RealmKeyMaterialBridge`), and by the same recipe to Timeline/Maps as
  they migrate. **Decision C (proposal §4): first-party apps are realm *co-owners* on iOS route-1 —
  there is no inter-first-party-app least privilege.** `RealmKeyMaterial` is one blob carrying the
  whole realm's keys (`sharedVolumeKey` decrypts *all* file content; `sharedIdentityKey` all
  metadata), and it is handed to every co-resident first-party app that adopts, so on one device
  each such app can decrypt any realm content/metadata the others hold (e.g. a route-1 Fit could
  read Drive's file bytes). This was a conscious trade: per-app content scoping is binary (one key
  for the whole content plane) and fights the lens model, and route-1 cannot replicate the
  proxy-mediated per-file permission the Android/desktop separate-process proxy gives (each iOS app
  *is* its own in-process proxy, self-decrypting). **The E2E guarantees are unchanged** — the relay
  still sees only ciphertext + one device identity (House Rule #1), keys live only on
  provisioned-and-adopted devices, and the master key A1 never leaves Control. What is *not*
  provided is defense-in-depth between our own signed apps; true per-file / per-app capability
  (per-app-wrapped CEKs or per-service sub-realms) is a deferred future track, non-negotiable for
  *third-party* apps. The revocation duty above applies per app: each app's shipping gate detects
  vanished bridge material and runs its own `deprovision()` (seal + purge that app's per-app custody
  copies). ⚠ App-Group availability (the shared *replica*) is paid-tier on device; the shared
  *Keychain* key hand-off is free-tier — so the custody exposure (Fit holding realm keys at rest)
  begins the moment Fit adopts, independent of whether the replica is shared or app-local.

  *Further amendment (Home on iOS route 1, [`home-and-mia-apps.md`](../proposals/home-and-mia-apps.md) §8, 2026-10-02):*
  **Home** (`HomeLocalRuntime`, client id `app.tenshu.home.ios`) is another key-holding co-owner
  under Decision C. Once it adopts, Home's process holds the whole `RealmKeyMaterial` blob —
  `sharedIdentityKey`, `sharedVolumeKey`, the A4 device signing key with its device id, `ownerId`
  and the A13 keypair — and keeps the standard second at-rest copy (`JOINER_PAYLOAD` /
  `DEVICE_SIGNING_KEY`) in its own Keychain bucket, `app.tenshu.home.ios.secure-storage`. It never
  holds A1. ⚠ Home's screens are read-only in this slice (devices, hub status, routines, run
  history), and that is a UI and repository restriction, **not** a custody one: the process can
  decrypt, and sign as the device, for the whole realm exactly as Drive can. Same revocation duty:
  Home's shipping gate detects vanished bridge material and runs `HomeLocalRuntime.deprovision()`.
  No relay or protocol change.

  *Further amendment (Mia on iOS route 1, [`mia-query-layer.md`](../proposals/mia-query-layer.md) §19, 2026-10-02):*
  **Mia** (`MiaLocalRuntime`, client id `app.tenshu.mia.ios`) is another key-holding co-owner
  under Decision C. Once it adopts, Mia's process holds the whole `RealmKeyMaterial` blob —
  `sharedIdentityKey`, `sharedVolumeKey`, the A4 device signing key with its device id, `ownerId`
  and the A13 keypair — and keeps the standard second at-rest copy (`JOINER_PAYLOAD` /
  `DEVICE_SIGNING_KEY`) in its own Keychain bucket, `app.tenshu.mia.ios.secure-storage`. It never
  holds A1. ⚠ Mia answers and offers no action in this slice, and `askMia` runs only chains
  `MiaChainValidator` allows; both are limits on that **operation** (A39), **not** on custody: the
  process can decrypt, and sign as the device, for the whole realm exactly as Drive can. Same
  revocation duty: Mia's shipping gate detects vanished bridge material and runs
  `MiaLocalRuntime.deprovision()`. No relay or protocol change.

  *Further amendment (Home on the web, [`web-app-suite.md`](../proposals/web-app-suite.md) §4.H and
  Wave 4 run B, 2026-10-28):* the **Home origin** (`home.tenshu.app`; `home.tenshu.xyz` on the dev
  lab) becomes a reader of the realm's `HomeDevice` / `DeviceState`, `Routine` /
  `RoutineRun` and `HubStatus` rows under F5 (T-CI-09b's web amendment). Unlike iOS route 1 it holds
  **no custody**: no A4 key, no realm key, no replica — the apex runtime holds those and answers over
  the bridge, and the origin reaches exactly the eight `home.*` reads by exact name
  (`web/apex/src/apps/registry/apps/home.ts`, pinned by `gatewayPermissions.test.ts`; no other origin
  may call `home.*`). It is **read-only** below the UI too: the web runtime maps no Home operation, so
  there is no device command, routine write or hub command to reach. The data is the same iOS Home
  reads. ⚠ So XSS on that origin can read device names, rooms and states, routine programs (device
  ids, times, notification text, geofence place ids) and run history — and nothing else. No relay or
  protocol change.
  *Amendment (A4 lifecycle on Forget, 2026-11-12, [`admission-revocation-names-the-capability.md`](../proposals/admission-revocation-names-the-capability.md) §7i.5):*
  **Forget this device replaces A4 in the running process**, not only at rest — Desktop and Android
  Control keep one graph across it, and a forgotten pair left in memory was offered and refused by
  F2′. `SyncManagerImpl` holds `(A4 pair, derived id)` in one reference written under one lock, so
  (i) a **new key is a new id** from the next read (`currentDeviceIdentity` gives signers both from
  one snapshot); (ii) the **old pair is dropped and its private bytes zeroed**; (iii) a new key is
  **persisted before it is published**, at first use and on Forget alike — a persist that fails leaves
  *no* identity held, Forget reports *"new device key NOT saved"* and pairing is refused until a key
  can be written, so no in-memory-only key is ever admitted and then orphaned by a restart (which would stall
  the tombstone-GC quorum and content reclamation — workstream B (iii)); (iv) everything tied to the
  forgotten identity is torn down: pairing sessions (host context, offer / responder, join
  handshakes, their ephemeral keys zeroed) and **every shared-realm runtime** (`RealmRegistry`, each
  holding its own copy of the id and key and an in-memory cursor) — registration refused for the whole
  forget, every runtime unregistered before the store wipe and again after — so nothing pushes under,
  or pulls back into the wiped store for, the identity that left. Relay JWTs and HLC tips are minted
  per call from one `currentDeviceIdentity()` snapshot, so a token never pairs one identity's id with
  the other's key. No relay, wire or stored-shape change (House Rule #1); iOS rebuilds
  its graph after Forget and was not affected.
  *Amendment (web disconnect is resumable, 2026-11-16, [`web-control-plane.md`](../proposals/web-control-plane.md) §3.2):*
  On web, "Disconnect this browser" (`Session.clear({ purgeRealm: true })`) runs the same Forget,
  then wipes the browser-only stores — including A4 custody and the PRF-wrapped A1 blob
  (`tenshu-sdk-master-keys`) — and **only then** clears the session record. A `purgePending` marker
  is persisted before any of it and removed only by that final clear. ⚠⚠ This closes a half-state
  that was reachable by an ordinary reload: the session record used to go first, so a reload during
  Forget's bounded relay wait (up to 8 s) rendered the browser as never-onboarded while A4, the
  wrapped A1 blob, the recovery phrase slot and all A5 rows were still at rest — and that browser
  kept presenting the identity the user had meant to remove. Now the next `Session.detect` that
  finds the marker **resumes the purge at boot** (single-flight across concurrent callers), then
  reloads so no runtime keeps the destroyed identity in memory. The resume is the user's own
  completed decision, not a new trigger: only the confirmed disconnect writes the marker. If the
  resumed purge fails part-way, the marker **stays** and the browser reads `locked`, never
  `firstTime` — clearing it on failure would orphan whatever A1/A4 material the wipe had not reached,
  with nothing left to retry — and there is no reload, so a persistent failure cannot loop; every
  later load and the lock screen's Disconnect retry it. The disconnect also asks the passkey provider
  to drop the dead credential (`signalUnknownCredential`, best-effort; it cannot reach a hardware
  key). No relay, wire or stored-shape change (House Rule #1).
- **A5. User Data.** Stored encrypted both at rest on the relay and at rest on devices.
  *Amendment (synced thumbnails, [`drive-synced-thumbnails.md`](../proposals/drive-synced-thumbnails.md)):*
  a file's `File.Thumbnail` is a **low-resolution derivative of A5** — a small
  preview rendered on the uploading device and stored on the `File` entity, so it
  rides the file's existing **eager** metadata block to every paired device. It is
  protected identically to any other synced field: encrypted under the realm's
  shared identity key, so **the relay still sees only ciphertext (House Rule #1
  preserved)** and learns nothing beyond a marginally larger block (A6 already
  exposes block sizes). No change to the relay's data shape or the sync protocol —
  it is an ordinary value property on an already-`Syncable(Eager)` entity.
  **Device-exposure delta worth recording:** the thumbnail propagates eagerly to
  *all* of a user's devices regardless of that device's per-file sync policy,
  including files a device keeps **online-only** (bytes intentionally not
  retained — `drive-offline-online.md` §4). So a compromised *device* (actor AD1
  disk theft / AD3 same-user malware) that previously held no visual of an
  online-only file now holds its low-res thumbnail at rest. This is the intended
  trade (browsability without bytes) and the thumbnail enjoys the same at-rest
  protection as the rest of the device's synced metadata (A21 on desktop); it is
  not a relay-visibility change. A cap (`MAX_THUMBNAIL_BYTES`) keeps the thumbnail
  metadata-plane-sized so it never spills onto the bulk content channel (A2/A5
  chunk store).
  *Amendment (motion thumbnails, [`photos-video-support.md`](../proposals/photos-video-support.md)
  M3/M4, 2026-09-08):* `File.ThumbnailMotion` is a fourth derivative of A5 — a ~3 s, 256 px,
  **silent H.264 clip** of a video, minted on the uploading device (Android only today) and
  stored like the still classes have been since C7: on the **content plane** under its own
  derived content id, `Syncable(OnDemand)`, so it is sealed chunks plus a manifest and travels
  only to a device that asks. **Relay exposure is unchanged (House Rule #1 preserved):** the relay
  stores one more ciphertext blob per video and learns nothing from its size either, because the
  cap (`MAX_MOTION_THUMBNAIL_BYTES`, 96 KB) is met by construction — every clip costs about the
  same regardless of the footage (its §12.1), so a blob's size does not distinguish a static scene
  from a busy one. No change to the relay's data shape or the sync protocol;
  `RELAY_PROTOCOL_VERSION` is untouched, and `FileService` v10 (M3) fences a peer that has never
  heard of the property. ⚠ **Worth stating rather than implying: a clip is a strictly richer
  derivative than a still.** Three seconds of a private moment disclose more than one frame of it,
  so the first amendment's device-exposure delta applies with more weight — a device that has
  displayed the grid holds short loops of the user's videos at rest, under the same protection as
  the rest of its synced content, and a compromised device (AD1/AD3) that already held the poster
  still gains the motion. The conclusion does not change (both are E2E-sealed and the relay learns
  neither), and the OnDemand strategy bounds it: only a device that actually rendered the tile
  ever holds the clip, and the keeper's ceiling can drop it again — it is one of the evictable
  classes, spent coldest-first (⚠ a blob whose recency the platform cannot report sorts **last**),
  never first by class (its §4.1).
  *Amendment (the `XXLARGE` rung, [`drive-xxlarge-thumbnail-rung.md`](../proposals/drive-xxlarge-thumbnail-rung.md)
  X-1, 2026-09-18):* `File.ThumbnailXXLarge` is a fifth derivative of A5 — a 2048 px JPEG, minted at
  upload on the device holding the bytes and, once a device declares the class, backfilled onto
  older files, stored exactly as the classes above have been since C7: content plane, own derived
  content id, `Syncable(OnDemand)`.
  **Relay exposure is unchanged (House Rule #1 preserved):** one more sealed blob per image, and its
  size band (~0.3–1 MB, capped at `MAX_XXLARGE_THUMBNAIL_BYTES`) tells the relay no more than the
  original's already does. `RELAY_PROTOCOL_VERSION` is untouched; `FileService` v12 fences a peer
  that has never heard of the property.
  ⚠ **The device-exposure delta is the sharpest of the five, and worth stating plainly:** at 2048 px
  this derivative is *legible* — faces, text in a screenshot, a document's body — where 100 px and
  256 px were not. A device that pulls it (a viewer opened the photo there) holds that at rest, under
  the same protection as the rest of its synced content. Two things bound it: the class travels only
  to a device that asks for it by name, and it is **evictable** — the keeper's ceiling (D-20) spends
  it coldest-first, so it is not a permanent accumulation the way an eagerly-synced class would be.
  *Amendment (X-3, 2026-09-18):* **the exposure above is now live on one surface.** Photos declares
  `xxlarge` at launch and its viewer names the class for a photograph opened above 1024 px, so the
  backfill mints it for existing files on a byte holder and any device running Photos can come to
  hold one. What that changes, precisely: the bound *"travels only to a device that asks for it by
  name"* still holds and is now exercised — the ask is a viewer opening one photograph, never a grid
  tile or a feed row, which are capped below the class by `photos-app.md` §33. The second bound —
  evictable, coldest-first — is unchanged and is what keeps this from accumulating.
  ⚠ The web lightbox and Timeline's hero are still to come (X-5, X-6); each widens *which devices*
  hold the derivative, not what the relay sees.
  ⚠ X-3 adds a second read of the same resolver, `File.ViewerPreview`, which renders from the
  original rather than take a stretched rung. It reads local bytes only and publishes nothing, so it
  moves no data to the relay and adds no at-rest derivative.
  ⚠ `FileService` v13 fences a v12 peer **in one direction only**: a v13 app against a v12 proxy is
  refused loudly, while a v12 app against a v13 proxy is admitted (the gate refuses above the current
  version or below the migration floor, and the floor is 1). The stale app simply never asks for the
  property; what it eventually meets is `SchemaPullFence`, whose copy does not name the service.
  *Amendment (mint on view, X-4, 2026-09-18):* a device that opens a photograph nobody minted a
  large rung for may now **download the original and mint the rung itself**, publishing it inline
  (D-19). The residual this adds is one of **timing, not of linkage**: the rung's edge already joined
  it to its original by `holderHash` whoever minted it, so what is new is only that the rung appears
  immediately after that original's `GET` — which marks that read as a **viewer dwell** rather than
  an offline-keeper fetch or a download. ⭐ The maintainer settled D-19 as inline accepting exactly
  that, the alternative being a bounded pending state that cannot be exempt from eviction.
  ⚠⚠ **One sharpening it does add, beyond timing.** Before X-4 nothing in the Photos viewer ever
  resolved `File.Data` — the viewer projected thumbnail relations only. A whole-original chunk-set
  `GET` from a device that does *not* hold the file is therefore a new signal, and a relay that can
  tell a full fetch from a single rung fetch can separate *looked at* from *scrolled past*. The rung
  pull already runs for the composed neighbours, so that signal is blurred by ±1 page; the original's
  fetch is not — it happens only for the page settled long enough to count as looked at.
  ⚠ What it does **not** add: no per-file demand signal syncs (§10.3 is kept), the relay sees the
  same object shapes it already saw, and `RELAY_PROTOCOL_VERSION` is untouched. The op is new but
  carries no new data to the relay — its own parameters never leave the device.
  ⚠⚠ **The download is gated in the proxy, not in the app**: quota first (so an original is never
  spent on a rung the relay would refuse), then a **metered** refusal that only an explicit user
  request lifts. A UI check could not bind another caller, or a network that turned metered after it
  looked. ⚠ iOS wires no metered signal today, so there the gate is open — recorded in
  `drive-xxlarge-thumbnail-rung.md` §9.6 rather than silently accepted.
  *Amendment (iOS route-1 in-process collapse, Control-on-iOS C4e):* on iOS the
  proxy's on-device realm **replica** (the `FileObjectStore` of decrypted `DbEntry`
  rows — A5 user data + A6 metadata at rest) now lives in the **shared App-Group
  container** (`group.app.tenshu.shared`) rather than Control's app-private
  Documents dir, so the co-resident first-party Drive app can read **and write** the
  *same* replica **in-process** (route 1 — Drive runs realm reads/writes directly over
  the shared store instead of routing every op through Control's process; the §11.2/§11.5
  same-device EPC "wake-window" is what this avoids). Because an App-Group container is
  read-write to every member, *write* integrity rests on a **single-writer
  `FileAdvisoryLock`** (`flock`) the writing process holds for the duration of a replica
  mutation, so the two first-party apps take turns rather than tearing each other's
  writes; the lock is the integrity discipline, not a confidentiality boundary (both
  apps are trusted writers within the user's own app group). **Relay exposure is unchanged
  (House Rule #1 preserved):** the replica is device-local; nothing new is sent to
  or visible to the relay, no key material is shared (the at-rest blob is OS-protected
  plaintext, *not* app-encrypted — the sync-block crypto plane stays upstream at
  ingest, and decoding needs no key), and the sync protocol / relay data shape are
  untouched. **Device-exposure delta worth recording:** the realm's at-rest
  plaintext metadata is now in a container shared between **two first-party apps**
  (both the user's own, signed under one team on-device; bare-group ad-hoc on the
  simulator) rather than one app-private container. On an uncompromised device this
  is invisible — both apps belong to the user. On a compromised device, actor AD3
  (same-user malware) / AD1 (device theft) that could already read one first-party
  app's container gains nothing materially new by the two apps sharing one; the
  trust extension is deliberate and stays *within* the user's own first-party app
  group. No new relay-visibility, no new key custody.
  *Amendment (iOS shared replica on SQLite, [`ios-shared-store-sqlite.md`](../proposals/ios-shared-store-sqlite.md),
  S0b-4, 2026-11-01; on every build since B.22, 2026-11-05, with no switch):* the route-1 shared
  replica moves from the one-file-per-object `FileObjectStore` to a single SQLite database, `replica/objects.db` (with
  SQLite's `-wal` and `-shm`), in the same App-Group container (`group.app.tenshu.shared`). The rows
  are the same `DbEntryCodec` plaintext as before (A5 user data + A6 metadata at rest, decodable
  without key material). **Write integrity** now rests on SQLite's own locking and transactions
  instead of the advisory `flock`: every store access is one SQLite transaction holding the database
  write lock, a multi-row change is atomic against a crash, and a sibling never observes part of
  one; a replacement of the store (a wipe, a migration) moves a random epoch that fences every other
  process's handle before it can write. As before, the lock is an integrity discipline among trusted
  first-party writers, not a confidentiality boundary. **At rest:** the `replica/` directory and the
  store's files are set explicitly to `NSFileProtectionCompleteUntilFirstUserAuthentication`
  (previously the unasserted default) and the directory excluded from backup
  (`NSURLIsExcludedFromBackupKey`), both read back **at every open**, and the store is not handed
  out without them; `files/`, `upload-staging/` and the HLC watermark `sync-hlc/` beside it get the
  same two flags at every open (best effort, retried). The replica is unreadable before the first unlock after
  boot and readable afterwards while locked, which background wakes require and which matches the
  `AfterFirstUnlockThisDeviceOnly` class of the realm keys those wakes use (A1, A4 route-1
  amendments). **The old store is reset, not drained** (the maintainer's decision, that doc's B.22,
  2026-11-05, superseding S0b-4's drain-proven cutover of B.20): no iOS build had reached a user,
  and the only phones holding the shared `FileObjectStore` were test phones carrying test data. So
  whichever first-party process launches first, under the file store's `flock`, renames the old
  `objects/` aside **with** its watermark `sync-hlc/` and S0b-4's leftovers (a done mark keeps any
  app from making a file store again), deletes them in the background, and the SQLite store
  re-pulls from the relay (cursor 0). ⚠ **Accepted loss:** anything only that test phone held (an
  outbound item not yet pushed) is gone with it; this is a one-time step for those phones, never a
  path a shipped user's data takes. `files/` (content-keyed) and `upload-staging/` (sealed chunks by
  ref) stay. A reset that cannot complete (its `flock` busy past a 300 ms bound, a rename refused)
  leaves that launch on a retryable not-ready stand-in, never on the SQLite store beside the old
  watermark and never on the file store, which no build runs any more (B.22.6 (427), (432)).
  **Relay exposure unchanged (House Rule #1 preserved):** device-local only; no key material, sync
  protocol or relay data shape changes.
  *Amendment (the 1.0.1 re-cut, that doc's B.22.9, 2026-11-05):* the launch reset above, its done
  mark and `FileObjectStore` itself are **deleted**. Every test phone is cleared at the operational
  reset and every app re-ships as 1.0.1, so no build reads, writes or removes `objects/`. ⚠ A
  leftover from a pre-1.0.1 build is therefore never removed by code: an `objects/` stays in the
  container, unread, at its old protection and backup flags until every app is deleted; a
  `sync-hlc/` is where the SQLite store keeps its live watermark, so an old one would be adopted and
  over-state what the new store holds (the forged tombstone-GC acknowledgement the reset guarded
  against, T-T-08). That is why test phones are wiped by hand and no pre-1.0.1 build may be installed
  beside a newer one. Relay exposure unchanged.
  *Amendment (durable iOS content cache, [`ios-fit-timeline-maps-parity.md`](../proposals/ios-fit-timeline-maps-parity.md)
  P4):* the same C4e trust extension now also covers **content bytes**, not only the
  metadata replica. iOS bound an in-memory `FileDatabase`, so every decrypted byte —
  Drive's plaintext cache, Timeline's keep-offline files, a downloaded map region —
  lived only in RAM and died with the process; `IosFileDatabase` writes them to a
  `files/` directory in the **same App-Group container** as the `objects/` replica
  above. **This is a durability fix whose privacy delta is exactly the one already
  accepted for the replica**, one plane down: the plaintext is OS-protected at rest
  (Data Protection, no app-layer encryption — the sync-block/content-chunk crypto
  plane stays upstream at ingest) and readable by the user's other first-party apps
  in the group, which is the co-owner posture route-1 chose deliberately
  (`ios-first-party-route-1-migration.md` P0-C: `sharedVolumeKey` is realm-level and
  every first-party app already holds it, so an app that can read the cache could
  have decrypted the same bytes itself). **Relay exposure unchanged (House Rule #1
  preserved)** — device-local only; no key material, sync protocol or relay data
  shape is touched. **Device-exposure delta worth recording:** plaintext user data
  that previously survived only until the app was killed now **persists on disk**, so
  AD1 (device theft, mitigated by device-lock Data Protection) and AD3 (same-user
  malware) reach content they would previously have found only in a live process's
  memory. That is the same trade Android and desktop already make — a cache that does
  not survive a restart is not a cache — and it is what makes keep-offline honest
  rather than a button that silently forgets. The eviction half landed 2026-08-03
  (`retention-quota-model.md` Face B): the keeper's sweep enforces a free-disk floor
  by default and an opt-in byte ceiling, evicting unpinned content coldest-first.
  That *reduces* at-rest exposure relative to the unbounded cache described above —
  plaintext now has a maximum lifetime on disk rather than only a maximum size.
  *Amendment (durable desktop content cache):* the same change on desktop Control, one
  day after iOS and for the same reason. Desktop had inherited `InMemoryFileDatabase`,
  so decrypted content lived only in RAM and was re-fetched from the relay after every
  launch; it now writes to `<data-dir>/content/`, beside the `objects.db` replica whose
  at-rest posture A21 already records. **The delta is smaller here than on iOS**: no
  container is shared with another app (desktop Control is app-private), so this is
  purely "plaintext that used to die with the process now persists on disk" — AD1
  (device theft, mitigated by the OS's own full-disk encryption: FileVault, BitLocker,
  LUKS) and AD3 (same-user malware) reach content they would previously have found only
  in a live process's memory. That is the trade Android has always made, and the same
  one the hub made explicitly at H3 (§8.15 / T-C-17) with the *same* implementation —
  `JvmFileDatabase` is now shared by both. Relay exposure unchanged (House Rule #1):
  device-local only; no key material, sync protocol or relay data-shape change.
  ⚠ The cache was bounded only by free disk when this landed; eviction followed on
  2026-08-03 (`retention-quota-model.md` Face B) — a free-disk floor on by default
  plus an opt-in ceiling, both evicting unpinned content coldest-first. No new
  exposure: eviction only ever *removes* plaintext.
  *Amendment (iOS inference stores leave the App Group, [`ios-on-device-inference.md`](../proposals/ios-on-device-inference.md)
  §3.1 / §13, PIO-7 PR-3, 2026-10-07):* a **narrowing** of the C4e extension above. Until this
  change every route-1 process bound the device-local inference stores — the image-vector log, the
  face-template log (A40) and the model bytes — over the shared `IosFileDatabase`, so derived
  content of A5 would have sat in the **App-Group container**, written by whichever first-party
  process resolved it. Now exactly one app (Photos) owns them, in **its own container**
  (`<Application Support>/photos-private`), and every other iOS graph, Control's included, binds stores
  that hold no file database: they open nothing, write nothing and clear nothing in the shared
  container. The logs were empty on every shipped build (no iOS build binds a backend), so nothing
  moves; this fixes where the first vector will land. **What changes for an attacker:** AD3 code
  running as another first-party app no longer reaches the vectors through the group container; it
  would need Photos' container. AD1 is unchanged (Data Protection at rest, no app-layer encryption,
  as for the content cache above). **Two properties the private location adds:** the directory is
  marked excluded from backup, so vectors, weights and (later) templates never enter an iCloud or
  Finder backup — ⚠ **and this fails closed**: the flag is set with its error read and then read
  back, and a directory on which it cannot be established is never written to (the stores read as
  empty, refuse to store anything and stay unusable). What such a directory **already holds** is
  removed first, the model weights and their index included: without the flag it is being backed
  up as it stands. A purge that could not finish is retried at every access to those stores, and
  when a consent withdrawal asks the template store what it holds, until nothing is left; so a
  later wipe, withdrawal or deprovision removes what the first attempt could not; and the model index moved out of the Keychain to sit beside the bytes, so nothing
  about inference outlives an uninstall. ⚠ **What the move costs, and how it is paid:** the
  realm-wipe hook runs in the process that observes the wipe, and a reset made from Control while
  Photos is not running no longer reaches Photos' stores. They carry a **stamp of the realm they
  were built for** (the owner id and, since 2026-11-10, the shared store's `meta.epoch`), checked
  at install, on every return to the foreground, at the start of every index pass and before
  every `photosLike`; a mismatch cancels a running pass and clears the vectors and templates
  before anything reads them, and the stamp is rewritten only after both clears return. The same
  check, under the same lock, then applies the runtime fingerprint (model archive, OS build,
  compute units, preprocessing revision), so a query or a pass that reaches the stores before the
  launch-time check has run cannot read or extend vectors made under another one. ⚠ The
  templates' fingerprint is **not** that one: since F5 it is a custody of the face pair's own,
  which clears templates only (A40, *Faces on iOS route 1*).
  ~~⚠ **Residual, accepted until S0b-1:** a reset that keeps the owner id is not seen by the stamp.~~
  ✅ **Closed 2026-11-10:** the stamp carries the shared store's `meta.epoch` beside the owner id, so a
  reset that keeps the owner is a mismatch and clears before anything reads (A40's iOS paragraph
  states the rules: an epoch that cannot be read refuses the asker and is never "unchanged", and it
  stops no running pass, which continues under its start's answer — the accepted check-to-read gap). ⚠ **Residual:** stale vectors
  stay on disk, unread, for as long as Photos is not launched after a reset. **Relay exposure
  unchanged (House Rule #1):** device-local only; no key material, sync protocol or relay data
  shape is touched, and no schema'd row is reshaped.
  *Amendment (Android Auto Backup opt-out):* Control sets `android:allowBackup="false"` so its
  app-private ObjectStore replica (`files/objects.db` — A5 user data + A6 metadata at rest) and any
  cached content bytes in `files/` are **excluded from Android Auto Backup and device-to-device
  transfer** — they never reach the user's Google cloud, where they would otherwise survive an app
  wipe and re-hydrate stale files on reinstall/transfer (a data-durability *and* privacy gap: A5/A6
  plaintext-at-rest sitting in a third-party cloud). The prior `data_extraction_rules`/`backup_rules`
  excluded only the secret store, not the ObjectStore; `:drive-android` already set
  `allowBackup="false"`. Relay exposure unchanged (House Rule #1 preserved) — device-local only.
  *Amendment (in-app video playback, [`drive-content-preview.md`](../proposals/drive-content-preview.md)
  §5 Phase 4):* a video opened for playback is materialised as a **transient decrypted
  plaintext file** in the app-private temp dir (`java.io.tmpdir`, the app cache on
  Android — sandboxed, not external/shared storage), because the platform player
  (`VideoView`/`MediaPlayer`) seeks against a file path, not a memory blob. The file is a
  full plaintext copy of one A5 object for the duration of playback and is **deleted when
  the viewer leaves the back stack** (`FilePreviewViewModel.release`, was `VideoPreviewViewModel.onCleared`). **Relay exposure
  is unchanged (House Rule #1 preserved):** nothing is sent to or visible to the relay, no
  key material is involved, the sync protocol / relay data shape are untouched — the bytes
  were already decrypted client-side via the same `getRemoteFile` path images and PDFs use;
  the only delta is *where* the plaintext lives (disk, briefly) rather than memory.
  **Device-exposure delta worth recording:** a compromised device (AD1 disk theft / AD3
  same-user malware) could observe the plaintext video on disk during playback, and — until
  the delete runs (or after an OS kill that pre-empts `onCleared`) — briefly afterward. This
  is the same class of exposure as macOS's File Provider transient plaintext materialisation
  (§intro) and is the accepted cost of native playback; it is bounded to app-private storage
  and to the playback window. Desktop has no player, so it never materialises the file. ⚠
  Hardening not yet done: explicit exclusion from OS backups/indexers, and best-effort
  deletion on next launch for files orphaned by an OS process kill.
  *Amendment ("open in another app", [`drive-content-preview.md`](../proposals/drive-content-preview.md)
  §6 Decision D3):* the fallback preview for a file Drive can't render in-app (documents,
  archives, unhandled types) offers an **Open in another app** action that materialises the
  **same** transient decrypted plaintext temp file (`writePreviewTempFile`, app-private cache)
  and then **hands it to a third-party app** via the OS — Android through a `FileProvider`
  `content://` URI on an `ACTION_VIEW` chooser, desktop through `java.awt.Desktop.open`. Two
  deltas beyond the video case: (1) the plaintext is **deliberately disclosed to another
  app** the user picks — a *user-initiated* hand-off, not an automatic one; once opened, that
  app holds its own copy outside Drive's control (the same trust step as any OS "share / open
  with" on any platform). (2) On Android the temp file is briefly reachable by the chosen app
  via a **per-launch** read grant (`FLAG_GRANT_READ_URI_PERMISSION`) through a **non-exported**
  `FileProvider` whose root is scoped to the app cache dir (`<cache-path>`) — no broad or
  persistent URI exposure, no other app can enumerate it. **Relay exposure is unchanged (House
  Rule #1 preserved):** nothing reaches the relay, no key material is involved, the bytes were
  already decrypted client-side via the same `getRemoteFile` path; the protocol / relay data
  shape are untouched. The temp file is deleted in `FilePreviewViewModel.release` (was `OpenExternallyViewModel.onCleared`; same
  ⚠ orphan-on-OS-kill caveat as the video case above).
  *Amendment (streaming preview / D2b, [`drive-streaming-preview.md`](../proposals/drive-streaming-preview.md)
  §3.5/§4/§5):* for **streamed** video the whole-file decrypt-to-temp above is **replaced** by an
  on-demand seekable source: the player reads byte *ranges* through a proxy file descriptor whose
  `onRead` calls `ReadContentRange`, decrypting only the chunk(s) a range touches. **This is a net
  *reduction* in A5 disk exposure, not a new one:** the whole-file plaintext **never lands on disk**
  for a streamed video — Control holds only a bounded few decrypted 2 MiB chunks in **memory** (an
  LRU, `StreamingContentSession`) and Drive holds a single read's bytes transiently in memory; the
  D2a temp file (and its orphan-on-OS-kill caveat) does not exist on this path. API < 26 falls back
  to the D2a temp file (its amendment above still applies there). **Integrity delta worth recording
  (§4):** because a seek reads chunk K without 0…K-1, the up-front whole-file `wholeFileHash` +
  truncation gate the reassemble path enforces **cannot** hold for the streaming consumer; it is
  **relaxed** for render-only playback. Every byte surfaced is still individually authenticated to
  the right position of the right file — per-chunk `cipherHash` + the XChaCha20-Poly1305 AEAD tag +
  the AAD `(fileId, chunkIndex, chunkCount)` position-binding are enforced on **every** read (a
  relay serving wrong/flipped/reordered/cross-file-spliced bytes is caught). The whole-file gate
  stays the contract on the reassemble path (open-externally, download-for-offline — anything that
  produces a durable whole-file artifact). **Relay exposure is unchanged (House Rule #1 preserved):**
  the chunks ride the **same** content store + ops the reassemble read already used; no new
  transport, no relay-visible data, no key material crosses, the sync protocol / relay data shape
  are untouched — the only delta is *when* + *how much* is decrypted (a range on demand vs the whole
  file up front). *S4 consumer note:* on Android the streaming session reaches `VideoView` via a
  `content://` provider (`StreamingVideoProvider`) declared `exported="false"` +
  `grantUriPermissions="false"` — the uri is opened only by Drive's **own** process
  (`MediaPlayer.setDataSource(context, uri)` calls `ContentResolver` in-process, then passes a raw
  fd to the media server), so the provider grants no third party access and **adds no exposure
  surface** beyond the in-app decrypted bytes the player already handles (contrast the D3
  open-externally FileProvider above, which *deliberately* discloses to a third-party app).
  *S7 iOS consumer note ([`ios-drive-parity.md`](../proposals/ios-drive-parity.md) S7):* the same
  streaming contract now backs iOS video — a Swift `AVAssetResourceLoaderDelegate` fulfils each
  `dataRequest` by pulling ≤256 KiB ranges through the shipped `ReadContentRange` op (only the
  touched chunks decrypt, in the proxy session's bounded LRU), replacing P4's D2a whole-file
  decrypt-to-temp for video. Like Android S4 this is a **net *reduction* in A5 disk exposure**: no
  whole-file plaintext temp exists on the streamed path — only a transient ≤256 KiB range crosses
  into Swift (as `NSData`) per read, plus the bounded decrypted-chunk LRU in the proxy (which under
  route-1 is Drive's own in-process proxy). The custom-scheme `AVURLAsset` is played only by Drive's
  own `AVPlayer` — no third-party disclosure (contrast D3). The D2a temp-file path remains the
  offline/open-fail fallback (its amendment above still applies there). **Relay exposure unchanged
  (House Rule #1 preserved):** the ranges ride the same content store + ops the reassemble read used;
  no new transport/endpoint/relay-visible data, no key crosses, protocol / relay shape untouched.
  *Amendment (iOS route-1 background upload / O3-B, [`ios-drive-parity.md`](../proposals/ios-drive-parity.md)
  P3b):* on iOS a bulk upload's already-sealed content-plane chunks are **staged to files** in the
  shared App-Group container (`upload-staging/`) and transferred to the relay content store by a
  background `URLSession` (out-of-process `nsurlsessiond`), so a transfer survives the app being
  suspended or terminated. **This is a transport change, not a new key custody or content-key
  exception.** The route-2-era O3 write-up
  ([`ios-proxy-architecture.md`](../proposals/ios-proxy-architecture.md) §9.5) framed background
  upload as needing a *content-key exception* because Drive was then a key-less EPC client; route-1
  already made Drive a **key-holding realm device** (the A4/A5 route-1 amendments above), so it
  already encrypts chunks under a per-content CEK and PUTs blobs from its own process today (P3a,
  foreground). P3b changes only *how* those already-sealed bytes reach the relay. **New at-rest
  surface:** transient **opaque AEAD ciphertext** in the App-Group container for the life of the
  transfer — the *same* posture as the ObjectStore replica already there (both device-local, both
  readable only within the user's own first-party app group). **Nothing else sensitive is staged:**
  no key and no bearer token — the durable journal holds only content-addressed `blob-<sha256>` refs,
  and the device-signed JWT (A4) + entitlement headers are **re-minted per (re-)enqueue**, never
  persisted (a JWT baked into a background task can expire before `nsurlsessiond` runs it → the 401
  re-mint path). **Relay exposure is unchanged (House Rule #1 preserved):** the chunks ride the
  **same** `PUT /sync/content/{ref}` content store + `blob-<sha256(ciphertext)>` refs the foreground
  path already used — no new endpoint, no relay-visible plaintext, no key crosses, the sync protocol
  / relay data shape are untouched; the only delta is the transport (a background session) plus a
  transient ciphertext staging file. **Device-exposure delta:** AD1 (disk theft) / AD3 (same-user
  malware) could observe the staged *ciphertext* until the transfer acks and the file is deleted —
  but it is AEAD-sealed and useless without the realm keys those actors would separately need, so it
  adds nothing material beyond the replica already in the container. ⚠ Live survives-suspension
  behaviour is hardware-only (the P7 on-device pass), like P6a's BGTask.
  *Amendment (calendar reminders on a lock screen, [`calendar-app.md`](../proposals/calendar-app.md)
  §4.3 gap 2 / Q10; CA-5b):* an event reminder puts **event text on a lock screen** — the title and
  location of an A5 row, rendered by the OS to whoever can see the device, without unlocking it.
  This is a **deliberate disclosure**, and the same class as the transient decrypted previews above:
  the whole point of a reminder is to be legible before you pick the phone up. **Relay exposure is
  unchanged (House Rule #1 preserved):** nothing is sent to or visible to the relay, no key material
  is involved, and the sync protocol / relay data shape are untouched — the text was already
  decrypted client-side. The delta is *where* a fragment of one A5 row is rendered, and to whom.
  **Adversary delta:** **AD1** already names the shoulder-surfer, but until now that adversary had
  to *hold* the device to reach anything. A reminder is the first Tenshu surface that discloses a
  fragment of A5 to someone who only has **line of sight to a locked screen** — no possession, no
  unlock, no malware. AD2 (a motivated individual with proximity — an ex-partner, a stalker) gains
  the most, because for them repeated glances at a lock screen are a realistic collection method.
  Adversaries who already hold or have compromised the device gain nothing new: they reach the whole
  store regardless.
  **Mitigation — the `Calendar.sensitive` flag (Q10):** a calendar marked sensitive yields reminders
  with **no event text whatsoever** — a fixed generic title, an empty body, and no calendar name
  (which would itself name the category the flag exists to hide). ⚠ Default is *show*, decided
  deliberately: a reminder that will not say what it is for reads as broken, and a default nobody
  understands is a default nobody keeps. ⚠⚠ **Redaction is applied where the reminder is
  *composed*, not where it is displayed** (`ReminderPlanner`), and that is load-bearing rather than
  stylistic: on Apple platforms the OS is handed finished notification text days in advance and the
  app never sees it again (§4.6), so a display-time redaction would be structurally unable to fire.
  ⚠ The **location** is redacted with the title — "Oncology, 3rd floor" says everything the title
  would. ⚠ The notification's **tap payload** carries event and occurrence *ids only*, never the
  title, so a redacted alert cannot smuggle its text back through a `PendingIntent` extra; and
  reminders use **one** channel for all calendars rather than one per calendar, because a
  per-calendar channel would list the calendar's *name* in the OS settings UI — the same disclosure
  by another route. ⚠ Alerts are posted
  `VISIBILITY_PRIVATE` — set explicitly rather than inherited, so the user's own OS-level "hide
  sensitive notifications" setting can redact them, and so a future platform default cannot silently
  un-redact every alert Tenshu posts. **Not yet closed:** a global "hide all details on the lock
  screen" control — the per-calendar flag is the only granularity today.
  *Amendment (calendar export to a file, [`calendar-app.md`](../proposals/calendar-app.md) CA-6b):*
  exporting a calendar writes a **plaintext `.ics`** — every event's title, location, notes, times
  and recurrence, plus whatever the lossless `EventSource` sidecar preserved from an earlier import
  — to a destination the user picks, **outside the app's storage and outside Tenshu's control**.
  This is the same class as D3's *open in another app* above and is scoped the same way: a
  **user-initiated, one-file hand-off**, never automatic, never a background copy. Once written the
  file is an ordinary document — it can be backed up to a cloud, mailed, or read by any app with
  storage access, and Tenshu can neither track nor revoke it. That is what an export *is*, and it is
  the point: a calendar you cannot take out is a calendar you are locked into (§2 item 10, "the
  migration story"). **Relay exposure is unchanged (House Rule #1 preserved):** nothing reaches the
  relay, no key material is involved, the rows were already decrypted client-side, and the sync
  protocol / relay data shape are untouched.
  **Delta beyond D3, and it is the one worth recording:** D3 discloses **one file** the user had
  already opened; an export discloses **a whole calendar at once**, and it is *durable* rather than
  transient — there is no `onCleared` that deletes it. It is also the first Tenshu surface where the
  `Calendar.sensitive` flag does **not** apply: the flag redacts *reminders*, and an export is the
  user deliberately asking for the full text. Marking a calendar sensitive and then exporting it is
  not a contradiction the app should silently resolve — but it does mean `sensitive` must not be
  read as "this calendar never leaves in the clear".
  ⚠ **Scope of the OS grant.** On Android the destination comes from the Storage Access Framework
  (`CreateDocument`), so Calendar holds a write grant to **that one file** and declares **no storage
  permission at all** — the alternative (a `WRITE_EXTERNAL_STORAGE`-style path) would put every file
  on the device in reach for the sake of one. Desktop writes through the user's own file dialog. The
  **import** direction is the mirror (`OpenDocument`) and discloses nothing: it reads one file the
  user chose into the encrypted store.
  **Not yet closed:** no warning is shown before an export names a sensitive calendar, and there is
  no export-to-encrypted-archive option. Both are UI, not protocol.
  *Amendment (calendar subscriptions, [`calendar-app.md`](../proposals/calendar-app.md) §2.4 / Q9;
  CA-7):* subscribing to a remote `.ics` — a holiday feed, a fixtures list, school terms — makes
  Calendar **reach a third party on a schedule**, which nothing else in Calendar does. ⚠⚠ **The
  disclosure runs the other way from every A5 amendment above.** Those disclose the user's *data*
  outward; this one discloses **who and where the user is** to a publisher who was not previously
  in the picture: their IP address, an approximate location from it, that they hold this particular
  calendar, and — from the fetch cadence — roughly when their devices are awake. Nothing of the
  user's own calendar is sent; the request is a bare conditional `GET`.
  **Relay exposure is unchanged (House Rule #1 preserved):** our relay never sees the fetch, the
  events land in the ordinary encrypted store, and the sync protocol / relay data shape are
  untouched.
  **Consent shape, and why there is no global toggle:** Q9 settled this as **per-subscription
  opt-in**, and *creating a subscription is the consent* — there is no ambient behaviour to
  consent to, because a user with no subscriptions makes no requests. Removing one stops it
  permanently; **pausing** (`CalendarSubscription.enabled = false`) stops the egress while keeping
  the events already fetched, which is the setting for someone who wants the holidays but not the
  traffic. Contrast `PlaceGeocodingControl`, which *is* a global gate — correct there because the
  behaviour it governs (enrichment on capture and on import) happens without a per-item act.
  ⚠⚠ **The subscription row syncs; the fetch does not.** A feed added on the phone appears on the
  laptop, and **each device fetches for itself** — so the publisher sees one IP per device, not
  one per account. Nominating a single fetching device would need an election this design does not
  have, and the events converge through the sync plane regardless. The add-subscription copy has
  to say this; a user who assumes one device fetches on behalf of the rest has assumed wrong.
  ⚠ **HTTPS only, and `http://` is refused rather than upgraded** (`normalizeIcsUrl`). A silent
  upgrade would claim a guarantee we cannot make if the host does not serve TLS, and a calendar
  fetched in the clear discloses its *contents* to every hop — a far stronger disclosure than the
  IP the user agreed to. `webcal://` is accepted and rewritten to `https`, because it is what every
  publisher's *Subscribe* button emits and is not a distinct protocol.
  ⚠ **On Android the fetch is Control's, never the app's** — Calendar's manifest strips `INTERNET`
  and keeps it stripped; the `RegionDownloader` shape. On iOS route 1 every first-party process
  assembles the same proxy graph, so the refresh runs in whichever one drains the schedule
  (Calendar, Control or another Tenshu app) — still a direct fetch to the publisher, which the
  relay never sees. ⚠ No credentials and no cookies ride with it: a
  calendar feed is a public document, and one that needed a secret would be a different feature
  with a different consent conversation. ⚠ An `ETag` is sent when known, which makes the common
  case a 304 that transfers no calendar and tells the publisher *less* than a full `GET` would.
  **Not yet closed:** the fetch is direct, so there is no way to subscribe without revealing the
  IP (a relay-side fetch would fix that and would break HR#1 in the process — it would put a
  user's calendar interests on our server); and nothing bounds how often a user may add feeds.
  *Amendment (iOS damaged-store copy and export, [`ios-shared-store-sqlite.md`](../proposals/ios-shared-store-sqlite.md)
  §6 step 4 `CORRUPT`, Appendix B.18, Q47; behind the off-by-default SQLite switch):* when the
  route-1 shared replica is found corrupt (`replica/CORRUPT`), **Control-iOS keeps one copy of the
  damaged store aside** in `replica-damaged/<UTC timestamp>/`, in the same App-Group container,
  and offers **"Export damaged data"**: the system share sheet over that copy's files. The copy is
  the replica itself — A5 user data and A6 metadata of **every first-party app's** rows, as
  `DbEntryCodec` plaintext, decodable without key material (the C4e posture above) — so it is the
  largest single disclosure any Tenshu export makes. It is scoped like the calendar export: a
  **user-initiated hand-off to a destination the user picks**, never automatic. **Relay exposure
  unchanged (House Rule #1 preserved):** the copy is made and read on the device only, nothing
  uploads it, no code path reads it again, and no key material, sync protocol or relay data shape
  is touched. **At rest:** `replica-damaged/`, its `.partial` and every copied file are set
  explicitly to `NSFileProtectionCompleteUntilFirstUserAuthentication` and the directory to
  `NSURLIsExcludedFromBackupKey` (read back), the class §2.4 (D3) chose for the replica; a copy
  whose class or exclusion cannot be set is not made. So the copy is never *less* protected than
  the store it preserves (whose own explicit flags land with S0b-4) and is never in an OS backup
  (T-C-04). **Device-exposure delta worth recording:** for as long as the copy exists the
  replica's plaintext is on disk **twice**, so AD1 (device theft, mitigated by Data Protection)
  and AD3 (same-user malware) reach the same data in two places; the bound is one complete copy
  plus one unfinished `.partial`, and for a moment two complete copies (a newer one replaces the
  older only once it is final). ⚠ **Every app in the App Group can read the copy**, as it can read
  the replica itself: the co-owner posture of A4's Decision C, so nothing new is exposed to them.
  It is removed by the user's **"Delete the copy"** in Control (with a confirmation), by Control's
  forget once the store's marker is gone (the forget's confirmation says so first), and when the
  user deletes every Tenshu app (the container goes, D8's recovery). It is deliberately **not**
  removed after an export, which cannot be confirmed to have landed.
  **Once exported** the file is outside Tenshu's control, as any export is: it can reach a cloud,
  a mail or a Mac, and it carries every app's rows in the clear, not one calendar. That is the
  point of it — a damaged store the user cannot take off the phone is data the reinstall destroys
  — and the cover says what it holds before the share sheet opens. The share sheet excludes the
  pasteboard, which would reach the user's other devices by Universal Clipboard with no destination
  chosen. **Not yet closed:** no export-to-encrypted-archive option (⭐ decided by the maintainer
  2026-10-30, Q51: not for now).
  *Amendment (copying a calendar from the OS calendar store,
  [`calendar-external-sources.md`](../proposals/calendar-external-sources.md) CX-1):* *Copy from
  this phone* reads one calendar out of Android's calendar provider — a Google, Exchange or DAVx5
  account's events — and writes them into the ordinary encrypted store as an editable copy. The
  flow is **inbound**: nothing leaves the device and no request is made (the read is a local
  `ContentResolver` query; the network stays Control's, HR#1). Recorded anyway, because it changes
  *where the user's data may end up*: a calendar that lived in one account on one phone is now
  **replicated, decrypted, to every device in the realm** — a work calendar can land on a personal
  laptop. That is the purpose of the feature, so it is a disclosure *to the user's own devices*,
  not to a third party; the sheet says it copies "into Tenshu", and the user picks each calendar.
  ⚠ **Scope of the OS grant.** `READ_CALENDAR` is declared by **Calendar**, not Control, and asked
  for at the one button that uses it; it covers *every* calendar the provider holds, but only the
  calendar the user taps is read. No `WRITE_CALENDAR`: the copy is one-way by decision (D1), so
  Tenshu can never alter the source. ⚠ No credential is involved — the OS's own sync adapter did
  the sign-in — which is the reason the OS store comes before any direct sign-in (D2); the direct
  sign-ins (CX-3/CX-4) will hold OAuth tokens and owe their own amendment. **Not yet closed:**
  nothing distinguishes a managed (MDM) work calendar from a personal one before copying.
  *Keep in sync* (CX-1b) adds two things to this, neither of which reaches the relay in the clear:
  the bound device **re-reads the source in the background** (a Calendar-owned job, woken by
  provider changes and daily — still a local query, still no network), and a synced
  `CalendarMirror` row **names the source** — its account (often an email address) and calendar
  name — in the ordinary encrypted store, so every device in the realm learns which external
  account a mirrored calendar comes from. The relay sees only ciphertext and the usual metadata
  (HR#1). A mirror is one-way like a copy; Tenshu still holds no `WRITE_CALENDAR` and no
  credential.
  *Amendment (Drive in the Android system file dialogs, [`cross-app-file-access.md`](../proposals/cross-app-file-access.md)
  P3, D-C/D-D/D-H):* Control hosts a **`DocumentsProvider`** (`DriveDocumentsProvider`), so Tenshu
  Drive appears as a root whenever any app on the device opens the system picker ("Open from…",
  `ACTION_OPEN_DOCUMENT` / `ACTION_GET_CONTENT`). It is **exported but guarded by
  `MANAGE_DOCUMENTS`**, a system permission only the system picker (DocumentsUI) is granted. So the root and the folder listings — file **names**, sizes and dates, a slice of A6 — are
  disclosed to **the system picker, not to the requesting app**; the app receives a **per-URI
  grant** for the one file the user picked and nothing else — ⚠ which holds only because the root
  does **not** offer folder picks (`ACTION_OPEN_DOCUMENT_TREE`, no `FLAG_SUPPORTS_IS_CHILD`): a tree
  grant would let the app list everything under the folder. Picking is user-initiated and
  system-mediated, the same trust step as D3's *open in another app* above. **Relay exposure is
  unchanged (House Rule #1 preserved):** nothing reaches the relay beyond the ordinary content-plane
  pulls a preview already makes, no key material crosses, and the sync protocol / relay data shape
  are untouched.
  **Delta beyond D3, and the reason for this entry:** D3 hands over one file the user had already
  opened *inside Drive*; here **any app can ask**, and the plaintext of the picked file crosses to
  it — where it is outside Tenshu's control, as with any export. The bytes are served through a
  **proxy file descriptor** that decrypts by range (the streaming substrate above), so **no
  plaintext copy lands on disk** on Tenshu's side; ⚠ a file whose content has no stream yet (its
  bytes only local, not pushed) is read whole into Control's **memory** instead, up to 64 MiB, and
  refused above it. Thumbnails are the stored `LIST`/`LARGE` derivatives only. ⚠ Document ids are
  realm **paths**, so a grant the app holds follows the *path*, not the file: it breaks on a rename
  or move, and ⚠⚠ if the user later saves a **different** file at that same path, an app holding a
  persisted grant reads the new file. Accepted for v1 because picker grants are nearly always used
  at once and the master switch cuts every grant; content-bound ids would close it.
  **Mitigation — the master switch:** Control → Settings → "Let other apps open your Drive files"
  (device-local, **default on**, matching Google Drive and OneDrive — D-D). Off hides the root and
  refuses **every** call, including opens of URIs granted earlier and further reads on a
  descriptor that is already open. **Read-only** (D-H): no create,
  write, rename or delete is offered, and a write-mode open is refused. **Not yet closed:** no
  per-app allowlist (D-D rejected it as duplicating the OS's per-file enforcement, and it would need
  the app identity of `control-app-registration.md`), and Control's soft app-lock does not gate the provider — that lock is
  a control-plane curtain, not data-at-view protection (`control-keep-device-unlocked.md` §6.1).
  API < 26 offers no root at all.
  *Amendment (a member's placements in the picker, PL5, 2026-12-07, `drive-shared-placements.md` §15):* a shared folder
  the account added to Files is a folder of the root, so the system picker lists its names, sizes and dates, and an app
  can be granted one of its files: the plaintext of a file **someone else** shared with this account then crosses to
  that app, which is what the member could already do by exporting it from Drive. Its bytes come through the same
  proxy descriptor, from the shared realm's content stream by the file's id; thumbnails are the realm's stored
  classes only, never the original. Read-only as the rest (D-H), and the relay refuses a member's write anyway
  (T-GR-10). ⚠ A shared file's id names the **file**, not a path (`shared:<realm>/<parent>/<file>`), so its grant
  neither breaks on a move nor opens a different file; and every request checks that the realm is still a member's
  placement that has not ended, so a grant can open nothing new once the share ends or the placement is removed
  (within the 10 s the placements are cached). A file the app already has open keeps reading, as a personal one does. The master switch covers them like every other document. No asset, relay surface,
  stored shape or sync-protocol change.
- **A6. Metadata.** Device counts, HLCs, block sizes, block timing, owner IDs, sync
  frequency, tombstone existence (**keyed** entity id + HLC — EI-1; the id is an HMAC under a
  realm key the relay does not hold, so it names an entity without identifying it) and tombstone
  **kind = device or not** (EI-4, 2026-10-04: `targetEntityType` is `Device.ID` or the `tenshu/entity`
  sentinel, never the deleted entity's type), per-volume retention
  windows. Not end-to-end encrypted.
  *Amendment (stopped shares, 2026-11-25, `shared-realm-lifecycle.md` §6.2 SL-6):* the relay now learns that a shared
  realm was **stopped**, when (the owner's signed `deletedAt`), when its hold ends, and whether the stop was cancelled or
  the realm erased. It keeps that `realm_end_record` (realm id, master public key, two times, a signature, a state) for as
  long as the service runs, beside `erased_realm` (decision 12.6), so a member who reconnects late can still prove its
  access ended. No content, no key and no account id. Commerce learns that a realm it already knew was released:
  `released_realm` holds a realm id and a time, with no account id, and the release deletes the `realm_allowance` row
  that held the A30 link.
  *Amendment (owner closure, 2026-11-26, `shared-realm-lifecycle.md` §7.5 SL-7):* the relay now learns, per owner, the
  newest issue time of a credential that owner's own devices presented (`owner_credential_issued`, one number, erased
  with the owner), and, for a shared realm whose paying account closed, that it closed and when: commerce's closure
  record names the realm and carries the realm master's allowance proof (a public key and a signature the relay
  already holds the key for, a session **hash**, a size and a time). It carries a separately signed members' notice
  (no proof), which the relay holds in memory only while valid and shows the realm's members on `standing`, so members
  learn the closure date too. No account id reaches the relay.
  Commerce keeps `realm_closure_due` (realm id, proof, closure time, no account id) until the realm is erased.
  *Amendment (envelope authentication, 2026-10-27):* every tombstone also carries a 32-byte
  `authTag` (an HMAC under a realm-key child the relay does not hold). It is an opaque,
  per-tombstone value and reveals nothing beyond the fields it covers, which the relay already reads.
  Deliberately **no key-generation hint** rides the envelope (D-e), so which realm-key epoch wrote a
  block stays as inferable as before (timing) and no more. A block's envelope binding adds no field. Per
  [`design.md`](design.md) §2.2 + [ADR 0007](../adr/0007-sync-device-management.md),
  device *names* and authorization status live inside encrypted `Device` entity
  blocks and are no longer relay-visible — the relay sees device counts and
  timing but not who is named what.
  *Amendment (pairing metadata, F7, 2026-10-28):* until this amendment that sentence was false on
  one path — the join-flow pairing request and the hub offer carried the joining device's name in
  clear, and the join flow carried the **raw** pairing secret (T-R-02 sided with the code, this
  asset with the design). Both are now sealed: the relay holds a joiner's name and a hub's name only
  as AEAD ciphertext under a key HKDF-derived from a pairing secret it never receives, and the join
  secret only as a domain-separated SHA-256 (T-P-16). What the pairing path still reveals is metadata
  of the kind listed above — a per-session rendezvous hash, the joiner's `deviceId` and public keys
  (which the relay registers on approval anyway), the sealed name's 64-byte length bucket, timing and
  IP — plus, for a hub, a **stable** hash that links its arms over its lifetime (T-P-17, accepted).
  *Amendment (wanted thumbnail classes, [`drive-synced-thumbnails.md`](../proposals/drive-synced-thumbnails.md)
  §15 W-1, 2026-09-09):* each device may now carry one more synced row — its
  `thumbnails.wantedClasses` `DeviceSetting`, the set of thumbnail-class ids its apps render
  (`xlarge`, `motion`, and since X-3 `xxlarge`). It is **device-capability metadata at class
  granularity**, of the same kind as the device's name and platform above, and it travels the same
  way: an ordinary `Syncable(Eager)` row, encrypted under the realm keys, so **the relay sees one
  more ciphertext block per device and House Rule #1 is preserved**; `RELAY_PROTOCOL_VERSION` is
  untouched. What it discloses, and to whom: to *realm devices* (which already hold every device
  row), a device's *kind* — a desktop with a hero surface, a phone that plays clips, a watch that
  wants a small rung — nothing the device rows do not already reveal. ⚠⚠ **What it must never
  carry, restated here so the two are not confused:** *which file* was wanted, *how often*, or
  *when*. §10.3 of the same doc rejected exactly that per-file demand signal as an access pattern
  that would have to sync between the wanting device and the byte holder, and the rejection stands;
  the row is written by the proxy at class granularity from a pull's *property id* and forgets the
  entity id it arrived with (`WantedThumbnailClasses`). A second row, `thumbnails.backfillMarker`,
  holds the hash of the wanted set the device's backfill last completed for — the same class of
  device-progress row as `BackupCursors` and the reclamation candidates. The W-2 backfill that
  reads `wanted(realm)` mints derivatives of A5 on the byte holder through the upload's own
  content-plane emit, so every blob it publishes is sealed and declared exactly as an upload's is
  (the A5 amendments above already cover the derivatives' exposure).
- **A7. Session Tokens.** Authenticate a device's connection to the relay. Not load-bearing for
  confidentiality.
- **A8. Pairing Ephemeral State.** Ephemeral keypairs, pairing secrets, SAS values. In-memory only.
  *Amendment (2026-10-02, T-P-14):* on a join-flow host this now includes the **shown-request pins** —
  per `deviceId`, the `(publicKey, signingPublicKey, deviceName, SAS)` tuple the host put in front of
  the user. They live on the `PairingContext` object itself, so they are cleared by the same
  teardown that zeroes the ephemeral private key (approve, deny, expiry) and can never be read
  through a later session's context. Public material plus a display string; never persisted.
  *Amendment (Phase L2 §7.5, [`core-background-processing.md`](../proposals/core-background-processing.md)):*
  the requester-side handshake (the stashed ephemeral keypair under a pairing
  secret) is now torn down **deterministically as part of structured
  cancellation**. The wait is a single `AwaitPairing` Layer-2 task whose
  `CancellationException` path calls `clearHandshake`, so a UI back-out (or a
  cross-process wire cancel of the `TaskHandle`) reliably burns A8 instead of
  relying on a separate best-effort `CancelPairing` op the UI might fail to
  send. The task is also bounded (~5 min, then it self-completes), so A8
  cannot outlive that window even if the requesting UI process detaches
  without cancelling. No change to the wire protocol or relay storage model
  (`AwaitPairing` carries the same parameters and hits the same peek/ack relay
  endpoints as the `GetPairingStatus` it loops). **Residual, unchanged:** the
  relay still holds the pairing *request* until its TTL — single-use
  invalidation is tracked in `sync-pairing-flow-improvements.md` §5, not
  altered here.
- **A9. Recovery Code Material.** A 24-word BIP-39 mnemonic, the user-facing form of the master
  entropy from which the master identity and shared keys are deterministically derived (Argon2id
  → master keypair). The mnemonic is persisted in the device's [`SecureStorageDelegate`] —
  Android Keystore-backed `EncryptedSharedPreferences` on Android, the platform secure-storage
  primitive on Desktop, and the WebAuthn-PRF-unwrapped IndexedDB slot on web. After
  `setUpLocalUnlock`, the plaintext is wrapped under a passphrase-derived key and the unwrapped
  form lives only in memory of an unlocked session.
  ⚠⚠ *Amendment (2026-09-15):* that last clause was violated on one path until this date.
  `SyncManagerImpl.initialize` persisted the mnemonic on its first line and derived on its
  third, so a derivation that threw — a phrase minted under the pre-swap wordlist (§11.2), or
  any future wordlist change — left the **unwrapped** mnemonic in the plaintext slot of a
  device that never unlocked, with no `OWNER_ID` beside it and `clearPlaintextPayloadSlots`
  unreached because the throw escaped the function. It now derives everything before writing
  anything, so a failure leaves the previous state intact; `InitializeAtomicityTest` pins the
  ordering. ⚠ The reachable trigger today is narrow, but the invariant is not conditional on
  BIP-39: any derivation failure used to leave A9 at rest in the clear.
  ⚠ *Second amendment, same date:* the wrap is now refused for a payload that could not be
  unwrapped again. `setUpLocalUnlock` / `setUpUnlock` / `setUpBiometricUnlock` previously sealed
  any stored payload unchecked and reported success, and the first two clear the plaintext slots
  on success — so an undecodable phrase became an unopenable wrapper, converting a readable
  problem into a lost realm. ⚠⚠ Note the consequence for this asset's at-rest state: **a refused
  wrap deliberately leaves A9 in the plaintext slot**, because that is the pre-wrap state the
  device was already in and losing the phrase is the worse outcome. It is not the violation the
  amendment above describes, where plaintext survived on a device that believed itself wrapped.
  Note on re-derivation: the master keys derive from the phrase via a one-way KDF (Argon2id);
  there is no inverse, so the phrase cannot be reconstructed from the stored keys.
  `GetRecoveryPhrase` therefore reads the persisted mnemonic rather than re-deriving it (the
  earlier draft of [`onboarding-low-friction.md`](../proposals/onboarding-low-friction.md) §7.1
  claimed re-derivation — that's been corrected to match this lifecycle).
  Server-side blob: encrypted under a key derived from the mnemonic, contents determined by the
  **recovery manifest** (A10) and changing over time as the user adjusts it.
  ⚠⚠ *Amendment (2026-10-28, F8): **the server-side blob no longer exists.*** The relay's
  `POST`/`GET /sync/recovery-blob` routes and its `recovery_blob` table are removed (the 2026-10 relay
  baseline has no such table). `GET` served the blob and its `manifestVersion` to anyone holding an
  `ownerId`, which is public because every pairing QR carries it (T-RC-08). **No client ever uploaded
  a blob**, and recovery never needed one, because A1 and A13 derive from the phrase alone (HKDF).
  ⚠ **What remains of A9 is the mnemonic itself**: the device-local secret described above. Its
  confidentiality (T-RC-01, T-RC-04, T-RC-07) and its entropy and KDF (T-RC-02, §11.2) are unchanged.
  T-RC-03, T-RC-05 and T-RC-06, which concern the server-side backup, are **dormant**: there is no
  backup to deny, retain or watch. ⚠ A10 (the manifest of opted-in volume keys) has no implementation.
  If it is built, it needs its **own** relay routes and its **own threat-model amendment**, and must
  not address the backup by `ownerId`. A phrase-derived lookup key is the obvious shape; F8 built and
  then withdrew one.
- **A10. Recovery Manifest.** The user's standing decision about which volume-wrapping keys to
  include in the server-side backup. Always includes the master identity private key; each volume
  is opt-in. Edited in the control app; every change triggers a re-encrypt-and-re-upload of A9.
- **A11. Tenshu Root Developer Identity.** Ed25519 signing keypair held by Tenshu Inc.; the trust
  anchor for Rei (per [`tenshu-rei.md`](../proposals/tenshu-rei.md) §2.1). The **public side** is
  compiled into every Control binary at build time and reaches users via TA4. The **private side**
  is held by Tenshu Inc. on HSM-backed infrastructure and never reaches user devices. Used to
  sign first-party publications, issues, and evaluations that Control treats as authentic via
  `BundledReiSource`. Full compromise = an attacker can fabricate arbitrary publications and
  chain-of-trust evaluations, defeating Rei's permission-derivation and app-attestation
  surfaces. Rotation requires a new Control binary (`tenshu-rei.md` §5.A.4); a future
  ledger-side revocation feed may allow faster propagation of "this Rei key is compromised"
  without a binary update (`tenshu-rei.md` §5.A.3).
- **A12. Shared-Realm Master Key.** Symmetric master key of a *shared realm* (per
  [`tenshu-rei.md`](../proposals/tenshu-rei.md) §2.3), wrapped under each member's realm-identity
  encryption sub-key (A13) and persisted as a `SharedRealmMembership` record on each member's
  `IdentityService`. Provides confidentiality between the share's members and the relay for the
  shared realm's block stream and content blobs. A12 is a confidentiality key only, not an
  authorship key. ⚠ *Corrected 2026-11-10:* this entry said member writes are signed under each
  member's own A1 and so attributable within the share. They are not. Blocks carry no author
  signature; the only signatures on the write path are the relay JWTs, so the **relay** can
  attribute a push to a device but **peers cannot**, and any Kr holder can mint a block every peer
  accepts. Authored blocks are proposed in
  [`shared-realm-read-only-members.md`](../proposals/shared-realm-read-only-members.md) §D4. Held in memory while the member's
  realm is unlocked. Rotated on membership change. Compromise = an attacker reads + writes the
  shared realm's blob channel, and its writes are indistinguishable from any member's to peers
  (only the relay's JWT attributes a push, to a device).
  *Realised — bootstrap (SR-3b.1, `sync-multi-realm-runtime.md` §3):* a shared realm is created with a
  **random** 32-byte A12 (`SyncCryptoManager.generateSharedRealmMasterKey`, CSPRNG — a shared realm
  has no recovery phrase) plus a separate random Ed25519 realm identity used only for the realm's
  `POST /sync/realm` bootstrap (unauthenticated, via the existing endpoint — **no new relay surface**,
  House Rule #1 intact) and future device admission. The realm's symmetric data keys are
  `deriveSharedRealmKeys(A12)` = pure HKDF split (`"tenshu/shared-realm/shared-{identity,volume}/v1"`,
  **distinct** from the personal `deriveKeys` tags — no key-space collision; no Argon2id since A12 is
  already full-entropy). The creating device self-joins by wrapping A12 to its **own** A13 and saving
  a `SharedRealmMembership(OWNER)` (the only on-storage/on-wire form of A12 — House Rule #1). The
  device's single A4 now authenticates to two `ownerId` streams (personal + shared) ⇒ the relay can
  build a co-membership graph **without decrypting** — the accepted residual already tracked in
  attack-surface #10 below; per-realm device credentials are the deferred mitigation.
  ⭐ *Amended 2026-11-10 (D10, `shared-realm-read-only-members.md`):* **closed for owner devices.** Each
  owner device now joins a shared realm under its own fresh per-realm Ed25519 key and the realm-local
  id derived from it — the creator at `POST /sync/realm`, the others by admitting themselves with the
  synced realm master (`SharedRealmJoinObserver`) — so no personal A4 authenticates to a share any
  more. Members already did this (GR D2). See T-GR-05's amendment.
- **A13. Realm Identity Encryption Sub-key.** Per-realm X25519 keypair attached to the realm
  identity (per [`tenshu-rei.md`](../proposals/tenshu-rei.md) §2.3). Used to wrap shared-realm
  master keys (A12) for delivery to a member realm and to unwrap them on read. Shares A1's
  lifecycle: in-memory while the realm is unlocked, re-derivable from the recovery code (A9),
  covered by pairing and revocation together with A1. Compromise pattern matches A1's:
  unwrapping access to every shared realm the member is in.
  *Realised (crypto primitive only — no new wire/relay surface):* A13 is derived deterministically
  as `seed = HKDF-SHA256(ikm = decoded BIP-39 entropy, info = "tenshu/realm-enc-keypair-seed/v1")`
  → X25519 keypair (`SyncCryptoManager.deriveRealmEncryptionKeyPair`). The distinct HKDF `info`
  (A1's master key uses `"tenshu/master-keypair-seed/v1"`) plus the distinct curve (X25519 vs
  Ed25519) make A13 ⊥ A1 despite the shared entropy — same domain-separation argument already
  covered by T-K-04. The **A12 wrap** is an ephemeral-static X25519 sealed box
  (`wrapKeyForIdentity`/`unwrapKeyForIdentity`): fresh ephemeral X25519 → ECDH with the recipient's
  A13 public key → HKDF (`"tenshu/key-wrap/v1"`) wrap key → XChaCha20-Poly1305 AEAD, output
  `ephemeralPub(32) || aeadBlob`, AAD-binding the ephemeral public key. Recipient-binding is
  enforced by the ECDH (a wrong private key → wrong shared secret → AEAD tag failure). This wraps
  a single key blob (one A12 per member) — **once at master-key level, never per file** (§2.3) —
  and is confidentiality-only: it neither signs (member attribution stays an A1 signature, §2.3)
  nor encodes rotation. The two §2.3 invariants are **unaffected**: *single unilateral rotation
  authority* (the primitive is stateless/per-call; rotate-on-remove re-wraps a fresh A12 to the
  remaining members at a higher layer) and *fresh content key per write* (out of scope — this
  primitive operates only at master-key level, touching no content-encryption path). No new
  threat row: same curves/AEAD/KDF already covered by TA3 / T-RC-02 / T-K-04.
  *Realised — delivery to joiners (SR-3b.4 option B, `sync-multi-realm-runtime.md` §3.1):* a paired
  joiner never receives the recovery code (A9), so it cannot *derive* A13 — it is instead **delivered
  A13 in the pairing key-blob**. The blob the host encrypts under the pairing ECDH shared secret
  (A8) — previously just the shared identity key — now carries
  `sharedIdentityKey | sharedVolumeKey | A13pub | A13priv` (`PairingKeyBlob`), so the joiner ends up
  holding the *same* per-realm A13 as the host and can unwrap any A12 wrapped to it. *(1.0.1 re-cut, 2026-11-05: the blob is parsed by exactly three lengths, 64 / 128 / ≥196; any other size is refused before installation — see the re-cut sub-amendment at the top.)* **No new wire/
  relay surface** — it rides the existing `POST /sync/pairing/response` `encryptedMasterKey` field, an
  opaque blob the relay forwards without inspecting (House Rule #1); only the plaintext *inside* the
  ECDH-encrypted envelope grew. Trust surface is unchanged from delivering the symmetric `DerivedKeys`
  the same way: A13's private key is exactly as sensitive and travels the same handshake-encrypted,
  forward-secret channel. `SyncManager.getRealmEncryptionKeyPair()` resolves A13 uniformly (host:
  derive-from-phrase; joiner: the delivered key), so both device kinds participate in shared realms.
  Residual (accepted, v1): all of a user's devices share one per-realm A13, so cryptographically
  excluding a *single* device from a shared realm requires rotating A13 across all of them — no
  regression over the personal realm, which already shares `DerivedKeys` across devices; per-device
  key compartmentalization (the §3.1 option-A alternative) is the deferred mitigation if ever needed.
  *Realised — relay device admission (SR-3b.4b):* a member device's A4 is registered for the shared
  `ownerId` via a new unauthenticated, master-delegation-gated endpoint `POST /sync/admit-device`. The
  realm's OWNER signs `pairingDelegationMessage(newDevicePublicKey, newDeviceId, epoch)` (tagged + length-prefixed since B1) with the realm's Ed25519 master
  key; the relay verifies it against the realm's stored `masterPublicKey` (the same delegation shape +
  verifier as `POST /sync/pairing/response`) before registering the device in `KnownDevicesStore`. This
  is the **same master-delegation trust model** already covered by T-K-04 / device-management — the
  relay registers a public key it was authorised to register and decrypts nothing (House Rule #1
  intact); the new endpoint is just the pairing-response registration **decoupled from** the
  pairingSecret/encrypted-key handover (the admitted device already holds the realm's keys). No new
  threat row.
  *Realised — device re-registration (`ReregisterDevice`):* the relay's `KnownDevicesStore` /
  `RealmStore` are process-local (in-memory pending the Phase 4 persistence work), so a relay restart
  under a long-lived autostarted daemon drops a device's registration and every JWT-authenticated call
  401s with nothing re-asserting it (the failure that silently broke the host's pairing-request poll).
  `ReregisterDevice` re-asserts registration **without re-pairing**, reusing the **existing**
  unauthenticated-but-master-capability-gated endpoints: a master-identity holder re-bootstraps via
  `POST /sync/realm` (deterministic — same `ownerId`/`masterPublicKey`) and falls back to
  `POST /sync/admit-device` (self-admission delegation) when the realm record already exists. **No new
  relay surface, no new authority, no data-shape change** — the master self-signature / delegation is
  the same capability the original registration presented, the relay re-registers only a public key it
  re-verifies it was authorised to register, and decrypts nothing (House Rule #1 intact). A pairing
  **joiner** (no master identity) cannot self-reregister — it has only A12/A13 + a one-shot admission
  delegation — so it must re-pair or be re-admitted by the owner; this is a recovery-from-relay-loss
  affordance, not a new trust grant. No new threat row.
  *Amended 2026-08-17 — the same repair now fires **automatically**.* It previously ran only where a
  caller happened to invoke it: `HostPairingMonitor`'s failed pairing poll (and only while a host
  pairing session was live). It now also runs from the sync loop at a backoff probing boundary
  (`SyncScheduler.recoverRegistration`) and from the offer-flow approve, so a device whose
  registration the relay lost recovers without the user finding the one screen that repaired it.
  **Endpoints, capability and data shape are unchanged** — it is the same A1-gated
  `POST /sync/realm` → `POST /sync/admit-device` sequence described above, still refused to a joiner.
  Two consequences worth stating explicitly:
  (a) it is **not conditioned on why the relay returned `401`**, because the relay deliberately does
  not say (`JwtAuth` answers "unknown device" and "bad signature" identically, so the response is not
  a device-existence oracle) — the repair is instead built to be safe under that ambiguity: idempotent,
  granting no new authority, and falling back into a geometric backoff when the cause was something
  else; and
  (b) a device that was **revoked** while still holding A1 therefore re-admits itself, now without user
  action. That is not a new exposure: per **T-K-04**, a device holding the master identity is
  indistinguishable from the owner, and the remedy for a compromised A1 has always been an identity
  rotation rather than a per-device revocation. Revocation remains effective against exactly the
  devices it was ever effective against — joiners and A33-delegated admitters, whose chains the
  relay checks against the admission revocation list. No new threat row.
  *Realised — relay persistence (`docs/proposals/sync-relay-persistence.md`, Phase 1):* the
  device registry + realm store are now **durable** when `DATABASE_URL` is set (SQLite v1; in-memory
  remains the default), so a relay restart no longer drops registrations — `ReregisterDevice` above
  becomes the recovery path, not the routine one. **Zero-trust unchanged:** the only at-rest additions
  are A4 device **public** keys and the realm **master public** key + `createdAt` — public material,
  no plaintext and no key-secret (House Rule #1 intact). The SQLite file's only sensitivity is
  availability/integrity; at-rest encryption of it is defence-in-depth, not a confidentiality
  requirement (same posture as TLS). Ephemeral state (`RecoveryChallengeStore`) deliberately stays
  in-memory. The durable backend reuses the **same logical data shape** behind the storage SPI
  (`DeviceRegistry`/`RealmRegistry`) — no protocol or wire change. **Phase 2a** extends the same
  pattern to the **recovery blob (A9)** (`RecoveryBlobRegistry`/`SqliteRecoveryBlobStore`): the blob
  is **opaque ciphertext** keyed off the recovery code (T-RC-02), so persisting it stores no
  relay-readable plaintext, and the monotonic-`manifestVersion` replay guard is preserved in SQL
  (a relay can still only roll back, never forward). Persisting it closes a recovery-availability
  gap (a restart no longer drops the blob a brand-new recovering device would need). **Phase 2b**
  persists the **per-device HLC tips** (`HlcTipRegistry`/`SqliteHlcTipStore`, via `RelayBinaryCodec`):
  the tip is **signed metadata**, not plaintext, and the relay's serving rule is unchanged (whatever
  the device last claimed; regression detection stays client-side) — so the I6/§11.3 no-silent-
  censorship surface is preserved across restart rather than reset. **Phase 2b-ii** persists the
  **mailbox** (`MailboxStore`/`SqliteSyncMailbox`): the sync-block + tombstone **logs** survive
  restart (closing the gap where blocks pushed-but-not-yet-pulled were lost), stored as the same
  serialized **ciphertext envelopes** the relay already handles — it still never decrypts (House Rule
  #1). The tombstone-GC body-drop, the ack-quorum + retention rules, and the shared monotonic arrival
  cursor are unchanged in semantics (the cursor now *continues* across restart, as it must once the
  blocks it numbers persist); GC logic is shared default code over the storage SPI, so there is one
  implementation, not a re-derived SQL copy. Ephemeral pairing-handshake state stays in-memory. No
  protocol/wire change. **Phase 3a** persists the **content plane** (`ContentBlobRegistry` /
  `SqliteContentBlobStore` + a `BlobStore`): the multi-MB **opaque ciphertext** chunk bodies move to a
  filesystem `BlobStore` (one base64url-named file per `<ownerId>/<ref>`, in `<db-dir>/relay-blobs` or
  `BLOB_DIR`), with only the `last_referenced_at` index in SQLite. New at-rest surface = ciphertext on
  disk — the relay still never decrypts (House Rule #1); at-rest encryption of that directory is
  availability/defence-in-depth, not a confidentiality requirement (same posture as the DB file and
  TLS). The retention/orphan GC *mechanism* (T-R-09) is unchanged in shape — a last-reference-time
  sweep that deletes both the index row and the file — but is **disabled by default** (content is
  durable; see the T-R-09 P3 (b) 2026-07-18 amendment). Documented residual: a crash between the byte
  write and the index upsert can leave an orphan file (never an index-row-without-bytes), reclaimable
  by a future filesystem sweep — wasted disk only, never incorrect behaviour. **Phase 3b** persists
  **Mode-A shares** (`ShareRegistry`/`SqliteShareStore`): descriptors in SQLite, chunk **ciphertext**
  in the same `BlobStore`. `K_share` is still never stored (A11) — only the enforcement fields the
  relay routes on (`chunkCount`, expiry, open cap and count, revocation), the opaque `sealed_meta`
  blob (name, MIME and size under `K_share`; relay migration 3 dropped the clear `file_name`,
  `mime_type` and `total_size` columns and revoked every pre-F3 row, which could never open — §8.10, F3), plus opaque chunks; the revoked/expired/orphan
  retention GC and the open-cap atomicity are unchanged. With this, **every relay store is durable**
  behind the storage SPI; a `DATABASE_URL` relay loses nothing on restart (the 401-on-restart bug is
  closed at the root). The only remaining work is the orthogonal scale-up track (Postgres + S3
  backends) — each carries its own amendment when it lands.
  *Realised — lazy first-device registration (local-first, [ADR 0019](../adr/0019-storage-capacity-gating.md)):*
  the first-device `POST /sync/realm` bootstrap is **deferred until a storage subscription binds** — a
  realm created without one is fully local (keys derived, `Device` block saved locally, **no relay
  contact at all**), and the genesis runs on the first sync tick after `hasStorage` becomes true,
  latched once-ever via the persistent `SyncManager.realmRelayRegistered` flag. This is a **client-side
  timing change only**: the endpoint, its wire shape, the TOFU-on-master trust model, and the
  ciphertext-only relay (House Rule #1) are all unchanged; the same is true of the personal sync
  cycle and single-file upload, which are likewise gated on `hasStorage`. The net effect strictly
  **reduces** an unsubscribed user's relay exposure (an unsubscribed device is invisible to the relay
  — no realm record, no device key, no block stream) and makes second-device pairing contingent on a
  subscription (the pairing mailbox presupposes the realm record). No asset (A1–A4 / A9) change, no
  new relay surface, no new threat row.
- **A14. Desktop IPC Peer-Credential Binding.** The trust binding established at each IPC
  handshake on desktop ([`docs/protocol/desktop-ipc.md`](../protocol/desktop-ipc.md) §3,
  [`desktop-ipc-client-identity.md`](../proposals/desktop-ipc-client-identity.md)).
  **Implemented and enforcing since 2026-07-28 (P3).** The binding is:
  peer **audit token** (`getsockopt(LOCAL_PEERTOKEN)`) → `SecCodeCopyGuestWithAttributes`
  (a handle on the **running** process) → `SecCodeCheckValidity` against a **code
  requirement** pinning `anchor apple generic` + `certificate leaf[subject.OU] = <Team ID>`
  + the claimed identifier. The peer's `appId` *is* the identifier that requirement
  authenticated; it is never self-declared.
  *Amended 2026-11-05 (store-signed copies):* a Mac App Store or TestFlight install is re-signed
  by Apple with Apple's own leaf certificate, so the `subject.OU` pin cannot match it. Such a peer
  is admitted instead when its running code satisfies `anchor apple generic` + the Mac App Store
  (`1.2.840.113635.100.6.1.9`) or TestFlight (`…6.1.25.1`) leaf marker + the claimed identifier,
  **and** the team identifier in its Apple-covered CodeDirectory (`kSecCodeInfoTeamIdentifier`) is
  one of the compiled-in teams for that identifier. ⚠⚠ Never the marker plus the identifier alone:
  every store app satisfies the marker, and nested-code identifiers (`tray-agent`) are not
  registered with Apple, so any store developer could claim one. Residual: this route is a validity
  check followed by a second read on the same code object rather than one atomic check. Exploiting
  the gap would take an attacker's own Apple-reviewed store binary winning a disk-swap race
  (`desktop-ipc-client-identity.md` §10). Accepted.
  ⚠ **Two earlier framings of this asset were unsafe and are superseded.** (a) *PID → binary
  path → `SecStaticCode`* is defeated by PID reuse and by TOCTOU — `SecStaticCode` inspects
  the file on disk, not the running image, so the binary can be swapped after exec. (b)
  *Reading the code-signing identifier and comparing it to a known string* is not
  authentication at all: ad-hoc signing is self-service and the identifier is a free-text
  argument, so any binary can claim `app.tenshu.drive`, be "valid on disk" and satisfy its own
  designated requirement. Only the certificate chain — anchored at Apple, issued to our team —
  is unforgeable without our signing key, so the **requirement check is the whole defense**.
  *Amended 2026-11-06 (both directions):* the binding also runs **client → server**. Before it
  writes a byte, every desktop app (`ControlServerCheck` in `:ui-core`, through
  `UnixSocketTaskTransport.serverVerifier`) attests the process on the other end of `ipc.sock` the
  same way, with a policy that vouches for one identifier, `app.tenshu.control.ios`, by the
  compiled-in teams (route 1, or route 2 for a store copy). `LOCAL_PEERTOKEN` on a connected client
  socket names the process that listened. A server that fails is closed and the connect counts as
  failed; the app shows "Control not running" and keeps retrying. Developer mode (A16) downgrades
  it to a warning, from the dev `run` task's `-Dtenshu.release=false` only, and never inside a
  packaged app (`jpackage.app-path` present), so a `JAVA_TOOL_OPTIONS` injection cannot switch it on;
  the same rule now guards Control's server-side developer mode. ⚠ Not covered: the
  Swift peers of `bridge.sock` (tray agent, File Provider), which still trust the socket path.
  The trust anchor (accepted Team IDs) is **compiled into the binary**, deliberately not read
  from a property, environment variable or config file at runtime: the very adversary this
  asset defends against (AD3, a same-user process) could otherwise add its own team.
  On **Windows** the anchor is the set of **Store publisher ids** our MSIX packages carry
  (`FIRST_PARTY_WINDOWS_PUBLISHER_IDS`, compiled in by the same rule), and the attested identity is
  the package name of the process holding the socket — see T-C-11's Windows paragraph.
  On **Linux** (2026-11-30) there is no key to compile in. The binding is *where the binary of the
  process that connected is installed*: `SO_PEERCRED`, a pin on that process (`SO_PEERPIDFD`), and
  `/proc/<pid>/exe` being exactly `/opt/tenshu/<app>/bin/<launcher>` with every directory on that path
  root-owned and writable by nobody else, in Control's own mount namespace and under its root. The
  attested `appId` is the `<app>` directory. The anchor is the install root, and what gives it meaning
  is that only an administrator can write there. Both directions, as on the other two. ⚠⚠ Weaker than
  either: see T-C-11's Linux paragraph.
  Compromise (subverted `Security.framework` verification, a stolen signing key, a
  developer-mode A16 flip, or on Linux write access to `/opt/tenshu` or to the package that fills it)
  defeats per-process authentication on the IPC channel.
- **A15. Desktop Master-Key At-Rest Storage.** Container that persists A1 across Control
  sessions on desktop. Choice depends on platform + environment per
  [`tenshu-rei.md`](../proposals/tenshu-rei.md) §3.6:
  - **macOS:** native Keychain (TA2). Required — Control refuses to start without it.
  - **Windows:** native DPAPI (TA2), user scope. Required. ⚠ As built (2026-11-10,
    `DpapiWrappingKeyStore`): DPAPI seals A21's wrapping key into `wrap-key.dpapi`; there is no
    Windows biometric gate yet, so this is the baseline of T-C-17 only.
    ⚠ "Required" is not yet enforced: a Windows Control without DPAPI falls back to in-memory
    secrets like every other desktop, rather than refusing to start.
  - **Linux + Secret Service:** gnome-keyring / KWallet via dbus (TA2). Preferred. ⚠ As built
    (2026-11-29, `SecretServiceWrappingKeyStore`; `desktop-linux-port.md` §3.2, §9): A21's wrapping
    key is one item in the user's default keyring, reached over the **session bus** from the JVM
    (`dbus-java`, the JDK's AF_UNIX channel, no native code). A start only ever **adds** an item
    (`CreateItem` with `replace = false`); it never replaces or deletes one.
    ⚠⚠ What the keyring is and is not: it is opened once, normally by the login password, and then
    stays open for the whole session with **no per-access prompt and no per-application access
    list**. Any process on the user's session bus can ask for the item. It protects the key from a
    powered-off disk and from another OS user, not from code running as the user (T-C-17, Linux).
    ⚠⚠ A keyring that is **locked** is asked to unlock, through the desktop's own prompt. One that
    stays locked is never read as "no key yet": that launch keeps its secrets in memory and the item
    is untouched, so a later launch with the keyring open has its key back.
    ⚠⚠ *Amended 2026-11-30:* once `secrets.enc` exists it is the **witness**. The key is the one that
    opens it, whichever item is oldest. No Secret Service at all, on a device with saved secrets, is
    not a first run either. And an open keyring that holds no key for them (another desktop's
    keyring, a password manager with another database open, an item that reads empty) mints nothing
    and moves nothing aside: the launch runs in memory and says the key is not in this keyring.
    Only the user's own step on the Welcome screen gives the old setup up. That step first asks the
    keyring again (a key that opens the file by then stops it), takes a key before it touches the
    file, and keeps the old file under another name, never overwritten. Saved secrets that cannot be
    read from disk are not compared at all and read as unreadable, not as a missing key.
  - **Linux without Secret Service:** Argon2id-derived encrypted file on disk, two
    user-selected modes (`tenshu-rei.md` §5.F.50). ⚠ **Not built.** As built (2026-11-29) a Linux
    Control with no usable Secret Service (none on the session bus, no default keyring, or a locked
    keyring the user does not unlock) keeps its secrets **in memory only**, as every Linux Control
    did before: nothing is written at rest, the device forgets its key on restart, and Settings and
    the onboarding step say so instead of promising secure storage. The two modes below are the
    design for the later phase:
    - *Passphrase mode (default):* file-encryption key derives from a user-chosen passphrase
      via Argon2id (OWASP-recommended parameters); passphrase exists only in user memory and
      the transient input field, derived key in memory while Control runs.
    - *Machine-bound mode (opt-in):* file-encryption key derives from a per-install machine
      identifier (precise source open per §5.F.50); trades offline-disk-read resistance for
      zero-prompt convenience. User opts in explicitly after a prominent warning.
  Compromise depends on the variant — see T-C-13.
- **A16. Developer-Mode Toggle State.** Per-install boolean in Control's local config on
  desktop (per [`tenshu-rei.md`](../proposals/tenshu-rei.md) §3.6 + §5.F.49) that, while
  active, downgrades the IPC peer-credential check (A14) from hard-fail to warning so
  unsigned development builds can connect. Stored alongside other Control config; protection
  class matches A15's (no special at-rest protection beyond what the OS gives). Production
  builds hide the toggle behind an Android-style seven-tap reveal on Control's build-number
  row; debug builds may expose it directly. A persistent status-bar indicator surfaces
  while active. Compromise (toggle silently flipped) = any same-user process can connect to
  Control's IPC as if it were a known Tenshu app.
- **A17. Per-Share Key + Capability URL.** A 32-byte symmetric `K_share` generated per Mode-A
  link share (per [`docs/file-sharing.md`](../file-sharing.md) §1, rationale in
  [ADR 0018](../adr/0018-file-sharing-mode-a.md)), embedded
  in the URL fragment. The URL — `https://drive.tenshu.app/s/{shareId}#k={K_share}` — *is* the
  read capability for the shared file: knowledge of it is sufficient to decrypt; knowledge of
  only `shareId` (everything before the `#`) is not. Lifecycle: generated client-side at share
  creation (CSPRNG), **never sent to the relay** (only the share's ciphertext chunks, its sealed
  metadata blob — name, MIME type and size AEAD-sealed under `K_share`, §8.10 — and the opaque
  `shareId` reach it), invalidated by `RevokeShareLink` (which Eager-flips `Share.revoked` and
  issues `DELETE /share/{shareId}`, scheduling relay-side chunk GC). Distinct from A2 (volume
  keys) and A12 (shared-realm master key): A17 is a single-file, single-share read capability
  with no authorship dimension. Compromise (anyone who learns the URL) = read access to that one
  shared file until revocation — see T-S-01.
- **A18. App Registration Set.** The realm-wide set of `AppRegistration` records (one per
  `(appId, deviceId)`) plus their realm-level `AppGrant` permission records, per
  [`control-app-registration.md`](../proposals/control-app-registration.md). This is realm
  *metadata* describing which apps are installed on which devices and what each has been
  granted — not key material (an app never holds key material; §1.3 of that doc). It is
  `Syncable`, so it replicates as ciphertext blocks like any other entity (House Rule #1
  holds: the relay learns nothing beyond block existence). Written by the **proxy** at
  handshake time (`RegisterApp`), never by the connecting app — see T-C-14. Removal
  (`RemoveApp`) is a `state = Removed` tombstone whose cross-device propagation rides the
  same revocation machinery as I4 and inherits the §9 HLC-consistency carve-out; until the
  tombstone propagates, a lagging device may still admit a removed app, but the residual is
  *operation access on one lagging device*, not data at rest (no key material is involved).
  The `verified = false` badge keeps A16's elevated dev-mode trust posture visible per-app.

- **A19. App Console Upload Payload.** The bytes the user's device POSTs to the future App
  Console's `/reports` endpoint when they tap "Send error report" on Settings → Errors
  (`docs/proposals/core-error-channel.md` §4.3, threats T-L-01/T-L-03). Anonymous by
  construction: the body is `{ uploadId, events[] }` where `uploadId` is a freshly minted
  UUID per upload (not persisted, not reused) and each `event` is the **redacted view** of
  the local `ErrorEvent` — `deviceId` is dropped (identifying across uploads) and
  `internalDetail` is dropped (the only freetext field in the system; proxy-local
  diagnostic text). The remaining fields are typed identifiers (`errorTypeId`,
  `operationId`) or coarse platform metadata (`appId`, `appVersion`, `osLabel`,
  `callstackDepth`, `capturedAt`). Always user-initiated — no auto-send, no background
  upload, no "anonymous statistics" toggle that defaults on. TLS in transit (same posture
  as the sync relay); no JWT (attaching per-user authentication defeats the anonymity goal).
  The Console operator may rate-limit by IP / payload shape; that's a Console-side concern.

- **A20. macOS Native Bridge Surface + Group-Container Sockets.** The daemon's *second*
  IPC surface on desktop: a small, private JSON-over-UDS protocol (`NativeBridgeServer`,
  [`desktop-ipc.md`](../protocol/desktop-ipc.md) §6.2) on a separate `bridge.sock`, alongside
  the binary `ipc.sock` (the §3 transport, A14). It exists so the macOS native clients — the
  Control **tray agent** and the Drive **File Provider extension** (`.appex`) — can stay thin
  Swift processes instead of reimplementing `BinarySerializer`. Its handlers translate JSON
  calls into real `ProxyGateway` / file-service operations JVM-side. Surface today:
  - *tray methods* (metadata only): `getSyncState`, `recentNotifications`, `listApps`,
    `openControlWindow` / `quitApp`;
  - *File Provider methods* (**plaintext file payloads**): `listFolder` / `itemMetadata` /
    `readContents` and `createFolder` / `createFile` / `modifyContents` / `moveItem` /
    `deleteItem`. `readContents` returns **decrypted** bytes; `createFile` / `modifyContents`
    accept plaintext bytes (base64 in the JSON envelope). The daemon does the
    encryption/decryption behind the bridge, so a connected client reads and writes the user's
    Drive files in the clear.

  On a signed macOS install both sockets live in the App Group container
  `~/Library/Group Containers/<TEAMID>.app.tenshu.shared/` so the **sandboxed** native clients
  can reach them. The container is **reachability, not a security boundary** (`desktop-ipc.md`
  §6.1, proposal §2.2): a same-user process can reach it too. The gate is therefore the same
  **A14 handshake** as the binary transport — and, as for A14, **that handshake is enforcing on
  desktop as of 2026-07-28**
  ([`desktop-ipc-client-identity.md`](../proposals/desktop-ipc-client-identity.md) P3): both
  `NativeBridgeServer` and the binary `UnixSocketServer` run one shared `PeerCredentialPolicy`
  chokepoint on `accept()` (`core-common` `transport/PeerCredentialGate.kt`), configured
  `strict = true` behind a real verifier (`MacPeerAttestation`, `:macos-helpers`), so a peer whose
  *running code* does not satisfy a Team-ID-pinned requirement is rejected and its channel closed
  before a frame is served. ⚠ The gate admitted every peer through Phases 2–3 — that window is what
  T-C-15 treats, and this paragraph described it in the present tense until 2026-08-21. Three
  carve-outs survive, all narrow: **(a)** developer mode (A16) downgrades a rejection to
  admit-with-warning, but is sourced from a build-type flag the packaged app never passes;
  **(b)** the verifier is **per OS, and the three are not equally strong** (amended 2026-11-30): a
  code signature on macOS, an MSIX package identity on Windows, a root-owned install path on Linux.
  The Linux one admits a same-user process that borrows a genuine launcher (T-C-11), so on Linux the
  plaintext file methods are **not served** on `bridge.sock` at all. An OS with no verifier attests
  nobody, and the selection names a branch per OS so that none falls into another's; **(c)** an admitted peer's *identity* is
  not used for per-method authorization inside the bridge, so **any** admitted first-party bundle
  reaches the File Provider methods, not only the tray agent and the `.appex` (`tech-debt.md`, the
  2026-08-21 IPC audit). The `com.apple.security.application-groups` entitlement remains defence in
  depth — it constrains *which signed bundles* may reach the container, but not an arbitrary
  non-sandboxed same-user process. **Relay exposure is unchanged**: every bridge method runs the
  same proxy/file-service path as the in-app client, so the relay still sees only
  ciphertext blocks (I1, House Rule #1). The File Provider extension is additionally a local
  component that **transiently holds plaintext** — on open it materialises decrypted bytes to a
  temp file in its sandbox container for Finder (I8; T-C-16).

- **A21. Desktop At-Rest Master-Key Store.** The desktop secret bucket persisted **encrypted at
  rest** (`DesktopMasterKeyStore`, `docs/proposals/desktop-masterkeystore.md` §3): the master-key
  secrets `SyncManagerImpl` writes via `storeSecret` — `RECOVERY_PHRASE` (A9), `UNLOCK_WRAPPER` /
  `BIOMETRIC_WRAPPER`, `OWNER_ID`, `JOINER_PAYLOAD`, and derived volume/identity key material
  (A1/A2) — held in an `AES-256-GCM` blob (`<data root>/<pkg>/secrets.enc`: the App Group
  container on a signed install since 2026-10-04, `~/.tenshu` on an unsigned dev run) whose 32-byte wrapping
  key lives in the **macOS login Keychain** (a generic-password item). This **changes the desktop
  at-rest exposure**: previously these secrets were in-memory-only and lost on restart (the device
  re-paired); now A1/A2/A9-derived material persists as ciphertext on disk so the device resumes
  its realm. On **Windows** (since 2026-11-10) the wrapping key is instead sealed with **DPAPI, user
  scope**, in `wrap-key.dpapi` beside `secrets.enc` (`DpapiWrappingKeyStore`; `WindowsDpapi` in
  `:windows-helpers`) — DPAPI keeps no store of its own, so the sealed key is a file. On **Linux**
  (since 2026-11-29) the wrapping key is an item in the user's login keyring, held by whichever
  freedesktop **Secret Service** the session runs (GNOME Keyring, KWallet) and reached over the
  session bus (`SecretServiceWrappingKeyStore`); `secrets.enc` sits in `~/.tenshu` as on the other
  desktops. The item is found by fixed attributes (schema `app.tenshu.control.WrappingKey`, the same
  per-data-root `service` name as the Keychain item), holds the key as Base64 text, and is only ever
  added, never replaced. Where no credential store gives a key (on Linux: no Secret Service, no
  default keyring, or a keyring that stays locked; DPAPI unavailable; `security` unavailable) the
  store falls back to in-memory and the old re-pair-on-restart behaviour; on Linux the app then says
  so. ⚠ A locked Linux keyring is that fallback for **one launch**: nothing is written, so the item
  and `secrets.enc` are both intact for the next one. The same holds, since 2026-11-30, for an open
  keyring that does not hold the key `secrets.enc` was written under. The wrapping key is
  the same indirection the biometric path reuses (A1/A2 wrappers, Phase 2). **Relay exposure is
  unchanged** — purely device-local at rest (House Rule #1 unaffected). The Android twin is
  `EncryptedSharedPreferences` (AndroidKeyStore-backed). Threats: T-C-17.

- **A32. iOS At-Rest Master-Key Store.** The iOS analog of A21 — the Control-on-iOS realm-device
  secret bucket persisted **encrypted at rest** (`IosSecureStorageDelegate`,
  `docs/proposals/ios-control-handover.md` C1). Control-on-iOS is a full, key-holding realm device
  (§3 / §11.1 of `ios-proxy-architecture.md`), so the same `storeSecret` material as A21 —
  `RECOVERY_PHRASE` (A9), `UNLOCK_WRAPPER` / `BIOMETRIC_WRAPPER`, `OWNER_ID`, `JOINER_PAYLOAD`, and
  derived volume/identity key material (A1/A2) — is AEAD-sealed (libsodium **XChaCha20-Poly1305**,
  the cross-platform `AeadBackend`) under a single 32-byte **wrap key** held as an iOS **Keychain**
  generic-password item, and the sealed blobs are themselves Keychain items. All items are
  `…ThisDeviceOnly`, so they are excluded from iCloud Keychain and device-to-device transfer (a
  foreign restore can't carry decryptable blobs). The wrap key has two protection modes: a
  non-prompting **baseline** (`kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`) and a
  **Secure-Enclave / `SecAccessControl` gate** (`kSecAccessControlUserPresence` over
  `…WhenPasscodeSetThisDeviceOnly`) that presents Face ID / Touch ID / passcode on first read,
  unwrapped-once-cached-per-process. Unlike desktop's Swift `KeychainHelper`, the gate is driven
  **in-process** from Kotlin/Native (`platform.LocalAuthentication` via the Keychain ACL — no helper
  binary). **Relay exposure is unchanged** — purely device-local at rest (House Rule #1 unaffected).
  The passphrase floor (`UNLOCK_WRAPPER`, Argon2id) remains cross-platform, so the biometric is never
  the sole credential. C1 ships the store + the gate capability. **Returning-user biometric unlock is
  now wired** via the cross-platform `BiometricUnlockDelegate` seam (`IosBiometricUnlockDelegate`),
  the iOS sibling of the Android/desktop delegates: enrollment (Settings → "Unlock with Face ID")
  mints a random 32-byte wrap-key, biometric-protects it in a **second** user-presence-gated Keychain
  item (`kSecAccessControlUserPresence` over `…WhenPasscodeSetThisDeviceOnly`, service
  `app.tenshu.control.ios.biometric-unlock`), and only then wraps the realm secret under it via
  `SyncManager.setUpBiometricUnlock` (`BIOMETRIC_WRAPPER`); the returning-user unlock screen then
  reads it back behind Face ID / Touch ID (`unlockBiometric`) instead of the passphrase. Same
  device-local, `…ThisDeviceOnly`, passphrase-floor properties as the A32 baseline — no relay/wire
  change (House Rule #1 unaffected); a later biometric-enrollment change does not invalidate it
  (userPresence, not `biometryCurrentSet`). Threats: T-C-18.

- **A24. Contact Graph & Identity Keyring.** `Person` / `TenshuIdentity` / `ContactInvite`
  (later `ContactSource`) rows including per-key verification state — personal-realm
  Syncables, ciphertext to the relay like any entity (House Rule #1 holds). The
  trust-relevant component is `TenshuIdentity.verification`: it is never auto-elevated,
  never transferred by merge/link (contact doc §6), and the UI checkmark is derived from it
  alone. Compromise (a forged `VERIFIED` row written by a realm device) requires a
  realm-device compromise, which is game-over for worse reasons. Threats: §8.13.
  *Amendment (2026-10-31, contacts v2, [`contacts-app.md`](../proposals/contacts-app.md) §9.10):*
  a `ContactSource` card's `PHOTO` lines over 64 KiB now ride the **encrypted content plane**
  (CEK-sealed AEAD chunks addressed by a random per-relocation `contentId`, ADR 0017) instead of
  the row's own block, the card keeping a placeholder. **No trust-boundary change:** the photo was
  relay ciphertext before and is relay ciphertext now (House Rule #1). The relay learns one thing
  it did not: that a content object belongs to a contact row (its edge) and its size class — the
  same size it already saw as an outsized entity block. Deletion is now propagated: `DeletePerson`
  tombstones the rows it deletes, which also retires the photos' edge so they are reclaimed.
  *Amendment (post-handshake re-verification, [`contacts-app.md`](../proposals/contacts-app.md)
  Ph5 / D4 / Q2a):* `TenshuIdentity.verification` becomes reachable **after** the handshake
  window, through two new `:contact-service` ops. `GetContactSas(fingerprint)` derives the
  §5.3 six-digit code for a stored key; `VerifyTenshuIdentity(fingerprint, verified)` records
  the user's verdict, moving `UNVERIFIED ↔ VERIFIED` and **refusing to touch `ATTESTED`** in
  either direction (that rung is Rei-carried, v3, and outranks a device-local human
  judgement). **The A24 invariant is unchanged and is what the design turns on: verification
  is still never auto-elevated.** `verified = true` is only ever the record of a person
  answering *"did the digits match?"* — there is no cryptographic check at this boundary,
  because the check is the out-of-band comparison itself. **Nothing new is exposed.**
  `deriveContactSas` is over the two identity **public** keys, so the code is computable by
  anyone holding both and is not a secret (§5.3); returning it to a realm app reveals nothing
  a realm device did not already hold, and the derivation is done proxy-side only because the
  app has no view of its own A13. **No relay, wire or protocol delta:** re-verification needs
  no exchange at all — the derivation is session-independent, so each side computes the same
  digits locally and each records its own verdict on its own row, which then replicates as an
  ordinary personal-realm Syncable (House Rule #1 holds). The reachable-state change is that
  a *realm-device* compromise can now forge a `VERIFIED` row at any time rather than only
  during a live handshake — unchanged in kind (it was always writable by a realm device) and
  bounded by the same "realm-device compromise is game-over for worse reasons" argument.
  Threats: §8.13 (T-CI-09b).
  *Amendment (synced dismissal, [`control-central-notifications.md`](../proposals/control-central-notifications.md) Phase 4):*
  Control's central-notifications surface records a **`DismissedRequest`** `Syncable(Eager)`
  row when the user marks an inbound actionable request seen, so the dismissal clears the
  unread badge + pinned card on **every** paired device (the synced-dismissal point of
  Phase 4). It carries a **single field** — the request's content-derived id, either
  `grant:<grantorFingerprint>` (an A27 grant) or `invite:<inviteId>` (an A25 invite) — and
  nothing else (no claimed name, no SAS, no timestamp). It is a personal-realm Syncable,
  **ciphertext to the relay like any entity (House Rule #1 holds)**; no change to the
  relay's data shape or the sync protocol (it is an ordinary new entity type that replicates
  in `SyncBlock`s, keyed by `requestId` so concurrent dismissals on two devices union-merge
  rather than clobber). **Device-exposure delta: nil-new.** The fingerprint/inviteId in the
  marker is already held at rest on that device inside the very `PendingGrant` (A27) /
  `ContactInvite` (A24/A25) row the dismissal refers to — a compromised device learns
  *which already-known requests the user chose not to act on yet*, no new identifier. Copy
  rendered to OS notifications stays generic/kind-only as before (§6). Threats: §8.13.

- **A25. Invitation Capability & Handshake State.** Per invite: the link triple
  `(inviteId, K_link, inviter A13 pub)` riding an outside channel; the inviter-side
  `ContactInvite` (stores `SHA-256(K_link)` only — the raw capability is never persisted
  inviter-side); the invitee-side `PendingRedemption` (raw `K_link` at rest in
  `SecureStorageDelegate` for ≤ 72 h — the deliberate deviation from A8's in-memory-only
  posture, justified by the asynchronous window and bounded by the terminal-state
  clearing in the protocol doc §7.2); relay-side `(inviteId → ownerId, expiry, state)` +
  sealed mailbox blobs. One-time, 72-hour default TTL, revocable before redemption.
  The relay never holds `K_link` in any form. Threats: §8.13.

- **A26. Member Authority Keypair.** A fresh Ed25519 keypair minted **per (member, shared
  realm)** (`shared-realm-membership-grant.md` D2). Its *private* key is
  personal-realm state (a `MemberAuthorityKey` Syncable row, at rest like A24 — ciphertext to
  the relay) and signs the member's per-realm device bindings; its *public* key is what the
  realm-master capability (A27) vouches for, and is registered relay-side as a foreign-realm
  device admitter. Realm-local **by construction**: the relay cannot correlate it with the
  member's personal `ownerId` (the Q30 per-realm-credential lever), so compromise stays scoped
  to the one realm and **does not yield Kr** — it admits attacker *devices* to that realm until
  revoked (a write-capable-member compromise, not a key disclosure). Threats: §8.14.

  **As-built custody (GR-3, `shared-realm-membership-grant.md` §11.1):** the **owner** mints
  A26 at *grant* time (the landed pre-signed capability requires it) and ships the private key
  inside the grant payload (A27 — sealed to the grantee's A13, so the relay/inbox never see
  it); the owner discards the private half after sealing, keeping only the public key to
  revoke. The owner therefore transiently holds A26-private — **not an escalation**: holding
  the realm master (A1), the owner can already admit any device to *its own* realm, so a
  realm-scoped A26 grants it nothing it lacks. All A26 properties above (freshness,
  realm-locality, relay-unlinkability, one-key revocation) are preserved; only D2's "the
  member mints" sequencing changed.

  **Durable owner roster (GR-6, `shared-realm-membership-grant.md` §12):** since the owner
  discards A26-private but needs the A26 *public* key to revoke later, it persists that public
  key (only) in a `GrantedMembership` Syncable row in its **own personal realm**, keyed by the
  in-realm `memberId`. Master-signed-capability material, never a secret — syncing it to the
  owner's devices is House-Rule-#1-safe and lets *any* owner device remove a member.

- **A27. Membership Capability & Grant Payload.** Per grant: the realm-master-signed
  **capability** `(realmId ‖ memberAuthorityPub ‖ epoch ‖ issuedAt)` binding A26 to the realm;
  and the **sealed grant blob** `{grantId, realmId, wrappedKr, capability, label,
  grantorFingerprint}` riding the `/sync/grant/{address}` mailbox. The blob carries the realm
  key (Kr/A12) **wrapped to the grantee's A13**, so a relay/mailbox compromise yields nothing
  without the grantee's A13 private key; the mailbox address is an HKDF of the contact
  handshake's shared secret (`deriveGrantAddress`), derivable only by grantor + grantee, never a
  public identifier. Single-pickup + 30-day TTL. The matching revocation
  `(realmId ‖ memberAuthorityPub ‖ epoch ‖ revokedAt)`, also realm-master-signed, lives in the
  relay's append-only per-realm revocation list. The relay never holds Kr or the grant address's
  derivation inputs. Threats: §8.14.

  **Grantee-side quarantine store (GR-6, `shared-realm-membership-grant.md` §12):** the inbound
  poll (`pollPendingGrants`) picks the sealed blob off the single-pickup mailbox and stores it
  **still sealed** in a `PendingGrant` Syncable row in the grantee's own personal realm (D4
  quarantine — the user accepts/declines explicitly). The stored blob is the same A27 ciphertext
  the relay held, sealed to the grantee's A13; persisting it in personal-realm state is the same
  posture as A26-private storage (`MemberAuthorityKey`). Accept consumes + tombstones it; decline
  tombstones it. No relay/protocol change — the poll is the existing anonymous mailbox `GET`.

- **A1 durable owner custody of the shared-realm master (GR-6).** Before GR-6 a shared realm's
  Ed25519 master keypair (A1 for that realm) lived only in the in-memory `RealmContext` the
  creating session built — so the owner could grant/remove members only that session. GR-6
  persists it as an `OwnedRealmMaster` Syncable row in the owner's **own personal realm**
  (private key included, at rest like the personal A1/A24 — ciphertext to the relay). It syncs to
  the owner's paired devices, so any of them can grant/remove. No escalation: every owner device
  is, by identity, the realm owner; the relay never sees it in any form. Threats: §8.14 (T-GR-03
  forgery still requires this key).

- **A28. Commerce identity & payment set.** Billing identity, contact email, processor customer
  ID, subscription/entitlement state, statutory invoices — real PII, the **first** in the system.
  Lives **only** in the commerce plane (`:commerce-service`), never in the data plane: never on
  the relay, never in a realm, never on the wire to either (House Rule #1; commerce↔relay D1).
  It began as a whitelist bootstrap (`commerce-billing-plane.md` §8 Phase 1) but is now a
  **persisted PII store** (`commerce-accounts-and-sessions.md`): a durable Postgres holding accounts
  (email, `stripe_customer_id`, rail), the re-bindable `account↔ownerId` link (A30), the entitlement
  ledger, email-OTP + session rows (both stored **hashed**), versioned ToS/consent acceptances, and —
  with the Stripe rail (Phase 4) — **statutory invoices**. Retention splits (§5.2): the operational
  tables are erasable (GDPR), while `invoice`/`acceptance` are append-only (~10-year, survive account
  erasure, WORM-archived) under the legal-obligation basis. At-rest encryption + tight access control
  + audited backups are deployment obligations on this now-crown-jewel store; it stays on the commerce
  host, never the relay (D1).
  *Amendment (2026-10-23, self-service account deletion — `commerce-accounts-and-sessions.md` §9.7):*
  erasure is now a code path, not a manual process. `eraseAccount` closes the account and **removes
  the person** from the operational store — the email is replaced by an `erased:<id>` tombstone (no
  `@`, so no lookup by address can reach it), `email_verified_at` / `display_name` are cleared, and
  every session, pending OTP and marketing-consent row is deleted. ⚠ The account **row stays,
  pseudonymous**: the closure sweep, the subscription-cancellation retry and the statutory
  `invoice`/`credit_note`/`acceptance` rows all key on its `id`, and it keeps `stripe_customer_id` /
  `iap_original_txn_id` for those sweeps and for attributing a late chargeback. What survives
  therefore names no person *here* — but the processor (Stripe/Google) still holds the billing
  identity under that customer reference, and `acceptance.ip` survives as statutory evidence.
  ⚠ After a re-signup from the same realm the erased row is **linkable** to the new account: both
  carry the same `account_owner.owner_id`, so whoever reads the commerce store can join "the erased
  account" to "the person who came back".
  *Amendment (2026-10-24, store-review sign-in — `commerce-accounts-and-sessions.md` D13 / §9.8):*
  A28 now carries **static credentials**: per unpublished review account (one per store), the HMAC
  under a box-side key of its own fixed 6-digit code, which signs in and confirms deletion for that
  account only; plus persisted failure logs — the review lockout and, for every address, the daily
  cap on failed code checks (keyed by the address's SHA-256, deleted on erasure) — and a fingerprint
  row that ends review sessions when a code rotates. Off unless configured; on while configured.
  Threats: §8.15 T-CB-11, T-CB-12, T-CB-13.
- **A29. Commerce entitlement signing keypair.** Ed25519. Signs the entitlement **token** (the
  relay-verified bearer credential) and the synced `Entitlement` **record** (the on-device
  verify-on-merge path). The **private** seed is a commerce secret — `:commerce-service`'s
  `ISSUER_SEED`, never on a device or the relay (custody = the deferred KMS/HSM item; v1 = an
  env-supplied seed, with a committed *dev* seed for local runs, insecure by design). The relay
  holds only the **public** key (`ENTITLEMENT_ISSUER_PUBKEY`); devices pin it
  (`EntitlementSignature.COMMERCE_PUBLIC_KEY`). Compromise = forged entitlements — a **billing/DoS**
  problem, **not** a confidentiality break: a forged token still decrypts nothing (it only asserts
  a tier the relay would honour for *writes*). Rotation is `keyId`-tagged (the token `kid`); the
  relay holds current + previous public keys during a rollover.
  ⚠ **A build may carry one more issuer (2026-10-12, `entitlement-trust-anchor-distribution.md`
  D3a).** `TENSHU_EXTRA_ISSUER=<publisherId>:<public key>` at *compile* time adds a single issuer
  to a client's trust set, for a non-production plane whose commerce signs with its own seed (the
  dev lab, `ops-dev-lab.md`). Three properties bound it: it is **additive under a new id only** —
  the built-in ids resolve first and the build refuses them, so it cannot replace or widen A29's
  production anchor; it is **never in force in a release binary** (nor in a web bundle unless that
  bundle's own build was handed it — a line left in `local.properties` or a `gradle.properties` does not count); and it changes nothing the
  relay accepts, which still verifies against its own configured key. The residual is a debug
  build that trusts a test plane's issuer for the `hasStorage` gate and for display — on a plane
  that issuer already controls.
- **A30. The account↔`ownerId` link** *(minimal variant only)*. The join that I-CB-1 (strong)
  eliminates. The v1 **minimal** variant binds the entitlement token to a relay `ownerId`, so the
  commerce plane (and the token itself) carries an `account → ownerId` mapping. Consequence:
  anyone joining *both* planes (a breach of both, or a subpoena reaching both) can walk person →
  realm → ciphertext metadata. The **strong** variant (blinded tokens, decided Q1: blind RSA)
  removes this asset entirely. Documented de-anonymisation vector for as long as the minimal
  variant ships (see I-CB-1, T-CB-04). The token format is **blinding-ready** (`ownerId` is an
  optional claim; the verifier never requires it) so the upgrade is a token-issuance change, not a
  relay-verifier rewrite.
  ⚠ **Widened 2026-11-22 (T-CB-14):** for an owner of a shared folder the mapping is now
  `account → personal ownerId + owned shared-realm ids` (`realm_allowance`). Members never enter it,
  and account erasure deletes the rows.
  *Amendment (SL-7, 2026-11-26, `shared-realm-lifecycle.md` §7.5):* a row also keeps the realm master's allowance proof
  it was granted on (a public key, a signature, the session's **hash**, a size and a time). At a self-service deletion a
  row with a proof moves to `realm_closure_due` (realm id, proof, closure time) **without the account id**, so the link
  still goes with the erasure; the realm id outlives it until the share is erased.
- **A31. EPC rendezvous channel state & pairing capability.** Per app↔proxy pairing: the
  out-of-band pairing seed (shown by the proxy as QR/link, scanned by the app — **never
  relay-visible, not even hashed**, like the device-pairing QR and `K_link`), the
  HKDF-derived `/sync/epc` mailbox session id it seeds (`deriveEpcRendezvousSessionId`), and the
  relay-side mailbox contents (opaque sealed `EpcSession` frames + `(sessionId, direction, seq,
  expiry, owner-binding)` metadata). The derived X25519 session keys are ephemeral, in-memory
  channel state (asset **A8** class). The pairing seed grants *channel rendezvous*, not data
  access — what the app then sees is whatever the proxy chooses to expose through the channel,
  mediated by Rei (measure 3, iOS Phase 5). Custody: the seed lives only in the proxy's pairing UI
  and the app after scanning; the session keys only in each end's memory for the channel's life.
- **A33. Device-Admission Capability (keypair + cert chain).** Per realm device: a fresh Ed25519
  **admission keypair** (the personal-realm analogue of A26) plus a **capability-cert chain**
  rooting its authority in the realm master key (A1) — each link
  `LP("tenshu-admit-cap-v2") ‖ LP(ownerId) ‖ LP(deviceA33Pub) ‖ LP(deviceId) ‖ LP(mintedAtEpoch)`
  (length-prefixed, §7d), signed by the
  parent's A33 (or by A1 for the root link). Holding A33 + chain lets a device **admit new
  devices** (sign pairing-response delegations) and — chained minting — create further admitters,
  which is the resilience property: losing the realm requires losing *every* device *and* the
  recovery phrase, not the first device and the phrase. Deliberately **not** A1: a stolen device
  yields a *revocable* minting capability (the `/sync/admission/revoke` ledger; every chain
  through a revoked cert dies with it), never the master key or the recovery seed
  (`delegated-device-admission-authority.md` §2, the Option-A/Option-B decision). Custody: the
  private key is held like A4 (in memory + wrapped at rest); the cert chain is public,
  relay-visible material the relay verifies but cannot mint. Delivered to a joiner inside the
  ECDH-encrypted pairing key-blob (v2 fields), which the relay forwards but cannot read — or,
  for the P4 migration/re-root path, minted *locally* by the device itself with only the public
  key announced (A4-signed `AdmissionKeyAnnouncement`) and only the public cert chain granted
  back (`AdmissionCertGrant`): the private half never leaves the device on either path.
- **A34. Health & fitness data (GDPR Article 9 special-category).** The Tenshu Fit app's health
  record set — `:health-service`'s `Workout` / `DailyActivity` / `SleepSession` / `HealthSample`
  (heart rate, weight, SpO₂, respiratory rate) / `MedicalRecord` (medications, immunisations,
  allergies, conditions), and — deferred but designed — GPS routes and per-second HR streams.
  This is **GDPR Article 9 special-category** data and among the most sensitive on the platform:
  routes reveal home/work/movement patterns, medical records reveal diagnoses. **Custody is the
  ordinary sealed sync plane** — these are feature-service entities keyed and encrypted exactly
  like file metadata (A2/A3 volume/epoch keys), and the dense payloads (routes, HR streams) ride
  the **encrypted content plane** like file bytes (ADR 0017), so **no health field is ever
  relay-visible** and House Rule #1 is unchanged: the relay sees ciphertext blocks and a device
  identity (A4), never a step count or a diagnosis. **Acquisition** is the new surface: the
  `HealthImporter` seam (`timeline-services.md` §4.2) reads from platform sources — Health Connect
  (Android) / HealthKit (iOS) under their explicit per-permission consent grants, or an explicit
  FIT/TCX/GPX file pick — and maps into the neutral schema in `commonMain`; an importer must
  acquire only under that explicit user consent and must never route a sensitive field into a
  relay-visible metadata position. **Platform constraint:** HealthKit-derived data must not be
  used for advertising or AI/ML (Apple ToS); mirror as a hard product rule. **Residual:** health
  data at rest on-device shares the platform secret/keystore custody of the realm keys (A21/A32);
  a device compromise that already yields the realm keys also yields the health data — no new
  at-rest trust boundary beyond the existing per-app store. **Custody as-built (2026-07-13):** the
  sealed-plane custody described above is now what the code actually does. Until this date the Fit
  app did *not* store health data in the sync plane at all — it hosted its own in-process
  `:health-service` over an **in-memory** store, so health rows lived only in Fit's process (never
  written to disk, never synced, and silently lost at process death; see `fit-app.md` §10). Fit is
  now a **client of the Control proxy** like Drive: health entities are read and written over IPC,
  land in Control's durable store, and sync as ordinary feature-service entities under A2/A3 — no
  relay-visible field, House Rule #1 unchanged, no new relay surface. The at-rest residual above is
  therefore now the *real* one: health data shares Control's store and the realm-key custody
  (A21/A32), rather than being confined to a volatile per-app store. *Status:* the schema entities
  (`:health-service`) + the import **seam, writer, and reference importer** have landed (Fit P5.1),
  the **Android `HealthConnectImporter`** — the first real acquisition path — has landed under
  Health Connect's per-permission consent (Fit P5.2, on-device verified), and the **Android recorder**
  (GPS / BLE HR / step counter) persists routes + HR streams via `Workout.Streams`. The iOS HealthKit
  importer and desktop/web file import are later slices. **Streams custody as-built (2026-07-23,
  read-scaling option B):** `Workout.Streams` now *actually* rides the encrypted content plane as
  this entry always described — a `dynamicProperty(Syncable(OnDemand))` emitted as CEK-sealed AEAD
  chunks off the external `FileDatabase` (`/.health/streams/{workoutId}`), fetched lazily by
  receivers. Until this date it in fact rode the *eager entity block* (sealed under A2/A3 all the
  same — no relay-visible field either way, House Rule #1 unchanged in both directions); the move
  changes scaling and receiver-side residency, not the trust boundary. **Durable recorder outbox (2026-07-18,
  `fit-app.md` §9.13):** a finished recording is journalled as plain JSON — route + HR included — in
  **app-private storage** (Android `filesDir/workout_outbox/`; the desktop app-data dir) until its
  store write is confirmed, so a save against an unreachable Control survives process death instead
  of being lost. Local-only, never a wire format, deleted on confirmed write; at rest it shares the
  same per-app custody residual as the store above (a device compromise that yields the store also
  yields the journal). Mirrors Timeline's visit outbox posture (A35). **In-flight capture journal
  (2026-07-25, `fit-app.md` §13.5):** the recorder (Android **and iOS**) additionally journals the
  *in-progress* session — route fixes + HR samples as plain lines in the same app-private storage
  (Android `filesDir/recording.journal`, appended; iOS Application Support, atomically-replaced
  snapshots; flushed ~every 15 s) — so a process death mid-workout recovers as a reviewable draft
  instead of losing the recording. Same posture exactly: local-only, never a wire format, deleted
  when the workout is saved or discarded; the identical per-app at-rest residual.
- **A35. Precise location — visits & traces (special-category-adjacent).** The Timeline app's
  location capture: the continuous background stream of coordinates that live capture
  (`timeline-ingestion.md` §4) turns into `Visit` moments (`:timeline-service`) and `Place`s
  (`:place-service`). This is the **single biggest sensitivity escalation the platform has taken
  on** — a location history reveals home, work, daily routines, and presence, and is
  special-category-adjacent (it can expose religion, health, and relationships by inference).
  **Custody is the ordinary sealed sync plane** — `Place`/`Moment` are feature-service entities
  keyed and encrypted exactly like file metadata (A2/A3 volume/epoch keys), so **no coordinate is
  ever relay-visible** and House Rule #1 is unchanged: the relay sees ciphertext and a device
  identity (A4), never a latitude. **Acquisition is the new surface, and it is the tightly
  controlled one:** (a) capture is **opt-in, off by default, and revocable** — nothing captures
  until the user explicitly enables it; (b) a **persistent OS indicator runs whenever capture is
  active** (the Android `location` foreground-service notification; mirror the intent on iOS); (c)
  the visit-detection clustering (`VisitDetector` / `detectVisits`) runs **on-device in
  `commonMain`, and raw pings are never stored** (§8 raw-ping decision) — only dwell centroids and
  durations reach the schema; (d) **geocoding egress** (turning a coordinate into a place label)
  goes **direct to the provider / self-hosted, never via the relay** — the relay must never learn
  a location — and only behind its **own persisted, revocable opt-in** (`PlaceGeocodingControl`,
  off by default; one gate for capture-time and import-backfill lookups alike, because a backfill
  sends the coordinates of the user's *entire imported history* to the provider). "Native ≠
  private": the device tier is the platform **address** API (`android.location.Geocoder` /
  `CLGeocoder`), which is server-backed — an enabled lookup sends the coordinate to the OS
  vendor. What is persisted is the returned label text on the sealed `Place` row (platform
  address output is storable; never Places-SDK content, never a raw provider response; at most a
  foreign-key external id besides — `timeline-ingestion.md` §5, `place-geocoding.md` §5).
  *As-built (2026-07-17, G2):* Android `AndroidReverseGeocoder` behind `PlaceLabelEnricher` —
  consent re-checked before **every** lookup (disabling stops a run mid-way), blank-only label
  fill so a user-authored name is never replaced, ~1 rps throttle, per-session fruitless-lookup
  memoisation. *As-built (2026-07-19, P3 — proxy-mediated POI geocoding):* the Timeline Android app
  **deliberately holds no `INTERNET`** (manifest `tools:node="remove"`; its map + capture egress is
  Control's), so venue-name (POI) geocoding cannot call out from the app. A **`ReverseGeocode` op on
  `:map-region-service`** routes the coordinate through **Control** (the trusted proxy, which does
  hold network access), which reverse-geocodes via Photon (OSM POI names) and returns only the label
  — exactly as region tiles are already fetched proxy-side. This keeps the egress off the app *and*
  off the **relay** (Control ≠ relay; the relay still never learns a location, HR #1), still behind
  the same `PlaceGeocodingControl` opt-in (the app-side `ProxyReverseGeocoder` tier is chained ahead
  of the platform address geocoder, both gated by the enricher). The provider endpoint is
  configurable (self-hosted Photon preferred; komoot public default under consent). Nothing new is
  persisted beyond the label text already covered above. *Correction (2026-10-17):* until then two
  callers bypassed that opt-in — the transit-stop lookup (`nearestTransitStop`, whose proxy falls back
  from tiles to Photon) and the place picker's candidates — so transit-leg endpoints reached komoot
  with the opt-in off (on iOS, every leg). Every Timeline call to a geocoding op now goes through one
  consent-checking gate, `PlaceGeocodingEgress`, enforced by a source guard test; an absent control
  refuses (`place-geocoding.md` §5.1). (e) bulk **import** of a Google/Apple export
  treats the file as untrusted input. An
  importer/capturer must acquire only under that explicit consent and must never route a coordinate
  into a relay-visible metadata position.
  (f) **Map *rendering* is a second egress surface on this asset, distinct from capture and from
  geocoding** — and it is *viewing behaviour*, re-derived from the UI rather than from the sensor:
  which place, trip or workout the user chose to open, and when. The default renderer is **MapLibre
  over Tenshu-served tiles** (`maps-region-delivery.md` D6/D10 — a coarse viewport pattern by IP at
  our own CDN, reducible to **zero** by holding a region offline, and never the app's own egress:
  the map apps stay `INTERNET`-stripped, R1). On **iOS and macOS**, a user MAY elect **MapKit** instead
  (`ios-apple-maps-option.md`, accepted 2026-08-13; macOS via `map-snapshot-helper`, its §8.5): **off
  by default, revocable, and scoped to one app** — each first-party app holds its own election
  (`NSUserDefaults` under route 1 on iOS, a per-launcher `Preferences` node on macOS), so it does not
  travel between Fit, Timeline and Maps (its D9/D10). It is made in the app's settings or by the
  first-use question under a hero (`control-settings-topics.md` §7a, §17), which preselects nothing and
  whose *Decide later* keeps the default; nothing reaches Apple before the user picks it. On macOS desktop the default renderer is MapLibre over
  device-local PMTiles (`desktop-basemap-renderer.md`), fed by the same proxy range stream as
  Android, so T-MR-03's viewport pattern at our own tile host applies. ⚠⚠ The engine has a working
  HTTP stack and a remote default style: offline is a property of **our style**, so every call site
  passes it and the no-egress style guard stays load-bearing. Fetched tiles are a coarse record of where
  the user looked, so they live in each app's own Caches directory, **never** the shared App Group. On Windows there is no renderer yet,
  and the surface says no map is available. An elected device discloses viewport and IP **to Apple at
  view time**, and unlike our own plane that is **not reducible to zero** — there is no offline
  variant of it. ⚠ The election governs the three detail heroes and the full-screen route they open
  (its D6, amended 2026-11-23), where each pan or zoom discloses the area moved to; never the region
  picker or an Explore surface. **Custody is unchanged under either renderer:** no coordinate
  reaches the relay, `Place`/`Moment` sealing is untouched, and House Rule #1 is not in question —
  this is a render-time decision with no wire, schema or relay component. Threats: **T-MR-05**. **Custody as-built (2026-07-13):** as with health (A34),
  the sealed-plane custody described here is now what the code does. Until this date the Timeline and
  Maps apps hosted their own in-process `:timeline-service` / `:place-service` / `:health-service`
  over an **in-memory** store, so captured visits and places lived only in the app's process — never
  written to disk, never synced, and silently lost at process death (`timeline-app.md` §10,
  `maps-app.md` §7). Both apps are now **clients of the Control proxy** like Drive: moments, places
  and visits are read and written over IPC, land in Control's durable store, and sync as ordinary
  feature-service entities under A2/A3 — no relay-visible coordinate, House Rule #1 unchanged, no new
  relay surface. Two consequences worth stating plainly: (i) the at-rest residual below is now the
  *real* one (location history shares Control's store, not a volatile per-app one), and (ii) the
  **launch-time fixture seeding both apps performed is gone** — writing fabricated moments/places
  into a durable, *synced* realm would have pushed invented location history to every paired device.
  **Residual:** like health (A34), location data at rest
  shares the platform secret/keystore custody of the realm keys (A21/A32) — a device compromise that
  already yields the realm keys also yields the location history; no new at-rest boundary beyond the
  existing per-app store. *Status:* the neutral capture DTOs, the **device-free visit detection**
  (`VisitDetector` batch + the `detectVisits` streaming operator), the DI-bound `LocationCaptureSource`
  seam, and the `LocationCaptureEngine` write loop have landed (I3a / I3b-1). The Android
  `FusedLocation`/`LocationManager` capture behind the foreground-service capture indicator, the
  background-location consent grant, and the explicit in-app opt-in are the next slice (I3b-2;
  on-device pending). *As-built (2026-07-24, M4/I4-2 — iOS capture):* the iOS acquisition surface
  is live with the same posture. (a) off by default behind its own persisted opt-in
  (`IosTimelineCaptureControl`; the Settings toggle tap is the consent moment and triggers the
  Always-authorization request; a denied/restricted grant resets the flag); (b) the persistent-
  indicator intent is met by the **OS's own surfaces** — iOS shows the location-arrow status
  indicator on deliveries and attributes background access in Settings ("Always" apps are
  user-auditable), and unlike Android no app-drawn indicator is possible for `CLVisit`/
  significant-change monitoring (there is no long-lived process to pin a notification to);
  (c) acquisition is **coarse by construction** — `CLVisit` dwell events plus
  significant-location-change fixes (~hundreds of metres apart), no continuous standard updates,
  no `location` background mode — and raw fixes still are never stored (the shared segmenter →
  decimated trace path, §8 raw-ping decision); custody is unchanged (writes ride the sealed
  route-1 in-process plane; no new relay surface, HR #1 intact). The geocoding rail on iOS remains
  behind its own `IosPlaceGeocodingControl` opt-in as documented under (d).

- **A37. The realm schema epoch vector (which apps the user runs).** The
  `RealmSchemaEpoch` row (`core-schema-evolution.md` §7.1, E2d): per service that has ever written
  data in this realm, the highest schema version any of the realm's devices has emitted under. It is
  what lets a lagging device discover it must stop pulling before it garbles blocks it cannot parse
  (§7.3's pull-fence). **Custody: ordinary sealed sync plane** — it is a `Syncable` row like any
  other, so it rides an encrypted `SyncBlock` and the relay never sees it (House Rule #1). That
  placement is a *security decision, not an implementation detail*: the vector is **per service**, so
  a relay-visible copy would leak **which apps the user runs** — a Fit entry identifies a
  fitness-app user, a Timeline entry a location-tracking user — turning a compatibility mechanism
  into an app-inventory side channel. Contrast the relay's own plaintext compatibility number: as of
  **E2e** (§7.5, as built §7.8) the 426 gate on `/sync/realm` reads `RELAY_PROTOCOL_VERSION` — the
  relay's *own* wire contract (routes, bodies, `SyncBlock` envelope, auth, blob-ref format) — which
  carries no information about the user at all. The plaintext `formatVersion` that gate used to read
  (A9-adjacent: one global integer leaking "this user upgraded") is **no longer read by the relay**, so
  the metadata the relay learns here *shrinks* rather than merely staying acceptable. Clients still
  send the field through the E2e transition window; an E2e relay ignores it. **Residual:** at rest the row shares
  Control's store and therefore the realm-key custody of A21/A32 — a device compromise that already
  yields the realm keys also yields the epoch vector, which is strictly less interesting than the
  data it describes. No new relay surface; no new key material.

- **A40. Face templates and person labels (GDPR Article 9 special-category).** Two artifacts with
  two custodies, and **the split is the protection** (`photos-people-and-pets.md` §3.1, IN-D5).

  **Templates** — per-face identity vectors derived on-device by the user's own opted-in devices —
  are **device-local and never enter the realm**. They live in a per-device append-only log
  (`DefaultFaceTemplateStore`, `/inference/faces.log`) that syncs nothing, appear in no schema, are
  re-derivable from content the device already holds, and are dropped when the local store is wiped.
  ⚠⚠ **No biometric template is ever realm data**, so none is ever relay-visible and there is no
  ciphertext on the relay from which one could be recovered. The read operation (`faceGroups`)
  enforces this at the boundary: it groups templates in-process and returns **file paths, an
  ephemeral group id, each face's box and each photograph's face count** — no vector crosses IPC, so
  an app process renders People while holding no biometric data at all. ⚠⚠ **That last clause holds
  where the proxy is another process (Android, desktop), and not on iOS route 1**, where the proxy
  runs inside Photos' process: there the boundary is the operation, not a process (*Faces on iOS
  route 1*, below). ⚠ The box and the count
  (IN-6 F6a, inference service v2) are **position, never identity**: they say where a face is and
  how many a photograph holds, not whose it is, and the app uses them only to crop a header face and
  to filter "Only them". Adding anything identity-bearing to that return is a change to this entry.

  **Person labels** — `MediaLabel` rows meaning *this photo shows Anna* — **are** realm data, and
  are special-category under Art. 9 because they associate an identified natural person with an
  image. Custody is the ordinary sealed sync plane: keyed and encrypted like every other row (A2),
  so **House Rule #1 is unchanged — the relay sees ciphertext blocks and a device identity (A4),
  never a name and never a face.** ⭐ The label's content is a string the user typed, never a model
  output, and it is stamped `ModelProvenance.User` so that no re-index may treat it as a stale
  model opinion and overwrite it. `nameFaceGroup` is the **only** operation in this feature that
  writes realm data; it carries a path and a name and nothing else, and widening it is a change to
  this entry (House Rule 2). *(Widened 2026-11-29 by `renamePerson`, below.)*
  ⚠ **The browser renders names, read-only** (`photos-app.md` §42.7, 2026-11-17). A browser device
  already received these rows as a sync peer. Showing them adds no artifact and no write, and the
  tab never holds or derives a template: no model runs there, and no face op is mapped.

  **Pets beside it (`photos-pets.md` PT-3b, 2026-11-19), not inside it.** Pet recognition copies this
  split under its **own** capability, `PET_RECOGNITION`, with its own two switches (realm ∧ device,
  absence = no, Settings only). ⚠ **Not special-category** — an animal is not a natural person — but a
  pet's name on photographs of a home is still personal data about its owner, so it takes the same
  custody. **Pet templates** (DINOv2-S vectors, one per cat or dog) live in a **separate** device-local
  log, `/inference/pets.log` under its own magic: never realm data, never relay-visible, wiped with the
  local store. `petGroups` returns this entry's shape — paths, an ephemeral group id, boxes and counts —
  and no vector crosses IPC. **Pet names** are `MediaLabel` rows with capability `petRecognition`,
  stamped `ModelProvenance.User`, sealed like every row (A2): House Rule #1 unchanged. ⚠⚠
  **`namePetGroup` is a second realm-writing operation** beside `nameFaceGroup`, carrying a path and a
  name and nothing else; widening it is a change to this entry. ⚠⚠ **Withdrawal is per switch**: an
  explicit `PET_RECOGNITION` switch-off deletes `pets.log` (and its rejections) and never `faces.log`,
  and a face switch-off never touches `pets.log` (`MediaIndexerPetsTest`, `PetOperationsTest`).

  **Label edits (IN-6 F6c-1, 2026-11-29; `photos-people-and-pets.md` §6a F6c.4).** `renamePerson` is
  the second operation that writes face realm data, and the first that **deletes** it. It carries two
  typed names and nothing else (the proxy finds the rows itself), writes only rows stamped
  `ModelProvenance.User` and copies that stamp rather than re-deriving it, and never touches a row a
  model produced. A merge is the same operation onto a name that already exists. Every new row is
  written before any old one goes, and the old rows go as **ordinary tombstones on the sealed sync
  plane** through the same `TombstoneEmitterHolder` the file service uses: the relay sees a keyed wire
  id (EI-1) and a `DeleteBlock`, never a name, so **House Rule #1 is unchanged**. ⚠ The relay can see
  the *shape* of a rename (a burst of N saves and N tombstones), as it can see a naming today: no new
  metadata class. ⚠⚠ An emitter that cannot name the tombstones (a locked realm) deletes nothing: both
  names stay visible, never a silent local-only delete the relay's echo would undo. Consent gates it
  exactly as it gates `nameFaceGroup` (realm ∧ device). The device-local rejections follow the rename
  in place (D6) and keep the templates' custody.
  **Contact names (F6c.10).** Photos reads the display names in the user's own contacts (`Person`,
  A24) on the device, to ask *"Is this Anna Schmidt from your contacts?"* about a named person. ⚠⚠
  Nothing is written to the contact and **no link between a person label and a contact is stored**: a
  Yes is an ordinary `renamePerson` to the contact's name, and a No is held in memory for that run of
  Photos only. A face is never compared with a contact's photo. A stored link (`personId`, D10) would
  be a change to this entry and to A24.

  **Acquisition is gated twice** (IN-D3): a realm switch and a per-device switch, both defaulting
  to *no*, offered in Settings only and never during onboarding, with consent re-read per file so a
  withdrawal stops a running pass rather than taking effect at the next one. With no consent the
  photograph's bytes are never read. ⚠⚠ Consent also gates **reading stored templates** and
  **writing a name**, not merely producing new ones: a withdrawal while a screen full of faces is
  open must neither serve what is already on disk nor accept a write arriving afterwards.

  **Scope boundary:** this covers clustering faces in the user's **own library** on their **own
  device**. Camera-side recognition of non-consenting third parties remains excluded as policy
  (`camera-service.md` CD-D7); the distinction is argued in `inference-service.md` IN-D3 and is
  ⚖️ a counsel-review item before release (`policy/in6-face-clustering-counsel-packet.md`).

  **Residual:** a device compromise that already yields the realm keys also yields the person
  labels — no new at-rest trust boundary beyond the existing per-app store (A21/A32). A realm
  member admitted later (A26/A27) sees person labels like any other row; the templates never travel
  to them.

  **Withdrawal (decided 2026-09-24, IN-6 F4): templates are deleted and person labels are kept.**
  Templates are biometric data produced by the consented processing, so withdrawing consent (the
  realm switch or this device's) removes them. Labels are the user's own words about their own
  photographs and stay. ⚠ The proxy cannot observe a preference flip, so the deletion happens at
  the two places the store would be *used*: the next index pass (`MediaIndexer.indexPass`, before
  any backend check) and the next People read (`faceGroups`, before any template is read). Until
  one of them runs the file stays on disk, but it is never served, because consent is checked
  before every read. ⚠⚠ **Only an explicit switch-off deletes** (hardened 2026-09-27): a consent
  row that reads `false`. A read that finds *no* row still refuses (absence is "no" for doing work
  and for serving), but it deletes nothing, because a read that finds nothing — a row mid-update,
  a read that failed — is not a user's act, and a deletion cannot be taken back. ⚠ The realm switch syncs, so a withdrawal made on one device takes effect on
  each other device at its own next pass or read. ⚖️ The label half is still a counsel question
  (`policy/in6-face-clustering-counsel-packet.md` §6).

  **Deleting the photograph (P0f-a, 2026-10-02): its template and its vector go with it; person
  labels stay.** A template is derived from one photograph, so a photograph the user deleted or
  trashed — on this device, or on another one and synced here — must stop contributing to People
  and must leave this device. Before P0f-a neither held: nothing on the delete, trash or sync-apply
  path touched the device-local stores, `faceGroups` clustered every stored row, and a deleted
  photograph's template kept pulling its person's centroid until consent was withdrawn, the model
  changed or the realm was wiped (`media-processing-pipeline-sweep.md` F0). Two mechanisms now:
  - **Removal at the next index pass.** Each pass starts by dropping, from the face log **and** the
    vector log, every row the store remembers — a template, a vector, an empty face row or a
    vectorless visit — whose photograph is gone. ⚠⚠ **Gone needs two proofs:** the path is absent
    from a library walk (live, untrashed images) that its source vouches for as complete, **and** a
    point read finds no live file at it. A walk is not a snapshot — a move unlinks its source before
    it saves its destination — so absence alone is never acted on; and a walk that throws, could not
    read part of the tree (a device mid-sync), or comes with no point read removes nothing.
    ⚠⚠ **How a row leaves the log: struck, then scrubbed, in place** (`LogStrikes`). The strike is
    one byte — the record's flag — and it *is* the removal: no read sees the row again, in this
    process or after any restart. The scrub then overwrites the record's path, geometry and floats
    with zeros, in the same call. ⚠ **So between the two writes the template is masked but still
    on disk.** That window is closed by the next thing that happens: the same call's scrub; or, if
    the process died in between or the write failed, the next open of the store (every Control
    start that touches People, search or indexing) and every later removal, each of which finds
    struck-but-unzeroed records by parsing the log and retries. A scrub that fails is reported, never
    swallowed — and "fails" includes a write that returned normally and left the bytes in place: a
    record counts as erased only once the file has been **read back** as zeros, as the strike is
    read back before the row is forgotten. No write to either log is believed on the strength of
    the call returning (`LogStrikes.kt` lists each write and what confirms it).
    ⚠⚠ **A removal reports all of what it did, in one result** (`Removal`): rows removed, rows
    refused (still in the store, for the next pass), and how many removed records still hold their
    bytes. One batch can do all three, and the erasure debt is never dropped because a refusal was
    also raised — the index pass counts and logs from that result.
    ⚠⚠ **Memory never outruns the file.** After any operation returns *or throws*, what the store
    serves is what a reopen would parse. A write whose outcome is unknown — it threw, it tore, or
    the read that would confirm it failed — is settled one way only: memory is discarded and
    rebuilt from the log. If that re-read fails too, the store holds nothing and **refuses**
    (`LogOutOfSync`) every read and write until a re-read succeeds, rather than serve or extend a
    guess; a wipe is exempt, because it needs no knowledge of what the log held. ⚠ **What "erased" does not mean:** the file's bytes are
    overwritten; what flash wear-levelling or a copy-on-write filesystem retains of the old blocks
    is outside an app's reach, exactly as for a deleted file, and the removed row's *length* stays
    in the log as zeros until the next wipe or model change (there is no compaction). ⚠ The store
    has no `fsync`: a killed process loses nothing it wrote, but a power cut can lose a recent
    strike, in which case the row is simply still there for the next pass.
    ⚠⚠ **No second file, by design.** A removal never copies, renames or deletes, so there is no
    staging or recovery copy of the templates anywhere: nothing for a crash to leave half-promoted,
    and nothing for a wipe (consent withdrawal, realm reset) to miss and a later open to bring
    back. A wipe empties the one log through a write that fails loudly and then deletes it; either
    step alone leaves a store that opens empty.
    ⚠⚠ **Wired in production since P0f-b PR-1**: Control's media source (`controlMediaSource`)
    reports a complete walk only when `walkImageLibrary` read the whole tree, and always with
    `livePathsAmong` as the point read; anything less is a partial walk, which deletes nothing. ⚠ It
    acts only where a pass runs: Android and desktop. iOS route-1 runs no pass (no indexing
    conditions and no backend are bound, so the scheduled pass defers and *Index now* refuses), and
    its stores stay empty until Photos owns them (PIO-7, PIO-D10).
  - **The read filter.** `faceGroups` (and `photosLike`) drop every row whose path does not name a
    live, untrashed file *before* clustering or ranking, so a delete holds on the very next read with
    no pass. **Wired since P0f-b PR-1**: one `LivePaths` predicate in Control's common
    `ProxyModule` (so Android, desktop and iOS alike) — the same one the reconcile uses. It answers
    against the personal realm's `File` rows, which every session of a proxy shares and which are
    the only paths the walk ever indexes, so it can never ask a different realm than the one the
    pass walked. ⚠⚠ **A store that cannot answer is not "all dead"**: if the realm root does not
    read, the predicate throws, `faceGroups` and `photosLike` fail as an ordinary failed read (Photos:
    "couldn't load", never "nobody here" and never the unfiltered rows), and the reconcile drops
    nothing that pass. ⚠ Between the delete and the next complete pass the template is still on disk
    — hidden from every read, counted by nothing.
  **P0f-a deletes no label row** — neither a name the user typed nor a model-produced label or its
  marker: the reconcile touches the two device-local logs and nothing in the realm. ⚠ That is a
  statement about this change, not the end state: removing a permanently deleted photograph's
  labels, typed names included (D13 as amended, 2026-10-02), is P0f-b's purge hook, which also
  emits the tombstones peers need. Until it lands, a label outlives a purged photograph.
  ⚠ **Not covered: a photograph replaced in place** keeps its old
  template and vector, because neither store records what content a row came from; that is P10's
  content-hash key (D11). ⚠ Once wired, removal is at the next pass, which needs idle and charging
  (or *Index now*); an immediate hook on Control's own delete/trash paths is P0f-b too. ⚠⚠ **What
  holds since P0f-b PR-1**: a deleted or trashed photograph stops shaping People and search on the
  next read, and its template and vector leave the disk at the next complete pass on Android and
  desktop. ⚠ Still owed by later P0f-b PRs: removal at the moment of the delete (S1), label deletion
  on a permanent delete (S2), names following a move (S4) and invalidation on replace (S3).

  **Where the templates live on iOS (PIO-7 PR-3, 2026-10-07; `ios-on-device-inference.md` §3.1 /
  §13).** Since 2026-11-29 the shipping iOS build produces templates, on a phone the on-device AI gates
  admit and only after the user turns face grouping on: the face backend is bound behind its build
  flag, now on (*Faces on iOS route 1*, below). The place was fixed first. On iOS the template log is **Photos' alone, in Photos' own container**, never the
  App Group the other first-party apps share (the A5 amendment of the same date), in a directory
  excluded from backup, so a biometric template cannot reach an iCloud or Finder backup; a directory that cannot be so marked is never written to. Every
  other route-1 process binds a template store with no file behind it. ⚠ *"Dropped when the local
  store is wiped"*, above, is not automatic there: the wipe hook runs in the process that sees
  the wipe, and Photos may not be running. The realm stamp carries it instead — a mismatch clears
  the templates before anything reads them, a deprovision clears them, and the stamp is written
  only after the template clear has returned. **`faceGroups` asks the same gate as `photosLike`,
  before it reads the store to serve anything.** The one thing that runs ahead of the gate is the
  explicit consent-withdrawal cleanup, which reads only the store's stamp and deletes (below). A
  People request that reaches the store ahead of the launch-time check, after a realm
  reset, runs the whole check itself and finds the templates cleared, or is refused. ⚠ The
  live-path filter is not that protection: after a reset the same path can name a live photograph
  of someone else. ⚠⚠ **That gate governs serving, never deletion.** An explicit consent
  withdrawal (the *Withdrawal* paragraph above) deletes the templates before the gate is asked,
  in `faceGroups` and at the start of an index pass the gate refuses, so a gate closed for an
  unrelated reason cannot keep a withdrawn user's templates on disk. That holds also where the
  store cannot see its own files (the backup-exclusion failure of the A5 amendment, where reads
  are hidden): the withdrawal's question to the store retries the purge of the directory, so the
  templates go although the store reported none. ⚠ Residual: the removal of a
  *deleted photograph's* template runs inside a pass, so it waits while the gate is closed; the
  template is on disk, unread, until a check succeeds. ✅ **The stamp's epoch half is built
  (2026-11-10), so PIO-8's precondition is met:** the stamp is the owner id **and** the shared
  store's `meta.epoch`, which every wipe and migration of the store moves
  ([`ios-on-device-inference.md`](../proposals/ios-on-device-inference.md) §13.2). A same-owner reset
  is therefore a mismatch, and the templates are cleared before `faceGroups` serves. The epoch is
  read at every check through the graph's own store handle, as one access, so a handle a sibling's
  wipe has replaced answers "cannot tell", never the epoch it opened on. ⚠⚠ **"Cannot tell" is
  never "unchanged", and never a change either:** for the owner the stamp names, the check that
  could not tell refuses its caller (no template is served, no pass starts) and changes nothing
  else: it stops no running pass and clears nothing, because a blind read is frequent and
  transient; an owner the stamp does not name is a change whatever the epoch, and clears. A
  stamp written before the epoch half carries none, and its first check clears once. ⚠
  Residual, accepted: a pass already running continues under the answer its start was given,
  the same gap any check leaves before the reads after it; a store really replaced fences the
  graph's handle and the graph's stop ends that pass, and the rebuilt graph clears before it
  serves. ⚠ Residual: a migration moves the epoch too, so it re-indexes, which costs time and
  exposes nothing.

  **Faces on iOS route 1 (IN-6 F5, 2026-11-10; [`ios-face-grouping.md`](../proposals/ios-face-grouping.md)
  §3.6 / §15).** What produces a template on iOS, where it is held, and which of the rules above
  change:
  - **Bound in one graph, behind its own flag (on since 2026-11-29, `ios-face-grouping.md` §17.7).** Only Photos' graph binds a face backend
    (`VisionCoreMlFaceBackend`), and only when its own build flag (`TENSHU_PHOTOS_FACES`) is on
    **and** on-device AI's flag and both its static gates (iOS 26 since 2026-11-26, memory) admitted the phone. Both
    flags are `YES` in the shipping build since 2026-11-29 (faces after the F8 device pass); the
    face switches still default to no. Drive's, Control's, Mia's and every other route-1 graph bind no
    face backend and a template store with no file behind it.
  - **The detector is Apple Vision**, a system framework, run in-process and on-device at a pinned
    revision; nothing of a photograph leaves the device to find a face. The embedder is the same
    checkpoint Android ships (AuraFace), converted to Core ML, run on-device.
  - ⚠⚠ **The `faceGroups` boundary on route 1 is an operation, not a process.** The proxy runs
    inside Photos' process, so Photos' process holds templates in memory while it indexes and while
    `faceGroups` clusters them. The operation's return is unchanged (paths, an ephemeral group id,
    each face's box, each photograph's count: never a vector), and the UI above it — the SwiftUI
    screens and `:photos-shared-logic` — is handed no template. This is Decision C's co-owner
    posture (A4) applied to A40: a first-party app that already holds the realm's keys in its own
    process is not walled off from data derived from that realm. ⚠ So *"an app process … holding
    no biometric data at all"* is false on iOS; what stays true there is that no template reaches
    the relay, a schema, a sync block or another app.
  - **Where they live:** `/inference/faces.log` in Photos' **own** container
    (`<Application Support>/photos-private`), never the App Group, in a directory excluded from
    backup (fail closed: the A5 amendment of 2026-10-07). ⚠ Data Protection class: the
    container's default, not `complete` (FD8), so templates are readable after the first unlock
    since boot, as the search vectors are (A5, AD1). Revisit if face indexing is shown to run while
    the phone is locked.
  - **The realm stamp (owner + `meta.epoch`)** above governs the templates exactly as it governs
    the vectors: a mismatch clears them before `faceGroups` serves, under the gate `photosLike`
    asks. Verified on the graph that has a face backend, for an owner change and for an epoch change
    that keeps the owner (`PhotosFaceBindingTest`).
  - **A runtime fingerprint of their own.** Templates are cleared, before the face model may serve,
    whenever this build could not have made them: another embedder archive, another Vision
    revision, another face decode or another **OS build** (Vision's points differ by platform, so an
    iOS update re-detects every face; names are untouched). It is kept by a custody of the face
    pair's own (`FaceTemplateCustody`, `/inference/faces.runtime.fingerprint`), which clears
    templates and nothing else. ⚠⚠ Never search's custody: that one clears the vectors, and a face
    key written to its file would wipe search's index while leaving every template in place. The
    face readiness takes its custody by type, the custody refuses search's file and search's key,
    and the face backend refuses any readiness that is not the face slot's.
  - **Withdrawal deletes before the gate**, unchanged: an explicit switch-off deletes the templates
    in `faceGroups` and at a pass's start before the gate is asked, so a gate closed for any other
    reason (no realm, a failed face custody) keeps nothing on disk. Absence of a row refuses and
    deletes nothing. Both verified on the face graph.
  - **Templates never sync**, unchanged: no schema, no realm row, no relay surface. A name typed on
    iOS is a `MediaLabel` like any other (the *Person labels* paragraph above).
  **Residual:** code running inside Photos' process (AD3 reaching that process) reads the
  templates in memory. It already reads the realm's keys and plaintext under Decision C, so this
  adds no new trust boundary. **Relay exposure unchanged (House Rule #1)**; no key material, sync
  protocol, relay data shape or schema'd row is touched, so no House Rule 9 bump.

  **Faces on macOS desktop (2026-11-18, [`ios-face-grouping.md`](../proposals/ios-face-grouping.md)
  §10.8).** Desktop Control binds `VisionOnnxFaceBackend` where Vision runs (`MacFaces.runsHere`); every
  other desktop binds YuNet's pair (*Faces on Windows and Linux*, below). **The detector is Apple Vision**, called in Control's own process through FFM
  at a pinned revision, and the embedder is Android's own file on ORT: nothing of a photograph leaves
  the device to find or embed a face. Templates go to the same device-local log as Android's
  (`/inference/faces.log` under Control's data directory), and `faceGroups` keeps the process
  boundary the first paragraph describes: Control's process holds templates, and no app process does.
  Consent, the realm stamp and the never-sync rule are unchanged. **Relay exposure unchanged (House
  Rule #1)**; no asset (A1–A4 / A9), sync protocol, relay data shape or schema'd row is touched.

  **Faces on Windows and Linux (2026-12-12, [`photos-ai-windows.md`](../proposals/photos-ai-windows.md)
  §3).** Every desktop where Vision does not run — Windows, Linux, and a Mac without the FFM bridge —
  binds `YuNetOnnxFaceBackend` (`DesktopFaces`). **The detector is YuNet on ONNX Runtime**, a 232 kB model
  run in Control's own process like the embedder (Android's own file, on ORT): nothing of a photograph
  leaves the device to find or embed a face. The custody is the macOS paragraph's exactly: templates go
  to the same device-local log (`/inference/faces.log` under Control's data directory, with the
  rejections beside it), Control's process holds them and no app process does, and **templates never
  sync** — only typed names do, as `MediaLabel`s. Consent (two switches, absence means no), the realm
  stamp and the store's erase paths are unchanged. The two models are downloaded from the signed
  catalog (digest-pinned) or side-loaded by hand; neither is personal data. **Relay exposure unchanged
  (House Rule #1)**; no asset (A1–A4 / A9), sync protocol, relay data shape or schema'd row is touched.
  ⚖️ YuNet's training-data lineage is accepted for shipping (`photos-ai-windows.md` AW-D5); that is a
  licensing question, not a custody one.

  **Name suggestions (IN-6 F6c name suggestions, 2026-11-11; `photos-people-and-pets.md` §6a
  *F6c-s as built*).** Two new things, neither of them realm data:
  - **A rendering.** Where this device's own face grouping attributes a group to a named person —
    by the group's unambiguous single-face photographs labelled with that name, never by label
    overlap alone — People either **folds** the group into the person on this screen (confident)
    or **asks** *"Is this Anna?"* (not). ⚠⚠ A fold writes **nothing**: no `MediaLabel`, no row, no
    sync block; it is recomputed on every read from the device-local groups and disappears with
    them. Only the user's Yes (or Confirm) writes, and it writes through `nameFaceGroup` — the
    *Person labels* paragraph above, unchanged. No similarity score and no vector reach the app.
  - **A rejection** — "this face is not Anna", the No. A per-device record of a photograph's path,
    a face's **box** and the typed name, with **no vector and no score**
    (`RejectFaceSuggestion` / `FaceSuggestionRejections`, `RejectedFace`). ⚠⚠ It is special-category
    (it places a named person's absence at a position in a photograph) and has **the templates'
    custody, by construction**: it is held by the template store itself, in a file beside its log
    (`/inference/faces.log.rejections`, on iOS under the same backup-excluded directory), so every
    exit the templates leave by takes it too — a local store wipe, a realm-stamp change, an
    explicit consent withdrawal, a model or runtime rebase (`clear`), and a deleted or trashed
    photograph (`forget` / `remove`). ⚠⚠ Two orderings make that hold across an interruption: a
    rejection is recorded **only beside a template row** of the same photograph, and every erase
    removes the rejections **before** the templates. So the predicates that decide whether there is
    anything left to delete — the stamp for a withdrawal, the remembered rows for a deleted
    photograph — still see the templates until the rejections are gone, and a clear or a reconcile
    that stopped half way is repeated by the next one. A rejections file that cannot be read is
    never written over; a deleted photograph's reconcile erases it whole. **It never syncs** (D2 of
    §6a F6c.9: syncing it would widen this entry and the realm for the cost of one repeated
    question per device). Consent and the store gate govern the write and the read exactly as they
    govern `nameFaceGroup` and `faceGroups`; the read refuses — on no consent, a closed gate, or an
    unreadable file — rather than answering empty. Its read returns paths, boxes and names to the
    app on this device only — position and a name the app already holds as a label.
  - **Residual unchanged in kind:** a device compromise yields the rejections as it yields the
    templates; a realm member admitted later sees neither. New ops and one new return composite,
    additive — no stored or synced shape moved, so no House Rule 9 bump (`SchemaShapeBaseline`
    regenerated for the new types). **House Rule #1 unchanged.**


- **A39. Mia's query capability (cross-service read on the user's behalf).** Mia is the first
  component that composes and executes reads across *every* registered service on the user's behalf
  (`mia-query-layer.md` MQ-1). The capability is not a stored artifact — there is no Mia row, no
  synced transcript, no index — it is the **set of chains the proxy will execute when asked**. Two
  things bound it. First, the chain is **data, not code** (`RequestChain.getCallstack(): List<Data>`),
  so it can be walked and refused before anything runs; `MiaChainValidator` does exactly that, and it
  ships in v1 while the only generator is our own grammar rather than being retrofitted around a
  model later. Second, **read-only is enforced, never inherent** — the identical `OperationDto`
  callstack shape carries every write in the platform, so the op allowlist is the thing that makes a
  query a query. **Custody: none new.** Mia stores nothing; conversation history is process-local and
  unsynced (MQ-D8), which is deliberate — what someone *asks* is routinely more revealing than what
  they are shown, so a transcript is the most sensitive artifact the feature could produce and it is
  not produced. **Residual:** grants are **per service, not per row or property** — Tenshu has no
  finer capability system (the track flagged in `camera-service.md` CD-D8 and
  `ios-first-party-route-1-migration.md` §4) — and the projection allowlist stands in for it by
  pinning what a chain may project. No new key material, no new relay surface (HR #1 untouched: the
  relay sees ciphertext and never a query).

  *Amendment (Mia on iOS route 1, 2026-10-02, [`mia-query-layer.md`](../proposals/mia-query-layer.md) §19):*
  **"Custody: none new" describes Android and desktop**, where Mia is a client of Control's proxy
  and holds no key. **On iOS route 1 the Mia process holds the realm key material** — the whole
  `RealmKeyMaterial` blob, like every other first-party app there (A4, Decision C) — plus its
  per-app custody copies (joiner payload, device identity) in the `app.tenshu.mia.ios` Keychain
  bucket, purged by `MiaLocalRuntime.deprovision()`. It still **stores no artifact of its own**:
  no row, no index, and the conversation stays process-local and unsynced. Two consequences,
  stated plainly. (a) **The validator bounds what `askMia` reads, not what the Mia process could
  read**: that process links the same proxy graph Drive does and can decrypt any realm content.
  `MiaChainValidator` remains what it was built as — a check on a *generated chain*
  (T-MQ-01) — and is not a sandbox around the app. (b) **`mia.grant.*` is not a security boundary
  on iOS**, because Decision C provides none between first-party apps. It is what it is for the
  user on every platform — a per-service preference the query layer reads per question and
  honours by refusing a revoked source by name (T-MQ-01b) — and on iOS it is *only* that: it
  governs what Mia will answer, not what the Mia binary can reach. One thing is narrower there:
  the route-1 proxy is wired `MiaActionOffer.WITHHELD`, so `askMia` plans no action and mints no
  confirmation token, and T-MQ-01c / T-MQ-01d's surfaces are not reachable through Mia on an
  iPhone. No new relay surface (HR #1 untouched).

  *Amendment (Mia on the web, 2026-10-28, [`web-app-suite.md`](../proposals/web-app-suite.md) §4.B,
  [`mia-query-layer.md`](../proposals/mia-query-layer.md) §20):* **a new reader under F5.** The
  `web/mia` origin (`mia.tenshu.app`) is allowlisted for `mia.ask` (and the history, turns and
  grant methods — exact names, no `mia.*` wildcard; `web/apex/src/apps/registry/apps/mia.ts`). Every
  other hosted app's allowlist is pinned to name **no** `mia.*` method
  (`proxyGateway.mia.test.ts`), and Mia's to name nothing from another app's namespace. Through
  questions that origin can now read **every source the grants allow** — file names, timeline
  moments, workouts, places, calendar occurrences, devices and their state, routines, labels — where
  before F5 scoped it to its own data. That is a confused-deputy widening by design: the runtime in
  the apex (which holds the keys; the Mia origin holds none, so A4 and every key asset are
  untouched) composes and runs the reads with the user's authority and posts the answers to the
  Mia frame. Stated plainly:
  - **What the origin learns** is what an answer carries: per cited row its type, key parts, title,
    subtitle and time, plus the planner's explanation sentence — bounded per question by
    `MiaChainValidator` (reads only; the **field-use table**, so no content bytes, no
    `File.Data`, projected or filtered on; a terminal `take` and step ceilings). It never sees a chain it did not ask for, and
    nothing it can call returns more than an answer.
  - **Read-only, enforced twice**: the tab's proxy is wired `MiaActionOffer.WITHHELD` and
    `confirmMiaAction` is not mapped, so no question writes (T-MQ-01c/d are unreachable from the
    web). The origin's only writes are the conversation (in the runtime's memory, MQ-D8, cleared on
    sign-out or lock — no durable transcript, T-MQ-02 unchanged) and the **grant switches**.
  - ⚠⚠ **The grants bound what Mia answers, not what a compromised Mia origin can read.** The same
    origin holds the switches (native Settings' `PreferenceService.set` on `mia.grant.*`, decided
    2026-10-28), so script running on `mia.tenshu.app` (an XSS) can turn a revoked source back on and
    then ask. Exactly as natively: on Android and desktop the Mia app holds both the question and the
    switches against Control's proxy, and on iOS route 1 the Mia process holds the realm keys
    outright (above). The web origin is therefore *no wider* than native Mia on any platform —
    narrower than iOS (no keys, no proxy graph, only the eight allowlisted methods) — but it is a
    new place that position exists. ⚠ It can also turn the Calendar **write** grant on. That widens
    nothing in the tab (actions stay withheld), and on a native device an event still needs MQ-D7's
    confirmation tap there (T-MQ-01d); the grant only lets native Mia *offer* it.
  - **What did not change:** the relay (HR #1), key custody, every other origin's reach, and the
    per-service granularity residual above. The allowlist is code, not a user grant; the per-app
    capability model is still Rei Q12.


- **A38. Per-place Wi-Fi network fingerprints (hashed).** The `PlaceNetworkFingerprint` rows
  (`timeline-recognition-and-place-naming.md` §9.3, F4): one row per access point the user's devices
  have seen at a place, mapping an opaque `networkTag` to a `placeId`. They exist so Wi-Fi place
  recognition is a property of the *user* rather than of one handset — a device-local map is not
  merely lost on a new phone, it **re-fragments the user's places while relearning them** (§8.2).
  **Custody: ordinary sealed sync plane** — `Syncable` rows on an encrypted `SyncBlock`; the relay
  never sees them (House Rule #1). **Personal realm only**: nothing writes them into a shared realm
  and nothing should — a shared-folder peer must never learn the owner's networks.

  **What is stored is a hash, not a MAC.** `networkTag = SHA-256("tenshu:place-network:bssid:" ‖
  lowercase(bssid))`. The lookup is exact-match, so a tag is functionally identical to the raw value,
  and the raw BSSIDs of the user's home, employer and friends' routers therefore never sit in
  plaintext in the realm where a diagnostics export, an error report, a future data export or a
  backup inspection could surface them. ⚠ **This is deliberately not claimed as a defence against an
  attacker holding the realm plaintext**: the BSSID space is small and OUI-constrained, so such an
  attacker can brute-force the mapping. ⚠ **No salt, by decision** — a salt would have to ride in the
  realm for other devices to derive the same tag, so it would sit beside the tags it purports to
  protect and buy nothing against the only adversary that could use it, while adding a synced secret
  with its own genesis and rotation problems.

  **Why syncing them is acceptable.** The realm already contains the exact coordinates of every place
  the user dwells (`Place`) and a decimated polyline of every trip (`MovementTrace`). A network
  identifier adds **no new class of information** about the user; what changes is blast radius — from
  one device to every provisioned device. That is the same widening every other `Syncable` row in the
  realm already accepts, and it is gated by an opt-in that is **off by default**
  (`WifiFingerprintControl`), which the user can revoke at any time.

  ⚠ **SSIDs are NOT synced.** The SSID index stays device-local (§10.4 Q9): one SSID spans a campus
  or a chain, so it is poor colocation evidence, and SSIDs are user-authored strings that frequently
  contain a person's name — strictly more identifying than the hashed AP id. **Residual:** at rest the
  rows share Control's store and therefore the realm-key custody of A21/A32; a device compromise that
  already yields the realm keys also yields the fingerprints, which are strictly less interesting than
  the coordinates they point at. No new relay surface, no new key material, no new permission (the
  connected-AP read rides the location grant the app already holds), and no `INTERNET` in Timeline.

- **A43. Android side-channel signing key.** One RSA-4096 key of ours that signs every Android copy
  not delivered by Play (`docs/how-to/android-release.md` *The side-channel key*). Its certificate
  digest is pinned in `FirstPartySigning.SIDE_CHANNEL_SIGNING_CERT_SHA256` and shipped through Play,
  so Control and the apps admit a downloaded copy beside Play ones (T-C-20). It is a **permanent
  identity on users' devices**: Android installs an update only if it carries the same signer, so
  this key is the *only* thing that can update a downloaded copy, and whatever it signs under a
  first-party package name is admitted by Control. Google cannot reset it (unlike the upload key).
  **Custody: a trust anchor** under [`ops-secret-custody.md`](../proposals/ops-secret-custody.md) D1 —
  never in CI or any automation besides the maintainer's own `android-release.sh` run, which
  materialises it into a temporary directory for one Gradle invocation and removes it on exit. Its
  working copy sits in the maintainer's macOS Keychain (`android-sidechannel-keystore`), which D2
  says is hygiene, not a boundary against a process running as the maintainer; the **offline
  backup** made before the first APK ships lives outside any directory tooling wipes (D5; ⚠ D5's
`~/Documents` is iCloud-synced, see T-DA-02). D6's
  hardware token is the destination. **Compromise** lets an attacker publish updates that install
  over every downloaded copy and are admitted by Control (T-DA-02); recovery is replacing the pin in a
  Play release to all ten apps and asking every downloading user to uninstall and reinstall.
  **Loss** strands every downloaded install on its current version until it is uninstalled (T-DA-03).
- **A44. The release bucket, its publish key and the release manifest.** The Cloudflare R2 bucket
  `tenshu-releases` behind `releases.tenshu.app` (`deploy/cloudflare-releases/`), holding the
  direct APKs at content-addressed keys `sha256/<hex>.apk` and, since 2026-11-06, the notarized macOS
  `.dmg` at `sha256/<hex>.dmg` (§8.24) and, since 2026-11-17, the signed Windows `.msix` and A45's public
  `.cer` at `sha256/<hex>.msix` / `.cer` (§8.25); the bucket-scoped R2 S3 key pair that
  can write it (Keychain `r2-releases-*`, an operational credential under `ops-secret-custody.md`
  D1/D2); and the committed `store/android-release.json` that names each app's URL, SHA-256, size,
  versionCode and A43's certificate digest (and `store/macos-release.json`, the same for the `.dmg`; `store/windows-release.json`, the same for the `.msix` plus A45's thumbprint), from which the download pages are rendered at build time.
  Public by design — no user data, no secret in the objects. It matters for **integrity only**: R2
  does not check that an object's bytes match its key, so the write key can replace an APK, and a
  fresh install trusts whatever key signed the APK it receives (TA4 note, T-DA-01). Hence a bucket and
  key of its own, never shared with `tenshu-assets` (proposal D3).
- **A45. The Windows release-signing certificate.** One self-signed RSA-3072 code-signing certificate of
  ours, subject `CN=Tenshu Beta` (`scripts/windows/msix-release-cert.ps1`), that signs the `.msix` offered on
  tenshu.app until the Store or a publicly trusted signer replaces it (`desktop-windows-port.md` D6). Windows
  installs an MSIX only from a signer it trusts, so the download page asks each user to import its public
  half into `Cert:\LocalMachine\TrustedPeople` once, as an administrator. ⚠⚠ That trust is **not scoped to
  Tenshu**: the PC will install *any* MSIX this key signs, and a full-trust package runs as the user. Its
  subject also decides the publisher id both peer gates pin (A14), and the id is a hash of the subject
  *string*, not of the key (T-WD-03). **Custody: a trust anchor** under
  [`ops-secret-custody.md`](../proposals/ops-secret-custody.md) D1: the working copy is **non-exportable** in
  the maintainer's Windows user store (signing by thumbprint, no `.pfx` on disk), one password-protected
  backup lives offline, never in the repo or a synced folder; never in CI. ⚠ Non-exportable stops a copied
  file, not a process running as the maintainer, which can sign with it. **Compromise** lets an attacker
  sign packages every tester PC installs (T-WD-02); there is no revocation for a self-signed certificate, so
  recovery is asking every user to delete it from Trusted People and import a new one. **Loss** costs only a
  re-mint under the same subject: the publisher id, and so the gates and MSIX upgrades, carry over.
- **A46. Mail queued on the mail server.** Per message sent between two Tenshu contacts: one
  **sealed blob** (≤ 64 KiB) queued at `/mail/{address}` on `:mail-server` until the recipient
  acknowledges it or 30 days pass
  ([`mail-private-email-service.md`](../proposals/mail-private-email-service.md) §3.5). ⚠⚠ **Not on
  the relay**: the mail server is its own host, process and database, and shares nothing with the
  relay but the commerce issuer's public key. The blob is sealed to the recipient's A13 with the
  same sealed box as A27, under its own `info`. The address is an HKDF of the contact handshake's
  shared secret and both A13 public keys: directional (A→B differs from B→A), derivable only by
  the two contacts, never a public identifier. The queue is **append-only, read without deleting,
  and deleted on ack**, because the recipient may ack only after the message is durable in its own
  realm. ⚠⚠ It is a delivery log (`retention-quota-model.md` §2): the durable copy is the row in
  the recipient's realm. The server stores, per message: the address, a **sender key** (the
  entitlement token's account witness, which cannot be turned back into an `ownerId`; the
  `ownerId` only for a token carrying no witness), size, arrival and expiry times. It stores no
  recipient, device or realm. Threats: §8.27.
  **Attachments (2026-11-25)** are not in the blob. Each travels as one Mode-A share on the
  **relay** (A17): AEAD chunks under a fresh `K_share`, name/type/size in `sealedMeta`, expiring
  after 30 days. The blob carries the pointer — `shareId`, `K_share`, name, type, size — so only
  the message's recipients can open the share. ⚠⚠ The share is also a delivery log: every device
  fetches the bytes and keeps its own copy, and never reads an attachment from the share to show
  it. The relay stores, per attachment: the `shareId`, the uploader's `ownerId`, chunk count,
  sealed metadata and expiry (T-ML-09).
  **Off-row bodies and the content plane (2026-12-07).** A body longer than 8 Ki characters, or
  any HTML body, travels like an attachment (its own Mode-A share, pointer in the blob as
  `bodyPart`), and the blob carries only its plain-text start. ⚠⚠ The durable copy of every
  attachment and off-row body, in the sender's realm and in each recipient's, is now **content on
  the relay's content plane**: chunks sealed under the realm's content keys like A5, addressed by
  the row's content edge, freed only when the last row naming them is deleted and the grace
  period T has passed. The relay holds that ciphertext for as long as the user keeps the message,
  not for 30 days (T-ML-11).
- **A47. Document text index and content-search snippets (derived from A5).** Two artifacts of
  one feature ([`drive-content-search.md`](../proposals/drive-content-search.md) §10), both
  **device-local and never realm data**.

  **The index** — the extracted text of the user's documents, in a SQLite FTS5 database of its own
  (`text-index.db`, `Fts5TextIndex`), built by an opted-in device from bytes that device already
  holds. ⚠⚠ **This is not a thumbnail-grade derivative**: for a text file it is the content itself,
  in the clear, and a trigram index of it besides. It appears in no schema, syncs nothing and is
  re-derivable, like the vector log, and is held to the same custody:
  - **Where it sits.** On Android in Control's private files directory, **outside the content
    root** (ADR 0028), so no logical path a first-party client sends can name it; on desktop in
    Control's data directory beside `objects.db`, outside `content/`. Never inside the object
    store's database. It is bound in Control on Android and desktop **and on a hub**, which runs
    the desktop proxy graph (`HubRuntime`) and so has the index and the operation too; no iOS
    graph binds an index (`ContentSearchWiringTest`). The file is created on first use, never at
    start.
  - **In a browser (CS-6a, `drive-content-search.md` §27)** the index is an `InMemoryTextIndex` in
    the apex tab's memory, built from fetched A49 text and, since CS-6b (§27.7), from the plain-text
    and Office files whose bytes the browser's own file store holds, and never written to the
    origin's storage; it dies with the tab and is rebuilt each visit from
    the sealed A49 cache. Snippets cross the apex bridge to Drive's origin only (its allowlist), as
    file names already do.
  - **At rest** it has the protection of the local content cache it was read from and no more (A5's
    *durable content cache* amendments): no app-layer encryption, the app sandbox, and the
    platform's disk encryption. On Android the app is excluded from backup (`allowBackup=false`).
    ⚠ It adds **no file the device did not already hold in plaintext** — the pass indexes only
    documents whose bytes are on the device, and never fetches one to index it — but it does
    outlive eviction: text indexed from a file whose cached bytes were later evicted stays until
    the file is deleted, overwritten or the index is cleared. That is the device-exposure delta.
  - **Consent.** Nothing is indexed and nothing is answered without both `TEXT_IN_DOCUMENTS`
    switches (realm *and* device; absence is no), read per document by the pass and per call by
    the operation. An **explicit** switch-off clears the index, at the next pass or the next call.
  - **Leaving.** A realm reset removes the database **file** through the function every platform's
    `SyncManagerImpl.onLocalStoreWiped` calls (`wipeDerivedInferenceState`), and a pass that was
    running cannot repopulate it: every write names the index generation it started under, and the
    clear moves it. A deleted or trashed document's text is dropped at the next complete pass,
    under the two-proof rule of A40's *Deleting the photograph* (absent from a whole-library walk
    **and** no live row at that path), with SQLite `secure_delete` on for the database and the FTS
    index. ⚠ **Not a forensic claim**: unlinked journal blocks are the filesystem's, as for the
    vector log.
  - **Keyed by content.** A row hangs off `File.contentId`, never a path, so an overwrite is new
    content and a rename moves no text.

  **Snippets** — `filesContaining(text, limit)` returns, per match, a file path, a **snippet of the
  document's text of at most 160 characters**, a rank and a source token; at most 100 results a
  call. ⚠⚠ This is the first inference operation that carries **content** across IPC: `photosLike`
  returns paths and scores, `faceGroups` paths and boxes. Before a snippet is returned the
  operation re-reads the realm: the path must still name a live, untrashed file **and carry the
  content id the text was indexed from**, so neither a deleted file nor one overwritten since the
  pass is quoted. The typed refusal (`ContentSearchUnavailable`) carries a reason token and no
  content. Threat: T-C-23.

  ⚠ **What this entry does not cover:** text read out of images (OCR, `TEXT_IN_IMAGES`), which
  nothing produces yet, and CS-D6's synced text derivative, which would put a new per-file
  ciphertext on the relay.

- **A48. Amount mentions (derived from A5, realm data).** `AmountMention` rows
  ([`core-chain-aggregates.md`](../proposals/core-chain-aggregates.md) §5.2): per sum of money found
  in a document's text, the document's **content id**, the **amount** (integer minor units and an
  ISO currency code, absent when the document does not say), its **position** in the text, the
  **line** it sits on — at most 160 characters of the document, cut by the type — an optional role
  and the extractor's id and version. Owned by the inference service (v7). **The role (amended
  2026-12-03, rules v2):** besides `total`, it carries the **kind of document** the amount is in,
  read from the document's title: offer, order confirmation, installment invoice or final invoice
  (`core-chain-aggregates.md` §4.5). ⚠ That is a classification of the user's documents, synced
  realm-wide with the rest of the row. It is derived from the same text as the line, adds no new
  reader, and is sealed like the row (House Rule #1 unchanged). **And its date (amended 2026-12-03,
  inference v8):** a `DocumentFacts` row per content holds the date the document states, as a
  calendar day, for **every document with text** the pass reads, with or without amounts. It is synced, sealed, written and deleted with the mentions
  under the same consent and withdrawal rules (`core-chain-aggregates.md` §4.6). It tells a reader
  of the realm *when* each receipt was issued, which is personal data about the user's spending
  pattern. Like a line, it is derived from text the device already holds, with no new reader.
  - ⚠⚠ **Realm data, unlike A47.** The rows are `Syncable` (eager, last writer wins), like
    `MediaLabel`s (IN-D5): one device extracts and every device of the realm receives. So a line of
    a document reaches devices that never indexed it — including one whose own `TEXT_IN_DOCUMENTS`
    switch is off. That is the point (a question asked on a phone is answered from a receipt a
    laptop read), and the delta this entry exists for.
  - **Custody**: the ordinary sealed sync plane (A2). **House Rule #1 is unchanged** — the relay
    stores ciphertext blocks and learns their number, size and timing, which says roughly how many
    amounts were found and when, never what they are or which document holds them.
  - **Consent** (built in A3, `DocumentPassMentionsTest`): written only by a device with both `TEXT_IN_DOCUMENTS`
    switches on (realm *and* device; absence is no), as the index is. ⚠⚠ An **explicit realm-level
    switch-off deletes every mention** — tombstoned, so it reaches every device — because a
    withdrawal asks for the derived text to go, not merely to stop growing. A device-level switch-off
    alone stops that device writing and deletes nothing, since another device may still hold the
    realm's consent. ⚠ Under last-writer-wins a device that has not yet seen the realm switch-off
    can write again after the tombstones. *Narrowed, not closed:* the writer reads consent per
    document, and every device that sees the switch-off deletes every mention again on each pass and
    readiness check while it holds.
  - ⚠⚠ **Personal realm only.** Mentions are made only from documents in the personal file system.
    A document in a shared folder is never read for them: a mention in the personal realm would copy
    a shared realm's content into a realm the other members cannot see, and it would outlive leaving
    the share.
  - **Keyed by content** (`contentId`), never a path: a rename moves nothing and an overwrite is new
    content. **Orphans** — mentions of content no live file carries — are never summed (a reader
    starts from live files) and are forgotten by the document pass's complete-walk reconcile (A3),
    under A47's two-proof rule. **Leaving**: a realm reset removes them with every other row.
  - **A browser writes them too** (CS-6b, `drive-content-search.md` §27.7, CS6-D15): for the plain-text
    and Office files it reads itself, under the same consent and with the same writer, because a
    content it publishes is indexed everywhere else from that text and nobody else would write its
    rows. It also deletes them under a realm-wide off, as every device's pass does.
  - ⚠ Not covered: amounts read out of images (OCR, CS-5), and a model-based extractor (A5 of the
    proposal), which would change what a line may be cut from. Threat: T-C-24.

- **A49. Synced extracted text (derived from A5, content plane).** An `ExtractedText` blob per
  file content and kind ([`drive-content-search.md`](../proposals/drive-content-search.md) §24): the
  text one device read out of a document, with the reader's stamp and a truncated and a withdrawn
  flag, stored on the content plane under its own derived content id (`File.TextLayer`, namespace
  `text`, kind `layer`; and `File.TextOcr`, kind `ocr`, the document as read with OCR, CS-3b) and
  sealed like every content blob. ⚠⚠ **Not a thumbnail:** for a text
  document it is close to the whole of the content, and it gets the content's protection, not a
  preview's. Owned by the file service (v2). **Lifetime** follows the file's edges: freed T after
  the last one goes, and erased at account closure with the realm's content; regenerable, so never
  the subject of `content_freed`. **Leaving** a realm-wide off of `TEXT_IN_DOCUMENTS` replaces each
  published blob with a withdrawn one (§24, CS3-D6). **Marks:** an `ExtractedTextMark` row per
  published content and kind (inference-service v9, synced eagerly) tells every device which
  contents have text to fetch; it names a content id and a kind, never text. ⚠ **Built so far
  (§24.7–§24.9):** the slot; the document pass publishing a text layer's text and indexing
  marked contents from it; and the withdrawal: a pass that sees an explicit realm-wide off replaces
  each marked blob it can place with a withdrawn one, then forgets the mark, and any off, this
  device's own included, deletes the device's local copies. A mark the withdrawing device cannot
  place (its file not synced there, or in the trash) is kept for a device that holds the file,
  never forgotten. ⚠ **OCR text (CS-3b, §24.10)** is published and fetched only under
  `TEXT_IN_IMAGES` as well, withdrawn alone under a realm-wide off of it, and with both kinds under a
  documents off; any `TEXT_IN_IMAGES` off deletes the device's local OCR copies, found by the OCR
  marks and by the device's own index (the marks may already be gone under a realm-wide off).
  ⚠ **In a browser (CS-6a, `drive-content-search.md` §27):** fetched only under both halves of the
  switch, and kept in the origin's IndexedDB **resealed** under a key derived from the realm's
  shared volume key (`SealedTextFileDatabase`), never as the resolver writes it; deleted on any off,
  on *Disconnect this browser* and on a realm reset. ⚠ **Since CS-6b (§27.7) a browser publishes
  too**: the text layer of the plain-text and Office files it holds, read by the common readers
  every device runs, through the same pass and the same first-writer rule, uncompressed (format 1).
  Never a PDF's or OCR text. Threat: T-C-25.
- **A50. The F-Droid repository's index-signing key.** One RSA-4096 key of ours (alias
  `tenshu-fdroid`) that signs the index of `https://releases.tenshu.app/fdroid/repo`
  (`scripts/fdroid-repo.sh`, `docs/how-to/android-release.md` *Tenshu's F-Droid repository*). An
  F-Droid client pins its certificate fingerprint when the user adds the repository, from the link on
  the download pages, which carry the committed `store/fdroid-repo.json`. The index names each APK by
  SHA-256 and the client checks it, so the key vouches for **which** APK is offered; it does not sign
  APKs, and Android still installs an update only with A43's signature. **Custody: a trust anchor**
  under `ops-secret-custody.md` D1, kept like A43: Keychain items `fdroid-repo-keystore` /
  `-password`, materialised for one `fdroid update` into a temporary directory removed on exit, the
  password passed through the environment only; offline backup owed with A43's (D5). **Compromise**
  plus A44's write key lets an attacker offer other packages, or older APKs, to every client of the
  repository (T-FR-01); **loss** means every user removes the repository and adds it again under a
  new fingerprint (T-FR-02).

## 6. Adversaries

Each threat in §8 is tagged with the adversaries that can execute it. The full list is the "maximal
adversary" model — the protocol must preserve §3's invariants against all of them simultaneously.

- **AD1. Opportunistic.** Finder of a lost/stolen device, curious roommate, shoulder-surfer. No
  targeted effort.
- **AD2. Motivated individual.** Ex-partner, stalker, coworker. Physical access during unlocked
  moments, access to the victim's home/office network, ability to social-engineer the user.
- **AD3. Well-funded adversary.** Criminal syndicate, corporate espionage. Active MITM at ISP or
  WiFi scale, custom malware, purchased zero-days for consumer platforms.
- **AD4. Nation-state.** AD3 plus: legal authority over the relay operator, subverted CAs,
  wire-level access at IXPs, large-scale traffic analysis, targeted binary modification at the
  platform distribution layer.
- **AD5. Compromised relay.** Tenshu backend itself is compromised by any of AD2–AD4, or by a
  malicious insider, or operates under legal compulsion. Has full read/write over all relay storage
  and all responses served to clients.

AD5 is called out separately because the core security stance says the system must preserve its
invariants even if it is true. It is not a subset of AD4; it is the assumed default.

## 7. Attack Surfaces

1. Pairing handshake (QR — both role-host forms `tenshu://join` and `tenshu://offer` —
   PairingRequest, PairingResponse, and the offer-flow offer-response).
2. Relay transport (every HTTP exchange with the relay).
3. Relay storage (block history, ephemeral pairing mailbox, the hash-keyed offer-response
   rendezvous store, recovery blob, master public keys per owner, device public keys learned
   via pairing/recovery, and the content-plane blob store — whose owner-authed per-ref delete,
   `POST /sync/content/delete` (T-R-13), was **removed in CR-2 B6**: content is freed only by the
   relay's own sweep).
4. Client-side at-rest storage (app storage, keystore, caches, logs, OS backups).
5. Client UI (approval prompts, screens, accessibility APIs, screenshots).
6. Device boundaries (OS ↔ app, app ↔ keystore, app ↔ IPC, Control ↔ co-installed Tenshu
   apps on desktop via a Unix-domain socket (Windows included), and on Android via Binder in both directions —
   each app's exported `IClientInterface` callback service is T-C-19, Control's exported
   `IProxyInterface` is T-C-20).
7. Human user (social engineering, coercion, mistakes).
8. Recovery code lifecycle (display, storage, use).
9. Rei artifact distribution and verification (publications, issues, evaluations, signature
   chains rooted at A11, bundled vs ledger-backed sources).
10. Cross-realm channels (shared-realm membership records, wrapped A12 keys, shared-realm
    block streams and content blobs, cross-realm notification routing).
11. Cross-user contact invitation handshake (invite links/QR, the `/sync/invite/*`
    mailbox, sealed response/ack blobs, self-asserted names).
12. Cross-user membership grant (the `/sync/grant/*` sealed-grant mailbox, the
    `/sync/realm-member/admit` capability-chain admission + `/sync/realm-member/revoke`
    master-signed revocation, the per-realm revocation list + admitted-device associations).
13. Commerce↔relay entitlement bridge + the commerce-plane account/payment endpoints (the
    `:commerce-service` issuance endpoints `/commerce/entitlement/{token,mint}`, the relay's
    entitlement-token verifier + the `X-Entitlement` header it reads, and the client's token-fetch +
    presentation path; **plus** the account/session/consent endpoints
    `/commerce/account/{register,verify,claim,session}` + `/commerce/entitlement/redeem`, and the
    Stripe rail `/commerce/checkout`, `/commerce/portal`, `/commerce/webhook/stripe`). The relay holds
    only the issuer public key; commerce holds the private key + the account set (A28). The webhook is
    Stripe-signature-verified (T-CB-07); the account endpoints keep the relay's content-free error
    posture (no account-enumeration oracle).
14. App↔proxy EPC rendezvous mailbox (the `/sync/epc/{sessionId}` store-and-forward surface: the
    proxy's device-key-JWT-gated session provisioning + teardown, the app's anonymous
    capability-addressed frame post/poll, and the two directional sealed-frame queues).
15. Internal commerce admin console (`admin.tenshu.app`, `commerce-accounts-and-sessions.md` §4.5):
    the server-rendered views served by `:commerce-service` on a **separate host/port** from the
    public API, behind an admin-token credential distinct from any user/commerce session and from the
    issuer key (A29). It is the one surface that joins **A28 (real PII) ⨯ A30 (`ownerId`)** in the
    clear — a compromised or over-exposed console de-anonymises every paying user at once. Production
    additionally fronts it with a Caddy allowlist / VPN (off public DNS) and audit-logs every access
    (§5.3). It now carries three capabilities, not one:
    - **Read** — the users view, the purchase ledger (`/admin/purchases`) and one account's
      entitlement history (`/admin/account`). Sessions are **counted, never listed**: a session token
      is a live credential and has no reason to appear here.
    - **Lifecycle mutation** — `POST /admin/accounts/close` + `/reopen` (CE-5). ⚠⚠ Closure is the
      first step of a path that ends in permanently deleting an owner's content, which runs only when
      **both** planes are switched on (`ACCOUNT_CLOSURE_RELAY_URL` + `ACCOUNT_CLOSURE_RECLAIM` — both
      are, in production, since 2026-10-24), so a close here deletes the content 30 days later.
    - **Bounded export** — `/admin/export/ledger.csv` + `/vat-summary.csv` (WC-4), reversing §4.5's
      original "no bulk export" per **D12**: an OSS VAT return is a statutory obligation, not the
      "little ops value" that decision weighed. ⚠⚠ **The export does not extend this surface's
      A28 ⨯ A30 exposure**, and that is the whole basis for the reversal: a VAT return needs neither
      side of the join, so `LedgerExportRow` carries no `ownerId`, no email and no `accountId` — the
      fields are absent from the type rather than filtered from a query, so a widening edit cannot
      reintroduce them, and the absence is asserted on the rendered bytes. The range is **mandatory**
      (no parameter default that would mean "everything") and the **window** is audit-logged, since
      for an export the interesting fact is its scope.

    **MFA is enforced, not recommended** (WC-5): a second factor rides as a TOTP code in
    `X-Admin-Totp`, checked for **every** admin path by an application-level gate rather than per
    route, so a route added later is covered by construction. ⚠ Accepted codes are **burned**, so an
    intercepted request cannot be replayed inside the code's remaining validity — without that, MFA
    would only shorten the life of a captured request rather than end it. ⚠ A refusal is one opaque
    401 whichever factor failed; distinguishing them would confirm to a holder of a stolen token that
    the token is live. ⚠⚠ `CommerceConfig.validate()` **refuses to start** an admin console without
    `ADMIN_TOTP_SECRET` when `DEV_MODE=false`, so single-factor is a configuration production cannot
    hold — the same treatment as the dev signing seed, the fake Stripe rail and the log email sender.

16. Delegated device admission (the chain-verified `POST /sync/pairing/response` path — the
    optional `admissionCertChain` + A33-signed delegation — plus the `/sync/admission/revoke`
    master-signed revocation endpoint and the per-owner admission revocation list the relay
    stores and consults).

17. Smart-home actuation channel (the hub's consumption of realm-synced `DeviceCommand` rows
    into physical device effects via a `DeviceBridge` — no new network surface, the rows ride
    ordinary sync; the surface is the hub-side executor: its ownership check, its durable
    consumed journal, and its staleness window).

17b. Smart-home **radio** ingest and admission (HD-2): the zigbee2mqtt sidecar's MQTT contract
    as consumed by the hub over **loopback** — attacker-influenced device names/attributes
    arriving from the airspace and becoming realm rows, the permit-join admission gate, the
    Zigbee network key on the node's disk, and the local broker itself. Still no *network*
    surface (loopback only, hub is a client), and still nothing the relay can see (§8.20).

18. **Elected third-party map rendering (iOS and macOS).** The requests an *elected* MapKit
    renderer makes to Apple while drawing a place, trip or workout hero, or a full-screen route the
    user pans and zooms — a **viewing-behaviour** channel on A35, opened by explicit per-app consent
    and closed by revoking it (`ios-apple-maps-option.md`; A35(f), T-MR-05). ⚠ This is the one map
    path that is the **app's** egress rather than the proxy's (on macOS through the OS `geod` service
    for a live view), and the only one whose observer is a party we cannot audit.
    Absent the election it does not exist: the default renderer reaches no third party at all.

19. **Operational health surface (unauthenticated).** `GET /` and `GET /health` on the relay, and
    `GET /health` on commerce. Deliberately outside auth — a monitor holds no device JWT and no
    session — so they are reachable by anyone who can reach the host. Neither reads or writes user
    data (House Rule #1 untouched): the relay's writes one byte to a random name under the blob
    root and deletes it; commerce's runs `SELECT 1`. What they disclose is bounded by design to
    liveness plus, on the relay, one `durable` flag. See T-T-09.

20. **App distribution outside the stores (Android direct APKs, macOS `.dmg`, Windows `.msix`).** The release bucket
    (A44) a browser or Homebrew downloads an APK, `.dmg` or `.msix` from, the download pages on tenshu.app that link it, the publish steps that
    write both (`scripts/android-direct-publish.sh`, `macos-direct-publish.sh`, `windows-direct-publish.sh`), the side-channel key (A43) that signs every
    such APK, the F-Droid repository under `fdroid/repo/` in the same bucket and its index key (A50, `scripts/fdroid-repo.sh`), and the Windows release certificate (A45) users are asked to trust. Integrity only: nothing user-owned passes through it. See §8.23–§8.25.

21. **The mail server** (`:mail-server`, a host of its own: an entitlement-token-gated append
    `POST /mail/{address}`, and an anonymous capability-addressed read `GET /mail/{address}` and
    ack `POST /mail/{address}/ack`). Sealed blobs and routing metadata only (A46). It holds the
    commerce issuer's **public** key and nothing of the relay's. See §8.27.

## 8. Threats

Each threat has: ID, one-line description, relevant actors, affected assets, affected invariants,
defense, residual risk.

### 8.1 Pairing handshake

**T-P-01. Passive QR observation.**
Actors: AD1–AD5. Assets: A8, eventually A1–A3. Invariants: I1, I5.
An attacker observes the QR (photograph across a room, screen share, accessibility API,
screen-reading malware).
Defense: SAS comparison on approval (closes active-MITM use of the observed QR); pairing secret is
single-use with 5-minute TTL (a stale observation cannot be replayed); QR does not contain any
long-lived secrets.
Residual risk: **Low** if the user performs SAS comparison; **Medium** otherwise.

**T-P-02. Active MITM substituting Public Key B.**
Actors: AD3–AD5. Assets: A1–A3. Invariants: I1.
An attacker observes the QR and posts their own `PairingRequest` to the relay before the legitimate
Device B does. The host derives a shared secret with the attacker.
Defense: SAS is computed over both ephemeral public keys **and, since 2026-10-03, over the joiner's
Ed25519 signing key, `deviceId` and name** (v2, `deriveJoinPairingSas`); an MITM derives a different
SAS from the legitimate Device B, which the human comparison detects — and so does a relay that
keeps Public Key B but changes anything else the request carries. ⚠⚠ **And the comparison is binding
(T-P-14): the keys the SAS was computed from are the keys the admission uses.** The host pins the
request it showed — `deviceId`, Public Key B, the Ed25519 signing key and the device name — at the
moment it derives the SAS, and approve seals the payload to, and signs the delegation over, the
pinned keys. Approve never takes key material from a later relay response; it does not ask for one.
Residual risk: **Low** — provided SAS comparison is enforced, not optional, and the UI makes
skipping it difficult. ⚠ Until 2026-10-02 this entry claimed the defence without the binding, and
the code did not have it; see T-P-14 for what that was worth to an attacker.

**T-P-03. Relay forges a PairingRequest to the host.**
Actors: AD5. Assets: A1–A3. Invariants: I1, I5.
A compromised relay injects a fake `PairingRequest` to get a legitimate host to issue a
`PairingResponse` encrypted to the relay's chosen key.
Defense: Same as T-P-02 — the SAS on the host does not match anything the user will see on a real
device, because no real Device B is participating. The user should be trained to only approve when a
real device they expect is showing the matching code. ⚠⚠ The relay is also the party that serves
the request list, so this defence holds only because of the T-P-14 binding: what the relay says
*after* the SAS is on screen cannot change which keys are admitted, and a request the host never
showed a SAS for (any other pairing secret, any other session) cannot be approved at all. And
what it says *before* the SAS is on screen is covered by the code itself: the v2 transcript binds
the joiner's signing key, `deviceId` and name, so a relay that serves the genuine ECDH key with its
own identity from the very first poll shows the host a code no real device displays.
Residual risk: **Low** if SAS is enforced and the UI mentions "only approve if the code matches on a
device you physically have." The relay keeps what it always had: it can drop, delay or reorder
requests (T-P-04), and it can make the host show a code that matches nothing.

**T-P-04. Relay suppresses a legitimate PairingRequest.**
Actors: AD5. Assets: availability. Invariants: I6.
Relay silently drops requests so pairing appears to fail.
Defense: User-visible timeout; the handshake has no "partial" intermediate state that could be
exploited. Failure is failure.
Residual risk: **Accepted.** Pure denial-of-service is not distinguishable from legitimate
connectivity problems. Documented in §10.

**T-P-05. User approves a rogue device (consent failure).**
Actors: AD2–AD4. Assets: A1–A3. Invariants: violated by design once approved.
The user is socially engineered, coerced, or careless, and approves pairing for a device actually
controlled by the attacker.
Prevention (imperfect, and ⚠ **corrected 2026-08-28 to what is actually built** — the previous
wording listed six measures of which two exist, which under House Rule #2 is a contract stating a
defence it does not have): the approval prompt shows **`deviceName` and the SAS**.
⚠ **Not built, and not currently planned:** a stable fingerprint of Public Key B, the requester's
reported IP, last-seen geography, and a "type the code on the other device" step for sensitive
approvals. They remain reasonable prevention ideas — they are simply not defences this system
presently offers, and the residual risk below rests on containment, not on them.
Containment (primary defense): revocation + epoch rotation (T-K-01). Forward-only history by
default (§8.5) limits retrospective damage.
Residual risk: **Medium before approval, Low-to-Medium after containment.** Plaintext already
exfiltrated by the rogue device is unrecoverable.

**T-P-06. Replay of a captured PairingRequest.**
Actors: AD1–AD5. Assets: A8. Invariants: I5.
Attacker captures a valid `PairingRequest` on the wire and re-posts it later.
Defense: Pairing secret is single-use (the host mints a fresh one per session and approve ends the
session, so a replay addresses a session that no longer polls). ⚠ *Corrected 2026-10-28 (F7):* this
said "the relay tracks consumed secrets with TTL eviction", which the join flow did not do — it
kept requests and responses keyed by the raw secret with no consumed state at all. Now a request
expires after 7 minutes, a response after 7 minutes, and an acked response leaves a **24-hour
consumed marker** on its `pairingSecretHash` so it cannot be refilled (the offer flow's shape,
T-P-16). A replayed request also re-presents the same sealed name, keys and SAS transcript, so it
can only re-show a code for the device that posted it.
Residual risk: **Low.**

**T-P-07. Attacker pre-posts a PairingResponse under a guessed secret.**
Actors: AD3–AD5. Assets: A1–A3. Invariants: I1.
If secrets are low-entropy, an attacker can post crafted responses keyed under guesses.
Defense: the pairing secret is a v4 UUID — **122 bits** of entropy (⚠ this said "128-bit" until
2026-08-28; `generateId()` is `Uuid.random()`, and six bits are fixed for version and variant). Far
past brute force either way, and ⭐ the manual-entry path carries the **whole** string rather than a
human-typed truncation, which is the property that would actually have mattered. The response
payload is encrypted with a
key derived from the actual ECDH shared secret, not from the pairing secret, so a guessed-secret
injection doesn't compromise confidentiality even if accepted.
Residual risk: **Low.**

*Offer-flow variant (`sync-pairing-inverted-direction.md` §4).* The threats above are stated for
the join direction (existing device displays, new device scans). The offer flow is
cryptographically symmetric (same X25519/HKDF/AEAD/SAS) and inherits them with one delta worth
naming: under T-P-01, an observer of an **offer** QR gains no decryption capability at all — the
offerer's ephemeral private key never leaves the offerer — so passive observation closes for
confidentiality and degrades to the T-P-08 DoS. The offer-specific threats:

**T-P-06. Unauthenticated offer-response poll.** *(proposal T-P1)*
Actors: AD1–AD5. Assets: A8. Invariants: I1, I5.
`GET /sync/pairing/offer-response?hash=…` carries no credentials — the offerer has none yet. Anyone
holding the hash (e.g. a QR observer) can fetch the stored blob. *Since 2026-10-28* serving an
approval also applies the offerer's queued relay registration (registration on delivery — see the
offer-flow amendment and T-P-16 item 5): a QR observer's poll can therefore trigger that
registration, but only of the key the responder's verified approval named, and only as early as the
offerer's own poll would — before the change the responder's post registered it outright.
Defense: the reply is routing metadata (`ownerId`, `status`), the responder's ephemeral public key,
and AEAD ciphertext sealed under `X25519(privB, PublicKeyA)`; confidentiality rests on `privB`
(never transmitted), integrity on the relay-verified device signature (T-P-07) plus the offerer's
master-key→`ownerId` check on the decrypted payload.
Residual risk: **Accepted** — no plaintext exposure; House Rule #1 preserved.

**T-P-07. Rogue offer-response / key substitution.** *(proposal T-P2)*
Actors: AD3–AD5. Assets: A1–A3. Invariants: I1.
An attacker (or the relay itself) posts a crafted offer-response for a scanned hash, substituting
its own `PublicKeyA'` to become the offerer's counterparty.
Defense: the relay accepts a post only with a valid Ed25519 signature by a **registered realm
device key** over the canonical `status || hash || publicKeyA || payload` bytes
(`MasterDelegationVerifier.offerResponseMessage`); the offerer additionally verifies the recovered
master public key hashes to the claimed `ownerId` and the user compares the SAS (computed over both
ephemeral keys) against the responder's approval prompt.
Residual risk: **Low** — closes on the same SAS-enforcement condition as T-P-02.

⭐ **Amended 2026-08-28 (A1 of `sync-pairing-scanned-announce.md`).** The relay now also accepts
`status: "scanned"` on the same route — the responder's **pre-approval announce** of its ephemeral
key, so the offerer can derive and display the SAS *while the approval prompt is still on screen*
instead of only after approval. Same signature requirement, so a passive QR observer still cannot
post one; ⚠ that is load-bearing rather than incidental, because an unauthenticated announce would
let an observer plant a key on the offerer's screen and show it a SAS matching nothing — a
confusion primitive signing removes for free.

Three properties the relay enforces, each closing a way the announce could otherwise be turned
around:
* **It does not consume the hash** — the terminal approve/deny still arrives and consumes it
  exactly as before (stored in a separate table for that reason). Consuming here would kill every
  handshake at the moment it was scanned.
* **One announce per hash** (409 on a second). The offerer *pins* the announced key; a second
  announce that overwrote the first would re-point that pin at an attacker's key and invert the
  defence it exists for.
* **No announce after the decision** (409). A late announce must not displace the terminal blob
  the offerer is polling for.

⚠⚠ **A1 changes the relay's capability, not yet the user's protection.** Nothing posts an announce
until A2, and nobody sees a SAS earlier until A3; the **key-equality lock** that upgrades this
threat from *detect-after-install* to *reject-before-install* is A2's, not A1's. Until those land,
the residual risk above is unchanged and the shipped post-hoc posture (`pairing-flow.md` §4.5)
remains the accurate description. ⭐ Independently, the responder's SAS now stays on screen at its
terminal (§5.3, shipped 2026-08-28), so the post-hoc comparison is a glance rather than a memory
test — which raises how often the existing tripwire is actually exercised without changing when it
fires.

**T-P-08. Griefing via hash consumption.** *(proposal T-P3)*
Actors: AD3 (holding both the QR and a realm device key), AD5. Assets: availability. Invariants: I6.
The offer-response slot is single-use: a spurious-but-validly-signed post consumes the hash (second
post → 409), forcing the offerer to regenerate its QR.
Defense: producing an accepted post requires an *already-authorized* device of some realm
(T-P-05-adjacent — an insider or stolen-device problem, not an anonymous one); regeneration is
cheap; the single-use marker outlives the 5-minute serving TTL (24 h retention) so a late replay
cannot swap the stored response either.
Residual risk: **Partial / Accepted** — DoS-only, same class as T-P-04. The optional offerer
pre-registration hardening is deliberately deferred (proposal §7 Q1).

*Hub headless variant (hub proposal §11, H2).* The printed-static-key offer variant inherits the
offer-flow threats above with one structural change: the optical channel is **static** (a printed
label), and it authenticates a **dynamic** ephemeral key delivered over the relay
(`/sync/pairing/hub-offer`). The label carries the hub's device id, its long-term Ed25519 verify
key (= its A4 device key), and a long-lived pairing secret. The hub-specific threats:

**T-P-09. Printed-secret longevity / replay window.**
Actors: AD1–AD5. Assets: A8, eventually A1–A3. Invariants: I1, I5.
Unlike an offer QR's per-session secret, the printed secret survives for the device's physical
lifetime (including factory reset). Anyone who ever learned it can compute the rendezvous hash
forever and (a) poll for offers, (b) post junk offers.
Defense: knowledge of the secret grants **no decryption or admission capability** — the pairing
payload is sealed under the fresh ECDH shared secret, and a posted offer only pairs if it carries a
signature by the hub's *static private key* (which never leaves the hub). The exposure is bounded
to the **arming window**: offers exist only while the hub is armed (v1: process start while
unpaired / `pair`; a physical arming button on real hardware), each arm mints a fresh ephemeral key,
the mailbox entry is single-fetch (consumed) with a ≤7-minute TTL, and the return leg is keyed by
the *session-scoped* `SHA-256(secret || ephemeralPub)` so a recorded past exchange addresses
nothing current. `--rotate` re-provisioning voids a leaked secret entirely.
Residual risk: **Low** outside the arming window; see T-P-10 for inside it.

**T-P-10. Label photographed by a visitor (hub capture during the armed window).**
Actors: AD2–AD4. Assets: the hub device itself (unpaired — it holds no realm data yet).
Invariants: I1 at the moment of admission.
An attacker who photographed the label races the legitimate owner while the hub is armed: they
fetch the signed offer, verify it (it is genuine), and *approve from their own realm* — the hub
would install the attacker's keys and join the attacker's realm.
Defense: arming requires **possession, not sight** — the hub only posts an offer when armed
(process start / button), which the owner does immediately before pairing; the window is minutes
and single-fetch (the legitimate phone's fetch consumes the offer, and vice versa a hijacked fetch
leaves the owner's phone reporting "not armed" — a visible anomaly, not a silent success); the
phone-side approval prompt names the hub and says "approve only if you're setting up this hub
yourself". Worst case is capture of an **empty** device — recoverable by wipe + re-provision
(`--rotate`) — never exposure of the owner's data.
Residual risk: **Low/Accepted** — bounded to onboarding-time DoS/capture of a data-less device;
the GPIO arming button on production hardware narrows it further.

**T-P-11. Relay substitutes the hub's offer (rogue ephemeral key).**
Actors: AD3–AD5. Assets: A1–A3. Invariants: I1.
A compromised relay (or anyone who guessed the hash) swaps the stored offer for one carrying an
attacker ephemeral key, hoping the phone seals the `PairingPayload` to it.
Defense: **closed by the printed verify key** — the phone verifies the offer's Ed25519 signature
(over the domain-separated, length-prefixed `hubOfferMessage` bytes, binding the ephemeral key,
device id, and name) against the key on the *physically scanned label*, and additionally requires
the offer's device id to equal the printed one. The relay cannot mint a signature that verifies
against material it never held. Verification failure is a hard client error ("this code doesn't
match this hub"), never a retry-through. *Since F7 (T-P-16)* the name rides the offer sealed under a
key derived from the printed secret, bound to the ephemeral key and device id; the phone unseals it
and then verifies the signature over the clear name, so a blob that does not open is the same hard
error.
Residual risk: **Low** — equivalent in strength to T-P-02's SAS closure, without the human
comparison dependency.

**T-P-12. SAS replacement (consent-ceremony delta).**
Actors: AD2–AD5. Assets: A1–A3. Invariants: I1.
The hub cannot display an SAS, so the simultaneous-comparison ceremony of T-P-02/T-P-07 is
unavailable — is the approval still anchored?
Defense: the ceremony is **replaced, not dropped** (hub §11.4): the printed-key signature
verification supplies the machine-checkable channel binding the SAS supplied (stronger, in fact:
not skippable by a hasty user), the approval prompt names the device from the *signed* offer and
carries hub-specific copy, and the hub's terminal/LED state confirms the outcome on the hub side.
The join/offer flows keep their SAS unchanged — this delta applies only to the `tenshu://hub`
role host.
Residual risk: **Low** — the human factor moves from "compare six digits" to "scan the right
physical label", which is the possession property the flow is built on.

**T-P-13. Peer wedges a host's pairing session with an underivable-SAS request.**
Actors: AD2–AD5 (anyone who has seen the QR), and equally a merely-broken client.
Assets: availability. Invariants: I6.
`POST /sync/pairing/request` is necessarily unauthenticated — an unpaired joiner holds no
credentials — and neither the relay nor the client validates the X25519 public key on it. The host
derives a SAS per pending request; a key that is the wrong length or a small-order point makes that
derivation throw. That throw used to escape the *whole* `GetPendingPairingRequests` op, so a single
junk request turned the host's entire poll into a failure and hid the legitimate joiner — the
T-P-04 effect, reached without controlling the relay, by anyone who scanned the code.
Defense, in two layers:
1. **Relay** — `POST /sync/pairing/request` rejects a `publicKey`/`signingPublicKey` that is not
   base64 of exactly 32 bytes with a 400, so an ordinary hostile or broken peer never reaches a
   host and nothing junk occupies the mailbox. (It also stops malformed base64 throwing out of
   `Base64.decode` as a 500 — the caller's fault reported as the server's.)
2. **Host** — and this is the actual defence: it derives each request's SAS independently and
   **drops** any request whose SAS cannot be derived (logged), so every other request stays
   visible. ⚠ Layer 1 is defence in depth only. House Rule #1 makes the relay untrusted, so a
   compromised relay forging requests (T-P-03) bypasses it entirely; the host must survive
   whatever arrives regardless of what the route allows.
Dropped rather than shown with an empty SAS deliberately: the SAS is this ceremony's MITM defence,
and a device the user cannot verify must not be offered for approval (T-P-02, T-U-03).
Pinned by `PairingRequestValidationTest` (layer 1) and `MalformedPairingRequestSystemTest`, which
covers both — the route turning a bad key away, and both throw shapes injected *past* it straight
into the relay's mailbox, modelling T-P-03.
Residual risk: **Low.** A compromised relay can still spend the host's CPU on requests that get
dropped (ordinary T-P-04-class DoS, accepted); it can no longer deny the host its legitimate
requests.
⚠ Operationally: **no `RELAY_PROTOCOL_VERSION` bump** — a conforming client is unaffected, since
only input that was already broken changes outcome (previously a 500 or a wedged host). Layer 1 is
inert until the relay is redeployed; layer 2 protects already-deployed hosts in the meantime, which
is the correct order of reliance anyway.

**T-P-14. Request substituted between the SAS and the approve (join flow).** *(found and fixed
2026-10-02)*
Actors: AD5 (the relay); AD3–AD4 who know the joiner's `deviceId`. Assets: A1–A4, A33.
Invariants: I1.
The host learns of a joiner from `GET /sync/pairing/requests`, derives the SAS from that response's
Public Key B, and shows it. The user compares and taps Approve, which carries only a `deviceId`.
⚠⚠ **The defect:** approve fetched the request list *again* and used the first entry whose
`deviceId` matched — its Public Key B for the key agreement that seals the `PairingPayload`, its
signing key for the master/A33 delegation and the synced `Device` row, its name for that row — and
did not re-apply the pairing-secret filter the poll applies. Two ways to exploit it, neither of
which the SAS detected, because both screens showed the genuine code throughout:
* **The relay** answers the poll with the genuine request and the approve's fetch with its own keys
  under the same `deviceId`.
* **Anyone** who knows the `ownerId` and the joiner's `deviceId` posts a request for that `deviceId`
  under an arbitrary secret *before* the joiner does. `POST /sync/pairing/request` is
  unauthenticated and the per-owner list is oldest-first; the entry never reaches the host's screen
  (wrong secret) and was approve's first match. Deterministic — no race to win.

What it yielded: the host signed an admission delegation over the attacker's signing key and wrote
it into the realm as an authorised `Device` (A4), and sealed the realm keys plus a freshly minted
admission capability (A1–A3, A33) under `X25519(privA, attacker key)`. ⚠ Opening that blob also
needs the host's ephemeral **public** key, which travels only in the QR — so full key disclosure
needed the substitution *and* sight of the QR (the T-P-01 observer, which this model assumes is
cheap); a relay acting alone obtained the rogue admission but not the plaintext. Nothing downstream
caught either: the relay verifies the delegation the host itself signed; the genuine joiner either
fails to decrypt (reads as a flaky pairing, after the blob is already out) or — if only the signing
key was swapped — pairs normally.
Defense, by construction rather than by check:
1. **The pin.** When the poll derives a SAS for a request it records, on the live `PairingContext`,
   the tuple that SAS stands for: `deviceId`, Public Key B, signing key, device name. A request the
   host cannot derive a SAS for is neither shown nor pinned (T-P-13).
2. **Approve admits the pin and nothing else.** No pin for the `deviceId` in the *current* session
   → refused, nothing sealed, nothing posted, no row written. Otherwise the key agreement, the
   delegation and the `Device` row all use the pinned values. Approve makes no request-list fetch,
   so there is no later relay response to be wrong about.
3. **First shown wins for the life of the session.** A later request for an already-pinned
   `deviceId` with different keys is withheld from the UI and logged; one with the same keys is
   re-served *from the pin*, so the name on screen cannot move either. The UI replaces its request
   from every poll, so a poll that re-pointed the pin would leave code X on screen over key Y for
   as long as its answer was in flight; a pin that never moves cannot. The pin is taken with a
   compare-and-set, so two overlapping polls agree on one tuple.
4. **The pin dies with the session**, being a field of the context that teardown discards. The
   poll reads the context before its relay round-trip and returns nothing if the session ended
   meanwhile, so an answer that arrives late is neither shown nor pinned into the next session.
   (`HostPairingMonitor`'s `sessionEpoch` is the UI-side half of the same rule — it refuses to
   *publish* such an answer; the two are independent and neither relies on the other.)
⚠ What the pin does **not** do is decide who is genuine. If the attacker's request for a `deviceId`
reaches the host first *under the right secret*, it is the attacker's code that is shown — which
does not match the joiner's screen, and the human comparison is what rejects it (T-P-02, T-U-03).
⭐ **The SAS now covers the joiner's identity too — closed 2026-10-03.** As first fixed, the pin
made the admission use the request *as first shown*, but it could not make a relay's first answer
honest: v1 covered the two X25519 keys only, so a relay serving the genuine Public Key B with **its
own signing key** (or another `deviceId` or name) from the first poll onwards produced a matching
code and a delegation over its key. Bounded — the realm keys still went only to the genuine joiner
— but it let the relay plant a `Device` row whose key `HlcDivergenceTracker` trusts for that
device's signed HLC tips and `ReadmitDevice` would re-delegate. **Fix (SAS v2):**
`deriveJoinPairingSas` = HKDF-SHA-256(ikm = shared secret, salt = Public Key A ‖ Public Key B,
info = `"tenshu/pairing/sas/v2"` ‖ lp(signing key) ‖ lp(utf8 `deviceId`) ‖ lp(utf8 name), 4) with
`lp(x) = be32(len x) ‖ x`, truncated as v1. The joiner computes it over exactly what it posts
(`InitiatePairing`); the host over the tuple it pins (`GetPendingPairingRequests`). Any change to
any of the four fields changes the host's code and not the joiner's.
⚠⚠ **Rollout: lockstep** (maintainer, 2026-10-03). No version field in the QR or the request and
no dual computation: the host never derives the v1 code for a join request. A version the relay
carries would be a downgrade lever (it would simply claim "old"), and one in the QR informs one
direction only. So a v1 device paired against a v2 device **fails closed** — the codes differ —
and every join-flow code screen (Compose host dialog and joiner step, the SwiftUI twins, the web
host dialog and joiner screen) carries the same line: *"If the codes don't match, don't continue —
make sure both devices are on the latest version of Tenshu."* The cost is that line plus a
confusing first mismatch for anyone mid-upgrade; the alternative was a fallback the relay could
choose.
The **offer flow keeps v1** deliberately: its offerer's signing key and `deviceId` ride the scanned
QR, never the relay, so the scan authenticates them and v1 already covers everything the relay can
touch; moving it would buy nothing and break offer pairing across versions too. The hub flow has no
SAS (T-P-12) and is unaffected.
The honest cost: a joiner that re-mints its ephemeral key mid-session (cancel, then scan the same
code again) is shown under its *first* key and its codes will not match until the host starts a new
session. That was already true before this change — approve picked the first entry too.
Pinned by `PairingApproveBindsVerifiedKeysTest` — a scripted relay that swaps both keys, only the
signing key, the name, the list order, and the secret, against the real poll and approve ops; and
for v2 the same test computing the joiner's code with the real `InitiatePairing`, `PairingSasTest`
(vectors from an independent HKDF), and `PairingSystemTest` over real X25519 and the real relay.
Residual risk: **Low**, on the same SAS-enforcement condition as T-P-02. Remaining: T-P-04-class
denial (withholding or pre-empting a request), and T-U-03 (approving without comparing).
⚠ Not verified on hardware: the binding is unit-tested against the real ops with stub crypto; a
two-device pairing over a live relay was not run for this change, nor for SAS v2 (where it matters
more: the two sides run on different platforms, and the vector test is the only cross-platform
check that runs in CI).
*Other flows, checked for the same shape (verify one thing, then admit from a later fetch):* the
**offer flow** takes the offerer's keys, device id and name from the scanned QR into the responder
session at `RespondToPairingOffer` and approves from that session — no second fetch; its offerer
side has the T-P-07 key-equality lock. The **hub flow** fetches the offer once, verifies it against
the printed key, and stores it in the same session. **Delegated admission** (§8.17) runs through the
same two approve ops and inherits the fix. **Deny** carries no key material in either direction
(join: it drops the context and its pins; offer: a signed `denied` from the stored session).
⚠⚠ The **contact handshake** (§8.13) is split. Its *invitee* side stores the link-pinned inviter
key and refuses an ack that does not echo it, and post-handshake *re-verification* derives its code
from a locally stored key row addressed by that key's own fingerprint and records the verdict on
that row — neither has the shape. Its *inviter-side completion* **did**: see **T-CI-10**. The
**membership grant** (§8.14) has no human comparison to outrun — the sealed grant is verified
(address, A13 seal, grantor fingerprint) on the bytes it then consumes. **EPC app pairing** (§8.16)
derives its SAS from the handshake that establishes the very session it then serves.
⚠ One more caller, found the same way: the device list's *"Pending approval"* row
(`SyncDashboardViewModel.approveDevice`) calls `ApprovePairingRequest` with a bare `deviceId` and
no code on screen. It used to admit whatever the relay named for that id; it is now refused unless
this session's poll has already pinned — and so shown — that request.

**T-P-15. Unauthenticated pairing requests exhaust the relay's memory, or a host's 32 slots.** *(found 2026-10-13)*
Actors: AD2–AD5, and anyone at all for the first half — no QR is needed.
Assets: availability (the relay process, and through it every realm on it). Invariants: I6.
`POST /sync/pairing/request` is credential-less by necessity, and its pending requests live in the
relay's memory keyed by the **caller-supplied** `ownerId`. The 2026-08-28 fix capped each owner's
list at 32 (oldest evicted first) and stopped there: nothing expired an entry, nothing removed an
owner, and nothing checked that the owner existed. A caller sending a fresh random `ownerId` per
request therefore grew the map without bound — one entry per request, each as large as the body
it chose to send — until the relay died. T-P-13 does not cover it: that threat is about the *shape*
of one request, this is about how many, addressed to whom.
Defense, on the relay (there is nothing a client can do about the relay's heap):
1. **Known owner only.** A request for an owner with no registered device is refused with a 404.
   Such a request is unreadable by construction — `GET /sync/pairing/requests` needs a device JWT
   for that owner — so the refusal costs no legitimate flow, and it ties the map's size to the
   realm set, which the genesis limiter already bounds. ⚠ Not skipped lightly in dev mode: there
   `X-Dev-Owner` replaces registration and the registry is empty, so the check would refuse
   everything.
2. **A TTL.** An entry is neither served nor kept past 7 minutes (`sync-relay-api.md` §3.3's
   five-minute window plus the offer stores' grace), and an owner with nothing pending holds no map
   entry. Swept on the write path, which is the only place this state grows.
3. **A size cap** of 256 characters on each stored string — the count bounds mean nothing if one
   entry may be megabytes.
4. **A per-IP rate limit** (`PAIRING_REQUEST_RATE_LIMIT_PER_HOUR`, default 120), which is the
   answer to the *other* half: an attacker who does hold a QR and posts faster than the user can
   approve, pushing the genuine request out of the 32 slots.
Pinned by `PairingRequestInboxTest` (time and owners) and `PairingRequestAbuseBoundsTest` (the
route's three refusals, run with `devMode = false`).
Residual risk: **Low.** A distributed sender who knows a victim's `ownerId` can still crowd that
one owner's list from many addresses (T-P-04-class, and the SAS means a crowded list admits
nobody). ⚠ The 404 tells a caller whether an owner id is registered. That is not treated as a
leak: the id is derived from a master key, is not guessable, and is already known to anyone holding
one. ⚠ The same class on `POST /sync/pairing/hub-offer` was **not** bounded by that store's TTL
and single-entry-per-key shape, as this entry first said: see **T-P-18**.
⚠ Operationally: **no `RELAY_PROTOCOL_VERSION` bump** — a conforming joiner addresses a registered
owner, posts once, and sends short strings. Inert until the relay is redeployed.
⚠ *Amended 2026-10-28 (F7):* item 3's cap now applies to `ownerId` and `deviceId`; the name is a
sealed blob capped at 1 KiB decoded (`MAX_SEALED_DEVICE_NAME_BYTES`), and `pairingSecretHash` must be
64 lower-case hex. The hub offer's sealed name has the same cap.

**T-P-16. The relay learns the join secret, device names, or holds pairing state indefinitely.**
*(F7 of [`relay-metadata-minimisation.md`](../proposals/relay-metadata-minimisation.md), fixed
2026-10-28)*
Actors: AD4, AD5. Assets: A6, A8. Invariants: I5.
The join flow sent the **raw** pairing secret on `POST /sync/pairing/request` and `POST
/sync/pairing/response`, served it back on `GET /sync/pairing/requests` in a slot named
`pairingSecretHash` (openapi known issue 4), and carried it in a **query string** on `GET
/sync/pairing/response?pairingSecret=` and in the body of the ack. The joiner's device name and the
hub's travelled in clear. Requests had a TTL (T-P-15); responses had none. A relay operator — or
anyone reading its logs or memory — therefore held, per pairing, the rendezvous capability for the
response mailbox (peek and ack) and the user's device names, contradicting A6.
Defense (`PairingRendezvous`, client-side; the relay only validates shapes):
1. **Hashed rendezvous.** Every join route is addressed by
   `pairingSecretHash = hex(SHA-256("tenshu/pairing/join/rendezvous/v1" || 0x00 || utf8(secret)))` —
   the offer/hub construction with a domain prefix, so it equals no other hash the platform
   publishes. The relay refuses a body carrying `pairingSecret` and any key that is not 64 lower-case
   hex, so a stale client fails loudly instead of leaking.
2. **Sealed names.** `sealedDeviceName = XChaCha20-Poly1305(K, pad64(be16(len) || name), aad)` via
   `encryptWithAad`, with `K = HKDF-SHA-256(ikm = secret, salt = ∅, info =
   "tenshu/pairing/join/device-name/v1" | "tenshu/pairing/hub/device-name/v1", L = 32)` and
   `aad = lp(pairingSecretHash) || lp(deviceId) || lp(publicKey) || lp(signingPublicKey)` (join) or
   `lp(ephemeralPub) || lp(deviceId)` (hub). ⚠ The join AAD binds **every key the host will trust**:
   with `deviceId` alone the relay could repost a genuine sealed name under its own X25519/Ed25519
   keys, the host would open it, and — the first-seen pin per `deviceId` (T-P-14) winning — the
   forged copy would mask the genuine request until the user rejected it (caught by the SAS, but a
   denial of service). The hub AAD already covers the only key the relay carries (the ephemeral key;
   the verify key comes from the label). The relay never holds the
   secret, so it cannot derive `K`. A blob that does not open — another secret, another `deviceId`,
   keys swapped, tampered — is dropped by the host exactly like an underivable-SAS request (T-P-13), and refused by
   the phone exactly like a bad hub signature (T-P-11). Integrity of the shown name still rests on the
   SAS v2 transcript (join) and the printed-key signature (hub), which both cover the clear name.
3. **No capability in a URI.** The joiner's poll is `POST /sync/pairing/response/peek` with the hash
   in the body; the old `GET` route is removed, not kept beside it.
4. **TTLs consistent with the offer flow.** Requests and responses are served and kept for 7 minutes
   (`PAIRING_REQUEST_TTL_MS` = `PAIRING_OFFER_RESPONSE_TTL_MS`); an ack retires the hash for 24 hours
   (`PairingOfferRegistry.CONSUMED_RETENTION_MS`), checked before the response route registers
   anything.
5. **Registration on delivery** *(hardening follow-up, 2026-10-28)*. The response route verifies the
   delegation, revocation list and removal ledger as before but no longer registers the joiner's
   signing key; the verified registration is stored with the response and applied by the joiner's
   first `peek`, before the bytes are served (removal ledger re-checked there). A response that
   expires unfetched now leaves nothing in `DeviceRegistry` — before, it left a device whose key was
   never delivered, which never acks a tombstone and so held the realm's tombstone-GC quorum
   (`MailboxStore.gcSweep`) open for good. A restart loses response and registration together, and
   account erasure (F12) drops the owner's queued responses so a late peek cannot re-register into
   an erased realm. *The offer flow does the same since 2026-10-28* (`GET /sync/pairing/offer-response`
   applies the registration queued on the approved row, `pairing_offer_response.reg_*`; account
   erasure drops the row). ⚠ A queued admission still **orders `Device` tombstones**:
   `DeviceRevocation` consults the pending stamps (both queues), so a tombstone authored before the
   admission but delivered while it waits is stale exactly as when the post registered — otherwise it
   would write the removal ledger and the delivery would refuse the re-admitted device for good. The
   peek is unauthenticated, but it can only apply a registration a realm device's verified post
   queued, and only for the hash's holder.
6. **One admission per pin; "consumed" is delivery only for our own material** *(2026-10-28)*. The
   host mints the admission (sealed blob + delegation + the joiner's fresh A33 capability) once per
   pinned request and reuses it for every approve of that pin in the session, and reads a `409
   pairing-response-consumed` as delivered only when every earlier post under the session's hash
   was that pin's. Before, an approve whose retry met an earlier approve's ack recorded on the
   `Device` row an A33 capability the joiner never received, so a key-scoped revocation (F0/A′)
   would have named the wrong capability. Delegated (A33-only) admitters now retry a failed post
   like A1-holders (without the genesis re-bootstrap they cannot do).
⚠ **EPC (checked, open question in the F7 audit §10):** no join-flow secret feeds
`deriveEpcRendezvousSessionId`. The EPC address is HKDF'd from a separate 128-bit secret minted by
`DefaultEpcPairingHost` and carried only in the `tenshu://epc/pair#…` fragment, which never reaches
the relay; so the relay could not compute EPC session ids before this change either, and still
cannot.
Pinned by `PairingRendezvousTest` (real AEAD: opacity, binding, padding), `PairingRequestValidationTest`,
`PairingResponseInboxTest`, `PairingResponseMasterDelegationTest`, `HubOfferRoutingTest`, and
`PairingSystemTest.theRelayNeverSeesTheJoinSecretOrTheClearDeviceName` (a wire spy over the whole
flow plus the stored rows).
Residual risk: **Low.** The relay still sees, per session, an unlinkable random hash, the joiner's
`deviceId` and public keys, which 64-byte bucket the name falls in, timing and IP. ⚠ A party that
**holds the secret** (a QR observer, T-P-01) can read and forge the sealed name; forging it changes
the SAS (T-P-02), so it is caught by the same comparison as before. ⚠ Pre-release, in place: **no
`RELAY_PROTOCOL_VERSION` bump**, so relay and clients move together.

**T-P-17. The relay tracks one hub across its re-arms.** *(F7, accepted residual; hash
domain-separated 2026-10-28)*
Actors: AD4, AD5. Assets: A6.
A hub's printed secret is long-lived by design (T-P-09), so the key of every
`/sync/pairing/hub-offer` it posts is a **stable identifier**: the relay can link every arm of one
hub across its lifetime, with the IPs and times it armed from, and the moment it was consumed. F7
sealed the hub's *name* (T-P-16), so the label text is no longer relay-visible; the linkability is
untouched.
The key was a bare `SHA-256(printedSecret)` — the one rendezvous hash on the platform without a
domain label, so it could equal another context's SHA-256 of the same bytes. It is now
`hex(SHA-256("tenshu/pairing/hub/rendezvous/v1" || 0x00 || printedSecret))`
(`PairingRendezvous.hubOfferHash`), the join hash's construction under its own label (T-P-16).
That is hygiene, **not** a linkability fix: the derivation is still a function of the label alone.
Also hygiene, same day: the phone's fetch carried that stable key in a **query string**
(`GET /sync/pairing/hub-offer?hash=`). Queries were already logged nowhere (relay route templates,
Caddy drops the query), but a stable identifier has no business in a URI that any future proxy,
CDN or debug log could record, so the fetch is now `POST /sync/pairing/hub-offer/fetch` with the key
in the JSON body and the `GET` is removed (the `/response/peek` precedent, T-P-16 item 3).
The label carries the **secret**, so printed labels keep working; hub and phone derive the hash
independently and must run builds from the same side of the change (pre-release, in place — no
`RELAY_PROTOCOL_VERSION` bump; the relay treats the key as opaque and needs no change).
Defense: none in the protocol — a printed label cannot rotate, and a rendezvous the phone can find
from the label alone must be derivable from the label alone. `--rotate` re-provisioning gives the hub
a new identifier (and a new label). The session-scoped return leg `SHA-256(secret || ephemeralPub)`
is already unlinkable across arms.
Residual risk: **Accepted.** Bounded to *one hub's arming history*; the hash names no realm and no
user until the hub joins one, at which point the relay learns that via the hub's registration.

**T-P-18. An anonymous caller parks megabytes in the relay's heap through the hub offer.** *(found
and fixed 2026-11-25)*
Actors: anyone at all; no label, QR or credential is needed. Assets: availability (the one relay
process, and through it every realm on it). Invariants: I6.
`POST /sync/pairing/hub-offer` is credential-less by necessity (T-P-09) and its offers live in the
relay's memory. T-P-15 called them bounded by a TTL and a one-entry-per-key shape. Neither bounded
anything: the key was any string the caller chose, so "one per key" was one per request; the TTL was
enforced only on fetch, so an entry sat in the heap until the hourly sweep; and of the five fields
only the sealed name had a size cap. The relay verifies neither the key nor the signature, so it
never noticed that an "X25519 key" was 90 MB long. A few dozen requests exhausted the heap.
Defense, on the relay:
1. **Every field at its exact shape.** `pairingSecretHash` is 64 lower-case hex, `deviceId` is
   inside the id alphabet, `ephemeralPublicKey` is exactly 32 bytes and `signature` exactly 64. The
   relay still verifies nothing; it only knows how long each thing is.
2. **A cap on live offers** (`MAX_LIVE_HUB_OFFERS`, 4 096, about 5 MiB in all). Past it a new key
   is refused with `503`; a key already held always re-arms, so a full store cannot lock a label
   out of its own entry. Expired entries are dropped before a refusal, so a flood that has stopped
   does not hold hubs out until the next sweep.
3. **The request body itself is bounded** before it is parsed (T-R-15). Shapes and cap are pinned by
   `HubOfferRoutingTest` (a refused post stores nothing; the cap; re-arm at the cap).
4. **The per-IP budget of `/sync/pairing/request`** (`PAIRING_REQUEST_RATE_LIMIT_PER_HOUR`, default
   120, one budget for both routes), because the cap is only as strong as the number of posts one
   address can make inside a TTL.
Pinned also by `PairingRequestAbuseBoundsTest` (the shared budget).
Residual risk: **Low.** ⚠ The cap trades one failure for another, and cheaply: a sender who keeps
4 096 live offers posted (about ten posts a second, sustained) denies hub *arming* to everyone for
as long as they keep posting. With the default budget that takes a few hundred IPv4 addresses or
IPv6 /64s. (⚠ *Amended 2026-12-09:* the limiter used to key on the full address, so a single /64
got past it; it now keys per /64, T-R-16 (c).) Nothing else on the relay is affected, and a hub
retries by itself. ⚠ No `RELAY_PROTOCOL_VERSION` bump: a conforming hub
already sends exactly these shapes.

**T-P-19. The pairing code is copied to the clipboard.** *(2026-11-28, copyable code beside the QR)*
Actors: AD3 (same-user malware or another app reading the clipboard), AD1 (a clipboard history
on an unattended device), AD5-adjacent (macOS Universal Clipboard carries a copy to the user's
other Apple devices). Assets: A8 only.
Every surface that shows a pairing QR also shows the same URI as text with a Copy button: desktop
and Android Control (join and offer), the apex's offer screen and its "pair a new device" dialog.
It exists for a new device that cannot scan the screen, above all a browser on the same computer as
desktop Control. The text is the QR's own payload, so it adds no secret; what it adds is a channel
the QR never had: the clipboard, readable by other apps, kept by clipboard managers, and synced by
Universal Clipboard.
Defense: the same as T-P-01, because a clipboard reader learns exactly what a QR photographer does.
The code is single-use with the 5-minute TTL, and neither direction admits anyone without the SAS
comparison and an approval on an existing device (a `join` code lets a reader *ask*; an `offer`
code yields no decryption capability, the T-P-08 DoS at most). Per T-C-06 a copy is wiped after
60 s, or at once when the pairing screen goes away. Control wipes only while the clipboard still
holds the code, so a later copy of the user's is untouched; Android reads `null` from the
background and leaves it, where the OS's own clipboard expiry applies. The apex cannot read the
clipboard without a permission prompt, so it writes an empty string unconditionally, as the
recovery-phrase copy already does. Pinned by `PairingCodeFieldTest` and `PairingCodeText.test.tsx`.
Residual risk: **Low**, the T-P-01 residual. ⚠ A clipboard manager's history keeps the code past
the wipe; that copy expires with the session and is useless once pairing completes.

### 8.2 Relay transport

**T-T-01. Passive logging of all relay traffic.**
Actors: AD4, AD5.
Defense: All payloads carrying user data are encrypted end-to-end under keys the relay does not
hold. Metadata (A6) is exposed; see T-T-07.
*Our own logs* (relay-metadata-minimisation F4, 2026-10): several relay routes carry a
**capability** in a path segment — share id, grant-mailbox address, EPC session id, invite id,
content ref — and a leaked or subpoenaed log would hand each one over. The relay's call log and
error lines name the matched **route template** (`/share/{shareId}`), never the path; Ktor's own
engine failure line is masked to `<path>` by the logback pattern; and the Caddy access and error
logs rewrite the same segments before writing, with a backstop for any 20+-character segment
(`CaddyLogFilterTest` checks every real route against them). Secrets and query strings were
already never logged. Policy and the route list: [`server-logging.md`](../how-to/server-logging.md).
⚠ Not covered: a library's exception message or stack trace that quotes a path.
Residual risk: **Low** for confidentiality of A5. **Accepted** for metadata.

**T-T-02. Relay injects or modifies blocks.**
Actors: AD5. Invariants: I2, I3.
Defense: Every block is signed by its author device's signing key (A4). Modification by the relay
produces an invalid signature. Receiving devices reject blocks that do not verify against a
currently-trusted signer.
Residual risk: **Low.**

*Amendment (relay-metadata-minimisation.md D13 item 1 / finding Fx, 2026-10-26: corrects the
Defense above to match the code).* ⚠⚠ **There is no block signature.** Neither `SyncBlock` nor
`DeleteBlock` has a signature or MAC field, and ingest verifies none
(`SyncProcessor.processSyncBlock` / `processDeleteBlock`). What actually holds:
- **A `SyncBlock`'s payload** is AEAD under the realm key (`SyncCryptoManager.decrypt(cipher, key)`).
  The relay holds no realm key, so it **cannot forge or modify a payload**: a tampered ciphertext
  fails to decrypt and is dropped. That part of the Defense holds, through AEAD, not a signature.
- ⚠ **The envelope fields are not bound to the payload.** The AEAD takes no associated data, so
  `hlc`, `targetEntityIdHash` and `blockId` sit outside its protection. The merge orders by the
  envelope's `block.hlc` (`resolveConflictAndSave`). [I] So an active relay can re-stamp a genuine
  ciphertext with a later HLC, or replay an old one with a fresh HLC, and roll an entity back to
  any value it has ever held. It cannot invent a value. Not yet confirmed by a test.
- ⚠⚠ **A `DeleteBlock` has no ciphertext at all**, so nothing about it is protected. An active
  relay can mint a tombstone for any entity whose keyed wire id it has stored (it has them all),
  with any HLC. `processDeleteBlock` applies one after HLC checks alone. [I] With an HLC above the
  entity's last write it deletes the entity on every device, as if the user had; content reclaim
  can then free the bytes. That is durable data loss, not a withheld or stale view. (A recreate is
  not shadowed for long: ingest first `observe()`s the HLC, pulling each device's clock past it.)
- ⚠ **No bound on a received HLC.** `HybridLogicalClockManager.update` takes
  `max(local, remote, now)` with no drift limit, and every ingest calls it before any check. [I] So
  one block or tombstone stamped far in the future, from the relay or any realm device, drags every
  device's clock there for good, and everything time-based that reads HLC physical time inherits the
  skew.
Residual risk: **High** for integrity of deletes, against an active AD5. **Medium** for rollback
of `SyncBlock`s. **Low** for forging or modifying payload content. The confidentiality story (I1)
is unaffected. Tracked as finding Fx in
[`relay-metadata-minimisation.md`](../proposals/relay-metadata-minimisation.md) (§5, D4, D13
item 6). The fix is tombstone authentication (a MAC or sealed body under a realm key) plus binding
the envelope fields into the AEAD as associated data. Both are envelope reshapes that need a
`RELAY_PROTOCOL_VERSION` review, and are cheapest before the first public release.

*Amendment (envelope authentication, [`sync-envelope-authentication.md`](../proposals/sync-envelope-authentication.md),
2026-10-27, part of the relay-protocol-1 release baseline).* Both gaps above are closed:
- **Tombstones are authenticated.** A `DeleteBlock` carries `authTag = HMAC-SHA256(K_tomb,
  canonical(ownerId, blockId, hlc, targetEntityIdHash, targetEntityType, revokedDeviceId))`, with
  `K_tomb` an HKDF child of the realm identity key the relay does not hold. Ingest verifies it as the
  **first** step of `processDeleteBlock` — before the HLC is observed and before the tombstone is
  recorded — and drops a tombstone that fails, so a forgery deletes nothing, moves no clock and no
  realm epoch. The relay still reads every field in the clear (it needs the Device bit,
  `revokedDeviceId` and `hlc`), but can no longer mint or alter one.
- **A `SyncBlock`'s envelope is bound.** Its payload is sealed with `SHA-256(canonical(ownerId,
  blockId, hlc, targetEntityIdHash))` as associated data, so a re-stamped or re-targeted ciphertext
  fails to open, and the HLC is observed only after a successful open.
- ⚠ What remains: an AD5 relay can still **destroy or withhold** (T-T-04, availability), and can
  still **replay a genuine envelope verbatim** — harmless by construction, since ingest is
  idempotent and order-independent. Any holder of the realm key can author a valid tombstone or
  block (T-K-01 / T-K-05). The unbounded received-HLC update above is a separate fix (a drift bound),
  but its relay-forged trigger is gone: only an authenticated envelope reaches `observe`.
Residual risk: **Low** for integrity of deletes and for `SyncBlock` rollback against an active AD5
(down from High / Medium). **Low** for payload forgery (unchanged).

*Amendment (own-echo rollback, 2026-11-14: corrects the "harmless by construction" claim above).*
⚠⚠ **A verbatim replay was not harmless for a last-writer-wins row, against this device's own
newer write.** `resolveConflictAndSave` measured "newer" against `SyncMetadata` alone, the last
*ingested* write. A local write updates no `SyncMetadata`, so any genuine block the device had
itself pushed earlier read as newer than the device's later local write. Two consequences:
- **Benign:** the relay echoes a device's own blocks back, unfiltered by design so that a wiped
  store can rehydrate. A late echo of an older own write walked the row back until the newer
  block's echo arrived (`ContactHandshakeSystemTest`'s `COMPLETED` read back as `REDEEMED`).
- **Adversarial:** [I] an AD5 relay could re-serve an older own block *after* the device had
  pulled the newer one. The row rolled back, and nothing re-delivered the newer block, so the
  rollback held until the user next wrote the row. Integrity of LWW state, not confidentiality.
  The relay still cannot invent a value, only bring back one the row held before.

Fixed: for every strategy except Merge, ingest compares against the later of `SyncMetadata` and
`LocalWriteMetadata`. The emit path stamps `LocalWriteMetadata` with the HLC it put on the block or
lane delta (`TombstoneRegistry.recordEmittedWrite`), so no own block, replayed or echoed, is ever
newer than the device's last write of the row. Pinned by `SyncProcessorOwnEchoTest`. Relay
exposure is unchanged (House Rule #1 preserved), and no envelope, wire shape or
`RELAY_PROTOCOL_VERSION` changes: this is client-side merge order only. ⚠ Merge-strategy rows keep
the ingest-only basis, so an older peer change is still merged in. A replayed older own block of
a Merge row is merged rather than refused, as before: set membership is governed by tombstones and
`purgeDeadMembers`, not by this comparison. ⚠ A wiped device has no `LocalWriteMetadata`, so a
relay replaying a wiped device's own history is indistinguishable from rehydration. That is
unchanged and is T-T-04's (availability and forked view), not this one's.
Residual risk: **Low** for rollback of a device's own LWW writes (it was an unrecorded
**Medium**). The rest of this threat is unchanged.

*Amendment (older Merge blocks, 2026-11-29).* The paragraph above said an older block of a Merge
row "is merged rather than refused". That was true only of a block older than the device's last
*local* write. A block not newer than the last *ingested* one was dropped whole, so the order in
which blocks reached a device, which the relay chooses, decided whether a Merge row converged.
Now, for a merger that declares `SemanticMerger.mergesOlderStates` (today `MailMessageMerger` and
`RealmSchemaEpochMerger`), such a block is merged into the stored row; for every other merger it
is still dropped (`docs/sync/design.md` §4.2). What this changes for an AD5 relay:
- **Replaying or re-ordering genuine blocks of those two types cannot change the final row.** The
  declared merge is a join, so the row is the same for any order and any repetition, and a
  verbatim replay of a block already merged changes nothing and writes nothing. A replay cannot
  roll a register back: the join never prefers the incoming side.
- **What a relay replaying old blocks of those types can now cause is work, not state.** Each
  replayed block older than the mark costs the device a row read, one merge and one comparison
  against the store; before, it was dropped after the HLC comparison. No write follows, because an
  old state can never win a register and the row is saved only if the save would change it. That
  is T-T-04's availability cost, bounded by what the relay can make a device pull.
- **A device on a build without this rule still drops such a block**, so a fleet of mixed builds
  can still disagree about a row, by the order the relay served its blocks in, until the row is
  next written. That is the exposure every device had before, not a new one.
- **A block from before a row's deletion is still refused.** The tombstone gate and the container
  gate run before the comparison (`SyncProcessorMergeOlderBlockTest`).
- **Nothing new is emitted.** The merged row is an ingest write and is never sent on, so an
  attacker gains no amplification, and `SyncMetadata` is not moved by the merge.
- **A false declaration is the new risk, and it is a correctness one.** A merger that claims the
  flag while preferring `incoming` for some field lets any old genuine block, replayed by the
  relay or simply arriving late, put an old value back. The relay still cannot invent a value.
  The flag is off by default and its KDoc states what disqualifies a merger.
No envelope, wire or stored shape changes, the relay sees nothing new (House Rule #1), and
`RELAY_PROTOCOL_VERSION` is untouched. Residual risk unchanged: **Low**.

**T-T-03. Relay impersonates a device.**
Actors: AD5. Invariants: I3.
Relay constructs blocks and claims they came from Device X.
Defense: Same as T-T-02. The relay does not hold any device's private signing key.
Residual risk: **Low.**

*Amendment (Fx, 2026-10-26).* The Defense holds for `SyncBlock` payloads, but for a different
reason: the relay holds no **realm key**, so it cannot produce a payload that decrypts. It does not
hold for tombstones, which the relay can mint outright (T-T-02 amendment). ⚠ Device attribution
is weaker than "signed by Device X" implies. Nothing on the wire binds a block to its author: the
envelope's `hlc.deviceId` is unauthenticated, and any holder of the realm key, i.e. any admitted
device, can author a block that names another device. Residual: **Low** for payload
impersonation by the relay; **High** for tombstones (as T-T-02).

*Amendment (envelope authentication, 2026-10-27).* Tombstones now carry a realm-key MAC and block
envelopes are bound (T-T-02 amendment), so the relay can impersonate **neither**. ⚠ Attribution is
unchanged: the MAC and the binding prove *realm-key holder*, not *which device* — `hlc.deviceId` is
now authenticated against the relay but still chosen by whichever admitted device wrote it.
Residual: **Low** for both payloads and tombstones against the relay.

**T-T-04. Relay withholds blocks (silent censorship / forked view).**
Actors: AD5. Invariants: I6.
Relay serves device A a view that omits blocks from device B.
Defense: HLCs are monotonic and total-ordered within a realm; devices periodically exchange
(signed) HLC tips through the relay and compare. A relay serving a forked view causes the
tips to disagree, which is detectable. **HLC-tip piggyback on `POST /sync/changes` landed
2026-05-05** ([`sync-backend-relay-plan.md`](../proposals/sync-backend-relay-plan.md) §5.1):
client-side `HlcDivergenceTracker` verifies each peer tip's signature against the peer's
`Device.publicKey` and emits `DivergenceWarning.Regression` when a peer tip's HLC goes
backward (the "forked view" tell). Surfaced via `SyncManager.divergenceWarning: StateFlow`,
and rendered by the desktop tray as `SyncStateCode.DIVERGENCE`.

⚠⚠ **The tip is a property of the device's *store*, not of the process that publishes it**
([`sync-hlc-tip-device-identity.md`](../proposals/sync-hlc-tip-device-identity.md), TC-2). It was
built from `HLCManager.current()` — a per-process, zero-initialised clock — while the relay keeps
one slot per `(ownerId, deviceId)` and overwrites it unconditionally. A device running several
runtimes under one deviceId (iOS route-1's per-app runtimes; two web tabs of one origin) therefore
published a non-monotone sequence into that slot, and *this detector read its own architecture as
the attack*. Confirmed live 2026-08-28: a 16-minute backward tip from an iPhone with sync fully
healthy. The tip is now merged through a durable `HlcWatermarkStore` co-located with the store it
describes, so a device's published position is monotone across its runtimes and survives a restart.

⚠ **A watermark must never be shared more widely than the store it describes.** An over-wide one
makes a device claim it observed HLCs its store never saw, which is a *forgery of the ack* T-T-08
depends on. This is why the implementation keys off the object store's own location resolution
rather than off `SecureStorageDelegate`, whose sharing differs per platform. On an iOS build with
no App-Group container the first-party apps share a deviceId but **not** a store; the per-app
watermark shipped there is narrower than the identity and therefore honest, at the cost of leaving
the false positive in place until TC-2b.

**False-positive cost is a security cost.** A detector that fires on ordinary multi-app use trains
users to dismiss it, so the residual risk below is about detection that is *believed*, not merely
present.
Residual risk: **Low** with detection in place and the multi-runtime false positive removed.

**T-T-05. Relay reorders blocks to cause causal anomalies.**
Actors: AD5. Invariants: I2.
Defense: HLCs carry physical time + logical counter + device ID. Out-of-order delivery is handled by
the client's merge logic; ordering attacks cannot change the final merged state because merge is
commutative under HLC. Ordering attacks can only change *perceived* intermediate states.
⚠ *Corrected 2026-11-29:* that holds for last-writer-wins rows, and for `ConflictStrategy.Merge`
rows whose merger declares `mergesOlderStates` (T-T-02's last amendment). For the other Merge
types a block that arrives after a newer one for the same row is dropped whole, so delivery order
can decide whether a change that only the older block carried is applied. That is a loss of one
device's merge input, never a forged or rolled-back value, and the next write of the row by a
device that holds the change repairs it.
Residual risk: **Low.**

**T-T-06. Session token theft.**
Actors: AD1–AD5. Assets: A7. Invariants: none (A7 is not load-bearing).
A stolen session token lets an attacker post blocks to the relay, but not decrypt them or sign as a
legitimate device. The worst they can do is fill storage quotas.
Defense: Session tokens are bound to a device signing key at issuance; the relay accepts posted
blocks only when signed by a device currently registered under that session. Stolen tokens without a
stolen signing key are useless.
Residual risk: **Low.**

**T-T-07. Metadata analysis.**
Actors: AD4, AD5.
What leaks: who syncs with whom, when, how often, block sizes, device counts. Per
[`design.md`](design.md) §2.2 + [ADR 0007](../adr/0007-sync-device-management.md),
device names are no longer relay-visible (they live inside encrypted `Device` entity blocks) —
and since F7 not on the pairing path either (T-P-16).
Timing correlation can still reveal editing patterns.
Defense: Partial. Block-size padding to fixed buckets can reduce content-size
inference; timing is harder (cover traffic is an option but expensive). See §10.
Residual risk: **Accepted, documented.** Full metadata privacy is not a v1 goal.

*Amendment (`relay-metadata-minimisation.md` F10 / D8, 2026-10-28): what "block sizes" means, in
numbers — and that nothing is padded.* The "padding to fixed buckets" above is a **possible**
defence, not a built one: no ordered-plane or content-plane ciphertext is padded today (the only
padded seal in the sync stack is the Mode-A share descriptor's `sealedMeta`, §8.10). Concretely, the
relay learns:
- **Ordered plane.** A `SyncBlock`'s ciphertext length is its sealed plaintext
  (`BlockPayloadEnvelope`: version stamp + payload composite, `services/sync/sync-service-common/.../BlockPayloadEnvelope.kt:14`)
  plus a 24-byte nonce and a 16-byte tag (`AeadBackend.kt`) and the length-framed envelope AAD
  (`EnvelopeAuth.sealSyncBlock`), whose fields the relay already holds. So the relay can subtract the
  overhead exactly and sees the size of every row write, which separates, say, a thumbnail-bearing
  row from a preference toggle.
- **Content plane.** Plaintext is cut on a fixed **2 MiB** stride (`FileContentChunkSizeBytes`,
  `platform/core-common/.../WholeFileHash.kt:37`). Every chunk but the last carries exactly 2 MiB, and each
  chunk's ciphertext is that plaintext plus a fixed overhead (nonce + tag, plus the length-framed
  `fileChunkAad` that `encryptWithAad` seals *inside* the ciphertext). The relay stores each chunk's
  length (`content_blob.byte_len`) and knows which refs make up one content (`content_ref`), so the
  chunk count gives the size in 2 MiB steps and the last chunk's length gives it **modulo 2 MiB** —
  the file's exact size, to within a few bytes of AAD framing. A file under 2 MiB is one chunk and
  shows its size directly.
- **Shares (Mode A).** Same arithmetic on the share plane's own 2 MiB stride
  (`ShareLinkImplementation.SHARE_CHUNK_SIZE`): `chunkCount` × 2 MiB bounds the size and the last
  chunk's length completes it (§8.10's F3 residual (a)).

**Decision (D8): accepted explicitly, padding deferred** (`relay-metadata-minimisation.md` Phase 7).
If it is built, it goes **inside the AEAD**, as a pad within the sync-owned `BlockPayloadEnvelope` (and
the chunk plaintext), so the relay changes nothing; rolled out reader-first (readers tolerate a pad,
then writers pad, gated on the owning sync service's version). ⚠⚠ It is **never** a
`TENSHU_STORAGE_FORMAT_VERSION` bump — that constant is `:core`'s alone and a bump wipes every local
store (AGENTS.md House Rule 9). The cost is storage overhead on every write. Residual unchanged:
**Accepted, documented**, now with the numbers above rather than the generic "block sizes".

**T-T-08. Relay drops or delays a tombstone.**
Actors: AD5. Invariants: I4, I6.
A hostile relay drops or delays a `DeleteBlock` so target devices keep the deleted
data alive longer than the user intended.
Defense: HLC-tip piggyback (see §11.3, [
`docs/proposals/sync-backend-relay-plan.md`](../proposals/sync-backend-relay-plan.md)
§5.1). A device that has observed HLCs past the tombstone's HLC, but not the
tombstone itself, fires a consistency-warning. Cross-references T-T-04.

⚠ The same tip is the relay's GC quorum input (`MailboxStore.acknowledgementSet` requires
`tip.physicalTime >= tombstone.hlc.physicalTime` for **every** realm device), and until TC-2 it was
process-scoped: a restart published `(0,0)` and reset this device's quorum position, while an
idle-but-online client — one that neither pulls nor writes — never advanced its clock at all and
could hold GC for the realm indefinitely. The watermark is durable, so the ack position now
survives a restart. Note the failure direction: a *deflated* tip stalls GC (safe, wasteful), an
*inflated* one drops bodies a device never applied (unsafe) — which is why the watermark is only
ever raised by what a store has actually observed, and never floored at wall-clock now.
*Amendment (iOS shared replica, [`ios-shared-store-sqlite.md`](../proposals/ios-shared-store-sqlite.md)
§8, S0b-4, 2026-11-01; B.22, 2026-11-05):* on iOS the durable watermark is still the shared
container's `sync-hlc/` file beside the replica (TC-2b), also over the SQLite store: the design's
identity-bound copy in the database (§5.4 there) is **not built**, and this amendment claims nothing
of it. **The launch reset keeps the watermark's invariant:** when a phone still holds the shared
file store, the old `objects/` and its `sync-hlc/` are removed **together**, the watermark renamed
aside first and the store last, so a kill at any step leaves the store (which the next launch
resets again) and never the old watermark beside no store; a lone `sync-hlc/` is the SQLite store's
own and is never touched. So the new store never sits beside a watermark it did not observe. Since
B.22 `sync-hlc/` is also **excluded from backup** (T-C-04), so a restore cannot put back a watermark
above what a re-pulling store has applied. Residual (1), **the initial reset:** the new store's
watermark starts empty, so the device's first tip from it
can sit below its relay slot and peers show a temporary `DIVERGENCE` (the T-T-04 tell) for that
device, once, until its first local write or the reset's re-pull carries the tip past the old
value; the tracker then clears itself. Accepted deliberately: carrying the old value could raise a
slot with a value the new store never observed. Residual (2) of TC-2b (a wiped store beside a
watermark that was not reset over-states, until it has re-pulled, what it has applied) is **closed
on every platform** since B.22.6 (430), 2026-11-05: the scheduler neither reads nor raises the
durable watermark until the store has pulled its realm's history (first pull finished and no
backward walk mid-way), so the signed tip until then is the process's own clock. That also covers a
`sync-hlc/` an older-build process made again beside a reset store. Once the history is pulled the
store has applied every tombstone the relay holds, so no stamp in the file can over-state it.
⚠ **The cost, for the whole first pull or re-pull:** the tip is each process's own clock. It can
step backwards against tips already sent, and on iOS every route-1 app writes its own unrelated
clock into the one slot (the TC-2b sawtooth). So peers show the device as `DIVERGENCE` (T-T-04) for
that whole period, not once, and the relay's tombstone-GC quorum stalls on it. Accepted over
publishing a stamp the store never observed. A backward-walk floor counts as pending only while the
device still walks it (a floor left by a relay that lost the merged lane does not hold the watermark
for ever), and the gate is logged once per process (B.22.7). §5.4's identity-bound watermark would still make it strict by construction, and owes its
own amendment.
Residual risk: **Low** with HLC piggyback in place; **Medium** without it.

**T-T-09. The unauthenticated health endpoint is abused as an oracle or an amplifier.**
Actors: AD1, AD4. Surfaces: 19.
`GET /health` is reachable without credentials (a monitor holds no device JWT), and on the relay it
performs a filesystem **write**. Two distinct worries, with different answers.

*Disclosure.* The body is a fixed `status` plus a `durable` flag — no free-space figure, no path, no
exception text, no version. It carries **no user data and no metadata about any owner** (A6 is not
touched: the response is identical whoever asks and whichever realms exist). The only fact leaked is
whether the deployment is durable, which is a property of the operator's config, not of any user —
and an operator running a production relay with `durable:false` has a much larger problem than its
disclosure (registrations are wiped on restart).

*Amplification.* Each relay probe is one 1-byte create + unlink under the blob root, with a
per-request unique name, so it neither accumulates nor collides. That is cheaper than most
authenticated routes and comparable to `GET /`, which is equally unauthenticated — an attacker who
wants to burn relay I/O has strictly better options. ⚠ It is nonetheless **not rate-limited**, unlike
the unauthenticated realm bootstrap (`GENESIS_RATE_LIMIT_PER_HOUR`), because that route *creates
durable state* and this one provably does not. If the health probe ever grows a more expensive check
— free-space stats, a DB round-trip, anything that takes a lock — that reasoning expires and it owes
a limiter.
Residual risk: **Low.**

### 8.3 Relay storage

**T-R-01. Relay reads all stored user data.**
Actors: AD5. Invariants: I1.
Defense: E2EE. Stored blocks are ciphertext. See §8.2 T-T-01.
Residual risk: **Low.**

**T-R-02. Relay reads stored device records.**
Actors: AD5. Assets: A6.
The relay's device registry (`KnownDevicesStore`) carries `deviceId`, the Ed25519 signing public
key and the admission stamp. This is leakage by design (the relay verifies device JWTs against it)
and the relay necessarily sees it.
⚠ *Amended 2026-10-28 (F7), resolving the contradiction with A6:* this entry used to list the
**device name** among the relay-visible fields. The registry never stored one — the name lives in
the encrypted `Device` entity block (A6) — but the pairing path *did* carry it in clear (the join
request and the hub offer), so in practice the relay saw every joining device's name once. Since
F7 it travels sealed on both paths (T-P-16), and **no relay route, row or log holds a clear device
name**. A6 is the statement that holds.
Residual risk: **Accepted.** Documented as part of metadata exposure.

**T-R-03. Relay modifies stored blocks in place.**
Actors: AD5. Invariants: I2.
Defense: Signature verification on read. Tampering produces an invalid signature.
Residual risk: **Low.**

**T-R-04. Relay deletes blocks.**
Actors: AD5. Invariants: I6, affects availability.
Defense: Every device keeps its own copy of blocks it has authored, indexed by HLC. On any sync
cycle, a device can detect that its own historical blocks are missing from the relay's view and
either re-upload or alert the user.
Residual risk: **Low** once self-check is implemented; otherwise **Medium**.

**T-R-05. Relay reads the encrypted recovery-code backup.**
Actors: AD5. Assets: A9.
Stored blob is encrypted under a key derived from a 24-word mnemonic (256 bits; §11.2).
Defense: Mnemonic entropy of 256 bits; KDF tuned for offline brute-force resistance (Argon2id
with parameters sized so that a single guess takes ~1 second on a high-end GPU).
Residual risk: **Low** against AD1–AD5. 256-bit entropy is well outside any feasible brute-force
envelope even under decade-plus adversarial horizons and anticipated compute growth; the
remaining risk is KDF-parameter drift, revisited annually per §12.

**T-R-06. Legal compulsion of the relay operator.**
Actors: AD4 acting through AD5. Invariants: I1, I6.
Relay operator is compelled to hand over all stored data and to serve specific users modified
responses.
Defense: I1 still holds — they hand over ciphertext. I6 can be defeated for a targeted user (the
relay serves them a manipulated view). Consistency checks (§8.2 T-T-04) allow the targeted user to
detect this if they sync with a device that sees a non-manipulated view.
Residual risk: **Medium** for targeted users; **Low** for bulk data.

**T-R-07. Relay tags users for targeted downgrade.**
Actors: AD5.
Relay serves a targeted user a different app binary (if the relay is also the update channel) or
different responses than other users.
Defense: Out of the relay's scope — binary distribution goes through App Store / signed installers (
TA4). A compromised relay cannot downgrade a client to a vulnerable version.
Residual risk: **Low** given TA4; if TA4 is violated (e.g. side-loaded app using the relay as an
update channel), this threat becomes severe.

**T-R-08. Property-ID exposure to relay (closed).**
Actors: AD5. Invariants: I1 (E2EE), I6 (relay never learns user-data semantics).
Earlier versions of the wire schema carried `SyncBlock.targetPropertyId` as a plaintext string
(e.g. `"tenshu/file/file/data"`, `"tenshu/file/file/preview"`) so the relay could index property
blocks for OnDemand fetch. The relay could enumerate the schema vocabulary every user's blocks
referenced, allowing per-user profiling by which property kinds appeared
("this user has files-with-bytes, previews, device profiles, notifications").
Defense: `targetPropertyId` removed from `SyncBlock`'s wire schema. The property identity now
lives inside the encrypted payload as `DataBlockPayload.propertyId`, recoverable only after
client-side decryption. The relay's `fetchProperty(entityHash, propertyId)` API became
`fetchEntityBlocks(entityHash)`: returns every block scoped to an entity, the client filters
locally. Relay-visible wire metadata is now `(blockId, ownerId, hlc, encryptedPayload, targetEntityIdHash?)`.
Residual risk: **Low.** The relay still sees opaque `targetEntityIdHash`es — same opaque-hash
shape that already scoped entity-level fetches.

*Amendment (sync-entity-identity.md EI-1, 2026-09-11): "opaque" was false for most types, and is
now true.* The hash was `"${type}_${key}".hashCode()` — 32-bit, unsalted, over **plaintext**. For
the nine `path`-keyed sources and the five `preferenceId` ones the relay could compute it: a guessed
path hashed to a value it could test against any owner's blocks and tombstones. That is a
**confirmation-of-file oracle**, the exact shape the content plane rejected when it chose
ciphertext-hash refs (ADR 0017 D3). ⚠ It also collided. `n²/2³³` is the **expected number of colliding pairs**, not the probability —
0.024 at 14 208 rows, 0.29 at 50 000, 1.16 at 100 000 — so `P(at least one) = 1 − e^−λ` is
**2.3 %**, **25 %** and **69 %** respectively, against a 107 k-row replica in this repo.

⇒ The wire name is now `HMAC-SHA256(K_entity, identity)[0..16)`, where
`K_entity = HKDF(sharedVolumeKey, "tenshu/realm/entity-id/v1")`. What the relay still sees is
unchanged (A6): that *some* entity exists, when it changed, when it was deleted. What it can no
longer do is **confirm a guessed key**. ⭐ Per realm, so the same identity shared into another realm
is unlinkable at the relay — the denial ADR 0017 D5 already gives the content plane.

⚠ `K_entity` never leaves the client and is not stored; a revoked device keeps only the ids it
already learned, which reveal nothing it did not already hold. ⚠⚠ `RELAY_PROTOCOL_MIN_SUPPORTED_VERSION`
rises to 3 in the same change: a pre-EI-1 client addresses entities no post-EI-1 peer can match and
**neither side errors**, so the 426 is what converts silent divergence into a refusal.
*Amendment (sync-entity-identity.md EI-4, 2026-10-04 — co-lands with the code per House Rule 2).*
`DeleteBlock.targetEntityType` used to name the deleted entity's concrete type in the clear, stored in
`delete_block` and retained: per-type delete counts and cadence (labels, workouts, places,
`FileModification` trims) — the same vocabulary profiling this entry closed for `SyncBlock`. It is
now **one bit**: `Device.ID` for a device tombstone, the sentinel `tenshu/entity` for every other,
mapped at drain time (`TombstoneWireType`). Both relay readers only ever asked `== Device.ID`
(revocation, realm epoch) and still get the right answer; receivers resolve the target by its keyed
id, never by type. No shape change, no protocol move. A test pins that the sentinel equals no
registered schema id. ⚠ Forward-only in general (history keeps what it held); under CR-2 B6 it lands
before that track's relay reset, so the relay keeps no concrete-type history.

*Amendment (`fetch-entity-blocks`, 2026-10-04 — B3 wire spec §11.3).* ⚠ The "`fetchEntityBlocks(entityHash)`"
above was **false on the wire**: the client serialised the whole `DataId` — for a `File`, type plus
`keyValue = path`; for a shared-realm entity, the realm prefix too — and the relay hashed it itself with
the local `getDataIdHash()`. So every on-demand fetch and every `EntitlementRecovery` handed the relay a
**plaintext path or key**, and, since EI-1 stored blocks under keyed wire ids, the hash matched nothing.
The body is now the entity's EI-1 wire id, compared verbatim (no `RELAY_PROTOCOL_VERSION` move: CR-2's relay-protocol-4
hard cutover changes it in place). A body that is not a wire-id-shaped string, a serialised `DataId`
included, is refused with 400. What the relay learns per call is now what A6 already lists: *some*
entity, named by its keyed id, was read on demand.

Carve-out: the previously-existing distinction between "blocks pushed eagerly into the changes
feed" and "blocks fetched only on demand" relied on `targetPropertyId == null` as a sentinel.
With the field gone, `getChanges` now returns every block since the timestamp, including
OnDemand-marked property blocks (today none — no production schema pushes OnDemand bytes yet, so
the prior filter was dead code). When host-side OnDemand push lands (separate track), the
eager-vs-OnDemand distinction needs a different wire-level marker (likely a boolean flag or
separate bucket) — that marker leaks a single strategy bit per block, not the schema vocabulary.

*Amendment (`relay-metadata-minimisation.md` F9 / N4, 2026-10-28): the tuple above under-states
`hlc`.* `HybridLogicalClock` is `(physicalTime, logicalCounter, **deviceId**)`
(`platform/core/.../time/HybridLogicalClock.kt`), so every stored `SyncBlock` envelope **names the device
that authored it**, and every `DeleteBlock` the device that deleted — at rest, for the life of the
log, and in every backup. The relay-visible wire metadata is therefore
`(blockId, ownerId, hlc = (physicalTime, logicalCounter, authoring deviceId), encryptedPayload,
targetEntityIdHash?)`. The CR-2 registers carry it too (N4): `content_edge.stamp` and
`holder_watermark.stamp` are the HLC in `physical:counter:deviceId` form (`HlcStamp.encode`,
`platform/core-common/.../HybridLogicalClockUtil.kt`), as is the device registry's `admitted_hlc_device`. So
the relay holds a per-device write and delete history per entity.
**Decision: accepted for now.** What moving `deviceId` into the ciphertext would buy is narrower than
it looks: every push is already authenticated **per device** — the relay verifies the device JWT
against the key it looks up by `(iss = ownerId, sub = deviceId)` (`auth/JwtAuth.kt:113-121`) — so the
relay learns the authoring device of every write in flight regardless. The fix would reduce only the
*at-rest* and backup exposure (a later breach of the store, rather than a relay that logs as it
goes). And `deviceId` is load-bearing in the clear: it is the HLC's final tie-break (`compareHlc`,
equal physical time and counter order by `deviceId`), which the relay itself uses to order the edge
registers, and a tombstone has no ciphertext to move it into. That is why it was deliberately **not**
bundled with envelope authentication ([`sync-envelope-authentication.md`](../proposals/sync-envelope-authentication.md)
D-a). If done, it is a `SyncBlock` reshape and a `RELAY_PROTOCOL_VERSION` bump with dual decoding
(Phase 7). Residual: **Accepted, documented** (A6 "HLCs").

**T-R-09. File-content two-plane: manifest payload + content-plane chunks.**
Actors: AD5. Invariants: I1 (E2EE), I2 (integrity), I6 (relay learns no
user-data semantics). Assets: A5 (user data), A6 (metadata).
*Amendment scope — fully landed; design rationale in
[ADR 0017](../adr/0017-file-content-two-plane-channel.md), protocol
semantics in [`sync/design.md` §2.7](design.md#27-file-content-two-plane-channel);
each phase's amendment co-landed with its implementation per House
Rule #2.* The design splits multi-MB file-content property blocks into
two planes: a small **manifest** on the existing ordered metadata
drain, and immutable **chunk bodies** on a new content plane addressed
by opaque ref. (*Note, 2026-11-01:* chunk bodies are immutable
because their ref is the hash of their ciphertext; a ref that is not —
a manifest, a relation slice — is replaced in place by a re-`PUT` from
any admitted device of the realm, which is the capability the durable
store already granted. Owner scoping by the verified JWT is unchanged,
so no device can write into another realm's namespace.)
(*Amendment, 2026-11-22 — stored chunks are enforced immutable.* `PUT /sync/content/{ref}` hashes
the body. A body with `sha256(body) == ref` always lands, which also lets a correct upload repair a
corrupt or truncated blob. A body that does not match lands only if the ref holds nothing, or holds
bytes that do not hash to the ref themselves (a manifest or slice being re-sealed). If the stored
bytes do hash to the ref they are a real chunk (unless they start with a derived ref's public
hash-input prefix, `manifest:`, `snapshot:` or, since SL-3, `tenshu/share/manifest/v1`, which are never chunks: otherwise
one upload of `manifest:<contentId>` would freeze that address against every real manifest): the write gets a content-free `409
content_immutable` and the bytes, their index row and their liveness stay untouched. The decision
runs inside the store's write lock, so a wrong body cannot pass the check and then overwrite a chunk
that landed in between. House Rule #1 is unaffected: the relay already holds both the ref and the
ciphertext, and the hash reveals nothing about plaintext. **Still open, both limited to a device
already admitted to the realm and both detected client-side by AEAD:** (1) a manifest or slice
snapshot can still be replaced, because its ref is derived and the relay cannot distinguish a
hostile replacement from a re-seal; (2) a first upload with a wrong body under a not-yet-used chunk
ref is stored until the real chunk arrives, whose matching hash then replaces it. A blob already
corrupt at rest likewise has no protection until a correct upload repairs it.) P1 covered the *emitted shape* (below). P2 added a
scoped note (no new relay data shape ⇒ no new amendment). **P3 (the
relay-side content store + ref-counted GC, 2026-05-19) completes this
entry**: the two former P3 deferrals — (a) access-pattern exposure and
(b) content-plane GC — are now substantively analysed in the *P3
section* near the end of this entry, replacing the placeholder
"Deferred to P3" note. The substantive new line is **(a)
access-pattern exposure**, accepted as a documented v1 residual with a
noted future mitigation.

*⚠⚠ Selected successor — NOT yet an amendment (2026-09-17).* The reclamation protocol described
below is **superseded by a selected design** that is not yet built:
[`proposals/content-plane-refcount.md`](../proposals/content-plane-refcount.md)'s reference-handle
model. Four things in it change this entry's security contract, named here so a reader does not
take the text below as the intended end state: the holder-less **`describe` wire** is a new
relay-visible shape (`contentId` → refs + an opaque handle) that this entry's enumeration of the
content-plane wire does not cover; the handle table discloses a **per-content reference count**,
which is new relay knowledge (not a graph, but not nothing); and deletion authority moves from the
relay's **edge re-check** to the **client's word**, which changes who the integrity argument rests
on. **Fourth — added 2026-09-22 with §9.14's decision — the free protocol ACCEPTS a residual
permanent content loss.** Option 1 (a device progress quorum plus a lease fencing local merges)
prevents the ordinary case by vetoing the free, but it cannot *restore* bytes in the sliver where the
veto arrives after the relay's delete has committed **and** the deleting device never held the
plaintext locally. I2's integrity story therefore gains a state in which a merged row's content is
permanently **unavailable**, not merely unreachable — surfaced as a synced awaiting-restore marker
rather than as a dangling reference, so it is visible rather than silent.
⚠⚠⚠ **And the residual is NOT confined to that sliver — do not implement against this entry as if it
were.** §9.14 establishes a second, open-ended class: a **post-close late claim**. A sibling runtime
can meet a stale divergent move *after* this device's close acknowledgement has released the
retained plaintext, receive `already freed`, and raise its marker with nothing left to restore from
— and because bounding when a claim *originates* does not bound when it becomes **visible**, such a
claim can arrive after an arbitrary wait. No terminal event proves every claimant has resolved, and
§9.14 records that a further acknowledgement round would repeat the same race rather than end it.
⇒ read the accepted loss mode as **unbounded and post-close**, not as a bounded sliver. ⚠ An
implementation that follows the sliver framing would release retained plaintext at close and omit
handling for later claims, which is precisely the irrecoverable case.
⚠ The binding amendment co-lands with the implementation, per House Rule #2 and exactly as every
phase of this entry has — recording the supersession here is what stops the contract reading as
current in the meantime.
⚠⚠⚠ **Option 1 is itself SUPERSEDED (2026-09-26) by
[`content-plane-cr2-quorumless.md`](../proposals/content-plane-cr2-quorumless.md), unbuilt. ⭐ Candidate
B was CHOSEN on 2026-09-29 (§10 there): relay-authoritative references with a grace period T on the
relay's clock. Do not build the quorum, the merge-fencing lease, the synced awaiting-restore marker or
the retained plaintext this entry describes above, nor candidate A's machinery in that proposal (M2,
M3's client delete path, M5, W).** The contract, pending B's binding amendment at phases B3 and B5:
- **Protections:**
  - **G1:** a push carries `(property, contentId | none, HLC)` for every content-bearing property its
    delta touches. The relay commits the block and the edges in one transaction, as HLC-ordered LWW
    registers with a per-holder tombstone watermark. A reference therefore never reaches the log ahead of
    its edge.
    - **Cascades are ordered, and reaps complete them.** A tombstone removes its own and its listed
      descendants' edges in HLC order. `DeletedFolderSubtreeReaper` removes descendants regardless of
      HLC, so **every local reap pushes its own edge removal**, stamped with the reaper's local-delete
      HLC and applied in order. That covers a child updated after the folder's tombstone, one the deleter
      did not list, and a delayed write to a reaped child. It never erases a later legitimate recreate.
    - **Pre-B3 edges start unstamped**, and no tombstone removes an unstamped edge. A re-stamp pass on
      **one** device with complete-history coverage stamps the live ones before G2 is armed. Leftovers
      enter T, and a returning reference meets G3.
  - **G2:** only the relay frees. It frees content T after the last edge of that content goes (an
    observed transition from one edge to zero), measured on its own clock. The sweep's logical free and
    a push's commit are serialised per content, and physical deletion drains a durable queue, skipping
    any blob **PUT** after the free. Content that never had an edge is never freed.
  - **G3:** a push naming freed content is refused (`content_freed`). The only way out of that state is
    an atomic **revive** that verifies the complete, re-uploaded ref set.
- **Accepted loss, bounded by T on one clock:** a device that pushes a reference more than T after the
  content's last edge went, and holds no plaintext, loses the race. Its user is told the file was
  deleted on another device (P3). An uploader always holds the plaintext, so it re-uploads and revives
  instead.
- **Disclosure:**
  - Content-bearing deltas are pushed as standalone blocks, so batches stay opaque (option ii).
  - ⚠ That is **not** linkage-free. Each content-bearing push binds `(property, contentId)` to that
    block's visible write clock, where today's separate declare carries no HLC and is bound to no block.
    The increment over what the relay can already correlate by timing is small: standalone blocks expose
    target hash and `hlc_physical`, and declares expose `holder → contentId`.
  - ⚠ **The cascade list** binds a deleted subtree's membership to its tombstone. Today it is revealed
    only by the timing of later best-effort undeclare batches. The increment is small, but it is
    recorded here.
  - House Rule #1 holds throughout: the relay reads edge metadata only.
- **Deletion authority** moves from the clients' sweeps to the relay's own. Arming it is a deploy-time
  decision (phase B5, dry-run first).
- ⚠ The "unbounded and post-close" reading above belongs to option 1's retained-plaintext design. It
  does not carry over: nothing is retained for safety, so there is no close to be late for.
- The binding amendment for each mechanism co-lands with its phase (House Rule #2).
- ⚠ **Content-head addressing** (`content-plane-cr2-quorumless.md` §11) is recorded as an
  **unscheduled** design note, not a contract. If it is ever adopted, its amendment must assess:
  - **Generation churn:** the relay sees when a content is re-emitted, and how often.
  - **Root↔artifact grouping:** blobs keyed under `(rootContentId, artifactClass)` group a file's
    thumbnails and previews by **path**. The grouping itself is not new: `content_edge` already stores
    each rung's `content_id` under the same `(owner_id, holder_hash)` with its `property_id`. The delta
    to assess is the path-level exposure (it also covers blobs whose edges are gone) and its retention.
  - **Content-id-keyed paths** replacing ciphertext-hash keys. Content ids are random, so there is still
    no confirmation-of-file oracle, and integrity stays with the per-chunk AEAD, whose AAD must bind
    `(contentId, gen, n)`.
  - **Write-once paths**, which keep quota accounting exact.

*⭐ Binding amendment (CR-2 B3c, the relay half, 2026-10-02 — co-lands with the code per House Rule 2;
wire spec [`content-plane-cr2-b3-wire-spec.md`](../proposals/content-plane-cr2-b3-wire-spec.md) v0.2
§7).* G1 is now built at the relay. `RELAY_PROTOCOL_VERSION` and its minimum are both **4**.
- **What the relay now holds.** `content_edge` is one HLC-stamped register per `(owner, holder,
  property)`, with `content_id` NULL meaning *none* (the latest write cleared the slot), plus a
  `holder_watermark` per `(owner, holder)`: the highest HLC at which the holder was removed. Both are
  ordered by the shared `compareHlc`, never by arrival. House Rule 1 holds: the relay reads edge
  metadata it is told and decrypts nothing.
- **⚠ The "pre-B3 edges start unstamped" bullet above is superseded.** B3 shipped as a hard cutover
  with a relay reset (spec §0, maintainer 2026-10-02): migration 22 drops and recreates `content_edge`,
  so no unstamped edge exists. This holds only while a reset is acceptable (pre-release).
- **New linkage, each small but new (spec §7):**
  1. **A content-bearing property bound to a block and its write clock.** Option ii's increment, as
     stated above. ⚠ It now covers **every** edge, because no edge arrives any other way: `POST
     /sync/push` carries the row's complete edge set, and the holder and stamp are the block's own
     `targetEntityIdHash` and `hlc`. No write clock reaches the relay that the block did not already
     expose.
  2. **The cascade list** on `POST /sync/push-tombstone`: "these holders were one subtree, deleted
     together", bound to the tombstone and its HLC.
  3. **Per-device reaps** on `POST /sync/content/reap`: the same subtree membership, once per reaping
     device, at the folder tombstone's HLC. ⚠ The relay can therefore count how many devices reaped a
     subtree, and when each did.
  4. **`regenerable` per edge**: which properties are thumbnails. The derived-id pattern already let
     the relay infer this; the flag makes it explicit. ⚠ As built, B3c receives and validates it but
     does **not** store it (spec §4's table has no column for it); B4 decides whether it persists.
- **What leaves.** The edge form of `/sync/content/declare` and all of `/sync/content/undeclare` are
  deleted, and with them the separate declare/undeclare traffic and its timing correlation. The
  `contents` describe stays, with `referenceId` now optional.
- **Integrity: the relay's edge set now follows the log.** The block and its register writes commit in
  one transaction, so a reference cannot reach the log ahead of its edge. A late, older push cannot
  resurrect an edge a tombstone or reap removed (the watermark), and a removal never erases a register
  stamped above it (a recreate). ⚠ A device JWT holder can still write registers only in its own
  owner's keyspace; the owner always comes from the token. Within that keyspace it could already
  delete the file outright, so the register writes add no capability.
- **Abuse surface.** A push may carry at most 256 edges and a reap at most 1,000 removals; a cascade
  is unbounded in count, but every name is shape-checked (length and charset) and the body is one
  authenticated request. ⚠ The per-owner register count is still bounded only by the owner's own row
  count, as for the CR-3 table below.
- **Residual: Low.** Unchanged from the candidate B contract above: no new confidentiality class, and
  three small linkage increments over what block timing already disclosed. Deletion authority does
  **not** move in B3 (that is B5).

*⭐ Binding amendment (CR-2 B3, keyed property tags, 2026-10-04 — co-lands with the code per House
Rule 2; wire spec [`content-plane-cr2-b3-wire-spec.md`](../proposals/content-plane-cr2-b3-wire-spec.md)
§11.1; audit finding F5/N1 in `relay-metadata-minimisation.md`).* ⚠ The B3c amendment above
under-reported linkage item 1: as first built, `PushedEdge.propertyId` was the **plaintext schema
property id** (`tenshu/file/file/data`, a thumbnail rung, a workout stream), stored as
`content_edge.property_id` and joined to the ordered log through `holder_hash` — and because *none*
registers are sent too, it told the relay **which content slots every row has, empty ones included**,
on every write. That is the schema-vocabulary profiling T-R-08 closed for `SyncBlock`, reopened on the
push path.
- **Defense.** The edge's property is now a per-holder keyed tag:
  `tag = hex(HMAC-SHA256(K_tag, holderWireName ‖ propertyId))`, with
  `K_tag = HKDF(sharedVolumeKey, "tenshu/realm/content-property-tag/v1")` — a sibling of EI-1's
  `K_entity`, never the same key. Every device of the realm computes the same tag for the same register
  (same key, same EI-1 holder name), so the register model is unchanged. Per holder, so one row's tags
  are unrelated to another's: the relay cannot cluster rows into types by which tags co-occur.
  `K_tag` never leaves the client and is not stored.
- **The relay is unchanged.** It never interpreted `property_id`: it shape-checks it
  (`EDGE_ID_PATTERN`, which 64 hex chars pass) and uses it as a key component. The client tags at
  drain time and `RestSyncRelay` refuses to send an untagged edge. No client code reads a property id
  back from a relay response (the B4 `409` names content ids only). Rides migration 22's reset; no new
  relay migration and no `RELAY_PROTOCOL_VERSION` move.
- **⚠ What the relay still learns per row:** how many content slots it has (the edge count, *none*
  included), and **`PushedEdge.regenerable` stays plaintext** — so it learns how many of those slots
  are derived (rebuildable rungs) versus primary. That count still distinguishes broad row classes (a
  file with a thumbnail ladder from a row with one stream); it no longer names them.
- **⚠ Key rotation** renames every tag, as it renames every EI-1 wire id (EI Q2 accepted that class).
- **Residual: Low.** Item 1 above now reads "a content-bearing *slot* bound to a block and its write
  clock", not a named property.

*⭐ Binding amendment (CR-2 B4r, the relay half, 2026-10-02 — co-lands with the code per House Rule 2;
spec [`content-plane-cr2-b4-spec.md`](../proposals/content-plane-cr2-b4-spec.md) §1, §3).* The FREED
content state, G3's refusal and REVIVE are built at the relay. `RELAY_PROTOCOL_VERSION` stays **4**:
B3 reserved both the `revive` field and the 409.
- **New relay state:** `content_freed(owner_id, content_id, freed_at)` (migration 23). A row means the
  content was logically freed: its refs moved into `content_free_queue` (the B0 table above) and its
  `content_ref` and `content_reference` rows dropped. The relay already held every content id and ref
  involved, so B4 adds **no new linkage**. `freed_at` is the relay's own clock, not a client's.
- **The refusal reveals only** that an id the client itself named is FREED. A 409 `content_freed` (on
  `/sync/push` or `/sync/content/declare`) or `revive_incomplete` (on `/sync/push`) lists ids taken from
  the request, never any other; the owner comes from the verified token, so no request can probe another
  owner's state.
- **A revive cannot resurrect another owner's bytes.** Every check and every write — the FREED lookup,
  "present in `content_blob`", "not in `content_free_queue`", the `content_ref` replace — is keyed by
  the token's owner. Mode-B copies share refs across owners, and one owner's identical ref neither
  satisfies nor blocks another's revive.
- **A revive cannot admit a row naming missing blobs.** Every ref must be present **and** not queued,
  i.e. PUT (or read) since the free; a ref still queued is one the drain may delete the moment the push
  commits. Otherwise 409 `revive_incomplete`, and nothing is written. ⚠ The relay cannot check that the
  refs are the content's real chunks (it reads no manifest, HR #1): a client that revives with a wrong
  set gets the integrity failure the client-side AEAD already gives a corrupt manifest, on its own data.
- **Integrity: the refusal, the revive and the push are one transaction.** G3 and the revive run inside
  the push's existing block-and-edges transaction, before the append, so either all of it lands or none.
  The logical free takes the same lock and requires zero live edges, so a push and a free on one content
  serialise: whichever commits second sees the other. The describe's freed-check and all of its writes
  are one transaction for the same reason.
- **What does not change.** No production caller frees anything in B4 (B5's sweep is the first), so no
  byte is deleted that B0's operator drain would not already delete. `regenerable` is still validated per
  push and not stored: a regenerable edge naming a FREED id clears the row (the rung is re-minted) and is
  never refused.
- **Residual: Low.** No new confidentiality class and no new linkage; the new integrity property (a
  client cannot re-reference freed bytes it did not re-upload) closes a loss path rather than opening one.

*⭐ Binding amendment (CR-2 B5r, the relay half, 2026-10-03 — co-lands with the code per House Rule 2;
spec [`content-plane-cr2-b5-spec.md`](../proposals/content-plane-cr2-b5-spec.md) §1, §5, as built §6).*
G2 is built: **deletion of a user's durable ciphertext becomes relay-initiated**, on the relay's own
clock, with no device input. It ships `off` and is armed by a deploy-time switch (`CONTENT_SWEEP_MODE =
off | dry_run | armed`). `RELAY_PROTOCOL_VERSION` stays **4**: the 410 is a new answer on existing routes,
and `heldBytes` is an additive field.
- **Who decides a free, and on what.** In `armed`, the relay's sweep frees a content once it has had **no
  live edge for T** (`CONTENT_GRACE_MS`, 15 min by default) on the relay's clock. The edge set is the one
  the log maintains (B3c above), so the input is what devices already pushed; no device is consulted, and
  no device can delay a free (no barrier, no cursor, no lease). Freeing is the B4r logical free followed
  by the B0 drain: a push naming the content after that is refused (`content_freed`) and can REVIVE.
- **New relay state, and what it reveals.** `content_unreferenced(owner_id, content_id, since)` (migration
  24): when a content's last live edge went. The relay **already** held this — every register carries the
  stamp and the time of the write that cleared it — so the row is a derived index, not new linkage. It is
  kept in every mode. `content_sweep_state` records when the arming seed ran (one row, no user data).
- **The arming seed (D4).** On the first `armed` run, every described content with zero live edges gets
  `since = now`, so ST-3b's stalled backlog is freed T later. ⚠ That is a one-time mass free of content
  the relay believes unreferenced, decided by the relay's edge set; it is why `dry_run` exists and
  reports the backlog size, and arming is gated on the maintainer reading a dry run (spec §2). Content
  that was never described is never put on the clock (G4): a leak, never a loss.
- **The legacy client-initiated FREE routes are closed when armed (D3).** `/sync/content/delete` and
  `/sync/content/reclaim` answer **410** `freeing_is_the_relays` for every content, so no device can free
  bytes outside T and without the queue record a revive needs. Operator routes (`/ops/content-reclaim/*`,
  B0) are unchanged and stay behind their brakes.
- **The quota (D5).** In `armed`, `/sync/usage` and the PUT quota check leave out the bytes of refs held
  only by UNREFERENCED or queued content, and `/sync/usage` reports them as `heldBytes`. ⚠ A **delete
  frees quota at once** while the bytes stay on the relay for up to T + one sweep interval; the excess is
  bounded by what the owner deleted in that window, and a ref shared with live content stays charged. In
  `off`/`dry_run` everything is charged: bytes nothing will ever free must count, or deleting would grant
  unbounded uncharged storage. ⚠ The held figure is read just before the store's locked quota check, so a
  push reviving held content in between can overshoot the quota once by at most that content.
- **New operator surface.** `GET /ops/content-sweep/status`: mode, T, interval, last run and totals (no
  content ids). Behind the operator token **and** a loopback socket peer, as the B0 routes. The `dry_run`
  log names content ids and byte counts per owner; it is server-side only and carries nothing the
  relay's tables do not.
- **Integrity: the sweep cannot free a live content or delete revived bytes.** `free()` re-checks zero live
  edges in its own transaction, which serialises with a push's block-and-edges transaction, so a push that
  lands between selection and free wins (`NOT_FREED`). The drain holds the store lock from selecting a
  batch of queued refs to deleting their queue rows, and a PUT or GET takes its ref out of the queue under
  that lock first, so a revive's re-PUT can never be deleted by a batch that selected the ref earlier
  (§10.10's queue ABA, pinned by `ContentSweepJobTest`).
- **Residual: Medium until armed in production, Low once a dry run has been read.** No new confidentiality
  class and no new linkage. What is new is an **availability** decision moved to the relay: a defect in the
  edge set (a writer that pushes no edge for a reference, §10.7's gates) would now become a loss after T
  rather than a leak. That is what the arming gates in spec §2 — B4's refusal and revive, the closed
  legacy routes, the provisional-row move guard and a read dry run — exist to rule out.

*⭐ Binding amendment (CR-2 B6, reference handles and moves, 2026-10-04 — co-lands with the code per
House Rule 2; spec [`content-plane-cr2-b6-spec.md`](../proposals/content-plane-cr2-b6-spec.md) §1, §3,
as built §6).* `RELAY_PROTOCOL_VERSION` stays **4**: the describe still accepts every body it accepted.
- **The relay no longer holds reference handles.** Relay migration v25 drops `content_reference`, and
  with it the per-owner handle count, the row cap (and its `507`) and the N1 amendment's inflation
  surface below. G1's per-`(holder, property)` registers (B3c) are the only reference set; nothing reads a
  handle. ⚠ The describe still **accepts** `referenceId` and `hlc` — the JSON decoder rejects unknown keys,
  so dropping them would 400 a client one release behind — and ignores both: no shape check, nothing
  stored. Current clients send neither.
- **The reference roots leave the synced rows.** `File`/`SharedFile`/`Workout` no longer carry the random
  root the handles derived from (file-service v16, health-service v4 strip the stored slot;
  `PendingContentEmit` drops its captured handle, sync-service v9). That root never reached the relay in
  the clear; removing it removes a synced random value and no confidentiality class.
- **Net disclosure: one less.** The relay no longer learns how many live references describe a content
  object; it still learns which blobs form one (`content_ref`), unchanged.
- **Offline moves (D3/D4).** D3's deferred-move machinery is gone (intents, pins, replay). An **offline**
  move of a file — or a folder holding a file — whose bytes are not on the device is refused with
  `MoveNeedsLocalBytesError`, client-side and before any write; "offline" is the same cached
  reachability verdict plus acknowledged probe the fence used. This is an availability rule, not a relay
  one: it keeps a device from moving content it could not put back if a concurrent write got it freed
  (B4's repair needs local bytes). Nothing reaches the relay that did not before.
- **Residual: Low**, and lower than before on linkage (the per-content reference count is gone).

*⭐ Binding amendment (CR-2 B6, the device-side sweeps, 2026-10-04 — co-lands with the code per House Rule 2;
spec [`content-plane-cr2-b6-spec.md`](../proposals/content-plane-cr2-b6-spec.md) §2, §5, as built §7).*
**Clients no longer initiate frees at all.** The relay's sweep (B5r above) is the **only** path by which a
user's durable content is freed, and the deploy runs it **`armed`** (`servers/sync-relay-server/docker-compose.yml`;
`RelayConfig`'s own default stays `off`). `RELAY_PROTOCOL_VERSION` stays **4**: routes are removed, none is
reshaped, and no current client calls them.
- **Removed on the device:** ST-3b's `ContentReclamationSweep` (with `ContentReclamationPolicy`'s liveness
  veto, `ReclamationBarrier` and `RealmConvergence`), its per-device candidate list and the recorder in
  `DeleteFile`/`ReplaceFile`/`UploadFile`, CR-5's `ContentEnumerationSweep`, and the platform switches. A
  device's delete now ends at its tombstone (and cascade); it records, decides and names no bytes to free.
- **Removed on the relay:** `POST /sync/content/delete` (T-R-13's surface), `POST /sync/content/reclaim`,
  and the two enumeration reads that fed client-side freeing, `GET /sync/content/orphan-candidates` and
  `GET /sync/content/contents` (with N0's age window). They are a 404 in every mode, not D3's 410.
- **What this closes.** T-R-13's *self-inflicted* class — an admitted device, buggy or compromised,
  destroying its own owner's live bytes **at once** by naming refs — no longer exists: there is no route a
  device can name content on to free it. A device can still remove the **edges** that keep content alive
  (a delete, a reap, an overwrite), exactly as it can delete the metadata, so the consequence of a bad
  delete is the relay freeing after T, and a push naming the content inside T keeps it; after T, B4's
  refusal lets the holder revive it from its plaintext. The cross-tenant half of T-R-13 had nothing left to
  defend.
- **What it costs.** Relay storage is now freed only on the relay's clock. A relay deployed `off` or
  `dry_run` frees **nothing** and keeps charging deleted content to quota — a leak, never a loss. ⚠ The
  dry-run comparison of relay-would-free against devices-did-free (§10.7) was given up knowingly (B6 D1),
  so B5r's residual "Low once a dry run has been read" is replaced by: **Medium until the armed sweep has
  been observed in production**, for the availability reason B5r states (an edge-set defect becomes a loss
  after T). No new confidentiality class and no new relay state.

*CEK amendment (content-addressing §3.4 slice 3-1, co-lands per House Rule #2, 2026-07-17).*
Content chunks are no longer AEAD-encrypted directly under the realm's `sharedVolumeKey`
(A12-derived). Instead each content object is encrypted under a fresh **per-content key (CEK)**
— a random 32-byte key (CSPRNG) — and the CEK is AEAD-**wrapped under `sharedVolumeKey`**
(domain-separated AAD `"tenshu/cek-wrap/v1|<contentId>"`) and carried inside the (already
identity-key-encrypted) manifest as `wrappedCek`. The reader unwraps it with its volume key(s)
(current + retired, GR-7) and decrypts the chunks with the CEK. **Confidentiality within a realm
is unchanged**: the CEK is gated by `sharedVolumeKey`, so exactly the devices that could decrypt
content before still can, and no key or plaintext new-leaks to the relay (the wrapped CEK rides
inside the manifest ciphertext; chunks stay opaque `blob-<sha256(ciphertext)>`). The CEK adds a
new **asset** — a per-content symmetric key, sitting between A5 (user data) and A12 (it is
*wrapped to* a realm key and *encrypts* user data) — whose sole purpose is to make the chunk
ciphertext **realm-independent**, the substrate for Mode-B cross-realm sharing by CEK re-wrap
(slice 3-2b, which re-wraps the CEK under the target realm's volume key + copies the encrypted
blobs + its own amendment, with a T-GR-02-parallel revocation note for a removed member who cached
a CEK). The per-content-key
whole-file integrity anchor (`wholeFileHash`) and the per-chunk AAD binding are unchanged; note
the `contentId` binding is now *also* enforced at CEK-unwrap (a manifest claiming another file's
`contentId` fails to unwrap the CEK — a strengthening). *(1.0.1 re-cut, 2026-11-05: a manifest without a CEK that unwraps is undecryptable; there is no direct volume-key chunk decrypt any more.)*

*Shared-file content-addressing note (content-addressing §3.4 slice 3-2a, co-lands per House Rule
#2, 2026-07-17).* A shared-realm file (`SharedFile`) now carries a `contentId` (= the personal
file's), so its content **manifest is content-addressed on the realm's content plane**
(`manifestContentRef(contentId)`, an opaque `blob-<sha256("manifest:"+contentId)>` ref in the
realm-owner-scoped store) exactly as a personal file's is — replacing the former legacy
entity-id-keyed mailbox `SyncBlock`. **No new relay-visible data shape and no new asset**: this is
the same content-plane manifest posture P1/P3 already established for personal files, now extended
to shared realms; the ref is derived from a random `contentId` (not a path-hash), so it exposes no
dictionary-attackable routing key (if anything it removes the mailbox's per-entity-hash routing
key for shared files). Crypto is unchanged from the 3-1 CEK amendment above (still a fresh CEK
wrapped under the realm's `sharedVolumeKey`); slice 3-2a is manifest *placement*, not a key
change. The cross-realm CEK **re-wrap** lands with slice **3-2b** (below).

*Mode-B cross-realm content re-wrap (content-addressing §3.4 slice 3-2b, co-lands per House Rule
#2, 2026-07-17).* Sharing a personal file into a shared realm no longer decrypts the host's
plaintext and re-encrypts it under the realm keys (the old `ShareFolderIntoRealm` path). Instead,
because the chunk ciphertext is realm-independent (the CEK, not the volume key, encrypts it), the
proxy: (1) fetches the personal manifest from the relay-backed personal content store + unwraps
its CEK under the personal volume key(s); (2) **copies the already-CEK-encrypted chunk blobs by
ref** into the target realm's content keyspace — no decrypt, no re-encrypt; (3) re-wraps the CEK
under the **target realm's** `sharedVolumeKey` (same domain-separated `cekWrapAad(contentId)`),
rewrites the manifest's `propertyId` to the shared data slot, re-encrypts the (small) manifest
under the target realm's `sharedIdentityKey`, and PUTs it at the content-addressed manifest ref in
the target keyspace. **Confidentiality is unchanged** (HR #1 intact): every blob the relay handles
is opaque AEAD output; the plaintext never leaves the AEAD boundary and now never even touches the
sharing device's disk. The CEK ends up wrapped under both the personal and the target volume keys
(two wrapped copies on two manifests, each gated by its realm's key) — exactly the members who
should read the content can, in each realm.
**New relay-visible residual (A6, metadata — Low, accepted):** the *same*
`blob-<sha256(ciphertext)>` ref now appears under **two owners' content keyspaces** (the sharer's
and the shared realm's), so a relay correlating refs across keyspaces learns *"this content object
is shared between owner P and realm R"* — a sharing-graph edge, never content. This is the price of
copy-by-ref (option 1); it is the same class of linkage the shared-realm block channel already
exposes (a realm's members write to its keyspace) and is bounded by there being no cross-*user*
dedup (a random CEK ⇒ two users' copies of the same file get different ciphertext + different refs,
so this edge only ever links *one owner's own file* to *a realm they shared it into*). Option 2 (a
single shared content plane) would replace this with an unguessable-ref capability model and is
deferred with cross-realm GC (Phase 4).
**Revocation residual (T-GR-02-parallel — Low, accepted):** a member removed from the realm who
cached the re-wrapped CEK (or the copied blobs) retains read access to *that already-shared content
version* — identical to GR-7's cached-content posture (a share is a copy; removal is forward-only).
Kr rotation (GR-7) re-keys *future* realm content but does not retroactively lock a cached CEK; a
per-content re-key on removal is out of scope (the content is immutable and content-addressed).

*P2 scoped note (co-lands with the P2 implementation).* Phase P2
(read path) landed the **client** side: `ContentBlobStore.getChunk`
(streamed `GET /sync/content/{ref}` by opaque ref) + the OnDemand
manifest applier that fetches only an opened file's chunks, verifies
per-chunk `cipherHash` + AEAD + the bound `(fileId, chunkIndex,
chunkCount)` AAD + the whole-file hash-chain anchor, and reassembles
into `FileDatabase` integrity-gated and `O(CHUNK)`-bounded. P2
introduces **no new relay-visible data shape** — the `GET`-by-ref is
the exact symmetric read of the P1 `PUT`, all decrypt + integrity
stays client-side (House Rule #1 unchanged), and the access-pattern
exposure it realises (a relay observing *which* refs a device fetches
and *when*) was already enumerated and **deferred to P3** in this
entry's deferral (a) below. No new T-/A- amendment is therefore
required for P2; the deferrals (a) access-pattern exposure analysis +
mitigation and (b) the relay-side content store + ref-counted GC
remain **P3** and are unchanged by P2 landing the client read path.

*P3a scoped sub-amendment (co-lands with the P3a implementation —
House Rule #2).* Phase P3a lands the **relay-side** counterpart of the
already-amended P1 + P2 client shape: an in-memory `ContentBlobStore`
on `:sync-relay-server` (mirrors `RecoveryBlobStore`'s shape; Phase 4
of `sync-backend-relay-plan.md` migrates this to S3 alongside the
other relay-side state) plus the `PUT` + `GET /sync/content/{ref}`
endpoint pair. JWT-authenticated on both verbs via the existing
`requireOwnerId` helper. **No new T-/A- surface relative to the
already-accepted P1 amendment.** Specifically:
- **Data shape unchanged from the P1 amendment.** The relay accepts +
  serves opaque ciphertext addressed by the same hash-of-ciphertext
  ref the P1 + P2 amendments already described and justified. The
  server enforces a `blob-<64-hex>` ref shape (rejects malformed refs
  with 400) and an 8 MiB per-blob size cap (rejects oversized PUTs
  with 413); both are administrative-defense hygiene, not new
  threat-model surface.
- **Zero-trust unchanged (House Rule #1).** The relay stores +
  serves opaque ciphertext only. There is no decrypt code on the
  server side; the `PUT` handler does not inspect bytes beyond their
  size, the `GET` handler does not inspect bytes at all. The router
  + store are byte-pipe transparent.
- **No ownership / per-ref ACL today.** P3a stores blobs under a
  global ref keyspace (an admitted device can `PUT` and `GET` any
  ref). The ref is a content hash so cross-realm linkability is
  bounded by per-realm volume keying (already accepted in the P1
  amendment); an admitted device that PUTs garbage under random refs
  wastes bounded relay memory until P3b's refcount GC reclaims it.
  Tighter per-ref ownership becomes natural in P3b when manifests
  in `SyncMailbox` become the authority for which refs are live —
  out of scope for P3a.
- **No GC in P3a.** The store grows unboundedly until P3b lands; an
  in-memory map with no sweep is the v1 dev shape (mirrors the rest
  of the relay's in-memory stores pre-Phase-4). Production hardening
  is the P3b + Phase 4 track.
Residual risk: **Low** (unchanged from the P1 amendment's bound on
A5 confidentiality + integrity under AD5; the admitted-device
spam-PUT abuse is bounded by the per-blob size cap + JWT-gated
admission). The deferrals (a) access-pattern exposure analysis and
(b) ref-counted GC mechanism shipped in **P3b** alongside the GC
mechanism they describe — coupling them in one slice keeps the
threat-model line load-bearing rather than abstract. Both are
covered by the (a) + (b) blocks below and codified in
[ADR 0017](../adr/0017-file-content-two-plane-channel.md).

- **Manifest payload.** A new `FileContentManifestPayload` is a sibling
  of `DataBlockPayload`, carried as the encrypted body of an ordinary
  `SyncBlock` on the same drain. Every identifying field (`fileId`,
  `propertyId`, per-chunk refs, sizes, hashes) lives **inside the
  ciphertext**, exactly like `DataBlockPayload.propertyId` (T-R-08).
  Relay-visible wire metadata is unchanged:
  `(blockId, ownerId, hlc, encryptedPayload, targetEntityIdHash?)`. The
  relay does not learn that a block is a manifest, nor which file. The
  manifest is small and bounded regardless of file size.
- **Per-chunk AEAD + AAD.** Each chunk is AEAD-encrypted *independently*
  with `(fileId, chunkIndex, chunkCount)` bound as associated data. P1
  does **not** change the AEAD primitive or any platform crypto backend
  (TA3 / T-RC-02 frozen — recovery-KDF parameters untouched): the AAD is
  bound via a length-prefixed frame *inside* the existing
  XChaCha20-Poly1305 ciphertext (`SyncCryptoManager.encryptWithAad` /
  `decryptWithAad`), so the AAD inherits exactly the underlying AEAD's
  Poly1305 integrity strength. Consequence (I2): a relay cannot
  silently reorder chunks, truncate the file, splice a chunk from
  another file, or replay an old chunk — any such manipulation changes
  the bound `(fileId, chunkIndex, chunkCount)` and fails authenticated
  decryption on the reader. The manifest additionally carries a
  whole-file integrity anchor (a hash-chain over per-chunk hashes,
  order-sensitive) the P2 reader verifies after reassembly.
- **Content-ref opacity (oracle avoidance).** The content-plane key for
  a chunk is derived from a hash of the **ciphertext**, never the
  plaintext. A plaintext-derived ref would be a confirmation-of-file /
  cross-user dedup oracle (the relay could test "does this user store
  *this exact known file*"). Per-realm volume keying already makes
  identical plaintext encrypt to unrelated ciphertext across realms, so
  refs are not cross-realm-linkable. This supersedes and resolves the
  `tech-debt.md` "Cross-Process Byte Payloads Use Content-Derived IDs"
  follow-up: the mandated ref is hash-of-*ciphertext*, not
  `md5(content)`.
- **Zero-trust unchanged (House Rule #1).** All encryption (manifest
  body + every chunk) happens on Control before any queue/`PUT`; the
  relay only ever sees opaque ciphertext + opaque refs and never
  decrypts. The `SyncBlock` envelope is unchanged.
- **File-size leakage.** `chunkCount × CHUNK` ≈ file size — already
  inferable from a single large ciphertext's length under the
  pre-P1 model; no material new leakage. Optional final-chunk padding
  is a future option, not P1.

**Content-addressing Phase 1 — manifest moves to the content plane
(2026-07-15).** [`file-content-addressing.md`](../proposals/file-content-addressing.md)
Phase 1 changes *where* a personal file's manifest lives and *what* it is
keyed by. It **reduces** relay-visible metadata; it introduces no new
plaintext exposure.
- **Manifest is now a content-plane blob, not a mailbox block.** For a
  personal (content-addressed) file the encrypted manifest is `PUT` to the
  existing opaque content store under a `blob-<sha256(...)>` ref — the **same
  opaque `blob-<64-hex>` key space** as the chunks' `blob-<sha256(ciphertext)>`
  — instead of riding the ordered mailbox as a `SyncBlock`. The relay treats it
  as one more opaque ciphertext blob under an opaque ref (House Rule #1
  unchanged); it never learns the ref names a manifest, and cannot distinguish
  it from a chunk. (Shared-realm files, whose entity id is already a stable
  UUID, keep the pre-P1 mailbox manifest — unchanged.)
  - *Ref-shape correction (2026-07-17).* Phase 1 first minted the manifest ref
    as `manifest-<contentId>`, but the relay's `ContentRouting.REF_PATTERN`
    (`^blob-[0-9a-f]{64}$`, enforced on PUT **and** GET, to keep the content
    store from being an arbitrary-key bucket) 400-rejected that shape — so
    cross-device manifests never reached the relay and OnDemand byte delivery
    broke. Fixed by deriving the ref as `blob-<sha256("manifest:"+contentId)>`
    (`manifestContentRef`): it satisfies the pattern, stays derivable from the
    `contentId` the reader already holds, and is domain-tagged so it never
    collides with a chunk ref. This **tightens** the posture — the relay now
    sees a single uniform opaque ref shape — and needs no relay-side change.
- **Routing key is a random `contentId`, not a path-hash — a leak removed.**
  The pre-P1 manifest block carried `targetEntityIdHash` = a hash of the
  file's **path**, which is dictionary-attackable (`/photos/IMG_1234.jpg`).
  The content-plane ref is `blob-<sha256("manifest:"+contentId)>` where
  `contentId` is a **random 16-byte id** minted per content write — the ref
  correlates nothing and is not a path oracle (it is `sha256` of a random id,
  not of the file's path or its content). Net: Phase 1 *removes* the path-hash
  leak the content-addressed path formerly had.
- **`contentId` is random, never content-derived** — same reasoning as the
  ciphertext-hash chunk refs: a content-derived manifest address would be a
  confirmation-of-file oracle. **`contentHash`** (the whole-file plaintext
  hash-chain) lives **only inside the encrypted manifest and the encrypted
  `File` metadata**; it is never a relay-visible address or routing key. **No
  cross-user dedup** remains a stated non-goal.
- **Access-pattern exposure (a) is unchanged in kind:** a `GET
  blob-<sha256(...)>` for a manifest is one more opaque-ref fetch in the same traffic-
  analysis-over-opaque-handles bucket as a chunk `GET`; it reveals *that* a
  file was opened and its recency, never content. A move now produces **no**
  new content-plane traffic at all (metadata-only), so it leaks *less* than
  the pre-P1 re-emit.

**P3 — relay-side content store + ref-counted GC (2026-05-19).** The
relay gained a per-owner opaque-blob store served by `PUT`/`GET
/sync/content/{ref}` (`sync-relay-api.md` §3.7). The store is the exact
zero-trust shape of the recovery-blob store (T-RC-02 / I7): the relay
holds and serves ciphertext addressed only by an opaque ref, never
decrypts, never inspects, never derives anything from blob contents
(House Rule #1). Keying material never reaches the relay. The four
points P1 analysed (manifest opacity, per-chunk AEAD+AAD integrity,
content-ref opacity, file-size leakage) are **unchanged** by P3 — P3
adds storage + GC, not a new emitted shape. The two formerly-deferred
lines:

- **(a) Access-pattern exposure — the substantive new line; v1
  residual.** On-demand `GET /sync/content/{ref}` lets the relay (AD5)
  observe *which* opaque refs a device fetches and *when*. Even though
  every blob stays ciphertext and refs are non-plaintext-derived
  (no *content* is learned, no cross-realm linkage — per-realm volume
  keying, see P1's content-ref-opacity point), the **fetch trace
  itself** is new metadata: the relay can infer *that* a user opened
  *some* file, the file's approximate size (count×CHUNK of refs fetched
  together — already ≈ inferable from the pre-design single big
  ciphertext's length, so no material new size leakage), and the
  **timing/recency** of opens. The all-drain pre-design model did not
  leak per-open timing (every device drained everything regardless of
  what was opened). Refs are opaque and not file-identifying, so this
  is *traffic analysis over opaque handles*, not content disclosure;
  it falls under the metadata exposure already accepted for AD5 under
  T-T-07 / A6, **extended** by the per-open *timing* dimension.
  **v1 stance (per [ADR 0017](../adr/0017-file-content-two-plane-channel.md)
  Decision 7, which explicitly accepts this):** *accepted as a documented
  residual.* We do **not** build oblivious fetch / PIR for v1 — that is a
  research-grade project disproportionate to a
  traffic-analysis-over-opaque-refs threat under the already-zero-trust
  relay. **Noted future mitigation (P4, sized but not built):**
  batched/padded prefetch of a file's chunks in one request, fixed-size
  fetch groups, and/or decoy fetches — each reduces the timing/size
  signal without changing the wire contract or the AEAD. Tracked as
  ADR 0017 *When to revisit* trigger #1; promote if a deployment's threat
  profile makes per-open timing unacceptable.
  Residual: **Low–Medium** for A6 metadata under AD5 (a passive relay
  learns open-timing over opaque refs); **unchanged Low** for A5
  confidentiality + integrity (content + integrity stay client-side).
- **(b) Content-plane GC — bounded, House-Rule-#1-safe.** A new
  unreferenced-blob retention sweep on the relay, **distinct from** the
  ordered-log full-quorum HLC-tip tombstone GC ([`sync/design.md`](design.md)
  §2.6) and composing with it (the tombstone GC frees manifest *bodies*
  on the ordered plane; this frees *chunk blobs* on the content plane).
  Because manifests are encrypted `SyncBlock`s the relay cannot read —
  and a file-delete `DeleteBlock` exposes only an opaque
  `targetEntityIdHash` + entity type, never chunk refs — the relay
  *cannot* learn a blob's refs to do a literal refcount without reading
  content (House-Rule-#1 violation). A client "release refs" signal was
  **considered and rejected**: it would disclose a deleted file's
  chunk-ref set + size to the relay (a *new* metadata leak strictly
  worse than (a)) and add client wire surface for no correctness gain.
  The chosen design is a **retention/orphan policy**
  ([ADR 0017](../adr/0017-file-content-two-plane-channel.md) Decision 6 —
  the House-Rule-#1-safe alternative): a blob is collectible only after
  it is untouched
  by any `PUT` or `GET` for a window `≥` the tombstone-body retention
  window, so it provably **outlives** the ordered-log tombstone GC; a
  `GET` is the relay-visible proof a live manifest still points at the
  ref (the refcount proxy needing no manifest reading). **Shared-blob
  safety:** dedup'd ciphertext under one ref stays alive while *any*
  referencing manifest is live (it keeps being `GET`-ed).
  **Orphan-PUT grace:** an upload whose manifest never lands ages out
  by the same window. **Bound:** a deleted file's blobs linger up to
  the content-retention window past the last `GET` — conservative by
  construction (never collects a blob a live manifest could still
  reference) at the cost of delayed reclamation; this is the documented
  v1 trade-off. GC trust surface: the relay choosing *not* to GC only
  costs it storage (it already holds the ciphertext); choosing to GC
  early at worst makes a `GET` 404, which the client gates as a clean
  retriable failure (the file does not surface — same failure class as
  a never-stored blob). The relay cannot use GC to forge, substitute,
  or learn content. Residual: **Low** — a storage-reclamation policy on
  data the relay already holds opaquely; no confidentiality/integrity
  impact (those stay client-side per the P1 AEAD+AAD analysis).

  *Amendment (content-addressing §4.2, 2026-07-18): the time-based content
  GC is DISABLED by default.* The retention/orphan sweep above was wired live
  with a 30-day untouched window — but the content plane is **durable user
  data**, not an ephemeral log, and a *time-since-last-touch* sweep reaps
  **live-but-unopened** files (content is `OnDemand` — the relay may be a
  file's only durable copy; ordinary metadata sync never `GET`s content
  blobs, so a backup nobody opens for a month has its chunks reaped → data
  loss on next open). The "a live manifest keeps being `GET`-ed" reasoning in
  bullet (b) is **false for an unopened file**. Corrected by defaulting
  `RelayConfig.CONTENT_RETENTION_WINDOW_MS` to `Long.MAX_VALUE` (GC off);
  content now persists indefinitely while the account is in good standing.
  Legitimate reclamation is **account-lifecycle-driven, keyed on `ownerId`**
  (owner over-quota / entitlement lapse → grace → reclaim that owner's
  content — the relay reclaims by `ownerId`, still never reading a manifest,
  HR #1 intact) — a designed, not-yet-built mechanism tied to the
  entitlement/commerce plane. Deleted / orphan / fresh-CEK-superseded blobs
  linger **counted against the owner's quota** (quota is the brake) until
  that reclaim; a manifest refcount stays HR#1-impossible. **Residual delta:**
  the (b) "delayed reclamation up to the retention window" bound is replaced
  by "reclaimed on account-lapse, else bounded by quota" — a *larger* storage
  residual (Low; the relay already holds the ciphertext), traded for closing
  a **data-loss** hole. No new relay-visible wire shape; confidentiality /
  integrity unchanged.

  *Amendment (retention-quota-model.md Face A / D4, P3a, 2026-08-04): the reclaim
  mechanism exists — and is deliberately unreachable.* The "designed, not-yet-built
  mechanism" named above is now built: `ContentBlobRegistry.reclaimOwner(ownerId)`
  drops every `(ownerId, *)` blob on both backends, returning what it freed.
  ⚠⚠ **Nothing calls it.** There is no route, no scheduler hook and no commerce
  signal — the trigger (D4's explicit "account closed past grace" event) is a
  separate slice, and the ⚖️ legal prerequisite (a retention/closure clause in
  `docs/policy/acceptable-use-and-limits.md` + a ToS version bump) still gates
  *shipping* reclamation at all. So this amendment records a **capability, not a
  behaviour**: no owner's content can be reclaimed today by any code path.
  **HR #1 intact** — reclamation reads no manifest and inspects no ciphertext; it
  operates on the `ownerId` keyspace the relay already owns, which is exactly why
  account-lifecycle granularity is the only kind available (and sufficient).
  **No new relay-visible wire shape**, no new endpoint, no auth surface.
  ⚠ Scope is **content only**: tier-1 mailbox blocks keep their own quorum+retention
  GC and device/identity rows belong to the ADR-0007 revocation path — conflating the
  three planes is what made the time-based blob sweep a data-loss bug. ⚠ The primitive is
  deliberately **independent of `CONTENT_RETENTION_WINDOW_MS`**: that window is
  `Long.MAX_VALUE` in production (GC off), and inheriting its short-circuit would make
  reclamation a silent no-op precisely where it is meant to work.
  **Residual:** unchanged from the amendment above — deleted/orphan blobs still linger
  against quota until a reclaim trigger exists.

  *Amendment (retention-quota-model.md Face A / D4, P3b-1, 2026-08-04): the closure
  credential + the reclaim decision.* The trigger's **credential and decision** now exist:
  `AccountClosureClaims` (a commerce-signed, alg-pinned EdDSA JWT verified against the
  **existing** `ENTITLEMENT_ISSUER_PUBKEY` — no new trust anchor, no new secret) and
  `AccountClosureReclaimer`, which reclaims only once the record's `closed` time is older
  than a configurable grace window. ⚠⚠ **Still unreachable:** no route accepts a closure
  record and commerce cannot mint one (`AccountStatus` is `Active`-only), and
  `ACCOUNT_CLOSURE_RECLAIM` defaults `false` — ⚖️ a *release* gate held by the policy/ToS
  prerequisite, not a convenience default.
  **⚠ A real, deliberate exception to D3 blinding-readiness (A30).** The entitlement token's
  `sub` is optional precisely so a blinded token links no person to a realm. A closure record's
  `ownerId` is **mandatory**: reclamation must know *whose* keyspace to drop, and the keyspace
  *is* the `ownerId`. So this one flow discloses a person→realm association to the relay that a
  blinded entitlement deliberately withholds. It is unavoidable rather than incidental — a
  content-blind relay (HR #1) cannot be told "delete this account's data" in any way that does
  not name the account — and it is bounded: the disclosure happens once, at closure, for an
  account that is ending. Recorded so a future blinding push does not assume this flow can
  follow.
  ⚠ **Freshness is the revocation.** The record is short-lived and re-issued while the account
  stays closed; a reopened account simply stops having records minted. Without expiry a leaked
  record would be a permanent delete-this-owner capability that could fire against a live
  account — the same "stop reissuing = revocation" model the entitlement token already relies on.
  ⚠ **Grace is measured from commerce's recorded closure time, never from delivery**, so a
  retried or delayed record cannot silently extend retention past what the published terms
  commit to. A future-dated record fails *closed* (negative elapsed time is inside any window).
  **HR #1 intact**; no new wire shape on the data plane; the credential rides the same
  verifier-only posture as the entitlement token.

  *Amendment (retention-quota-model.md Face A / D4, P3b-2, 2026-08-04): the producer, the
  route, and the sweep — the path is now complete and still switched off.* Commerce gains a
  closure state (`AccountStatus.Closed` + `closedAt`, Postgres migration v3) and an
  `AccountClosureMinter`; the relay gains **`POST /sync/account/closure`**, a **new inbound
  endpoint and the only one in the system that can destroy user content**.
  ⚠⚠ **The request body *is* the credential** — a commerce-signed record verified against the
  existing `ENTITLEMENT_ISSUER_PUBKEY`. Reachability is not part of the security argument: an
  attacker who reaches the endpoint without the issuer's private key achieves nothing, which is
  the entitlement token's posture applied to a heavier verb. No new trust anchor, no shared
  secret, no bearer credential the relay stores.
  ⚠ **The route is not registered** unless `ACCOUNT_CLOSURE_RECLAIM` is on *and* an issuer key is
  configured — an unconfigured relay answers a plain **404**, so a probe cannot even learn that
  this deployment has reclamation. Rejections are a **single opaque 401** (bad signature, expired,
  wrong `kid`, malformed, missing owner) so a caller cannot discover which brake they cleared.
  ⚠⚠ **Two independent opt-ins, one per plane** — commerce's `ACCOUNT_CLOSURE_RELAY_URL` and the
  relay's `ACCOUNT_CLOSURE_RECLAIM`. Content is deleted only when **both** are set, which is what
  makes the ⚖️ policy/ToS gate enforceable at deploy time rather than by code review; either flag
  alone leaves the system as inert as it was before this slice.
  ⚠ **The relay keeps no closure state.** Delivery is a repeating sweep, and reopening works by
  commerce *stopping* — nothing has to be un-said. A durable "this owner is closed" fact on the
  relay would require a reopen message whose loss would delete a live account's files, so the
  freshness model above is load-bearing rather than an optimisation.
  A6 metadata delta: the relay learns, once per sweep while an account is closed, that a given
  `ownerId` is ending — the D3/A30 exception recorded above, no wider.
  ⚠⚠ **Amendment (2026-10-24): both flags ON in production** (maintainer decision, ahead of ⚖️
  counsel's review of the retention text), so this path now deletes. Only change to the mechanism:
  commerce backdates the record's `iat` by 30 s, because the strict `iat <= now` check fails *every*
  record while commerce's clock runs fast; `closed` and the record's lifetime are unchanged (see the
  account-closure note in §8.15).
  ⚠⚠ **Amendment (relay-metadata-minimisation.md F12 / Phase 4 (c), 2026-10-27): closure now erases
  the owner's *whole* relay footprint, not only content.** Until this change the route above ran
  `reclaimOwner`, which dropped `content_blob` rows and bytes and nothing else, so a closed account's
  ordered log (`sync_block`, `delete_block` — A6 envelopes plus their ciphertext), device roster and
  admission stamps, HLC tips and cursors, the CR-2 edge/ref/freed/clock tables, the A9 recovery blob,
  share descriptors and chunks, invites, grants, EPC sessions, pairing offers and the realm row itself
  survived closure **indefinitely**. The "content is deleted after grace" promise held for bytes and
  not for the metadata this document spends most of A6 bounding. `AccountErasure` now runs every
  owner-scoped store's `eraseOwner` as **one SQLite transaction**, then deletes bytes from a durable
  ledger (`content_free_queue` for content, the revoked `share_record` rows for share chunks), so a
  crash or a failed object-store delete is finished by the next closure post rather than leaking
  bytes nothing names. Re-running on an erased owner is a no-op.
  ⚠⚠ **Retained after closure, deliberately — three revocation fences:** `removed_device` (F2′),
  `admission_revocation` (A33) and `member_revocation` (Q30), each keyed by the closed `ownerId`.
  Reason: `ownerId = sha256(masterPub)` and genesis is master-self-signed (the client's
  `reassertGenesis` self-heals a missing realm), so the **owner can re-create the realm** after
  erasure — and every capability those fences revoke is a master signature that verifies again in the
  re-created realm. Dropping them would let a removed device or a revoked member/admitter back in.
  They hold opaque ids, public keys, epochs, timestamps and master signatures only (no content, no
  names). ⚖️ Their indefinite retention is a pseudonymous-data question owed to counsel.
  ⚠⚠ *Corrected 2026-10-28: the paragraph above describes the F12 account-closure change's first draft, not what shipped.* The
  shipped change replaced the three fences with a single tombstone: closure **erases**
  `removed_device`, `admission_revocation` and `member_revocation` with everything else, and writes
  `erased_realm(owner_id, erased_at)` (relay migration 2, `storage/RelayDatabase.kt`). That row is the
  only thing an erased owner leaves behind (`AccountErasure.KEPT_TABLES = {erased_realm}`, pinned by
  `AccountErasureSchemaTest`). It closes the same hole more strongly: `POST /sync/realm` answers
  **410 Gone** for an erased `ownerId` before checking the master self-signature
  (`routing/RealmRouting.kt:330-333`), so the realm can never be re-created, and with no `realm` row
  every route that admits a device, a member or a recovery refuses the owner — the old master
  signatures have nothing left to verify against. Consequence: a closed-and-erased master key is
  retired for good, and an account that comes back starts a new realm. This is post-*erasure* state,
  not closure state, so the "no closure state" note above still holds for the grace period. What
  survives is the opaque `ownerId` and a timestamp. ⚖️ Reviewed by the maintainer as counsel on
  2026-10-28 (`retention-quota-model.md` §3.3a): `erased_realm` is pseudonymous, Art. 6(1)(f), kept
  while the service runs. The in-memory (dev-mode) twins now match: they also erase the ledgers.
  ⚠ **Scope is exactly the posted `ownerId`.** P3's "unless an open account still holds that realm"
  is decided in commerce before a record is minted; a shared realm is its own `ownerId`, so erasing a
  closed member or owner never reaches a shared realm's rows (including the closed person's member
  admissions *into* it). Shared realms a closed person created therefore persist until their own
  realm id is closed — which today nothing does (open question, see `retention-quota-model.md` §3.3).
  ⚠ **Not reached:** bytes orphaned by a crash *before* any index row existed (`BlobStore` cannot be
  enumerated by owner), and the two TTL'd rendezvous maps keyed by pairing secret rather than owner
  (pairing responses, hub offers). **HR #1 intact** — every delete is keyed by the routing id the
  relay already holds; no ciphertext is read. **No wire change** beyond an additive `rowsErased`
  count in the 200 body. A6 delta: strictly *less* retained metadata after closure.
  ⚠⚠ **Amendment (2026-09-29, CR-2 B0): a second destructive surface, operator-only.**
  `/ops/content-reclaim/{plan,enqueue,drain}` (`OperatorRouting.kt`, `ContentReclaimJob`) delete
  `content_blob` entries, and their bytes, that **no `content_ref` row describes**: the duplicate-emit
  chunk sets (published content re-emitted under fresh keys), which nothing else frees. The statement above ("the only one in the system") no longer
  holds. Its guards:
  - **Registered only with `RELAY_OPERATOR_TOKEN` set** (and a durable store); a plain 404 otherwise.
  - **Answers only a loopback socket peer**, judged by the raw connection, never the forwarded headers
    `XForwardedHeaders` trusts, so the public proxy cannot reach it.
  - **And the token**, compared in constant time.
  - A **three-step** operator flow. `plan` writes nothing. `enqueue` must quote the plan's
    **candidate digest** (sha256 of the exact candidate set; an equal count could hide a different set), and refuses while any content with an edge and a stored manifest lacks a
    description (its chunks would be indistinguishable from garbage). `drain` re-checks every ref and
    deletes under the store lock.
  - It **spares**:
    - described refs;
    - the derived manifest of every known content;
    - blobs touched within the idle window;
    - any ref PUT after it was queued;
    - other owners' identical refs.
  - **New relay state:** `content_free_queue(owner_id, ref, enqueued_at)`. It holds refs the relay
    already held as `content_blob` keys, so no new metadata.

  House Rule #1 holds: the relay reads its own index tables only, never content. The accepted risk is
  that of any operator deletion. A live content whose description is missing **and** whose manifest is
  not derivable from a known content id would be deleted. This is why the runbook
  (`docs/how-to/relay-content-reclaim.md`) requires the v6 declaration backfill to have completed first.
  **HR #1 intact**: the route reads no ciphertext and the reclaim is the P3a `ownerId`-keyspace
  primitive, unchanged.

  *Amendment (retention-quota-model.md §5 / D5, P1, 2026-07-18): the content-plane
  usage surface `GET /sync/usage`.* A new authed endpoint returns
  `{ "usedBytes": <long> }` = `ContentBlobStore.bytesUsed(ownerId)` for the
  **caller's own** `ownerId` (resolved from the device-key JWT via `requireOwnerId`,
  exactly like `/sync/content`; 401 unauthenticated). This reveals to an owner **their
  own** total stored byte-count over an authed channel — **not a new leak**: it is the
  byte COUNT the relay already keeps for the per-owner quota gate (§8.15), not anything
  derived from decrypting blob contents (HR #1 intact). Strictly caller-scoped: `ownerId`
  is the verified-token owner, never client-supplied, so there is **no cross-owner peek**
  (an owner cannot query another's usage). A6 metadata delta: nil beyond what the quota
  gate's `507 over_quota` already implied to the same owner. Feeds the client's
  `StorageStatus` fill gauge (`EntitlementStorageProvider`, replacing its `0L` mock).

  *Amendment (content-plane-refcount.md §9.17, 2026-09-25): the write probe
  `POST /sync/push/probe`.* An authed, bodyless endpoint that runs exactly `/sync/push`'s
  gates — `requireOwnerId` (401), then the entitlement write-gate (402) — and answers `204`
  when a push from the caller would pass both. It reveals to the caller **only whether their
  own writes are currently accepted**, which any push attempt already reveals; `ownerId` is the
  verified-token owner, never client-supplied, so there is no cross-owner peek. Stateless: no
  row written, no ciphertext read (HR #1 intact). A6 metadata delta: the relay can observe *when*
  a client is about to move content (the client probes before each move of content) — a timing
  signal of the same class as the push that follows it moments later, and nil beyond it.

Residual risk (overall): **Low** for confidentiality + integrity of A5
under AD5 (unchanged from P1 — all crypto stays client-side);
**Low–Medium** for A6 metadata, the delta being the P3 access-pattern
*timing* dimension explicitly accepted as a v1 residual with the P4
mitigation noted above.
*Amendment (content-plane-refcount.md CR-3 / B, 2026-09-08): the relay gains a
`content_edge` table — a client-**declared** reference set. Declared here; nothing
writes to it yet.*

⚠⚠ **This contradicts the residual above**, which reads *"a manifest refcount stays
HR#1-impossible … No new relay-visible wire shape."* Both halves need correcting.
**"HR#1-impossible" was always about a relay-*derived* count** — the relay cannot read
a manifest, which remains true and is not in dispute. It never ruled out the relay
being **told**. ADR 0017 D6 / alternative (iv) did rule that out, on privacy grounds,
and that rejection was falsified by ST-3b shipping `/sync/content/delete`, which
discloses the same ref set (ADR 0017, reopened 2026-09-08).

**What the table holds:** `(ownerId, holderHash, propertyId) -> contentId`. `holderHash`
is the entity-id hash a tombstone already carries and the relay already sees (A6);
`contentId` is an opaque id the relay already stores per blob. **Nothing is decrypted,
and no manifest is read — HR #1 is intact.**

⚠ **What is genuinely new is the *grouping*:** which content a given holder references,
and that two holders reference the same content. Previously inferable from **block
timing** (A6, accepted) and from the upload/delete bursts T-T-07 already records as
*"timing correlation can still reveal editing patterns … Accepted, documented"* — so
this converts an accepted inference into an explicit, durable fact. That is a
sharpening of an accepted exposure, not a new class. ⚠⚠ **Bounded by there being no
cross-*user* dedup**: a random CEK gives two users' copies of one file different
ciphertext and different refs, so an edge can never reveal *"these two users hold the
same file."* The only sharing it exposes is one owner's own content shared into a realm
they shared it into — the edge already analysed at **Low** under the shared-realm
residual above.

⚠⚠ **No disclosure has occurred yet.** This PR adds the table, its store and its tests;
there is **no route and no client**, so nothing is written and the wire shape is unchanged
*in practice*. The staging is deliberate and matches RH-0's: the surface lands first so it
can be observed before it decides anything. **The PR that adds the declare / undeclare
routes owes the residual update** — at that point the "no new relay-visible wire shape"
clause above becomes false in fact, not only in intent.

*Amendment (content-plane-refcount.md CR-3 / the declaration seam, 2026-09-08): the routes
now exist. This is the update the paragraph above said it owed.*

**The wire shape is new in fact.** `POST /sync/content/declare` takes a batch of
`(holderHash, propertyId, contentId)` and upserts each; `POST /sync/content/undeclare`
takes a batch of `holderHash` and drops every edge they hold. Both are JWT-required.
⚠ **Neither carries an `ownerId`** — it comes from the verified token, the `/sync/usage`
posture — because a body-supplied owner would let one tenant declare into another's
keyspace, or undeclare it. Additive routes, so no `RELAY_PROTOCOL_VERSION` bump
(`RelayProtocol.kt`, normative: *"a client that never calls a new route cannot be broken by
its existence"*), and therefore no coordinated redeploy.

⚠⚠ **Superseded by CR-2 B3c (2026-10-02):** both routes' edge halves are deleted — the edge form of
`declare` and all of `undeclare`. Edges now arrive only on `POST /sync/push`, and are removed only by
a tombstone's cascade or a reap (see the B3c binding amendment above). The test this paragraph cites
(`ContentEdgeRoutingTest`) went with them.

⚠ **Still nothing writes.** The client half — declare at emit, undeclare at the tombstone
drain — is not built, so in a deployed relay the table stays empty. The exposure below is
what the routes *make possible*, not what is happening.

**Two things are genuinely new, and neither is a confidentiality change:**

- **The grouping becomes durable and explicit** — as analysed above. A relay is now *told*
  which content a holder references instead of inferring it from block timing (A6,
  accepted) and upload/delete bursts (T-T-07, *"timing correlation can still reveal editing
  patterns … Accepted, documented"*). A sharpening of an accepted exposure; **Low**.
- ⚠⚠ **`undeclare` is a deletion-adjacent primitive once enumeration (option C) lands.**
  Dropping an edge is what will make a blob *look* orphaned, so the owner scoping above is
  not hygiene — it is the control that stops one tenant stranding another's content. It is
  pinned by test (`ContentEdgeRoutingTest.oneOwnerCannotUndeclareAnothers`, verified by
  mutation: keying the drop on `holderHash` alone fails it). Within its own keyspace an
  authenticated device can strand its own content — but such a device can already delete
  the file outright, so this adds no capability, only a second route to the same end.
  ⚠ It is also why C must not free on an empty edge set alone: ADR 0006's recreate
  semantics mean "no edges" is not "nothing will reference this" (`content-plane-refcount.md`
  §6c.1).

⚠ **New abuse surface, unmitigated and named rather than fixed:** `declare` writes rows for
arbitrary `holderHash` values without uploading any bytes, so an authenticated owner can
inflate the table cheaply. Per-request size is capped (`MAX_DECLARE_EDGES = 512`); **the
per-owner row count is not**, and today's quota counts bytes, not rows. Bounded to the
attacker's own keyspace and to holding a valid device JWT. The mitigation — cap rows per
owner, or bound them by that owner's blob count — belongs with the enumeration slice that
first gives the table authority; recorded in `content-plane-refcount.md` rather than fixed
here, because a cap enforced before anything writes would only be guesswork about a
distribution nobody has measured.

**Residual: Low.** One new stored metadata relation and two additive authed routes; no
decryption, no key custody change, no manifest read — HR #1 intact — and a grouping fact
that timing already disclosed. It becomes **Low–Medium** only if enumeration ships without
the row cap above, where the residual is availability (a full table), not confidentiality.

*Amendment (content-plane-refcount.md CR-4, the client half, 2026-09-09): the edges are now
actually written.* The clause above — *"Still nothing writes"* — is false from this PR on.
Two seams produce them, both in the sync layer and neither in any operation:

- **Declare** at `SyncObserver`'s content emit, once per `OnDemand` property whose bytes land:
  `(holderHash, propertyId, contentId)`, upserted.
- **Undeclare** at `SyncScheduler.drainPendingTombstones`, by holder hash, for the tombstones
  that actually reached the relay, batched.

**Nothing new reaches the relay that it did not already see**, and this is the whole of the
delta. `holderHash` is the `targetEntityIdHash` every `SyncBlock` and `DeleteBlock` already
carries (A6). `contentId` is the id the relay already stores per blob and already receives on
`PUT`. `propertyId` is the one genuinely new field (⚠ since 2026-10-04 a keyed per-holder tag on the
push path, see the CR-2 B3 keyed-property-tag amendment) — and ⚠ note it is the *opposite* of the
metadata plane's posture, where `DataBlockPayload` deliberately hides the property id inside
the ciphertext (§"Property-ID exposure to relay"). Here it is in the clear, because the edge is
keyed by it: two `OnDemand` properties on one entity own different content, and an edge that
could not tell them apart would make a thumbnail's declaration evict the file's.

⚠ **What that discloses, precisely:** for content the relay already holds, which *slot* of an
entity it belongs to — "this blob is a thumbnail, that one is file bytes". A size distribution
the relay can already measure implies the same split, and property ids are per *service*, not
per user. It is a sharpening of A6, at the granularity the content plane already had. **Residual
unchanged at Low.**

⚠⚠ **The exposure is bounded by what actually declares.** Four populations legitimately carry no
edge (`content-plane-refcount.md` §9.3): everything uploaded before CR-4 — including the whole
existing corpus — a declaration whose request failed, the legacy/shared-realm manifest path, and
the not-yet-built recreate re-declaration. So the table is a *partial* view for the foreseeable
future, which is a privacy floor and a correctness ceiling at once: **nothing may free on an
absent edge alone**, and CR-5 must confirm against a client's own live walk. That is recorded as
a precondition, not an aspiration.

**Residual: Low**, unchanged. No decryption, no key-custody change, no manifest read; one
already-visible identifier pair plus a per-service slot name.

*Amendment (content-plane-refcount.md CR-4b, 2026-09-09): the declaration now carries the blob
**ref set**, in a second table.* Found in review: an edge names a `contentId` while the blob store
is keyed by ref, so the relay could classify manifests and nothing else — the table could not have
freed a chunk. `content_ref(owner_id, content_id, ref)` closes that, declared on the same request
as the edge.

⚠ **The new disclosure is the ref set, and it is not new in kind.** ST-3b's
`POST /sync/content/delete` has sent the client's ref set to the relay on every reclamation since
`drive-upload-stop-and-reclamation.md` §4.9 — it is the *exact* disclosure ADR 0017 D6 rejected and
the falsification that reopened it (§2 of the proposal). What changes is the **tense**: the relay
now learns a content object's ref set at upload rather than at deletion, so the grouping *"these N
blobs are one file"* is durable rather than inferable from a delete burst. ⚠ It was always
inferable from upload timing (A6, accepted) and T-T-07 already records that *"timing correlation
can still reveal editing patterns … Accepted, documented"*. Sharpening, not a new class.

⚠⚠ **It also discloses a size distribution more precisely than before**: chunk count per content
object is now explicit, and at a fixed 2 MiB chunk size that bounds a file's size to within one
chunk. The relay already stores `byte_len` per blob (`content_blob`), so it could sum this for any
owner; what it could not previously do is attribute the sum to *one file*. Accepted as an extension
of the A6 metadata residual, at **Low** — it is a file size, never its content, and the same
information is available from the burst of `PUT`s that created it.

⚠ **HR #1 is untouched.** The relay is told the refs; it decrypts nothing, reads no manifest, and
derives nothing. Every ref is already a key it stores bytes under.

**Hardening in the same PR**, from that review: a malformed edge is now rejected rather than
silently skipped (a dropped declaration leaves live content looking orphaned — the loss direction),
every identifier is length- and charset-bounded, and a request's **total** refs are capped at 8 192.
⚠⚠ The last was a regression this PR introduced and a second review caught: a per-edge cap alone left
512 × 4 096 = 2.1 M refs, ~150 MB of JSON, in one authenticated request — a far cheaper lever on the
row count than the inflation named above. ⭐ Together these close **half** the residual: row *size*
and per-request volume are now deterministic, where before a 200-character holder hash was accepted.
The per-owner row *count* stays open, and stays with CR-5.

**Residual: Low**, unchanged.

*Amendment (content-plane-refcount.md CR-5, 2026-09-09): two routes that read and act on the edge
and ref tables.* `GET /sync/content/orphan-candidates` returns the owner's own contentIds that are
**described** and that no live edge names; `POST /sync/content/reclaim` frees the refs those
descriptions attribute to them.
⚠ **Both routes were removed in CR-2 B6** (2026-10-04, the B6 amendment in §8.3); kept as the record.

⚠ **The disclosure is the owner's own data, to the owner's own device.** Candidates are contentIds
the relay already stores per blob and already received on `PUT`; the owner is the verified token's,
never a body field, so no keyspace but the caller's is readable or reachable. ⚠⚠ No manifest is
read and nothing is decrypted — the relay computes the difference of two tables it was **told**.

⚠⚠ **`/sync/content/reclaim` is the second route in this project that frees a user's durable bytes,
and it is deliberately narrower than the first.** ST-3b's `/sync/content/delete` takes **refs** and
obeys; this takes **contentIds**, re-derives candidacy itself, and frees only what `content_ref`
attributes to them. So a client cannot widen the blast radius by naming a blob, and an edge that
landed since the candidate read is caught relay-side. Content the relay has no description for —
every byte uploaded before CR-4, the legacy manifest path, Fit — is **unreachable from this route by
construction**, which is the safety property rather than a gap.

⚠ It ships behind the same `reclamationDryRun` switch as the ST-3b sweep, so a deployment that has
not opted into byte deletion does not opt into this one.

**Residual: Low.** No new relay-visible identifier class, no decryption, no key-custody change; one
additional read of state the relay already holds, scoped to its owner, plus a delete primitive
strictly narrower than the one already shipped.

*Amendment (content-plane-refcount.md §6e, phases N0–N2, 2026-09-16): an age window on enumeration,
a holder-less form of `declare`, and `GET /sync/content/contents`.*

⭐ **The describe wire discloses strictly less than the edge it will replace.**
`POST /sync/content/declare` now also accepts `{"contents":[{"contentId","refs"}]}`, which writes
`content_ref` rows and **no `content_edge` row** — so for those entries neither a `holderHash` nor a
`propertyId` reaches the relay. `propertyId` in the clear is the one field that inverted the metadata
plane's posture (the CR-4 amendment above flags it as the opposite of `DataBlockPayload`, which hides
the property id inside the ciphertext), and it is on the wire only because an edge is keyed by it. The
ref set this form does send is the CR-4b disclosure already analysed at **Low**, unchanged in kind.
⚠ The edge half is untouched and clients keep using it — the disclosure *narrows* only when they stop,
which is a later phase, so this amendment records a ceiling coming down rather than one that has.

⚠ **`GET /sync/content/contents` reads the owner's own contentIds to the owner's own device**, paged,
with the owner taken from the verified token and never a body field. Same class as
`orphan-candidates` above and a wider set than it — every **described** contentId rather than only
the undeclared-by-any-edge ones — but every element is an identifier the relay was told on `declare`
and already stores, and no keyspace but the caller's is reachable. ⚠⚠ It answers *described*, never
*unreferenced*: under C′ the relay holds no reference graph, and "unreferenced" is a fact about live
rows that only a device has. No manifest is read and nothing is decrypted.

⚠⚠ **The age window is a withholding, not a disclosure.** Content **any** of whose blobs was touched
inside a 24 h window is excluded from both enumeration reads, because chunks are `PUT` before the
description lands and an upload in flight is otherwise indistinguishable from an orphan to a sweeping
device. ⚠ *Any*, not *all*: the latter expires at `firstChunkPut + window` and would offer a long
upload during its own upload. It is deliberately **not** applied to `reclaim` or `/sync/content/delete`: a file
uploaded then deleted carries a fresh `last_referenced_at`, and a window there would refuse exactly
the delete-driven reclaim that frees space at once. ⚠ Youth is a sound reason to *withhold* and never
a reason to *free* — `last_referenced_at` is refreshed by `get` as well as `put`, so a download looks
like an upload.

**Residual: Low**, unchanged. Additive routes and an additive request field, so no
`RELAY_PROTOCOL_VERSION` bump; one read of state the relay already holds, scoped to its owner, and no
new freeing primitive.

*Amendment (content-plane-refcount.md §6e, phase N1 — the reference handle, 2026-09-19).*
⚠ **Retired in CR-2 B6 (2026-10-04):** `content_reference` is dropped and the relay holds no handles —
see the B6 amendment above. Kept as the record of what was disclosed while it existed.

⭐ **What the handle adds is a COUNT, and nothing that says what is counted.** The `contents` form now
carries a required `referenceId`, stored in `content_reference(owner_id, content_id, reference_id,
last_hlc, last_declared_seq)`. The relay learns **how many live references name a content object** —
one more bit of shape than "this content is described" — and learns nothing about which entity, which
property, or which device holds any of them. ⚠ That is the field this phase *buys back*: the count is
what makes two live rows sharing a `contentId` (a conflict-split repair, a rename-vs-edit, dedup) hold
the bytes at two rather than one, and it replaces the holder graph that answered the same question by
naming holders.

⚠⚠ **The handle is opaque, random, and unkeyed, which is a deliberate choice against two weaker
forms.** A *derived* id (`H(holder‖property)`) would leak the grouping the wire exists to retire and
would move when the row moves; a *keyed* one could not survive a shared-realm key rotation. A random
handle needs no key to be opaque, and the relay never recomputes it — it stores and compares. ⚠ The
optional `hlc` stamp is an HLC the metadata plane already puts on the wire; it discloses ordering the
relay can see anyway.

⚠⚠ **A new inflation surface, answered the same way §9.4 answers the others.** Handle rows cost no
bytes, so the byte quota does not bound this table: a device can describe fresh random handles for one
`contentId` indefinitely. ⇒ a per-owner **row cap**, refused `507`, refused **whole** so a partial
write cannot leave content described-without-a-handle, and *not* applied to a re-describe of a handle
already held (which inserts no row, and refusing it would wedge a correct client's retry for ever).
⚠ What is **not** yet built, and is owed before N4 acts on this count: hitting the cap must also
**freeze byte frees** for that owner, and the freeze must **latch** — a rejected describe is the
relay's only evidence that its reference set is incomplete. Nothing frees on handle count today (the
reclaim is still edge-derived), so there is nothing to freeze yet; the prerequisite is recorded in
the route and in `content-plane-refcount.md`.

**Residual: Low.** One additional opaque identifier per described content and a per-content count,
both supplied by the owner's own devices and readable only within the owner's keyspace; no manifest
is read, nothing is decrypted, and no new freeing primitive lands with it.

*Amendment (manifest substitution, 2026-11-22; client-only, no wire, schema or relay change).*
⚠⚠ **A manifest was not bound to the id it was fetched by.** A content-plane manifest is a plain AEAD
under the realm identity key with no associated data, and its ref is replaceable (the 2026-11-01 note
above). A relay holding no keys could exchange two stored manifests, and a device asking for file A
received file B: the chunk AAD, the CEK wrap and the whole-file hash all bind to the manifest's **own**
`fileId`, so every gate passed for the wrong file. Reproduced on personal and shared realms, for
whole-file reads and streams. I2 did not hold against AD5 for this path.

- **The rule.** Every read that fetches a manifest by content id compares `manifest.fileId` with that
  id before using it (`ifManifestOf`): whole-file read, stream, chunk-ref lookup, resolvability check
  and share re-wrap. Both writers set `fileId` to the id the manifest is stored under, so a mismatch is
  never a legitimate state. The entity-block stream path holds the same rule by comparing the block's
  envelope-bound `targetEntityIdHash` with the entity asked for.
- **A refusal is an unavailable file.** Nothing is written, no partial file is left, and it is not read
  as a missing manifest: it starts no `ContentRepair`, no re-upload from `ensureContentOnRelay`, and no
  deletion. The relay must not be able to choose when a device uploads.

**Residuals:**

1. ⚠⚠ **A realm-key holder working with the relay can still forge a manifest with the right `fileId`.**
   The manifest is authenticated only by the shared realm key, so any holder can seal one naming
   content A and listing chunks of their choosing, and a reader accepts it as A. This includes a
   **removed member**: `decryptAndParseCipher` tries the retired keyring on manifests with no time
   rule, because a manifest has no HLC to judge by. In a shared realm this lets a **viewer** replace
   what other members read. RO-2/RO-3 authored blocks do **not** close it, because they cover
   `SyncBlock`s and a content-plane manifest is not one
   ([`shared-realm-read-only-members.md`](../proposals/shared-realm-read-only-members.md) §5, §7).
   **Residual: High for shared realms** until the selected design below ships; in a personal realm
   every key holder is the user's own device (A4 posture).
   *Selected design, not built (2026-11-22; decisions accepted 2026-12-07):*
   [`shared-realm-read-only-members.md`](../proposals/shared-realm-read-only-members.md) §10. A reader
   checks the manifest's bytes against a hash in the authored `SharedFile` row, rather than a signature
   on the manifest. It protects nothing until RO-3 enforces authored blocks, and the binding amendment
   lands with its phase MA-2.
2. **A relay can still deny.** It can withhold, corrupt or swap a manifest so the file is unavailable.
   Availability against AD5 was never claimed. A manifest that does not decrypt still reads as
   `UNKNOWN`, so `ensureContentOnRelay` on a device holding the bytes re-uploads them under the same
   id. That costs bandwidth and cannot change what any reader receives. **Residual: Low.**

*Amendment (key-scoped manifest copies, 2026-11-24, `shared-realm-lifecycle.md` §5.6 SL-3; no relay code change).*
A rotated shared realm holds a second copy of each live manifest at
`blob-sha256("tenshu/share/manifest/v1" ‖ LP(contentId) ‖ LP(keyTag))`, `keyTag` a domain-separated hash of the realm key
the copy is sealed under. **What the relay learns from these refs:** an opaque address per (content, key). It cannot
compute `keyTag`, so it cannot derive the address from a content id, tell which content or key a copy belongs to, or link a
copy to that content's original or to its copies under other keys **by address**. ⚠ It can link them by **side channel**:
a copy has about the same length as its original (same chunk list), the owner uploads all copies in one burst right after
a rotation, and a reader that misses the original fetches the copy next. That tells the relay "this realm rotated and holds
about this many live files", which the rotation's records and the original manifests already tell it. Accepted, **Low**.
A copy is opened under its own key only and must name the content asked for (`ifManifestOf`,
`aKeyScopedCopyServedForOtherContent_isRefused`), so this entry's substitution residual is unchanged: a holder of that key
can still forge one. Residual 1 below is unchanged too: a reader tries the original first, and a removed member with the
relay can forge that one under the retired key, but a relay that withholds the copy forces the same fallback whatever the
order. The new prefix joins `DERIVED_REF_DOMAINS`, so an upload of a copy's public hash input cannot freeze
its address (`aKeyScopedManifestRefPreimageDoesNotFreezeTheCopy`). Only a key holder can compute that input, so on a relay
without the prefix the exposure is a current member, writing before SL-1's guard is deployed, keeping a later member from
opening one file. It ships with that guard's relay deploy, which precedes clients.


**T-R-10. File-modification history: one `Eager` block per file change.**
Actors: AD5. Invariants: I1 (E2EE), I2 (integrity), I6 (relay learns no
user-data semantics). Assets: A5 (user data), A6 (metadata).
*Amendment co-lands with
[`file-service-history.md`](../proposals/file-service-history.md) Phase 2
(emit hooks) per House Rule #2.* Every File write op now emits a
`FileModification` (`Syncable(Eager)`) — `Created` on create,
`ContentChanged` on overwrite, `Renamed`/`Moved` on a same-/cross-parent
move — synced as an ordinary `SyncBlock` on the existing ordered drain.
- **Payload is fully inside the ciphertext (unchanged wire shape).** Every
  identifying field (`fileId`, `deviceId`, old/new name, old/new parent
  path, `manifestId`, `timestamp`) lives in the encrypted body, exactly
  like `DataBlockPayload` (T-R-08). Relay-visible wire metadata is
  unchanged: `(blockId, ownerId, hlc, encryptedPayload,
  targetEntityIdHash?)`. The relay does not learn that a block is a
  modification, which file it concerns, or what changed.
- **New leak: per-modification cadence.** The relay observes one
  additional small block per file change, so the *count* and *timing* of
  modification blocks per realm is in the clear — a finer-grained view of
  write activity than the pre-history model (which emitted only the file
  block itself). This is traffic analysis over opaque blocks, not content
  disclosure; it falls under the metadata exposure already accepted for
  AD5 (A6), extended by the per-modification timing dimension. It is the
  same *shape* as T-R-09's per-open fetch-timing residual.
- **Zero-trust unchanged (House Rule #1).** Encryption happens on Control
  before the block is queued; the relay only ever sees opaque ciphertext.
- **`AccessedFileModification` deliberately excluded from v1** precisely
  because a per-open emit would worsen this cadence leak to one block per
  file *read* (`file-service-history.md` §2.3); if ever added it must be
  local-only (skip sync) and opt-in.
- **Retention (§4.6, landed) reuses the existing tombstone surface.** The
  per-file cap trims over-cap rows by emitting ordinary `DeleteBlock`s
  (`targetEntityType = FileModification.ID`) — no new wire shape, the same
  tombstone mechanism as file/device deletes (ADR 0006). It adds a *bounded*
  delete cadence (at most one trim per over-cap write) in the same A6 metadata
  class as the emit cadence above; the cap also *reduces* total modification
  volume the relay stores. No separate amendment.
Residual: **Low–Medium** for A6 metadata under AD5 (a passive relay learns
write cadence over opaque blocks); **Low** for A5 confidentiality +
integrity (payload + integrity stay client-side, identical to T-R-08).
Mitigations (block batching, decoy emits, padding) are the same set
spec'd for the blob channel (T-R-09 / [ADR 0017](../adr/0017-file-content-two-plane-channel.md)
*When to revisit* #1) and not built in v1; if T-R-09's residual becomes
unacceptable, the modification cadence joins the same mitigation track.

**T-R-11. Delta-batch container blocks (task-scoped sync lane).**
Actors: AD5. Invariants: I1 (E2EE), I6 (relay learns no user-data
semantics). Assets: A5 (user data), A6 (metadata).
*Amendment co-lands with the TS-1 wire primitive
(`core-background-processing.md` §10.2) per House Rule #2; the sender-side
lane arrives in TS-2+.* A new `SyncBlock` payload variant,
`DeltaBatchPayload` — a container of per-entity `SyncDelta`s, each
with its own HLC — joins `DataBlockPayload` / `FileContentManifestPayload`,
so one bulk-task checkpoint rides the mailbox as one block instead of N.
- **Everything new lives inside the ciphertext.** The variant discriminator,
  the delta list, each delta's HLC, per-delta `propertyId`, and per-delta
  `targetEntityIdHash` are all inside the encrypted payload. Relay-visible
  wire metadata is unchanged: `(blockId, ownerId, hlc, encryptedPayload,
  targetEntityIdHash?)`. The relay cannot distinguish a checkpoint block
  from any other block.
- **Per-delta target hashes move INSIDE the ciphertext.** A container block
  sets the wire-level `targetEntityIdHash` to null (§10.2 D2) — the relay
  sees strictly *less* per-entity routing metadata than for the equivalent N
  standalone blocks (which each expose one opaque hash). Consequence: lane-
  carried entities are not addressable via `fetchEntityBlocks`; receivers
  persist rows on ingest, and on-demand *content* stays manifest-addressed
  (unchanged).
- **Cadence leak strictly improves.** This is the "block batching"
  mitigation T-R-08/T-R-09/T-R-10 name for the A6 write-cadence residual: a
  bulk import that today emits N blocks (N observable count/timing data
  points) emits ~N/500 container blocks. Block *size* becomes a weak proxy
  for batch size, bounded by the sender-side caps (500 deltas / 256 KiB —
  §10.3); size variance over opaque ciphertext is within the A6 exposure
  already accepted for AD5.
- **Format compatibility, not security.** A pre-TS-1 peer parses the
  unknown payload type to null and drops the block — no crash, no misapply,
  but silent row loss on that peer; handled by the `TENSHU_STORAGE_FORMAT_
  VERSION` lockstep bump between clients (House Rule #9), not by this
  model. ⚠ Since E2e the relay's 426 gate plays no part in this: it reads
  `RELAY_PROTOCOL_VERSION`, its own wire contract, and never the payload
  version (`core-schema-evolution.md` §7.5/§7.8).
Residual: **Low** for A5 (payload confidentiality/integrity identical to
T-R-08); A6 metadata exposure *reduced* relative to the pre-lane baseline.

**T-R-12. Client-triggered relay memory exhaustion via unbounded history read.**
Actors: AD4 (an authenticated realm device, malicious *or* merely reset).
Invariants: I6. Assets: availability — **for every tenant, not only the
requesting one**.
*Amendment co-lands with the `/sync/changes` page cap per House Rule #2.*
`getChanges`/`getTombstones` answered "every row with `seq > since`" in one
response, materialising the result set in heap before serialising it. A device
whose cursor is 0 — a fresh install, a store wipe, or simply a client that
sends `since=0` — therefore asks the relay to hold that owner's **entire
history** at once. Cost is a function of history length, which the requester
controls by writing.
- **Observed, not theoretical.** On 2026-07-29 a 49 070-block / 244 MB history
  met a relay whose ergonomic max heap was 242 MB: every pull died with
  `OutOfMemoryError` after ~15 s of saturated CPU. The requesting device read
  the 500 as "relay unreachable" and left its cursor at 0, so it re-asked every
  tick — an unintentional but self-sustaining loop.
- **The tenant boundary is what makes this a threat, not just a bug.** The
  relay is single-process and (on the deployed droplet) single-core, so one
  owner's unservable pull degraded *unrelated* owners' requests to 15-second
  responses. Authentication does not mitigate it: any admitted device can reset
  its own cursor, and `since` is client-supplied.
- **Defense.** Responses are capped at `SYNC_CHANGES_PAGE_LIMIT`
  (`platform/core-common/.../RelayProtocol.kt`), so peak response memory is a function
  of that constant rather than of history length; clients walk the backlog one
  page per tick. Container heap raised off the 25% ergonomic default
  (defence-in-depth only — the cap is what bounds the cost). No confidentiality
  or integrity delta: the relay still stores and serves opaque ciphertext
  (House Rule #1), and pagination changes only how much of it moves per
  response.
- ⚠ **Not a rate limit.** A client may still request pages in a tight loop; the
  cap bounds the cost of *one* response, not of a determined caller. Per-device
  request throttling remains unbuilt and is the correct home for that (the
  published-share transfer caps in `drive-folder-link-sharing.md` D9 are the
  nearest existing precedent).
Residual: **Low** for the accidental case (the observed one, now bounded).
**Medium** for a deliberately abusive admitted device until request throttling
exists — bounded in practice by the trusted-device set (a realm's devices are
admitted by its owner, ADR 0007).

**T-R-13. The client-driven content delete is aimed at another owner, or at live content.**
Actors: AD1, AD3, AD5. Surfaces: 3. Assets: A5.
⚠ **Retired by CR-2 B6 (2026-10-04):** `POST /sync/content/delete` and `/sync/content/reclaim` are
removed and no client frees content; see the B6 amendment in §8.3. Kept below as the record of what the
route permitted while it existed.
`POST /sync/content/delete` (ST-3b, `drive-upload-stop-and-reclamation.md` §4.4) lets an owner's own
device name content refs to drop. It is the only per-file reclamation House Rule #1 permits — the
relay cannot know which blobs a deleted *file* orphaned, so the client, which holds the plaintext
manifests, decides and the relay obeys.

*Cross-tenant.* `ownerId` is taken from the verified device JWT and **never** from the request body,
which carries no owner field at all. A ref belonging to another owner is silently skipped, so the
response is also not an existence oracle for other tenants. Same scoping rule as `PUT`/`GET`
`/sync/content/{ref}`; pinned by `delete_cannotReachAnotherOwnersContent`, which was verified to
fail against a deliberately body-trusting implementation.

*Self-inflicted.* ⚠⚠ A device **can** destroy its own owner's live content, and for most owners the
relay holds the only durable copy (content is `OnDemand`; a device's local plaintext is an evictable
cache). The relay cannot validate the claim "nothing references this any more" — that is precisely
what House Rule #1 denies it. So the blast radius of a client bug is the owner's own files, and the
correctness burden sits entirely on the client's orphan computation. ⚠ A compromised *admitted*
device therefore gains a data-destruction capability it did not previously have; it already had
`DeleteFile` over the metadata plane, so this widens the consequence (bytes, unrecoverable) rather
than the reach.
Residual risk: **Low** for cross-tenant. **Medium** for a compromised or buggy owner device, and
explicitly accepted: the alternative is no per-file reclamation at all (§4.4).

**T-R-14. One party fills the relay-wide storage ceiling and blocks everyone's uploads.** *(added 2026-11-06)*
Actors: AD2, AD3. Surfaces: 3. Assets: A5 (availability only).
`STORAGE_CEILING_GIB` (`StorageCeiling`, `docs/how-to/relay-storage-ceiling.md`) is the operator's
cost brake: past it, a new content `PUT` or share create gets `507` + `storage_ceiling`, for every
owner. That makes "fill the relay" a denial of service against all users' **new** uploads. Nothing
already stored is lost or hidden: reads, sync, and re-uploads of refs the owner already holds are never
refused, and the ceiling decrypts and inspects nothing (House Rule #1: it sums `byte_len` and declared
share-chunk counts, both already relay-visible).

*Cost of the attack.* Each verified Free account holds at most 5 GiB (the per-owner quota), so filling
a ceiling of C GiB takes C / 5 verified email addresses. Commerce's `SIGNUP_LIMIT_PER_DAY` /
`SIGNUP_LIMIT_TOTAL` cap how fast those can be minted, and counts only **verified** accounts, so a
flood of code requests cannot close sign-ups either.

*Share links.* Their bytes are charged at create, at the 8 MiB per-chunk cap, an upper bound because
chunk sizes are never indexed. ⚠ Shares are still **not** counted against the per-owner quota
(`docs/tech-debt.md`), so until that lands one entitled owner can consume ceiling headroom through
shares alone. The ceiling bounds the bill regardless; it is availability that this residual affects.

Residual risk: **Medium**, accepted. A full relay is an outage of new uploads, visible in the log
(`Storage ceiling reached`), and the operator's remedy is to raise the ceiling or take the abusive
accounts down. Without the ceiling, the same attacker gets an unbounded storage bill instead.

**T-R-15. Request bodies of any size exhaust the relay's memory.** *(found and fixed 2026-11-25)*
Actors: anyone at all for the unauthenticated routes; AD2–AD5 for the rest. Surfaces: 3.
Assets: availability (the one relay process). Invariants: I6.
Ktor reads a whole request body into memory before a handler sees it, and neither Ktor nor Netty has
a limit of its own. The only bound anywhere was the proxy's `request_body max_size`, 256 MB, sized
for the largest content chunk and applied to every route alike. So any route that parses JSON, the
unauthenticated ones included (`/sync/pairing/*`, `/sync/admit-device`, `/sync/invite/done`, and
`/sync/account/closure`, which read its body before checking anything), buffered whatever it was
sent. A handful of concurrent bodies of that size is an `OutOfMemoryError` for every realm.
Defense: **a limit per route, small unless named large** (`RequestBodyLimits`). Every route reads at
most 256 KiB. Seven are named with more: a content or share chunk (16 MiB, twice what those routes
accept, so their own refusal still answers a modest overshoot), a content description, reap list or
share descriptor (4 MiB), and a pushed block or tombstone (64 MiB). A declared `Content-Length` over
the limit is a `413` before a byte is read; a body with no declared length is cut off at the limit
while it streams. The proxy's cap drops to 64 MiB, the largest of them (pinned: the test reads the Caddyfiles).
⚠ The default is the point: a route added later is bounded without anyone remembering to, and the
failure of forgetting is a `413` in that route's first test. The table is keyed on the route
*template*, so it reads no request path (`RouteTemplateLogging`), and `RequestBodyLimitsTest` fails
if an entry stops naming a route the relay serves.
Residual risk: **Low for an anonymous caller. Medium, unchanged, for an authenticated one.**
(1) The push limit is deliberately generous: no client-side maximum block size is specified, and a
block refused for size can never sync. A free realm's device can still send many 64 MiB pushes at
once, or store tombstones without a count or quota bound; that is authenticated abuse this entry
does not close. (2) A share descriptor's `chunkHashes` is now bounded by the 4 MiB body, not by a
count. (3) Per-IP concurrency is still not limited at the proxy.
⚠ Operationally: **no `RELAY_PROTOCOL_VERSION` bump.** The relay enforces its limits by itself;
the Caddyfile change is defence in depth and reaches a box only when it is copied there by hand.
⚠ *Amended 2026-12-09:* residual (1)'s read side — a few large stored blocks turning one pull into
gigabytes — is closed by **T-R-16** (b).

**T-R-16. One cheap request stalls or exhausts the relay for every realm.** *(adversarial review, found
and fixed 2026-12-09)*
Actors: AD2–AD5 holding any registered device, a free realm's included (realm creation is open); for
(c) anyone. Surfaces: 3. Assets: availability (the one relay process). Invariants: I6.
The relay is one process over one SQLite connection behind one lock, which every request takes, JWT
checks included. Four paths turned a small request into minutes of that lock or gigabytes of heap:
- (a) **A content PUT held the lock across its object-store I/O**: the 8 MiB byte write and, for a
  body that is not a chunk, a full GET of the stored blob to check immutability (T-R-09). A stream of
  40-byte PUTs aimed at existing chunk refs queued every tenant. Account erasure also listed the
  owner's whole object space (`deleteByPrefix`; on the file store, every owner's) under the lock, once
  per 1 000-ref batch.
- (b) **Log reads were capped by rows, not bytes.** A block or tombstone may be 64 MiB (T-R-15), so a
  500-row page from cursor 0 could be 32 GiB, read under the lock and copied again to serialize;
  `/sync/fetch-entity-blocks` had no cap at all.
- (c) **The genesis and pairing caps used Ktor's `RateLimit` plugin**, whose registry has no size bound
  (an entry and a waiting coroutine per key for up to an hour) and which keyed on the full address, so
  one IPv6 /64 both bypassed the caps (filling `MAX_LIVE_HUB_OFFERS`, T-P-18) and grew the heap.
- (d) **A share's `chunkCount` had no upper bound.** The GC, a takedown and closure each build one key
  per declared chunk; `2e9` is an `OutOfMemoryError` on every pass, and closure deletes the row only
  after its bytes, so every commerce re-post hit it again.
- (e) **The auth-failure budget (`AuthFailureLimiter`) counted only header-less requests.** A bad
  signature, an unknown device and an expired token answered `401` uncounted — so the storm it was
  built for (a device whose registration is gone) never spent it, and a forger replaying signatures
  against a known device cost an Ed25519 verify each. Yet a spent budget refused every token from that
  address *unverified*: anyone sharing a victim's public IP (CGNAT, a café) locked it out with a few
  hundred header-less requests an hour. It also keyed IPv6 per address.
Defense: (a) the bytes move out of the database lock (`SqliteContentBlobStore.store`): the
immutability check runs under a per-`(owner, ref)` lock instead, so two PUTs of one ref still cannot
race past it; the quota check and the deletion-queue dequeue run under the database lock *before* the
write, and the commit re-dequeues, **re-checks that the bytes still exist** and re-checks the quota
under it. The existence check is what keeps "never an index row without bytes": the drain and closure
delete while holding that lock, so the answer cannot change before the row commits, and a PUT whose
bytes were reclaimed in flight fails and is retried. (On S3 that existence check is a network round
trip, so it runs only when a deleter bumped `RelayDatabase.contentByteDeletions` since the PUT
started; every deleter bumps it first.) The commit also refuses an owner erased in
flight (`erased_realm`), whose prefix delete could otherwise remove bytes under a fresh row. Only a
*new* ref is refused by the commit's quota re-check: a growing re-PUT has already replaced its bytes,
so it commits and the owner overshoots by at most what concurrent PUTs passed the first check with —
refusing it would leave the index naming the old length for the new bytes, uncounted. Erasure lists
the owner's prefix once, after its ledger is empty, outside the lock. (b) The durable mailbox stops a page at `SYNC_LOG_PAGE_BYTES`
(32 MiB) of stored envelopes as well as at 500 rows, always taking one row so a page progresses;
`hasMore` stays exact. ⚠⚠ An entity fetch is **never** cut: older blocks are not superseded by newer
ones (property-level updates; a file's content manifest is found only through this call), so a
history past `ENTITY_FETCH_BYTES` (128 MiB) is refused with `413` rather than served partial.
(c) Genesis, pairing and hub-offer are on `ClientRateLimiter` (LRU-bounded, IPv6 keyed per /64), like
the recovery challenge. (d) `chunkCount` is capped at 131 072 (256 GiB at the sharer's 2 MiB chunk),
and `chunkHashes` may not outnumber it. (e) Every `401` the authenticator gives is charged to the
address (IPv6 per /64). ⚠⚠ **A token naming a registered device is always verified**, whatever the
budget says: every way of answering one unverified is a lockout lever for whoever shares its address
— an over-budget IP refusing all tokens costs the whole address, and a bucket per *claimed* device
(tried, and dropped in review) lets a peer forging one device's `(iss, sub)` keep that device out.
The storm the budget was built for names an *unknown* device, which costs a registry lookup and
never a signature check, so its crypto cost is gone without any skip. Past the budget the answer is
the same `401` (never `429`) plus `Retry-After`.
Pinned by `ContentPutOutsideTheLockTest`, `SqliteSyncMailboxTest`, `GenesisRateLimitTest`,
`ShareRoutingTest` and `JwtAuthFailureAccountingTest`.
Residual risk: **Medium**, unchanged where it was accepted. (1) A non-chunk PUT to a stored chunk
still reads the whole blob — no longer under the shared lock, but it remains an 8 MiB read for a
40-byte request, bounded only by the owner's own request rate. (2) The tombstone GC still parses each
target's winning envelope (`tombstoneIndex`), and tombstones still have neither a size below 64 MiB
nor a count or quota bound (T-R-15 residual 1). *Decided 2026-12-09:* not bounded on their own. A refused
tombstone is a delete that never reaches the other devices, and a large folder's cascade is legitimately large;
the tombstone log is part of the delivery log (tier 1), which has no per-owner budget at all, so a bound belongs
to the log as a whole (`retention-quota-model.md`), with the relay-wide storage ceiling covering exhaustion meanwhile. (3) The in-memory mailbox cuts pages by rows only;
it is not a production backend. (4) An entity history past 128 MiB is refused outright: the failure is visible, but that entity
cannot be fetched by this call at all. (5) A forger replaying bad signatures against a known device costs the relay one Ed25519
verification per request, bounded only by its request rate, like any other authenticated work; an
unknown-device claim costs a registry lookup under the database lock. Route-level `401`s outside the
authenticator are not charged.
⚠ Operationally: **no `RELAY_PROTOCOL_VERSION` bump.** A forward or backward log page already
reports a cut through `hasMore`; the legacy `/sync/tombstones` reader infers a cut from the row count,
so a byte-cut page there only delays the rest to its next pull.

**T-R-17. A dropped body stays on disk (found and fixed 2026-12-09, adversarial review).**
Actors: AD5 and anyone holding a copy of the relay's database file or a backup of it. Assets: the ciphertext of
data its owner deleted (A1–A4 stay encrypted; what fails is the retention promise, `retention-quota-model.md`).
The SQLite mailbox's body drop only set `sync_block.body_dropped = 1` and masked the payload on read: the whole
encrypted block stayed in the row, in the file and in every backup, and freed no disk. The in-memory backend did
drop it, so the two disagreed.
Defense: a drop **rewrites the row's envelope without its ciphertext** (`SqliteSyncMailbox.dropBodiesFor`,
`body_dropped = 2`); rows a pre-fix relay only flagged are rewritten once at startup
(`scrubLegacyDroppedBodies`, found through a partial index, migration 5); and `PRAGMA secure_delete=ON` makes
SQLite zero the pages a rewrite or delete frees, which also covers erasure and every other relay table.
Pinned by `SqliteSyncMailboxTest`, which checks the raw row and searches the database file's bytes for the
payload after a checkpoint; each of the three parts alone turns it red when removed.
A row whose envelope does not parse is skipped and logged, never allowed to stop the relay starting.
Residual: **Low.** (1) A backup taken before the drop keeps the ciphertext until it ages out. (2) WAL frames
written before a checkpoint can hold the old page until the WAL is reused. (3) Content bytes live in the blob
store, whose deletion is the content plane's (T-R-18). (4) Costs, accepted: `secure_delete` adds a write per
freed page on every delete, and a drop now parses and rewrites each of the entity's rows under the database lock
where it was one `UPDATE` (lock latency proportional to that entity's history). (5) An unparseable row keeps
its ciphertext; it already fails its owner's reads.

**T-R-18. One edge-only content stops an owner's deletions for good (found and fixed 2026-12-09, adversarial review).**
Actors: AD2–AD4 (the owner's own devices), or no attacker at all. Assets: storage cost and the quota (A29's
promise), and the retention promise for freed content.
The drain of `content_free_queue` (`ContentReclaimJob.drain`, which the armed sweep also uses) stopped
**every** deletion of an owner while any content had an edge and a stored manifest but no description. That
pause protects the operator's one-off reclamation of *undescribed* blobs from a declaration in flight, but it
also held back the sweep's frees, and nothing ever ends it: a content whose describe was lost, or one made that
way on purpose, paused the owner's deletions for ever. Freed bytes are **held**, added to the quota instead of
charged, so the owner could delete, upload again, and repeat. And a GET took a queued ref back out of the queue,
so held bytes became kept bytes: several times the quota, kept for good.
Defense: each queue row records its **origin** (`FreeQueueOrigin`: `free`, `operator`, `erasure`; migration 6).
(1) The edge-only pause holds back only `operator` rows, and legacy rows of unknown origin. A freed ref was
described by content that now has no edge and no description; an in-flight declaration of other content cannot
name it (refs are per content key), and re-declaring the freed content itself is a revive, which re-PUTs a
queued ref. (2) A read rescues only an `operator` row (its blob was merely undescribed, and a read is evidence
it is live). A freed or erased ref is still served to a stale reader, but stays queued and is deleted.
Pinned by `ContentReclaimJobTest` (a freed content drains beside an edge-only one, an operator row still pauses,
a read leaves a freed ref queued, a legacy row is treated as an operator row), each mutation-checked.
A free also turns an operator row for the same ref into a free row, since the ref it just took the description
from is not "maybe live"; and a read of a freed ref whose byte delete failed never restores its index row.
Residual: **Low.** (1) Queue rows from before migration 6 behave as before until drained or read. (2) An
edge-only content still pauses the operator's reclamation, which is a supervised one-off. (3) Held bytes are
uncharged until the next sweep run drains them, so an owner can exceed the quota by what one sweep period frees.

### 8.4 Client device

**T-C-01. Lost/stolen locked device.**
Actors: AD1–AD3. Invariants: depends on platform.
Defense: Keystore-backed keys are protected by device lock (TA2). Plaintext in app storage is
encrypted at rest under a keystore-resident key. File-level keys are not present in plaintext
anywhere on disk.
Residual risk: **Low** for modern platforms with hardware-backed keystores. **Medium** for platforms
without (document which are supported and which aren't).

**T-C-02. Lost/stolen unlocked device.**
Actors: AD1–AD3. Invariants: I1, I2 for this user.
Defense: Outside the protocol's control while the device is unlocked. Mitigation: user revokes the
device from another realm device, triggering epoch rotation (§8.5 T-K-01). Remote wipe if the OS
supports it.
Residual risk: **High** until the user notices and revokes. Any data accessed by the attacker is
already exfiltrated.

**T-C-03. Rooted/jailbroken device running the app.**
Actors: AD3, AD4. Invariants: I1 on that device.
Defense: Limited. Root-detection heuristics can refuse to run, but are bypassable. The core claim is
that *the un-rooted device's data* is still safe — a rooted realm device is equivalent to a
compromised member (T-P-05), and the defense is revocation + rotation.
Residual risk: **Accepted.** Rooted devices are explicitly untrusted by the core security stance.

**T-C-04. Plaintext leakage to OS backups (iCloud / Google Drive).**
Actors: AD4, AD5.
Defense: App storage is marked "do not back up" on platforms that support the flag (
`NSURLIsExcludedFromBackupKey` on iOS; `android:allowBackup="false"` on Android); keystore items are
by default excluded from cloud backups on both major mobile platforms.
Residual risk: **Low** if the flags are correctly set. This is a checklist item for the
implementation, not a protocol defense.
*Amendment (iOS shared replica, [`ios-shared-store-sqlite.md`](../proposals/ios-shared-store-sqlite.md),
D3/D3b, S0b-4, 2026-11-01):* until this change no iOS code set `NSURLIsExcludedFromBackupKey` on the
route-1 replica, so the checklist item above was not met for it on iOS. On every build since B.22
(2026-11-05; there is no switch), the replica's `replica/` directory carries the flag, asserted and
read back at every open (no store is handed out without it), and so do `files/` (`IosFileDatabase`),
`upload-staging/` and the HLC watermark `sync-hlc/` in the same container (best effort, retried at
the next open), which had the same gap. The flags are asserted on a **locked** phone's open too,
from the first unlock on (a background wake's open; only before the first unlock are they
deferred). ⚠ **What is not covered:** an old file store found at launch (`objects/`) and the
`replica-legacy.removing-*` directory it is renamed into keep the container's defaults for the
short time until the background delete removes them; and a `sync-hlc/` made again by a raise
between two opens is flagged only at the next open.
*Amendment (2026-11-05, privacy policy `2026-11-05`):* also outside the flags, because they live in
each app's own sandbox and not the App Group: Fit's workout outbox and in-flight recording journal
(route, steps, strap heart rate, and workouts promoted from Timeline traces, until saved — held
for as long as Control has no realm; never HealthKit data), Timeline's in-progress move journal
and its Wi-Fi network→place map, Calendar's mirror digests, and settings flags (`NSUserDefaults`,
including Control's app lock and install sentinel). They go to the device backup without
app-level encryption: an encrypted backup protects them, an unencrypted local (Finder) backup
holds them in plaintext. The policy discloses them (`docs/tech-debt.md`).

**T-C-05. Plaintext leakage to OS crash reports, logs, accessibility APIs.**
Actors: AD4, AD5, AD3.
Defense: Do not log plaintext. Mark sensitive views as non-screenshottable on platforms that support
it (`FLAG_SECURE` on Android; `UIScreen.isCaptured` handling on iOS). Do not expose plaintext to
accessibility services beyond what's necessary for screen readers.
Residual risk: **Low** if implemented. High-risk screens (recovery code display, pairing approval
with SAS) must enforce this.

**T-C-06. Plaintext in app caches, thumbnails, temp files.**
Actors: AD1–AD4 with on-device access.
Defense: Cache files use the same at-rest encryption as primary storage. Thumbnails of encrypted
content are themselves encrypted. Clipboard operations of sensitive content auto-clear after a short
timeout (the recovery phrase on the apex; a copied pairing code, T-P-19).
Residual risk: **Low** if implemented.

**T-C-07. Shoulder-surfing the recovery code.**
Actors: AD1–AD2.
The recovery code is shown once at signup. An attacker behind the user reads it off the screen.
Defense: Recovery code display screen uses `FLAG_SECURE`/equivalent. A "cover to reveal" interaction
hides the code by default. The user is prompted to explicitly confirm they've stored it before the
flow proceeds.
Residual risk: **Low** given the UI treatment.

**T-C-08. Wrapped master keypair lifted from web IndexedDB.**
Actors: AD1–AD4 with read access to the apex origin's IndexedDB
(physical access to an unlocked browser profile, malicious extension
with `indexedDB` permission, profile sync to a compromised account).
Assets: A1.
On web, the apex caches A1 wrapped under a WebAuthn-PRF-derived key in
the `tenshu-sdk-master-keys` IDB (per
[`docs/web/architecture.md`](../web/architecture.md) §4.4). An attacker
who reads the wrapped blob without also extracting the wrap key obtains
ciphertext + 24-byte nonce + 16-byte Poly1305 tag — useless without the
PRF output, which only the user's authenticator can produce on a
matching `navigator.credentials.get()` ceremony bound to the apex
origin.
Defense: The wrap key derives from the WebAuthn `prf` extension's
per-credential output, not from anything stored on the device. Rotation
of the wrap key ≡ rotating the underlying passkey credential (which is
authenticator-bound). The blob is XChaCha20-Poly1305 with a 32-byte
key; even with full ciphertext access, the attacker faces a
brute-force search over 2^256.
Residual risk: **Low.** Read access to the IDB without the user's
authenticator gives ciphertext only. The attacker must additionally
either (a) trigger a passkey ceremony at the apex origin (requires
user presence + UV) or (b) compromise the authenticator hardware.
Both reduce to the existing physical-access / authenticator-compromise
threat surface.

**T-C-09. Persistent cleartext materialised entity/relation store on disk
(Android/Desktop/iOS).**
Actors: AD1–AD4 with on-device storage access. Assets: A5/A6 (folder/file
structure + metadata).
Per [`core-sql-persistence.md`](../proposals/core-sql-persistence.md), the
proxy's materialised entity/relation state moved from an in-memory
`ObjectStore` to a durable `SqliteObjectStore` (a single-table SQLite
blob-KV, Android + Desktop). That state — folder/file structure, sizes,
relation graphs — therefore now **persists to disk in cleartext**, where
before it was in-memory only and lost on process death. This is **not** a
relay/wire change: no new block shape, no protocol change, **A1–A4 and A9
are untouched** (those govern keys + relay ciphertext; this is purely
local materialised state derived from the authoritative relay block log).
House Rule #2's relay/protocol trigger does not fire; this entry is the
voluntary at-rest documentation the proposal commits to. On iOS the same
single-table blob store is `replica/objects.db` in the App-Group container
(A5 SQLite amendment), on every build since B.22, under
`CompleteUntilFirstUserAuthentication` and excluded from backup.
Defense: this is *consistent with the existing posture* — the
`FileDatabase` file-byte blob store already persists file bytes in
cleartext locally and relies on the same protection class: OS/device-level
storage protection (platform full-disk encryption, app-private storage
directory, `allowBackup=false` / `NSURLIsExcludedFromBackupKey` per
T-C-04, device lock per T-C-01), not app-level encryption. Lost inbound
state self-heals (re-pulled from the relay block log on next sync); the
only durability-critical content is the not-yet-pushed outbound
`PENDING_BLOCKS` tail, whose loss window the transaction-boundary flush
barrier bounds to one in-flight transaction.
Residual risk: **Low** on modern platforms with hardware-backed full-disk
encryption + device lock — same class as T-C-01 / T-C-06, and no worse
than the pre-existing `FileDatabase` surface (file *bytes* are strictly
more sensitive than structure metadata). Whether to additionally encrypt
this local DB at the app layer (SQLCipher, or master-key-wrapped blobs)
is an explicit **open decision** tracked in §11a — deliberately taken
*jointly* with the `FileDatabase` encryption decision so the two
same-class surfaces do not diverge.

**T-C-10. Cross-app read visibility of realm Device names via `FileModification.Device`.**
Actors: AD3/AD4 — a co-installed (or compromised) client app on a realm device. Assets: A6
(metadata — device names).
[`core-reference-property.md`](../proposals/core-reference-property.md) adds a
`FileModification.Device` *reference value property*: the FileDetailsScreen activity list
resolves each modification's `deviceId` to the authoring `Device`'s name ("modified on
iPhone"). Any app that declares/reads the relation (Drive, via the `:drive-shared`
identity-service opt-in) thereby gains read visibility into the realm's `Device` *names* — a
capability expansion, **not** a relay/wire change: resolution is a local `Database.getData`
at the proxy, no new block shape, no protocol change, **A1–A4 and A9 are untouched**. House
Rule #2's relay/protocol trigger does not fire; this entry is the voluntary capability
documentation the proposal commits to.
Defense: device names are already user-facing labels carried in `Device` entity blocks —
encrypted to the relay, plaintext only to the realm's own proxy and apps (§4, §5 A6; since F7
the pairing name is sealed too, T-P-16) — and in a **single-user** realm every device belongs to that one user —
so the relation only surfaces the user's own data to the user's own apps. The proxy still
mediates access (no client reads the store directly); the relation resolves only entities
already local to the realm.
Residual risk: **Low** for single-user realms. **Revisit before shared/multi-user realms
ship:** there, file attribution would let one realm member infer *another* member's device
names, at which point the relation needs a per-member access gate — tracked alongside
`file-service-history.md` §4.5 (attribution) and T-R-09's attribution residual.

**T-C-11. Same-user malicious app connects to Control IPC (desktop).**
Actors: AD3 — a co-installed but untrusted process running as the user. Assets: A1 (by
extension), A14. Invariants: I1, I3.
A non-Tenshu binary opens a connection to `~/.tenshu/ipc.sock` (on Windows the same AF_UNIX
socket under `%USERPROFILE%\.tenshu` — there is no named pipe, `desktop-ipc.md` §4)
and sends a forged `Hello` block claiming to be a known Tenshu `AppId`. The
filesystem-permission posture (`700` on `~/.tenshu/`; on NTFS an owner-only DACL — user, SYSTEM,
Administrators — checked and repaired by `SocketDirectory`) blocks cross-user but not same-user
processes. On a signed macOS install the socket is in the App Group container instead; the
cross-user posture is unchanged there (`~/Library/Group Containers` is `700`, and the container
itself is `700` once `containermanagerd` owns it), and same-user reachability is unchanged too.
Defense: peer-credential check per [
`docs/protocol/desktop-ipc.md`](../protocol/desktop-ipc.md) §3 step 2. Control resolves
the connecting PID's binary path via `SO_PEERCRED` (Linux), `LOCAL_PEERPID` (macOS), or
`SIO_AF_UNIX_GETPEERPID` (Windows), reads its code-signing identity, and verifies it
matches a publication held by the local Rei source. The hello `AppId` must agree with the
peer-credential identity (A14) — discrepancy is a hard reject.
Residual risk: **Low** with peer-credential checks enforced; **High** without them. Open
edge cases (cache warmup before publication is observed, signature-change-on-update, the
Windows peer-PID race where `SIO_AF_UNIX_GETPEERPID` may return a PID whose process
has exited) tracked in [`tenshu-rei.md`](../proposals/tenshu-rei.md) §5.F.49. ⚠ The macOS
verifier uses the audit token, not the pid, so the race does not apply there.
**Windows (2026-11-10, `WindowsPeerCredentialVerifier`;
[`desktop-windows-port.md`](../proposals/desktop-windows-port.md) §3.2, D1):** the peer is identified by
the **MSIX package identity of the process holding the socket** — its package family name must be one
of our package names *and* one of the publisher ids compiled into the binary (empty until the Partner
Center account exists, so today nothing attests). Not by a signature: a Store package lives in the
OS-protected `WindowsApps` folder with integrity enforced, whereas a per-user install's jars are
writable by the very AD3 this threat is about (§4.1 there; per-user installs are ruled out, D3).
⚠⚠ **The family name alone is forgeable.** It hashes the publisher *string*, which is public, so AD3 can
register a loose, unsigned manifest under our name and publisher (`Add-AppxPackage -Register`, Developer
Mode) and receive our exact family name, with its files in a folder AD3 writes. The gate therefore also
requires the package's **origin** (`GetStagedPackageOrigin`) to be one that needed a signature from a
certificate the machine trusts — Store, line-of-business, or developer-signed (our local test build) — and
refuses loose, unsigned and unreadable origins (amended 2026-11-10). Trusting a new certificate takes an
administrator, which AD3 is not. ⚠ Developer machines carrying the local test certificate
(`scripts/windows/msix-test-cert.ps1`, its PFX on disk, trusted machine-wide) let AD3 *there* sign a package
that passes; the test publisher id must never be in a release anchor.
⚠⚠ **Not covered: AD3 acting through one of our running packages.** A full-trust MSIX process runs at the
user's integrity, not as a protected process: AD3 can inject into a running `Tenshu.Drive`, duplicate its
attested socket handle, or plant `JAVA_TOOL_OPTIONS` (`-javaagent:…`) in the user environment before the
next launch. The gate stops impostor *processes*; it cannot stop the user's own malware from borrowing a
genuine one — the same limit as macOS without the hardened runtime's injection protections.
The pid race is narrowed, not closed: the gate holds an open handle to the peer for the whole read (no
reuse during the check) and rejects a process **created after verification began**, since the real
peer connected before the accept. A peer that exits, and a pid recycled to a process started, inside
the gap between its connect and the start of verification remains. ⚠ AD3 can widen that gap (queued
connections wait in the listen backlog) and can launch our packages at will, so a recycled pid landing on
one of ours is not a meaningful barrier; this residual folds into the borrowing limit above. The reverse direction (an app checking that the server is Control,
T-MD-01's defence) uses the same identity on Windows: the listening process must be the `Tenshu.Control`
package from an anchored publisher (`ControlServerCheck`). Verified end to end with side-loaded MSIX
packages on 2026-11-10. The socket directory `%USERPROFILE%\.tenshu` is gated by its DACL on Windows (2026-11-10):
the daemon repairs it to user + SYSTEM + Administrators and clients refuse one another principal can write to,
which closes directory squatting by another local user on NTFS; same-user processes remain the peer gate's job.
Residual risk on Windows: **Low** against impostor processes with a configured anchor; **Medium** against
same-user malware borrowing a running package (above), which the gate does not address. Until an anchor
exists a strict Control admits no one and a developer-mode run admits everyone, a dev posture since no
Windows build ships.
**Linux (2026-11-30, `LinuxPeerCredentialVerifier`, `:linux-helpers`; [`desktop-linux-port.md`](../proposals/desktop-linux-port.md) §3.1, §12, D4):** Linux has
no code signature and no package identity to read from a process, so the peer is identified by **where
the binary it runs is installed**. The check, in order: the peer's uid is the user's own
(`SO_PEERCRED`); the process is pinned (`SO_PEERPIDFD`); `/proc/<pid>/exe` is exactly
`<root>/<app>/bin/<name>` under `/opt/tenshu` and never deeper (a Java runtime's own `java` would
be root-owned too; the one runtime the packages share is at `/opt/tenshu/runtime`, carries no `bin/`,
and `runtime` is in no catalogue, so nothing in it is ever a peer); every directory from `/` down and the launcher itself is root-owned, not group- or
world-writable and not a symbolic link; the running image is that file by device and inode; the peer
shares **Control's mount namespace and root directory** (the install checks run in Control's, and a
same-user process can make itself one where the genuine launcher loads its jars from elsewhere); its
environment shows none of the listed injection variables; `TracerPid` is 0. An unreadable entry is a
refusal, and the pin is asked whether the process is still alive **after** the last read, because
`/proc` is addressed by a number that is reused. On a kernel before 6.5 the pin is the pid plus its
start time, which only narrows that window. The reverse direction (`ControlServerCheck`) runs the same
check and admits only the `control` directory.
⚠ The environment check is a deny-list (`LinuxPeerDecision.INJECTION_VARIABLES`): the JVM's three
option variables, the loader's `LD_PRELOAD` / `LD_LIBRARY_PATH` / `LD_AUDIT`, the C library's
`GCONV_PATH`, and the module and driver variables of GTK, GLib, gdk-pixbuf and the GL stack.
`GTK_MODULES` is judged by value, because a stock Ubuntu session sets it to `gail:atk-bridge` for
every desktop process: only those two names, which GTK 3 has built in, pass, and only together with
the refusal of `GTK_PATH` and `GTK_EXE_PREFIX`, either of which makes GTK open a file of that name
from a directory of the starter's choosing (measured, §12 there). ⚠ That exemption holds for GTK 3
only. In GTK 2 `gail` is a module on disk, looked for under the home directory too; the runtime the
apps bundle (JDK 25) can load GTK 3 only (measured), and a runtime that could fall back to GTK 2
would need the exemption withdrawn.
⚠⚠ **What the gate establishes is narrow**: the process that connected *now runs our root-installed
launcher here, shows none of those variables and has no tracer attached at this instant*. It does not
establish that our code is what uses the socket. Routes it does not see: **(i)** under Yama
`ptrace_scope = 1`, Ubuntu's default and what this gate assumes, a parent may write into its own
child (`ptrace`, `/proc/<pid>/mem`, `process_vm_writev`), and `TracerPid` shows an attached tracer
only; on a host with `ptrace_scope = 0` any process of the user may attach to any running app of
ours at any time, which is wider; **(ii)** the JVM Attach API, so
packaged builds must pass `-XX:+DisableAttachMechanism`, owed with packaging and set nowhere yet;
**(iii)** `exec` after `connect`: the kernel's credentials follow the connecting process through an
`exec` while a child keeps the socket, with no `ptrace` and no injection (`LinuxPeerSocketTest`
reproduces it; macOS is not exposed, an audit token carries a pid version); **(iv)** the deny-list is
not a model of everything a desktop process loads, per-user configuration loads code too, and code
that got in through a listed variable can erase it from the region the kernel shows. Our processes must
stay dumpable: `PR_SET_DUMPABLE` 0 would stop (i) but makes `exe` and `environ` unreadable to the
same-uid gate on the other side, which would then refuse every genuine peer.
Verified on a root-owned install of jpackage app images on Ubuntu 24.04 (2026-11-30): the installed
Drive is attested and admitted with the stock session environment; the same build run from a
user-owned directory, or started with `JAVA_TOOL_OPTIONS`, `GTK_PATH` or a `GTK_MODULES` naming
anything else, is refused; and the installed Drive refuses a Control that is not installed.
Residual risk on Linux: **Low** against an impostor binary; **Medium** against a same-user process
borrowing a genuine launcher, and (iii) is cheap enough that the gate should be read as raising the
cost of impersonation, not as a boundary against same-user malware. Closing (iii) means judging the
process that writes each frame (`SO_PASSCRED`), a transport change that is not built (Q4 there). No
Linux build ships; a developer-mode run admits everyone, as on the other desktops.

**T-C-12. Developer mode silently enabled by attacker.**
Actors: AD2 / AD3 with local write access to Control's config. Assets: A16; by extension
A1 via A14. Invariants: I3.
An attacker flips A16 without the user's knowledge — a malicious local installer, a script
in a compromised dev environment, a coerced user. With dev mode active, the peer-credential
check (T-C-11) downgrades unknown-signature to a warning, so any same-user process can
connect.
Defense: production builds hide the toggle behind a seven-tap reveal on Control's
build-number row — defence-in-depth via UI friction, not strong protection. The persistent
status-bar indicator while dev mode is active is the user-visible signal that a flip
happened. A16's storage shares A15's protection class (OS-level user-only permissions).
Residual risk: **Medium.** UI obfuscation is bypassable by an attacker with direct write
access to the config; the status indicator is the load-bearing defence. Open sub-question
([`tenshu-rei.md`](../proposals/tenshu-rei.md) §5.F.49): whether dev mode is a blanket
bypass or requires a user-installed dev-only trust anchor — the latter would re-introduce
a cryptographic check and reduce this risk.

**T-C-13. Linux SS-absent fallback file recovery (offline disk read).**
Actors: AD3 / AD4 with offline read access to the disk. Assets: A1 (via A15). Invariants: I1.
An attacker dumps the Argon2id-derived encrypted master-key file (A15, Linux SS-absent
variant) and attempts to recover the master key offline.
Defense: in *passphrase mode*, brute-force resistance depends on the user's passphrase
entropy combined with Argon2id parameters pinned to OWASP recommendations — same KDF
posture as T-RC-02 for the recovery blob, applied to a smaller, user-chosen entropy
source. In *machine-bound mode*, an attacker who captures both the file AND the
machine-bound identifier defeats the encryption by design; the user is shown an explicit
warning before opting in and a persistent Settings indicator while the mode is active.
Residual risk: **Medium** in passphrase mode (depends on passphrase choice; user
education in the Settings UI is the operational mitigation). **High** in machine-bound
mode (documented residual, accepted with informed user consent). Cross-references
[`tenshu-rei.md`](../proposals/tenshu-rei.md) §5.F.50 for the open sub-questions on the
machine-bound identifier's derivation source and forgotten-passphrase recovery UX.
⚠ **As built (2026-11-29) this threat is not reachable, because the file does not exist.** The
Linux key store's first phase (`desktop-linux-port.md` §3.2, §9) has two states only:
- *A usable Secret Service:* the wrapping key is a keyring item and `secrets.enc` is on disk. What
  an offline reader or same-user code can do with that is T-C-17's Linux paragraph, not this
  threat. In short: the keyring guards the key against a powered-off disk only as well as the
  keyring password does, and not at all against a process in the user's session, which can ask an
  unlocked keyring for the item with no prompt.
- *No usable Secret Service* (none on the session bus, no default keyring, or a keyring left
  locked): secrets stay in memory. Nothing of A1 is at rest, so an offline disk read recovers
  nothing; the cost is availability, since the device forgets its key on restart. The app says so in
  Settings and at onboarding.
The Argon2id file, and with it this threat's analysis above, arrives with the later phase and must
be re-read against the code that ships then.

**T-C-14. Forged local client self-registers as an installed app.**
Actors: AD2 / AD3 running a malicious process under the user's account (T-C-11 extension).
Assets: A18; by extension A14. Invariants: I3.
A hostile or forged local process attempts to insert itself into Control's Apps list — to
appear as a legitimately-installed app, harvest grants, or impersonate a first-party app —
by triggering an `AppRegistration` write.
Defense: registration is **proxy-mediated, never app-driven**
([`control-app-registration.md`](../proposals/control-app-registration.md) §3.1). The
`RegisterApp` write is reachable only *after* the IPC handshake's peer-credential +
code-signing check (A14) has established a verified `AppId`; a forged client fails that
check (T-C-11) and never reaches the registration step, so it cannot create an
`AppRegistration`. An app admitted under the developer-mode downgrade (A16) registers with
`verified = false`, surfaced as an "unverified" badge so it is never indistinguishable from
a signed app (composes with T-C-12). First-run registration is silent by design — consent is
a permission-grant surface, not a connection gate — which does not weaken this: the gate that
matters is the signature check, not a connect dialog.
Residual risk: **Low**, equal to T-C-11's — registration adds no new self-assertion path; it
inherits the handshake's authentication. Removal propagation across devices inherits the §9
HLC-consistency carve-out (a lagging device may briefly still admit a `Removed` app), bounded
to operation access on that one device since no key material is involved.

**Implementation status (A4, v1 — `docs/proposals/control-app-registration.md`).** The
handshake-triggered `RegisterApp` writer has shipped, but the **full code-signing check
described above is not yet built** (it is a later Rei phase — `tenshu-rei.md` §5.F,
`desktop-ipc.md` §3). v1's gate is therefore *weaker* than the end-state this threat assumes:
- The proxy resolves the connecting `clientId` against a **static first-party allowlist**
  (`AppIdentityResolver` / `BundledAppIdentityResolver`). A client not on the allowlist
  resolves to no `appId` and is never registered.
- On **Android**, the `clientId` is the kernel-trustworthy calling package
  (`getCallingUid` → package), so a process cannot forge another app's package — the allowlist
  entry is a meaningful identity bind there.
- On **desktop**, this is **CLOSED as of 2026-07-28**
  ([`desktop-ipc-client-identity.md`](../proposals/desktop-ipc-client-identity.md) P2/P3). The
  socket `clientId` was previously a hardcoded literal — *every* UDS peer was served as
  `drive-desktop-client`, so every desktop app registered **as Drive** and would have inherited
  Drive's grants. It is now the identifier A14's requirement check attested, and an unattested
  peer is rejected outright (strict) or, under developer mode, admitted under a unique
  `unattested-<uuid>` that is in no allowlist and therefore never registers.
- Registration now carries a **real** `verified` flag, supplied per platform by a
  `PeerAttestationProbe`: desktop binds it to the A14 gate outcome; Android has OS-attested
  identity but has not yet made the claim explicitly, so it still reports `false`.
  ⚠ `TenshuAppRegistry` aggregates rows with `all { it.verified }`, so an app present on both a
  desktop and an Android device stays *unverified* overall until Android makes its claim — a
  deliberate conservatism ("verified" should mean everywhere, not somewhere), not a defect.

Residual risk: **Low on desktop** (self-registration now requires a binary signed by our Apple
team; the pre-P2 hardcode also meant a same-user process inherited Drive's identity, which is
what P2 removed), **Low on Android** (package identity is enforced by the OS, and since 2026-10-29
only a first-party-signed package reaches Control at all, T-C-20).

**T-C-15. Same-user process drives the macOS native bridge (File Provider read/write).**
Actors: AD3 — a co-installed untrusted process running as the user. Assets: A20; by extension the
user's Drive file plaintext (A2-protected at rest, but the bridge hands it over decrypted).
Invariants: I1, I8.
A non-Tenshu process `connect()`s to `bridge.sock` (the App Group container on a signed install,
`~/.tenshu/bridge.sock` in dev) and calls the File Provider bridge methods. (Since 2026-10-04 those
methods address items by a daemon-minted identifier instead of a path; the identifier is not a
capability — `listAll` hands every one of them to any admitted caller — so this changes nothing
about what a connected peer can do.) Because those methods
run real file-service operations behind the daemon, the caller can **enumerate, read the decrypted
bytes of, and create / modify / move / delete** the user's Drive files — exactly the capability the
legitimate `.appex` has. This is the bridge-surface analogue of T-C-11, but **higher-impact**:
T-C-11 yields an unverified-badged app entry with no key material, whereas the bridge directly
yields and accepts **file plaintext**.
Defense (design): the bridge socket must carry the **same §3 handshake** as the binary transport
(peer-PID → resolve binary → verify code-signing identity against a Rei publication). `desktop-ipc.md`
§6.1 already states the group container is reachability-not-boundary and that the §3 handshake remains
the gate; §6.2 notes the daemon "owns … the permission checks". On a signed install the App-Group
entitlement constrains *which signed bundles* may reach the container — a partial bar against a
*sandboxed* attacker, but not against an arbitrary same-user process.
Implementation status: **ENFORCING since 2026-07-28**
([`desktop-ipc-client-identity.md`](../proposals/desktop-ipc-client-identity.md) P3). Both desktop
IPC servers (`NativeBridgeServer` and the binary `UnixSocketServer`) run the same
`PeerCredentialPolicy` chokepoint on every `accept()` (`PeerCredentialGate.kt`, core-common
desktopMain), now configured `strict = true` with a real verifier (`MacPeerAttestation`,
`:macos-helpers`) implementing the A14 binding. A peer whose running code does not satisfy a
Team-ID-pinned requirement is **rejected and its channel closed** before a single frame is served,
so a same-user process can no longer reach the File Provider bridge methods.
Prerequisite that made this possible: every locally installed bundle now signs with a real
identity (`signDesktopApp`); until then a Team-ID requirement would have rejected Control's own
peers.
⚠ Carve-outs remain, all narrow and deliberate: **(a) developer mode (A16)** downgrades a
rejection to admit-with-warning, but is sourced from a build-type flag the packaged app never
passes, so it cannot be enabled in a release build; **(b)** an admitted peer's *identity* still
gates registration through the static allowlist (T-C-11), which is now a second, independent
check rather than the only one; **(c)** *(recorded 2026-08-21)* that identity is **not** consulted
again inside the bridge — `NativeBridgeServer` uses the admit/reject half of the gate and discards
the credential — so every admitted first-party bundle can call the File Provider methods, not only
the tray agent and the `.appex` that need them. (c) does not reopen this threat, whose actor is an
*untrusted* same-user process: it is a least-privilege gap among already-trusted peers, tracked in
`tech-debt.md`'s 2026-08-21 IPC audit.
Residual risk: **Low.** Bounded by the signing-key custody assumption (a peer must be signed by
our Apple team to be admitted at all) and by the A16 dev-mode carve-out on developer machines.
The App-Group entitlement remains a defence-in-depth constraint against sandboxed peers.
**Linux (2026-11-30):** `bridge.sock` runs behind the Linux verifier of T-C-11, which admits the
installed apps and Control itself (a second Control asking the first to show its window). That gate
does not keep a same-user process from borrowing a genuine launcher, so the file methods of this
threat are **not registered on Linux** (`bridgeServesFileMethods`): nothing there calls them, and a
plaintext surface behind the weakest gate would be only risk. What the Linux bridge still serves is
window control, sync state and pause, the app list and launch, and the recent-event, pending-request,
reminder and pairing feeds: file names and device state, not file contents. ⚠ This shrinks the
surface; it does **not** put file plaintext out of that adversary's reach. A process that borrows
Drive's launcher is attested as Drive on `ipc.sock`, where the proxy serves file contents as it does
to the real Drive. Residual on Linux: through the bridge, no file plaintext; overall, the **Medium**
of T-C-11's borrowing limit, for file contents too.

**T-C-16. File Provider plaintext materialisation to a temp file.**
Actors: AD3 / AD4 with same-user or offline read access. Assets: user file plaintext. Invariants: I8.
On open, the File Provider extension fetches decrypted bytes (`readContents`) and writes them to a
temp file for Finder / the opening app to read — the `NSFileProviderReplicatedExtension` contract
hands the system a materialised on-disk copy. Plaintext therefore exists on disk transiently, outside
the daemon's address space.
Defense: the materialised copy lives in the **extension's sandbox container** (`FileManager.temporaryDirectory`
resolves inside the sandbox for a signed extension), is the OS-managed File Provider working copy, and
is evicted back to dataless on the system's schedule — so plaintext exists "only while in active use",
consistent with I8. It is no more exposed than any document opened from any file provider (iCloud
Drive, etc.); within the local trust boundary (TA2).
**Amended 2026-10-05 — the bytes now pass through the App Group container on their way.** To
stop holding whole files in memory (and to lift the bridge's frame limit), contents cross between
the daemon and the extension as a **file** in `<group container>/fileprovider-staging/`, with only
its name on the bridge (`desktop-macos-integration.md` §5b). So decrypted bytes exist, for the
duration of a transfer, in a directory that is **not** the extension's own sandbox container: it is
reachable by every Tenshu desktop process (they share the group) and, like the rest of the group
container, by a same-user process to whatever extent macOS's group-container protection allows.
Defense: the directory is `0700`; a staged name is a token checked against a fixed pattern and is
never used as a path, and the entry behind a name is never followed if it is a symlink (uploads
must be regular files opened no-follow; downloads unlink and create exclusively), so a caller
cannot make the daemon read or write outside it by what it names or plants; the directory itself
is re-verified on every operation to be a real directory with the identity it had at start, so
replacing it with a symlink or another directory switches staging off rather than redirecting it; a download is
moved out to the extension's own temporary directory as soon as it is complete; an upload is
deleted by the daemon as soon as it is consumed; a failed or cancelled transfer's file is deleted
at once; and anything a crash leaves behind is swept after 24 hours.
⚠ That last check is check-then-use, not a held handle — the JDK has no directory handles on
macOS — so a same-user process that swaps the directory in the instant between the check and the
open still wins the race. Such a process already holds the wider powers T-C-15 describes; closing
the race itself needs `openat` through a native call and is not built.
Residual risk: **Low**, and slightly wider than before: the window is one transfer, but for a
large file that is seconds to minutes rather than an instant, and a crash can extend it to the
sweep. The obligations stay checklist items: the final materialisation must remain inside the
sandbox container (never a world-readable global temp) and be cleaned on eviction (per-platform I8
client-hardening checklist, §9).
**A member's placements (PL3, 2026-12-07, `drive-shared-placements.md` §13).** A shared folder the account added to
Files is a folder of the File Provider domain, so T-C-15 and this entry extend to it: a peer the bridge admits can read
any file of that shared realm through `fetchContents`, which is what the member's own Drive can already open, and its
bytes are materialised exactly as a personal file's are, through the same staging and into the same sandbox container.
They come through the same content stream, by the realm's file id, checked against the listed content on both sides of
the copy. **Nothing in it is written** (P-D4; the relay refuses a member's write anyway, T-GR-10): the items carry no
write, add or delete capability, and the daemon refuses every create, change, move or delete inside (`read_only`) as
well, since a capability is only what Finder offers. Moving, renaming or deleting the placement folder itself changes
only the member's own `Placement` row (`placeSharedRealm`, with its refusals): the share stays in *Shared with me*, and
nothing reaches the realm. Items now say whether they are a placement, inside one, or a folder the account shares: a
bridge peer learns which of the account's folders are shares, nothing about anyone else's. Residual risk unchanged.
**Windows (Cloud Files, 2026-11-10, `ExplorerSyncRoot`; `desktop-windows-port.md` §7.8).** There is no extension
and no staging hand-off: Control writes the decrypted bytes straight into the placeholder through `CfExecute`. But
the result is **plaintext in an ordinary folder** (`%USERPROFILE%\Tenshu Drive`), readable by every same-user
process without any gate and **persistent until the user frees it** — a deviation from I8's "only while in active
use", accepted while the switch is on, exactly as for any synced folder (OneDrive, Dropbox). Defense: the switch is
off by default; every file starts online-only and is downloaded only when something opens it or the user chooses
*Always keep on this device*; *Free up space* drops the copy (`CfDehydratePlaceholder`); turning the switch off
deletes every placeholder, downloaded copies included. Disk encryption is BitLocker's job and out of scope.
Residual risk while the switch is on: **Medium** (same-user and offline read of whatever has been opened); none
while it is off.

**T-C-17. Desktop at-rest master-key store exposure.**
Actors: AD1 (offline disk theft) and AD3 (same-user malware). Assets: A21 (and the A1/A2/A9
material it wraps). Invariants: I1 (device-local secret confidentiality).
The desktop secret bucket now persists to disk (`secrets.enc`, A21) instead of in-memory-only.
Three sub-threats:
- **Offline disk theft / another OS user (AD1).** *Mitigated.* The blob is `AES-256-GCM` ciphertext
  and the wrapping key lives in the login Keychain, encrypted at rest and bound to the login
  session — not readable from a powered-off disk or by a different OS user. This is strictly better
  than the prior plaintext-in-memory-then-lost posture for the threats it now covers, and matches
  the Android `EncryptedSharedPreferences` floor.
- **Same-user malware while logged in (AD3).** *Exposed at the baseline.* A process running as the
  logged-in user can read the login-Keychain-held wrapping key (the keychain is unlocked while the
  user is logged in) and decrypt the blob — the same residual surface as every password manager's
  "unlocked" state. The Phase-2 Secure-Enclave / `userPresence` path (proposal §4,
  `BIOMETRIC_WRAPPER`) raises this to a per-access Touch-ID/password prompt; it is **not** in this
  phase. A narrower baseline artifact: the *one-time* wrapping-key creation passes the base64 key as
  an argv to `/usr/bin/security add-generic-password`, briefly visible via `ps`; read-back uses
  stdout, not argv, and the Enclave path (which never puts the key on a command line) removes it.
- **Wrapping-key orphaning on signing-identity change.** *Availability, not confidentiality.* A
  keychain item is bound to the signing identity; a signature change can orphan it, so `secrets.enc`
  becomes undecryptable. The store treats an undecryptable blob as an empty bucket → the device
  re-pairs (mirrors Android `KeyInvalidated`). No secret is disclosed.
**Windows (DPAPI baseline, 2026-11-10).** The same three sub-threats, with these differences:
- *Offline disk theft / another OS user (AD1):* mitigated — `wrap-key.dpapi` opens only for the same
  Windows user on the same machine (the DPAPI master key derives from the logon credential). ⚠ A
  domain-joined machine's DPAPI master keys are also recoverable by a domain administrator via the
  domain backup key; that admin is outside this threat model's adversaries, and is recorded here so
  nobody claims otherwise.
- *Same-user malware (AD3):* exposed, as on macOS — any process running as the user can call
  `CryptUnprotectData` on the blob. The fixed entropy (`…master-wrap-key.v1`) is in our binary and does
  not change that; it only stops a blob being opened by code that merely calls DPAPI on files it finds.
  No `argv` exposure: the key never leaves the process (an improvement on the macOS `security` CLI).
  The Windows Hello gate (masterkeystore Phase 3) is not built.
- *Orphaning:* an administrator **password reset** (not a change) discards the user's DPAPI master key,
  and a profile copied to another user or machine cannot open the blob. `DpapiWrappingKeyStore` retries
  briefly, then mints a new key and only once that is protected moves the old blob **aside**
  (`wrap-key.dpapi.unreadable-<time>`, never deleted). ⚠ Only a blob DPAPI *refuses*: with DPAPI unavailable
  (no native binding) nothing is touched and the store runs in memory until it is back; `DesktopMasterKeyStore` cannot read `secrets.enc` either and keeps it aside the same way. The outcome
  is one re-pair, as on macOS, with both old files on disk for diagnosis or a manual restore. No secret is
  disclosed. (Amended 2026-11-10: keeping the blob in place and running in memory meant nothing could ever
  be saved again — a silent re-pair on every launch.)
- ⚠ *Roaming profiles:* with a domain roaming profile both `~\.tenshu` and the DPAPI master keys
  (`AppData\Roaming\Microsoft\Protect`) roam, so the blob **does** open on another machine of the same
  user, and two machines would run as one device identity. Not addressed; out of scope until a Windows
  build targets managed environments.

**Linux (Secret Service baseline, 2026-11-29).** The same three sub-threats, with these differences
(`SecretServiceWrappingKeyStore`; `desktop-linux-port.md` §9):
- *Offline disk theft / another OS user (AD1):* mitigated **only as far as the keyring password
  goes**. GNOME Keyring and KWallet encrypt the keyring file under a key derived from its password,
  normally the login password, so `secrets.enc` and the keyring file on one stolen disk are as strong
  as that password, with the provider's own key derivation and not ours. ⚠ A keyring with an **empty
  password** (a passwordless account, or a keyring the user created without one) is stored
  unencrypted, and gives no offline protection at all. Another OS user is kept out by file
  permissions on the keyring and by the session bus, which only its owner can connect to.
- *Same-user malware (AD3):* exposed, and with fewer obstacles than on macOS or Windows. A Secret
  Service item has **no per-application access list and no per-access prompt**: while the keyring is
  unlocked, any process on the user's session bus can search for the item by its attributes and read
  it. ⚠ The key crosses the bus under the service's Diffie-Hellman session
  (`dh-ietf1024-sha256-aes128-cbc-pkcs7`) where the provider offers it, `plain` otherwise. That keeps
  it out of a bus capture and nothing more: the exchange is unauthenticated, so it is no defence
  against whoever owns the `org.freedesktop.secrets` name, and none against a process that simply
  asks for the item itself. ⚠ Where **no** Secret Service is running, a same-user process can claim
  that bus name before the real one starts and be handed a newly minted key; that is AD3 already
  inside the session, recorded so the bus is not mistaken for an authenticated channel. No `argv`
  exposure: the key leaves the process only over the bus. A sandboxed app (Flatpak, a strict snap)
  is in the same position as any other process once its sandbox grants it that bus name. There is no
  per-access gate to add on Linux: no standard biometric (`desktop-masterkeystore.md` §5).
- *A locked or lost keyring (availability, not confidentiality):* a keyring that is locked at start
  (auto-login is the common cause: nothing typed the password) is asked to unlock through the
  desktop's prompt, and the start waits up to two minutes for it. Left locked, the launch runs in
  memory and **nothing is created, replaced or deleted**, so the next launch with the keyring open
  reads the same key. ⚠⚠ That refusal is the point: a second key minted over a locked first one
  would orphan `secrets.enc` for good. A keyring that is truly gone (deleted, or recreated after a
  forgotten password) is an authoritative "no item": a new key is minted, `secrets.enc` no longer
  opens and is kept aside, and the device re-pairs once, as on the other desktops. An item that
  opens but holds no key (edited by hand) is left in place and a new key is added beside it.
- ⚠ *One launch without its key:* that in-memory launch shows the first-run screen over the earlier
  local rows. Setting the device up again there gives it a new identity over old data
  (`desktop-linux-port.md` §9.4). The onboarding step names the locked keyring and says to unlock and
  reopen instead; nothing yet stops a user who continues anyway.

Residual risk: **Low–Medium** at the baseline (same-user malware exposed, by design for the §3
"saved-password" baseline), reduced to **Low** once the Phase-2 gate is active (macOS; no Windows
gate yet, and none planned for Linux, whose baseline also rests on the keyring password for the
offline case). House Rule #1 unaffected:
the relay never sees any of this — it is device-local at rest.

**Phase 2 update (the per-access gate is now built).** The biometric path (proposal §4) is
implemented: a signed Swift `KeychainHelper` holds the unlock wrap-key in a `.userPresence`-gated
**data-protection-keychain** item, so reading it requires a per-access **Touch ID / login-password**
prompt — `userPresence` is precisely what closes the AD3 "unlocked keychain" gap above. Two things
keep this from *fully* discharging the AD3 exposure today: (1) the gate protects the
`BIOMETRIC_WRAPPER` wrap-key, but the Phase-1 baseline at-rest store (A21) and its login-Keychain
wrapping key remain readable by same-user code unless/until that store is *also* moved behind the
gated helper (future work); (2) the gated helper is **dormant until the app is packaged + signed**
(it needs an embedded provisioning profile — free Apple team suffices, but the binary must ship inside
`Control.app`), so unsigned `:control-desktop:run` keeps the baseline posture. The `ps`-visibility of
the Phase-1 `security add-generic-password` argv is unchanged by Phase 2 (it's the *baseline* store's
wrapping key, not the helper's — the helper never puts a key on a command line). Net: when the signed
app ships, the **biometric unlock** surface is per-access-gated; the **baseline at-rest** surface stays
Low–Medium until folded behind the same gate.

**Hub (H1) note — Linux file-backed wrapping key.** The headless `:hub` runtime (hub proposal
§13 H1) reuses the same `DesktopMasterKeyStore` blob, but Linux has no OS credential store, and the
generic desktop fallback (in-memory secrets, re-pair every restart) is unusable on an always-on node
whose point is durable realm membership. The hub therefore wraps the blob under a key held in an
owner-only **file** in its data directory (`FileWrappingKeyStore`, `wrap.key`, 0600). Posture,
stated plainly: with the wrapping key on the same disk as `secrets.enc`, the AD1 offline-theft
mitigation above does **not** hold at the filesystem level — protection is POSIX permissions only,
i.e. equivalent to plaintext-at-rest key custody against disk theft. This is a deliberate,
documented prototype trade (durability over secrecy-from-disk-theft); the disk-level answer is
**LUKS on the NVMe** (hub proposal §12.1, ops-level), which the H3 full-replica slice — the one
that makes the hub's at-rest surface large — records as its prerequisite. AD3 (same-user code) is
unchanged vs. the desktop baseline. House Rule #1 unaffected.

**Hub (H3) sub-amendment — full-replica plaintext content at rest (hub proposal §12).** H3 turns
the paired hub into the realm's **keep-everything replica**: a durable, disk-backed `FileDatabase`
(`JvmFileDatabase`, `<data-dir>/content/`) plus a device-scoped `KEEP_OFFLINE`-at-root sync policy
driven through the existing offline keeper. The *kind* of exposure is not new — every device's
local content cache is decrypted plaintext at rest (retention-model tier 3; Android's
`AndroidFileDatabaseImpl` is the same shape) — but the *quantity* is maximal by design: the hub
holds **every file's plaintext**, durably, on an always-on living-room box, where a phone or
laptop holds a partial, evictable subset behind OS full-disk encryption that ships on by default.
Against AD1 (disk/box theft) the application layer offers **no mitigation on Linux** (the wrapping
key sits beside the data, per the H1 note above); the mandated mitigation is **operational
full-disk encryption — LUKS on the NVMe** (`docs/how-to/hub-pi-deploy.md` §"Full-disk encryption"),
which reduces box theft to the desktop T-C-17 baseline. A product-grade alternative worth one
line, **noted, not built**: a "retain **ciphertext**, decrypt on demand" mode for the hub's copy
(store the AEAD chunks instead of reassembled plaintext), which would shrink the at-rest plaintext
surface to the working set at the cost of read-side latency and a second decrypt path. AD3
(same-user code on the hub) is unchanged; the hub runs no third-party code. House Rule #1
unaffected: the relay's view (ciphertext blocks + opaque content blobs) is untouched — this slice
is entirely device-local storage.

**T-C-18. iOS at-rest master-key store exposure.**
Actors: AD1 (offline device theft) and AD3 (same-user / in-sandbox malware). Assets: A32 (and the
A1/A2/A9 material it wraps). Invariants: I1 (device-local secret confidentiality).
Control-on-iOS persists its realm-device secrets to the Keychain (`IosSecureStorageDelegate`, A32)
instead of in-memory-only. Three sub-threats, mirroring the desktop T-C-17 shape:
- **Powered-off device theft / another app (AD1).** *Mitigated.* The secrets are AEAD ciphertext and
  the wrap key is a `…ThisDeviceOnly` Keychain item — Data-Protection-encrypted at rest, locked
  before first unlock, and namespaced to this app's Keychain access group. Not readable from a
  powered-off device and not reachable from another app's sandbox. Strictly better than the prior
  re-pair-on-each-launch posture, and at parity with the Android `EncryptedSharedPreferences` floor.
- **In-process / same-app malware after unlock (AD3).** *Baseline: exposed; gated: per-access prompt.*
  With the **baseline** wrap-key protection, any code running inside the unlocked app can read the
  wrap key and decrypt the bucket (the keychain item is available after first unlock — the same
  "unlocked vault" residual as A21's login-Keychain baseline). The **Secure-Enclave / `userPresence`
  gate** raises this to a Face ID / Touch ID / passcode prompt on the wrap key's first read per
  process, after which the unwrapped key is cached in memory for that process — so the gate bounds
  *silent* extraction, not a single post-prompt compromise. C1 builds the gate; C2 decides when it
  is on. (The desktop `ps`/argv-visibility sub-threat has **no iOS analog** — the wrap key is never
  passed on a command line; it is generated in-process via `SecRandomCopyBytes` and stored through
  the Keychain API.)
- **Wrap-key / item orphaning.** *Availability, not confidentiality.* Removing the device passcode
  destroys a `…WhenPasscodeSetThisDeviceOnly`-gated item, and a decrypt that fails for any reason
  (missing wrap key, tag mismatch, foreign restore) is treated as an **empty bucket** → the device
  re-onboards / recovers (mirrors Android `KeyInvalidated` and the desktop undecryptable-blob path).
  No secret is disclosed; `getSecret` returns `null` rather than throwing.
Residual risk: **Low–Medium** at the baseline (in-app malware after unlock, by design for the
at-rest baseline), reduced to **Low** once the C2 gate is active. House Rule #1 unaffected: the relay
never sees any of this — it is device-local at rest.

**T-C-19. A co-installed Android app calls a Tenshu app's callback service.**
Actors: AD3 (a malicious app on the same device). Assets: the realm data an app displays (by
extension A4's per-app scoping), app availability. Invariants: none of I1–I9 applies (I2/I3
concern relay blocks); the property is the **integrity of what the app displays and of its launch
tickets**, plus its availability.
Every first-party Android app exports `ClientCallbackService` with **no permission** — Control
binds it to push stream elements (`IClientInterface.callback`), byte payloads (`receiveFile`,
`receiveSharedMemory`), launch tickets and, since R9 (`core-client-resubscription.md` §4.8),
whole messages in a `SharedMemory` region (`callbackShared`). Any installed app can bind the same
service. Two sub-threats:
- **Forged deliveries.** A stranger feeds an app fabricated stream elements or descriptors, which
  it would render as the user's realm data, or a launch ticket. *Mitigated (2026-10-23):* every
  delivering method admits only **Control's UID**: the kernel-supplied `Binder.getCallingUid()` must
  belong to `app.tenshu.control.android` (`getPackagesForUid`, as Control checks its own callers;
  `ClientCallbackGuard`). Asked about the caller, not resolved from Control up front, so a Control
  reinstalled under a new UID is admitted on its first call. A positive answer is cached for at
  most 60 s and dropped at once when the app's binding to Control dies or disconnects, because
  below API 33 an uninstalled Control's UID can be reused by another app. ⚠ *Amended 2026-11-15:* "at once" holds even
  when the forget lands during a lookup on a Binder thread — the lookup's answer is cached only if no
  forget has run since it began (a generation check), so it cannot re-admit the forgotten UID for the
  TTL; before, it could. A UID found not to be
  Control is refused without asking again for 10 s — **per UID**, so several UIDs (isolated
  processes) each get their own lookup, and the 64-entry table is reset when it fills — so a
  stranger's calls are not each a package-manager lookup. Anything refused gets a
  `SecurityException`, with any descriptor or region it sent closed first. A
  package name cannot be held by a second app while Control is installed. ⚠ **Amended 2026-10-29
  (T-C-20):** while Control is *not* installed any sideloaded app can take its name, so the UID's
  package must also be signed like the real Control (`FirstPartySigning`). This entry used to say
  no signature check was needed because "an app installed *as* Control is the Control the app
  binds to anyway"; that was the hole, since the app also binds it and sends it everything. (Before
  this the surface was open; it predates R9.)
- **Caller-sized allocation.** `callbackShared` allocates the region's own size to copy it out, so
  an unchecked caller could OOM-crash the app with a huge region. *Mitigated:* beyond the UID check,
  a region outside 1..64 MiB (`BinderIpc.MAX_SHARED_MESSAGE_BYTES`) is refused before anything is
  mapped or allocated, and Control never sends one that large (the stream ends with a typed error).
The reverse direction, an app calling Control's `IProxyInterface`, is T-C-20. Residual risk: **Low**. A
stranger can no longer forge what the app shows, deliver a launch ticket, or force a large
allocation. It can still make the app do some work: each rejected call spends a binder thread and
briefly a descriptor (closed on refusal), a package-manager call per UID at most every 10 s, and a bind
with `BIND_AUTO_CREATE` keeps the app's process alive. That is a nuisance (battery and memory), not
a breach. House Rule #1 unaffected: device-local IPC, nothing reaches the relay.

**T-C-20. A co-installed Android app drives Control, or poses as Control.**
Actors: AD3 (a malicious app on the same device, with no permissions). Assets: A5 user data and A6
metadata, i.e. the whole realm as Control's proxy serves it to its apps; A18 (by extension, through
registration); what the user's apps send Control (uploads, location fixes, health data).
Invariants: I1 (the relay still sees only ciphertext; this is about who reaches the plaintext side).
The Android twin of T-C-11. Two directions:
- **A stranger calls Control.** `ProxyService` is exported with an intent filter and no
  `android:permission`, because ten apps with ten Play signing keys must bind it
  (`docs/how-to/android-release.md` "Which key signs what"). A `signature` permission cannot span
  ten keys; `signature|knownSigner` needs API 31, and with minSdk 24 it falls back to plain
  `signature` below that and would lock every app out. Before 2026-10-29 the caller's uid was turned
  into a package name and nothing checked it, so any app could bind, announce, and run every
  operation: read and write the realm. *Mitigated:* every `IProxyInterface` method takes its client
  id from `ProxyService.admittedCallerPackage`, which refuses with a `SecurityException` unless the
  kernel-supplied `Binder.getCallingUid()` holds one of the ten first-party package names **and**
  that package is signed by its pinned Play app-signing certificate, by the pinned side-channel
  certificate, or by the same certificate as Control (`BinderCallerAdmission`, `FirstPartySigning`).
  The side-channel pin is what lets a Play-installed app and a downloaded one admit each other; it is
  empty until the key exists (as of 2026-10-31), and while empty admits nothing extra. The same-certificate rule
  covers debug builds and two downloaded copies; in a Play build no other app holds Control's key.
  ⚠ A leaked side-channel key lets an attacker sign an app under a first-party name that Control
  admits on any device where that name is not yet installed — the same exposure a leaked Play key
  has, and the reason that key is held offline (`docs/how-to/android-release.md` "The side-channel
  key").
  A refused caller's descriptor (`sendFile`) is closed before the refusal. The check is `hasSigningCertificate`, which
  also matches past signers. ⚠ **That is load-bearing on Android 17:** a Play-delivered install
  there reports Play's ML-DSA certificate as the current signer, with the pinned `deployment_cert`
  as a past signer in its rotation lineage (measured 2026-10-29 on an API 37 emulator, Control
  versionCode 5). A comparison of current signature bytes would refuse every Play-installed app.
- **A stranger poses as Control.** Play keeps package names unique, but while Control is not
  installed a sideloaded app can take the name `app.tenshu.control.android`. Every app would bind it
  and send it everything, and it could push forged stream elements back (T-C-19). *Mitigated:* an
  app binds Control only if the installed `app.tenshu.control.android` passes the same signer rule
  (`BinderTaskTransport.bind`), and `ClientCallbackGuard` admits a callback only from such a
  Control.
Answers are cached per uid: an admission for at most 60 s and until the last binding goes, because
below API 33 an uninstalled app's uid can be reused; a refusal for 10 s, so a stranger's calls are not
each a package-manager lookup. An app Control refuses drops its binding and holds off for 60 s, so
it behaves as if Control were absent rather than retrying into the refusal.
Residual risk: **Low.** Remaining: (a) a stranger can still bind (`BIND_AUTO_CREATE` keeps Control's
process alive) and spend a binder thread per refused call, a nuisance rather than a breach; (b) an
**admitted** first-party app reaches every operation, because per-op `AppGrant` enforcement is
still unbuilt (`docs/tech-debt.md` same entry, #5), which matters once apps hold different grants;
(c) a wrong pin fails closed: a Play key upgrade or a new app missing from the table locks that app
out of Control until a release fixes it. Control logs each refusal with the caller's signer digests,
and `FirstPartyCallerCoverageTest` / `FirstPartySigningTest` keep the table in step with the app
catalogue and the release doc. Builds installed through Play's *internal app sharing* are re-signed
with another key and refused. **Third-party apps (Rei) are refused** until they get their own path:
a package the user granted in Control whose signer matches the digest in its signed Rei publication
(`tenshu-rei.md` §3.2), never an entry in the first-party table.

**T-C-21. Windows Explorer integration: hydration outside the IPC gate, and a stand-in provider.**
Actors: AD3 (same-user process). Assets: user file plaintext; the integrity of what the folder shows as Tenshu's.
Invariants: I1, I8. Applies only while *Show Drive in File Explorer* is on (`desktop-windows-port.md` §7.8).
- **(a) Any same-user process can have Control decrypt any realm file.** Opening a placeholder under
  `%USERPROFILE%\Tenshu Drive` makes Windows call Control's `FETCH_DATA`; Control reads the file through the
  file-service and hands Windows the plaintext. This path does **not** go through the A14 peer gate that keeps a
  same-user process off `ipc.sock` (T-C-11): `CF_PROCESS_INFO` names the opener, and Control logs it, but does not
  check it — the opener may be any editor the user runs. So with the switch on, the realm's files are as readable
  by same-user code as the files of any synced folder; with it off, T-C-11's Low stands.
  Defense: off by default, opt-in from Control's Settings; only the default file system's realm is shown; the read
  path is the same as every other (the relay sees ciphertext only).
  *X2 (2026-11-11):* the thumbnail handler is a COM class any same-user process can create, and it answers with a
  file's stored thumbnail (`explorer.v1.thumbnail`, served to the tray agent over the gated bridge). That is a
  strictly smaller read than (a) already grants — a small picture of a file the process could open whole — and it
  answers only for our placeholders under the folder (the realm path comes from the placeholder's identity).
- **(b) While Control is not connected, another process can be the provider.** CfAPI lets **one** process connect to
  a sync root and does not check which (measured in X0: a second process connected as soon as the first
  disconnected) — so while Control is not running, a same-user process can connect to Tenshu's root, serve
  arbitrary bytes into online-only files and create placeholders. It could equally write into the folder as
  files, since it is an ordinary user folder. Defense: nothing the folder holds is uploaded — X1 is read-only.
  ⚠ Downloaded copies are **not** re-verified: bytes a stand-in served stay in place after Control reconnects as
  long as size, date and identity match, and read as Tenshu's (a later phase could compare content hashes).
  ⚠⚠ **X3 (uploading from the folder) must revisit this:** a file planted or a placeholder served by a stand-in
  would then reach the realm and every device.
- **(c) The folder writes to the realm (X3a, 2026-11-12, `desktop-windows-port.md` §7.10).** A file created or
  edited in the folder is uploaded to the realm, and from there to every device. So any same-user process can add
  files to the realm, or change one, by writing into the folder — as with any synced folder — and this path does
  not pass the A14 gate either. It also makes (b) reach the realm: a file planted while Control was not running is
  uploaded at the next start. Defense: off by default; an upload never overwrites a realm version other than the
  one the local file was made from (a placeholder's identity, or the journal) — otherwise the edit is uploaded
  beside it as a conflict copy (D-X3-2), so a write cannot silently replace another device's change; every
  decided upload is read through one unshared handle, so what reaches the realm is what was checked; editor temp
  files, hidden and system files are never uploaded; deletes (X3b) move to `/Trash`, never destroy (D-X3-1).
  *X3b (2026-11-12):* deletes and renames in the folder reach the realm too. Any same-user process can therefore
  move realm files to `/Trash`, or rename and move them, by doing so in the folder — and, by deleting inside `/Trash`,
  delete a file for good (D-X3-3, the maintainer's call: emptying a recycle bin item). So a same-user process can
  destroy a realm file in two steps, as it could through any synced folder with a recycle bin. Defense: a delete
  anywhere else is a move to `/Trash`, never a destruction;
  a delete is carried only if the realm still holds the version the placeholder showed, so a version that arrived
  from another device is never trashed unseen; every notice waits until the folder has been quiet for 3 s and is then
  checked against the folder as it is, so an editor's save (original deleted or renamed away, new version put in its
  place) is an edit, not a delete; Control's own deletes are recognised by process and never carried.
  Every delete or rename the mirror makes for the realm — removing a placeholder whose row went — checks and deletes on
  one unshared handle, and a downloaded copy whose bytes differ from its version's recorded hash is kept for upload
  instead (an edit Windows did not flag is never deleted). Switching the integration off keeps such a copy too, as an
  ordinary file.
- **(d) A member's placements (PL4, 2026-12-07, `drive-shared-placements.md` §14).** A shared folder the account added
  to Files is a folder of placeholders here, so (a) extends to it: any same-user process can have Control decrypt any
  file of that shared realm by opening it, which is what the member's own Drive can already open, and a downloaded copy
  is plaintext in the folder until freed, as a personal one is. The bytes come through the same content stream, by the
  realm's file id named in the placeholder's identity, checked against a fresh listing before and after; the
  thumbnail handler answers with the realm's stored classes, as for a personal file. **Nothing in it is written** (P-D4;
  the relay refuses a member's write anyway, T-GR-10): (c)'s write path skips everything at or inside a shared row, so a
  file planted or edited there, by the user or a stand-in (b), is not uploaded while the share is drawn there; deletes
  and renames inside are never carried. ⚠ Once the share is not drawn there (un-filed, moved, ended), such a file is an
  ordinary one of the folder, and (c) uploads it to the **personal** realm, never the shared one. Deleting, renaming or moving the placement folder changes only
  the member's own `Placement` row (`placeSharedRealm`, with its refusals): the share stays in *Shared with me*, and
  nothing reaches the realm. So a same-user process can un-file or move a member's placement by doing so in the folder,
  as it could through Drive, and nothing more. A placeholder's identity naming a realm and file is not trusted to grant
  anything: a fetch reads only what the member's own client can, and a planted identity is a stand-in's (b).
Residual risk while the switch is on: **Medium** for (a) and (c), **Medium** for (b) since X3a (it now reaches the
realm); none while it is off.

*Linux (2026-12-06, `desktop-linux-file-manager.md` F1, writable since F3).* The same entry, for the Linux FUSE mount
behind *Show Drive in the file manager* (off by default, device-local).
- **(a)** Any same-user process can have Control decrypt any file of the default realm by reading it under
  `~/Tenshu Drive`. The kernel names the opener (`fuse_req_ctx`; ⚠ its pid is the opening **thread**, the process is its
  `Tgid`), and Control logs the process with every open, but does not check it. Other OS users are refused by the kernel
  (the mount has no `allow_other`). **Different from Windows:** no file of the realm is written as plaintext to disk. A
  read is fetched through the content stream, whose per-chunk integrity gate checks it, and kept in Control's private
  cache in 1 MiB chunks, each AES-256-GCM under a key held in the secret store (A21) with the content's identity, its
  size and the chunk's index as associated data, and file names a keyed hash of the identity. With Control stopped or the
  switch off, nothing is readable through the mount point, and the cache is ciphertext (deleted when the switch goes
  off). Plaintext exists only in Control's memory and the kernel's page cache, which swap may write out, as for any file
  a program reads. T-C-16's on-disk materialisation does not apply.
  ⚠ **Thumbnails are the exception (F2, 2026-12-06):** listing a folder writes the freedesktop thumbnails of its
  photos, videos and PDFs into `~/.cache/thumbnails` (mode `0600`, 128 to 256 px), made from the stored still classes,
  so plaintext *pictures* of realm files sit in a user folder while the switch is on, readable by any same-user process
  and kept across restarts. They are deleted when the switch goes off (every entry whose URI is under the mount,
  whoever wrote it), and a file's entries are deleted when it leaves the realm or changes (at Control's next start, if
  that happened while Control was not running). A thumbnailer process is
  refused the file's bytes (`EACCES`), so a picture never downloads the original.
- **(b) A stand-in while Control is not running.** FUSE has no registration, so a same-user process can mount its own
  file system at `~/Tenshu Drive`, or write files into the empty directory. Either deceives the user only: Control's
  start reads the mount table and the directory, clears a dead mount of its own type, and **refuses** to mount over
  any other mount or a non-empty directory (the status line says why), and nothing the directory holds is ever read or
  uploaded. The same process can also edit Control's cache, which sits in a same-user directory: a chunk that fails
  authentication, or opens to the wrong length, is deleted and fetched again, never served; a chunk moved to another
  file or position fails the associated data. A cache key that is new (the secret store kept none, as without a
  keyring) deletes the whole cache first.
  **Staging (F3)**, where a write waits until the realm has it, is the route that *would* reach the realm, so it is held
  to more than the cache: each chunk is AES-256-GCM under a key derived from the same secret, with the staged file's id
  and the chunk's index as associated data, **and** Control remembers the GCM tag of every chunk it wrote (in memory, and
  in the sealed record that lets a later start upload the file). A chunk replaced by any other, an older one of the same
  file included, or deleted, fails before anything is uploaded; a record that fails to open, or a file never sealed
  (cut off mid-write), is deleted at the next start. So a same-user process editing staging can lose an edit, or put
  back a whole staged file Control itself wrote earlier, but cannot make Control upload bytes it never staged; both are
  less than (c) already allows that process. A new key deletes staging with the cache, which loses edits not uploaded yet.
- **(c) Writes reach the realm (F3, 2026-12-06).** As Windows' (c): any same-user process can add, change, rename or
  trash files of the default realm through the mount, and delete for good inside `/Trash`. Its defences carry over: an
  overwrite happens only when the realm still holds the version last served at that path (kept across restarts, in
  staging), else the edit becomes a conflict copy beside it; editor temp and lock files stay in staging and are never
  uploaded unless renamed to a real name; deletes are moves to `/Trash`, held until the mount is quiet for 3 s so a
  removed folder moves whole. ⚠ `replaceFile` takes no expected version, so a window remains between the check and the
  write, as on Windows; ⚠ "last served" is per path, not per program, so a read by any other process moves it on, and a
  rename over a realm file, or a delete then create, sends the realm's version to `/Trash` rather than checking it
  (`desktop-linux-file-manager.md` §12.2). Symlinks and hard links are refused (`EPERM`); the freedesktop `.Trash-<uid>` is never made.
- **(d) The Nautilus extension's socket (F4, 2026-12-07).** Nautilus runs no launcher under `/opt/tenshu`, so it cannot
  pass the Linux peer gate (A14); its extension talks to `drive-mount.sock` instead, a socket with no peer gate, open
  while the mount is. ⚠ **Any same-user process can speak it.** The kernel refuses other users (the file is mode
  `0600`), and a peer whose `SO_PEERCRED` uid is not this user's, or cannot be read, is closed with nothing written. It
  takes only paths under the mount and answers one word per path (where the file's bytes are: online, local, keeping,
  kept, syncing; or a keep, free or open outcome) and whether Drive is running; never bytes, names, or anything outside
  the mount. What a caller gains is less than (a) and (c) give it already: which files are local (it can list and read
  them), Control downloading a kept file whole (a read does as much) or dropping cached copies (fetched again on the next
  read), and pins it sets or clears. The pins sit in staging, sealed as (b)'s records are, so an edit to them on disk
  fails and keeps nothing. The one new effect is **Open in Tenshu Drive**: the caller can have Drive (started from its
  `.desktop` file if not running) come to the front on a realm file's preview, Control pushing the cross-app open to
  Drive's attested connection only. That steers the user's screen, as T-C-22 bounds for `openTarget`, to a realm file
  of their own, with no action taken there.
- **(e) A member's placements (PL2, 2026-12-07, `drive-shared-placements.md` §12).** A shared folder the account added
  to Files is a folder of the mount, so (a) extends to it: any same-user process can have Control decrypt any file of
  that shared realm by reading it, which is what the member's own Drive can already open. Its bytes come through the
  same content stream, by the realm's file id, and are kept in the same authenticated cache under a key of their own
  (`shared:<realm>:<content id>`, never a personal one); its thumbnails are the realm's stored classes (PL1c), written
  and deleted as (a)'s are. **Nothing in it is written** (P-D4; the relay refuses a member's write anyway, T-GR-10):
  creating, changing or renaming inside answers `EROFS`. A delete inside is answered and hidden but never sent: it waits
  3 s for the placement's own `rmdir`, and is undone otherwise. That `rmdir`, a rename or move of the placement folder,
  and the socket's new `unplace` verb change only the member's own `Placement` row (`placeSharedRealm`, with its
  refusals): the share stays in *Shared with me*, nothing reaches the realm, and *Add* brings it back. (d)'s words gain a
  flag saying a folder is a placement, inside one, or one the account shares: a same-user process learns which of its
  folders are shares, nothing about anyone else's. No asset (A1–A4 / A9), relay surface, stored shape or sync-protocol
  change.
Residual while the switch is on: **Medium** for (a), (c) and (e), **Low** for (b) and (d); none while it is off.

**T-C-22. A first-party app steers the user to another app's screen or a settings page (`openTarget`).**
Actors: a compromised or buggy first-party app (on desktop only first-party apps pass the A14 gate,
T-C-11; on Android, T-C-20 bounds who reaches Control). Assets: the user's attention and the integrity
of the page they land on; A5 by extension, if a landing page could act. Invariants: none of I1–I9 (a
device-local channel; the relay is not involved).
`openTarget` (`control-cross-app-open.md`) lets an app ask Control to open a row in the app that owns its
type, or, since ST-1 (`control-settings-topics.md`), a **settings topic**: an allowlisted setup page such
as Offline maps or a model feature. ⚠ This entry was owed by `control-cross-app-open.md` §4 since TT-1 and
is recorded here with the topic amendment.
- **(a) Landing a user on a dangerous page.** *Mitigated:* topics are a closed allowlist in shared code
  (`SettingsTopic`, pinned by `SettingsTopicTest`). Recovery, pairing, device removal, account deletion,
  keys and app permissions are never topics. Anything else is refused with the same `NO_HANDLER` as an
  unknown row type.
- **(b) Acting or consenting for the user.** *Mitigated:* a topic only opens a page (ST-D4). Nothing is
  downloaded, enabled or consented to on arrival, so IN-D3's two consents and IN-D10's single route to a
  model are unchanged.
- **(c) Raising a page without a user gesture** (CO-D6). *Mitigated for topics:* on Android the OS refuses
  the launch ticket unless the caller fires it from the foreground, so a background caller cannot
  bring Control up. On macOS Control honours a topic only when the caller's attested identifier is the
  frontmost app's bundle id (`MacFrontmostApplication`); an unknown answer refuses. ⚠ On Android the
  topic reaches Control in-process before the caller fires its ticket, so Control enforces the rule
  itself: it refuses a topic while one of its screens is started (the caller cannot then be in front),
  and drops a topic unless Control comes up within ten seconds, which takes the ticket fired from the
  foreground. ⚠ That is weaker than "in front": the OS's background-launch exemptions (an overlay
  permission, a visible window, a short grace period) apply, and in split screen a topic is refused.
  The allowlist, not the proxy, is what bounds Android; it is why every topic must stay harmless to land
  on. A claimed topic waiting behind the lock is dropped after five minutes. Windows routes no
  topic until it has such a check. ⚠ **Residual, row targets on desktop:** a connected first-party app
  can still have Control launch and raise the app that owns a row without a gesture, because that path
  predates this check.
- **(d) Spoofed context.** *Mitigated:* a topic carries only ids matching `[A-Za-z0-9._-]{1,64}`, never
  caller text, so a landing page cannot be made to display words the caller chose.
- **(e) Disclosure and state.** A row target is an identity, not content (CO-D6). A topic held while
  Control is locked stays in memory only and is dropped on process death (CO-D8). `maps.offline/<regionId>`
  tells Control which area the user is viewing; it stays on the device and is not persisted.
Residual risk: **Low**. The worst a compromised first-party app can do with topics is show the user a
harmless setup page while it is in front, which it could already do by drawing its own screen. House
Rule #1 unaffected.

**T-C-23. The document text index at rest, and document content returned by a search (`filesContaining`).**
Actors: AD1 (a lost or stolen device), AD3 (same-user malware, or a compromised or buggy admitted
first-party app). Assets: A47, and A5 by derivation. Invariants: I1 (the relay is not involved —
nothing here is synced).
`drive-content-search.md` CS-1 adds a full-text index of the user's documents on Android and desktop
and an operation that returns ranked matches with a snippet of the matching text.
- **(a) Reading the index off the disk.** AD1 / AD3 with the device's storage. *Not newly
  mitigated, and not newly exposed in kind:* the index has the at-rest posture of the plaintext
  content cache (A5), which already holds the same documents on the same device. ⚠ **The delta is
  duration and density:** the index keeps a document's text after its cached bytes are evicted, and
  one small file holds the text of every indexed document. Bounded by: indexing only what is local,
  both consent switches (off by default), removal on a realm reset and on an explicit switch-off,
  and the index sitting outside every path a client can name (Android: outside the content root).
  ⚠⚠ **A hub is the worst case of this item**: it keeps every file's plaintext by design (T-C-17),
  so with its own device switch on it would hold an index of every document in the realm, on the
  box whose at-rest posture is already the weakest. Its switch is its own and is off by default.
- **(b) An admitted app reading documents out through the search.** A first-party app that may
  list file *names* can call `filesContaining` and read pieces of file *contents*. ⚠⚠ **Unmitigated
  per app:** no `RequestGuard` exists (T-SP-01), so any admitted first-party app reaches the
  operation, as it reaches `getData` — which returns the whole file. So this grants no content an
  admitted app could not already read; it makes finding it cheap. Bounded by the snippet cap
  (160 characters), the result cap (100 per call) and the two consent switches. ⚠ When per-app
  templates land, *may search inside files* must be its own permission, distinct from *may list
  files* — as Mia's plan for this operation takes its own grant (CS-D9, unbuilt).
- **(c) A deleted or replaced document quoted from the index.** The index is reconciled only by a
  pass. *Mitigated at the read:* every result is checked against the realm before it is returned —
  live, untrashed, and still the content id that was indexed — so a delete, a trash and an
  overwrite all hold on the next call with no pass (`FilesContainingOperationTest`,
  `ContentSearchSeamsTest`). ⚠ The text itself stays in the index file until a complete pass
  reconciles it; see (e).
- **(d) Another realm's documents surviving a reset.** *Mitigated:* the realm wipe removes the
  index file, every store in that wipe is attempted even when an earlier one fails, and a pass
  running across the wipe is refused its writes by the generation it holds
  (`aRealmResetRemovesTheIndexFileAndTheSearchSaysNothingIsIndexed`,
  `aPassThatOutlivesAClearWritesNothingAfterIt`).
- **(e) The reconcile never runs.** ⚠⚠ **Open, and by decision:** as built, **nothing in production
  calls the document pass** (`drive-content-search.md` §10.5), and no screen offers the switch. So
  on a shipped build the index is empty and (a)–(d) describe a surface that is reachable only
  through tests. The slice that gives the pass a call site makes (a) and (c)'s "until a pass" real
  and must re-read this entry.
- **(f) A hostile document.** Extraction parses untrusted bytes inside the proxy process. The one
  extractor that exists decodes plain text — no structure is parsed — under a 1 MiB read cap applied
  before the read; a failure or a throw is one counted document, never the end of a pass.
  ⚠ PDF and office formats (CS-2, CS-4) bring real parsers: each is listed in its note above
  (PDFBox, the Android framework's engine, PDFKit, ImageIO; for Office documents a ZIP reader, a
  DEFLATE decoder bounded by the caller and an XML scanner with no DTD processing, all in common
  Kotlin, CS4-D2/D3) with its budgets. A throw from any is still one counted document.
- **(g) The query as syntax.** A query is split into terms and each is passed to FTS5 as a quoted
  string or to `LIKE` with its wildcards escaped, bound as parameters; nothing in it is an operator
  (`queryCharactersAreTextNotSyntax`).
Residual risk: **Low** today (the pass is not reachable in production); **Medium on a lost
unencrypted desktop** once it is, for the same reason and to the same degree as the plaintext
content cache it derives from. House Rule #1 unaffected.

**T-C-24. Lines of a document synced as amount mentions.**
Actors: AD1 (a lost or stolen device of the realm), AD3 (same-user malware, or a compromised or
buggy admitted first-party app), AD5 (the relay operator). Assets: A48, and A5 by derivation.
Invariants: I1 (the relay sees ciphertext only).
`core-chain-aggregates.md` A2 adds a synced row that carries a line of a document's text.
- **(a) The relay.** *Mitigated by construction:* rows are sealed like every other (A2); the relay
  learns block count, size and timing (A48), as for labels.
- **(b) A device that never opted in holds document text.** ⚠⚠ **Accepted, by design:** a mention
  syncs to every device of the realm, so a device whose own content-search switch is off still
  holds up to 160 characters around each amount another device found — text its own index would
  never have kept. Bounded by: the realm switch, which every writer needs and whose explicit
  withdrawal deletes every mention realm-wide; the line cap, enforced by `AmountMention.create` (⚠ not
  re-checked on ingest, so a buggy writer is not stopped by it); and the device's
  at-rest posture for realm rows (A2's store), which already holds the file *names*, and for most
  devices the bytes, of the same documents. ⚠ A device that holds a realm's rows but not its file
  bytes — a phone with an emptied cache — is where this is a real increase.
- **(c) A shared folder's document leaking into the personal realm.** *Mitigated for members:* a
  member's shared documents live as `SharedFile` rows in the shared realm's own runtime and are
  never walked. ⚠ **An owner's shared folders are walked**: sharing is additive, so their files stay
  the owner's personal `File` rows, and their mentions are the owner's own data in the owner's own
  realm, which is no leak across realms. Not test-pinned: a walk that learns to descend into
  placements must exclude them.
- **(d) An admitted app reading mentions.** Any admitted first-party app can read the relation, as
  it can read `labels` and the files themselves (T-C-23 (b), T-SP-01); no per-app permission exists.
  ⚠ **Mia reads them** for "how much did I pay for X" (`core-chain-aggregates.md` A4), only under
  the user's `DOCUMENT_TEXT` grant — the one that already lets it quote document passages — through
  a fixed policy that filters on content id, line and role and aggregates nothing (MQ-D10). The
  lines it reads are the ones the answer shows.
- **(e) Stale text after a delete.** *Mitigated at the next complete pass:* the mentions of the
  contents the index holds and no longer links (an overwrite's old content, a deleted file's) are
  tombstoned and deleted, and a content whose rows could not be tombstoned is kept until a pass can.
  Until then an orphan stays in the realm; a reader that starts from live files never sums or shows
  one. ⚠ Not after an index rebuild or clear (it forgets what it held), and not for a content no
  device ever reconciles again (the only device that indexed it was removed): those stay until a
  realm switch-off or reset.
Residual risk: **Low–Medium**, driven by (b). House Rule #1 unaffected.

**T-C-25. A document's text synced on the content plane.**
Actors: AD1 (a lost or stolen device of the realm), AD5 (the relay operator). Assets: A49, and A5
by derivation. Invariants: I1 (the relay sees ciphertext only).
- **(a) The relay.** *Mitigated by construction:* the blob is sealed like every content blob. ⚠ It
  newly learns, per file, one more edge register and, once a blob is published, its size, and so
  **that a file has extractable text** and roughly how much. Since CS3-D7 (2026-12-07,
  `drive-content-search.md` §24.11) the text is DEFLATE-compressed before sealing wherever the
  platform has a deflate (not the web), so the size is the compressed one: it now also reflects how
  repetitive the text is. Not padded. A decoder refuses a claimed length over 4 MiB and any stream
  that does not inflate to exactly its claim, so a realm device cannot make a reader inflate more.
- **(b) A device holding text without the document.** ⚠⚠ **Accepted, by design:** that is the
  feature. A device that never downloaded a document may hold its text at rest, in the local byte
  store and in A47. Bounded by both halves of `TEXT_IN_DOCUMENTS`: a device fetches text only with
  its own switch on, and only a realm with the realm switch on publishes any.
- **(c) A blob addressed as the file.** *Mitigated:* a text slot never resolves to the file's own
  content id or hash, so a text emit cannot replace a document's manifest
  (`FileBytesPropertyWriterTest`). Nor is one written for a file that moved on to other content
  since the walk: the publish checks the row's content, then emits bound to the slot's derived id,
  so an overwrite in between cannot redirect it (`ExtractedTextSlotTest`).
- **(d) A realm device's text believed over the bytes.** ⚠ *Accepted:* a marked content is indexed
  from the published text even where the document is local (CS3-D5 case 1), so a realm device can
  make every other device's search find words a document does not hold, or miss ones it does. The
  same trust the realm already gives a member's file bytes and mention rows (A4, A48). Search
  results only; nothing else reads the text.
- **(e) Text left published after a realm-wide off.** *Mitigated, eventually:* every device whose
  walk can place a marked content replaces its blob with a withdrawn one, and only then forgets
  the mark (CS3-D6), so the record of what to withdraw outlives any failed upload. ⚠ *Accepted:*
  until a device holding the file runs a pass, the text stays on the relay (sealed) and on devices
  that fetched it but have not yet checked the off; a trashed file's blob is not withdrawn, and goes
  with its last edge. ⚠ *Accepted (2026-12-07, `drive-content-search.md` §24.5):* a withdrawal
  overwrites the slot's manifest in place, but the **old chunks stay on the relay** (sealed,
  undescribed) until an operator reclaim; the automatic sweep never frees undescribed ciphertext.
  They are reachable only through the old manifest, so only by a realm-key holder that fetched it
  before the withdrawal, and they remain exposed to a later compromise of the realm key.
- **(f) Text read out of pixels (CS-3b).** ⚠ *Accepted:* the OCR slot carries what a camera saw in a
  photo (a receipt, a whiteboard, a street sign), not only a document's words: the text A47 and the
  OCR mention rows already hold, newly on the relay (sealed) and on realm devices that never had the
  photo. Bounded by both halves of `TEXT_IN_IMAGES` on the publishing and the fetching device.
  ⚠ Since CS5-D22 (2026-12-08, `drive-content-search.md` §24.13) every device with a document
  index offers that switch, so a fetching device may be one that reads no pixels itself (Android,
  Linux, Windows); the bound is unchanged, and a device still holds OCR text only under its own yes.
  The relay learns, by the edge register filling, **which photos have text in them**; never which have
  none, since a blank reading is not published.
- **(g) A browser holding the text (CS-6a, 2026-12-11, `drive-content-search.md` §27).** *Mitigated:*
  the cached blobs are resealed under a key derived from the realm's shared volume key, with the slot
  path as associated data, so a blob copied to another path does not open; the searchable plaintext
  (A47) exists only in the tab's memory. ⚠ *Accepted:* the seal adds nothing against a reader of the
  origin's storage before a passkey wraps the realm key, since the derived keys sit in the same origin
  then, as for all of the browser's realm data. ⚠ *Accepted:* script running in Drive's origin can
  call what Drive's allowlist names, so it can search the realm's document text and **turn the realm
  switch on or off** (on: every device starts reading documents; off: the published text is
  withdrawn). The same reach iOS Drive's own Settings has; the apex holds the keys and the text.
- **(h) A browser publishing text (CS-6b, 2026-12-11, `drive-content-search.md` §27.7).** *Mitigated:*
  the browser publishes only what the common readers every native device runs read out of bytes it
  holds (CS6-D12), through the native pass, so a race with a native publisher writes the same text
  (CS6-D11) and CS3-D4's first writer stands; it never publishes a PDF's text layer (no reader in a
  browser) or OCR text. The Office parsers run memory-safe in the tab under CS-4's budgets and an
  8 MiB cap on what one reader is handed (CS6-D13), decided before any byte is read. ⚠ *Accepted:*
  the browser's blob is uncompressed, so the relay learns the raw text length of what a browser
  published, where a native publisher's would show the compressed one ((a)). ⚠ *Accepted:* a
  hostile file can hold the tab while it is read (no clock bounds a read), and script in Drive's
  origin can make the browser publish whatever text it uploads as a file, which is no more than it
  could already do by uploading the file. ⚠ *Accepted:* this is (d) with the browser as the realm
  device whose text is believed.
Residual risk: **Low–Medium**, driven by (b). House Rule #1 unaffected.

### 8.5 Key management and revocation

**T-K-01. Revoked device keeps publishing blocks.**
Actors: a compromised former member. Invariants: I4.
Defense: On revoke, the realm advances an epoch. A signed `DeleteBlock` targeting the
revoked device's `Device` entity is propagated to every other realm device (per
[`sync/design.md`](design.md) §2.6 "Revocation is a tombstone"); they refuse to accept
blocks signed by the revoked device with a post-revocation HLC. **Relay-side push
rejection landed 2026-05-05** ([ADR 0006](../adr/0006-sync-tombstones.md)): the tombstone carries
`revokedDeviceId` so the relay extracts it and revokes the device's
`KnownDevicesStore` entry; subsequent `/sync/push` from the revoked device's JWT
returns 401. Without this, a revoked device could keep spamming the relay's
mailbox until tombstones propagated to every other realm device — wasted relay
storage + a real attack window. The revoked device's own `DeleteBlock`s are also
rejected post-epoch-rotation (revocation cannot be used as a delete-bomb). The revoked device can
still decrypt what it already has.

⚠⚠ **CORRECTED 2026-08-21 — the personal realm does NOT rotate volume keys.** This entry previously
read *"Volume keys are rotated under the new epoch and re-wrapped for the remaining realm devices …
it cannot read anything encrypted under the new epoch."* The first clause is unbuilt and the second
is therefore false. Measured against the code:

* `RevokeDeviceImplementation` rotates nothing — it removes the row, emits the tombstone, and posts
  admission revocations.
* The only rotation in the tree is `SharedRealmGrantManager.rotateAndRegrant` — **GR-7, shared
  realms only.**
* ⚠ It is not merely unimplemented, it is **not expressible as designed**: `deriveKeys(phrase)` is
  `Argon2id(entropy) → HKDF → sharedIdentityKey + sharedVolumeKey`, so the volume key is a
  *deterministic function of the phrase*. There is no wrapped-key indirection to re-wrap, and A2/A3
  (per-volume, per-epoch keys) have no implementation — the only `epochKey` in the tree is
  `RealmSchemaEpochWriter`, an unrelated schema namespace. `sync/design.md` §"Actions" and its §525
  test plan carry the same unbuilt promise.

**What actually contains a revoked device: relay-side access revocation, and nothing else.** The
JWT/`KnownDevicesStore` cut is the whole control. ⭐ That is also what Signal relies on, and Matrix's
extra layer (rotating the group session so new content is not encrypted to the removed device) is
the thing Tenshu lacks — a real gap, but a narrower one than the old text implied, since it only
covers new data reaching a device that has *already* lost relay access.

⚠⚠ **And for an owner device it would buy nothing even if built** (§5b.9 / §5b.11 of
[`admission-revocation-names-the-capability.md`](../proposals/admission-revocation-names-the-capability.md)):
an A1 holder re-derives the volume key from the phrase and re-registers itself with
`reregisterThisDevice`, so no rotation can exclude it. Matrix carries the same residual for a holder
of its Secure Storage recovery key. Any "one secret regenerates everything" recovery design accepts
this trade deliberately.

Residual risk: **Low for the modelled case** (a revoked non-owner device, cut off at the relay);
⚠ **unchanged-by-revocation for an owner device**, which §5b.9 records as the owner concept's real
cost. Plaintext already exfiltrated is out; the invariant bounds are "no *new* disclosure," which the
relay cut meets for a device that cannot re-authenticate.
⭐⭐ **DECLINED 2026-08-21 — A2/A3 epoch rotation will not be built.** Recorded so it is not
re-litigated. The reasoning, in the order that decided it:

1. **The cost is not where it looks.** *Rotation* is cheap — mint a fresh volume key per epoch, wrap
   it per remaining device, encrypt new writes under it (the Matrix model). **Re-encryption** is what
   costs terabytes, and `sync/design.md` §6 (the retired implementation plan) asked for exactly that
   (*"starts re-encryption"*, the `ReKeyingWorker` item).
   ⭐ Re-encryption also buys almost nothing: the removed device **already holds** the old data. It
   defends against a threat that has already succeeded. Neither Matrix nor Signal re-encrypts history.
2. ⚠⚠ **The prerequisite migration is the real bill, and it lands before any benefit.**
   `sharedVolumeKey` is `HKDF(Argon2id(phrase))` — a pure function of the phrase — so rotation is not
   expressible until content moves to a random per-epoch key wrapped per device. That is a key-material
   migration over every existing blob.
3. **The property bought is narrow**: new data reaching a device that has *already* lost relay access.
   The relay cut (T-K-01) is the containment, and it is what Signal relies on.
4. ⚠⚠ **It closes nothing against the case that actually motivated the question** — a stolen *owner*
   device. An A1 holder re-derives the volume key from the phrase and re-registers via
   `recoverRegistration` (`masterIdentity() ?: return` — the gate is *holding A1*, so a non-owner
   device cannot do this). No rotation can exclude the holder of the seed the keys come from.

⭐ **What is being built instead: the owner-device concept** (§5b of
[`admission-revocation-names-the-capability.md`](../proposals/admission-revocation-names-the-capability.md)).
Since relay revocation already contains every device *except* owners, the residual is owner-shaped —
and the mitigation for it is a human knowing which devices hold A1 before something goes wrong. That
is a badge, honest copy and the RG-2 phrase reveal, not cryptography.

⚠ Revisit only if the threat model gains a case this actually addresses — e.g. a shared realm where a
removed *member* must be excluded from future content. That case already has its own mechanism
(GR-7's `rotateAndRegrant`), which is why it was built there and not here.

**T-K-08. A removed device rejoins under the same identity.** *(F2′, 2026-08-21)*
Actors: a former member holding a device the owner removed.
Under option F a removed identity never returns — but the relay had no way to enforce it:
`SqliteDeviceRegistry.revoke` is a hard `DELETE FROM device`, so after a removal **no record that
the identity existed remained**, and the admit path could not answer *"has this deviceId been
removed before?"*.
Defense: a durable **removal ledger** (`removed_device`), written from `revokeIfNotStale` — i.e.
from an applied `Device` tombstone, the one signal meaning *the owner removed this device*. Both
admit paths (join flow and offer flow) refuse a `deviceId` present in it with `403`.
⚠⚠ **Written from `revokeIfNotStale` only, never from `revoke`.** `MembershipGrantRouting` calls
`revoke` for shared-realm **member** removal, a different fact; recording both would put two
populations needing opposite treatment in one ledger — the conflation that made the earlier F2
design wrong (`admission-revocation-names-the-capability.md` §7c.1).
⚠ **The ordering guard becomes more load-bearing, not less** (§7c.4): a stale retirement that
applied would write a permanent bar on a device legitimately re-admitted in the meantime, and under
F that bar never lifts. A refused tombstone therefore records nothing.
⚠ **The ledger is never garbage-collected** — deleting a row re-admits that identity. One row per
removal: unbounded by construction, trivially small in practice.
⚠ **iOS depends on RG-1 for this to be humane**: the Keychain outlives the app, so a reinstalled
device returns with the *same* `deviceId` and hits this refusal. "Start fresh" is the only supported
way to obtain a new identity, which is why it shipped first.
House Rule #1 unaffected: the rows are an owner id and a device id, both already in `device`.
Residual risk: **Low.** Bounded by the same custody as the registry it replaces reading.

**T-K-02. Race between pairing and revocation.**
Actors: AD5.
*⚠⚠ Selected successor — NOT yet an amendment (2026-09-17; reshaped 2026-11-10).*
`proposals/sync-entity-identity.md` §5b selects a device-revocation design that changes this entry's
surfaces, recorded here so the contract does not read as current while it is unbuilt. ⚠ **2026-11-10,
maintainer decision C:** the A1-signed, digest-chained, compare-and-swap **revocation roster** this note
used to describe is **dropped**, and with it the forked-roster residual (the I6 exception). Its
replacement is an **append-only set of A1-signed removal records** (and, for shared realms, downgrade
records) synced in the realm: each self-certifying and order-free, so there is no chain to fork and
no version to roll back. Clients act on device access only from those records, never from tombstones.
Authorisation is unchanged: peers act on a revocation only against an **A1** signature (membership is
not permission). ⚠ **Decision A**: removing **another** device needs A1 (the recovery phrase); there is
no queued removal for an A33-only admitter, and a self-removal is signed by the device's own key. Its
accepted residuals: (1) **no freshness guarantee** — a relay can withhold records from part of the
realm indefinitely, so those peers keep listing a device the relay already refuses (access is still
cut: the relay is authoritative for access). The chained design could only partly prevent this.
(2) A device recovered from the phrase alone cannot tell a complete record set from a withheld one.
⚠ Related: a realm whose last A1 holder is gone can neither remove another device nor publish a
record; it recovers through the phrase. ⚠ The binding amendment co-lands with the implementation, per
House Rule #2: phases R1 (the relay access route) and R2a (the client caller) are built — see
*Amended 2026-11-10* below; the record set (R6) is not.
Relay delays a revocation record so that a newly-paired device on a different branch is admitted
under the revoked device's admission signature.
Defense: `Device` entity blocks carry the realm epoch in `admittedAtEpoch`. A device
attempting to admit another at an epoch that has since been rotated is rejected on
merge. **Client-side epoch tracking landed 2026-05-05** (
`SyncManager.currentRealmEpoch` derived from
`TombstoneRegistry.tombstoneCountForType(Device.ID)` per
[ADR 0007](../adr/0007-sync-device-management.md) anchor decision 3 — derived
realm-state cache); pairing-host (`ApprovePairingRequest`) stamps the
authoritative epoch into both the master-delegation message and the flipped Device
entity. **Merge-time enforcement landed 2026-05-08** —
`SyncProcessor.resolveConflictAndSave` now drops any `Device` entity block whose
`admittedAtEpoch < currentRealmEpoch` (logged at WARN with blockId/deviceId/claimed
epoch/current epoch) before it lands in the local DB. **Recovery-race OOB epoch
fetch landed 2026-05-08** —
[`sync-relay-api.md`](../proposals/sync-relay-api.md) §3.6 specs `GET
/sync/realm-epoch` (a count of Device-targeted tombstones the relay surfaces from
its existing `revokedDeviceId` index — no new metadata leak); `RecoveryClaim
Implementation` and `GetPairingStatusImplementation` call it before stamping
their self-pushed Device entity, and seed `SyncManager.currentRealmEpoch` from
the result via `seedCurrentRealmEpoch(epoch)` so the merge-time check on
*incoming* blocks is meaningful immediately rather than waiting for tombstones
to drain. Both halves of the carve-out (the recovering device's own block AND
its acceptance of stale-epoch peer blocks) close in lockstep.

The fix introduces a bounded relay-trust residual: the relay is no longer fully
zero-trust on the realm-epoch metadata it serves. Concretely the relay can
*overstate* the count (forcing the recovering device to claim a higher
`admittedAtEpoch` than necessary — still accepted by all peers because T-K-02
enforcement is `<` only, future epochs pass) or *understate* it (the recovering
device claims a lower epoch and gets T-K-02-rejected by peers until tombstones
drain — degrades to today's known behaviour). Neither lets the relay forge an
admission, weaken existing peer-signature checks, or read user data. A signature-
attestation by an existing realm device would fully close this residual; sized
as a future proposal (would require a "realm-state attestation" block kind on
the sync wire, paid for only on recovery).
Residual risk: **Low** post-OOB-fetch (steady-state and recovery both have a
meaningful epoch view; only forged Device-entity admissions can land, and those
require a master-key compromise covered by T-K-01 / T-RC-01).

*Amended 2026-10-28 (F8) — `GET /sync/realm-epoch` is device-JWT authenticated.* It used to answer
`?ownerId=` to anyone, reasoning that the recovery call site had no JWT yet; in fact both callers
(`RecoveryClaimImplementation`, `PairingKeyInstaller`) fetch the epoch only after the relay has
registered their device key, so they always hold one. The open route was an oracle for realm
existence and the device-removal count to anyone with an `ownerId`, which is public (T-RC-08). The
relay now reads the realm from the JWT; the trust residual above is unchanged.

*Amended 2026-08-18 — the relay's own registry now respects the same ordering.* T-K-02's
enforcement above is **merge-time and client-side**: peers drop a `Device` block whose admission
the realm has rotated past, and `SyncProcessor.resolveConflictAndSave` treats a write newer than a
tombstone as a recreate. The **relay's device registry did not participate**: `POST
/sync/push-tombstone` applied `revokedDeviceId` the moment it arrived, comparing nothing, so it was
the one replica of *"is this device a member"* that ignored the ordering every peer respects.
⚠⚠ **Delivery order is not authorship order**, and the gap is unbounded in time: a retirement that
cannot be pushed (a `401` against a wiped relay, a `402` without an entitlement) waits in the
client's queue and executes whenever it finally can. Observed on real devices 2026-08-17 — a
morning retirement revoked a device that evening, minutes after it had been legitimately
re-admitted, leaving it `401`ing with no way back.

**Fix**: each admission now records the HLC the admitting client authored it at
(`device.admitted_hlc_*`, relay migration 13, carried as `admittedAtHlc` on the four admission
routes), and a `Device` tombstone revokes only when it is **not older** than that stamp —
`HlcStamp` ordering, shared with `HybridLogicalClock.compare` so the relay and its peers cannot
break ties differently. **The tombstone is still stored and served either way**; only the registry
revocation is skipped, so peers converge exactly as before.

Security posture, stated deliberately:
- ⚠ **This weakens no revocation that could previously succeed.** An absent stamp on either side
  means "unknown" ⇒ revoke, i.e. the prior behaviour, and a retirement authored *after* the
  admission it supersedes still applies. What it removes is the ability of a *stale* instruction to
  undo a *later* authorised admission — a lost-update bug, not a permission.
- ⚠ **The stamp is client-asserted**, like the `epoch` beside it, and is an ordering hint rather
  than an authentication input: a malformed value parses to `null` and degrades to "unknown". A
  device could understate its own admission stamp and thereby make itself easier to revoke; it
  cannot make itself *harder* to revoke than the tombstone's own clock allows, because the
  comparison is against the tombstone the realm authored.
- ⚠ **Self-re-registration is deliberately not special-cased.** `RealmRegistrar.reregisterThisDevice`
  re-admits *this* device and so refreshes the stamp — but producing that admission requires the A1
  master identity, which per **T-K-04** already makes per-device revocation meaningless for its
  holder. ~~A pairing joiner holds no A1 and therefore cannot refresh its own stamp: the capability
  boundary enforces "a revoked joiner cannot launder away its revocation" without a check.~~
  ⚠⚠ **False since delegated admission (§8.17), corrected 2026-11-25:** a joiner holds an A33 chain,
  and both pairing routes write the stamp for whatever device a chain-holder names — itself
  included. The boundary is now an explicit relay check; see *Amended 2026-11-25* below and T-DA-07.
- **Relay data shape** (House Rule #2): three nullable columns holding a logical clock — physical
  millis, a counter, and the authoring device id, which the relay already sees on every block's
  HLC. No plaintext, no new identifier class, House Rule #1 intact.
- ✅ *Amended 2026-11-10 (`sync-entity-identity.md` §5b R3):* **every admitting route is stamped** —
  `recovery-claim` and `/sync/realm-member/admit` gained an optional `admittedAtHlc`, and
  `SharedRealmDeviceAdmitter` stamps `/sync/admit-device` from the realm's own clock (so the stamp
  names the realm-local id, T-GR-05). Absent still means "unknown" (a pre-R3 client).
  ⚠⚠ **Correcting the bullet above:** "it cannot make itself *harder* to revoke" was false. A stamp
  from the future made every honest later revocation stale — an unrevokable admission — and on the
  member-admit route the **member** writes its own stamp. ⇒ every registering route now clamps a
  stamp later than the relay's clock to that clock (`routing/AdmissionStamp.kt`), so an admission is
  never ordered after a revocation authored after it. Understating stays possible and harmless.
Residual risk: **Low** — unchanged for forged admissions (still T-K-01 / T-RC-01), and the
stale-revocation lost update is closed for the four routes that carry the stamp.

*Amended 2026-11-25 — a delegated admission never moves a registered device's stamp (T-DA-07).* The
ordering rule above trusts the stamp, and the 2026-08-18 note rested that trust on "only A1 can
re-admit". Delegated admission (§8.17) removed the premise without revisiting the conclusion: any
member device holding an A33 chain can post `POST /sync/pairing/response` or an approved
`POST /sync/pairing/offer-response`, and both queue a registration carrying a client-asserted stamp
(clamped to the relay's clock, so "now" is always available). Two consequences, found by review and
reproduced in relay tests (`DelegatedAdmissionStampRefreshTest`):
- **Queued.** `DeviceRevocation` refused any removal authored before the newest stamp *queued* for
  the device — so posting was enough; the response never had to be fetched.
- **Delivered.** Fetching the response re-registered the device unconditionally, replacing the stamp
  on record.

A device naming **itself** as the new device (its own id and key, its own chain, a fresh
`pairingSecretHash`) passed every check: the approver was the authenticated poster and registered, the
chain verified, the removal ledger did not list it yet. Repeating that — or two member devices
admitting each other — kept the stamp ahead of every removal authored before the latest refresh. The
relay answered `200 {"applied": false}`, which the remover's outbox files as "added back since" and
does not resend (*Amended 2026-11-12* below), so the user was told the truth about a state the removed
device had manufactured. ⚠ The win rate of the race on a real deployment is **unmeasured**; the
mechanics are pinned by tests on both routes.

**Defence (relay only, `routing/QueuedAdmission.kt` + `verifyAdmissionDelegation`):**
1. **An admission whose new device is its own approver is refused** — `403`, at post, on both routes
   (`DelegationOutcome.SELF_ADMISSION`). Chain admissions only: an A1-signed one names no approver.
2. **A queued delegated admission orders no removal of a device that is already registered**
   (`queuedAdmissionStamp`). Its stamp counts only while the relay does not hold the device.
3. **Delivering a delegated admission of an already-registered device writes nothing**
   (`applyQueuedRegistration`). The id is derived from the key (§7i), so the key on record is already
   the queued one; only the stamp would have moved.
4. **A queued admission that can no longer be delivered orders nothing** — its approver was removed or
   key-revoked since the post, or the device itself was removed. Before, such a stamp still made a
   removal "superseded" by an admission that could never land.

Guard 1 alone would leave two colluding members (T-DA-01's stolen device and the rogue it admitted)
refreshing each other; guards 2 and 3 are the invariant, and each is pinned by a test that fails
without it.

What is deliberately unchanged:
- **A1-signed admissions still refresh**, queued and delivered, on the pairing routes as on
  `/sync/admit-device` — T-K-04: per-device revocation is already meaningless against A1's holder.
  ⚠ An A1 delegation over `pairingDelegationMessage` carries no nonce, so it is a bearer statement for
  that `(key, id, epoch)`; it is posted by the A1 holder to the relay and to nobody else, so replaying
  it needs the relay (which owns the registry anyway) or the A1 holder.
- **A delegated admission of a device the relay does not hold records its stamp**, queued and
  delivered — the 2026-08-17 incident's shape (a device the relay forgot, re-admitted, then hit by an
  older retirement). Such a device has no relay access for a removal to cut.
- **Re-pairing a registered device through another member is still accepted and delivered**
  (`admission-revocation-names-the-capability.md` §7j.10.1's edge, and its `RejectRepeatedDevice`
  consequence, are untouched). ⚠ **Behaviour change, accepted:** that re-pair no longer supersedes a
  removal of the same device authored earlier and delivered later — the removal applies and writes
  the ledger. That is the outcome an on-time delivery always had (F2′ refuses the re-pair of a removed
  id), and it agrees with the signed-record plane, where only an A1-signed re-admission supersedes a
  removal (*Amended 2026-11-11* below).

House Rule #1: no new data — the rule reads the chain a queued registration already carried and the
registry the relay already holds. No wire field, route or stored row changes ⇒ no
`RELAY_PROTOCOL_VERSION` bump, no service-version bump (House Rule #9). Takes effect on a relay
redeploy.
⚠⚠ **Checked the same day and left as designed — `/sync/realm-member/admit`.** The shape is there: a
shared-realm member may re-admit a device its own authority already admitted (honest clients do, in
`MemberSelfBindObserver.readmit`), each post writes a fresh member-asserted stamp, and an A1
`/sync/device-access/revoke` of that one device authored before the latest post is stale. Reproduced
(`MemberAdmitStampOrderingTest`). It is **not an evasion**, because a per-device removal is not a
boundary on that route: the removal ledger deliberately does not fence a member's re-admission
(`sync-entity-identity.md` §5b R1, *"which must stay re-mintable"*), and the admit body is a master-signed
capability plus an authority-signed binding with no nonce and no JWT — so after an **applied** removal
the same device posts the same bytes again and is registered again (same test class). Freezing the stamp
there would stop nothing a member can do, and would take from an honest leave-then-rejoin its protection
against its own delayed self-removal (R3's purpose). What removes a member is the master-signed
`/sync/realm-member/revoke`: it compares no stamp, purges every device of the authority and refuses its
re-admission, whatever stamp those devices hold. ⚠ If a per-device removal of a member device is ever
meant to hold — the ledger fencing that route — the stamp rule above must land there in the same change.
Residual risk: **Low**, given the above — the race needs a member device already in hostile hands
(T-DA-01) and now has no stamp to move.

*Amended 2026-11-10 — an explicit device-access revocation route (`sync-entity-identity.md` §5b,
phase R1; the first built piece of the selected successor above).* `POST /sync/device-access/revoke`
reaches `DeviceRegistry.revokeIfNotStale` — key removal plus the permanent `removed_device` ledger —
without a `Device` tombstone. Until it, an applied tombstone was the **only** path there, authorised by
nothing but the pusher's JWT. Its authorisation is a **signature**, never a JWT and never the realm
kind — one realm-agnostic route:
- **`master`**: A1 over `DeviceAccessRevocation.message` (tag `tenshu-device-access-revoke-v1`,
  length-prefixed; `ownerId`, `deviceId` and the three fields of the authored HLC), verified against
  `realm.masterPublicKey`. May name any device. For a shared realm that is the shared realm's master.
- **`self`**: the same fields under tag `tenshu-device-self-revoke-v1`, verified against the **named**
  device's registered key — so a self signature can name only its signer. ⚠⚠ A device without A1 (an
  ordinary paired joiner, a shared-realm member) can therefore remove only itself: the rule the
  member-device tombstone stopgap (T-GR-08) imposes on the tombstone path, here by construction rather
  than by a membership lookup, so it holds when this route replaces the tombstone trigger. A hostile
  relay can forge neither signature. Distinct tags keep a device-key self signature apart from
  everything else that key signs (`A4SignedFamiliesTest`) and an A1 one apart from A1's other messages
  (`CrossFamilySignatureTest`).
- ⚠ **Not A33, and no queue.** A delegated admitter has no form here. Per decision A (2026-11-10)
  removing another device needs A1 — the recovery phrase — and there is no queued removal; after the
  cutover an A33-only device can remove only itself.
- **Assumption (maintainer, 2026-11-10)**: A1 holders are trusted, an accepted risk. For a shared
  realm every owner device holds the shared master (wrapped to the owner's A13) and is the realm's root
  of trust; no per-device split of it is planned. The gate defends against members and the relay, not
  against an owner device. Members stay trusted with content (T-GR-06).
- **Ordering**: the same rule as the tombstone (`DeviceRevocation.applyAccessRevocation`, shared
  code): a request authored before the admission on record, or queued for delivery, is stale and
  changes nothing (`200 {"applied": false}`). The stamp is **required** here and inside the signature,
  so it cannot be refreshed in transit. ⚠ *Since 2026-11-25* a queued **delegated** admission counts
  only for a device the relay does not hold, and only while it is still deliverable (above).
- ⚠ **Replay**: a signed request is a bearer statement once made, and the relay sees it. Replayed after
  a *stamped* re-admission it is stale. Since R3 every current admitting route stamps, so it applies
  only after a pre-R3 client's stampless admission — the "absent stamp means unknown" residual. A self request cannot be
  replayed against a device re-registered under a **new** key, since it no longer verifies.
- House Rule #1: a realm id, a device id, a logical clock and a signature the relay can verify but
  not mint. No new table, no new identifier class; the device id is already in `device` and
  `removed_device`.

⚠⚠ **What this does NOT close yet.** The `Device` tombstone side effect is unchanged: any admitted
device can still revoke another by pushing one (only the T-GR-08 stopgap narrows it, for shared-realm
members). Per the maintainer's decision, *data endpoints never mutate access control*: the planned
cutover is protocol **2** (a client that revokes through this route; the relay ignores its `Device`
tombstones as access signals) followed by minimum **2** (the side effect and the stopgap deleted; a v1
client's tombstone push is `426`-refused, never silently ignored, so no removed device is left
authenticated by a revocation that quietly stopped working). ⭐ **Stage one shipped (R2b, protocol 2):**
the relay acts on a `Device` tombstone only when it was pushed below protocol 2, so an **honest** current
client never mutates access control through a data endpoint. ⚠⚠ *Corrected 2026-11-11 (PR review):* the
version is the one the push **declares**, and the minimum is still 1 — so a modified client holding any
JWT can declare protocol 1 and still evict another device (and a shared-realm member can still do it to
itself only, by the T-GR-08 guard). The downgrade residual closes only at R5 (minimum 2). A device without
A1 is refused (`RecoveryPhraseRequiredError`) before removing another, never half-removed. Since R2a the client signs a route request
at removal time and queues it durably beside the tombstone, both at **one** authored HLC (the planes'
staleness checks cannot then disagree), sent before the tombstone — after it when the device removes
itself, since the route cuts its own JWT. Decision A ("an A33-only admitter cannot remove another
device") is therefore enforced by the honest client until R5, not by the relay. The realm epoch still counts
tombstones. Residual risk for T-K-02 is unchanged by this amendment; the
route is the capability the cutover needs.

*Amended 2026-11-11 — signed device records (`sync-entity-identity.md` §5b R6a).* The client's authority
for "is this device removed" is now a synced, append-only set of **signed** `DeviceRecord`s, not the
absence of a `Device` row. A record is valid only if its signer's key is bound by construction — A1:
`ownerIdForMasterPublicKey(key) == ownerId`; self (removal only): `deviceIdForPublicKey(key) ==
deviceId` — and the signature verifies; the newest valid record per device decides. A removal record's
signed bytes are the `/sync/device-access/revoke` request's, so the two planes share one stamp. Clients
drop an incoming `Device` row for a removed id at ingest (a removed device can no longer reappear by
pushing a rename before its cut) and take the row out when a removal record arrives.
- ⚠⚠ **What it does and does not protect.** Blocks are not signed per device (envelope authentication
  is an HMAC under the realm key, T-K-05), so a record does not stop a removed device's *writes* — the
  relay's access cut does that. Records protect the **roster**: the device list and anything that treats
  it as membership, which is what RO-3 builds on.
- ⚠ **Supersession** is by an **A1-signed re-admission record** only (R6b; maintainer decision
  2026-11-11) — never by anything self-published, because anyone holding the realm key can write a
  row. Sound because only A1 paths can re-admit a removed id (the relay ledger refuses it on pairing).
  Residual: a hostile relay that let a removed id back through pairing leaves it shown as removed — the
  fail-safe direction.
- ⚠ **Append-only against a realm-key holder** (R6b, 2026-11-11): a tombstone neither deletes a record
  nor keeps one out, and an incoming record is stored only if it verifies and no valid record already
  holds its key — so neither a delete nor a same-key overwrite (LWW) can erase a removal. A1 holders
  re-emit the valid set each start, so relay body GC cannot hide a removal from a later joiner.
  Withholding by the relay stays the accepted no-freshness residual (decision C). Shared realms: R6c.
- R6c (2026-11-11): the HLC-tip divergence check (§11.3) treats a device the records remove as unknown,
  so a removed device's stale tip neither raises nor pins a divergence warning. Detection for every
  admitted peer is unchanged.
- House Rule #1: records are ordinary encrypted blocks; the relay sees ciphertext.

*Amended 2026-11-29: a tombstone for the root folder is never applied (robustness, not a boundary).*
The second type-level exemption from tombstones at ingest, beside the append-only records above, and
for a different reason. The container gate refuses a file block older than a tombstone on any of its
ancestor folders, and the personal realm's root folder `/` is an ancestor of every file, so one
authenticated tombstone naming it would empty the library on every device and keep a joining device
from receiving it. What the client does:
- `SyncProcessor.recordAndDecide` drops an authenticated tombstone whose target is the personal
  realm's root folder row before recording it: nothing is deleted, and nothing is stored.
- A tombstone for the root that is in a device's store all the same (recorded by a build without the
  drop, or by the device itself at emit) is not a deletion point: `TombstoneRegistry.deletionPointOf`
  answers none for the root, so the gate refuses nothing on its account, and the subtree reaper
  never cascades from the root's row.
- ⚠⚠ **Not a security boundary.** Anyone holding the realm key can still tombstone each top-level
  folder one by one, with the same effect on the library; envelope authentication (T-K-05) is the
  only thing between a tombstone and its target. The rule removes a single block that destroys
  everything by accident or by a defect, and changes no threat's residual risk.
- ⚠ Emit is not guarded: no file op deletes or moves the root any more, but a device that did delete
  its root row would still author the tombstone (`tech-debt.md`, the root-folder bullet).
- House Rule #1: unchanged. The check is on the client, against a wire name the relay cannot read.

*Amended 2026-11-12 — a removal the relay did not apply is never shown as done (maintainer decision).*
Before this, a `/sync/device-access/revoke` the relay refused was dropped with a log line, and Control
went on showing the device as removed while the relay still admitted it. That is the dangerous
direction: the user believes access is cut when it is not. The client's outbox
(`PendingDeviceAccessRevocation.relayState`) now keeps every answer that did not apply, and Control's
*Manage devices* names it on the removed device's row (`GetDeviceAccessRevocations`). The causes are
mostly **not** hostile, so each is handled on its own terms:
- `404`: a relay that predates the route, or one that no longer holds the realm (reset, data loss).
  **Kept and retried** (it is the only access cut since R2b), and shown as not confirmed.
- `426`: protocol skew mid-rollout. **Kept and retried**; an update on either side clears it. It was
  once filed as terminal, which would have lost the cut.
- `200` with `applied:false`: correctly refused, because the relay holds a later admission (the device
  was re-admitted after this removal). Kept for display only ("added back since").
- Any other `4xx` (a bad signature, malformed bytes): a signing or encoding mismatch between versions,
  or a forged request. Kept for display, **never resent** (the same bytes get the same answer), and
  shown as "not removed at the relay — the device can still connect". Removing again signs afresh.
- ~~⚠ Device-local: the outbox is not synced, so only the device that made the removal shows its state.~~
  *Superseded the same day (§5b R6d, full-PR review):* every device that ingests a valid removal record
  queues the record's own signed bytes in **its** outbox and delivers them, so each shows its own relay
  answer, and a removal whose author never sent it (outbox purged by Forget, device lost, relay down) is
  still delivered by any other device. ⚠⚠ Safe from every sender, hostile ones included: the route applies
  a removal only when it is newer than the admission on record, so a repeat is a no-op and a replay can
  never undo a later re-admission; the bytes are the A1/self signature the record already carries, so a
  sender gains no authority it did not have. The removal of another device is also drained **outside**
  the push gates (`402`, storage bound elsewhere, this device's own `401`): it is credential-less, and a
  lapsed subscription must not keep a stolen phone connected. No relay change (House Rule #1).
  ⚠ A hostile relay can still answer `200` and not cut access; that is T-K-02's existing relay-trust
  residual, unchanged.

**T-D-01. Relay tampers with a Device entity block.**
Actors: AD5. Invariants: I1, I4. Assets: A4 (by extension), A6.
A hostile relay rewrites a `Device { isAuthorized = true, deviceId = X, ... }` block
to flip a flag, change a public key, or admit a device the realm never approved.
Defense: every `Device` entity block is a `SyncBlock` signed by an admitted A4 key
through the master-delegation chain (per [`design.md`](design.md) §2.2 "Authority"
+ [ADR 0007](../adr/0007-sync-device-management.md)); merge-time signature
verification rejects tampered blocks. Same family as
T-T-04 (relay tampering with forwarded data is detectable via signatures or HLC
divergence).
Residual risk: **Low.**

**T-K-05. Forged tombstone by revoked device.**
Actors: AD2 with stolen device key. Assets: user data integrity. Invariants: I4.
A revoked device emits a `DeleteBlock` for entities the legitimate user wants to
keep.
Defense: Tombstones are signed; the master-delegation chain is checked at merge
time. Once revocation has propagated and the realm has rotated the epoch, blocks
(including tombstones) signed by the revoked device are rejected. During the
revocation window, T-K-01's data-exfiltration consideration also applies; the
delete-bomb risk is bounded by the same window.
Residual risk: **Low** post-revocation propagation. **Medium** during the window
(coupled to T-K-01).

*Amendment (Fx, 2026-10-26: corrects the Defense above to match the code).* ⚠⚠ **Tombstones are
not signed**, and no delegation chain is checked at merge. `DeleteBlock` has no signature, MAC or
ciphertext field (`services/sync/sync-service/.../DeleteBlock.kt`), and `processDeleteBlock` applies one after
HLC checks alone. So a tombstone is not rejected for coming from a revoked device; the receiver
cannot tell who authored it at all. What bounds this threat in practice is the **relay**: after
revocation it refuses the revoked device's JWT (T-K-02), so the device can no longer *push*. That
holds only while the relay is honest. An AD5 relay can forge tombstones directly, without any
device key (T-T-02 amendment), which makes the stolen key unnecessary.
Residual risk: **Low** post-revocation against an honest relay (JWT refusal, not a signature).
**Medium** during the revocation window. **High** against AD5 (T-T-02). Fix: finding Fx /
D4 in [`relay-metadata-minimisation.md`](../proposals/relay-metadata-minimisation.md).

*Amendment (envelope authentication, 2026-10-27).* The AD5 path is closed: the relay holds no realm
key, so it can no longer forge a tombstone (T-T-02 amendment). ⚠⚠ The revoked-device path is
**not** closed by it, and the Defense above still overstates what holds: the personal realm key never
rotates, so a revoked device still holds the key the tag is computed under and can mint a tombstone
that verifies. What stops it is still only the relay refusing its JWT (T-K-02). For a **shared**
realm, rotation retires the removed member's key and ingest accepts a retired-key block only if its
HLC predates the retirement (+5 min skew, `sync-envelope-authentication.md` §3.5) — but shared-realm
tombstones do not travel on the shared stream at all yet, so that rule covers blocks only.
Residual risk: **Low** post-revocation against an honest relay. **Medium** during the revocation
window. **Medium** against a revoked device colluding with an AD5 relay (needs both; was High against
AD5 alone).

**T-K-03. Device loses a volume key.**
Actors: user error, device fault.
Defense: Volume keys are present on at least one other device at all times (the realm must have
≥2 devices for this invariant; for single-device realms, the recovery code is the only backup).
For realms with ≥2 devices, any surviving device can re-share the key to a replacement device via
pairing.
Residual risk: **Low** for multi-device realms. For single-device realms, **the recovery code is
load-bearing**; if the user has lost both the device and the recovery code, data is gone (I7, by
design).

**T-K-04. Master identity key compromise.**
Actors: AD5, AD3 via client compromise.
Defense: The master identity key is derived deterministically from the recovery code mnemonic. It is
not written to disk in plaintext; it is reconstructed on demand by devices that have been
bootstrapped with it, and kept only in memory. If it leaks, the user must initiate an identity
rotation — generate a new master identity, re-pair all devices under it, revoke the old one, and
re-encrypt data they wish to carry forward.
Residual risk: **High** if it leaks; catastrophic. Surface area for leakage is small (in-memory
only, derived from recovery code), so likelihood is correspondingly low. Document the rotation
procedure explicitly.

**T-K-06. A1 recovery from a headless-autoload device.**
Actors: AD1 (lost/stolen device already past first unlock), AD3 (on-device malware).
Assets: A1 (and the seed it derives from). Invariants: I1.
On the **default headless posture** (`control-keep-device-unlocked.md`, no expert lock set) the
recovery phrase is sealed under a hardware-backed keystore key the OS releases without user
interaction after the first device unlock post-boot. An attacker who holds the device **already
unlocked**, or who can defeat the hardware keystore, can recover A1 without any Tenshu-level
passphrase/biometric — the app-level unlock that the old forced floor provided is gone by default.
Defense: hardware-backed + non-exportable key material, **StrongBox where available**; FBE +
after-first-unlock accessibility protects a fully-powered-off / pre-first-unlock device (the
lost-powered-off-phone case); the recovery code is never at rest on the device by default; and
**device-revocation still applies** — a lost device is removed via the existing revocation + GR-7
`Kr` rotation (T-K-01), cutting it off regardless of local A1 exposure. Users who want the stronger
on-device boundary enable **"Encrypt on unlock only"** (the expert hard mode), which restores the
`setUpUnlock` passphrase/biometric wrapper and the sealed-until-unlock lifecycle covered by the A1
note. The Ph1 **"Require unlock" soft app-lock is not a mitigation here** — it gates UI viewing only,
not key custody.
Residual risk: **Medium** for a device captured already-unlocked on the default posture (bounded by
revocation once the loss is noticed); **Low** otherwise. This is the deliberate
competitor-standard tradeoff — the same posture as iOS `AfterFirstUnlock` / Android non-auth
Keystore and Tenshu web (T-RC-02 / the A1 note) — chosen so background sync works without an
app-level unlock; the expert hard mode is the opt-out.

**T-K-07. An abandoned realm identity resident on a transferred device.** *(RG-1, 2026-08-19)*
Actors: whoever holds the hardware next — a buyer, a recipient, a repair technician.
On iOS the Keychain **outlives app deletion**, so uninstalling Control does not remove the realm
identity (A4 device signing key, unlock/biometric wrappers, `OWNER_ID`, relay latches). A user who
deletes the app to "remove Tenshu" before parting with the phone leaves a usable identity resident
indefinitely, and a later reinstall silently resumes it. ⚠ Not iOS-exclusive in principle, but iOS is
the live case: Android and desktop keep identity and store in one app-data directory, so clearing
app data takes both.
Defense: the reinstall gate (`ios-identity-reinstall-gate.md` RG-1) makes the resumption **visible**
at the one moment the user is present and can act on it, and offers a discard that purges the
custody bucket. ⚠ It mitigates rather than closes: the exposure window is between the app delete and
any later reinstall, and nobody is present during it. A user who deletes and never reinstalls is
still carrying the identity. The full close is an OS-level "delete app data on uninstall" the
platform does not offer, so the honest remedy remains "Forget this device" **before** deleting the
app, which the gate cannot reach retroactively.
⚠⚠ Discovering this as a *pre-existing* weakness is the point: the gate did not create it, and
before RG-1 nothing surfaced it at all.
Residual risk: **Medium** — unchanged in the delete-and-never-reinstall case, reduced to Low where a
reinstall happens. Mitigation is UX-shaped because the mechanism is the platform's, not ours.

### 8.6 Recovery

**T-RC-01. Attacker obtains the recovery code.**
Actors: AD1–AD4.
If an attacker has the 24-word mnemonic (§11.2), they can derive the master identity and decrypt
the server-side backup blob. They effectively become the user.
Defense: **Prevention only.** UI design treats the recovery code as extremely sensitive: displayed
once, displayed on a secure screen (T-C-07), never written to app storage, never shown in
notifications. The user is instructed to store it offline (paper, hardware wallet, password manager
with strong master password).
Residual risk: **High** if the user handles the code carelessly. The system has no way to detect use
of a valid recovery code by the wrong person; that's the nature of a recovery mechanism.

**T-RC-02. Offline brute-force of the encrypted backup.**
Actors: AD4, AD5 with bulk storage.
Defense: KDF tuned for expensive guessing (Argon2id with parameters sized to ~1s/guess on current
high-end GPUs, periodically revisited). 256-bit mnemonic entropy (§11.2) puts brute force outside
practical reach at 2026 compute and remains so under any reasonable projection of adversarial
compute growth; KDF parameters are the only variable worth revisiting.
Implementation (Phase 4 slice C, 2026-05-08): `KdfBackend`
(`:core-common/security/KdfBackend.kt`) abstracts Argon2id v0x13 across platforms — BouncyCastle's
`Argon2BytesGenerator` on JVM, `@noble/hashes`'s sync `argon2id` on JS.
`DefaultSyncCryptoManager.deriveKeys` runs Argon2id over the decoded BIP-39 entropy with
production parameters m=64 MiB / t=3 / p=1 / dkLen=32, then HKDF-domain-separates the output
into the shared-identity and shared-volume halves. Parameter constants live as
`KdfBackend.RECOVERY_KDF_*`; bumping them is a protocol-version change (changes all derived
shared keys), so it has to coordinate with the recovery-blob format from slice D.
Residual risk: **Low** at 256-bit entropy. Re-evaluate KDF parameters annually per §12.

**T-RC-03. Relay denies the user their own backup.**
Actors: AD5. Invariants: I7 for one user.
Defense: The user's last-known backup can be cached on any realm device and re-uploaded to an
alternative relay. Eventually: the backup blob is small enough to fit in a printed QR alongside
the recovery code, giving the user an offline copy. Document both options.
Residual risk: **Low** for users who still have any realm device. **Medium** for users who have
lost all devices and only have the recovery code (they rely on the relay to serve the blob).

**T-RC-04. Recovery code exposed in a data breach of a password manager.**
Actors: AD3 via compromise of the user's password manager.
Defense: Out of protocol scope. Treat as equivalent to T-RC-01.
Residual risk: **Accepted, documented.**

**T-RC-05. Relay retains superseded backup versions after a manifest downgrade.**
Actors: AD5. Assets: A9, A10. Invariants: I7 — *ceiling* on what's recoverable, not floor.
The user removes a volume from their recovery manifest. The client re-encrypts and uploads the
reduced blob. A malicious relay keeps the previous, larger blob and ignores the overwrite.
Defense: Partial. At the protocol level, the client POSTs the new blob with a monotonically
increasing manifest version, and signs it under the master identity; any blob the user signs is
authoritative and supersedes earlier ones. At the relay level, the client has no way to prove the
previous blob is actually deleted — a hostile relay could retain it indefinitely.
Residual risk: **Medium, accepted with caveats.** The user should treat any volume that was *ever*
on the manifest as potentially recoverable by an attacker who obtains the recovery code, until
the recovery code itself is rotated (§10). The control app surfaces this caveat when a user
downgrades the manifest: "Removing 'Photos' from recovery will stop new backups, but we cannot
guarantee the server deletes the previous backup. If you want certainty, rotate your recovery
code."

**T-RC-06. Recovery manifest metadata leakage.**
Actors: AD5. Assets: A6 (by extension).
Manifest upload frequency, blob size changes, and upload timing reveal when the user changes their
recovery scope.
Defense: None. The manifest is edited rarely; the signal is low-bandwidth. Pad blob sizes to fixed
buckets (same policy as block-size padding in T-T-07).
Residual risk: **Accepted.** Consistent with the v1 metadata-exposure stance.

**T-RC-07. Phrase capture from an unattended unlocked tab.**
Actors: AD2 (proximate adversary) with physical access to the user's already-unlocked browser.
Assets: A4 (recovery code).
The web Settings → Recovery section exposes a `[Re-display recovery phrase]` action so users who
need to re-record their phrase don't have to wipe and recover. An attacker who finds the user's
browser unlocked and unattended could navigate to Settings → Recovery, click reveal, and read the
phrase off the screen. Equivalent vector exists on native (biometric-prompt re-display); this
entry covers the web shape because the unattended-tab idiom doesn't map cleanly onto the existing
client-device entries (T-C-*).
Defense: **Dedicated WebAuthn re-challenge** at the moment of click — fresh ceremony with its own
challenge context (random + action-bound domain separator), `userVerification: 'required'`, and a
~60s freshness check at the call site so an assertion can't be stockpiled. The user is prompted
for Touch ID / passkey / hardware-key approval *even when their session is already unlocked*; an
unattended tab does not satisfy this gate. Implementation: `getDedicatedAssertion(action)` in
`web/apex/src/lib/webauthn.ts` (separate from `getPasskeyAssertion()` which mints a session
token); consumed by the `/control/settings/recovery` reveal flow.
v1 status: the auth gate is wired and tested. The phrase-reveal panel itself is staged behind a
"Coming soon" placeholder pending a Track A SDK extension that adds BIP-39 entropy alongside the
master keypair in the `tenshu-sdk-master-keys` IDB blob (Argon2id is one-way, so the entropy
isn't recoverable from the wrapped keypair). Until that extension lands, T-RC-07 is dormant — no
phrase can be revealed regardless of the gate. When the SDK extension ships, this entry's gate
is the v1 mitigation; no fallback path is enabled.
Residual risk: **Low**, conditional on the gate's correctness. The remaining surface is a
proximate attacker who can also satisfy the user's authenticator (e.g. a coerced user — covered
under T-U-02). Re-evaluate if user research surfaces a need for an "ask every time" session-mode
override during reveal sessions.

**T-RC-08. `ownerId` as a recovery capability (relay-metadata-minimisation F8).**
Actors: AD1+, meaning anyone who has seen one pairing QR, link or screenshot. Assets: A9 (the former
server-side blob), plus realm existence and the device-removal count (metadata). Invariants: I1, I7.
`ownerId = sha256(masterPub)` is **public by construction**. The pairing QR is
`tenshu://join?o=<ownerId>&d=…&k=…&s=…` (`PairingUri.kt`), so photographing it yields the ownerId.
Until 2026-10-28, three unauthenticated routes took it as their only input:
- `GET /sync/recovery-blob?ownerId=` returned the A9 ciphertext plus `manifestVersion`;
- `GET /sync/recovery-challenge?ownerId=` returned 404 for no realm, an existence oracle. The claim
  route leaked the same thing through 404-vs-401;
- `GET /sync/realm-epoch?ownerId=` returned existence plus how many devices the realm has removed.

The severity was bounded:
- the phrase is 24 BIP-39 words, 256-bit entropy (§11.2), and the blob key was Argon2id over it
  (T-RC-02), so the blob was never brute-forceable;
- no client ever uploaded a blob, so production served none.

The metadata half was real.

Defense (F8):
- the **blob routes and table are removed** (A9 amendment). Recovery never used them.
- the **challenge** names no realm and is issued to anyone. At most 10 000 may be outstanding; past
  that the relay answers 503. Each client IP (an IPv6 client per /64, since one subscriber holds a
  whole /64) gets at most `RECOVERY_CHALLENGE_RATE_LIMIT_PER_MINUTE` (default 6) and then a 429 with
  `Retry-After`. That check runs before the store, so a throttled caller holds no slot. The IP is the
  `X-Forwarded-For` Caddy sets, which it overwrites for untrusted peers and the relay port is not
  published. The limiter's own map is capped at 10 000 sources (LRU), and the IP is never logged.
- the **claim** carries the master public key. The relay verifies the signature against it *first*,
  and only then looks up `sha256(masterPub)`. So "no such realm" (404) is told only to a caller who
  proved the master key, and every stranger gets the same 401.
- the **realm epoch** needs the device JWT (T-K-02 amendment).

Residual risk: **Low.** What remains:
- (a) availability only. One source can hold at most ~36 challenges per 5-minute TTL (a burst of 6
  plus 6 a minute), so filling the 10 000 slots and delaying recoveries for one TTL takes ~280
  IPv4 addresses or IPv6 /64s acting together. Bounding a distributed flood is the open CDN decision
  (`relay-abuse-resistance.md` §"DDoS & abuse resistance"). A household behind one NAT shares one
  budget, which is ample for a recovery that needs one challenge per attempt.
- (b) the challenge route still answers, so a prober learns a relay is up, and nothing about any realm.

**T-RC-09. A refused recovery phrase must not become a realm.**
Actors: none hostile; the user who typed a wrong phrase. Assets: A1 (the master identity a phrase
seats on a device). Invariants: I1.
Until 2026-10-28 `RecoveryClaim` seated the phrase on the device (`SyncManager.initialize`) *before*
claiming. Seating is not passive: it makes the device enabled and puts A1 in memory, and the next
`SyncScheduler` tick runs the lazy personal-realm genesis (`RealmRegistrar.ensureRegistered`,
`POST /sync/realm`) for it. A valid-but-wrong phrase therefore created a **fresh, empty realm** under
it: if that tick won the race the claim found the realm and reported success, so the user believed
they had recovered and landed in an empty account; if the claim won, it failed with 404 but the realm
was registered a tick later anyway. The device was also left seated on the wrong phrase, so a retry
with the right one skipped `initialize` and kept the wrong keys.
A BIP-39 checksum catches most typos, but about 1 in 16 single-word substitutions still checksums
for a 12-word phrase, and fewer for 24 words. A phrase for a realm the relay no longer holds also
lands here (the realm was erased, or the user is on a different relay).
Defense: `RecoveryClaim` seats A1 **only after the relay admits the claim**. The challenge and the
claim need nothing seated: the claim is unauthenticated, and the device key and id are device-local.
A refused claim leaves the device unseated, and no realm is created on the relay.
`RecoveryOwnerIdBlindSystemTest.aPhraseWithNoRealm_isRefused_andCreatesNoRealm` and
`RecoveryClaimImplementationTest.claimFailure_propagates_andDeviceEntityNotSaved` pin it.
A device that already belongs to a **different** realm is refused before any relay call
(2026-10-28, maintainer decision): `RecoveryClaim` compares the phrase's ownerId with
`SyncManager.residentOwnerId` — the durable membership marker, so a *locked* device and one still in
its cold-start autoload count as set up, where `isEnabled()` would not — and throws the typed
`DeviceAlreadySetUpError`, which every recovery UI renders as "forget / disconnect this device
first". Before this, recovering realm Y on a device enabled for X kept X's keys (the `isEnabled()`
guard skipped `initialize`) while the relay admitted the device to Y, and on a locked X device it
seated Y's keys beside X's unlock wrapper and joiner payload. The **same** realm is let through on
purpose: the lock screen's "Recover" is how a user who forgot the passphrase gets back into the realm
the device already belongs to. `RecoveryClaimImplementationTest.aDeviceEnabledOnAnotherRealm_*`,
`aLockedDeviceOnAnotherRealm_*`, `aLockedDevice_recoveringItsOwnRealm_isAllowed` and
`RecoveryOwnerIdBlindSystemTest.aDeviceAlreadySetUp_isRefused_recoveringAnotherRealm` pin it.
Residual risk: **Low.** None specific to this threat; the refusal leaks nothing to the relay (it
never hears of the attempt).

### 8.7 User

**T-U-01. Social engineering / phishing.**
Actors: AD2–AD4.
Attacker impersonates support, convinces the user to read their recovery code or approve a pairing.
Defense: UI never asks the user to enter the recovery code anywhere except the explicit "I lost all
my devices" recovery flow. UI repeatedly reminds users that no legitimate Tenshu support will ever
ask for the recovery code. Pairing approval requires physical proximity to the device doing the
scanning.
Residual risk: **Medium.** Social engineering is fundamentally a human problem.

**T-U-02. Coerced user (duress).**
Actors: AD2, AD4.
User is physically compelled to approve a pairing or recover via their code.
Defense: Out of protocol scope. A duress password or duress recovery mode (fake but plausible
account contents) is a possible future feature; not in v1.
Residual risk: **Accepted.** Documented in §10.

**T-U-03. User approves pairing without checking the SAS.**
Actors: AD3–AD5. Loops back to T-P-02.
Defense: UI design. Make the SAS comparison the primary gesture, not an optional step. Approval
button is only enabled after the user confirms "the code matches" via an explicit tap. A ≥5 s delay
before the button enables on first use.
Residual risk: **Medium** by default; dropping to **Low** if the UI enforces the gesture.

### 8.8 Rei trust chain

**T-REI-01. Tenshu root developer identity compromise.**
Actors: AD4 / AD5 with access to Tenshu Inc.'s signing infrastructure, or a key-extraction
attack against the HSM. Assets: A11; by extension every user's trust in every first-party
Tenshu app. Invariants: I1, I2, I3.
An attacker who controls A11 can sign arbitrary publications, issues, and evaluations that
any Control treats as authentic — including a fabricated first-party manifest that grants a
malicious app full ambient access to user data.
Defense: A11's private side is HSM-backed at Tenshu Inc. and never leaves that
infrastructure; multi-party signing operationally required for any artifact emission.
Rotation requires a new Control binary distributed via TA4 (slow). Once a ledger-side
revocation feed exists ([`tenshu-rei.md`](../proposals/tenshu-rei.md) §5.A.3), a "this Rei
key is compromised" record can propagate without a binary update — but the bundled source
has to be supplemented at runtime to consume it, and that mechanism is itself open
([`tenshu-rei.md`](../proposals/tenshu-rei.md) §5.A.2 bundled-record update channel).
Residual risk: **High** if compromised — Tenshu's entire trust anchor goes with it.
**Low likelihood** given operational practices. Pre-ledger, rotation is slow (binary
update) and is an explicit operational concern.

**T-REI-02. Compromised REL evaluator key.**
Actors: AD3 / AD4 with access to an REL evaluator's signing identity. Assets: trust in the
Rei evaluation chain (chains rooted at A11 transit through evaluator signatures).
Invariants: depend on what the evaluator is trusted for.
An attacker uses a stolen evaluator key to sign fake "this developer is trustworthy" or
"this app's permissions are correct" attestations.
Defense: evaluator trust forms a chain — Control trusts an evaluator only via a path back
to A11 or via an evaluator the user has explicitly chosen to trust. Revocation of a
compromised evaluator key flows from any source to all sources per
[`tenshu-rei.md`](../proposals/tenshu-rei.md) §5.A.3 (cross-source revocation). The
behavioural-review tier for sandbox-exception apps ([`tenshu-rei.md`](../proposals/tenshu-rei.md)
§5.F.47) requires a higher-tier signature, providing defence-in-depth for that subset.
Residual risk: **Medium** for a targeted attack. Most exposed: pseudonymous developers
signed by a single evaluator (cross-references
[`tenshu-rei.md`](../proposals/tenshu-rei.md) §5.D.39 — the Sybil-resistance signal choice
shapes this exposure).

### 8.9 Shared realms

**T-SR-01. Shared-realm membership-change race.**
Actors: AD5. Assets: A12. Invariants: I4 for the shared realm.
The relay reorders or delays a membership-change block so a recently-removed member's
signed write is accepted by other members. Mirrors T-K-02's pattern but on shared rather
than personal realms.
Defense: shared realms reuse the existing HLC + signature mechanism. Membership changes
carry the shared realm's epoch; merge-time enforcement rejects writes whose
`admittedAtEpoch < currentSharedRealmEpoch` (same `<` rule as T-K-02). Each member tracks
the shared realm's current epoch via tombstone count over the shared realm's stream.
Residual risk: **Low** post-implementation; mirrors T-K-02's bounded residual on personal
realms. Implementation slice not yet landed.

**T-SR-02. Cross-member impersonation within a shared realm.**
Actors: a compromised member, or AD3 / AD4 holding a stolen member key. Assets: A1 of the
impersonating party, A5 within the share. Invariants: I3 for the share.
A malicious member signs writes attempting to claim they originated from a different
member.
Defense: per [`tenshu-rei.md`](../proposals/tenshu-rei.md) §2.3, writes to a shared realm
are signed under the member's own A1 identity (not A12). Authorship verification uses the
same per-block signature check as personal realms (T-T-02 / T-T-03). A12 provides
confidentiality only, not authorship — the confused-deputy attack the §2.3 design avoids.
Residual risk: **Low** by design.

**T-SR-03. Recovery of a shared realm when the owner's personal realm is lost.**
Actors: user error compounded by the single-owner shared-realm design
([`tenshu-rei.md`](../proposals/tenshu-rei.md) §5.C.22 default lean). Assets:
availability of A12. Invariants: I7 for the share.
A shared realm has a single owner. The owner loses their personal realm and didn't
include the shared realm's wrapped key in their recovery manifest (A10). Without owner
recovery, rotation authority is lost.
Defense: open per [`tenshu-rei.md`](../proposals/tenshu-rei.md) §5.C.28. Current default
lean: every member's `SharedRealmMembership` record includes the wrapped shared-realm
key, so any surviving member can re-create the shared realm under a new owner — turning
single-owner-with-transferable-ownership into "owner is recoverable as long as ≥1 member
survives." If §5.C.28 resolves the other way, the worst case is unrecoverable shared
realms.
Residual risk: depends on §5.C.28 resolution. **Medium** pre-resolution.

**T-SR-04. Per-app permission leakage across realm boundaries.**
Actors: AD3 — a malicious or compromised app installed in a member's realm. Assets: A5
within the shared realm. Invariants: I1 / I3 partial — specifically, the integrity of
*attribution* in the share.
[`tenshu-rei.md`](../proposals/tenshu-rei.md) §5.C.29 (open): does an app's
`FileSystem.list` grant on the member's personal realm extend automatically to shared
realms the member is in (default lean), or does each shared realm have its own grant
set? If permissions extend automatically, a misbehaving app reads/writes shared content
under the member's identity — which other members see attributed to the (legitimate)
member, masking the app as the actual source.
Defense: open per §5.C.29. If permissions are realm-scoped, the trade-off is friction (a
user re-grants for each shared realm they join). If permissions are member-scoped, the
trade-off is the impersonation surface described above.
Residual risk: depends on §5.C.29 resolution. Flagged so the eventual implementation
slice picks deliberately rather than defaulting.

**T-SR-05. Shared-realm file content exposed to realm membership.**
Actors: AD1 (a current realm member, including a since-removed one who fetched while a member),
AD4/AD5 (relay / network). Assets: A5 (a shared file's plaintext), A12 (the realm volume key).
Invariants: I1 (relay confidentiality — preserved).
When a folder is shared, `ShareFolderIntoRealm` fans each file's content **into the shared realm's
content plane** (`drive-shared-realm-file-model.md` §6 Phase 3b.2): the host reads the plaintext from
its own `FileDatabase`, chunks it, AEAD-encrypts each chunk under the **realm's** volume key
(`deriveSharedRealmKeys(A12).sharedVolumeKey`, *not* the personal key), `PUT`s the ciphertext to the
realm's own `ownerId`-scoped `ContentBlobStore`, and emits a manifest bound to the `SharedFile`'s
realm-namespaced DataId. Every current realm member holds A12 (via their `SharedRealmMembership`
key-wrap, A12/A13), so **every member can fetch + decrypt the content — by design: placing a file into
the realm *is* the authorization act.** The relay only ever sees ciphertext + opaque content refs
(House Rule #1 holds — same posture as personal-realm content, T-R-09).
Defense: confidentiality rides entirely on A12 (per-realm, full-entropy, never on storage/wire except
key-wrapped — A12 asset). Revocation = soft-deleting the `SharedFile` (SL-4, T-GR-09's *Deletes*: the row
moves to a sentinel parent and its bytes leave the relay T after its last content edge) **plus a realm re-key on
member removal** (rotate A12, re-wrap to remaining members — A12 "rotate-on-remove" note) so a removed
member's retained A12 no longer decrypts post-rotation content. No new relay surface: the realm content
store + AEAD path are the SR-3c-prereq mechanism, unchanged.
*Live folders (SL-5, `shared-realm-lifecycle.md` §3.6):* placing a file into the realm is still the authorization
act, but since SL-5 **sharing a folder authorizes everything later placed in it**: an owner device's reconciler
publishes each later add, edit, rename and move under the folder, including automatic uploads into it. Consent is
taken at share time: *Manage access* states that files added later are shared too and that changes and deletes reach
everyone with access, and warns separately when the folder is, holds or sits inside the camera backup. ⚠⚠ The
reconciler never treats a file it does not hold as deleted: only a personal deletion point newer than the version
it published (`SharePublication`) removes a row, so a lagging owner device cannot empty members' copies, and deleting
the shared folder itself pauses the share instead (members keep the last state). ⚠ A file moved **into** the folder
is published like a new one; moving a file out, or to Trash, removes it.
Residual risk: **a member (or removed member) who fetched + decrypted content while authorized retains
those plaintext bytes** — capability semantics identical in shape to T-S-01 (link sharing), bounded to
the realm's shared files. The per-open access-pattern residual (T-R-09) applies to the realm content
store as to the personal one. Re-key-on-remove is the forward-secrecy boundary for *future* content,
not already-fetched content. ⚠ A soft-deleted row keeps its **name** in the realm's log: an older app still lists
it, and a person invited later can read it (`shared-realm-lifecycle.md` §10.2). Its bytes are what goes.

**T-SR-06. The relay links a shared-realm owner's devices to its personal realm.**
*(Added 2026-10-28, `relay-metadata-minimisation.md` F6 / D9.)*
Actors: AD5. Assets: A6, A4. Invariants: none violated (I1 holds; this is metadata).
A shared realm is created through the ordinary `POST /sync/realm` by an owner that **reuses its
personal A4 signing key and `deviceId`** (`SharedRealmBootstrapper.kt:93-94`, *"A4 — reused across
realms"*), and the bootstrapper then admits the owner's other devices under their personal ids and
keys too (`admitKnownDevices`). So the relay's device registry holds `(personalOwnerId, D, K)` and
`(sharedRealmId, D, K)` with the same `D` and `K`: it can join a person's personal realm to every
shared realm they **own**, and attribute shared-realm writes (by the JWT `sub`, and by `hlc.deviceId`
at rest — T-R-08's F9 amendment) to that person's devices. Cross-user **members** do not have this
problem: they register a fresh per-realm key and `deviceId = sha256(perRealmPub)`
(`SharedRealmGrantManager.kt:214-215`), so only IP and timing link them (§8.14).
Defense: none today. The fix is a per-realm device identity for owners, as members already have.
It is **large**: the owner's personal A4 key is what lets its route-1 runtimes co-own shared realms
(A4, Decision C — first-party apps are realm co-owners), so a per-realm owner identity touches the
bootstrapper, the device registrar and route-1 co-ownership, not the relay.
**Decision (D9): accepted and documented; revisit at shared-realm GA.**
Residual risk: **Accepted, documented** — the relay learns which shared realms a personal realm owns
(no content, no member identities beyond the owner's own devices).

### 8.10 Link sharing (Mode A)

Covers the anonymous capability-URL share channel
([`docs/file-sharing.md`](../file-sharing.md), rationale in
[ADR 0018](../adr/0018-file-sharing-mode-a.md)): the sharer re-encrypts a
file under a fresh per-share key (A17), uploads independent ciphertext chunks to the relay's
`/share` store, and the recipient fetches + decrypts anonymously from the URL fragment. Landed
end-to-end at the protocol level (proxy `RestShareRelayClient` + per-chunk AEAD under `K_share`;
recipient `ShareViewer.fetch` in `:tenshu-sdk-js`).

**T-S-01. Share-link disclosure.**
Actors: AD1–AD5. Assets: A17, A5 (the shared file's plaintext). Invariants: I1 (carved out in §3).
Anyone who learns the URL — the user forwards it, posts it publicly, a messaging app scans its
content — gains read access to that one file until revocation. `K_share` is the read capability.
Defense: **UI-level only.** The share-creation dialog never auto-copies the link; copy is an
explicit gesture behind a one-time "anyone with this link can view this file" confirmation that
also surfaces the expiry / opens-cap options. Revocation is one tap from the *My shares* list
(and from Control's Shares inventory, `control-ia.md` §5.3). No technical defence against
re-forwarding by design — capability sharing means the URL *is* the permission.

Two constraints bind the *share-out* affordance beside Copy (`apps/drive/drive-shared-ui/.../ShareText.kt`),
which hands the URL to a messenger:

- **No web share-intent redirectors.** `wa.me/?text=…`, `t.me/share/url?url=…` and their
  equivalents place the whole URL in the *query string* of a request to that operator's server.
  The `#k=` fragment is withheld from servers only while it remains a fragment; as another
  site's query parameter it is an ordinary request field, so the operator would receive
  `K_share` in its logs. All hand-offs are therefore OS-local: Android's `ACTION_SEND` chooser,
  iOS's `ShareLink`, desktop's `mailto:` (dispatched to an installed client). This is a hard
  constraint, not a preference — it converts AD-of-the-user's-choice into an unrelated third
  party who was never a recipient.
- **The subject line never carries the key.** Only the shared text does; `EXTRA_SUBJECT` /
  `mailto:?subject=` carry the file name, which the recipient's mail provider sees either way.

Copying is marked `ClipDescription.EXTRA_IS_SENSITIVE` on Android 13+, which suppresses the
system clipboard toast's content preview — otherwise `K_share` is rendered on screen after
the copy, the one shoulder-surfing exposure in the flow that costs nothing to close.
Residual risk: **High by capability semantics**, equivalent in shape to T-RC-01 (recovery-code
disclosure) but with a bounded blast radius (one file, not the realm).

**T-S-02. Anonymous fetch-trace.**
Actors: AD4, AD5. Assets: A6 (metadata).
`GET /share/{shareId}` and `GET /share/{shareId}/chunk/{i}` are unauthenticated (capability-as-URL).
A passive relay (AD5) learns *that* a share was opened, the requester's network identity (IP,
User-Agent), timing, and by chunk-fetch count the approximate file size (exact, from the last
chunk's length — F10); an active relay can correlate by IP across shares. It does **not** learn
the file's name or MIME type, which reach it only sealed under `K_share` (amended 2026-10-27; see
the reaffirmations below).
Defense: rate-limit-by-IP at the relay (administrative, not protocol); the sharer-visible opens
count helps detect unexpected traffic. No further mitigation in v1 — anonymous-by-design.
Residual risk: **Accepted, documented.** Extension of the T-R-09 P3 access-pattern residual to
*unauthenticated* opens where the request source is whatever IP the recipient is on.

**T-S-03. Stale ciphertext after revocation.**
Actors: AD5. Assets: A5 (content of revoked shares).
A revoked share's chunk blobs sit in the relay's share store for one retention/orphan-GC window
past `revokedAt` (the same GC discipline as the content plane, T-R-09 P3b). A relay that
snapshotted before the sweep retains a usable ciphertext copy for that window.
Defense: revocation propagates immediately as `revokedAt` + a 410 on every recipient `GET`;
chunks linger only at the storage layer, never at the serving layer. Bound is one retention
window.
Residual risk: **Low.** Unchanged from T-R-09 P3b's orphan-blob posture — revoking a share has
the same retention shape as deleting a file.

**Reaffirmations (no separate threat).** *Integrity / authorship (I2/I3)* of share content hold
via **per-chunk AEAD under A17** with share-scoped AAD `(shareId, chunkIndex, chunkCount)`: a
tampering or wrong-chunk-serving relay produces AEAD/AAD failures the viewer surfaces as a
decrypt error, a reordered or cross-share chunk fails the AAD bind, and a missing trailing chunk
reads 410. *v1 integrity note:* AEAD is the **sole** integrity boundary in v1 — the descriptor's
per-chunk hash anchor (`chunkHashes`) is left empty because a record-first relay can't carry
sharer-authored ciphertext hashes without buffering all ciphertext or a finalize endpoint; the
field stays in the schema for a future slice ([`docs/file-sharing.md`](../file-sharing.md) §7 K3;
[ADR 0018](../adr/0018-file-sharing-mode-a.md) *When to revisit* trigger #1). *I4 (forward
secrecy on revocation)* is not in play — share revocation is capability invalidation, not volume
re-keying; the §3 I1 carve-out already scopes this. *House Rule #1* is unchanged: the relay holds
only ciphertext chunks, an opaque `shareId`, and the share's enforcement state — `chunkCount`,
expiry, `maxOpens`, the open count, revocation — never `K_share`, never plaintext.

*Amended 2026-10-27 (`relay-metadata-minimisation.md` F3, D13 item 2):* the relay **no longer
holds the file's name, MIME type or exact size**. The earlier wording kept them in the clear on
the rationale that they are "file metadata the recipient is about to see anyway" — which
conflated the *recipient* (who holds `K_share`) with the *relay* (which does not), and kept a
file name for ever on any share without an expiry. They now travel only inside the descriptor's
`sealedMeta`: XChaCha20-Poly1305 under `K_share` itself (A17, no derived key; a fresh 24-byte
random nonce per seal), with associated data `tenshu/file-share-meta/v1|shareId|chunkCount` that
is domain-separated from the chunk AAD. (As everywhere `SyncCryptoManager.encryptWithAad` is used,
the associated data is length-framed into the plaintext and so authenticated inside the
ciphertext, then compared byte-for-byte after decryption — not passed as native AEAD AAD.) The plaintext is zero-padded to a 256-byte bucket, so the
stored length reveals the name's length only to within that bucket. Binding `chunkCount` also
means a relay that edits the served `chunkCount` makes the metadata fail to open, and the viewer
checks the decrypted byte count against the sealed size. A viewer that cannot open `sealedMeta`
(wrong key, absent or malformed blob) fails visibly (`decrypt` / `meta`); it never renders the
file under a blank or placeholder name. Pre-release, so the sealed descriptor is the **only**
format — no clear-field fallback exists on any viewer or on the wire.
**Residual, accepted:** (a) **size** — `chunkCount` × the 2 MiB share chunk stride bounds the
file size, and the last chunk's ciphertext length gives it modulo the stride, so the relay can
still compute the exact size from the chunk store (F10, T-T-07; padding is Phase 7's question);
(b) **who opened it** — the sharer→recipient-IP linkage of T-S-02 is untouched; (c) the MIME
type is not separately inferable, but the chunk bytes' size and access timing remain observable.
**Dropping the columns did not erase them** (relay migration 4, 2026-10-28): `DROP COLUMN` rewrites
each row but leaves the old record bytes in freed pages and freed cell space (`secure_delete` is
off), so version 3 alone left the clear names and MIME types readable in the raw `relay.db`.
Migration 4 runs one `VACUUM` plus a `wal_checkpoint(TRUNCATE)`, once, which rebuilds the file
from live rows only. ⚠ Since the 2026-10-28 re-cut (`sync-relay-persistence.md` §0.1) there is no
migration 4: the relay restarts on an empty volume whose `share_record` never had the clear columns,
so nothing remains to purge, and a pre-re-cut file is refused at startup rather than migrated. (d) **Backups** — a nightly snapshot taken *before* the relay ran version 3
holds them as live columns, and nothing rewrites it; it expires under the 30-day bucket lifecycle
([`back-up-the-relay-database.md`](../how-to/back-up-the-relay-database.md)). Snapshots taken
after are `VACUUM INTO` copies of live rows, so they never held the residue.

**T-S-04. Operator takedown of a share (notice-and-action).** *Added 2026-10-29*
([`take-down-a-share-link.md`](../how-to/take-down-a-share-link.md), acceptable-use §3).
Actors: AD5 (the operator), and anyone who reaches the route. Assets: A5 (a share's ciphertext), the
relay's share state.
`POST /ops/share/takedown` revokes one share by `shareId`, appends a `share_takedown` row in the same
transaction, then deletes that share's chunk bytes (`share/<shareId>/<n>`) at once rather than after
T-S-03's retention window. It is a **third destructive operator surface**, beside account closure
(§8.15) and `/ops/content-reclaim/*` (§8.3, CR-2 B0), and it sits behind the same three guards as the
latter: registered only with `RELAY_OPERATOR_TOKEN` set (a plain 404 otherwise), answered only for a
**loopback socket peer** judged on the raw connection and never on `X-Forwarded-*`
(`OperatorRouteNetworkExposureTest` drives a real socket from a non-loopback address with a forged
`X-Forwarded-For: 127.0.0.1` and gets 404), and the token compared in constant time. Caddy now
also answers `/ops/*` with 404 at the edge, so a regression in the relay's guards is still not an
internet-facing route.
**New relay state:** `share_takedown(id, share_id, owner_id, taken_down_at, reason_code,
operator_note, outcome)`, relay migration 4 (⚠ not the pre-re-cut migration 4 that `VACUUM`ed F3's
residue, above; the 2026-10-28 re-cut retired that number). Append-only: SQLite triggers refuse
`UPDATE` and `DELETE`. It holds an opaque `shareId` and `ownerId` the relay already held, a time, a
fixed reason code and the operator's one-line note. **No user plaintext.** ⚠ It **is new retained
metadata**: `share_record` loses the `shareId → ownerId` link when the share GC drops a revoked row or
the account is closed, while `share_takedown` keeps `shareId`, `ownerId` and the time for 3 years,
**past account closure** (`AccountErasure.KEPT_TABLES`, beside `erased_realm`), as the operator's
evidence of having acted on a notice; a `not_found` row also keeps whatever id an operator typed.
Retention: **3 years from the takedown, then deleted** (maintainer decision 2026-10-29; the purge is not
built yet, `tech-debt.md`). ⚠ The purge must keep the bare `shareId` retired (see below): it erases the
owner link and the note, not the id. The table also retires the id: `create` refuses any `shareId` with a
takedown on record, because the sharer picks ids and could otherwise re-publish the reported URL once
the GC dropped the row. `POST /share` now enforces the same `shareId` shape the takedown route
accepts (base64url, 1–128), so no link can be created that an operator cannot name. Recipients learn nothing new: a taken-down link answers the same 410 as a revoke or an
expiry. The share PUT route now also refuses a chunk for a revoked share (410) and an index at or past
`chunkCount` (400), and the store re-checks revocation *after* writing a chunk and deletes it if the
share was revoked meanwhile (a takedown commits its revoke before deleting), so neither a takedown nor
the GC (both delete `0 until chunkCount`) can miss bytes, including a PUT in flight.
**HR #1 intact:** the action is keyed by the routing id; nothing is read or decrypted, and the note is
the operator's words, not the user's (the runbook forbids content descriptions and reporter data;
the relay cannot enforce it).
Residual risk: **Low.** (a) A compromised relay box or operator can take any link down; that actor
could already delete any byte, so the route adds no capability, only a record. (b) The weekly blob
backup keeps the deleted chunks until it is pruned (policy §4.4). (c) The audit rows live in the
relay database, so a full relay wipe (`deploy/reset-test-data.sh`) removes them with everything else;
"append-only" holds against the application, not against the operator's own reset.

**Mode B (named-recipient sharing)** is deferred to the *Cross-realm content distribution*
milestone and the shared-realm work (A12/A13, §8.9); the Mode-A link channel here ships first
and does not depend on it.

### 8.11 App Console diagnostic uploads

Threats against the user-initiated diagnostic upload (A19), reachable from Settings → Errors via the
"Send error report" CTA. The recorder + local log are addressed by `docs/proposals/core-error-channel.md`
§5; this section enumerates the wire-side residuals.

- **T-L-01. Console operator infers user identity from upload payload correlation.** *AD3, AD4
  (Console operator role).* The operator receives anonymous `{ uploadId, events[] }` payloads from
  many devices; correlating timestamps, `appVersion`s, and `osLabel`s could re-identify a small
  user population.
  **Mitigation:** zero identifying fields on the payload (`deviceId` dropped, no user id, no realm
  id, no IP-stable identifier inside the body); `uploadId` is freshly minted per upload and never
  reused. Always user-initiated — the user must tap a button. One-shot — no retry persists state
  across attempts. Coarse `osLabel` (no model strings, no installation id). **Residual:** an
  operator that observes IP + roughly clock + app version on multiple uploads from the same user
  can still cluster them. We don't claim defence against a Console operator who is also a *network
  observer*; an external mix / privacy proxy is the structural answer there. Accepted residual for
  v1 — the proposal §4.3 states the trust model explicitly.

- **T-L-02. Regex-scrubbing bypass.** N/A by construction. There is no regex scrubber — payload
  safety is structural: the `ReportEvent` type physically cannot carry `deviceId` or
  `internalDetail`, and the seam (`UploadableEvent.toReportEvent()`) is the single redaction
  point pinned by `ReportEventRedactionTest`. The proposal §5 explicitly rejected scrubbing as
  brittle vs. typed-by-construction.

- **T-L-03. Uncaught exception leaks user payload via `e.message`.** *AD3 (Console operator).* A
  caught `Throwable` inside an op body keeps its developer-friendly message via
  `InternalError.internalDetail` (proposal §3.5). That field may contain a file path, an entity
  id, a user-entered string. **Mitigation:** `internalDetail` is **proxy-local only** — kept on
  the local `ErrorEvent` for the Settings → Errors detail view, but **dropped at the upload
  seam** by `UploadableEvent.toReportEvent()` (the redaction is structural, not regex-based).
  `ReportEventRedactionTest` pins both omissions. The user sees the full local detail on the
  Diagnostics screen, so they know exactly what would *not* be sent. Accepted residual: a
  developer needing the detail must obtain it out-of-band (screenshot in a bug report).

### 8.12 Automatic background upload (Synced Folders)

Threats against the Synced Folders auto-backup feature (`docs/proposals/drive-synced-folders.md`).
**No new cryptographic / relay / protocol surface:** auto-upload is N invocations of the existing
per-file upload op, so the relay sees the same ciphertext SyncBlocks as a manual upload and assets
A1–A4 / A9 are untouched (proposal §6, same conclusion as folder-upload). The genuinely new property
is a **consent / expectation** one, recorded here per House Rule #2 rather than as a new asset row —
final placement is a maintainer call when the feature graduates from Phase 1.

- **T-B-01. User content leaves the device automatically, on a stored policy, with no per-file
  action.** *AD5 (the user's own expectation surface), AD3 (relay sees more uploads sooner).* This is
  the first feature where content egresses without a deliberate per-item gesture, so a
  mis-configuration silently ships more than the user intended.
  **Mitigation:** the feature is **opt-in** — the master switch defaults OFF (proposal §3.7); the
  source selection is **device-local and user-revocable** (a `PreferenceScope.DEVICE` preference,
  §3.1); uploads honour the **storage gate** (§3.6) and the **Wi-Fi / charging constraints** (§3.8);
  video is a **separate explicit opt-in** (§3.7 / open-Q4). Disabling the master switch stops the
  in-process loop immediately, and a **device revocation** must stop any scheduled ingest (the
  `PlatformScheduler.cancelAll` / WorkManager `cancelAllWork` lever, `core-background-processing.md`
  §6.2). **Residual:** the per-bucket selection roams to no other device, so a user managing many
  devices reviews each separately (accepted, shared with Google Photos).

- **T-B-02. Control→app reverse trigger / cross-app process-start — WITHDRAWN.** This line
  reserved a threat for a Control→app "ingest now" tick that could wake a dead ingest process — a new
  IPC direction. **That mechanism is cancelled.** The maintainer decision
  ([`milestones.md`](../milestones.md) "Background-service story";
  [`drive-synced-folders-phase2.md`](../proposals/drive-synced-folders-phase2.md) §1) is
  *capture is app-side, policy is Control-side* — **each app registers its own OS background trigger
  and wakes itself**, so there is **no** reverse trigger and **no** cross-app process-start. IPC stays
  strictly **app→Control**; Control is a *pull* authority (the app reads policy + enabled-state), never
  a *push* driver. The new IPC direction this line guarded against therefore does not exist, and the
  surface is **smaller** than the original Phase-2 design, not larger. No threat line is needed.

- **T-B-03. Background-clock pattern-of-life (Phase 2).** *AD3 (relay observes push timing), §10
  metadata caveats.* Self-triggered background ingest pushes ciphertext blocks on a *clock* (e.g. a
  nightly burst on Wi-Fi + charging), so even though every block is opaque, the **regularity and timing**
  of `POST /sync/changes` is a pattern-of-life signal to the relay ("the user got home and plugged in").
  **Mitigation:** this is an *amplification* of the A6/§10 metadata the live sync loop already exposes
  (the relay always sees push timing), not a new channel; the `ScheduleSpec.flexPeriodMs` window + the
  OS scheduler's own batching blur exact times. Accepted as an A6 amplification, not a new asset.
  Timing-decorrelation (jitter / cover traffic) is out of scope and unsized. The registry rows
  (`IngestSource`, phase-2 doc §3) are the user's own synced metadata — same trust domain as any synced
  composite; `LAST_ERROR` rides the redaction-by-construction seam (§8.11 / A19) so no path/content leaks.

- **T-B-04. iOS photo-library authorization + PhotoKit source
  ([`ios-drive-parity.md`](../proposals/ios-drive-parity.md) P6b).** *AD5 (consent / expectation).*
  The iOS Synced-Folders reframe reads the photo library via PhotoKit (`PHAsset` enumeration +
  `PHAssetResourceManager` original-bytes read), which requires **full photo-library read
  authorization** (`NSPhotoLibraryUsageDescription` + a runtime
  `PHPhotoLibrary.requestAuthorization(.readWrite)` prompt) — a new consent surface not present on
  the manual-picker path (which uses the scoped `PHPickerViewController`, no library-wide grant).
  **Mitigation:** the grant is requested only when the user turns the **opt-in** "Back up my Photos"
  toggle on (default OFF); a denial — or iOS "Limited" selection — leaves backup off / scoped to the
  granted assets. **No new cryptographic / relay / protocol surface:** each photo rides the SAME
  per-file upload op as a manual upload — which since P3b stages + enqueues the sealed CEK chunks on
  a background `URLSession` — so the relay sees the same ciphertext SyncBlocks / content blobs
  (T-B-01 conclusion holds; A1–A4 / A9 untouched). The read bytes are a transient in-memory
  `ByteArray` (A5); decrypted plaintext never lands on disk beyond the existing P3b staging (opaque
  sealed ciphertext only). ⚠ The live photo-change trigger (`PHPhotoLibraryChangeObserver`) is
  deferred — v1 drives drains only from the foreground "Back up now" catch-up + the P6a background
  wake, so a mis-configured always-on background photo scan is structurally impossible (no scan
  without an app wake). Actual enumeration / consent / upload against a real library is the P7
  on-device pass.


### 8.13 Contact invitation handshake

Threats against the cross-user identity-acquisition handshake
([`contact-invitation-handshake.md`](../proposals/contact-invitation-handshake.md); assets A24/A25,
surface #11). The handshake delivers *public* identity material + self-asserted names — never data
keys — so its failure modes are consent/identity failures, not key-compromise ones.

**T-CI-01. Link interception + pre-emptive redemption.**
Actors: AD2–AD4 (channel compromise), AD5 (relay sees no link). Assets: A24; A12
transitively iff a grant follows. Invariants: none directly (the handshake grants no data
access).
An attacker who reads the outside channel redeems the invite first, presenting their own
key under the expected person's name.
Defense: single response slot — the legitimate invitee's later attempt fails loudly
(`409`), prompting investigation; TOFU quarantine (self-asserted name never becomes the
petname without user confirmation, no auto-merge per contact doc §6); the checkmark
requires SAS (⚠ and the SAS is bound to the key that gets stored only since 2026-10-02 —
T-CI-10); any subsequent realm grant is a separate explicit act on a displayed key
fingerprint. Wrong-secret responses additionally burn the invite as `COMPROMISED`.
Residual: **Medium** — same consent-failure class as T-P-05; containment (it yields a
contact candidate, not realm access) is the design's load-bearing property.

**T-CI-02. Relay forges or substitutes an invite response.**
Actors: AD5. Invariants: I1-adjacent (identity substitution).
Defense: the response must contain `K_link`, which never reaches the relay in any form
(not even hashed — stronger than pairing's `pairingSecretHash` posture), and is sealed to
the inviter's A13 with `inviteId` bound in the AAD. The relay can neither read, forge,
nor cross-splice responses between invites.
Residual: **Low.**

**T-CI-03. Relay forges or substitutes the ack.**
Actors: AD5.
Defense: the ack is sealed to the invitee's A13 public key, which the relay never learns
(it sits inside the response ciphertext); it must carry `K_link`; and the invitee checks
the echoed inviter key against the link-pinned one. All three fail independently for AD5.
Residual: **Low.**

**T-CI-04. Replay / cross-invite splice.**
Actors: AD1–AD5.
Defense: per-invite `K_link` + `inviteId` AAD binding + the relay's single-slot state
machine + fresh ephemeral key per seal.
Residual: **Low.**

**T-CI-05. Mailbox flooding / invite griefing.**
Actors: AD2–AD5.
Defense: mailbox creation is JWT-authenticated and per-owner capped; response bodies are
size-capped; posting garbage requires the `inviteId`, i.e. the link — so griefing is a
strict subset of T-CI-01 channel compromise, and burning the invite on a bad secret is
the *intended* response to that evidence.
Residual: **Low / accepted** (relay DoS in general is §10 territory).

**T-CI-06. Handshake metadata.**
Actors: AD4, AD5.
What leaks: inviter `ownerId` ↔ invite issuance/revocation/redemption timing; blob
sizes; the redeemer's IP. The invitee is protocol-anonymous (no JWT on the capability
endpoints); the relay learns the social edge only later, and only if a shared realm
follows (the attack-surface #10 co-membership residual, unchanged).
Residual: **Accepted, documented** — consistent with the A6 metadata posture.

**T-CI-07. Self-asserted name spoofing at completion.**
Actors: AD2–AD4.
Defense: structural (contact doc §6): petname on `Person` is user-owned; the self-asserted
name stays quarantined on `TenshuIdentity`; suggest-don't-merge against imported sources;
checkmark derived from key verification only.
Residual: **Low.**

**T-CI-08. At-rest redemption state on the invitee device.**
Actors: AD1–AD2. Assets: A25. Invariants: I8.
`PendingRedemption` holds raw `K_link` for up to 72 h.
Defense: `SecureStorageDelegate` (TA2); cleared on every terminal state; compromise
yields impersonation-of-the-invitee for that one invite only (the attacker still cannot
read anything — the handshake conveys no data keys).
Residual: **Low.**

**T-CI-09. A13 public-key exposure in the link.**
Actors: channel observers, AD4–AD5.
The link reveals the inviter's long-lived identity public key to anyone who sees it,
enabling cross-context linkability of the inviter ("these two invites came from the same
identity").
Defense: none in v1 — accepted; this is precisely the linkability the contact doc §4.2's
*pairwise identities* door exists for, and adopting them is already flagged there as an
explicit future amendment (contact doc §9 last bullet).
Residual: **Accepted, documented.**

**T-CI-09b. A verification recorded without a comparison.**
Actors: AD1 (the user themselves, tricked or hurrying); a malicious/compromised app on the
device holding a realm client. Assets: A24. Invariants: A24's *never auto-elevated*.
Post-handshake re-verification (`contacts-app.md` Ph5) makes `VERIFIED` reachable at any
time, so the interesting failure is no longer interception but a checkmark that means
nothing — a user who confirms without having compared, or a caller that passes
`verified = true` on some other trigger.
Defense: the verdict is inert by construction — `VerifyTenshuIdentity` writes only what it
is told, so the guarantee has to live at the surface, and it does: the confirm action is
disabled unless the six digits are actually on screen (`hasSas`), the code is fetched
per-key rather than cached, and the copy states that confirming is an assertion about a
comparison the user performed. `ATTESTED` is refused in both directions so a local verdict
can never overwrite a Rei attestation. What remains is the ordinary A24 boundary: any app
holding a realm client can write the row directly, which is the realm-device-compromise
case A24 already accepts.
⚠ **Residual: Medium, and the same class as T-CI-01** — a consent failure, not a key
compromise. Containment is the design's load-bearing property: a forged checkmark grants no
data access on its own; realm access is still a separate explicit act on a displayed key
fingerprint (T-GR-\*). The per-app capability model that would close the malicious-app half
is Rei Q12, v2 and unbuilt.
*Web amendment (2026-10-23, [`web-app-suite.md`](../proposals/web-app-suite.md) F5):* on the
web the "app holding a realm client" is an **origin**, and the boundary between apps is the
apex gateway's **per-origin method allowlist** (`web/apex/src/lib/gatewayPermissions.ts`, which
since F4 composes each app's list from its registry file `web/apex/src/apps/registry/apps/<id>.ts`;
enforced in `serveProxyGateway`, `web/sdk/src/bridge.ts`). Before F5 any admitted origin was
served every method, so script running on `drive.tenshu.app` (an XSS) could call
`contact.setVerified(…, true)` with no comparison, or `contact.merge` / `contact.delete`. Now
each origin reaches only the methods its own UI calls, by exact name: Drive gets its list, which
holds the handshake ops its sharing flow runs and none of `setVerified`, `merge`, `delete`,
`rename` or the other address-book writes; Contacts gets its address-book and invite methods and
none of Drive's. Both get the session methods. A call outside the list is refused
(`not permitted …`), subscriptions included, and an origin not in the map is ignored.
**What this does not change:** (1) XSS on `contacts.tenshu.app` reaches every method Contacts is
allowed, including `setVerified` — the T-CI-09b residual, scoped to one origin instead of all of
them. (2) ⚠ **Verified-on-handshake from Drive:** Drive keeps `contact.complete` and
`contact.awaitAck`, whose `sasConfirmed: true` creates the identity at `VERIFIED` / `QR_SAS`
(Drive's QR+SAS sharing flow needs it). So XSS on `drive.tenshu.app` can mint an invite, redeem
it from an attacker's device, and complete it with `sasConfirmed: true` and a chosen `personId` —
attaching the attacker's key to an existing contact as verified with no comparison. F5 narrows
Drive's reach; it does not remove this path. Closing it needs the SAS confirmation to come from a
surface Drive's script cannot drive (the apex's own UI), which is future work. The allowlist is code, not a user grant; the per-app capability model is still
Rei Q12.

**T-CI-10. Response substituted between the prompt and the completion (inviter side).** *(found
2026-10-02 with T-P-14; bound in the same change; residual closed 2026-10-04 by contact-service v2)*
Actors: AD5 **together with** a T-CI-01 link reader — the relay alone cannot mint a response that
passes the `K_link` check (T-CI-02), so this needs the link *and* the relay. Assets: A24; A12
transitively iff a grant follows.
The inviter's completion prompt shows `ContactInvite.claimedFingerprint` and `claimedSas`, written
when the sync-cycle pickup verified one relay-served response. `CompleteContactHandshake` carries
only an `inviteId` and `sasConfirmed`, and takes the key it stores from the in-memory stash — or,
when the stash is empty (after a restart, and on every other inviter device, which render the same
*synced* claim), from a **second** relay fetch.
⚠⚠ **The defect:** nothing bound that response to the claim on the row, and the pickup re-pointed
both the claim and the stash at whatever valid response it was served next. A relay holding two
`K_link`-valid responses — the genuine invitee's and the link reader's — served the first to the
pickup and the second to the completion: the user compared the genuine code, ticked *codes match*,
and the link reader's key was stored `VERIFIED`, with the `accepted` ack sealed to it. T-CI-01's
defence ("the checkmark requires SAS") did not hold against a relay that broke its own single-slot
promise.
Defense:
1. **Completion accepts only the response the prompt showed.** A response whose key fingerprint is
   not the row's `claimedFingerprint` is refused before any row is written or any ack sealed, and
   is dropped from the stash so the next attempt asks again.
2. **A confirmation needs a code to have been shown.** `sasConfirmed` on a row that carries no
   claim is refused. (An *unconfirmed* accept of an invite nothing was shown for is the
   pre-existing TOFU path and is unchanged.)
3. **First claim wins.** A later response for an invite that already carries a claim, under a
   different key, is neither stashed nor shown. The relay's single slot already promises this; the
   client no longer forgives a relay that stops keeping the promise.
   ⚠⚠ **Including inside one relay answer.** The pickup walks `GET /sync/invite/responses` against
   a snapshot of the invite rows taken *before* the loop, so two `K_link`-valid entries for one
   invite in a single answer both saw "no claim yet" — and the second overwrote the stash and the
   synced claim (found in review of this change, the same day). The pass now carries what it has
   already settled per invite: the first entry's claim stands, and an invite burned earlier in the
   answer is not revived by a valid entry after it (nor does a response stashed earlier outlive a
   burn that follows it). The pairing poll has no such snapshot — it reads the live pin per entry.
4. **The refusals are typed, so the app can say what to do.** Rules 1 and 2 throw
   `InvalidParameter` (`inviteId` / `already-consumed`, `sasConfirmed` / `not-ready`), recognised
   by `CompleteContactHandshake.Refusal` in the Contacts, Drive and Control repositories and
   rendered from the shared catalogue as *"…decline this invite and send a new one"*. As first
   written they threw an English `GenericError`, which every app discards for "Something went
   wrong". No new composite, so no service bump.
5. **The client says what it showed — closed 2026-10-04 (contact-service v2).** The claim lives on
   a *synced, last-writer-wins* row: with two inviter devices both seeing the invite `PENDING`, a
   relay could serve each a different response, and the later write replaced the claim on the
   other device **by merge** — not through the pickup, so rule 3 never saw it — under a prompt
   already open. The prompts re-rendered the new code but kept the tick, and rule 1 passed because
   the row now named the second key. Now `CompleteContactHandshake` carries a **required**
   `shownFingerprint` — the raw claim the prompt displayed — and on ACCEPT the proxy stores the
   response only if its key is that fingerprint (and the row's, rule 1); a mismatch is the same
   typed `already-consumed` refusal. ⚠⚠ The comparison is **unconditional**: an ACCEPT with
   `shownFingerprint = ""` is refused (`already-consumed`, or `code-not-shown` with
   `sasConfirmed`), never read as "nothing to compare" — skipping it let a prompt that had not
   loaded its claim accept whatever the relay served, and it retires the old on-demand TOFU accept
   of an invite no pickup had claimed. `""` is legitimate only on REJECT, and every prompt gates
   accept on a loaded claim. Every prompt (Contacts, Drive, Control in Compose and SwiftUI, web)
   also clears its tick when the claim under it changes, and **submits the fingerprint of the card
   the user tapped, never the claim re-read at tap time** — the iOS center re-resolves its request
   by id, so it hands the rendered row's `shownFingerprint` back with the id
   (`NotificationsViewModel.acceptById`); re-reading would send a key that flipped before SwiftUI
   re-rendered with the old code's tick. So what is sent is what the tick was made against. **The bump:** an op-parameter change is a wire reshape (House Rule #9), so
   `ContactService` 1 → 2 with an empty, registered `schemaMigration(fromVersion = 1)` — no stored
   row moved, and the step is what keeps a v1 store migrating instead of being wiped.
   `TENSHU_STORAGE_FORMAT_VERSION` and `RELAY_PROTOCOL_VERSION` do not move; no relay change.
   **Lockstep:** the parameter is required, so a v1 caller fails loudly rather than defaulting to
   "nothing shown"; every app — and `:hub`, which registers the contact service through
   `buildProxyModule()` — moves together.
Pinned by `ContactCompletionBindsShownClaimTest` (the proxy, including both orders of two
responses in one answer and the claim flipping by merge under an open prompt),
`CompleteHandshakeRefusalCopyTest` (the key at the app boundary, including the flip),
`ContactServiceV2MigrationTest` (the v1 → v2 chain; a v1 store migrates, not wipes) and the prompt
view-model / card tests (raw fingerprint sent, tick cleared when the claim moves, no accept
before the claim loads; `NotificationsAcceptByIdTest` for the rendered-row passthrough).
Residual: **Low** — what remains is the T-CI-01 class it was always narrower than (a link reader
answering first: the code then shown is theirs and does not match the genuine invitee's), same
containment: a contact candidate, not realm access.
⚠ Not verified on hardware or against the real relay.

Invariants I1–I9 unchanged by this group. House Rule #1 audit: every relay-visible field
of the `/sync/invite/*` surface is routing metadata or sealed ciphertext; no decrypt code
lands server-side.

### 8.14 Cross-user membership grant

Threats against the cross-user membership-grant relay surface
([`shared-realm-membership-grant.md`](../proposals/shared-realm-membership-grant.md); assets
A26/A27, surface #12). The grant conveys *the realm key* (Kr/A12) — wrapped to the grantee's
A13 — so unlike the contact handshake (§8.13, public material only) a disclosure failure here
*is* key compromise; the design's load-bearing properties are the seal-to-A13 of the payload
and the relay-never-holds-Kr invariant.

**T-GR-01. Stolen / replayed grant blob.**
Actors: AD2–AD5 (channel/relay observers of the address). Assets: A27; A12 transitively.
Invariants: I1.
An attacker who learns a grant address fetches or replays the sealed grant.
Defense: the payload is sealed to the grantee's A13 (the relay never learns it — it is not in
any routing field), so a fetched blob is opaque without the grantee's A13 private key; the
mailbox is single-pickup + 30-day TTL, so a leaked address yields **denial** (someone deletes
it before the grantee reads), never disclosure; the address itself is an HKDF of the handshake
secret, derivable only by grantor + grantee. No proof-of-A13 challenge in v1 (accepted — the
seal makes a fetch worthless).
Residual: **Low** (disclosure); **Low / accepted** (denial — same class as T-CI-05).

**T-GR-02. Relay serves stale registrations after revocation.**
Actors: AD5. Assets: A26. Invariants: I5 (revocation).
A compromised/lagging relay keeps admitting a revoked member's devices, or fails to purge them.
Defense: **two layers** (Q26/D6). The admit path rejects any capability superseded by a
master-signed revocation in the per-realm list (`MembershipChainVerifier.isRevoked`), and the
revoke endpoint purges the authority's already-registered device keys from `KnownDevicesStore`.
⚠⚠ **"The relay cannot forge a revocation" was false until F4 (2026-08-21)** — see **T-GR-07**. It
could not *mint* one from nothing, but it did not have to: the capability and revocation messages
were byte-identical, so a capability the relay receives on every admit replayed as a revocation.
The sentence below is now true, and is true *because* of the domain tags F4 added.

The relay cannot forge a revocation (master-signed) but *could* withhold one — so **Kr rotation
(GR-7, landed)** is the cryptographic backstop: on removal the owner mints `Kr′`, re-wraps it to the
*remaining* members only (a re-key drop on the grant mailbox the remaining members auto-adopt via
the GR-6 poll), and writes all future content under `Kr′`. A withheld revocation now buys the
attacker no *new* content — the removed member holds only the retired `Kr`, which decrypts only
pre-removal blocks (and a colluding relay could have served those before removal regardless). The
revocation list is durable (survives restart), closing the in-memory-wipe re-admit window.
Non-destructive rotation rests on the GR-7 **retained keyring** (`shared-realm-membership-grant.md`
§13.4): each member persists prior `Kr`'s as `RetainedRealmKey` rows (the old key wrapped to their
A13 — House Rule #1, only the wrapped form leaves the device) and the decrypt path trial-decrypts
across them, so the ADR-0017 "no bulk re-encryption of unchanged files" invariant holds without
orphaning pre-rotation content. The retired `Kr` is A1-class personal-realm state (like the A26
private key), synced only across the member's own devices.
⚠⚠ **Why the re-key is auto-applied without user consent, when D4 says an inbound grant needs
explicit accept.** The remaining members adopt `Kr′` *silently* — no quarantine card, no prompt —
and that is a deliberate exception to the explicit-consent decision, not an oversight. It is safe
because of the gate, and only because of the gate: `pollPendingGrants` auto-applies **only when the
device already holds a `SharedRealmMembership` for that `realmId`**. A payload for a realm we are
not already in still quarantines. So a re-key **cannot inject a new realm** — the worst a forged or
misdirected re-key can do is hand us a key for something we already have, and the blob is in any
case sealed to our A13 and addressed via the handshake-derived mailbox, so an attacker who can
neither seal to our identity key nor derive that address cannot place one at all. The consent D4
protects is consent to *join* something, and a re-key asks for nothing new. Prompting instead would
be strictly worse: rotation is triggered by someone *else's* removal, so a member would face a
dialogue about an event they did not cause and cannot evaluate, and declining would silently strand
them on a retired key. See `shared-realm-membership-grant.md` §14.2.

⚠⚠ **Amendment (2026-11-14) — a re-key is adopted only when the realm master signed it.** A grant drop is
an **anonymous** sealed box (`sealToIdentity`, ephemeral sender key) at an address the relay itself serves, so
its `grantorFingerprint` is self-asserted and the contact channel says nothing about who sealed it. A member
auto-applies a drop for a realm it already belongs to as a re-key, and used to check nothing more: a removed
member colluding with the relay could drop `{realmId, wrap(Kx, victimA13)}` at the owner's address and switch
the victim onto a key the attacker chose — every later write of the victim's then readable by the attacker.
A master-signed *capability* would not have closed it: the removed member holds their own, with its A26 private
key. Now every grant payload carries the realm master public key (bound by `ownerIdForMasterPublicKey == realmId`)
and its signature over `RealmRekey.message(realmId, A26pub, wrappedRealmKey, issuedAt)` — `tenshu-realm-rekey-v1`,
a tag of its own. The wrap is to the recipient's A13, so the signature cannot be lifted onto another member's
payload. ~~A replayed *genuine* older drop names a key the member retired since and is refused for that.~~
*Corrected the same day (review):* not when the member **skipped** that key — two rotations before it polled,
the second drop overwriting the first in the slot — so the skipped key never entered its keyring, and a relay
re-serving that genuine drop would roll the member onto it. Re-keys are now **ordered by key, not by send**
(*corrected 2026-11-15*: ordering by the signed `issuedAt` let an owner device still on the old key answer with
it at a fresh time — and a forged unreadable block can prompt exactly that answer). Each key carries a signed
**generation** (`RealmRekey` `-v2`), recorded by the owner device that created it strictly after the key it
replaced (`RealmKeyGeneration`, personal realm, synced to every owner device); a lagging owner device signs its
old key's old generation. The member refuses an older generation, and a different key of the generation it holds
(`RealmGrantor.lastKeyGeneration`). Re-keys travel at a **per-realm** address (`deriveRekeyAddress`), so one
realm's re-key never overwrites another realm's or an unread invitation. Pinned by
`aSkippedReKey_replayedLater_neverRollsAMemberBack`. *Key requests (2026-11-15):* a member that meets a block no key of its opens
asks the granting contact for the current key, at a new per-contact mailbox address (`tenshu/grant/key-request/v1`:
one more opaque address and sealed blob to the relay, House Rule #1). Each entry is signed by the member's A26
(`tenshu-realm-key-request-v1`), so an owner answers only members it granted, and the answer is the same signed,
ordered re-key as a rotation's. ⚠ The trigger is forgeable by whoever can inject stream bytes — a relay — and
is accepted as such: it yields one request and one re-key per member per realm per 6 h, neither readable nor
steerable by the attacker, which is less than the relay can already do by withholding blocks. ⚠ The limits are
in memory, so a restart resets them; a request names only realms with an unopenable block newer than the
member's current key's generation (older blocks were sealed under keys it was never given), and an owner ignores
entries older than 12 h, so a replayed request does not buy repeated answers.
*Also 2026-11-15:* `RetainedRealmKey` rows were keyed `"$realmId::$keyId"`, which routes a row **into** the shared
realm (`RealmRegistry.realmForDataId`): every device's retired keys, each wrapped to its own A13, travelled in the
realm's stream. Nothing readable leaked (only the A13 holder unwraps), but members ingested rows that were not
theirs. Keyed `"$realmId/$keyId"` now — personal-realm state, as the type always claimed. Identity is still the contacts layer's job; this is **authority** — who may change this realm's
key — which only the realm master can grant. Pinned by `aForgedReKeyAtTheOwnersAddress_isRefused`. No relay change
(House Rule #1).

⚠⚠ **Amendment (2026-11-15) — the revocation window is closed.** A removal writes the realm's revocation record
into the **shared** stream and the rotation's rows (new membership, key generation, deliveries) into the owner's
**personal** stream, and nothing ordered the two: an owner device could hold the new key without the revocation,
and answer the removed member's key request — or catch them up, since a local delete of their `Member` row and
roster emits no tombstone — with the new `Kr`, undoing the rotation. Now `MembershipRecords.saveRevocation` also
saves the same signed bytes as the owner's **personal copy** (`MembershipRecord.personalKeyOf`, keyed `"$realmId/…"`
so it does not route into the realm), before the rotation's rows. Within one stream the relay serves blocks in push
order, so any owner device holds the revocation before the key it would hand out. The copy verifies exactly as the
realm's record does (master signature bound to the realm id; the key bound to its content), and only revocations
take the personal form. No new type, message or relay change (House Rule #1). Pinned by
`aRemovalsRevocation_precedesItsRotation_inTheOwnersPersonalStream`.
⚠⚠ *Corrected 2026-11-16 (review of the PR that landed it): push order did not close it.* The copy and the
rotation's rows are separate blocks, and a push pass stops only on a 401/402: after a network or 5xx failure on the
copy's block it goes on and pushes the new key's. So the copy alone narrowed the window, never closed it. What
closes it is **atomicity, not order**: the new key's `RealmKeyGeneration` row now carries `revokedMembers` (the members
revoked as of that key, from the rotating device's records, carried forward from the replaced key's row). A device
needs that row to hand the key out at all, since its generation is signed into every re-key. Every owner-side hand-out
(rotation re-grant, catch-up, key-request answer, acceptance re-key) goes through one gate, `KeyHandOutPolicy` in
`SharedRealmGrantManager.dropRekey`: nothing to a member the records revoke or the row names, and nothing at all for a
key this device holds no row for. ⚠ That gate is on the **sender** on purpose: a member's refusal of an unsigned
generation protects only an honest member, and a removed member's own client would unwrap whatever it is sent.
⚠ Fail closed, not "unless the realm never rotated": that signal (a retired-key row) is one more personal block that
can be missing for the same reason; a never-rotated realm owes no re-key anyway. A generation row written before
`revokedMembers` existed (a four-field row on a dev store) reads the set as **unknown** and fails closed the same
way; it is never read as empty (`RealmKeyGenerationLegacyRowTest`).
⚠⚠ **And a rotation needs the current key's row too.** A rotation carries the current key's revoked set into the
new key's row, so an owner device without that row (the row's push failed along with the records') must not rotate:
it would write a row that silently omits the member removed before, and the re-grant would send them the next key
from their stale rows. So every key has a row (realm creation writes generation 0 for the first one), a missing row
always means "not here yet", and `removeMember` refuses until the row arrives — before anything is signed. The
abandoned-rotation recovery waits for it the same way, up to its existing time valve, which goes ahead with a WARN
(the same residual that valve already accepts). Pinned by
`anOwnerDeviceWithoutTheCurrentKeysGenerationRow_refusesToRotate`. The personal copy stays, as the
owner devices' ordered view of the removal. Pinned by `KeyHandOutPolicyTest` and
`theNewKeysGenerationRow_namesTheRemovedMember_onEveryOwnerDeviceHoldingTheKey` (which fails with the row's set
emptied). ⚠ Not pinned: the race itself, since the harness cannot fail one push in a pass.

⚠ **Amendment (2026-11-11) — a retired `Kr` must never become current again.** Ingest LWW used to
let the relay's late echo of the owner's own pre-rotation membership row overwrite the rotation's
swap to `Kr′`. Until the newer echo landed, anything reading the row got the retired key: a re-key
sent to an accepting member carried it, and a re-registration in that window (a restart) would have
encrypted new content under a key the removed member holds. The client now refuses an ingested
`SharedRealmMembership` whose wrapped key matches a `RetainedRealmKey` (`shared-realm-membership-grant.md`
§14.3). An owner device holding a retired key, because it is behind another device's rotation,
neither re-keys an acceptance, grants with it, nor rotates again. Once the retirement is over 24 h
old **and** the device has completed a pull of both the shared and the personal realm since it found
the realm stuck, the next grant, removal or acceptance takes the rotation as cut short and finishes
it with a fresh key. Every rotation skips members the realm's signed records revoke. **Residual
(Low):** the caught-up check trusts the relay's "nothing more". So a removed member can still be
re-keyed during that recovery in three cases: a relay that withholds the revocation, an honest relay
that has garbage-collected its old-key copy, or a device whose streams never complete, which recovers on time alone after
48 h and an hour of watching the realm stuck itself. That member is cut off at the relay either way, so the re-key buys them
content only from a relay that serves them anyway, which is the case this threat already covers. The relay is not involved and the wire
shape is unchanged.

⚠⚠ **Amendment (2026-11-24, SL-3) — a rotation re-seals the live folder.** Until now a member invited after any
removal held only `Kr′` and could open nothing written before it: rows and manifests were under keys it was never
given. The fix keeps the property this entry rests on, that **no retired key is ever handed to anyone**. After the
rotation an owner device (`RealmRewrapPass`, run from the grant poll on the realm's **current** key only) saves every
**live** `SharedFile` row again, so each goes out as a fresh block sealed under `Kr′`, and, before each row, writes a
copy of its manifest sealed under `Kr′` at `keyScopedManifestRefOf(contentId, keyTag(Kr′))`. The copy reuses the realm's
own chunks and re-wraps only their CEK.
- **The removed member gains nothing.** Every copy and every re-emitted row is under `Kr′`, which they never held, and
  nothing is ever written under a retired key's tag (`theRemovedMember_canOpenNothingReSealed`, which also counts the
  blocks that open under the old key before and after the pass). The chunks and the CEK are unchanged, so they could
  already read those bytes, the case this entry already accepts.
- **A new member gains exactly the live folder.** The walk starts at the realm root, so a row soft-deleted out of the
  tree is not re-sent. ⚠ It still pulls the realm's log, so the names of files deleted since the *last* rotation stay
  readable to it (`shared-realm-lifecycle.md` §10.2, decision 8).
- **No one loses access through the pass.** The original manifest is written once: the pass never writes it, and sharing
  content already in the realm leaves it alone (`sharingTheSameContentAgainAfterARotation_neverTakesItFromAMemberOnTheOldKey`),
  so a remaining member that never receives `Kr′` keeps reading through it
  (`aRemainingMemberWhoNeverGetsTheNewKey_stillReadsEverything`). ⚠ Not the relay's rule: a manifest ref stays replaceable
  by any writer of the realm (this entry's 2026-11-01 note), and before SL-1's guard is deployed that includes a member. ⚠ The copies are
  undescribed, like every blob of a shared realm until SL-4, so the operator reclaim job must not run on a shared realm. A member reads the copy of **every**
  key it holds, so one that adopted the newest key before its pass finished opens everything through the copy under its
  older key. ⚠⚠ That is why the copy is addressed by the key and not by its generation number: a member's device records
  no generation for its retired keys.
- **Rows queued across a rotation are re-sealed too** (2026-11-26, `shared-realm-lifecycle.md` §13.3). Rows one owner
  device kept queued (a `402`, a `507`, a hold, offline) drained under the retired key after another owner device had
  run and recorded its pass, so a member invited later could open none of them. A device whose runtime adopts a new key
  with blocks still queued now runs the pass itself, whatever the recorded pass says. ⚠ In memory: a restart before it
  completes forgets it, and those rows wait for the next rotation (members on the older key still read them).
- **Backdating closes for live rows.** Each re-emitted row carries an HLC after the retirement, so a removed member's
  block under the old key, which the retired-key rule accepts only with an HLC before the retirement, loses LWW to it.
- ⚠ The pass is owner-only work through the ordinary emit path: it writes nothing a member could not already be sent,
  and the relay guard (T-GR-10) is unchanged. It re-saves rows at a fresh HLC, so it runs only after a complete pull of
  the realm; an owner change racing the pass itself can still lose by LWW (`shared-realm-lifecycle.md` §5.6). That is
  an integrity cost between the owner's own devices, not a member's capability.

Residual: **Low** — the removed member is cryptographically cut off from post-rotation content; the
only surviving exposure is pre-removal ciphertext they could already read, bounded by the
removal-then-rotation sequence.

**T-GR-03. Forged capability / device binding admits an attacker device.**
Actors: AD2–AD5.
Defense: the relay verifies the two-link Q30 chain against the `realm → masterPublicKey` binding
it already stores from genesis — the capability must be signed by the realm master, the device
binding by the capability's member authority, for the same realm. A forgery requires the realm
master key (A1, game-over for worse reasons) or the member-authority private key (A26 — admits
only that one realm, until revoked). Admission is unauthenticated-by-JWT by design (the chain is
the capability, the `/sync/admit-device` posture), so no JWT forgery surface is added.
Residual: **Low.**

**T-GR-04. Grant-mailbox flooding / grant griefing.**
Actors: AD5 (an authenticated but malicious grantor).
Defense: grant drops are JWT-authenticated and per-grantor capped
([`RelayConfig.maxOpenGrantsPerOwner`]); sealed blobs are size-capped (8 KiB); the address is
not guessable (HKDF of a secret), so a third party cannot squat a victim's slot.
Residual: **Low / accepted** (relay DoS in general is §10 territory).

**T-GR-05. Relay correlation of member identities.**
*Amended 2026-11-23: per-realm device keys are now kept at rest.* A shared realm is rebuilt from its
stored membership after a restart, and it must return as the device the relay admitted, or every
launch would register another one. Each per-realm Ed25519 key is therefore stored in the platform's
secure storage, in the custody bucket that holds A4 (`SyncManagerImpl.Keys.REALM_DEVICE_KEYS`), and
"Forget this device" clears it with A4. Each entry also names the identity (personal `ownerId` and A4)
it belongs to and reads as absent under any other, so a write that races a forget, or a switch to
another personal realm, cannot hand one identity's realm device to the next. It adds no new capability
for someone who already reads that bucket, since A4 and the keys that unlock the realm sit beside it.
The key is still per realm and is never derived from A4, so unlinkability below is unchanged. A new
join mints a new key, because the relay ties a device id to the member authority that admitted it.
*Closed 2026-11-24 (T-GR-11):* a removed member who is invited again kept their membership row, so the
new grant was taken for a re-key and never bound the new authority. A grant carrying another member key
now waits for the signed record. A re-invitation then joins under a new per-realm device key.
*Amended 2026-11-26 (`shared-realm-lifecycle.md` §13.7):* a device whose access ended deletes its member key locally,
and a synced membership row can come back without it. A grant shipping a member key where none is stored now counts as
another authority too, and with nothing to judge goes to the leftover rule and joins: read as a re-key, the destructive
pickup spent the re-invitation.
*Amended 2026-11-23 (SL-1): the mailbox is read in the background.* Control already polled every 30 seconds.
The sync cycle now does the same on every runtime with a grantable contact, including those with no Control
loop, and counts a poll made by anything else so the rate does not double. The requests are the ones an open
sharing screen already made, so the relay learns nothing new about *who* reads a mailbox. What widens is the
timing residual below: a device with a contact now shows a steady 30-second read while its sync runs.

Actors: AD4, AD5.
What could leak: a co-membership graph linking a member's personal `ownerId` to the realms they
join. Defeated **structurally** by A26 — the relay sees only a realm-local authority public key
and realm-local device ids (`deviceId'`), never the member's personal `ownerId`, on the
admit/JWT path. Residual: pickup/admit *timing* + the grantor's IP, identical to the existing
invite mailbox.
⚠⚠ *Found 2026-11-10 — not true on the block path.* Every block emitted into a shared realm is
stamped with the device's **personal** HLC (`SyncObserver.generateSyncBlock` →
`syncManager.hlcManager.tick()`), whose node id is the personal `SyncManager.currentDeviceId`.
The HLC is clear on the envelope, and its device id is bound into `syncBlockCanonical`. So the relay,
and every member, sees the writer's personal device id. The same id appears in that device's
personal-realm pushes, which links a member's personal `ownerId` to the realms it writes into.
Today members write only their `Member` row on accept; owners write every `SharedFile`. The
realm-local `HLCManager(realm.deviceId)` already exists, but only on the ingest side
(`SyncProxyInitialization`). Fix owed: stamp shared-realm blocks with the realm's HLC, plus owner
per-realm device keys (`proposals/shared-realm-read-only-members.md` D10). Until then this
entry's "structural" defence holds for the admit/JWT path only.
Residual: **Accepted, documented** — consistent with the A6 metadata posture and the surface #10
co-membership residual.

*Amended 2026-11-10 — the defence did not hold on the block path, and is now fixed (D10,
`proposals/shared-realm-read-only-members.md`).* Two leaks, both of the writer's **personal** device
id into a share, each linkable to that device's personal-realm pushes and so to its personal
`ownerId`:
- **The block HLC.** `SyncObserver.generateSyncBlock` (and the content-manifest emit) routed a
  shared-realm entity to its realm but stamped it with the personal `SyncManager.hlcManager`, whose
  node id is the personal device id. The HLC is clear on the envelope and bound into
  `syncBlockCanonical`, so the relay and every member saw it — members on their `Member` row, owners
  on every `SharedFile`. ⇒ **Fixed**: each registered shared realm has **one** clock,
  `RealmRuntime.clock` = `HLCManager(realm.deviceId)`, shared by the emit side, that realm's
  `SyncProcessor` (which used to own a separate one) and its signed tip. A shared-realm block's HLC now
  names the realm-local id. Pinned by `SharedRealmDeviceIdentityTest`. ⭐ Side effect, a correctness
  gain: emit now orders after the realm writes ingest has seen; the personal clock never saw them.
- **Owner device keys.** Owners registered in a share with their personal A4
  (`SharedRealmBootstrapper.admitKnownDevices`), so even a realm-local HLC named the personal id.
  ⇒ **Fixed**: owner devices use per-realm keys and realm-local ids, as members do (A12 amendment).
  The creator no longer admits the user's other devices; each admits itself with the synced
  `OwnedRealmMaster`, and one registered before the master arrived is upgraded keeping its id.
  Pinned end to end by `SharedRealmFileReadSystemTest` (a second owner device browses and reads a
  shared file against a real relay).
- **The content-plane JWT.** A shared realm's content client (`sharedRealmContentBlobStoreFactory`)
  signed as the personal device — personal id in every chunk `PUT`/`GET` of the share. ⇒ **Fixed**:
  it is built from the realm's `RealmContext` and signs as the device registered there.
- Not affected: file history (`FileModification` stays in the personal realm) and the tombstone
  plane (shared-realm tombstones are stamped for, and pushed to, the **personal** realm — a known
  gap of its own, so they never reach the share).
- ⚠ Still open: the owner's `Member` row carries no share name yet (D10's display half), and a
  per-realm key lives in memory only — a re-registration mints and admits a new one, for owners and
  members alike. No real shares exist (maintainer decision 2026-11-10), so no migration.
Residual: **Low** — the structural defence now covers the admit/JWT path **and** the block path for
owners and members; timing and IP remain as above.

**T-GR-06. Malicious member corrupts or floods realm state.**
Actors: a granted member (every member is read-write in v1; no permission tiers — §1 non-goal).
Defense: writes are attributable via the Q25 `Member` records; removal is capability revocation +
Kr rotation (Q26). Accepted v1 residual — identical to the trust placed in any write-capable
member of a shared realm (the surface #9 model, unchanged); permission tiers are the deferred
mitigation.
⚠ *Amended 2026-11-11 — membership records (`proposals/shared-realm-membership-records.md` MR-1).*
"Attributable via the `Member` records" overstated it: a `Member` row is an unsigned block under `Kr`,
so any member can write, rename or resurrect one, and a removal deleted the row on the removing device
only (no tombstone is emitted; shared realms apply none). MR-1 adds the realm's authority for **who is a
member**: the master-signed capability and revocation bytes (the same the relay verifies), synced as
append-only `MembershipRecord`s and checked by `MembershipRecordVerifier` — valid only when signed by
the realm master, a revocation permanent per authority key, a non-empty delegation chain refused. A
removal now reaches every device. *MR-2 (same day):* clients enforce them — a record is stored only if
valid and never over a valid one, tombstones neither delete nor block one, a revoked member's row is
dropped and removed, and `getRealmMembers` lists only members the records vouch for (a never-granted row
is hidden, not dropped, so arrival order cannot lose a real one). Residual: a member can still rename
another's row (unsigned until MR-3 / RO D7). Records never stop writes (T-GR-06's content residual
stands until RO). HR 1: ordinary encrypted blocks.
*RO D7 (same day):* a member no longer writes its own `Member` row. Its acceptance — signed by its A26
under the distinct tag `tenshu-member-accept-v1`, sealed to the owner's A13 at a per-realm acceptance
address derived from the handshake secret — rides the existing grant mailbox, and the **owner** writes the
row after checking realm, member, the A26 it granted, the contact it granted to, and the signature. The
relay sees one more opaque blob at one more opaque address (HR 1). *MR-3 (same day):* every `Member`
row is master-signed (`tenshu-member-row-v2`, self-certifying), and an unsigned or forged row is dropped at
ingest and never listed — a member can no longer rename, invent or overwrite a member row. *Amended
2026-11-14:* "overwrite" held only against forged rows. Any realm-key holder can re-push an **older genuine**
owner-signed row as a fresh block, and LWW would let it win — harmless while the owner wrote each row once, a
rollback attack once rows are edited (a rename, RO D6's role changes). The signed message now carries the
owner's `signedAt` (hence `-v2`), and ingest drops a valid row older than the valid row stored at its key.
Pinned by `anOlderOwnerSignedRow_replayedLater_neverUndoesANewerOne`. Residual:
T-GR-06's content residual (writes are still unattributed until RO's authored blocks).
*Amended 2026-11-23 (T-GR-10):* "every member is read-write" no longer holds at the relay, which refuses a
member device's writes. Clients still accept any block sealed under `Kr`, so a member **working with the relay**
can still inject rows until RO-3.
Residual: **Accepted, documented.**

**T-GR-07. A capability signature replayed as a revocation (cross-protocol message confusion).**
*Added by F4, 2026-08-21 — [`admission-revocation-names-the-capability.md`](../proposals/admission-revocation-names-the-capability.md) §7f.*
Actors: **AD5 (the relay)** primarily; also the member themselves. Assets: A26. Invariants: I5
(revocation).
`MembershipCapability` and `MembershipRevocation` were both bare concatenations of the same four
fields in the same order, signed by the same key (A1): `realmId ‖ memberAuthorityPub ‖ epoch ‖
<timestamp>`. With `epoch` pinned to 0 at every mint site, a capability with `issuedAt = T` was
**byte-identical** to a revocation with `revokedAt = T`. Its master signature therefore verified as
a revocation of its own holder — no collision search, no attacker-chosen field, just a relabelling.
The relay receives a capability in the body of **every** `POST /sync/realm-member/admit`, so it
could evict any member of any realm from material it legitimately holds. That inverts the House
Rule #1 posture for this surface: the relay is meant to *verify* master signatures and never to
author one.
⚠ Bounded to eviction (denial), not disclosure or admission: the forged record only ever names an
authority key the attacker already saw, and grants no read access. Not cross-member either —
`MemberAuthorityKey` carries the A26 *private* key, so it syncs across one member's own devices,
never to another member.
Defense: **domain-separation tags** on all three membership messages
(`tenshu-member-{cap,bind,revoke}-v1`, now `-v2` and length-prefixed since §7d), making the shapes
unforgeably distinct. Pinned by
`MembershipMessageConfusionTest`, which constructs the replay and asserts both the relay's
`/revoke` authorisation check and `MembershipChainVerifier.isRevoked` refuse it.
⚠ Latent, never exercised: production held **0** `member_revocation` and **0** `member_admission`
rows when the fix shipped, which is also why the cutover carries no dual-accept window for the
untagged form (`RELAY_PROTOCOL_VERSION` 1 → 2).
*Amendment (2026-11-25, SL-6):* three more messages follow the rule, each with its own tag and length-prefixed
fields: the realm master's `RealmDeletion` (`tenshu-realm-delete-v1`) and `RealmDeletionCancel`
(`tenshu-realm-delete-cancel-v1`), and the member authority's `MemberLeave` (`tenshu-member-leave-v1`). ⚠⚠ Without the
tags a cancel would be byte-identical to the deletion it undoes, so posting an undo would stop the share; and a leave
would share bytes with A26's bindings and acceptances. Pinned by `RealmEndMessagesTest`. The relay verifies a deletion
and a cancel against the master key it **stored** at genesis, never a key in the request.
Residual: **Low.**

**T-GR-08. A member device evicts other devices through a `Device` tombstone.**
*Added 2026-11-09 — found in a relay security pass.*
Actors: a granted member running a modified client. Assets: the realm's device registrations
(availability only). Invariants: I5 (revocation is the owner's act).
The relay keeps **one** device registry per `ownerId`, and a shared realm's owner devices
(`POST /sync/realm`, `/admit-device`) and member devices (`/sync/realm-member/admit`) are both
registered under the realm's id. `/sync/push-tombstone` applied any `Device` tombstone's
`revokedDeviceId` from any registered device: the relay cannot verify the `authTag` (House Rule
#1, and every member holds Kr, from which the tag key is derived), and the staleness guard
compares against an HLC the sender chooses. A member could therefore read the other device ids
from `peerTips` and revoke the owner's and every other member's devices, write them to the
removal ledger, and repeat at will — bypassing the master-signed `/sync/realm-member/revoke`
that member removal is meant to require. Not covered by T-GR-06, which is about realm *state*.
⚠ Bounded to denial: no read access, and clients never act on it — a shared realm's pull
fetches only `/sync/changes`, never `/sync/tombstones`. But nothing re-registers a shared-realm
device after a 401, so an evicted device stayed cut off until repaired by hand.
Defense (*amended 2026-11-23*, T-GR-10): the relay **never stores** a tombstone from a **member** device
(`MembershipRegistry.isMemberDevice`). A stored one would let the GC sweep drop the body of whatever row it
targets, since its target and HLC are the sender's choice. At protocol 1, a `Device` tombstone naming the
pusher with no cascade still retires that device, and every other is refused. At protocol 2 a member retires
itself through `/sync/device-access/revoke` (`self`). Owner devices are unaffected. Pinned by
`MemberDeviceTombstoneGuardTest`.
The guard depends on the member/owner split being honest, so `/sync/realm-member/admit` refuses
(409) a binding whose device id is already registered in the realm unless the same member
authority admitted it: device public keys are not secret, and without this a member could bind an
owner device's id under its own authority, which would mute that owner device's revocations and
make the owner's `/revoke` of the member purge the owner's own device.
*Closed 2026-11-23:* a device admitted while `/revoke` runs no longer survives the purge. `/admit` asks
again once the key is registered and, if the authority is now revoked, purges **all** its devices before clearing
their rows. `/revoke` appends before it snapshots, so whichever runs second finds the devices to purge. It mattered
more than it looked: such a device had no admission row, so it read as an **owner** device.
A member's tombstone is no longer stored, so it no longer counts toward `/sync/realm-epoch`.
*Closed 2026-11-11:* an owner device id that is not yet registered can
no longer be claimed by a member first — `/sync/admit-device` refuses (409) an id
`isMemberDevice` already holds, so the split no longer rests on owner device keys staying unknown
(they also became per-realm and unlinkable with D10's owner keys). Refused rather than cleared; the
owner recovers by revoking that member. Pinned by `MemberDeviceTombstoneGuardTest`.
⚠⚠ The client side stays safe only because shared realms do not sync tombstones: a member can
mint a tag-valid tombstone for any entity in the realm. If shared realms ever pull
`/sync/tombstones`, tombstone authorship must be checked first — the A1-signed roster
(`proposals/sync-entity-identity.md` §5b, T-K-02) is the selected design for `Device` rows.
⚠ **Accepted by the maintainer (2026-11-10): the owner's devices are the shared realm's root of
trust.** The shared realm's master key is wrapped to the owner's A13 and syncs to every owner
device, so any one compromised owner device, or the owner's personal A1/recovery phrase, can read,
write, admit and remove members in every realm they own. This is accepted as-is: a shared folder
normally has one sharer, who already trusts all of their own devices. No per-device split of the
shared master is planned, unlike the personal realm's A33. The signature-gated revocation in the
successor therefore defends against members and the relay, never against an owner device.
Members stay trusted with content (T-GR-06).
Residual: **Low.**

**T-GR-09. The scope of a shared realm's writes.**
*Added 2026-11-22.*
Actors: any holder of a realm key. Assets: the device's personal rows and file content, and the rows
and content of its other shared realms.
A block that opens under a realm's key shows that a holder of that key sealed it. It carries no
authority over anything outside that realm, so a shared-realm processor enforces the following
(`RealmWriteBoundary`):

- **Rows.** A row applies only if its `DataId` key carries the realm's `"$realmId::"` namespace, read
  by the same parse that routes a row to a realm. The rule covers whole-row blocks, every delta of a
  `DeltaBatchPayload`, and any nested row with its own identity, since a save stores those too.
- **File rows.** A `File` or `Folder` is never realm data: its key is a local path. Shared content is a
  `SharedFile`.
- **Shared files.** A `SharedFile`'s `realmId` must be the realm, its key must be the one derived from
  `(realmId, fileId)`, and its `fileId` must be a single path segment, because that id names its place
  in local storage.
- **Content.** A shared realm's bytes arrive only through a manifest for
  `SharedFile.DATA_PROPERTY_ID`, or for one of the three thumbnail properties
  (`tenshu/file/sharedFile/thumbnail/{list,large,xlarge}`), on a row that meets the rules above, checked when the
  content is applied so that a row stored earlier is held to it too. A property block carries no content hash or
  clock comparison, so a shared-realm processor applies none. Content repair runs only for such a row.
  A range stream is held to the same check when it opens, because it delivers the same bytes.

The personal stream keeps its property-block path, because its writers are the user's own devices.
Tombstones are outside this rule because shared realms do not apply them (T-GR-08).
Pinned by `SharedRealmIngestBoundaryTest`.

*Thumbnails (2026-12-07, PL1c, [`drive-shared-placements.md`](../proposals/drive-shared-placements.md) §11).* Amends
**A5** and **T-GR-11**. A shared realm's content plane now also holds the owner's stored thumbnails (`LIST`, `LARGE`,
`XLARGE`) of its files, copied by content id from the owner's personal manifests: the CEK is re-wrapped under the
realm's volume key and the chunks copied by reference, so nothing is decrypted on the way and the relay still sees
ciphertext only (HR1). A member could already read the file each thumbnail is made from, so a member learns nothing
new; the relay sees up to three more blobs per file, and their sizes. ⚠⚠ Each class has its **own property id**,
never `DATA_PROPERTY_ID`: the member writes them to `/.shared/<realmId>/.thumbnails/<fileId>/<class>`, under the
realm's byte directory so ending access removes them, and never over the file's own bytes or its verified-copy
record. ⚠ The row's `Thumbnails` slot lists the classes placed and the content edges follow it, one regenerable edge
per class: an edge for a class never described would pause the realm's byte drain, and a copied class with no edge
would not be freed before the realm is erased. A key rotation re-seals them with the row (`RealmRewrapPass`), and a
class that cannot be re-sealed leaves the re-saved row's slot. ⚠ A `fileId` may not be `.thumbnails`, the folder
they live in, or a key holder's row could put a file's bytes where the thumbnails are. A member reads one only through
`readSharedThumbnail`, which answers `null` for a class the row does not list. Pinned by `SharedFileContentEdgesTest`,
`ShareReconcilerTest` and `SharedFolderMemberContentSystemTest`.

*Deletes (2026-11-24, SL-4).* A delete in a shared realm is still no tombstone. An owner device re-saves the row,
and every row under it, with `parentFileId = ".removed"`, which no real id can equal. It travels on `/sync/push`,
so entitlement and T-GR-10's guard apply to it like any write, and it wins or loses by ordinary LWW. Readers list
a row only under its **current** parent (`ListSharedFolderImplementation`, and again in Drive for an older Control),
so the delete leaves every listing, and a moved row leaves its old folder.
Content edges (`SharedFileContentEdges`): a leaf pushes `(DATA_PROPERTY_ID, contentId | none)` only while its realm's
`RealmReclaim` marker is past `OFF`, because the relay counts edges per holder.
- ⚠⚠ A realm turns edges on all at once. The owner's backfill describes every live row's content from the
  **personal** manifest it copied, never from the realm's own manifest, which a key holder and the relay could
  forge. A realm holding any row whose content has no personal source stays `OFF` and pushes no edge, because an
  edge with no description pauses the realm's byte drain while freed bytes go uncharged.
- ⚠⚠ A deleted row's edges stay until the marker is `COMPLETE`, which is set only once every live row's edge has left
  the queue. A twin row's bytes therefore cannot be freed by a delete. At `COMPLETE`, with nothing of the realm queued,
  the relay drops the deleted row's edges through `/sync/content/reap` (opaque holder ids only), stamped with the row's
  own version so a later restore is always above it, never a re-save, which after a rotation would hand the row's name
  to members invited since. A row deleted while its realm is `OFF` never had an edge, and leaks.
- Content the relay freed comes back only through a revive on the row's push, re-copied from the personal
  manifest. ⚠⚠ The shared drain never uses `FreedContentResolver`, which would delete a row it holds no bytes for.
Pinned by `SharedRealmDeleteSystemTest`, `SharedFileContentEdgesTest` and `ListSharedFolderCurrentParentTest`.
Residual (SL-4): (1) a key holder working with the relay can inject a soft-delete row, hiding a file from members
until the owner's next write of it, until RO-3; it cannot delete the owner's personal file or its bytes. (2) Edge
holders and their property tags derive from the realm's volume key, so a rotation renames every holder at the
relay. A deleted row's old names are reaped once its content is cleared; a live row's old edges stand, because one may
be its content's only edge. A leak, never a loss. (3) A member's device keeps the decrypted copy of a
deleted file it had opened, until access ends (T-SR-05).

The storage layer holds a second line under this one. Every `FileDatabase` on a real filesystem
(`JvmFileDatabase`, `AndroidFileDatabaseImpl`, `IosFileDatabase`) keeps each logical path, once
normalised, inside its content root, and refuses anything else. That bounds where a path can land.
It does not decide which file inside the root a path may name, which stays the job of the rules above.
Sync ingest drops a write the store refuses and moves on, so one such row cannot stall a page.
Pinned on mobile by `AndroidFileDatabaseConfinementTest` and `IosFileDatabaseConfinementTest`.

On Android the content root is `<dataDir>/content`, so Control's object store and its other state
sit outside anything a logical path can name
([ADR 0028](../adr/0028-android-content-root.md)). Across IPC, a reply opens a host file only for a
handle the store itself minted, never for a `fileId` parsed from a client's request. Pinned by
`AndroidContentRootTest` and `AndroidClientConnectionTest`.

Residual: **Low.** Inside its own realm a member is still trusted with content (T-GR-06), and clock
bounds on a realm's writes remain open. A non-conforming row stored earlier stays listed until
replaced, but receives no content.

**T-GR-10. A member device writing into its shared realm.**
*Added 2026-11-23.* Actors: a member running a modified client. Assets: the realm's rows and content, and
the storage the owner pays for.
A member's device authenticates to the relay **as the realm**, and commerce takes an account's `ownerId` from
the client. So a member can sign up naming the realm id and hold an entitlement token that passes the relay's
owner check. Measured on an enforcing relay before this entry: the push was accepted. The tombstone, reap and
declare routes were not entitlement-gated at all. A member could therefore store data on the realm's meter,
replace a manifest, and clear a content edge, which is what lets the relay's sweep free the owner's bytes.
Defense (`refuseMemberWrite`): the relay refuses a member device on `/sync/push`, `/sync/push/probe`,
`/sync/push-tombstone` (bar T-GR-08's protocol-1 self-removal, which stores nothing), `PUT /sync/content/{ref}`,
`/sync/content/declare`, `/sync/content/reap`, `POST /sync/grant/{address}`, and the `/share` create, chunk and
revoke routes.
- It runs **before** the entitlement gate, because no credential can answer which device is writing.
- ⚠⚠ It answers **`402`**, never `403`. An installed client's realm drain stops on `402`, while a `403` is a
  per-block failure retried for every queued block on every tick. An honest member already gets `402` here.
- It rests on the member/owner split, which T-GR-08's `/admit` rules and its closed race protect.
- Reads, the signed tip on `/sync/changes`, grant pickup and `/sync/device-access/revoke` (`self`) stay open.

Pinned by `MemberDeviceTombstoneGuardTest` (every route) and
`withEnforcement_aMemberHoldingATokenNamingTheRealm_cannotWriteIntoIt` (the attack, with a token from the real
commerce service).
Residual: **Low against an honest relay.** (1) A member **working with the relay** can still inject blocks and
manifests under a key it holds, until RO-3 and manifest anchoring. (2) Commerce still binds a realm id to any
account that names it, which remains T-CB-15's residual 2. (3) A member device can still open invites and EPC
sessions under the realm's id: neither writes realm data or content.

**T-GR-11. A forged or stale "you were removed".**
*Added 2026-11-24.* Actors: a misbehaving relay (AD4), a removed member's other device. Assets: the member's local
copy, and the plaintext of a folder they no longer belong to.
Removal now deletes a member's copy, so whatever triggers it is an attack surface: anyone who could fake it could
wipe a member's folder, and a device that ignored it would keep plaintext it should have dropped.
Defense (`SharedRealmEnder`, `MemberStanding`):
- **A `401` deletes nothing.** The app then asks `POST /sync/realm-member/standing`, and acts only on a revocation
  whose key hashes to the realm id, whose signature verifies, and which names this device's **current** member key.
  A forged record is counted in `EnvelopeRejections` and treated as no record. The route requires the member key and
  returns the realm's key only with a revocation of it, so it is no existence or erasure oracle for a realm id.
- ⚠⚠ **An old relay is unknown, not "no record".** "No record" drops a second grant as a leftover, and a genuine
  re-invitation is one. So the relay deploys first; until then such a grant stays hidden, never lost.
- ⚠⚠ **The current key is read after a complete personal pull** that began once the record was seen. A genuine
  revocation of an older grant must not end an invitation another of the user's devices already accepted.
  *Amended 2026-12-08 (`drive-shared-placements.md` §17.5):* not on a device whose personal realm never reached the
  relay (no account yet). It never pulls, so the wait kept a stopped share for good, and no other device of the user
  exists to have accepted anything. ⚠ That state is read from the registrar's latch and a past personal pull, never
  from a `401`. A record once verified for the current key is kept until that pull, through a later answer that holds
  none (the relay's sweep erases a stopped realm): a forged or withheld answer can delay an end, never cause one.
  ⚠ On iOS route 1 the app's runtime takes the state from Control's `personal-realm-on-relay` item in the shared
  Keychain group (`RealmKeyMaterialBridge`), beside the A4 custody it already shares; only an explicit `"0"` skips the
  wait, and an absent item reads as on the relay. Writing that item takes the same group access as the realm keys.
- ⚠⚠ **No device emits personal tombstones.** Those rows are keyed by realm id alone, so a tombstone stamped after
  another device accepted a re-invitation would delete it. Each device deletes locally, and every device admitted
  under the revoked key ends on its own `401`.
- ⚠⚠ **A removal revokes every other key still awaiting the removed person's acceptance** (a member invited again,
  or an invitee's second grant). The member's app tells a leftover from a re-invitation by comparing times two owner
  devices stamped, which skewed clocks can get wrong; with those keys revoked, the relay refuses them whatever the
  clocks say. ⚠⚠ Only on that evidence: a key with no wait may be another member whose row the removing device has not
  pulled yet, and revoking it would wipe them.
- **One process's end reaches the others.** On iOS route 1 each app's process drops a realm whose end another
  recorded in the shared store, and deletes its bytes again; a download in any process checks the store as well as
  its own count.
- **A re-accept on the same device keeps its device key.** The self-bind observer forgets the key it bound once the
  realm ends, so the accepted row coming back from sync is not read as another device's new key.
- **A grant with another member key is not a re-key.** It stays hidden until the record decides. Revoked: access ends,
  and a grant the owner signed **after** the revocation becomes an ordinary consent card. A grant signed before it,
  or any grant while the key is not revoked, is a leftover from a double grant and is dropped. ⚠ A device that only
  followed tombstones fetches the signed record for the ended key to learn that time, and neither shows nor accepts
  such a grant until it has.
- **Nothing is written after the end.** A download checks right before each write and before its final move, because
  the browser's store writes in the background and a late write could land after the cleanup was recorded done.
- **Drive's viewer cleanup does not depend on a screen.** The checks start at launch, so a viewer reached without the
  Shared screen still closes and its temp files go. Only files made before each question are deleted, so a late answer
  cannot delete what a rejoined viewer just made.
- ⚠⚠ **The key judged is the key ended.** The end can wait for the grant lock while a new invitation is accepted, so
  it acts only if the judged key is still stored, and checks again in the same transaction as the personal deletes.
- **Nothing writes bytes back.** A download and an open stream re-check after each write and after the final move.
  The realm's whole byte directory is deleted, and Drive deletes its private temp files for that realm.
- **A member's verified copy ends with the access** (`drive-streaming-preview.md` §3.6). The copy a stream keeps, and its
  record, live in that byte directory and are promoted under the same before-and-after checks. ⚠⚠ It is served only
  through the realm's **own** runtime: a shared entity that fell back to the personal runtime (its realm unregistered,
  mid-cleanup) is never served from local bytes, and an open local stream stops on the realm's end count like a relay
  stream. ⚠ It is served only while the row names the content it was verified as, so an owner's edit never shows a
  member the old bytes as the new file.
- `EndedShare` is the crash journal, device-local, and keeps the restorer, join and self-bind observers off the realm.
  ⚠ Dismissing the notice only hides it: the row keeps the revocation time that rejects a pre-removal grant.

Pinned by `SharedRealmRemovalSystemTest`, `MemberStandingTest`, `MemberStandingRoutingTest`,
`aDownloadRunningWhenAccessEnds_leavesNoBytes_atAnyPoint`, `EndedSharesMonitorTest` and
`SharedFileVerifiedCopySystemTest`.
Residual: **Low.** (1) A relay can withhold the record: the member keeps a stale copy and receives nothing new, which
is availability. (2) A device that never reconnects, or a modified app, keeps what it has. No system can prevent this,
and the owner's dialog says so. (3) A file the member saved elsewhere is outside Tenshu. (4) ⚠ **Open:** a double grant's leftover key with no wait
left is not revoked, because nothing on the owner's device ties it to the person. A device set up after the removal,
or a modified app, can accept it and be admitted; it reads what the member already had and nothing sealed after the
rotation. A refused revocation of a waiting key fails the removal before anything else is signed. (5) A personal-realm data reset also tombstones memberships, so another device shows this notice for
that reset. (6) ⚠ A `SharedFile` row whose parent never arrived keeps its name in the removed member's local store
(bytes are deleted), because the cleanup walks from the root. (7) *Closed:* on the web a byte delete that did not
commit is remembered, issued again, and keeps the cleanup unfinished until it does. (8) An offline member device learns of the removal only when
it next connects, since no tombstone carries it. (9) A device paired or reinstalled after the removal replays it from
the untombstoned personal rows: it is refused and shows the notice again. (10) An owner device whose clock is behind
the removing one cannot re-invite the member: the member's app drops its grants as leftovers. (11) After a personal
data reset (the only remaining source of a followed tombstone), a following device never learns a revocation time
and keeps a later invitation for that realm hidden; other devices show it.

**T-GR-12. A forged, replayed or hurried end of a share.**
*Added 2026-11-25 (`shared-realm-lifecycle.md` §6, SL-6).* Actors: a misbehaving relay (AD4), a member running a modified
client, a holder of a realm's master key (a stolen recovery phrase), a stranger who knows a realm id. Assets: every
member's local copy, the realm's ciphertext, the owner's storage allowance, and a **personal** realm, which has a master
key too.
*Stop sharing* deletes every member's copy and, after a hold, the realm; *Leave* makes the owner remove a member and
rotate. Whoever could fake either could wipe a folder or a whole realm.
Defense:
- **Only the realm's own master ends a member's access** (R6). A member's app acts on a `RealmDeletion` only if the key
  it came with hashes to the realm id and the signature verifies (`MemberStanding.verifiedDeletion`), so a relay can
  withhold a stop but never invent one. ⚠⚠ And only if the deletion is **newer than this member key's capability**
  (§5.1 rule 4): a stop replayed from before a cancel must not end a later invitation. An owner device signs every stop
  past the newest capability it knows, so a device whose clock is behind the granting one cannot sign a stop every
  member ignores.
- **A stop never erases a personal realm.** A personal realm has a master key too, and its master is whoever holds the
  recovery phrase, so the evidence must be something that master **cannot mint**. `POST /sync/realm/delete` needs, besides
  the master signature:
  - **not personal:** a realm any account's bearer token was ever presented for (an `account_witness` row) answers
    `403 personal_realm`. Only a personal realm writes with a token; a share's owner devices present its signed record;
  - **commerce's shared-folder record** for that realm (A29 signature checked, expiry not, so a lapsed owner can still
    stop), and commerce issues none for a realm id that is any account's own. A realm without it answers
    `403 not_a_share`.
  ⚠⚠ *Corrected 2026-11-25 (independent review):* this entry first counted **member history** as evidence and called
  the attack "one request". A revocation (or an admission) needs only the master's signature, so a phrase thief could
  revoke a random key on the victim's personal realm and then stop it: two requests, a 7-day hold nobody could cancel
  (no client manages a stop of a personal realm), then an erasure `erased_realm` makes permanent. Member history now
  counts only on a relay that trusts no A29 issuer (a dev relay, which enforces nothing).
- **The hold.** Access ends at once (every member device purged, every realm write and member admission refused), and
  the bytes are erased only after 7 days. A master-signed cancel of that **exact** deletion lifts the hold; the relay
  then refuses that deletion and any older one, so re-posting what `standing` served cannot undo the cancel. The realm
  master key is random and cannot be derived from the recovery phrase, so every owner device keeps its custody rows,
  inert, until the relay reports the erasure, and only then deletes them with tombstones.
- **A cancel lets nobody back in.** Before the realm takes a write the owner device revokes every authority in the
  realm's records and rotates `Kr`, re-keying nobody; the relay refuses any capability issued at or before the
  cancelled deletion. Each person must be invited again.
- **Only the member ends its own membership by a leave.** The owner removes a member on a leave notice only if it is
  sealed to the owner at the per-realm leave address and signed by the A26 the owner kept at grant time
  (`isGenuineLeave`). The relay never sees it in the clear. The notice is queued before the member deletes A26, and the
  owner saves a verified one before acting, so a destructive pickup cannot lose it.
- **The allowance is released only on a proven erasure** (§8.2). Commerce verifies the signed deletion and asks the
  relay; it frees the allowance only on `200 erased`, and `released_realm` then refuses any later reservation.
- `standing` serves a stop only to a caller naming the realm's master key or one of its member authorities, and never a
  cancelled one. ⚠ The SL-7 closure notice goes only to the master key or a **current** member authority, never a
  revoked one (2026-11-26).
- ⚠⚠ **An undo restores once** (2026-11-26, `shared-realm-lifecycle.md` §13.2). The synced `cancelling`/`restoring` row
  reaches every owner device, possibly before the restoring device's rotation rows; a second device restoring too would
  rotate again from the same key and fork it, leaving an invitee on a dead key. The relay's cancel answers
  `cancelledNow` only to the request that lifted the hold, and only that device restores; another takes a step over only
  after it stood still for 15 minutes and a complete personal pull. A **held stop whose realm a closure erased** is
  `erased` to the stop route and the cancel, so no owner device restores a realm the relay no longer has; a cancelled
  record stays cancelled, so `standing` never serves a deletion the owner undid. An owner device ends a share a closure
  erased on `realmErased`, ⚠⚠ **signing nothing**: a deletion signed on that unsigned word would reach a lying relay
  through commerce's release and give it a genuine stop to serve members. It acts on the cancel's unsigned `410` only once
  the stop route confirms the erasure. Two devices taking over a stuck undo are staggered a grace apart by rank.
Pinned by `SharedRealmStopAndLeaveSystemTest`, `MemberStandingStopTest`, `RealmEndMessagesTest`,
`LeaveNoticeVerificationTest`, `SharedRealmEnderTest`, `RealmStopRowsTest`, `RealmEndRoutingTest`,
`SqliteRealmEndStoreTest` and `RealmReleaseRoutingTest`.
Residual: **Low.** (1) The holder of a **shared** realm's master key (the owner's devices, or a phrase thief who can
also read the owner's personal rows and so `OwnedRealmMaster`) can stop that share; the hold is what they cannot skip,
and a determined holder of the recovery phrase can also overwrite the retained master key (T-GR-08's root of trust).
⚠ A **personal** realm that never presented a bearer token (no `account_witness`, a device that never wrote under
enforcement) and for which a thief obtains commerce's share record before the victim's account binds that owner id is
the narrow remaining case; commerce refuses the record once any account is bound to the id, unless it already knows the
realm as a share (T-CB-14, since 2026-11-26), which a personal realm can only be through this same case. (2) A leaver's copy of `Kr` still decrypts new content a colluding relay serves, until the
owner's next poll rotates. (3) A relay can withhold the stop record: members keep a stale copy and receive nothing new.
(4) Anyone holding the signed deletion (members get it from `standing`) can post the release; it frees nothing before
the erasure. (5) The relay serialises a cancel against the hold sweep in-process; a multi-node relay would need a
database compare-and-set. (6) A member offline past the erasure learns the stop only if its app can name the master key
(from a `Member` row the owner signed): erasure deletes `member_admission` and `member_revocation`, so the authority no
longer earns the record. Otherwise it keeps the copy and says the folder is unreachable, which R6 allows; an SL-2 app,
which names only its authority, always ends up here. (7) `erasesAt` is the relay's unsigned claim, inherent in the
design: it is shown, never acted on. Before deleting anything an owner device posts its own signed deletion and acts
only on the stop route answering `erased` for it, and a cancelled stop re-served by a relay is nothing new.
(8) The relay holds one lock across a realm's erasure in the hold sweep, so stops and cancels wait while it deletes
blobs (single-node relay). A realm whose erasure throws is retried on the next pass without holding up the others.
(9) An undo step that stood still past the takeover grace (an owner device offline mid-undo) can be finished on two
devices if the first returns before it pulls the second's finished undo. (10) An owner device's end of a share erased by
closure rests on the relay's unsigned `realmErased`: a hostile relay can make the owner's devices drop that share's
custody, which it could cause anyway by erasing what it holds; nothing is signed on it, so members gain nothing to act on
(R6). (11) A modified removed member that names the master key alone still learns the owner's closure notice.

Invariants I1–I9 unchanged by this group. House Rule #1 audit: every relay-visible field of the
`/sync/grant/*` and `/sync/realm-member/*` surface is routing metadata, a public key, sealed
ciphertext, or a master-signed token; no decrypt code lands server-side, and Kr never appears in
any form. ⚠ F4 tightened the *authoring* half of that audit: a relay-visible master-signed token
must also be unusable as a **different** master-signed token, which is what the domain tags now
guarantee for this surface (T-GR-07).

### 8.15 Commerce↔relay entitlement bridge

Threats against the commerce↔relay entitlement bridge ([`commerce-billing-plane.md`](../proposals/commerce-billing-plane.md);
assets A28/A29/A30, surfaces #13 + #15, invariant I-CB-1; T-CB-01–07). The bridge is a **signed entitlement** the
relay verifies as one more credential it doesn't issue (D2) — no roster, no commerce callback on
the hot path. Two carriers, both A29-signed: the synced `Entitlement` **record** (on-device
verify-on-merge, landed earlier) and the bearer **token** (relay-verified; the §8 Phase 1 slice).
**As-built scope note:** Phase 1 *verified* a presented token (signature + expiry) but gated
nothing. **§8 Phase 2a (write-gating) has now landed** (`ENTITLEMENT_ENFORCE`, opt-in): the relay
rejects a *write* (`/sync/push`, content-blob `PUT`, share + grant drops) that lacks a valid, live,
**owner-bound** token — `402 entitlement_required` / `entitlement_invalid`, `403
entitlement_owner_mismatch` — while reads stay ungated (§9 Q5). The flag defaults off and is a no-op
without a configured issuer key. **§8 Phase 2b (per-owner content-byte quota) has also landed:** when
enforcing, a content-blob `PUT` is metered against the token's `quotaBytes` — a new chunk that would
push the owner's stored ciphertext total over the tier's quota is rejected `507 over_quota`, computed
from the content store itself (a re-PUT of an already-stored ref never re-counts, and the retention GC
frees the quota as blobs age out). Scoped to the content plane (the durable file bytes the quota is
sold against); mailbox-bytes and share-chunk quotas remain follow-ups, and `/sync/push` is
deliberately *not* byte-rejected (it would stall CRDT convergence). **§8 Phase 2c (client token-fetch
+ presentation) has landed too:** the client pulls a token from `:commerce-service`, caches it off the
hot path, and presents it on the relay's gated *writes* via `X-Entitlement` (personal realm only;
shared-realm writes then carried no credential, to preserve the Q30 member↔owner unlinkability; **T-CB-14** now gives owner writes a realm-scoped record). With a client now
presenting tokens **and** the quota in place, a deployment can flip `ENTITLEMENT_ENFORCE=true` to make
enforcement live. The mock/unconfigured default presents no token (the issuer seed is
`:commerce-service`-only, so no in-process minting) and an unconfigured relay still ignores the header
— both unaffected. Residuals below are written for the landed write-gating + quota + token
presentation (House Rule #2, per-phase). **Track B2 (`second-device-entitlement-enforcement.md`
option 4, landed) — the relay now accepts a second, *proof* credential on a separate header:** a
paired second device inherits the realm (and thus the A29-signed `Entitlement` record) but no
commerce session, so it can't fetch a token. Rather than overload `X-Entitlement`, the relay adds a
**distinct `X-Entitlement-Proof` header** carrying a generic, self-describing `<type>.v<n>:<payload>`
*entitlement proof* it verifies itself (zero-trust of commerce liveness). `X-Entitlement` stays
**single-purpose** — a bearer token, checked strictly, never re-interpreted — while the proof header
is a general channel whose **v1 type is `signed-record.v1`** (the synced record; `RelayEntitlementVerifier`
verifies the same A29 signature over `EntitlementSignature.message(...)`, requires the record's
`ownerId` == the JWT-authenticated owner, and checks `now ∈ [validFrom, validUntil]`; any failure —
incl. an unknown proof type — → `402 entitlement_invalid`). Future proof sources (e.g. a Rei on-chain
purchase proof) slot in as new registered proof *types*, additive and without touching the token
path. The token path is unchanged and takes precedence when both headers are present, so the residual
this introduces is T-CB-08 below. **Commerce-plane account store + Stripe
([`commerce-accounts-and-sessions.md`](../proposals/commerce-accounts-and-sessions.md)):** A28 is now
a persisted PII store (see A28 above), reached via the account/session/consent endpoints and the
Stripe rail (surface #13); the internal admin console is surface #15; webhook forgery is **T-CB-07**.
None of this crosses into the data plane — the relay still learns only the signed token, never email,
`stripe_customer_id`, or an invoice (House Rule #1; I-CB-1 holds, A30 the documented residual).
**A third A29-signed carrier rides this same bridge (2026-08-04):** the **account-closure record**
(`retention-quota-model.md` Face A / D4, delivered to `POST /sync/account/closure` — surface #13).
It is the same verifier posture as the token, but it authorises **deletion** rather than a write, so
it is held behind two independent deploy flags (`ACCOUNT_CLOSURE_RELAY_URL` on the commerce side,
`ACCOUNT_CLOSURE_RECLAIM` on the relay side) and, unlike the token, its `ownerId` is **mandatory** —
the recorded D3/A30 exception under T-R-09.
⚠ **Live since 2026-10-24:** both flags are ON in production (maintainer decision, ahead of ⚖️ counsel's
review of the retention text), so a valid closure record past its 30-day grace now deletes that
owner's content. Production then held one account and none closed. Commerce backdates the record's
`iat` by 30 s to absorb its own clock running fast; the verifier stays strict (no `iat` leeway), and
grace runs from the recorded `closed` claim, so the backdate cannot bring a deletion forward.

**T-CB-01. Forged entitlement token / record.**
Actors: AD2–AD5 (anyone presenting a credential), AD5 (a relay tempted to fabricate "paid").
Assets: A29. Invariants: I-CB-1 (not I1 — see below).
An attacker mints a token/record asserting a tier they didn't buy.
Defense: every entitlement is **EdDSA-signed by A29**; the relay verifies against the pinned issuer
public key and devices pin `COMMERCE_PUBLIC_KEY`. The token decoder is **algorithm-pinned** (header
must be `{"alg":"EdDSA"}` — `alg:none` and confusion variants are rejected before the verifier runs),
expiry is enforced (`iat ≤ now < exp`), and an unknown `kid` is a typed `UnknownKey`, not a silent
pass. Forgery therefore requires the A29 **private** seed (a commerce secret, never on the relay or
a device).
Residual: **Confidentiality unaffected** — a forged entitlement grants at most write-quota the relay
would honour; it **cannot decrypt anything** (I1 is independent of A29). Blast radius of an A29
compromise is billing/DoS, mitigated by `keyId` rotation (relay holds current+previous). **Low** for
confidentiality; **Medium/accepted** for billing integrity until KMS custody + rotation land.

**T-CB-02. Token replay across owners.**
Actors: AD2–AD5. Assets: A30. Invariants: I-CB-1.
A leaked/observed token is presented under a different realm to borrow its tier.
Defense: the minimal-variant token **binds `ownerId`** (`sub`). **As-built (§8 Phase 2a):** the
relay's `requireEntitlement` owner-binding check is now **live and load-bearing** — a write whose
token `sub` ≠ the request's authenticated `ownerId` is rejected `403 entitlement_owner_mismatch`
(`EntitlementEnforcementTest`). The check sits on the *relay*, not in the token verifier (which
never inspects `ownerId`), so the strong/blinded variant — whose tokens carry no `sub` — verifies
and passes through the identical path. Short TTL (24–72 h) bounds the replay window independently.
Residual: **Low.** A token only borrows write-quota (no confidentiality — I1 is independent of the
bridge); the binding + expiry close cross-owner reuse, and the blinded variant carries no `sub` to
steal at all.

**T-CB-03. Commerce-plane PII breach.**
Actors: AD3–AD5 (commerce-plane compromise). Assets: A28. Invariants: I-CB-1.
The commerce store (email, processor IDs, invoices) leaks.
Defense: blast radius is bounded by **I-CB-1** + the merchant-of-record-light footprint (D4 — store
an email + processor token + entitlement + statutory invoices, not card/KYC data). Critically, a
commerce breach **cannot reach the data plane**: the relay can't identify a realm from an account
(strong variant) and can't read content in any variant — E2E erasure is the user deleting their own
keys (a *feature* for the DPA, §5).
Residual: **Minimal variant:** the `account↔ownerId` link (A30) is exposed → see T-CB-04.
**Strong variant:** no realm link leaks. Documented.

**T-CB-04. Correlation via the `account↔ownerId` link (minimal-variant residual).**
Actors: AD4 (subpoena/breach reaching both planes), AD5+commerce collusion. Assets: A30.
Invariants: I-CB-1 (minimal).
Joining both planes walks person → realm → ciphertext metadata (blob sizes, timing, device count).
Defense: **structurally eliminated by the strong variant** (blinded tokens, Q1: blind RSA) — the
target design and what I-CB-1 is written against. v1 may ship the minimal variant **iff** this is
called out (here) and the token format is blinding-ready — which it is (`ownerId` optional, verifier
never requires it), so the upgrade is issuance-only.
Residual: **Accepted, documented** for as long as the minimal variant ships — the single residual
de-anonymisation vector, removed by the blinding upgrade.
*Amendment (`relay-metadata-minimisation.md` F13 / D11, 2026-10-28): what the relay learns from
`sub`, and why it stays.* Commerce mints `sub = ownerId` (`servers/commerce-service/.../TokenRouting.kt:48`),
and the token's `tier` and `quota` claims ride every gated write as `X-Entitlement`. So, with
enforcement on, the relay learns **per write** the owner's tier (paid or free, and which plan) and
quota in bytes. It persists none of it; a 402/403 logs the owner id (8-char prefix), not the claims
(correction, 2026-12-07: the `403 entitlement_owner_mismatch` line also logs the token's `sub`
prefix, so it records two owners of one account; `commerce-accounts-and-sessions.md` §3.6.7
proposes dropping it).
That is the minimal variant's documented cost, not a new leak. **Decision (D11): keep `sub`.**
Blinding would remove T-CB-02's owner binding — the relay's only anti-sharing check, which rejects a
token whose `sub` ≠ the authenticated owner with `403 entitlement_owner_mismatch`
(`routing/EntitlementEnforcement.kt:142-153`); a token with no `sub` passes for any realm within
its TTL. Since the entitlement is the relay's only notion of "paid" (billing D5), that check is
what stops one subscription funding many realms. The strong variant is therefore a trade-off rather
than a pending upgrade — adopting it would first need a replacement for the binding — and this
residual stays **Accepted, documented**.

**T-CB-05. Commerce signing-key (A29) compromise.**
Actors: AD3–AD5. Assets: A29. Invariants: I-CB-1.
The A29 private seed leaks → an attacker mints arbitrary entitlements.
Defense: the key is a commerce secret only (env-supplied seed v1; KMS/HSM custody is the deferred
item); the relay/devices hold only the public half. Impact is **billing/DoS, not confidentiality**
(T-CB-01). Recovery is `keyId`-tagged rotation: issue under a new `kid`, the relay adds the new
public key + drops the old after the max token TTL.
Residual: **Medium/accepted** until KMS custody + an automated rotation runbook land; **no
confidentiality impact** at any point.

**T-CB-06. Processor as sub-processor.**
Actors: the payment processor (Stripe / App Store / Play) as a trusted third party. Assets: A28.
A processor is necessarily trusted with billing identity (D4 deliberately pushes card/KYC scope to
them).
Defense: out of the cryptographic boundary — addressed by contract/DPA, not protocol. None of the
processor's data links to the data plane (I-CB-1); the processor never sees realm/ciphertext.
Residual: **Accepted** — inherent to taking payment; bounded by I-CB-1 + §7.

**T-CB-07. Stripe webhook forgery.**
Actors: AD2–AD4 (anyone who can POST to the public webhook URL). Assets: A28, A29 (indirectly — a
forged webhook that mints an entitlement launders into an A29-signed record). Invariants: I-CB-1.
A forged `invoice.paid` / `checkout.session.completed` would fabricate a paid account, grant a paid
entitlement, and write a bogus invoice — a **billing/DoS** problem (never a confidentiality break;
I1 is independent).
Defense: **every webhook is Stripe-signature-verified before any state change** —
`HMAC-SHA256("$t.$rawBody", webhook_secret)` compared constant-time against the `Stripe-Signature`
`v1`, with a 5-minute timestamp tolerance bounding captured-signature replay
(`StripeSignature.verify`, `commerce-accounts-and-sessions.md` §5.3/§6). The signing secret is a
commerce secret; the service refuses to start with a Stripe key but no webhook secret (config guard).
Event ids are idempotency-checked so a replayed *valid* event doesn't double-grant.
Residual: **Low** — a leaked webhook secret forges entitlements (billing/DoS, rotate the secret); a
mid-processing crash won't reprocess on Stripe's retry (v1 limit — events are replayable from the
Stripe dashboard). No confidentiality impact at any point.

**T-CB-08. Coarser forced-revocation window via the `signed-record.v1` proof (Track B2 residual).**
Actors: AD2 (a force-revoked owner — chargeback / fraud flag — still wanting storage). Assets: A30
(the record binds `ownerId`). Invariants: I-CB-1.
Because the relay accepts the long-lived, `ownerId`-bound synced `Entitlement` record as a write
credential (the `signed-record.v1` proof type on `X-Entitlement-Proof`), a **force-revoked** account
keeps writing until the record's `validUntil` — the relay is zero-trust and never re-asks commerce,
so it honours the signed record for its full lifetime, whatever commerce decided. With the token
alone the window is the short TTL (~72 h); the record's is potentially weeks, and a non-cooperating
client presents whichever accepted credential lives **longest** (`second-device-entitlement-enforcement.md`
§1/§6, downside 1). This is a property of the *proof channel* generally (a self-verifying, longer-lived
credential), not of the header split — any future proof type (e.g. a Rei on-chain proof) inherits the
same "verify signature + window, never call back" latency profile.
Defense: forced early revocation is **rare** and the damage is **bounded** — a flagged account keeps
consuming write-quota/storage for the window, **never decryption** (I1 is independent of the bridge).
**Now mitigated (record TTL + renewal, `EntitlementWriter`):** the record TTL is short by default
(7 days, `ENTITLEMENT_TTL_HOURS`) and the client **renews** a good-standing record before it expires
(the `initEntitlementWriter` tick re-mints once the record passes the halfway point of its window),
so a *revoked* account — for which commerce refuses to re-mint — lapses within the TTL rather than
living for weeks. The window is thus bounded by the TTL (~renewal cadence), tunable down toward the
token's ~72 h if forced-revocation latency becomes load-bearing (cost: a shorter offline-tolerance
window before a peer's storage lapses). Dropping the hybrid to token-only remains the escape hatch.
Residual: **Low/accepted** for v1 (redemption-code / early accounts, no live subscriptions):
revocation latency is bounded by the record TTL (7 days default), not weeks; **no confidentiality impact** at any point. No
new relay visibility — the relay already authenticates `ownerId` via the device JWT; no key-custody
change; House Rule #1 preserved.

*Amendment (free-grant write-death fix, 2026-09-07): an expired record floors to Free rather
than failing closed.* The relay's `signed-record.v1` verifier no longer returns `Invalid` past
`validUntil`; it returns `Valid` metered at `StorageTiers.FREE_BYTES`, and the client presents an
expired record instead of withholding it. **Why:** the mitigation recorded above — "the client
renews a good-standing record before it expires" — assumes a renewal path, and the identity-light
**redeem** path has none. `initEntitlementWriter` derives its mint intent from
`publisherClient.account`, so with no commerce session the intent is `null` and `mintEntitlement`
is never called: for a redeemed free grant, *expired* is the steady state, not an anomaly. The
observed effect on production 2026-09-07 was an owner refused **every** content write for hours
(8010 × 402 against 8534 × 200) while metadata sync continued — a Drive listing files whose bytes
were nowhere — with the relay reporting `entitlement_required` ("the client attached nothing"),
which is also what a device with no record at all reports. Expiry was therefore invisible as a
distinct state.
**Residual delta:** a **force-revoked** owner (AD2) no longer becomes write-dead when the record
lapses — they retain **free-tier** write capacity (5 GiB) indefinitely. This is judged **Low**: the
free tier is available to anyone who creates an owner, so denying it to a revoked owner buys no
confidentiality and little cost — a determined AD2 provisions a new realm and is entitled to the
same 5 GiB. What revocation must remove is **paid** quota, and that is unchanged and now
*immediate*: the one-sided skew leeway still does not extend the end bound, so a lapsed
`tenshu.drive.basic` record drops from 50 GiB to 5 GiB at `validUntil + 1 ms`
(`RelayEntitlementVerifierTest.expiryGetsNoLeeway_dropsToFreeImmediately`). Reclamation of an
over-quota owner's stored content is unaffected (that is the account-lifecycle mechanism keyed on
`ownerId`, still unbuilt).
**Unchanged:** signature verification (a forged or wrong-issuer record is still `Invalid`), owner
binding, the **not-yet-valid** rejection, the bearer-token path's own expiry, and metering — an
expired record is metered, so the second-device unmetered-storage bypass D8 closes stays closed.
No new relay visibility, no wire-shape change, House Rule #1 preserved.

*Amendment (sync-retention-horizons.md RH-0, 2026-09-07): the relay retains each device's
consumed-log cursor.* A new `device_cursor(owner_id, device_id, cursor)` table records the `?since=`
value a device sends on every pull, and `ChangesResponse` / `SyncLogResponse` gain a `peerCursors`
list echoing every *other* device's.

⭐ **No new information reaches the relay.** `since` is how pagination works — `getChanges(ownerId,
since)` has always been handed it on every request — and the relay already persists per-device state
of exactly this shape in `hlc_tip`, keyed identically. What is relay-visible is unchanged: device
counts and timing, per A6's existing scope. A cursor is a position in the owner's *own* log and says
nothing about content; it is metadata of the kind already accepted, and House Rule #1 is untouched
because nothing is decrypted to produce it.

⚠ **What does change is retention, and that is the honest cost.** A value the relay saw in passing
is now held at rest, so it appears in backups and in whatever a compromised relay yields. The
marginal exposure is small — the relay already stores a per-device **wall-clock tip**, which is
arguably the more revealing of the two — but it is not zero. Accepted deliberately: the cursor is
what lets the reclamation barrier stop comparing clocks (RH-1), which removes both a skew allowance
and a quiet-realm stall that leaves a realm unable to reclaim storage at all.

⚠ **Recorded monotonically**, both in SQLite (`MAX(...)` upsert) and in the client's
`RealmConvergence`. A client may legitimately send a lower `since` — a re-read, a restarted pull —
and a regression would otherwise read as a peer *un-consuming* the log. Under RH-1 that would be
authority to delete, so it must be impossible rather than unlikely.

*Amendment (sync-retention-horizons.md RH-1b, 2026-09-08): the barrier now consumes the cursor, and
Q1 is answered with an argument rather than a signature.*
⚠ *Corrected 2026-10-28: nothing consumes the cursor any more.* CR-2 B6 deleted the
client's `ReclamationBarrier` and `RealmConvergence` (relay-side content reclamation replaced the
convergence barrier), so the "barrier" this amendment, RH-0's and RH-1a's speak of no longer exists.
The relay still records `device_cursor` from `/sync/log` and still echoes it as `peerCursors`, but no
client reads that field. The unsigned-cursor argument below is therefore moot rather than wrong: an
inflated cursor is authority over nothing. And the retention cost RH-0 accepted is now bounded (F11): an applied `Device` tombstone (and a shared-realm member removal) deletes the revoked device's
`hlc_tip` and `device_cursor` in the same transaction as its registration
(`auth/DeviceRevocation.kt`), and a revoked device's late `/changes` or `/log` cannot re-create them;
account closure erases both (F12).

*Amendment (pre-reset one-way doors, 2026-10-29): the cursor is no longer retained or served.* With
no reader left, RH-0's accepted retention cost bought nothing, so it is withdrawn before the
production reset: `/sync/log` no longer records `since`, the `device_cursor` table is dropped (relay
schema v5, `RelayDatabase.kt`), and `peerCursors` is removed from `ChangesResponse` and
`SyncLogResponse` along with the `PeerCursor` type. The relay still *sees* `since` on every pull —
pagination needs it — but holds it only for the request. What remains at rest per device is the
signed `hlc_tip`, unchanged. The RH-0, RH-1a and RH-1b paragraphs here are history. ⚠ A future
consumer (e.g. `content-plane-cr2-quorumless.md` Q5's relay-measured catch-up) re-adds the table
**with** its reader and re-amends this section; the wire field would then be a new response field,
which after the reset is a `RELAY_PROTOCOL_VERSION` and `SyncService` reshape, not a free append.

⚠ **The cursor is unsigned**, unlike `SignedHlcTip`. It is a request parameter, so an admitted
device can report a cursor higher than it has truly consumed. Lying *downward* only delays its own
realm; lying **upward** clears the barrier early and causes **another** device to delete bytes the
liar still references.

⭐ **No signature is required, because the liar is already inside the trust boundary.** Two facts
close it:

- **A device can only report its own cursor.** The relay records `(ownerId, deviceId)` from the
  *authenticated session*, never from the request body, so device A cannot move device B's cursor.
  The forgeable claim is therefore always "I am further ahead than I am".
- **An admitted device can already destroy the same data far more directly.** It holds the realm
  keys (A4: first-party apps are realm co-owners), so it can delete any file outright, or push a
  tombstone for it. Lying about a cursor to make *another* device drop bytes is a strictly weaker
  and slower path to an outcome already available to it.

⚠ **The revoked-but-not-yet-removed device** is the one actor the doc's §3.2 raised against this,
and it does not survive contact with the mechanism. Revocation **deletes the `Device` row**
(`RevokeDeviceImplementation`), so the device drops out of `admittedDeviceIds` and the barrier stops
waiting on it at all — a cursor it reports, honest or forged, is no longer read by anyone. And the
relay revokes its registration on the same tombstone (T-K-02), so it cannot push one. In the window
*before* revocation propagates it is still an admitted co-owner holding the realm keys, which is
precisely the case above, not a new one.

⇒ Signing the cursor would raise the cost of an attack that a realm member never needs to mount.
The residual is the same one A4 already accepts: **a device admitted to a realm is trusted with that
realm's data.** ⚠ This argument does **not** survive a future in which a realm has members who are
*not* co-owners — a read-only or least-privilege membership would make the cursor a privilege
boundary, and would owe the signature. `shared-realm-membership-grant.md` is where that would first
appear.

⚠ Unchanged and still load-bearing: an **absent** cursor reads as "not caught up", never as
convergence, so nothing is gained by withholding one.
*Amendment (sync-retention-horizons.md RH-1a, 2026-09-07): `/sync/push-tombstone` returns the
sequence it assigns, and `/sync/changes` stops recording a cursor.* Two changes, one of which
**corrects the amendment above**.

⭐ **The returned sequence is not new information.** `relay_seq` already reaches clients: it is what
`nextCursor` carries on every pull, and what RH-0's `peerCursors` echoes. The counter is **global
rather than per-owner**, so the gaps between an owner's own seqs already disclose that other traffic
occurred — a volume side-channel that predates this change and is unaltered by it. What the client
gains is the seq of *its own* push, which it would observe on its next pull regardless. The response
body was the literal string `OK`; the client checks only `status.isSuccess()` and ignores the body,
so this is compatible in both directions. House Rule #1 is untouched: the value is assigned by an
append, not derived from plaintext.

⚠⚠ **The correction matters more than the addition.** RH-0 recorded `?since=` from **both**
`/sync/changes` and `/sync/log` into one row upserted with `MAX(...)`. Those two routes do not carry
the same quantity: `/log` carries `min(blockCursor, tombstoneCursor)` while `/changes` carries the
**block lane's cursor alone**, and the lanes share the relay's counter without sharing its density —
measured on-device, 500 blocks spanned ~56 000 seq against 500 tombstones' 500. `MAX(...)` therefore
stored an **over-estimate** of how far a device had consumed.

⚠⚠ That is unsafe in the one direction that matters. The barrier's question is *"has every peer
consumed past this tombstone?"*, and an over-stated cursor answers **yes early** — authority to
delete relay bytes another device still references. It was inert while nothing consumed the value,
which is why RH-0 shipped it, but RH-1b would have consumed it. `/log` is now the sole recorder,
because it is the only route whose cursor is conservative for that question. A device that pulls
only through the two-lane fallback therefore records no cursor at all, and **absence must be read as
"not caught up", never as "caught up"** — an obligation RH-1b inherits.

⚠ The RH-0 note above that `MAX(...)` makes a regression impossible remains true and remains
necessary; it was simply not *sufficient*, because monotonicity in the wrong quantity is still the
wrong quantity.

**Residual: Low.** No new relay visibility, no key-custody change, no decryption; one new stored
metadata column and one new response field. ⚠ The cursor-source correction moves the *stored* value
downward, i.e. strictly toward the conservative side of the barrier's decision.

**T-CB-09. Browser-origin access to the commerce API (`WEB_APP_ORIGIN`).**
Actors: AD2–AD4 (any web page a customer visits, plus anyone who can POST directly). Assets: A28
(the account/PII store reached through `/commerce/account/*`), and the outbound mail budget.
Invariants: I-CB-1.
Until the apex grew an account surface, every caller of `:commerce-service` was a native HTTP client
— not subject to the same-origin policy — so the service carried **no CORS at all** and needed none.
Serving a browser changes that: `POST /commerce/account/register` is deliberately unauthenticated
(the verified email *is* the sybil gate) and sends real mail, so a permissive policy would let any
page on the internet drive our outbound mail through a visitor's browser, and would expose
`/verify` to cross-site guessing carried on the victim's network position.
Defense: CORS is **off unless `WEB_APP_ORIGIN` is set**, and when set it admits **exactly that one
origin** — never `anyHost()`, never a pattern. That is enforced at startup, not only by
convention: Ktor's `allowHost("*")` *is* `anyHost()`, so `CommerceConfig.validate()` refuses any
`WEB_APP_ORIGIN` that is not one bare lower-case origin (https outside dev mode).
`allowCredentials` stays **false**: the commerce
session token rides in the JSON body, never a cookie, so there is no ambient authority for a
cross-site request to borrow and a stolen `Origin` header alone buys nothing. The rate limiter
(CE-2) is unchanged and still governs both budgets per-IP and per-email, so browser reachability
does not widen the mail-bomb surface beyond what a direct POST already had. Nothing about CORS gates
a *server-side* check — every route keeps its own authentication, and CORS is understood here as
protection for the customer's browser, not for us.
Residual: **Low** — CORS is a browser-enforced control, so it never was and is not now a defence
against a direct attacker (who simply POSTs); the substantive gates remain the rate limiter, the OTP,
and the session. The delta is that a *victim's browser* can no longer be used as the vehicle, and
only for deployments that opt in.

**T-CB-10. Post-checkout redirect as an open redirect.**
Actors: AD2–AD4. Assets: A28 (indirectly — a phished customer mid-purchase). Invariants: none.
The checkout flow hands Stripe a URL to send the customer back to. Accepting that URL **from the
request** would be an open redirect on an unauthenticated route, carrying a customer who has just
paid — an unusually good phishing position.
Defense: the browser return targets are **derived server-side** from `WEB_APP_ORIGIN`
(`WebReturnUrls`), never read from the request. The request carries only a `client` discriminator
(`Native` | `Web`) choosing between two server-held pairs; an unrecognised or absent value means
`Native`, so existing clients are unaffected. A `client=Web` checkout on a deployment with no web
origin configured is **refused before a Stripe session is created**, rather than redirecting a paid
customer to a `tenshu://` link no browser can follow.
Residual: **None beyond the trust already placed in the deployment's own configuration.**

**T-CB-11. Self-service account deletion (`/commerce/account/delete/*`, 2026-10-23).**
Actors: AD2–AD4 (anyone who can POST, or who holds a signed-in device). Assets: A28, A30, and — via
the closure path — the owner's durable content (T-R-09). Invariants: I-CB-1.
Three new things an attacker could reach for: an irreversible delete, an unauthenticated route that
sends mail to any address, and a closure that can now be produced by a user rather than an operator.
Defense:
- **Possession of the inbox is the proof, even with a session.** Both variants (`{sessionToken}` from
  the app, `{email}` from the public web page) require a fresh code mailed to the account's address,
  stored under a **purpose-bound key** (`account-deletion:<email>`), so a sign-in code cannot delete and
  a deletion code cannot sign in or re-bind an owner. A stolen or left-unlocked device is therefore not
  enough to delete. Codes are hashed, single-use, TTL- and attempt-bounded exactly as sign-in codes.
  ⚠⚠ The key spaces are disjoint **by construction**: `normaliseEmail` rejects any `:` and requires a
  strict single RFC 822 address, so no input to `/register` can normalise to `account-deletion:…` (or
  `erased:…`) and overwrite a victim's pending deletion code with a sign-in code.
- **No enumeration oracle.** The `{email}` request answers `202` whatever the address, and every
  `/confirm` refusal is one `401`. Both branches do the same database work (one hashed-code upsert; an
  unknown address writes a fixed decoy key, never a row naming the stranger).
  *Amendment (2026-11-18, `commerce-accounts-and-sessions.md` §9.7):* ⚠⚠ **an address no account uses
  is mailed NOTHING.** The original defense mailed it a "no account uses this address" notice so the
  SMTP round trip could not tell — which made this unauthenticated route a mail cannon at any address,
  and a form-spam bot used it (~500 notices from 2026-11-09, 77% bounced, all charged to the sender
  reputation sign-in codes share). The timing half is now held by a **jittered pause**
  (`jitteredSendPad`, 0.3–1.5 s, the span a real TEM send takes) in place of the SMTP call.
  Residuals, accepted: (a) the pause is a distribution matched by eye, not the SMTP latency itself —
  many samples may separate the two; (b) a `503 send_failed` can only come from the account branch,
  and only while **our** transport is failing, which a caller cannot cause.
- **Mail volume is bounded per source, per inbox and in total.** Both routes spend `/register`'s and
  `/verify`'s budgets (CE-2). The per-email budget keys on the **inbox**
  (`AccountRateLimits.inboxKey`: `+tag` dropped, Gmail dots folded), since Gmail delivers every
  spelling to one mailbox; and `OTP_SEND_GLOBAL_PER_DAY` (default 200) caps all code mail service-wide,
  the only bound on a source rotating IPs *and* addresses. ⚠ That cap is a deliberate availability
  trade: spent, nobody receives a code until the day rolls (**Low** DoS, logged).
  *Amendment (2026-12-09, adversarial review):* ⚠⚠ **one source could spend the whole day alone.** At 20/hour
  per address against 200/day in total, one address emptied the global budget in ten hours, and an IPv6
  subscriber had a fresh per-address budget for every address in its /64. Now the send budgets key on the
  **network** (`clientNetworkKey`: the IPv4 address, or the IPv6 /64), and each source also gets a daily share
  of a tenth of the global budget (`SOURCES_TO_SPEND_THE_DAY`), so emptying the day takes ten networks. Pinned
  by `AccountRateLimitRoutingTest`. ⚠ New residual, a deliberate trade: at the default 200/day, one IPv4 address
  gets 20 codes **a day** (it was 20 an hour), and a campus, office or carrier-grade NAT shares that, for sign-in
  and deletion requests alike. Raise `OTP_SEND_GLOBAL_PER_DAY` if real users hit it. Residual, unchanged: a request with no `Origin` is still not challenged by
  Turnstile, because the native apps cannot run the widget (D16). Until app attestation reaches commerce, that
  path is bounded only by these budgets.
- **A self-made closure cannot delete somebody else's files.** ⚠⚠ The closure sweep now **skips any
  `ownerId` still live-bound to an account that is not closed** (`closedAccountsWithOwners`). Without
  it, erasure opened a real hole: the address no longer finds the erased row, so the same person
  signing in again from the same device creates a *new* account bound to the *same* realm — and the
  erased account's closure record would have told the relay to reclaim the files the new account is
  using. The same guard covers a realm bound to two accounts under two emails (one closing does not
  reclaim what the other still holds). ⚠ Its flip side (**Low**): anyone who knows a realm's
  `ownerId` and can bind an open account to it — sign-up's `/verify` takes the `ownerId` from the
  request — can **hold back** that realm's deletion for as long as their account stays open. It
  delays a deletion, never causes one, and reveals nothing.
- **Erasure is terminal and does not resurrect.** `reopenAccount` is a no-op on an erased row, and the
  Stripe webhook resolves a known **customer** before the address, so a renewal or redelivered event
  for an erased customer is refused rather than creating a fresh account from the email on the event
  (which would re-collect the very address the person asked us to erase).
- **The relay learns nothing new.** Deletion reuses the existing closure record and its two deploy
  flags; content is reclaimed after the grace window **only** when both `ACCOUNT_CLOSURE_RELAY_URL` and
  `ACCOUNT_CLOSURE_RECLAIM` are set — both are, in production, since 2026-10-24. The A30 disclosure the closure record carries is
  unchanged — it happens once, for an account that is ending.
Residual: **Low.** A compromised *inbox* can delete the account — but it can already sign in, and
deletion is the weaker of the two harms to the data (content survives the grace window, during which
signing in again from a device keeps it). Erasure is pseudonymisation of the operational row, not
destruction of it: the processor's records and the statutory rows remain by design (A28 amendment).

**T-CB-12. Store-review sign-in — a static 6-digit code per unpublished review account (2026-10-24).**
Actors: AD2–AD4 (anyone who can POST to the account routes), and the app stores' review staff as
trusted holders of their store's address and code. Assets: A28 (the review accounts — ordinary
accounts on addresses we own), and indirectly the realm a reviewer binds (A30). Invariants: I-CB-1.
New: one review account per store — an **unpublished** address shaped `google-review-<suffix>@tenshu.app`
/ `apple-review-<suffix>@tenshu.app`, configured only in `deploy.env` — each accepts **its own** fixed
6-digit code (six digits because that is what every client's code field accepts) in place of a
mailed one-time code, for `/commerce/account/verify` and `/commerce/account/delete/confirm`
(`commerce-accounts-and-sessions.md` D13 / §9.8). It is a password per account, on the production
auth path, and it stays on (stores re-review live apps) — so the questions are whether it can reach
any other account, and how long a guesser needs.
Defense:
- **Off by default, never half on.** Enabled only when both `REVIEW_SIGNIN_ACCOUNTS` and
  `REVIEW_SIGNIN_HMAC_KEY` are set; `CommerceConfig.validate` refuses to start with one, with an entry
  whose address is not exactly what `normaliseEmail` returns (no wildcard, domain or display-name form
  exists to misconfigure), whose digest is not 64 hex characters (the code pasted in its place), with
  a repeated address or a repeated digest (two stores sharing a code), or a key under 32 characters.
  Refusals name positions, never values.
- ⚠⚠ **Exact membership, per-account codes.** The request address is normalised by the same
  `normaliseEmail` every route uses, then looked up exactly: `+suffix`, a trailing dot, a suffix
  domain, a sub-domain, a homoglyph and a truncated suffix are different strings and are refused
  (tested). Each address is checked only against its own digest, so one store's code never opens the
  other store's account (tested both ways). Every other address never reaches the review check, and
  the check refuses an unlisted address as a second wall.
- **No second way in, and no first way for anyone else.** A listed address is never mailed a code
  and never accepts a mailed one (sign-in or deletion), so its fixed code is its only credential; no
  other address ever accepts a review code.
- ⚠⚠ **A keyed digest on the box, never a code.** The box holds HMAC-SHA256 of each code under a
  box-side secret key, compared with `MessageDigest.isEqual`. A plain or salted SHA-256 would not do:
  six digits are 10⁶ candidates, so anyone holding an unkeyed digest — and a salt is not secret —
  recovers the code in well under a second. Keyed, a digest alone (a log, a pasted config, a
  screenshot) gives nothing. ⚠ The key and the digests sit side by side in `deploy.env`, so whoever
  reads that file can still brute-force the codes offline — but that reader already holds the issuer
  seed (A29) and the database password. The codes and the key are drawn from a CSPRNG on the
  maintainer's Mac and kept in the Keychain; the repository holds placeholders only, and no test or
  doc names a real review address. Nothing logs a code, the key, a digest or an address
  (`ReviewSignInRoutingTest.nothingSecretReachesTheLog`, `LogStatementPiiGuardTest`), and
  `CommerceConfig.toString` redacts them (`CommerceConfigToStringTest`).
- ⚠⚠ **A persisted lockout is the security bound.** 10 wrong codes on one account within a rolling
  24 hours refuse every attempt on it, the right code included (`429`), until the oldest of those
  failures ages out — shared by sign-in and the deletion confirm, on top of the per-email budgets.
  The failure stamps live in the store (`review-signin-failures:<address>`, unreachable by any address
  because `normaliseEmail` rejects `:`), so neither a restart nor an erasure resets them, and a
  correct code does not clear them. Arithmetic, per account and its own code: 10⁶ / 10 a day ≈ 274
  years to try every code; ≈ 3,650 guesses a year ≈ **0.37 % a year**. **And that is for an attacker
  who already knows the address**: the 50-bit random suffix is published nowhere, and the routes give
  no response that tells a review address from any other except the missing SMTP latency on
  `/register` — a membership test that needs the address to aim at.
- **Rotation ends sessions.** A session outlives the code that minted it, so at boot commerce
  compares each account's digest fingerprint (an HMAC of the digest under the key, kept in the
  `review-signin-fingerprints:` row) with the previous boot's and deletes every session of an
  account whose code changed, that is newly listed, or that is no longer configured (a disabled
  feature compares against an empty set). Rotating a code — periodically, or after a suspected
  store-side leak — therefore also signs out whoever used the old one (tested).
- **Same answers as everyone.** `/register` and `/delete/request` answer the ordinary `202` with the
  ordinary body and do the same database work; only the SMTP round trip is missing.
Residual: **Low.** (1) **The stores hold the credentials**: anyone at Google or Apple with access to
the review fields — or a breach of either — can sign in to that store's account, see its plan,
re-bind it to a realm of their own, and delete it; re-binding reaches no other realm's content
(I-CB-1; content is end-to-end encrypted with device-held keys). ⚠ **Nothing stops a review account
from buying**: reviewers must be able to test a purchase, so a plan or subscription can appear on
one, paid through Play Billing or Stripe checkout with whatever payment method the reviewer supplies.
The code enforces nothing about payments; the rotation routine checks the review accounts for
purchases and subscriptions. Rotate periodically and at once after a suspected leak
(`how-to/play-console-answers.md` §14). (2) **Online guessing** at ≈ 0.37 % per account per year,
once the address is known. (3) **Lockout as denial of service** needs the address, so it reduces to
(1); the remedy is clearing the row by hand, which also hands the guesser ten fresh tries. (4) A
reviewer's realm stays bound to the review account until the next sign-in re-binds it; nothing of
ours depends on it.

**T-CB-13. Online guessing of an emailed one-time code (2026-10-24).**
Actors: AD2–AD4 (anyone who knows a customer's address and can POST). Assets: A28 (the account: its
plan, billing actions, deletion), A30 (an `ownerId` re-bind). Invariants: I-CB-1.
A sign-in or deletion code is six digits (10⁶). The attacker requests codes for the victim's address
(each mails the victim) and guesses. ⚠ **Before (until 2026-10-24):** the bounds were the per-code
attempt burn (`OTP_MAX_ATTEMPTS`, 5), the per-email send budget (5 codes an hour) and the per-email
`/verify` budget (20 an hour) — i.e. **~20 guesses an hour, ~480 a day**, each against a fresh
uniform code: 480 / 10⁶ ≈ 0.048 % a day, **≈ 16 % a year** for an attacker patient enough to keep
mail-bombing the victim. **Now** (`commerce-accounts-and-sessions.md` D15 / §9.9):
Defense:
- **A persisted daily cap**: 20 failed code checks per address per rolling 24 hours
  (`OTP_FAILED_PER_EMAIL_PER_DAY`), shared by `/verify` and `/delete/confirm`, kept in the store so a
  restart does not reset it. Over it every attempt is `429`, the right code included, until the
  oldest failure ages out. 20 a day = 7,300 a year: **≈ 0.73 % a year**, and every few guesses still
  cost the attacker a mail to the victim's inbox, which is how a victim notices.
- **No oracle.** Every refusal counts — a wrong, expired or burned code **and no pending code at
  all** — so the cap's 429 says nothing about whether a code was issued, or (on the deletion route)
  whether an account exists (T-CB-11's no-enumeration property). The row is keyed by SHA-256 of the
  address so counting strangers does not store their addresses in the clear; erasure deletes it.
Residual: **Low.** (1) ≈ 0.73 % a year against a targeted account. (2) ⚠ **Denial of service**: anyone
who knows an address can keep its owner from signing in or deleting for a day with 20 wrong guesses,
indefinitely. Accepted: the account guards billing only — the owner's data stays usable and
end-to-end encrypted (D14) — and the alternative is the 16 % a year above. (3) The cap is per
address, not per source: a distributed attacker gets no more guesses, but cannot be told apart from
the victim either.

**T-CB-14. Spending or linking through a shared realm's write credential (2026-11-22).**
Actors: AD2–AD5, a malicious member. Assets: A29, A30. Invariants: I-CB-1, and T-GR-05's unlinkability.
Owner writes into a shared realm need a credential under enforcement (`commerce-billing-plane.md` §10).
It is a commerce-signed `signed-record.v1` whose `ownerId` is the **realm**, drawn from a hidden per-account
total for shared folders (the plan size, at most 500 GiB).
Threats and defenses:
- *A member spends the owner's shared total.* The record syncs only through the owner's **personal** realm (its
  key has no realm namespace), and a device without `OwnedRealmMaster` never requests one.
- *Minting for a realm the caller does not control.* Commerce requires a signature by the realm master
  key, checks `sha256(masterPublicKey) == realmId`, and refuses the caller's own personal id.
- *A stranger freezes a share by binding an account to its id (found live in production, fixed 2026-11-26,
  `shared-realm-lifecycle.md` §13.1).* Commerce also refuses a realm id any account is bound to, so that a phrase thief
  cannot register a personal realm as a share (T-GR-12). Binding is the client's word at sign-in, so anyone who learned
  a share's id could sign up naming it and every renewal answered `403`: the record lapsed and the folder stopped, and a
  returning owner could not clear an SL-7 closure-due row. The refusal now applies only while commerce holds no
  `realm_allowance`, `realm_closure_due` or `released_realm` row for the realm; each exists only because someone proved
  the master key for a shared folder. A personal realm gains nothing: such a row could only have been reserved while no
  account was bound to it, and the relay's account-witness rule still keeps a stop or closure off a personal realm.
- *Replaying a captured proof onto another account.* The signed message carries a hash of the commerce
  session and a ±5 minute timestamp. A realm already paid for by one account answers `409` to another.
- *The relay links an owner to a share.* The record names only the realm. No personal id, account id or
  personal credential is presented on the realm path, so the credential adds no link. ⚠ The relay can
  already infer an owner→share edge from the identical chunk refs a share copies (the accepted A6
  copy-by-ref residual); this does not close that.
- *Free storage by creating realms.* Allowances are reserved atomically against the account's total,
  renewals included, and a lapsed realm record is refused rather than floored to Free. Only a shared
  realm's product can state its own bytes.
Residual: **Medium until blinded tokens ship.** (0) A stranger who learns a new share's id **before its first
reservation** and binds an account to it still blocks that share's first record. ✅ *Narrowed 2026-11-27:* the owner
device reserves as it creates the realm, before the id can reach anyone; only a realm created with no commerce session
(or commerce unreachable) keeps the window, until its first write. (1) A breach of **both** planes now also shows which
shares a person **owns** (A30); I-CB-1 still holds against either plane alone. (2) Anyone holding the
realm master key (A1) can request an allowance, charged to **their own** session, and can take over a
realm whose paying account is closed. *Since SL-7* that takeover, granted, also cancels the realm's pending erasure on
the closure (`realm_closure_due`): it is the owner's way back, and only the master's holder has it. (3) ⚠ **Storage, not confidentiality, and accepted:** shared copies
do not count against the plan, so an account can hold its plan plus its shared total.

**T-CB-15. Erasing someone else's realm by closing an account that names it (2026-11-22).**
Actors: anyone who can sign up, a malicious member, a formerly paired device. Assets: everything the relay
holds for a realm. Commerce takes an account's `ownerId` from the client at sign-in with no proof, and a paired
device or an old client could not give one (a joiner never holds A1). Until this entry a stranger could sign up
naming any realm id, close the account, and the signed closure record erased that realm 30 days later,
permanently, because `erased_realm` then blocks its re-creation. Reproduced for personal and shared realms
(`AccountClosureOwnershipSystemTest`).
Defense: **the relay erases only for an account a still-admitted device of the realm used.** Commerce puts an
opaque `AccountOwnerWitness` (`sha256(domain, accountId, ownerId)`) in each entitlement token and in the closure
record. The relay stores it with the device (`account_witness`) when a device authenticated **as that owner**
presents the token. A closure with no such value from a device still admitted answers `202 not_witnessed` and
deletes nothing.
- *A stranger mints a token naming the realm.* They cannot present it as that realm: it needs a device key
  the relay admitted to it.
- *A shared-realm member presents one.* A member does authenticate as the realm, so **a realm that has ever
  had a member is never erased by a closure on a witness** (`hasMemberHistory`: an admission or a revocation, because a
  revoke racing an admit can clear a live member's admission row). *Since SL-7* only the realm master's proof (below)
  passes over this rule.
- *A paired device is later removed.* Its value stops counting when the device leaves the roster.
- *An attacker's real account vouches for a realm it re-binds to.* The owner is inside the hash, so a value
  earned on one realm means nothing on another.
- *The relay links accounts.* The value is per account **and** per owner, over a random id the relay never
  sees, so it shows neither the account nor that two realms share one. It adds no key and no decrypt path
  (House Rule #1).
- ⭐ *A shared realm (SL-7, 2026-11-26, `shared-realm-lifecycle.md` §7.2/§7.5).* Its evidence is stronger than a
  witness: commerce keeps the realm master's allowance proof it reserved the share on, and a closure record with
  `scope = shared_realm` carries it. The relay erases past grace **only** if that proof names and verifies against the
  realm's **stored** master key for this realm id, and the realm has no account witness (a personal realm, which has a
  master key too, is never erased on a share's evidence). Only then is `hasMemberHistory` passed over. A stranger
  cannot produce the proof and a member holds no master key. Any other `scope` keeps the data, and a relay older than
  SL-7 keeps it too (the record carries no witness). The proof is the session's hash, never the token. ⚠⚠ The
  actionable record lives two sweeps (2 h), and members are only ever shown a separately signed **notice**
  (`shared_realm_notice`, no proof, refused as a closure), since `standing` is unauthenticated: a member replaying the
  actionable record after the owner reclaimed or reopened would otherwise erase the share. Claims are parsed by key, so
  no claim's value can pose as `scope`, `held` or the proof.
- *A stranger's open account (SL-7, residual 2 below).* Commerce mints a **contested** record when an open account
  shares the closed account's `ownerId`, with `heldUntil = closedAt + 30 d` (the ordinary grace, never extended). The relay
  keeps per owner `latest_credential_issued_at`, raised only by a valid credential naming that owner presented by a
  device authenticated as it (never a member device), on a write or on `GET /sync/usage`, and holds the closure while
  that is more than a minute after `closedAt` (commerce issues nothing to a closed account, and both times are commerce's), otherwise until
  `heldUntil`. ⚠⚠ That mint is behind `ACCOUNT_CLOSURE_CONTESTED_MINT`, off by default: a relay without the hold
  ignores the claim and would erase on it.
Residual: **Low for deletion; two retention costs.** (1) ⚠⚠ A closure with no witness **keeps the data**: an
account closed before this shipped, or whose admitted devices never wrote with a new token. This can overrun
the privacy notice's 30 days, so an operator releases reviewed owners one by one
(`ACCOUNT_CLOSURE_RELEASED_OWNERS`, `erasure-request-runbook.md`). (2) ✅ *Closed by SL-7 once its flag is on* (open
until then): a stranger's **open** account naming a realm used to suppress that realm's closure record for as long
as it stayed open. It now holds a personal erasure no longer than the ordinary 30-day grace, and a real owner holds it
by using the app, including from a session-less paired device on a synced record. ⚠ Cost (decision 12.13): an owner
who signs in on a new account but whose devices present no credential issued after the closure within the grace loses
that realm, and a person's own second account no longer keeps a realm whose devices stay idle for those 30 days
(`shared-realm-lifecycle.md` §10.2). (3) A device currently
admitted to a personal realm can still close it: it already holds the realm's keys. (4) *Narrowed by SL-7:* a shared
realm is erased on its owner's closure only when commerce holds its master proof; one whose allowance row never gained
a proof (its account closed before an SL-7 renewal) is still kept for ever.

**T-CB-16. Paying under someone else's email rewrites their account (found and fixed 2026-11-25).**
Actors: anyone who knows an account's email address. Assets: A28's account row (its owner binding, its
Stripe customer), the victim's paid plan on either rail. `/commerce/checkout` took no session from a native
client, so Stripe collected a free-typed email, and the webhook then found the account **by the email on the
event**. A Stripe event is signed, so it says what Stripe holds, but the address Stripe holds is whatever the
payer typed: it names who is paying, never whose account this is. Paying once under a victim's address made
the webhook, on the victim's existing account, revoke their Google Play subscription (before anything was
booked), overwrite their `stripe_customer_id` with the attacker's, and re-bind their live owner to an
attacker-chosen `ownerId`. The victim's sessions then minted for a foreign realm, their portal opened the
attacker's customer, and closing the account cancelled the wrong subscription. No file content was exposed.
Defense, both halves in commerce:
- **Every checkout is bought signed in.** A missing or invalid session is `401`, native and web alike, and
  the session's account id rides to Stripe as metadata on the session **and** the subscription.
- **The webhook grants by what only we could have written** (`resolveGrantAccount`), strongest first: the
  account id in the metadata; else a Stripe customer already attached to an account (subscriptions sold before
  the metadata existed, and an erased account, which no longer answers to its address); else, when **no**
  account has the event's address, a new account, as before. An event that reaches an existing account by
  address alone is refused: nothing is granted, re-bound, attached or stopped. So is an event whose metadata
  names an account that does not exist, one whose customer is attached to a different account, and one whose
  customer belongs to a closed account.
- **Every refusal is decided before anything acts.** The Google stop runs only for an event that is bound to
  an account, names a product, and was refused by none of the rules above; and it takes that account, never
  one looked up by address.
- *The billing portal lets a customer change their email to a victim's.* The renewal still carries the
  customer, which is attached to the attacker's own account, and the address decides nothing.
Pinned by `StripeWebhookRoutingTest` (the five ties), `GooglePlayRoutingTest` (no revoke under another
account's address), `CheckoutRoutingTest` (no session, no Stripe call) and `FakeStripeRailTest` (end to end).
Residual: **Low once deployed with the two steps below; do not skip them.**
(1) ⚠⚠ **A checkout opened on the old build and paid on the new one is paid and not granted.** Its session
carries a pinned email and no account id, so both its events reach the buyer's own account by address alone.
A Stripe Checkout session stays open for 24 hours, so the window is a day, not the deploy. Left alone the
buyer is billed with no plan, the portal answers `no_subscription`, and every renewal is refused the same way.
*At deploy:* expire the open Checkout sessions (Stripe: list sessions with `status=open`, expire each).
*Afterwards:* such an event answers `{"status":"unbound"}`, logs `NOT granted and left resendable` with the
Stripe object id and a short account id, and is **not** recorded as seen. The operator attaches the customer
to the account (`account.stripe_customer_id`) and resends the event from Stripe, which then books it once
(`anUnboundEvent_isNotRecorded_andGrantsWhenResentAfterItsCustomerIsAttached`). The same applies to a
subscription created by hand in the Stripe dashboard for an address that already has an account.
(2) ⚠⚠ **Attachments made before this fix are trusted.** A customer attached to the wrong account while the
hole was open keeps resolving to it on every renewal, with that subscription's `owner_id`. And
`stripe_customer_id` is not unique, so a customer the old code attached to two accounts (after a portal email
change) resolves to an arbitrary one. *Before deploy:* audit for accounts whose Stripe customer's email
differs from the account's, and for a customer id on more than one account; a unique index follows the audit.
(3) The buyer still chooses the `ownerId` their own account is bound to (T-CB-15's witness is what makes that
harmless to others). (4) A session that completed without its payment is turned away before any of
this is asked: see T-CB-17.

**T-CB-17. A checkout that completed without its payment grants a paid tier (found and fixed 2026-11-25).**
Actors: anyone with an account and a bank account number. Assets: A29 (a paid entitlement issued for no money),
the buyer's plan on the Google rail. `createCheckoutSession` names no `payment_method_types`, so the Stripe
dashboard decides which methods Checkout offers. With a delayed one (SEPA Direct Debit) Stripe completes the
session at once, `checkout.session.completed` with `payment_status: unpaid`, and reports the money days later on
`checkout.session.async_payment_succeeded` or `checkout.session.async_payment_failed`. The webhook granted on
every completed session and did not model `payment_status` at all, so a debit that later bounced bought
`ENTITLEMENT_TTL_HOURS` (a week) of the paid tier, as often as it was repeated, and on its way refunded and
revoked whatever Google subscription the account held.
Defense, in the webhook (`isSettledPurchase`):
- **A session event grants only when it says `payment_status: paid`.** Any other value, and a missing one,
  grants nothing, records no withdrawal waiver and does not reach the Google stop. The event is still
  acknowledged, since a refusal would only make Stripe retry it.
- **The gate sits before T-CB-16's account resolution**, so an unpaid session resolves no account at all. It
  is recorded as seen and is never `unbound`: there is no payment yet for an operator to attach. The event
  that later reports the money has its own id, is resolved then, and is the one left resendable if unbound.
- `checkout.session.async_payment_succeeded` is the same session reporting that the money arrived. It passes
  the same gate and grants as the completed one does. It is the only event of a delayed purchase that carries
  the session's own metadata, so it is where that purchase's waiver is written.
- `checkout.session.async_payment_failed` writes nothing. Nothing was granted for the session, and a revocation
  here would take away an earlier, paid period the failed attempt never touched.
- `no_payment_required` means nothing was charged at checkout (a trial, a coupon covering the first invoice).
  Checkout configures neither, so a session of ours never says it, and it does not grant. If either is ever
  set up in the dashboard, Stripe settles the first invoice at zero and `invoice.paid` grants.
- `invoice.paid` is unchanged: it is Stripe settling the invoice, it grants the billing period, and it alone
  writes the statutory invoice.
Pinned by `StripeSubscriptionLifecycleTest` (unpaid, cleared, failed, no status, `no_payment_required`, an async
success that does not say paid, an unpaid session recorded and never `unbound`) and `GooglePlayRoutingTest` (an
unpaid checkout revokes nothing until paid).
Residual: **Low.** (1) ⚠⚠ The webhook endpoint must be **subscribed** to the two async events; that is a
dashboard setting, listed in both deploy how-tos. Without them a delayed purchase is still granted by
`invoice.paid` once it clears, but its withdrawal waiver is never recorded. (2) A debit that cleared can still
be returned weeks later; that is expected to arrive as a lost dispute and take the chargeback path
(`charge.dispute.closed`), which has not been exercised with a debit. (3) ⚠ The fixtures are Stripe's
documented shapes. No session event of a delayed method has been captured from live Stripe. (4) A grant the
old build made for an unpaid session lapses by itself within the TTL; nothing goes back to end it.

**T-CB-18. A single-use redemption code redeemed many times at once (found and fixed 2026-11-25).**
Actors: anyone holding one valid code. Assets: A29 (signed entitlements beyond what the operator issued).
`POST /commerce/entitlement/redeem` read the code, checked `used_count < max_uses`, and only afterwards counted
the use, with an unconditional `UPDATE … SET used_count = used_count + 1`. Requests sent together all passed
the check on the same unused row, and each left with a signed record for its own caller-chosen `ownerId`: one
founder code became as many paid realms as there were parallel requests.
Defense: **the spend is the decision, and it is one step in the store** (`CommerceStore.spendRedemptionUse`).
On Postgres it is a single `UPDATE … WHERE code_hash = ? AND used_count < max_uses AND (expires_at IS NULL OR
expires_at >= ?)`, and the route mints only when a row changed; a concurrent spender waits on the row lock and
is then re-checked against the committed count. The in-memory store does the same inside one atomic map
update. The unconditional increment no longer exists on the interface, so no caller can count a use without
the check. The route's earlier read survives only as a cheap refusal, and a lost race answers the same uniform
`403` as an unknown code. Unchanged: a supplied-but-invalid session is refused **before** the spend, so it
consumes nothing.
Pinned by `RedemptionSpendContract`, one set of assertions run against both stores so they cannot disagree
(`InMemoryCommerceStoreTest`; `PostgresRedemptionSpendTest`, opt-in on `COMMERCE_TEST_DATABASE_URL`), and by
`RedeemRoutingTest`, which makes every parallel request read the code before any of them spends.
Residual: **Low.** (1) *Amended 2026-12-09 (adversarial review):* the route had **no rate limit**, so a
code was exactly as strong as its own entropy. Now a wrong code is charged to the caller's address (an IPv6
caller per /64) against `REDEEM_FAILED_PER_IP_PER_HOUR` (default 10), and past it the route answers `429`
before any lookup. The unit is taken atomically *before* the lookup and refunded for a real code, so a
correct code is never charged and a parallel burst cannot outrun the budget. And a non-dev deployment **refuses to start** with a
`REDEMPTION_CODES` code shorter than 16 characters (`MIN_REDEMPTION_CODE_LENGTH`), naming the entry's
position, never the code. The budget bounds one source; the length floor is what holds against a
distributed guesser. Pinned by `RedeemRoutingTest` and `CommerceConfigTest`. (2) ⚠ Codes are stored as
**unsalted SHA-256**: a database leak lets a low-entropy code be recovered offline and redeemed while it has
uses left. The length floor makes that a brute force of ≥16 characters, but a 16-character *memorable*
code passes it, so the operator still owes long random codes. (3) The use is counted before the record is
minted and the ledger row written; a crash between them loses a use and mints nothing, which fails toward the
operator. (4) A code redeemed without a session binds no account (§2.3, by design), so the `ownerId` stays
caller-chosen.

**T-CB-19. One Stripe payment, two statutory invoices (found and fixed 2026-12-09, adversarial review).**
Actors: Stripe itself, redelivering a webhook while the first delivery is still being processed. Assets: the
statutory invoice ledger (append-only, kept ~10 years; `commerce-accounts-and-sessions.md` §5.2).
The webhook's duplicate check (`stripeEventSeen`) is a plain read, and the event is recorded only once
processing has finished, deliberately: a failed delivery answers `503` so that Stripe retries it. A retry that
arrived during a slow `invoice.paid` therefore passed the check too, and both deliveries appended an invoice.
The append-only trigger then made the second invoice, and its number, permanent.
Defense: **`appendInvoice` is idempotent per Stripe invoice id.** On Postgres it takes a transaction-scoped
advisory lock on the id, then returns the existing row if one exists, **before** `nextval`, so a duplicate burns
no invoice number (credit notes already worked this way). The in-memory store does the same under a lock. Not a
UNIQUE index: a duplicate already in production would fail that migration and keep commerce from starting.
Pinned by `StatutoryInvoiceContract`, run against both stores (`InMemoryCommerceStoreTest`,
`PostgresStatutoryInvoiceTest`): 20 rounds of 16 parallel deliveries each write one row, and every delivery gets
its number. Deleting the advisory lock alone turned it red in every run tried, but a race test is probabilistic,
and the Postgres half runs only where `COMMERCE_TEST_DATABASE_URL` is set (the gate sets it).
Residual: **Low.** (1) An invoice with no Stripe id has nothing to deduplicate on, so it is never merged.
(2) A redelivery gets the first invoice as written: if that one lacked its `payment_ref`, a later delivery that
resolved it cannot add it (the row is append-only).

**T-CB-20. A commerce session that cannot be ended (found and fixed 2026-12-09, adversarial review).**
Actors: whoever holds a session token taken from a lost or compromised device. Assets: the account's billing
surface and its entitlement minting (A29).
There was no way to end a session: no sign-out, and the 30-day TTL slid forward at every refresh, so a token
kept in use lived for ever. And the refresh was an **upsert**: an erasure or closure that deleted the session
between the refresh's read and its write was undone, and the session came back for an account that no longer
had one.
Defense: (1) the refresh is **UPDATE-only** (`CommerceStore.extendSession`), so a deleted session stays
deleted and the refresh answers `401`; (2) a session has an **absolute lifetime** of 180 days from sign-in
(`Session.MAX_LIFETIME_MS`), however often it is refreshed, after which the client signs in again with an
emailed code. It is checked at every gate (`Session.isValid`, and its SQL twin), not only where the refresh caps
the expiry, because a session refreshed before the cap existed can carry an expiry past it; (3) `POST /commerce/account/signout` ends the session, or with `everywhere` (from a live session
only, never an expired one) every session of its account. It always answers `200`, so it reveals nothing about a token the caller does not hold.
Pinned by `SessionLifecycleTest` (which deletes the session between the refresh's read and its write) and
`PostgresSessionExtendTest`.
Control's *Disconnect* now calls the route after dropping the token locally (best effort: offline, the device
is still signed out, and the server's session ends at its TTL).
Residual: **Low.** No UI offers *everywhere* yet, so a lost device's session is ended only by its lifetime, by
an erasure or closure, or by a sign-in code rotation on a review account.

**T-CB-21. Fail-open defaults in commerce (found and fixed 2026-12-09, adversarial review).**
Actors: an operator's typo. Assets: A29 (entitlements beyond what was sold), and every commerce record.
(1) A product id outside the catalogue fell back to the **top tier's** quota when a token or a shared-realm
allowance was minted, so a mistyped redemption-code product or price mapping issued 2 TiB credentials. Now an
unknown id is credentialed at **Free's** quota, the floor the relay applies to a tier it does not know
(`ProductCatalog.credentialQuotaBytes`). The configured top tier keeps its configured quota, and a
`REDEMPTION_CODES`, `STRIPE_PRICE_IDS` or `GOOGLE_PLAY_PRODUCTS` entry naming a product this deployment does
not sell is **refused at startup**, in dev too. (2) `DEV_MODE=false` without `DATABASE_URL` ran on the **in-memory store**, losing every
account, invoice and erasure record at the next restart. Now it refuses to start. Pinned by `CommerceConfigTest`.
Residual: none known.

House Rule #1 audit: the relay's entitlement surface reads **one signed credential** (a token, or a
proof on the separate header) and a configured **public** key — no account data, no commerce callback, no decrypt code
server-side. A29's private
key and A28's PII never cross into the data plane. Invariants I1–I9 are unchanged by this group;
**I1 in particular is independent of the bridge** — an entitlement asserts write-quota, never
decryption capability. The new invariant is **I-CB-1**, whose minimal-variant carve-out (A30) is the
one documented residual, closed by the blinded-token upgrade.

### 8.16 App↔proxy EPC rendezvous

The relay surface ([`ios-proxy-architecture.md`](../proposals/ios-proxy-architecture.md) §5, Phase
3a) that brokers the External Proxy Connection between an iOS app and its proxy: a store-and-forward
mailbox carrying the EPC handshake + sealed `EpcSession` frames (asset A31, surface #14). It opens
the relay to connections from clients that are **not** realm devices, so the group below covers both
the channel's E2E guarantees (which the EPC protocol provides) and the new availability surface.

**T-RDV-01. Relay reads / correlates rendezvous traffic.**
Actors: AD5 (the relay, in the adversary set). Assets: A31; A5/A6 transitively (the operation
traffic the channel carries). Invariants: I1.
The relay sees every sealed frame, the session id, the directional sequence numbers, their timing,
and the proxy's `ownerId` binding on the session.
Defense: frames are opaque `EpcSession` ciphertext (XChaCha20-Poly1305) the relay has no key for;
the session id is a high-entropy HKDF of a seed the relay never sees; confidentiality + integrity
are end-to-end. No decrypt code server-side.
Residual: **Medium** — frame count/size/timing + the owner-binding are metadata, the exposure
already accepted for AD5 under T-T-07 / A6, extended by the per-session traffic dimension. It reveals
*that* an owner runs an EPC channel and its volume, never its content.

**T-RDV-02. Malicious relay MITMs the handshake.**
Actors: AD5. Assets: A31, A1-class data transitively. Invariants: I1.
The relay swaps the `ClientHello`/`ServerHello` ephemeral keys to terminate two channels and sit in
the middle.
Defense: the authenticated key exchange derives a 6-digit **SAS** from the shared secret; a
substituted key yields a divergent SAS on the app vs the proxy screen, which the user compares
before trusting the channel (whitepaper EPC measure 1 — no third party, including the relay,
trusted). Identical posture to device pairing T-P-01.
Residual: **Low** — gated on the user actually comparing the SAS (same consent dependency as
T-P-01 / T-P-05).

**T-RDV-03. Rendezvous flooding / DoS.**
Actors: AD2 (network), AD5, anonymous app-side clients. Assets: A31 (availability).
EPC opens the relay to posts/polls from clients that are **not** realm devices; an attacker floods
the mailbox surface to exhaust storage or starve legitimate sessions.
Defense: a rendezvous *session* can only be provisioned by a realm device under its **device-key
JWT** (binding it to an `ownerId`), with a per-owner open-session cap
([`RelayConfig.maxOpenRendezvousSessionsPerOwner`]); per-direction frame caps, a short (15-minute)
TTL, and rate limiting bound anonymous app-side traffic; session ids are high-entropy so an attacker
cannot target a live session without the out-of-band seed.
Residual: **Medium** — DoS only (never content). Per O2 (resolved 2026-06-16: **no** edge App
Attest, to keep the relay vendor-neutral with no Apple dependency) this is the accepted residual,
mitigated by JWT-gated provisioning + caps + rate-limit. Cheap to drop to Low later (a one-line
edge-attest add) if abuse is observed.

**T-RDV-04. Session-id guessing / capability leak.**
Actors: AD2–AD4 (channel compromise), AD5. Assets: A31.
An attacker who guesses or intercepts a session id can inject/drain frames for that session.
Defense: the id is an HKDF of a high-entropy pairing seed (infeasible to guess); knowledge of the id
is the capability, the accepted `/sync/invite` + `/sync/grant` posture; the short TTL bounds the
window; **injected/drained frames still fail the end-to-end `EpcSession` AEAD + sequence checks**
(T-RDV-05), so a leaked id yields DoS at most, never content or forgery.
Residual: **Low**.

**T-RDV-05. Frame replay / injection / reorder by the relay or an id holder.**
Actors: AD5, AD4. Assets: A31, A5. Invariants: I1, I2.
The relay (or anyone with the id) replays, drops, reorders, or injects frames.
Defense: the `EpcSession` binds a strictly-increasing sequence as AEAD associated data per direction
— replays and reorders are rejected, injected/tampered frames fail authentication, and neither party
holds a key the relay has. Dropping frames is a liveness (not integrity) failure, surfaced as a
transport timeout.
Residual: **Low**.

**T-RDV-06. Cross-session frame splicing.**
Actors: AD5. Assets: A31. Invariants: I1.
The relay moves frames from one EPC session's mailbox into another's.
Defense: each session has its own pairing-seed-derived id and its own directional AEAD keys; a
spliced frame fails the recipient session's AEAD. The relay cannot manufacture a frame that
authenticates under a session it has no key for.
Residual: **Low**.

Invariants I1–I9 unchanged by this group — it *rests on* I1/I2 (the EPC channel provides them
end-to-end) and adds an availability concern (T-RDV-03) bounded by admission control, consistent with
the relay-availability posture already accepted. House Rule #1 audit: every relay-visible field of
the `/sync/epc` surface is routing metadata (the HKDF session id, a direction tag, a sequence number,
a TTL), the proxy's `ownerId` session-binding (already relay-visible via A6), or an opaque sealed
`EpcSession` frame. No decrypt code lands server-side; the pairing seed and the session keys never
reach the relay in any form. The relay is a byte-pipe + addressed queue, transparent to the EPC
payload.

### 8.17 Delegated device admission

Threats introduced by the A33 delegated-admission capability
(`delegated-device-admission-authority.md` §4/§5, surface #16). Admission authority moves from
"A1-holders only" to "any device holding an unrevoked A33 chain"; the group's job is to show this
widens *availability* without widening *unrevocable* compromise. Until P3 lands no client presents
a chain — the relay path is live but dormant, so P2's exposure is the new endpoints themselves.

**T-DA-01. Stolen/compromised device admits a rogue device before revocation.**
Actors: AD1–AD3. Assets: A33; A4/derived keys transitively (the rogue device becomes a realm
device). Invariants: I5.
A thief holding an unlocked (or unwrapped-at-rest) device uses its A33 chain to admit an
attacker-controlled device — the *new* risk delegated admission accepts, since today the same
thief needs an A1-holder device.
Defense: detectable — the admission produces a synced `Device` row (with `admittedByDeviceId`
lineage) every other device renders; revocable — `/sync/admission/revoke` strips the stolen
device's cert, and every chain through it, in one master-signed append (the §5 subtree property
falls out of per-link verification); data access is bounded by the existing removal + Kr-rotation
machinery (GR-7), unchanged. The rogue device's own admissions die with the same revocation.
Residual: **Medium → the window between theft and revocation** — the same shape as the pre-existing
stolen-unlocked-device exposure (§8.4), which already requires removal + rotation. Accepted;
delegated admission does not add an *unrevocable* capability (contrast the rejected sync-raw-A1
Option A, whose theft is game-over).

**T-DA-02. Forged chain admission at the relay.**
Actors: AD2–AD5. Assets: A33 (integrity), A4. Invariants: I5.
An attacker (or the relay itself) presents a fabricated chain — self-signed certs, a chain rooted
at a non-master key, another realm's certs, or a valid chain with a delegation signed by a
different key — to register an attacker device key.
Defense: link-by-link Ed25519 verification to the realm's TOFU-pinned `masterPublicKey`; every
cert is `ownerId`-bound, domain-separated and length-prefixed (`tenshu-admit-cap-v2`). ⚠ "No
cross-protocol signature reuse" is true only since B1 (2026-10-28, sub-amendment above): until then
the untagged new-device delegation, signed by the same A1/A33 keys, could be byte-identical to a cert. The leaf delegation must verify against the *presenting* chain's leaf A33.
The relay verifies but cannot mint (it holds no private key). Depth is capped
(`MAX_ADMIT_DEPTH`), bounding verification cost.
Residual: **Low** — reduces to Ed25519 forgery or a compromised A33 private key (T-DA-01).

**T-DA-03. Revoked admitter keeps admitting (replay of a once-valid chain).**
Actors: AD2–AD3 (holding a revoked device). Assets: A33. Invariants: I5.
A removed device replays its old, formerly-valid chain to admit new devices.
Defense: the relay consults the per-owner revocation ledger on every chain admission; a
master-signed revocation naming the cert's device **and A33 key** kills the cert and every chain
through it (F1′; since F5b the key is required and the old `epoch >= mintedAtEpoch` fallback is gone).
⚠ The `deviceId` half of that match is load-bearing (S2). And since S1 any chain still running through a
device in the F2′ removal ledger is refused regardless of keys (at post and at delivery), which covers a
removed device whose key the revoker never learnt — but not a sleeper already re-rooted to A1 (see the
sub-amendment's residual).
The ledger is durable (SQLite `admission_revocation`, the `member_revocation` posture) — a relay
restart cannot silently un-revoke.
Residual: **Low**, *given an honest relay*; a malicious relay is T-DA-04.

**T-DA-04. Relay drops or withholds revocations (AD5 re-admits a revoked device).**
Actors: AD5. Assets: A33. Invariants: I5.
The compromised relay ignores the revocation ledger and admits through a revoked chain.
Defense: none at the relay boundary — AD5 controls its own enforcement, exactly as it controls
`KnownDevicesStore` registration today (the pre-existing §8.3 posture: relay-side gating is
defence-in-depth, not the trust root). The *data-plane* backstop is client-side and unchanged:
peers reject blocks from devices whose admission epoch predates the realm epoch (T-K-02), and a
removed member's data access dies with Kr rotation regardless of what the relay admits.
Residual: **Medium, accepted** — consistent with the existing relay-trust posture: AD5 can grief
device *registration*, but registration alone conveys no plaintext (I1) and no valid data-plane
standing post-rotation.

**T-DA-05. Griefing the revocation ledger / the unauthenticated revoke endpoint.**
Actors: AD2–AD5. Assets: A33 (availability). Invariants: I5 (availability of revocation).
An attacker floods `/sync/admission/revoke` with garbage, or tries to strip a *legitimate*
device's admission authority.
Defense: a revocation enters the ledger only if its signature verifies against the realm's
master key — an unsigned/mis-signed post is rejected before storage, so stripping an admitter
requires A1 (which could rotate the whole realm anyway). Flooding with *valid* revocations
requires A1 for that realm (self-harm only); flooding with invalid ones is bounded CPU + a 401,
the same profile as every other signature-gated endpoint.
Residual: **Low**.

**T-DA-06. Forged admission-key announcement (P4 migration path).**
Actors: AD2–AD3 holding any realm device; AD5 cannot (rows are realm-encrypted). Assets: A33
(attribution), the revocation lineage. Invariants: I5.
A realm device writes an `AdmissionKeyAnnouncement` binding *its* A33 public key to *another*
device's `deviceId`. If the owner minted for it blindly, the attacker would hold a cert under a
different device's identity — surviving a targeted revocation of its own deviceId and polluting
the §5 lineage.
Defense: the announcement is signed by the claimed device's **A4** signing key over a
domain-separated, length-prefixed message (`tenshu-admit-announce-v2`), and the A1-holder verifies it against the
`Device` row's registered public key before minting. A mis-signed announcement is ignored. The
forger is by definition already a realm device (the rows are realm-key-encrypted), so it gains no
*admission* power it lacks — only mis-attribution, which the signature check removes.
Residual: **Low** — reduces to A4 compromise of the impersonated device, which is the existing
stolen-device posture (§8.4).

**T-DA-07. A member device outruns its own removal by re-admitting itself.** *(2026-11-25)*
Actors: AD1–AD3 holding an admitted, non-master device (T-DA-01's stolen device, or the rogue it
admitted). Assets: A33 (as a lever), A4. Invariants: I5.
A removal is stale when authored before the device's admission stamp (T-K-02), and a delegated
admission writes that stamp. The device posts an admission naming itself — or an accomplice device
posts one naming it — with a stamp of "now", over and over; each removal authored before the latest
refresh is refused, and the remover's client does not resend. I5 (a compromised device can be evicted)
fails for exactly the device eviction is for.
Defense: T-K-02 *Amended 2026-11-25*. A self-admission is refused at post; a delegated admission of an
already-registered device neither orders a removal while queued nor moves the stamp when delivered;
an undeliverable queued admission orders nothing. A1-signed admissions are exempt (T-K-04). Both
pairing routes, pinned per guard by `DelegatedAdmissionStampRefreshTest`.
Residual: **Low**. A hostile member can still queue admissions of a device the relay does *not* hold
and so make that id's removal read as stale until the admission expires or its approver is removed —
but such a device has no access to cut, and guard 4 ends it the moment the approver goes. ⚠ The
member-admit route refreshes stamps too and is deliberately left so: a per-device removal is not a
boundary there (T-K-02, same amendment).

Invariants I1–I9 unchanged by this group. I5 (compromised devices can be evicted) is *extended*,
not weakened: eviction now also strips minting authority, and the thing being minted was always
detectable, synced state. House Rule #1 audit: every relay-visible field of surface #16 is an
opaque id, an epoch, a public key, or a master-/A33-signed token the relay verifies but cannot
mint; the A33 *private* key rides only inside the ECDH-encrypted pairing blob the relay forwards
unread. No decrypt code lands server-side.

**Sub-amendment (2026-11-11, `admission-revocation-names-the-capability.md` §7j):** the relay no
longer refuses an admission because an *ancestor* link of the approver's chain was removed (S1's
ancestor rule). It refuses a removed *new* device (F2′), a removed or key-revoked *approver*, and a
malformed or unrooted chain. ⚠⚠ **The approver is bound to the poster:** an A33 chain's `chain[0]`
must be the device the route authenticated (the JWT `sub` on `/pairing/response`; on `/offer-response`
the `responderDeviceId` whose registered A4 key verified `hostSignature`) and must be registered at
the relay — at post time, and still registered at delivery. Without that binding, a removed but
never key-revoked device could forge a leaf under any realm JWT and admit it through itself as an
ancestor (§7j.9). Rationale: the threat is a **silent rejoin** of a removed identity. ⚠ The SAS is a
client ceremony the relay cannot verify; what the relay enforces is that only a current,
authenticated member presents a chain **whose leaf names it** (the leaf's *id* is bound; its A33 *key* is not pinned) — so **any current member device can admit**
(as before §7j). **Residual (accepted, Low):** a "sleeper" a thief admitted through a since-removed
device keeps membership, and can admit, until the user removes it by id; mitigated by the removal
flow listing the removed device's admittees with a per-device keep/remove choice — an **advisory**
list, since the admitter field is self-written (unplaceable rows are counted). Silent rejoin of a
removed identity stays impossible (F2′). **Residual (accepted, Low–Med, 2026-11-11):** because the leaf's key is not pinned, a current member M that also holds a removed device D's A33 *private* key (D never key-revoked — e.g. D blanked its key, or the realm has no A1) can mint a fresh cert for its own id under D and so regain an admission capability the user stripped from M by key (Q3). It needs a thief holding both devices and the user keeping M; in a realm without A1 it adds no reach (M can admit with its own cert anyway). Follow-up: pin a device's A33 key at its first presented chain (updated on a P4 re-root). ⚠⚠ **This residual is SUPERSEDED by the §7j.10 sub-amendment below** — kept as history. On the offer route, `hostSignature` covers `status‖hash‖publicKeyA‖payload` but not the admission fields — exploiting that needs an approved signature for an unused hash before the responder's own post, i.e. being the responder (Low).

**Sub-amendment §7j.10 (2026-11-11, maintainer decision — `admission-revocation-names-the-capability.md`
§7j.10): a device is a member (it can admit) or removed (it can do nothing).** Removing a device revokes
only **its own** A33 key(s); the devices it admitted are untouched unless the user unticks them in the
removal dialog, which removes each fully (tombstone, F2′, own key). Q3's conservative subtree strip is
retired. The relay checks the revocation list for the **approver** (`chain[0]`) only — never an
ancestor — at post and at delivery, the same scope as the removal ledger; for the approver the check is
**id-scoped**, any key (§7j.10.2). Unchanged: F2′ on the new
device; the approver bound to the authenticated, currently registered poster (§7j.9), not removed, its
own key not revoked; chain signatures rooted in A1. No wire change, no `RELAY_PROTOCOL_VERSION` bump;
needs a relay redeploy. **The Low–Med residual above disappears:** no member is stripped by key, so a
member holding a removed device's private A33 key has nothing to regain. **Residual (re-examined,
Low):** that key still signs certs, but any chain the relay accepts must name, as `chain[0]`, a current
registered member the poster authenticated as — so its holder gains nothing a member device does not
already have, and a removed device fails the binding whatever it signs with. **Removal window:** the
remover strips the removed device D's own key at once; the tombstone that unregisters D lands on the
next push (possibly long — offline remover, 507/402 latch, rate limit). Own-key revocation stops D as
an approver **immediately**, because the relay's approver refusal is **id-scoped**: any master-signed
revocation naming D's id refuses a chain whose approver is D, whatever key D presents, and a chain that
names a device id twice is refused too (§7j.10.1/§7j.10.2). Without that D could re-key itself in the
window — `[D(K′), D(K_D), …]` under its own revoked key, or a depth-1 `[D(K′)]` that a *second* A1
holder which has not applied D's tombstone mints by P4 for an announced K′ (that holder cannot know
locally: revocations live only in the relay ledger) — and admit a sleeper that outlives D. Removal
completes when the tombstone unregisters D. Inside the window D can present an acceptable chain only
as *another* device, i.e. with a second stolen device whose JWT it can use (Low). **Legacy:** revocations a pre-§7j.10
removal minted for kept admittees still refuse those devices as approvers (own-key rule), with the
"remove it and pair it again" remedy — which works only with a new identity (*Start fresh*), since
F2′ bars the removed id; such a device cannot re-key itself, nor be re-minted by P4 (§7j.10.2). Not migrated (production holds
test data). Invariants I1–I9
unchanged; I5 (eviction) is unaffected — eviction is still removal, which still strips the evicted
device's own capability.

### 8.18 Offline map-region delivery

Threats from the proxy fetching + verifying offline basemap region bundles
(`maps-region-delivery.md` §5). The bundles are public ODbL open data — no user secret rides this
path — so the concern is not confidentiality but (a) a coarse **location-interest** signal at infra
and (b) the integrity of what the proxy renders. Map apps stay `INTERNET`-stripped (D6): only the
**proxy** gains this egress (`tiles.service.tenshu.app`); the map app receives verified bytes over
IPC. As-built note: the proxy DI is wired (`MapRegionProxyComponents`) but the pinned manifest key
is a placeholder, so no live fetch happens until Phase 1 publishes a signed catalog.

**Streaming default (D10).** The delivery default flipped from whole-region download to
**streaming**: the proxy range-fetches tiles **on demand** and caches them, and whole-region
prefetch becomes the "make available offline" opt-in. This changes the infra signal from "some
client fetched region X once" to a finer **viewport pattern** (T-MR-03) and relaxes the per-tile
integrity guarantee (T-MR-04) — the honest cost the reframe accepts. As-built: the proxy-side
streaming range source has landed (`StreamingRegionSource` + `HttpRegionRangeFetcher` + the
`streamRegionRange` op, serving installed-first else a cached CDN `Range` fetch, with a low-zoom
prefetch); the **app-side `ProxyFileDescriptor` MapLibre reads through is a follow-up spike**, so no
per-viewport egress actually fires yet. Both properties below still hold: the **relay** stays
uninvolved and the map app stays `INTERNET`-stripped (the egress is the proxy's, D6/R1).

**T-MR-01. Region-interest signal at the tile host / CDN.**
Actors: the tile-host operator / a network observer. Assets: a new coarse location-interest signal
(**not** A1–A4 — no synced user data). Invariants: House Rule #1 is untouched — the **relay** is
entirely uninvolved (tiles never ride sync); this is a *separate* infra egress.
The tile host observes "some client fetched region X at time T", and (pre-blinding) commerce
observes "a subscriber asked for a tiles voucher" — never which region.
Defense: ownerless `aud=tiles` vouchers (§4 D4) so the gateway can't bind fetch→account; no durable
voucher-id logs; blinded issuance as the target state. **Residual (accepted, documented):** a
subpoena to *both* planes, or IP-level correlation, can re-link — the same posture as
`commerce-billing-plane.md` §7.

**T-MR-02. Tampered catalog / bundle from a compromised CDN.**
Actors: a compromised bucket/CDN. Assets: integrity of the rendered basemap (a MapLibre parsing
surface, not just wrong maps). Invariants: R4.
Defense: the catalog is Ed25519-signed with a pinned **release-key trust anchor** (a *new* trust
anchor, handled under the release-key regime); the proxy verifies the detached signature
(`RegionCatalogVerifier`, the same `Ed25519Backend::verify` the platform uses everywhere) before
parsing, then sha256-gates each downloaded bundle against the signed manifest
(`DefaultRegionDownloader`). A compromised CDN cannot serve tampered tiles that verify.
**Residual:** compromise of the signing key ⇒ attacker bundles accepted; mitigated by the
release-key handling + client key-pinning.

**T-MR-03. Streamed viewport pattern at the tile host (D10, new).**
Actors: the tile-host operator / a network observer. Assets: a **finer** coarse location signal than
T-MR-01 — by IP over time, *which tiles* (hence roughly *where in a region*) the proxy fetches while
the user pans, the exact signal the original whole-region-only default avoided. Invariants: still
**not** A1–A4 (no synced user data) and the relay is still entirely uninvolved — the observer is a
public, zero-user-data CDN plane (D6/R2), never the sync relay, and the egress is the proxy's, never
the map app's (R1). Defense (D10): **low-zoom prefetch** coarsens precision (the populated low-zoom
band is fetched up front, so only high-zoom detail streams); **caching** (`StreamingRegionCache`)
means re-views make no request and a streamed user accrues a partial offline cache; **offline mode**
("make available offline") is the zero-per-viewport-egress escape hatch. **Residual (accepted,
stated):** IP-level correlation of the viewport stream — out of scope, the same posture as
`commerce-billing-plane.md` §7. This is the surface the streaming phase accepts in reversing the
D1 anti-decision.
**Web (2026-10-28, `maps-region-delivery.md` §Web scope W.1):** a browser device streams the same
way, its **apex runtime** fetching from the tile host directly; the R2 bucket's CORS rule admits only
the apex origins (`https://tenshu.app`, `https://tenshu.xyz`), never an app origin. The observer is
unchanged — the CDN, by the device's own IP — and so is the relay's absence. **Delta:** each request
carries `Origin: https://tenshu.app`, so the CDN can tell a web reader from a native one. Requests
send no cookies and no referrer. The web has **no** low-zoom prefetch, only a 16 MiB in-memory cache,
and no offline mode, so a web viewer's stream is finer than a native one's (§Web scope W.3/W.5).

**T-MR-04. Streamed tiles are not sha-verified (D10 integrity delta, new).**
Actors: a tampering CDN/origin. Assets: integrity of a rendered tile in **streamed** mode. Invariants:
R4 holds for **offline** downloads (the signed catalog's per-region sha256 verifies the *complete*
bundle) but **cannot** cover an individual streamed range — PMTiles has no per-tile hashes, and these
tiles are public plaintext (not AEAD-sealed like Drive chunks). Defense: streamed integrity rests on
**TLS** + the **signed catalog pinning which object** is ranged into (`StreamingRegionSource` resolves
the path only from the verified catalog). **Residual:** a tampering CDN can serve a wrong
(MapLibre-parsed) tile while streaming; **offline users keep the full-file guarantee.** Accepted for
public, render-only data; stated.

**T-MR-05. Elected MapKit rendering discloses viewing behaviour to Apple (iOS and macOS).**
Actors: Apple as the tile host; a network observer. Assets: **A35** — but the *viewing* projection of
it (which place, trip or workout was opened, and when), not the captured trace. Invariants: House
Rule #1 is untouched — the relay is entirely uninvolved and no coordinate rides sync under either
renderer; `Place`/`Moment` custody and sealing are unchanged.
Unlike T-MR-01/T-MR-03 the observer here is **not our own zero-user-data plane** but a third party
we cannot audit, and the egress is the **app's own**, not the proxy's — an elected iOS app talks to
Apple directly, and on macOS the app's `map-snapshot-helper` child process does for an inline hero
and an in-process `MKMapView`, through the OS `geod` service, for a full-screen route (the
`INTERNET`-stripped posture is an Android manifest property with no Apple-platform analogue, R1).
Defense: it happens **only by election** — off by default, revocable at any time, re-read at every
hero construction so revoking takes effect on the next screen, and an open full-screen map is torn
down at once; scoped to **one app** (D9), so it never silently spreads across the first-party set;
scoped to the **three detail heroes and the full-screen route they open** (D6, amended 2026-11-23),
so it is not the region picker and not an Explore surface. ⚠ A full-screen route is a wider
disclosure than a hero: each pan or zoom asks Apple for the area moved to. ⚠ On macOS the gate is on
**creating the view**, because `MapKit.framework` can already be in the process for unrelated
reasons. It is disclosed in the
consent copy in the terms above — *which* place, trip or workout, and *when* — rather than as a
generic "Apple sees your location", which would overstate it (Location Services may already, and
A35 already records that `CLGeocoder` is server-backed: "Native ≠ private").
**Residual (accepted, documented): an elected device's map-viewing behaviour is observable by Apple,
and we cannot verify their handling of it.** Apple's stated MapKit posture — fuzzed location for map
service calls, rotating identifiers, no Apple-ID association — is genuine engineering but is exactly
the kind of claim the zero-trust posture declines to rely on. Unlike our own tile plane this residual
has **no offline reduction**: holding a region changes nothing for an elected user. That sentence is
the cost of the feature and is stated rather than softened.
⚠ Nothing here is default behaviour: a user who never opens Settings is unaffected in look and in
egress (`ios-apple-maps-option.md` D1).

**No new relay exposure.** The relay is uninvolved; A1–A4/A9 untouched. The only new infra egress is
the proxy → `tiles.service.tenshu.app` (a single whole-region GET for offline, a stream of `Range`
GETs for the D10 default) — never the map app's, **except** under an explicit MapKit election
(T-MR-05), which is the one path on which a map app talks to a tile host itself. All three `:ui-map` consumer apps (Maps, Timeline,
Fit) strip `INTERNET` at the manifest boundary; the Ph7b `INTERNET`-stripped render check (folded into
`scripts/android-smoke.sh`) is the standing regression proving map apps gain no egress.

### 8.19 Smart-home device actuation (HD-1)

The `:home-device-service` spine (`home-device-service.md` HD-D1/HD-D7): a hub consumes
realm-synced `DeviceCommand` rows and drives physical actuators through its `DeviceBridge`.
Surface #17. The command channel itself is ordinary realm-key-sealed sync — the relay stores
ciphertext blocks and never learns that a row is a command (House Rule #1 intact, no relay
change) — so the threats live entirely at the hub-side **executor**. HD-1's bridge is
simulated (no radio); the RF ingest threats (untrusted Zigbee airspace, permit-join
admission, the zigbee2mqtt network key at rest) are **deferred to HD-2** with the first real
bridge, per HD-D7.

**T-HD-01. Stale sync-backlog replay actuates the home.**
Actors: none required — ordinary sync-recovery behaviour is the hazard. Assets: physical
devices (and the household's sleep).
A hub restored from an old snapshot, rejoining after an outage, or receiving a delayed block
stream re-ingests historical `DeviceCommand` rows. Executing them would replay hours of light
toggles at whatever time the backlog happens to drain — physical effects long after any
gesture.
Defense: the **2-minute staleness window** (`DeviceCommand.STALE_WINDOW_MS`, HD-D7 —
deliberately much tighter than hub management's 15 min because the consequence is physical
actuation, not a restart). The window is part of the service contract, pinned by
`DeviceCommandSerializationTest.deviceCommand_stalenessWindowIsTwoMinutes` and the boundary
table in `DeviceCommandGateTest`; the end-to-end never-actuates path is pinned by
`HomeDeviceSystemTest.staleCommand_neverActuates`. Residual: an issuer clock skewed > 2 min
makes fresh commands stale (fail-safe direction — nothing actuates); a *hub* clock skewed
backwards widens the window by the skew — bounded by NTP on the node, accepted (§10).
Severity: Low after mitigation.

**T-HD-02. Command re-delivery double-actuates.**
Actors: none required (sync re-delivery is normal); AD1 can also replay ciphertext blocks.
Assets: physical devices.
The same `DeviceCommand` row is delivered more than once (re-sync, relay replay, hub
restart mid-stream). A `toggle` executed twice is a *different end state*, not a harmless
repeat — idempotence-by-row-key alone is not enough once the process restarts.
Defense: rows are keyed by the caller-minted `commandId` (a re-synced row is the *same*
command), and the hub persists consumed ids in a durable append-only journal
(`ConsumedCommandJournal`, `consumed-device-commands.log`) written **before** execution —
at-MOST-once by construction: a crash between journal and radio loses the command (the
issuer re-issues off the stale state row), never doubles it. Pinned by
`DeviceCommandGateTest.journalMakesRedeliveryANoOp_acrossReloads` and the re-delivery leg of
`HomeDeviceSystemTest`. An AD1-replayed ciphertext block is additionally inert: same row key,
already journaled. Severity: Low after mitigation.

**T-HD-03. A compromised realm device runs the home.**
Actors: AD4 (stolen/compromised paired device). Assets: physical devices, occupancy signals.
Any paired realm device can author commands for every bridged device and read every state
row (occupancy-adjacent data: lights, temperature, motion-shaped sensor readings).
Posture: **accepted — no new authority class** (HD-D7). Realm devices are already fully
trusted peers (the H4 posture note: they can restart the hub, wipe files, read everything);
device revocation (§8.5) is the recovery path, and the 2-minute window means a revoked
device's queued commands die quickly. What HD-1 changes is the *consequence* of that
existing trust (physical effects), recorded here so later slices (per-app/per-device
capability scoping, child-device roles) have the baseline. Severity: Medium, accepted for
v1 (unchanged trust model).

### 8.20 Smart-home radio ingest and admission (HD-2, zigbee2mqtt)

HD-2 gives the hub a **real radio** through a zigbee2mqtt sidecar (`home-device-service.md`
HD-D3), which is the half HD-D7 deferred: until now every bridged device was one we invented.
Surface **#17b**. Nothing here touches the relay (it still sees only ciphertext blocks — House
Rule #1 — and the sidecar is reached over *loopback*, so no new network surface exists at all);
what is new is that **bytes from the neighbourhood's airspace now become realm rows**, and that
the hub can open the household's radio to strangers.

**T-HD-04. Air-sourced device metadata becomes hostile realm content.**
Actors: AD1–AD2 exercising **radio proximity** (a neighbour, a passer-by, a device that was
compromised before it was bought). Assets: every app's rendering surface; the realm's rows.
A Zigbee device announces its own `friendly_name`, vendor, model and attribute set. Those
strings arrive unauthenticated, are attacker-chosen, and — before this slice — would have
flowed straight into a `HomeDevice` row that every Tenshu app on every device renders.
A 4 KB name, embedded newlines, terminal escapes, zero-width characters or a name chosen to
impersonate another row are all trivially available to whoever holds the device during a
pairing window.
Defense: `Zigbee2Mqtt.sanitiseText` at the ingest boundary — control characters (Cc/Cf, plus
the BOM and zero-width space) replaced by spaces rather than *dropped* (so `a\nb` cannot
become `ab` and forge a different legible word), whitespace collapsed, length capped at 64
characters per field; unmapped attributes bounded to 16 keys and 512 characters before
entering the `extras` slot; the ingested inventory itself capped at 512 devices. The IEEE
address, not the name, is the row key, so a name collision cannot merge or hijack another
device's row. Pinned by
`Zigbee2MqttMappingTest.anAdversarialDeviceNameIsBoundedBeforeItCanBecomeARow` /
`sanitisationCollapsesRatherThanConcatenates` / `stateExtrasAreBoundedInCountAndSize`.
Residual: a *legible* impersonating name ("Front door lock") is still possible and is not
something sanitisation can decide; the user renames it (the name field is user-editable, and
a rename survives every re-announce). Rendering surfaces must keep treating these strings as
text, never as markup. Severity: Low after mitigation.

**T-HD-05. An open radio admits the neighbourhood.**
Actors: AD1–AD2 within radio range. Assets: the Zigbee network, and through it physical devices.
Zigbee joining is unauthenticated by design: while the coordinator permits joining, anything in
range can join, and a joined device is thereafter a device the household drives (and, in v1, a
row every realm device sees). A permanently-open network is the smart-home equivalent of an
open Wi-Fi AP with no password.
Defense: permit-join is **explicit, time-bounded and off by default at every layer**.
`permit_join: false` is pinned in the shipped z2m configuration; opening it requires a
`DeviceCommand(verb = permitJoin)` authored by a realm device; the hub clamps the window to
`DeviceCommand.PERMIT_JOIN_MAX_SECONDS` (5 min) regardless of what was asked, and an
unparseable argument closes rather than opens. Crucially the request rides the *ordinary*
command channel, so it inherits both HD-1 mechanisms: the durable consumed journal (a
permit-join executes at most once) and the **2-minute staleness window** — a replayed
"open the network" from a sync backlog is inert, which is the sharp case, since a silently
re-opened radio is a standing invitation rather than a one-off wrong light. Pinned by
`Zigbee2MqttBridgeTest.permitJoinIsClampedAndPublishedAsATimeBoundedRequest` and
`Zigbee2MqttSystemTest.stalePermitJoinNeverOpensTheRadio` (a stale request reaches neither the
radio nor the journal). Residual: within a legitimately-open window, admission is
first-come-first-served — Zigbee's own model, not something the hub can fix; the window is
short and user-initiated. Severity: Low after mitigation.

**T-HD-06. The Zigbee network key at rest.**
Actors: AD1–AD2 with physical access to the node or its disk. Assets: the Zigbee network key.
zigbee2mqtt stores the network key in plaintext in its data dir (`data/configuration.yaml`).
Whoever reads it can join the household's Zigbee network from within radio range.
Defense: **same at-rest class as the H3 replica, same answer** — the z2m data dir belongs on
the LUKS volume (`hub-pi-deploy.md` §6/§7.3), plus POSIX ownership by a dedicated
`zigbee2mqtt` user and a `ProtectSystem`/`ReadWritePaths`-confined unit. The key is
`GENERATE`d per install and never committed. Residual: on a node without LUKS the key is
readable by anyone who takes the disk — identical to the hub's own `wrap.key` exposure
(T-C-17's hub notes), and accepted on the same terms. Severity: Medium without LUKS, Low with.

**T-HD-07. The local MQTT broker as a trust surface.**
Actors: AD2 (already on the home network), or any local process on the node. Assets: physical devices,
occupancy-adjacent telemetry.
mosquitto speaks plaintext MQTT with no authentication in the shipped configuration, and
anything that can reach it can publish `zigbee2mqtt/<device>/set` (switch everything) and
subscribe to every state topic (watch the household).
Defense: the broker **binds to 127.0.0.1 only** (`servers/hub/deploy/mosquitto-tenshu.conf`, verified
with `ss -ltnp` in the how-to), so its reachability set is "processes on this node", which is
the same trust boundary the hub's own data dir already sits inside; persistence is off, so the
broker writes nothing about the household to disk. This also keeps the hub's posture intact —
it is an MQTT *client*, outbound-only, and adds no listener (the §11 no-listener decision).
The hub supports `TENSHU_MQTT_USERNAME`/`TENSHU_MQTT_PASSWORD` (environment, never argv, since
`/proc/<pid>/cmdline` is world-readable) for the day a LAN listener becomes genuinely
necessary; the how-to states that credentials are then the minimum and TLS the real answer.
Residual: a local root already owns the node. Severity: Low as deployed; Medium if an operator
exposes the broker to the LAN — called out explicitly in the config file and the how-to.

### 8.22 Household presence as realm data (RE-4)

The routines engine's `Presence` condition ("only when nobody's home") reads a new synced
`PresenceState` row — one per **location-capable device**, carrying `inside` / `outside` /
`unknown` plus a freshness stamp. Surface #18. Authored by the device itself off its own
geofence plumbing; ordinary realm-key-sealed sync carries it, so the relay stores ciphertext
and never learns that a row describes a person's whereabouts (House Rule #1 intact, no relay
change).

**T-RE-04. Household location becomes realm data without its own consent step.**
Actors: none required — the hazard is the feature arriving silently. Assets: a new coarse
location signal about household members. Invariants: I1, I2 (metadata minimisation).
Per-device inside/outside is genuinely new for a household that has never enabled Timeline
capture, and a user who writes an automation has not thereby agreed to publish their comings
and goings to every device in the realm. Defense: the row is **deliberately coarse** — it
carries the boolean and nothing else, never coordinates and never a place name, because a
routine only ever needs the boolean and a synced trail of positions would be a far larger
disclosure for no additional capability. ⚠ **Owed before the writer ships:** presence
reporting needs its own opt-in surface, separate from creating a routine, and the automation
editor's copy must state what the condition actually means (see T-RE-05). Residual: within a
realm every device can read every other device's presence — the realm is a single trust
domain by construction (peers are fully trusted), and per-device read scoping would need the
granular capability track. Severity: Low inside the realm; the consent gap is the real item.

**T-RE-05. A fail-open presence verdict actuates the home at the wrong moment.**
Actors: none required — a flat battery is enough. Assets: physical actuation (surface #17).
The naive implementation reads "no signal" as "not home", so "arm the alarm when nobody's
home" fires while someone is asleep upstairs with a dead phone. Defense: `PresenceResolver`
**fails closed** — any contributing device that is `unknown`, or whose row is older than
`PresenceState.STALE_WINDOW_MS`, makes the whole verdict `Unknown`, and an `Unknown`
condition **skips** the routine and records why. No contributors at all is likewise
`Unknown`, not "nobody home": a household that never enabled location has not told us the
house is empty. Hubs and revoked devices are excluded from the verdict (an always-on box in
the hall is definitionally home; a revoked phone's last known position must not keep deciding
the house). ⚠ Residual, and it belongs in the UI copy rather than being hidden: a device
with location turned off never contributes at all, so the condition means *"none of the
devices you have given location to is home"* — which is also the honest reading of a realm
that is one user's devices. Severity: Low with the fail-closed rule; High without it.

### 8.21 Schema epoch fencing (E2d)

**T-SE-01. App-inventory disclosure via a relay-visible schema version vector.**
Actors: AD1 (an honest-but-curious or breached relay operator). Assets: A37 (the realm schema epoch
vector). Invariants: I1, I2 (metadata minimisation).
The compatibility mechanism that stops a lagging device from garbling blocks it cannot parse
(`core-schema-evolution.md` §7.3) needs a realm-level record of "highest schema version emitted per
service". The naive placement is the one the platform used for its coarse 426 gate before E2e: a
plaintext field on `/sync/realm`. Done per service, that would hand the relay an **app inventory** —
a Fit entry marks a fitness-app user, a Timeline entry a location-tracking user, a Mia entry an
assistant user — which is a materially new metadata capability, and one the relay has no need for:
under House Rule #1 it cannot act on a payload schema it never decrypts.
Defense: **the epoch vector is E2E** — `RealmSchemaEpoch` is an ordinary `Syncable` row carried in an
encrypted `SyncBlock`, so the fence is evaluated **client-side** by devices that hold the realm keys,
and the relay stores opaque bytes (§7.1). The relay keeps exactly one plaintext compatibility number,
and E2e re-keyed it onto `RELAY_PROTOCOL_VERSION` — the relay's *own* wire contract (envelope, routes)
— so payload schema versions have left the relay entirely rather than being demoted (§7.5, as built
§7.8). One consequence is a small, free privacy gain: the relay no longer learns the client's
storage-format number in any form. Client-side fencing is
also strictly *better* than a relay-side check: per service, self-scoping (a realm with no Fit data
never grows a Fit entry, §7.2), and it never sees the app list at all.
Residual: **availability only.** A relay that withholds or delays the block carrying an epoch bump can
delay a peer's fencing — but withholding blocks is a power it already has (§8.1), and the failure mode
degrades to today's behaviour (an unparseable block is dropped, now logged by decision — §8.2/E2c)
rather than to silent corruption. A relay cannot *forge* a bump: the row is authenticated by the same
AEAD as every other block. Ordering skew between two devices' bumps is handled by the merge being MAX
(a join-semilattice: order-independent, §12 Q3), so no adversary-controllable arrival order changes the
converged vector. Severity: **Low**.

### 8.22 Mia's query layer (MQ-1)

**T-MQ-01. Generated chains as a confused-deputy surface.**
Actors: AD3 (a malicious or buggy caller inside the device), and — from MQ-5 — a language model.
Assets: A39, plus whatever the granted services hold. Invariants: I1, I4.
Mia executes chains **it composed itself, with the user's own authority**. That makes the *caller*
the wrong boundary and the **validator** the right one: nothing about the chain mechanism restricts a
callstack to reads, and a chain that projected `File.Data` would exfiltrate content bytes through a
surface whose stated job is metadata. Defense: `MiaChainValidator` refuses before execution on four
checks — an **operation allowlist** (reads only, enforced not inherent), a **service allowlist** (a
revoked source is refused, never filtered afterwards), a **field-use table** (each field, property
and relation id with the uses a chain may make of it — project, filter, sort, traverse — taken from
the reference's position; fails closed: content-bearing properties are absent by construction, so
the next one added is refused without anyone remembering to add it), and **cost bounds** (a terminal `take` or a self-bounding op, plus
step and nesting ceilings — an unbounded generated tree-walk is the likeliest way to take the proxy
down, since `RecursiveListWalk` loses the projection and materialises every stored property per row).
⚠⚠ **Filter is a read** (`core-semantic-permissions.md` SP-D3): a predicate leaks the field it
compares through which rows come back, so until 2026-11-17, when the validator checked projections
only, a chain could learn a field it could never return. All three checks now walk the whole tree:
ops nested in a predicate meet the operation allowlist, and an op-opened chain that carries no
service reference is bound to its source's grant through the op set (§3.2 there).
⚠⚠ **The bound is not yet terminal in code** (`core-semantic-permissions.md` SP-D3, amended
2026-11-23): `validate` accepts a `take` at any step, so a later traversal can exceed `maxRows`, and
`walk` treats an unknown node as a literal. The grammar builds neither today; both are owed before a
model fills a query.
⚠ **Two limits recorded plainly.** (a) Grants are **per service, not per property** — the field-use
table is a stand-in until the fine-grained capability track lands. (b) **Subject identity is
weaker than it looks**: this authenticates a chain, not a caller, and on desktop `UnixSocketServer`
still hardcodes `clientId`, so per-service grants cannot yet be enforced against a reliably
identified subject there (tracked as app-registration work, not query-layer work).
A model-generated chain (MQ-5) changes the *generator*, not this boundary — which is the entire
reason the validator ships in MQ-1. Severity: **Low** as shipped (the only generator is a closed
grammar whose every emitted chain is test-asserted to pass); the checks exist for what comes next.

**T-MQ-01b. A grant the user believes they revoked.**
Actors: AD3. Assets: A39, plus whatever the granted services hold. Invariants: I1, I4.
MQ-D6's per-service switches are only worth anything if revocation is *effective* and
*legible*. Three properties carry that. (a) Grants are read **per question, never cached** —
a revocation takes effect on the next thing the user asks, which is what flipping a switch
plainly implies; a cached set would keep answering from a source they just turned off for as
long as the proxy lived. (b) The revoked source is refused **during planning, by name** —
"I'm not allowed to read your timeline" — because answering *empty* would assert an absence
we never established, telling the user their timeline is bare when it is full. (c) The
validator's `allowedServiceIds` is **derived from the same grants**, so a chain for a revoked
source is refused even if the planner were bypassed; the two checks answer different
questions ("should Mia have tried" vs "may this callstack run") and only the second is the
boundary.
⚠ **Absent means granted, and that is deliberate.** A grant row exists only once the switch
has been touched, so a never-configured realm grants everything — failing closed there would
silently disable an assistant nobody had restricted. The fail-closed posture lives one layer
down: the validator refuses anything *not* on the allowlist those grants produce.
⚠ Grants are realm-scoped (`RealmSetting`), so revoking on one device revokes on all — which
is the user's evident intent, and also means the switch must follow the row rather than only
its own taps. ⚠ Residual: unchanged from T-MQ-01 — per **service**, never per row or
property, and the UI says exactly that rather than implying finer control. Severity: **Low**.
*Web amendment (2026-10-28, `web-app-suite.md` §8):* the switches are also writable from the
`web/mia` origin (`Mia.setGranted`; `setWritable` went with the write tier 2026-11-19; the same `PreferenceService.set` native Settings
calls), and a revocation there is effective and legible on the next question on **every** device —
`MiaWebContractTest` turns a grant off through the web call and asserts the next question needing it
is `noMatch` naming the source, with exactly one write dispatched (the grant row). ⚠ The web view is
never optimistic: a switch draws the set read back after the write. ⚠ What this does *not* buy is a
boundary against the Mia origin itself (A39's web amendment): whoever drives that origin drives its
switches.

**T-MQ-01c. Mia actuating something the user did not confirm.**
Actors: AD3, and the user's own misheard phrasing. Assets: A39 plus the smart-home actuation
surface (§8.20). Invariants: I4.
MQ-1/MQ-2 were reads: a wrong answer is seen and ignored. An action is not — and once voice
lands there is no undo and no hover state, so "turn off *everything*" is a bad night.
Defense, in layers. (a) **A question cannot actuate**: the mutating op is a *separate call*,
never a step in a query chain, so MQ-D10's reads-only allowlist keeps the two paths disjoint
no matter how the grammar drifts. (b) **The confirmation names the resolved action**, not the
utterance — the device Mia actually found — so the user agrees to what will happen rather than
to what was understood. (c) **The token is a capability over one resolved action**: it cannot
name a device or a verb, so `ConfirmMiaAction` cannot command anything Mia did not already
resolve and display. (d) **Single-use and expiring** (5 min), so a stale confirmation cannot be
tapped meaningfully later, on top of `DeviceCommand`'s own 2-minute staleness window which
stops a backlog-replayed command actuating late. (e) **Absolute intent only** — `setPower`,
never `toggle`, inherited from HD-3 for the same reason: a flip against a stale reading
disagrees with the user exactly when it matters. (f) **Never guesses between candidates**: two
devices matching the name is a disambiguation turn, not a coin flip with a physical outcome.
⚠ Residual: the pending registry is in-memory, so a proxy restart drops confirmations — a
refusal, never a resurrected command. ⚠ And Mia adds **no privilege**: `IssueDeviceCommand` is
an ordinary op any registered client can call, so this path narrows what Mia can do rather
than widening what the device plane exposes. Severity: **Low**.

**T-MQ-01d. Mia writing a row the user did not agree to.**
Actors: AD3, and the user's own misheard phrasing. Assets: A39 plus the calendar's own data.
Invariants: I4.
`CreateEvent` is the first thing Mia does that **authors user data**, and it leaves MQ-D1's
containment: a wrong *answer* is seen and ignored, a wrong *row* persists, syncs to every device
and fires a reminder long after the utterance is forgotten. Two controls, answering different
questions. (a) **The source grant** — the same Calendar switch that governs reading; turning it
off refuses a write, and it is re-read when a clarification reply completes an event, so a
revocation mid-conversation holds. ⚠ A separate write switch (`(service, read + write)`, default
off) shipped in MQ-3b and was **removed 2026-11-19**: it sat in front of (b) and gated nothing
the user's tap on (b) did not, so it asked twice without adding a control. (b) **A resolved-artifact confirmation** — the cell shows the row that will exist, with
the service-owned calendar and end time resolved and displayed, and those resolved values travel
with the pending action so a default changed in between cannot silently move the event.
⚠ A missing time is **asked for, never guessed**: an event with an invented time is precisely
the durable wrong row this threat is about. ⚠ A bare hour ("at 3") *is* resolved by convention,
which is acceptable only because the cell shows the result first.
⭐ Bounded by choice of first write: an event is **reversible**. `DeleteEvent` and editing are
deliberately not intents (MQ-D4a), so the worst outcome is an unwanted entry, not lost data.
⚠ Residual: Mia adds no privilege — `SaveEvent` is an ordinary op any registered client can
call — so this narrows what Mia may do rather than widening the calendar's surface.
Severity: **Low**.

**T-MQ-02. Conversation history as a local sensitive artifact.**
Actors: AD2 (an attacker with the unlocked device), AD4 (a co-resident app). Assets: A39.
What someone asks — a symptom, a person's name, a place they are checking on — is routinely more
revealing than the rows they are shown, so treating transcripts as ordinary small synced data would
be a mistake. Defense: **there is no durable transcript.** History is process-local and dies with the
app; nothing is written to the store and nothing is synced. Syncing history is a separate opt-in with
its own copy, and MQ-D8 requires the delete affordance to land in the same slice that makes it
durable — so "a history you cannot clear" is unreachable by construction rather than by discipline.
⚠ Forward-looking: a Rei-era Skill must never see history it did not produce; recorded now so that
permission model does not have to discover it. Severity: **Low**.

### 8.23 Android direct-release distribution

Threats from offering the Android apps as APKs on tenshu.app, outside Play
([`android-direct-apk-distribution.md`](../proposals/android-direct-apk-distribution.md), decisions
D1–D5; built: `scripts/android-release.sh --direct`, `deploy/cloudflare-releases/`,
`scripts/android-direct-publish.sh`). The path carries no user data, so the concern is which binary a
user ends up running. Android's own rule shapes every entry: an **update** installs only with the
installed copy's signer, so it is guarded by A43 alone; a **fresh install** has no signer to match and
trusts what it is given, so it is guarded by A44 and by the user. Since D6 (2026-12-12) the same APKs
are also listed by Tenshu's own F-Droid repository, whose index A50 signs (T-FR-01/02).

**T-DA-01. A replaced APK in the release bucket, taken by a fresh install.**
Actors: anyone holding A44's publish key or the Cloudflare account (a leaked key, a compromised
maintainer machine, AD3/AD4 against Cloudflare). Assets: A44, and through it A5/A6 once the user pairs
the malicious app. Invariants: I1 at the user's device boundary (the malicious binary sits on the
plaintext side).
The attacker writes other bytes under an existing `sha256/<hex>.apk` key, signed by their own key.
A user installing that app fresh gets it; if it is Control, and the user then pairs it into their
realm, it holds the realm. *Mitigated:* (a) the bucket and its key are their own, scoped to this bucket
alone and held by the maintainer only, never by CI or the assets tooling (D3); (b) **the attacker's
copy cannot update anything**: a user who already has the app keeps the genuine one, since Android
refuses a different signer; (c) a substituted app other than Control is **refused by an installed
genuine Control** (T-C-20: its signer is neither a pinned Play key, nor A43, nor Control's own), so the
damage is confined to a device with no Tenshu app yet that installs a fake Control first; (d) the
committed manifest — written by the maintainer and rendered into the download pages from git, not
from the bucket — publishes each APK's SHA-256 and A43's certificate digest, and the download page's
guide is to tell the user to check them with `apksigner verify --print-certs` (Phase 1 item 5, not
built as of 2026-11-04); (e) the publish step downloads every object it is about to name and refuses
to write the manifest unless the bytes hash to their key, and `scripts/android-direct-publish.sh
--verify` does the same against the public URLs — a step of the runbook, run after each publish and
on any suspicion, not an automatic monitor. Residual: **Medium** — (d) helps only a user who checks, and an
attacker who also controls the tenshu.app pages (a separate trust root: the apex host) could change
the digests shown. A signed `release.json` (proposal Phase 3) would help tooling, not a browser
install.

**T-DA-02. A43 leaks.**
Actors: AD2–AD4 reaching the maintainer's machine or the offline backup. Assets: A43, and through it
A5/A6 on every device with a downloaded copy. Invariants: I1 (device boundary), T-C-20's admission.
With A43 an attacker signs an app under a first-party package name that **installs as an update over
every downloaded copy** and that Control admits on any device (T-C-20's ⚠ already names the latter).
Distribution still needs a channel — A44, a phishing page, a side-loaded file — but no user check
catches it, since the signer is the published one. *Mitigated:* trust-anchor custody (A43:
`ops-secret-custody.md` D1, never in automation; the offline backup outside directories tooling
wipes, D5). ⚠ D5's own placement for trust anchors, `~/Documents`, is **iCloud-synced** by a
knowing trade (off-machine backup against loss), so unless the backup is kept elsewhere the key also
exists in consumer cloud storage; it is held only by the maintainer, never by CI or a server. Recovery: the pin is
**replaced** (not kept beside a new one, `android-release.md` *The side-channel key* — a kept pin keeps
admitting the leaked signer through rotation lineage) in a Play release to all ten apps, and every
downloading user reinstalls. Residual: **Medium** (low likelihood, high impact); it drops with D6's
hardware token, which makes the key unreadable by software.

**T-DA-03. A43 is lost.**
Actors: none (accident, a wipe, a dead disk). Assets: A43. Availability only.
Without the key no update can be signed, so every downloaded copy is stuck on its version until the
user uninstalls (losing that app's local store, `allowBackup="false"`) and installs a copy signed by a
new key — and the schema-skew fence (House Rule 9) will eventually make the stuck copy unusable.
*Mitigated:* an offline backup before the first APK ships (`android-release.md`, step 2) and D5's
placement rule. Residual: **Low**.

**T-DA-04. A copy signed by the wrong key is published.**
Actors: the maintainer, by mistake. Assets: A44; T-C-20's admission.
An APK signed by an unpinned or throwaway key (the `--allow-unpinned` dry run) would be refused by
every Play-installed app and, once installed, could never be updated by a correctly signed one.
*Mitigated:* `android-release.sh --direct` refuses to build with an unpinned key into `build/direct/`
and puts a dry run in `build/direct-unpinned/`; the publish step refuses that directory by resolved
path, refuses an empty pin, and reads every APK's signer back with `apksigner` before any upload,
refusing anything but the pinned digest; it also refuses a manifest change of signing key. Residual:
**Low**.

**T-DA-05. The download page offers an older or inconsistent APK.**
Actors: the maintainer by mistake, or anyone able to change `store/android-release.json` in git.
Assets: A44. Availability and confusion rather than compromise.
A page pointing at a lower versionCode than a user has installed offers an APK Android refuses; two
different builds under one versionCode make "the latest" ambiguous. *Mitigated:* the publish step
refuses a lower versionCode or the same code with other bytes, writes the manifest only after every
object it names is uploaded, read back with the right headers and hashed (objects first, manifest
last), and `direct_publish.py check` enforces the manifest's shape (one signer, one ABI, URL = base +
hash). The manifest is reviewed like any other committed file. Residual: **Low** — the publish step
re-reads each APK's signer, hash and ABI, but trusts `release.json`'s versionCode (the build checked
it with `aapt2`), so a hand-assembled `build/direct/` with a mislabelled APK would pass.

**T-FR-01. The F-Droid repository offers something other than the manifest's APKs.**
Actors: anyone holding A50 together with A44's publish key, or the maintainer by mistake.
Assets: A50, A44.
An index signed by A50 could list a package that is not ours, an older versionCode, or a file other
than the website's. *Mitigated:* Android refuses an update not signed by A43, so an installed Tenshu
app cannot be replaced, nor downgraded; F-Droid clients check each APK's SHA-256
against the signed index; the publish step builds the index only from APKs downloaded from
`store/android-release.json`'s URLs and hashed against it, refuses an index that lists anything else
(`fdroid_repo.py check-index`), refuses to sign with a key other than the committed fingerprint, and
hashes every APK back from the bucket before uploading the index (entry point last). `--verify`
checks the public repository end to end. Residual: **Low** — a *fresh* install from a forged index
trusts the signer it gets, as T-DA-01 already accepts for the website.

**T-FR-02. A50 is lost or must be replaced.**
Actors: none (hardware loss, a wiped Keychain) or a compromise forcing rotation.
Assets: A50.
Clients pin the fingerprint, so a new key cannot be rolled out silently: every user removes the
repository and adds it again, and installed apps keep working meanwhile (they are A43's, not A50's).
*Mitigated:* offline backup with A43's; the publish step refuses a key change against the committed
record. Residual: **Low** — an availability cost, never a compromise.

Privacy note: Cloudflare sees the downloader's IP address and which APK was fetched, as it already
does for `assets.tenshu.app` — infrastructure metadata about an anonymous download, never user data
(House Rule #1). The privacy policy update is Phase 1 item 7.

### 8.24 macOS direct-release distribution

Threats from offering the ten desktop apps as notarized Developer ID `.dmg` on tenshu.app and through
the `b3nedikt/homebrew-tenshu` casks ([`desktop-macos-distribution.md`](../proposals/desktop-macos-distribution.md)
§2.7, §2.12; built: `scripts/macos-release.sh`, `scripts/macos-direct-publish.sh`). Same bucket, key
and rule as §8.23 (A44): objects first, every object hashed back, manifest last. What differs is
macOS's own rule: Gatekeeper opens **any** notarized Developer ID app, whichever team signed it, and
nothing on a Mac ties an app's next version to its current signer the way Android's update rule does.

**T-MD-01. A replaced `.dmg` in the release bucket.**
Actors: as T-DA-01 (A44's key, the Cloudflare account). Assets: A44, and through it A5/A6 once the
user pairs the malicious app. Invariants: I1 at the device boundary.
The attacker writes, under an existing `sha256/<hex>.dmg` key, an app notarized under **their own**
Developer ID; Gatekeeper accepts it. *Mitigated:* (a) as T-DA-01 (a), (e): one bucket-scoped key held by
the maintainer, the publish step's read-back hash, `--verify` against the public URLs; (b) **a
Homebrew install pins the bytes**: the cask carries the `.dmg`'s sha256 and `brew` refuses any other,
so the attack reaches only browser downloads; (c) the IPC gate (A14) admits a peer only when it is
signed by team `752LWAZMKZ` with a first-party identifier, so a substituted **client** app is refused
by a genuine Control; (d) the committed manifest publishes each `.dmg`'s sha256, and `spctl -a -vv`
names the signing team, which a careful user can check; (e) **the gate runs both ways** (A14, amended
2026-11-06): every genuine app attests the Control it connects to, so a substituted **Control**,
signed by another team, gets no request from an app that is already installed. The damage is
confined to a Mac whose Tenshu apps all came from the attacker. Recovery: re-upload the genuine
bytes and ask Apple to revoke the attacker's notarization. Residual: **Medium**, as T-DA-01.

**T-MD-02. An installer that is not the release's.**
Actors: the maintainer by mistake. Assets: A44.
An unnotarized `--pipeline-test` build, one signed by another identity, a mixed-version set, or a
second build under a published version. *Mitigated:* the publish step reads a `macos-release` directory
(never `macos-release-test`), requires exactly the ten catalogue apps at one version and one build, runs `stapler
validate` and `spctl … context:primary-signature` (must say Notarized Developer ID) on each `.dmg`,
mounts each read-only to check the bundle id, the version and the team's Developer ID signature, and
refuses a lower version or a published version with other bytes. ⚠ It reads any directory named
`macos-release`, so `stapler` and `spctl` are what keep an unnotarized set out. Residual: **Low**.

### 8.25 Windows direct-release distribution

Threats from offering Control and Drive as signed `.msix` on tenshu.app
([`desktop-windows-port.md`](../proposals/desktop-windows-port.md) §5.1, D6; built:
`scripts/windows/windows-release.ps1` on Windows, `scripts/windows-direct-publish.sh` on the Mac). Same bucket,
key and rule as §8.23 (A44): objects first, every object hashed back, manifest last. What differs is Windows's
own rule: the signer is our **self-signed** certificate (A45), so the user must trust it by hand, once, and the
certificate travels through the same bucket as the packages it vouches for.

**T-WD-01. A replaced `.msix` or `.cer` in the release bucket.**
Actors: as T-DA-01 (A44's key, the Cloudflare account). Assets: A44, A45's trust on users' PCs, and through
them A5/A6 once the user pairs the malicious app. Invariants: I1 at the device boundary.
The attacker replaces a package with one signed by **their own** key. A PC that already trusts A45 refuses
it: its signer is not trusted. So the attack is on a *first* install, where the attacker also replaces the
`.cer` and the user imports the attacker's certificate. ⚠ They can give it the same subject, so the
publisher id, and with it a genuine Control's gate, would accept their packages too (T-WD-03).
*Mitigated:* (a) as T-DA-01 (a), (e): one bucket-scoped key held by the maintainer, the publish step's
read-back hash, `--verify` against the public URLs; (b) the page's trust command carries A45's **thumbprint
from the committed manifest**, which the R2 key cannot change, and **checks it before it imports**: a swapped
`.cer` is refused with a warning and nothing is trusted (comparing after the import would only detect a
certificate already trusted); (c) the manifest publishes every object's sha256. Residual: **Medium**, as
T-DA-01: a user who trusts a `.cer` some other way than the page's command (double-click → Install
Certificate) skips (b).

**T-WD-02. A45's private key is stolen or misused.**
Actors: AD3 on the maintainer's Windows machine, or whoever finds the offline backup and its password.
Assets: A45, and through it every PC that trusts it.
The key signs any package, not only ours, and a tester PC installs it on a double-click: a full-trust MSIX
runs as the user, and with our identity name it is admitted by the genuine Control. *Mitigated:* the working
copy is non-exportable (a stolen *file* is not enough), signing needs that user session, and the backup is
offline and password-protected. ⚠ The key signs whatever that session builds: `windows-release.ps1
-AllowDirty` and a bare `packageMsix -Ptenshu.msix.direct=true` sign any tree. Only the *publish* step
refuses a dirty or foreign-commit build, and a signed package installs on a trusting PC without being
published. ⚠ No revocation exists for a self-signed certificate. Recovery: tell every user to delete it from
Trusted People, mint a new one, republish. Residual: **Medium** until D6's later step (SignPath, or a
publicly trusted certificate whose CA can revoke) replaces A45.

**T-WD-03. The gate pins the subject, not the key.**
Actors: anyone who gets a certificate with subject `CN=Tenshu Beta` trusted on a PC. Assets: A14.
The publisher id is a hash of the publisher *string* (`MsixPublisherId`), so any certificate with A45's
subject, trusted on that PC, makes packages with our family names that the gate admits. *Mitigated:* the gate
also requires a signed package origin (Store, LineOfBusiness or DeveloperSigned), and trusting a
certificate machine-wide takes an administrator, the same bar as the local test certificate (T-C-11's Windows
paragraph). Residual: **Low**: it needs an administrator to have imported the attacker's certificate, which is
T-WD-01's first-install case.

**T-WD-04. A package that is not the release's.**
Actors: the maintainer by mistake. Assets: A44.
A dirty-tree build, one signed with the local test certificate, peer gates compiled for another publisher,
an unsigned or untimestamped package, a mixed-version pair, or a second build under a published version.
*Mitigated:* `packageMsix`'s Direct mode refuses the local test publisher and any peer-gate anchor other than
exactly the release publisher's id, at configuration time; `windows-release.ps1` refuses a dirty tree and
checks each package's signer thumbprint, timestamp and manifest identity; the publish step re-checks the
manifest inside each zip, that each signature carries the published certificate, the certificate's subject
and thumbprint, the build's commit against the checkout, and refuses a downgrade, a published version with
other bytes, and a publisher switch. Residual: **Low**.

### 8.26 Semantic permissions (SP-D5–D8)

Threats from [`core-semantic-permissions.md`](../proposals/core-semantic-permissions.md) SP-D5–D8:
request templates written in a Kotlin `PermissionSet` and built into a manifest (SP-D5), a manifest
signed over its canonical binary encoding (SP-D6), a `Principal` set by the transport with a
`RequestGuard` at the executor's entry (SP-D7), and a planner's grant computed as the service's
ceiling ∩ its needs ∩ the user's switches (SP-D8).

**T-SP-01. The per-app boundary is decided, not built.**
Actors: AD3 (an admitted app on the device). Assets: everything the proxy serves. Invariants: I1.
⚠⚠ **Nothing below is in force.** No `Principal` or `RequestGuard` exists, and an admitted
first-party app still reaches every operation (T-C-20 residual (b)). When the guard lands, it must
hold three rules, or it is a boundary in name only: the whole request is checked **before** any of
it runs (a step refused mid-evaluation runs after the earlier steps' side effects); an operation's
own code runs as `Proxy` and never re-runs a caller-supplied request under that principal (which
would launder it); and an `unattested-…` peer is an `App` with no templates, so it is refused.
⚠ iOS route-1 sets `Proxy` by design: first-party apps there are realm co-owners (A4, Decision C).
Residual: **unchanged from T-C-20** until the guard is built, and this entry is tightened then.

**T-SP-02. Two manifests that encode to the same bytes.**
Actors: a third-party developer who defines its own schema ids (post-Rei). Assets: what a
developer signature vouches for (A11 for first-party manifests; a developer identity's key for
third-party ones, §8.8). Invariants: I2, read for manifests: what a signature vouches for must be
unambiguous.
SP-D6 signs the manifest's `BinarySerializer` bytes, and those bytes carry no id strings: every id is
a 16-byte **MD5** name-based UUID (`idToUuid`). ⚠ *Corrected 2026-11-20:* this entry first said a
developer could pick an id that encodes like a **first-party** one. That is a second preimage, and MD5
has no practical one (about 2¹²³ work). What MD5 does admit is a chosen-prefix collision, in which
**both** inputs carry crafted binary blocks. A first-party id never carries them, so the attack can
only make two of a developer's *own* ids collide: ids full of crafted bytes, constrained further by
having to be valid UTF-8, that blur two ops of a service whose code the evaluator reviews anyway.
Accidental collisions (122 bits) are negligible at our id count.
*Mitigated:* `SchemaRegistry` refuses two different ids on the same 16 bytes, so a collision fails
loudly instead of resolving to the last-registered id as it used to
(`SchemaRegistryTypeIdLookupTest.twoIdsOnTheSameBytesAreRefused`). *Owed with the third-party
registration path:* a third party may not register an id under `tenshu/`. That namespace rule matters
more than the hash, and there is no third-party registration path yet to put it in. ⚠ Changing the id
encoding itself would touch every stored and synced value, out of proportion to this residual.
Residual: **Low**.

**T-SP-03. One app's reply bytes delivered to another app (fixed 2026-11-20).**
Actors: none hostile; a race between two apps' concurrent requests. Assets: file and blob plaintext
in replies. Invariants: I1.
`ProxyGateway` serializes every reply through **one** `BinarySerializer`, passing each reply its own
connection's `tokenize`. On Android `tokenize` *delivers* a byte payload to that connection's app (a
file as `receiveFile(PFD)`, a value as `receiveSharedMemory`) and writes a token in its place.
`LinearSerializer` kept the per-call tokenizer in a field of the shared instance, so a reply written
while another started finished with the other's tokenizer: app A's bytes went to app B's process, and
A got back a token it could not resolve. Found by SP-D6's encoding audit. *Mitigated:* each call
serializes on its own instance (`LinearSerializer.serialize`); `SharedSerializerConcurrencyTest`
reproduced the race on its first round before the fix and holds it closed. Before the fix the leak
was bounded by T-C-20 (b): any admitted first-party app could have requested those bytes itself.
Under SP-D7 it would have crossed a real boundary. Residual: **Low**.

### 8.27 The mail server (M0)

Threats against the mail server
([`mail-private-email-service.md`](../proposals/mail-private-email-service.md) §3.5; asset A46,
surface #21). The server and its client are built and tested end to end; nothing is deployed or
in an app. Each entry says which test pins its defence.

**T-ML-01. A third party learns a mailbox address.**
Actors: AD2–AD4; a compromised mail server. Assets: A46. Invariants: I1.
Whoever holds an address can read every queued blob and can delete them (the ack is anonymous, as
the read is).
Defense: every blob is sealed to the recipient's A13, so a read yields ciphertext. The address is
derived from the handshake secret and appears in no link, QR code or synced row readable by
anyone else. Route templates, never paths, reach the log, and Ktor's own failure line is masked
(`MailServerLoggingTest`).
Residual: **Low** (disclosure); **Low / accepted** (denial — deleting queued mail; the same class
as T-GR-01). ⚠ The sender also knows the address, so a sender can delete its own message before it
is collected. That is "unsend", not an attack.

**T-ML-02. The mail server withholds, replays or reorders mail.**
Actors: a compromised mail server. Assets: A46. Invariants: I6 (no silent censorship); I2.
The server can drop a message, serve one again after it was acked, or serve them out of order.
Defense: each sealed envelope carries a sender-chosen message id and the sender's send time.
The recipient files the row under `receivedMailMessageId(senderFingerprint, id)`, and **never
rewrites a row it already holds**, so a replayed message changes nothing — including a message the
user has since filed or read (`MailExchangeTest.aReplayedMessageIsCollectedOnce…`). ⚠⚠ The sender's
fingerprint is hashed into the key because the id is the sender's choice: keyed by it alone, any
contact could name and overwrite another contact's message or one of the user's own drafts
(`…twoContactsUsingTheSameMessageId…`). Display order comes from the send time inside the seal,
clamped to the time of collection, never from `seq`. A second device collecting the same message
writes the same row, and `MailMessageMerger` keeps that duplicate from resetting the user's state.
Residual: **Low** (replay, reorder). **Accepted** (withholding): ⚠ **I6 does not hold for mail in
M0.** There is no delivery receipt and no per-mailbox sequence the recipient could audit, so a
dropped message is silent. A receipt sealed back to the sender is the fix, and is not planned for
M0.

**T-ML-03. Forged mail from a contact.**
Actors: a compromised mail server; any account that learns an address. Assets: A46. Invariants:
I2, I3.
A sealed box authenticates nobody: anyone with the recipient's A13 **public** key and the address
can seal a blob and post it, and the mail server sees every address.
Defense: two layers (`MailWire.kt`). Inside the sealed box, the envelope is encrypted and
authenticated under a key derived from the pair's handshake secret — which no server holds — and
both contacts' keys, in sender-then-recipient order, with the mailbox address bound in. The
recipient opens a blob against the keys of the contact whose mailbox it came from, **before**
writing anything; a blob that does not open is counted, deleted from the server and never stored.
The sender recorded on the row is that contact, never a field of the message. ⚠ Binding the outer
seal to the address is **not** this defence: the server knows the address.
Pinned by `MailWireTest` (a well-formed sealed box made without the secret; one made with a key
derived from public values only; another contact's genuine message placed in this mailbox; a
message reflected at its author; any changed byte) and by
`MailExchangeTest.aForgedMessageInAContactsMailboxIsDropped_neverShown`.
Residual: **Low**. ⚠ The check convinces the recipient, not a third party: both contacts hold the
key, so either could have written any message between them. That is deliberate (deniability). ⚠
The handshake secret now protects two things — it also derives the folder-sharing grant addresses
(A27) — each under its own HKDF label; its compromise lets an attacker forge mail between that pair,
and still not read it without the recipient's private key.

**T-ML-04. Who mails whom.**
Actors: a compromised mail server; AD5 (the relay); both together. Assets: the contact graph
(metadata). Invariants: none — content stays confidential (I1); this is metadata.
- **The mail server alone** sees, per message, the sender's token (which carries the `ownerId` in
  transit), a stable per-pair-per-direction address, size and time, and the IP of whoever polls an
  address. It stores the account witness, not the `ownerId`. It never learns a recipient's
  identity from the protocol.
- **The relay alone** sees nothing of a message without attachments. For one with attachments
  it sees that this `ownerId` uploaded N shares of these sizes, and the IP of each device that
  fetches them (T-ML-09).
- **Both together**, or one party reading both hosts' connection logs, can link an address to its
  recipient: the device that polls an address is, by IP and timing, the device making
  JWT-authenticated sync calls to the relay.
Defense: the split itself — this join needed one service while the routes sat on the relay
(proposal D9). Message sizes are not padded, and the two hosts share an operator.
Residual: **Medium / accepted.** Padding, and a sender token that carries no `ownerId` (the
blinded variant, `commerce-billing-plane.md` D3), are the directions.

**T-ML-05. Mailbox flooding.**
Actors: AD2–AD3, holding an account. Assets: the mail server's storage; a victim's mailbox.
Defense: the append needs a valid entitlement token; an account may hold 256 undelivered messages
(16 MiB at the 64 KiB cap), an address 128; unread mail expires after 30 days. The cap is counted
per account, so a fresh token does not reset it (`SenderAuthTest`).
Residual: **Low** for storage. An attacker who knows a victim's address can fill it (128 messages)
until the recipient drains it — denial, and it needs the address (T-ML-01). ⚠ The anonymous read
and ack carry **no rate limit yet**; that is owed before deployment.

**T-ML-06. Account closure leaves mail behind.**
Actors: none hostile. Assets: A46.
The mail server has no closure hook and takes no closure record.
Defense: every row expires 30 days after it was sent, and a closed account obtains no new token,
so everything it queued is gone within the same 30 days closure allows the realm itself
(`retention-quota-model.md` P3). Mail queued *for* a closed account is ciphertext only that
account could open, under the same bound. What is stored names an account witness, not a person.
Residual: **Low**.

**T-ML-07. A stolen entitlement token sends mail.**
Actors: AD2–AD4. Assets: an account's sending cap.
The token is a bearer credential. The relay pairs it with a device JWT; the mail server has no
device registry and accepts the token alone, so whoever holds one may send as that account until
it expires.
Defense: tokens are short-lived and travel only over TLS to our own hosts; a sent message still
needs a mailbox address (T-ML-01) and, to be accepted by a reader, the pair's MAC key (T-ML-03).
So a stolen token buys queue space under the victim's cap, not readable or believable mail.
Residual: **Low**. ⚠ A paired second device has no commerce session and so no token: it can read
mail but not send until the server also accepts the long-lived entitlement proof, and that proof
needs this same analysis before it is accepted here.

**T-ML-08. A contact adds a message to a thread it should not.**
Actors: AD2, as one of the user's contacts. Assets: the integrity of a conversation as displayed.
Invariants: I2.
A message names its thread by an id the sender supplies, and the client groups by it. A contact
who learns a thread's id can send a message that displays inside that conversation.
Defense: the id is unguessable (*client requirement*: at least 128 random bits), and is known only
to the people who were sent a message of the thread — who may reply to it by design. Each message
still shows its own verified sender (T-ML-03).
Residual: **Low**. A recipient of a thread can keep adding to it after others stop including them;
that is ordinary mail behaviour, not a bypass.

**T-ML-09. Attachments in transit on the relay.**
Actors: AD5 (the relay); a compromised mail server; both together. Assets: attachment content
(I1); the contact graph (metadata). Invariants: I1.
An attachment is a Mode-A share: the relay stores its chunks and serves them to anyone who names
the `shareId`.
- **Content.** Chunks are AEAD-sealed under a per-attachment `K_share`, and the name, type and
  size under the same key (`sealedMeta`). `K_share` and the `shareId` exist only inside the sealed
  message (A46) and in the sender's and recipients' realms. The relay holds neither; the mail
  server holds a sealed blob it cannot open. A `shareId` alone — which the relay has — opens
  nothing.
- **Metadata the relay gains.** Uploads carry the sender's device JWT, so the relay learns that
  this `ownerId` sent attachments, how many, and each one's size to within a chunk. Fetches are
  anonymous and carry **no** credential (*client requirement*: `RestShareReader` attaches none),
  but the fetching device's IP is visible, and is the IP of a device making authenticated sync
  calls. So the relay alone can now link **sender → recipient devices** for mail with attachments
  — the join T-ML-04 said needed both hosts.
- **Lifetime.** A share expires 30 days after the send, whether or not it was fetched. Nothing
  revokes it earlier when the sender deletes the message. ⚠ This is the **transit** copy only:
  since 2026-12-07 the durable copy is on the content plane of each realm that keeps the message
  (T-ML-11).
Defense: I1 by construction — the relay never holds a key. The pointer's secrecy rests on the
mail seal (T-ML-01), not on the relay.
Residual: **Medium / accepted** for the metadata: mail with attachments weakens the server split
of T-ML-04. Directions: fetch through the mail server's host or a delay, pad sizes, revoke on
delete. **Low** for content.

**T-ML-10. A contact sends a hostile attachment pointer.**
Actors: AD2, as one of the user's contacts; AD5, serving what it likes for a `shareId`. Assets:
the availability of mail collection; the integrity of stored attachments. Invariants: I2.
Everything in a pointer, and everything the relay serves for it, is attacker-chosen: the share
may not exist, may declare any chunk count or size, and may serve any bytes.
Defense:
- Every pointer field is checked in `openMail` to the rules the row stores by; a message with a
  malformed pointer is not genuine and is never stored, so nothing later can throw on it.
- A file is stored only if every chunk opens under the pointer's key, bound to
  `(shareId, index, chunkCount)`, and the total is exactly the size the **message** declared.
- The chunk count is bounded before anything is sized or fetched by it: no more chunks than a
  file of the declared size is uploaded in, none empty. Size is capped at 25 MiB per message, and
  a sync run fetches at most 50 MiB.
- Bytes are written only under `/.mail/attachments/`, at a path built from a hash this device
  computed, never from the pointer's name.
- A share that is gone or does not verify marks the attachment unavailable once, and is not
  asked for again. A share the relay answers with an error for is skipped, not waited on.
Residual: **Low**. A contact can make the user's devices download up to 25 MiB per message; that
is what an attachment is. ⚠ The file's **content** is whatever the contact sent: opening it is the
app's and the user's risk, as with any mail.

⚠ **The body part (2026-12-07)** is held to the same rules, plus: its type must be `text/plain`
or `text/html`, its size at most 2 MiB, and it carries no `cid`. An HTML body is attacker-chosen
markup. The desktop app never hands it to an HTML engine. It reads it, in linear time, into
plain text (`MailHtml.toPlainText`) or into a `MailDocument` (`MailHtml.toDocument`, 2026-12-10,
[`mail-private-email-service.md`](../proposals/mail-private-email-service.md) §3.9 *Showing an
HTML body*). Both drop scripts, styles, frames, forms and image sources, and drop control
characters and bidirectional overrides whether raw or written as entities, so nothing in the body
runs. The document keeps text, structure and a few inline styles, an image's `alt` text and its
source when that is `https`, and a link's target only when it is `http` or `https`, has no user
part, and holds no invisible character. A click on a link shows its host and whole target and asks
before opening it, because a link's text may name another place. ⚠⚠ Remote images are fetched only
when the user asks, per message (2026-12-10): a fetch tells the sender the message was opened, when,
and from which IP address (*client requirement*: never by default). The user may let one contact's
images always load: that contact then learns each time the user opens their mail. Only a contact,
identified by the key fingerprint that sealed the message, can be trusted so; an internet sender's
address is the message's own claim and is never trusted. A fetch goes, never through a
proxy, only to a host whose every address is public (private, link-local, 6to4 and NAT64 forms are
refused), so a mail cannot direct requests into the user's own network, with no cookies or
`Referer`, and per image at most 5 MiB in 30 s and 16 million pixels, the size read from the header
before decoding; a conversation keeps at most 40 million pixels of images. The connection goes only
to an address that passed the check: the client's one lookup of the host is the check itself, so a
name that answers with a public address once and a private one next (DNS rebinding) is refused; the
host is judged as the client decodes it, and every socket refuses a non-public address as well.
Residual: the decoder parses a sender's bytes, as in any mail client that shows images. **Low**, and
only after the user's click or for a contact the user chose.

**T-ML-11. Mail content at rest on the relay's content plane.**
Actors: AD5 (the relay); a compromised device of the user. Assets: mail bodies and attachments
(I1); the user's mail volume (metadata). Invariants: I1, I5.
A device that holds a piece's bytes publishes them to the content plane of the user's realm, so
every other device of the user can pull them after the share has expired.
- **Content.** The chunks are sealed under the realm's content keys exactly like A5. The relay
  holds no key; I1 is unchanged. The plaintext name, type and size are in the sealed row (A2), not
  in the content plane.
- **Metadata the relay gains.** Per piece: a content blob, its chunk count, and when it was
  published, under the user's `ownerId`. Mail content is not marked as mail on the wire, but its
  timing (published at a send or at a collection) and sizes can correlate with the share uploads
  and fetches of T-ML-09, which the relay also sees. So the relay can now hold, for as long as the
  user keeps a message, the ciphertext size of every attachment and long body the user sent or
  received.
- **Lifetime.** Durable: until every row naming the blob is deleted (delete-for-good tombstones
  every piece row of the message), plus the grace period T. A draft's superseded content
  versions stay until the draft is sent or deleted. ⚠ Owed: piece rows another device wrote
  that arrive after a delete-for-good belong to no message, and nothing removes them yet, so
  their bytes stay (`mail-private-email-service.md` §3.8 *Owed*). ⚠ The share copy of T-ML-09 is unchanged and
  still expires after 30 days on its own.
- **Freeing.** Every piece row declares its blob as its content edge on every save, so the relay
  never frees bytes a row still names; a row written without it would let the relay free them
  early (data loss, not exposure).
Defense: I1 by construction. Deletion is the user's: delete-for-good cascades to every piece this
device holds (the gap above is the exception).
Residual: **Low** for content. **Accepted** for the metadata: it is the same exposure as any
realm content (A5, T-T-07), now applied to mail.

## 9. Security Invariants Revisited

Re-checking §3 against §8. All eight hold under the full adversary set (AD1–AD5), with the following
explicit carve-outs:

- I1 holds under AD5 for data at rest. Metadata (A6) is exposed by design; this is stated in §8.2
  T-T-07 and is accepted for v1. The macOS native-bridge surface (A20) adds **no** relay exposure:
  its File Provider methods run the same proxy/file-service path as the in-app client, so the relay
  still sees only ciphertext blocks (House Rule #1). Against a *local* adversary (AD3), I1 currently
  has a desktop gap — the bridge socket is not yet behind the A14 handshake (T-C-15) — closed when
  Phase 4 wires the §3 peer-credential check onto `bridge.sock`.
- I4 is implemented via `DeleteBlock` of the revoked Device entity plus volume-key epoch
  rotation plus relay-side push rejection. See [`sync/design.md`](design.md) §2.6 +
  [ADR 0006](../adr/0006-sync-tombstones.md), and `sync/design.md` §2.2 +
  [ADR 0007](../adr/0007-sync-device-management.md). Both client- and relay-side mechanisms shipped 2026-05-05: the Device-entity
  tombstone propagates end-to-end AND the relay extracts `revokedDeviceId` to revoke
  the `KnownDevicesStore` entry, so the revoked device's next push returns 401.
  Outstanding: tombstone GC sweep (storage cleanup, no security impact). The legacy
  `SyncMailbox.revokeDevice` empty stub and `/identity/*` device-management endpoints
  have been deleted.
- I6 is enforced client-side as of 2026-05-05: HLC-tip piggyback on `POST /sync/changes`
  + `HlcDivergenceTracker` detects forged peer tips (signature mismatch) and forked-view
    attacks (peer tip regression). `SyncManager.divergenceWarning: StateFlow` surfaces the
    warning state; **UI rendering** is the only downstream piece left.
- I7 is scoped to the user's **Recovery Manifest** (A10). The master identity key is always
  covered; volume keys are covered only for volumes the user has opted in, per §11.1. Volumes
  outside the manifest are explicitly out of scope for server-assisted recovery and the UI must
  make this trade-off visible when the user edits the manifest.
- I8 is a client-implementation concern that depends on checklist compliance per platform. Track in
  a separate client-hardening checklist. The macOS File Provider extension adds an entry: its
  on-open temp-file materialisation of decrypted bytes (T-C-16) must stay inside the extension's
  sandbox container and be evicted on the system's schedule, so plaintext lives on disk only while
  the file is in active use.

## 10. Out of Scope / Accepted Risk

- **T-OB-01. Onboarding deferral window.** Per
  [`onboarding-low-friction.md`](../proposals/onboarding-low-friction.md) §9.2, the redesigned
  first-run flow defers user-visible recovery-phrase capture: the phrase is generated and
  persisted but never shown until the user opens "Set up account recovery" in Settings or pairs
  a second device. *Threat:* a single-device user loses the device during this window with no
  alternative copy. Data unrecoverable. *Mitigations:* the §7.2 Level 0 affordance prompts the
  user from first-run; future Levels 1–3 escalate based on time and data accrued. *Accepted
  residual:* users who churn before engaging either path. By design these users have little
  data — the loss is bounded by what they had time to accrue. Telemetry on dismissal-time
  distribution will validate the assumption once it lands.

- **macOS File Provider `.appex` verification is on-device only.** The Swift File Provider extension
  runs only inside a signed, installed `Drive.app` (Xcode build + codesign + notarisation), so its
  behaviour — including the I8 temp-file discipline (T-C-16) and the App-Group reachability posture —
  is verified by manual on-device testing, not the protocol test suite. The *daemon-side* bridge
  methods it drives are covered by automated UDS round-trip tests
  (`FileBridgeRoundTripTest` / `FileWriteBridgeRoundTripTest`). Note this is a *verification-coverage*
  limitation, not a gate one: the bridge handshake itself has **enforced since 2026-07-28**
  (T-C-15, A20).
- Traffic analysis revealing who-syncs-with-whom and when. Mitigations are expensive and not planned
  for v1.
- ~~Device names visible to the relay.~~ *(Resolved 2026-05-04; see
  [`design.md`](design.md) §2.2 + [ADR 0007](../adr/0007-sync-device-management.md).
  Device names live in encrypted `Device` entity blocks; the `/identity/*`
  endpoints + `SyncMailbox.deviceRegistry` are deleted.)*
- Targeted binary compromise (TA4 violation) — handled by the platform, not the protocol.
- OS-level compromise of client devices (rooted/jailbroken) — explicitly untrusted.
- Duress scenarios. No duress password in v1.
- Active DoS by the relay (pure availability attacks indistinguishable from outages).
- **Browser sync as a key-distribution channel.** *(Amended 2026-11-18, web onboarding
  pass.)* This entry used to assume that Chrome Sync / Firefox Sync may replicate the
  `tenshu.app` IndexedDB, so that every browser in a sync set would share one device key and
  act as *one* realm device. That premise is wrong. No mainstream browser sync (Chrome, Edge,
  Firefox, Safari/iCloud) replicates a site's IndexedDB or `localStorage`: what syncs is
  bookmarks, history, passwords and passkeys, settings and per-site permissions. Page storage
  stays in the profile that wrote it, and only an extension's `chrome.storage.sync` crosses
  devices. So the device key, and the PRF-wrapped A1 slot beside it (§4.2 of
  [`docs/web/architecture.md`](../web/architecture.md)), stay in the one browser profile that
  holds them. Another browser joins the realm only by pairing, as its own realm device. The web
  surfaces therefore no longer warn that a realm device is "shared via browser sync", and no
  longer give per-browser instructions for excluding `tenshu.app` from sync.
  ⚠ What *does* cross a sync account is a **synced passkey** (Google Password Manager, iCloud
  Keychain). On another machine it yields the same WebAuthn-PRF output, but the wrapped A1 blob
  it would unwrap is not there. A compromised sync account therefore reaches A1 only *together
  with* a copy of the original profile's IndexedDB, which is T-C-08's actor, not a new one.
  Browser-sync providers stay outside the trust set per TA2, and the user should still treat
  their Google/Mozilla/Apple account credentials with the same care as their device passwords.
  ⚠ The premise was corrected from the browsers' documented sync data types, not from a
  two-machine test. If a browser is ever found replicating site storage, this entry must change,
  and the apex owes its users a warning again (it currently shows none).

## 11. Resolved Decisions

Decisions previously open; now locked in and reflected in the rest of this document.

1. **Recovery backup contents — user-managed manifest (A10).** The server-side backup contains the
   master identity private key (always) plus the volume-wrapping keys for every volume currently
   included in the user's recovery manifest. The manifest is chosen at signup with a sensible
   default (master-only) and is editable in the control app, per-volume, at any time. Each edit
   triggers a signed re-upload (see T-RC-05 for the caveat about superseded blobs).
2. **Recovery code entropy — 24 words (256 bits).** Pure future-proofing margin; 128 bits is
   already infeasible to brute-force under reasonable KDF parameters, but backup blobs may live
   for decades and the cost of the extra 12 words is one screen of onboarding.
   Implementation notes: the recovery code is a standard BIP-39 mnemonic generated by
   `platform/core-common/.../util/Bip39.kt`. The BIP-39 PBKDF2 *seed* derivation is **not** used; the
   raw entropy decoded from the mnemonic is fed directly into Argon2id per T-RC-02. The
   implementation provides `encode()`, `generateMnemonic()`, and `decode()`; the `decode()`
   path raises typed `Bip39InvalidMnemonicException` subtypes (`UnknownWord`,
   `InvalidLength`, `ChecksumMismatch`) so the recovery UI can drive distinct user
   feedback for each failure mode. Wordlist is BIP-39 English only; localisation is a v1.x
   item.
   *UX caveat:* a standard BIP-39 wordlist is interchangeable with hardware-wallet recovery
   phrases at the format level. The control app must make clear that a Tenshu recovery code
   is **not** a Bitcoin/Ethereum wallet seed and must never be entered into a wallet UI.

   *Amendment (2026-09-15) — the list was not the published one, and phrases minted before
   this date are void.* ⚠⚠ `BIP39_ENGLISH_WORDLIST` had drifted from `bip-0039/english.txt`:
   2060 entries instead of 2048, diverging at index **33** and from there on, carrying 28 words
   the spec does not contain (`crocodile`, `facilitate`, `romp`, …) and missing 16 it does
   (`aerobic`, `noodle`, `pizza`, `satoshi`, `version`, …). A word's position *is* 11 bits of
   entropy, so 2015 of the 2048 addressable indices meant something other than what the
   spec says — and the twelve entries past 2047 were unreachable by `encode` and aliased on
   `decode` (`zoo` decoded as `accident`), because an index only ever gets 11 bits. The UX
   caveat above therefore described an interchangeability that did not exist: measured over
   20 000 mints, a conforming BIP-39 implementation rejected 99.7 % of Tenshu phrases outright
   and silently derived a *different* key for the remainder. The list is now byte-for-byte the
   published file, pinned by SHA-256 in `Bip39WordlistTest`.
   ⚠⚠ This is not only a recovery-path break. `deriveKeys` and `deriveMasterKeyPair` both run
   over `Bip39.decode(phrase)`, so the same written-down words now yield different shared keys
   and a different `ownerId`: an owner device re-derives from its stored phrase at startup
   (`SyncManagerImpl`'s auto-load) and on unlock (the passphrase wrapper wraps the *phrase*, not
   the keys), and so loses its own realm, while joiner devices hold derived keys directly, keep
   working, and diverge from it. No migration was written — at the time of the change no realm
   existed whose loss mattered. ⚠⚠ That will not be true of the next such change: the wordlist
   is consensus data, not a resource file, and any future edit needs a migration designed first.
3. **Consistency-check cadence — piggyback on `/sync/changes`.** Every poll a device makes to
   `/sync/changes` includes a signed HLC tip (latest HLC the device has observed across the realm).
   The relay's response carries other devices' last-known tips. Any divergence — a device sees a
   tip for itself that does not match what it knows it published, or sees tips from peer devices
   that contradict what a parallel device sees — triggers a user-visible warning and a cross-device
   reconciliation request. No additional polling cost; one extra signed field per existing poll.
   This is what makes I6 enforceable rather than aspirational.
4. **Duress features — explicit v1 non-goal.** Revisit post-v1.
5. **Cover traffic / metadata obscuring — explicit v1 non-goal.** Revisit post-v1.

## 11a. Still-Open Questions

These are tracked items, not blockers for the document itself, but they need to land before the
relevant flow can ship.

- **Recovery wordlist localisation.** Default is BIP-39 English. Once the recovery flow is
  user-facing, agree on whether non-English locales select a different BIP-39 wordlist or
  remain on English. Either choice is fine; pick deliberately.
- **Local at-rest encryption of the materialised store + file bytes.**
  (T-C-09.) The `SqliteObjectStore` (entity/relation metadata) and the
  `FileDatabase` (file bytes) both persist cleartext on disk, protected
  only by OS/device-level storage encryption. Decide whether to add an
  app-level layer (SQLCipher, or master-key/keystore-wrapped blobs).
  **Must be decided jointly for both stores** — they share one threat
  class (T-C-09) and diverging (encrypt one, not the other) would be
  incoherent. Out of scope for `core-sql-persistence.md`; not a v1
  blocker on platforms with hardware-backed full-disk encryption, but
  pick deliberately before positioning Tenshu against a stronger local
  adversary than T-C-01.
- **Rei + shared-realm + desktop open questions.** The v0.3 amendment
  surfaces several open design questions tracked in
  [`tenshu-rei.md`](../proposals/tenshu-rei.md) that bear on threat
  posture and will need to be reflected back here as they resolve:
  bundled-source revocation feed (§5.A.2, §5.A.3 → tightens T-REI-01
  rotation latency); single-vs-multi-owner shared realms (§5.C.22 →
  shapes T-SR-03); shared-realm recovery semantics (§5.C.28 → resolves
  T-SR-03); per-app permission scope on shared realms (§5.C.29 →
  resolves T-SR-04); developer-mode blanket-vs-dev-trust-anchor
  (§5.F.49 → tightens T-C-12); machine-bound identifier derivation
  source (§5.F.50 → tightens T-C-13). Each will land its own
  sub-amendment per House Rule #2 when the implementation slice ships.

## 12. Review and Maintenance

- This document is re-reviewed on every material change to the sync protocol, pairing flow, or relay
  storage model.
- Cryptographic parameter choices (KDF cost, mnemonic length) are re-reviewed annually.
- Every threat ID in §8 is cross-referenced from the code that implements its defense (as a comment
  or in a dedicated "security-critical paths" index).
- Any new feature that touches A1–A4 or A9 requires an amendment to this document before
  implementation.
