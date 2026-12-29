---
# How Tenshu compares: /how-it-works/compare/<lang> (support-pages/howItWorks.ts).
# ⚠⚠ The one page that names another service (D6 as amended, store-presence-and-support-pages.md
# §4.10). Every statement about a service cites that service's own page and says no more than it
# does; where its page is silent, say so or leave the service out. Facts, never verdicts: no
# "better", no "weak". Include where they are ahead. A service whose pages are silent on a topic is
# left out of that section, never guessed at (Google: audits, algorithms). Re-check every statement, then move
# `checked:`; the test fails once it is 183 days old. ⚖️ Counsel reads it before it is public.
lang: en
title: How Tenshu compares with other encrypted cloud services
description: Tenshu next to Apple iCloud, Google, Proton Drive and Ente: encryption by default, what each provider says it can see, adding a device, recovery, audits and cryptography, each statement linked to the provider's own page.
heading: How Tenshu compares
checked: 2026-12-15
---

Tenshu is not the only service that encrypts your files before they reach a server. This page sets
it next to Apple iCloud and Google, which most people use today, and Proton Drive and Ente, which
also encrypt end to end. Every statement about
another service links to that service's own page and says no more than that page does. Services
change, so their pages are the authority. If something here is out of date, write to
[support@tenshu.app](mailto:support@tenshu.app) and we will correct it.

For how Tenshu itself works, see [How Tenshu works](/how-it-works/en).

## End-to-end encryption by default {#by-default}

- **Tenshu:** everything in your realm is encrypted end to end, with nothing to turn on.
  {source: docs/sync/threat-model.md | Tenshu threat model, invariant I1}
- **Apple iCloud:** standard data protection is the default. With it, Apple keeps the keys for
  iCloud Drive and Photos and can decrypt that data. Advanced Data Protection, an optional
  setting, encrypts them end to end.
  {source: https://support.apple.com/en-us/102651 | Apple: iCloud data security overview}
- **Apple iCloud in the United Kingdom:** Apple says users who had not already turned on Advanced
  Data Protection can no longer do so.
  {source: https://support.apple.com/en-us/122234 | Apple: Advanced Data Protection in the UK}
- **Proton Drive:** every uploaded file is encrypted by default, and file and folder names are
  encrypted too.
  {source: https://proton.me/drive/security | Proton Drive security}
  {source: https://proton.me/support/drive | Proton Drive support}
- **Ente:** its architecture page describes files and their metadata as encrypted.
  {source: https://ente.com/architecture | Ente architecture}
- **Google Drive and Google Photos:** Google's help pages describe your data as encrypted while it
  moves between your device and Google's data centers. They do not describe Drive or Photos as
  encrypted end to end.
  {source: https://support.google.com/android/answer/2819582 | Google: back up your Android device}
  {source: https://support.google.com/drive/answer/141702 | Google Drive: security}
- **Google Android backups:** some backed-up data is encrypted end to end with your device's screen
  lock. Google notes that photos and videos in Google Photos are not.
  {source: https://support.google.com/android/answer/2819582 | Google: back up your Android device}

## What the provider says it can see {#what-they-see}

- **Tenshu:** the size and timing of encrypted blocks, how many devices you have and their public
  keys, and their IP addresses. File names and device names are encrypted.
  {source: docs/sync/threat-model.md | Tenshu threat model, assets A5 and A6}
- **Apple iCloud, with Advanced Data Protection on:** for iCloud Drive, checksums of the file
  content and the file name, the file type, when it was created, modified and opened, its size,
  and whether it is a favorite, among other items, stay encrypted with keys Apple stores.
  {source: https://support.apple.com/en-us/102651 | Apple: iCloud data security overview}
- **Proton Drive:** the size of encrypted files, creation and modification times, permissions,
  and the username that created or uploaded a file.
  {source: https://proton.me/drive/privacy-policy | Proton Drive privacy policy}
- **Ente:** its architecture page names your public key as stored in plain text. It does not list
  other metadata its servers can see.
  {source: https://ente.com/architecture | Ente architecture}
- **Google:** its privacy policy says it analyzes your content to detect abuse such as spam,
  malware and illegal content, and uses automated systems that analyze your content to provide
  features.
  {source: https://policies.google.com/privacy | Google privacy policy}

## Adding a new device {#new-device}

- **Tenshu:** a device you already use approves the new one, and both show the same six-digit
  code. No password gets a new device your keys: it gets them by pairing, or from your recovery
  phrase.
  {source: docs/sync/pairing-flow.md | Tenshu pairing flow}
  {source: docs/web/architecture.md | Tenshu web architecture §4.4}
- **Google:** when you add your Google Account to a new Android phone, you can restore what you
  backed up for that account.
  {source: https://support.google.com/android/answer/2819582 | Google: back up your Android device}
- **Ente:** after you verify your email, Ente's servers return your encrypted master key, and your
  password decrypts it on the new device.
  {source: https://ente.com/architecture | Ente architecture}
- The Apple and Proton pages above do not describe this step.
  {source: https://support.apple.com/en-us/102651 | Apple: iCloud data security overview}
  {source: https://proton.me/drive/security | Proton Drive security}

## Recovery {#recovery}

- **Tenshu:** a 24-word recovery phrase. Nobody else holds a copy, so without it and without your
  devices, your data cannot be recovered.
  {source: docs/sync/threat-model.md | Tenshu threat model, asset A9 and invariant I7}
- **Apple iCloud, with Advanced Data Protection:** you set up at least one recovery contact or a
  28-character recovery key before turning it on.
  {source: https://support.apple.com/en-us/102651 | Apple: iCloud data security overview}
  {source: https://support.apple.com/en-us/108756 | Apple: turning on Advanced Data Protection}
- **Google:** a recovery email address helps you get back into your account, and Google may send a
  verification code to it.
  {source: https://support.google.com/accounts/answer/7299973 | Google: tips for account recovery}
- **Ente:** generates a recovery key when you sign up.
  {source: https://ente.com/architecture | Ente architecture}

## Audits and source code {#audits}

- **Tenshu:** the threat model and design documents are public. No independent audit report is
  linked from them.
  {source: docs/sync/threat-model.md | Tenshu threat model}
- **Proton Drive:** says it was audited by Securitum, publishes its audit reports, and publishes
  the source code of its apps.
  {source: https://proton.me/drive/security | Proton Drive security}
  {source: https://proton.me/community/open-source | Proton: source code and audits}
- **Ente:** its architecture and source code were audited by Cure53 with Symbolic Software, and the
  report is published. Its architecture page links to its source code.
  {source: https://ente.com/blog/cryptography-audit/ | Ente: cryptography audit}
  {source: https://ente.com/architecture | Ente architecture}

## Cryptography {#cryptography}

- **Tenshu:** XChaCha20-Poly1305, X25519, Ed25519, HKDF-SHA-256 and Argon2id.
  {source: docs/sync/threat-model.md | Tenshu threat model, trust assumption TA3}
- **Proton Drive:** the OpenPGP standard, with elliptic-curve cryptography on Curve25519.
  {source: https://proton.me/drive/security | Proton Drive security}
- **Ente:** libsodium, with Argon2id, XChaCha20-Poly1305, XSalsa20-Poly1305 and X25519.
  {source: https://ente.com/architecture | Ente architecture}
