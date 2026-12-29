---
# How Tenshu works: the technical overview at /how-it-works/<lang> (support-pages/howItWorks.ts).
# ⚠ Every list item cites the document that makes it true, and says no more than that document
# does: a claim here is a public promise the threat model has to keep (House Rule 2). Name no
# competitor (D6), no "open source", no em dash. ⚖️ Counsel reads it before it is public.
lang: en
title: How Tenshu works: encryption, keys and devices
description: How Tenshu encrypts your data, what our servers can and cannot see, which cryptography it uses and why, how devices join and leave, and what Tenshu does not protect against.
heading: How Tenshu works
---

This page is for readers who want to know what happens under the hood. Each statement links to
the design document behind it, so you can check it, and the limits are on this page too, not in
the fine print.

## The short version {#short-version}

- **Your devices encrypt all your data before it leaves them.** Tenshu's servers store and pass on
  only encrypted data, and only your devices hold the keys to read it.
  {source: docs/sync/threat-model.md | Threat model, invariant I1}
  {source: AGENTS.md | House Rule 1: the relay sees encrypted data only}
- **We designed Tenshu assuming our own server could be hacked, pressured or dishonest.** The
  protocol does not trust it, and encryption on your devices has to hold even if the connection
  to it is intercepted.
  {source: docs/sync/threat-model.md | Threat model §2, core security stance}
- **A new device gets your keys from one of your devices, or from your recovery phrase.** You
  approve it on a device you already use, and both screens show the same six-digit code.
  [How pairing works](/how-it-works/pairing/en).
  {source: docs/sync/pairing-flow.md | Device pairing flow}
- **Your 24-word recovery phrase is the only way back if you lose every device.** Nobody else
  holds a copy, including us.
  {source: docs/sync/threat-model.md | Threat model, asset A9 and invariant I7}

## Your realm {#realm}

Everything Tenshu stores for you lives in one private space called your *realm*. Your realm is
not an account on our server: it is a set of keys, and the devices that hold them.

- **Your realm is defined by a key pair derived from your recovery phrase.** Its id is a hash of
  that public key, so the phrase is the realm, not any one device.
  {source: docs/proposals/admission-revocation-names-the-capability.md | Admission revocation §5b.1, what the master identity is}
- **Each device has its own signing key, and every change it syncs is signed.** Your other
  devices check that signature, so a change the server made up or altered is rejected.
  {source: docs/sync/threat-model.md | Threat model, asset A4 and invariants I2 and I3}

## What is encrypted {#what-is-encrypted}

| What | Examples | Who can read it |
|---|---|---|
| What you keep in your realm | Files, photos, workouts, places, calendars, contacts | Your devices |
| What your devices make from it | Thumbnails and previews | Your devices |
| What your devices say about themselves | Device names, settings synced between devices | Your devices |
| What you share | A shared folder, a share link | Your devices, and the people or link you shared it with |

- **Everything your Tenshu apps store in your realm is encrypted on your device,** whichever app
  stored it. It stays encrypted on our servers and at rest on your devices.
  {source: docs/sync/threat-model.md | Threat model, asset A5 (user data)}
- **What your devices make from your data is encrypted like the data itself.** A thumbnail, for
  example, syncs to your other devices inside the encrypted data it belongs to.
  {source: docs/sync/threat-model.md | Threat model, asset A5, synced thumbnails amendment}
- **Device names live inside encrypted data too.** Our server sees how many devices you have, not
  what they are called.
  {source: docs/sync/threat-model.md | Threat model, asset A6 (metadata)}
