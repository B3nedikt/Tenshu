---
# How pairing works: /how-it-works/pairing/<lang> (support-pages/howItWorks.ts).
# ⚠ Every list item cites the document that makes it true, and says no more than that document
# does (House Rule 2: a published claim is a promise). Name no competitor (D6), no "open source",
# no em dash. ⚖️ Counsel reads it before it is public.
lang: en
title: How pairing works: adding a device to Tenshu
description: How a new device joins your Tenshu realm: the QR code, the six-digit code you compare, what our server sees during pairing, and what the new device receives.
heading: How pairing works
---

Adding a device to Tenshu is called *pairing*. Your keys move from a device you already use to the
new one, through our server, without our server ever being able to read them. This page explains
how. For the bigger picture, see [How Tenshu works](/how-it-works/en).

## In short {#in-short}

- **One device shows a QR code, the other scans it.** The QR code carries a one-time public key and a one-time secret: 128 random bits from your device's secure random number generator. The secret never reaches our server.
  {source: docs/sync/pairing-flow.md | Pairing flow §3, step 1}
- **Both devices show the same six-digit code, and you compare them.** This protects against a man-in-the-middle attack: if they match, nobody has slipped in between, not even our server. Then you approve the new device on the one you already use.
  {source: docs/sync/pairing-flow.md | Pairing flow §3, step 3}
  {source: docs/sync/threat-model.md | Threat model §4, trust assumption TA5}
- **Your keys travel encrypted for the new device alone.** Our server passes on data it cannot
  read, and forgets it within minutes.
  {source: docs/sync/pairing-flow.md | Pairing flow §5, key security features}

## Step by step {#step-by-step}

1. **Your existing device makes a one-time key pair and a secret.** It shows both as a QR code.
   The private half exists only in memory, and only while the pairing screen is open.
   {source: docs/sync/pairing-flow.md | Pairing flow §2 and §3, step 1}
2. **The new device scans the code and makes a one-time key pair of its own.** It sends our server
   its public keys, its name encrypted under a key derived from the secret, and a hash of the
   secret, never the secret itself.
   {source: docs/sync/pairing-flow.md | Pairing flow §3, step 2}
3. **Both devices compute a shared key with X25519.** From it, each derives the six-digit code.
   The code also covers the new device's signing key, id and name, so changing any of them
   changes the code.
   {source: docs/sync/pairing-flow.md | Pairing flow §3, step 3, SAS v2}
4. **You compare the codes and approve.** Your existing device shows the new device's name and the
   code, and approves exactly the device that code was computed for, even if another request
   arrives later.
   {source: docs/sync/pairing-flow.md | Pairing flow §3, step 3}
   {source: docs/sync/threat-model.md | Threat model §8.1, T-P-14}
5. **Your existing device encrypts the realm keys with the shared key and sends them.** The new
   device decrypts them, signs its own entry in your device list, and starts syncing.
   {source: docs/sync/pairing-flow.md | Pairing flow §3, steps 3 to 5}

## What the six-digit code protects against {#the-code}

- **A server that swaps in its own keys.** To read your keys, someone in the middle would have to
  replace the new device's public key with their own. Your two devices would then compute
  different codes, and you would see the mismatch before approving.
  {source: docs/sync/pairing-flow.md | Pairing flow §3, step 3, SAS v2}
- **A server that renames the device.** The name you approve is part of the code, so a changed
  name changes the code.
  {source: docs/sync/pairing-flow.md | Pairing flow §3, step 3, SAS v2}
- **Someone who photographed the QR code earlier.** Closing the pairing screen discards its keys,
  so an old QR code cannot finish a pairing.
  {source: docs/sync/pairing-flow.md | Pairing flow §5, session isolation}
- **It relies on you looking.** The code only helps if you check that both screens show the
  same digits.
  {source: docs/sync/threat-model.md | Threat model §4, trust assumption TA5}

## What our server sees {#what-we-see}

- **A hash of the secret,** to match the two devices up, never the secret.
  {source: docs/sync/threat-model.md | Threat model, asset A6, pairing metadata amendment}
- **The new device's id and public keys,** which it keeps anyway once the device is added.
  {source: docs/sync/threat-model.md | Threat model, asset A6, pairing metadata amendment}
- **The device name only in encrypted form,** padded so its length shows little.
  {source: docs/sync/threat-model.md | Threat model, asset A6, pairing metadata amendment}
- **When it happens, and from which IP addresses.**
  {source: docs/sync/threat-model.md | Threat model, asset A6, pairing metadata amendment}
- **Nothing for long.** It keeps a pairing request and its answer for 7 minutes. A new device that
  hears nothing for 5 minutes gives up, and you start again.
  {source: docs/sync/pairing-flow.md | Pairing flow §3, step 2, and §6, timeouts}

## What the new device receives {#what-it-receives}

- **The keys to read and write your realm.** With them it reads what is in your realm and syncs
  like your other devices.
  {source: docs/proposals/admission-revocation-names-the-capability.md | Admission revocation §5b.1}
- **Not your recovery phrase.** A paired device never receives your realm's master key. Only
  entering the phrase makes a device able to recreate every key.
  {source: docs/proposals/admission-revocation-names-the-capability.md | Admission revocation §5b.1 and §5b.4}
- **It can be removed later.** Removing it cuts it off at our server; what it already synced, it
  keeps. [Removing a device](/how-it-works/en#removing-a-device).
  {source: docs/sync/threat-model.md | Threat model §8.5, T-K-01}

## Adding a browser {#adding-a-browser}

- **A browser shows the QR code, and your phone scans it.** A brand-new browser knows nothing
  about your realm yet, so it cannot make the kind of code a phone shows. The direction is reversed, and the cryptography is the same. 
  {source: docs/sync/pairing-flow.md | Pairing flow §2 and §4, offer flow}
- **Here the browser shows its code after you approve.** Scanning the browser's QR code is what
  binds your phone to that browser's key; the code then confirms the keys arrived where you
  meant them to.
  {source: docs/sync/pairing-flow.md | Pairing flow §4.5, code timing}