- **Sharing gives access to what you share, and nothing else.** A shared folder has keys of its
  own, held by its members' devices; a share link carries its key in the link. How each works, and
  what our server keeps for it, is on [Tenshu Drive's support page](/apps/drive/support).
  {source: docs/proposals/shared-realm-membership-grant.md | Shared-realm membership grant}
  {source: docs/sync/threat-model.md | Threat model, invariant I1, link sharing carve-out}

## What our servers can see {#what-we-see}

Encryption hides what your data says. It does not hide that you use Tenshu. This is what our
servers learn so they can do their job.

- **How much you store, and when your devices sync.** They see the size of each encrypted block,
  when it arrives, and how often your devices connect.
  {source: docs/sync/threat-model.md | Threat model, asset A6 (metadata)}
- **How many devices you have, and their public keys.** A device's public key is how our server
  checks that a sync request comes from a device in your realm.
  {source: docs/sync/threat-model.md | Threat model, assets A4 and A6}
- **Your devices' IP addresses when they connect.**
  {source: docs/sync/threat-model.md | Threat model, asset A6, pairing metadata amendment}
- **Patterns in that traffic.** Who syncs with whom, and when, is not hidden.
  {source: docs/sync/threat-model.md | Threat model §10, traffic analysis}
- **We do not write your IP address down.** Our servers see it while a connection is open, and keep
  it in memory for at most an hour to limit how many requests one address can make. It goes into
  none of our web server or application logs, and our sync database stores no IP addresses. So we
  hold no record of where your devices connected from, and have nothing about it to hand over. The
  one exception: during an attack that our usual defences cannot stop, we may record the network
  part of addresses for at most 48 hours. Details are in our [privacy policy](/legal/privacy/en).
  {source: web/apex/support-pages/privacy.ts | Privacy policy, IP addresses and logs}
- **If you pay for storage, our billing system knows who paid.** Billing and sync are separate
  systems, and neither can link your payment to your realm on its own. Someone who controlled
  both could.
  {source: docs/sync/threat-model.md | Threat model, invariant I-CB-1}
  {source: docs/proposals/commerce-billing-plane.md | Commerce and billing plane §6}
- **Files are stored under a random id, never under a hash of their contents.** So nobody can
  test whether you store a particular, known file.
  {source: docs/proposals/file-content-addressing.md | Content-addressed file content §3.1}

## Cryptography {#cryptography}

Tenshu uses one small set of well-studied building blocks, the same on every platform.

| Building block | What Tenshu uses it for |
|---|---|
| XChaCha20-Poly1305 | Encrypting your data and the keys stored with it |
| X25519 | Agreeing on a shared key when a device joins, and sealing data for one recipient |
| Ed25519 | Signing every change a device syncs |
| HKDF-SHA-256 | Deriving a separate key for each purpose, each with its own label |
| Argon2id | Deriving keys from your recovery phrase and your unlock passphrase |
| SHA-256 | Ids and integrity checks |
| AES-256-GCM | Only where a device's own key store requires it |

- **These are the primitives the threat model rests on,** and it says so: its guarantees assume
  none of them is broken while your data is stored.
  {source: docs/sync/threat-model.md | Threat model §4, trust assumption TA3}
- **XChaCha20-Poly1305 encrypts and authenticates in one step.** A change to encrypted data is
  detected and refused, not read as data.
  {source: docs/sync/threat-model.md | Threat model, asset A5 and TA3}
- **Argon2id makes each guess expensive.** It deliberately costs memory and time, so trying
  passphrases one after another is slow.
  {source: docs/sync/threat-model.md | Threat model §8.6, recovery}

## Quantum computers {#quantum}

A large enough quantum computer would break X25519 and Ed25519. None exists today. The risk that
does exist today is that someone keeps encrypted data now and opens it once one does.

- **Your stored data is not the weak point.** It is encrypted with 256-bit symmetric keys, which a
  quantum computer weakens but does not break.
  {source: docs/proposals/sync-post-quantum-key-exchange.md | Post-quantum key exchange §1 and §2}
- **Handing keys over is.** When a device joins, or you share a folder, keys are sealed with
  X25519 and pass through our server. Someone who keeps a copy could open it with a future
  quantum computer, and a new device's keys open your whole realm. That is why we fix pairing
  first.
  {source: docs/sync/threat-model.md | Threat model §10, T-PQ-01}
  {source: docs/proposals/sync-post-quantum-key-exchange.md | Post-quantum key exchange §2 and §5}
- **Keys published for sharing and mail are exposed the same way.** A quantum computer can work
  out their private half from the public one, and open what was sealed to them.
  {source: docs/sync/threat-model.md | Threat model §10, T-PQ-01}
- **Signatures can wait.** Forging one needs a quantum computer at the time, so there is nothing
  to record today.
  {source: docs/proposals/sync-post-quantum-key-exchange.md | Post-quantum key exchange §6}
- **What we plan:** sealing keys with X25519 and ML-KEM-768 together, the post-quantum standard,
  so they stay safe if either holds. Pairing comes first. There is no date yet, and anything
  someone already copied stays exposed.
  {source: docs/proposals/sync-post-quantum-key-exchange.md | Post-quantum key exchange §3, §5 and §7}

## Keys on your devices {#keys-on-devices}

- **Keys are kept in each system's own key store:** the Keychain on iPhone, iPad and Mac, the
  Android Keystore, Windows DPAPI and the Secret Service on Linux.
  {source: docs/sync/threat-model.md | Threat model §4, trust assumption TA2}
- **They never go into your phone's cloud backup.** A new phone restored from a backup does not
  inherit your keys; you pair it, or enter your recovery phrase.
  {source: docs/proposals/admission-revocation-names-the-capability.md | Admission revocation §5b.7}
- **In a browser, the keys are wrapped by a passkey** and stay in that one browser profile.
  Another browser joins your realm by pairing, as a device of its own.
  {source: docs/sync/threat-model.md | Threat model §10, browser sync}
- **No password gets a new device your keys.** A browser, like any device, gets them from one
  of your devices by pairing, or from your 24-word recovery phrase.
  {source: docs/web/architecture.md | Web architecture §4.2 and §4.4}
  {source: docs/sync/pairing-flow.md | Device pairing flow}
- **On Linux the key store has no per-app lock.** Any program running in your session can ask an
  unlocked keyring for Tenshu's key.
  {source: docs/sync/threat-model.md | Threat model, Linux key-at-rest amendment}

## Removing a device {#removing-a-device}

- **Removing a device cuts it off at our server.** Its next attempt to sync is refused.
  {source: docs/sync/threat-model.md | Threat model §9, invariant I4}
- **It keeps what it already had.** Tenshu does not re-encrypt your realm when you remove a
  device, and a removed device still holds the keys it was given. What keeps new data from it is
  that our server no longer serves it.
  {source: docs/sync/threat-model.md | Threat model §8.5, T-K-01}
- **A device with your recovery phrase cannot be shut out.** The phrase recreates every key, so
  a device that has it can always rejoin. Enter it only on devices you keep.
  {source: docs/proposals/admission-revocation-names-the-capability.md | Admission revocation §5b.9}
- **Folders shared with other people work differently.** Removing a member changes the shared
  folder's key, so later changes are not readable by them.
  {source: docs/sync/threat-model.md | Threat model §8.5, T-K-01}
  {source: docs/proposals/shared-realm-membership-grant.md | Shared-realm membership grant}

## Recovery {#recovery}

- **Your recovery phrase is 24 words, 256 bits of randomness.** Your keys are derived from it, so
  entering it on a new device brings your realm back.
  {source: docs/sync/threat-model.md | Threat model, asset A9}
- **Nobody else can recover your realm.** If you lose every device and the phrase, your data is
  gone, and we cannot bring it back.
  {source: docs/sync/threat-model.md | Threat model, invariant I7}
- **Save it early.** A new setup shows the phrase later, in Settings. Until you save it or add a
  second device, losing that one device means losing what is on it.
  {source: docs/sync/threat-model.md | Threat model §10, T-OB-01}

## What Tenshu does not protect against {#limits}

- **A device that is already compromised.** Malware or someone with root access on your device
  sees what you see.
  {source: docs/sync/threat-model.md | Threat model §10, out of scope}
- **Traffic analysis.** As above: when your devices sync, and with whom, is visible.
  {source: docs/sync/threat-model.md | Threat model §10, out of scope}
- **Being forced to unlock.** There is no duress passphrase.
  {source: docs/sync/threat-model.md | Threat model §10, out of scope}
- **Our server refusing service.** It cannot read or forge your data, but it can stop serving it.
  {source: docs/sync/threat-model.md | Threat model §10, out of scope}
- **A tampered app.** Tenshu relies on the app stores and on signed installers to give you the
  real app. If you download the Android app directly, check the published certificate fingerprint
  on first install.
  {source: docs/sync/threat-model.md | Threat model §4, trust assumption TA4}

## Read more {#read-more}

- [How pairing works](/how-it-works/pairing/en), step by step.
  {source: docs/sync/pairing-flow.md | Device pairing flow}
- [How Tenshu compares](/how-it-works/compare/en) with other encrypted cloud services.
  {source: docs/proposals/store-presence-and-support-pages.md | Store presence §4.10, the comparison page}
- The full threat model: every asset, attacker and accepted risk.
  {source: docs/sync/threat-model.md | Threat model}
