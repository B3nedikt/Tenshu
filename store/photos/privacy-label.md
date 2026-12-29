# Tenshu Photos (iOS) — App Store privacy label answers

⚖️ **For counsel review before it is entered.** App Store Connect → App Privacy has no public API
(`store-presence-and-support-pages.md` §2.3), so these answers are typed into the console by hand;
this file is the reviewed source for that, and it sits beside
`ios/photos-ios/Resources/PrivacyInfo.xcprivacy` so a change to one shows up in review next to the other.
The two must agree (`docs/how-to/ios-testflight.md` §4).

Derived from the code on 2026-10-17; re-checked against the shipping build settings and the privacy
policy on 2026-10-24. "Collected" in Apple's sense: sent off the device and readable by
us (or a partner) for longer than it takes to answer the request. End-to-end encrypted data the relay
cannot read is treated as not collected (House Rule 1) — ⚖️ that reading of Apple's definition is
the first thing to confirm, as for Control and Drive.

## Tracking

**No.** No advertising or analytics SDK, no IDFA, no App Tracking Transparency prompt, no
`identifierForVendor`. Source: `PrivacyInfo.xcprivacy` (`NSPrivacyTracking` false); no analytics or
crash-reporting dependency in `photos-ios` or `tenshu-sdk-ios-photos`.

## Data collected

**Data Not Collected** — what `PrivacyInfo.xcprivacy` declares (an empty
`NSPrivacyCollectedDataTypes`).

| Apple data type | Answer | Source |
|---|---|---|
| User Content → Photos or Videos | not collected: Photos shows what the user added with the system picker and what a backup put in the realm, which leaves a device only encrypted. *Add Photos* receives only the photos the user picks. Photos reads the photo library (`NSPhotoLibraryUsageDescription`) only after the user turns on Settings → Backup, which is offered while Tenshu Drive is not on the device and needs sync; what it reads is uploaded end-to-end encrypted, as Drive's backup is, so the E2EE reading above covers it. ⚠ Re-derived 2026-12-22 for the build in which Photos runs the backup: the answer is unchanged, the reason is not | `ios/photos-ios/Sources/AddPhotos.swift`, `PhotoBackup.swift`; `ios/photos-ios/project.yml`; `docs/proposals/photos-ios-standalone-library.md` §6; House Rule 1 |
| Search History | not collected: search matches file names, and tags another device wrote and sync delivered, in the local replica; the query never leaves the device | `ios/photos-ios/Sources/SearchScreen.swift`; `PhotoSearchViewModel.kt` |
| Sensitive Info / Other User Content (on-device labels, embeddings, faces) | not collected: on-device AI is on in the shipping build since 2026-11-27 (`TENSHU_PHOTOS_ON_DEVICE_AI = YES`), on iOS 26 or later with enough memory, and only after the user downloads the model and switches the feature on in Photos' Settings → Models. Search by description, pets and faces are indexed on the device (Core ML, Apple Vision for faces); the vectors and face templates stay in Photos' own container on that device, and nothing about them leaves it. Face grouping is on since 2026-11-29 (`TENSHU_PHOTOS_FACES = YES`), off until the user turns it on. ⚠ A **name** the user gives a person is realm data (threat model A40): it syncs end-to-end encrypted like an album name, so under the E2EE reading above it is not collected either | `ios/photos-ios/project.yml`; `inference-service.md`; `ios-on-device-inference.md` |
| Diagnostics | not collected: `:diagnostics` is device-local | `libs/diagnostics/.../LogItem.kt` |
| Everything else | not collected | `scripts/ios-archive.sh` `allowed_sensitive_for` (AVFoundation, and Photos for the backup) |

The shipping build downloads a model only when the user asks for one under Settings → Models (on
since 2026-11-27). The files come from Tenshu's own CDN (`models.service.tenshu.app`), as the privacy
policy says (`web/apex/support-pages/privacy.ts`, "Maps and models from our servers"); the request
carries no user data beyond what any download does (IP address, see item 2). Re-derived 2026-11-29 for
`TENSHU_PHOTOS_FACES = YES`: the face model is one more download of the same kind, and person names
are the one face artifact that leaves the device, end-to-end encrypted.

## ⚖️ Open — answers that need a decision before they are entered

1. **The E2EE reading** above (as Control's and Drive's item).
2. **Metadata the relay sees** (sizes, device count, sync times — threat model A6, T-T-07) and
   **server access logs** — as Control's items 3 and 4.
3. **Account and email** are Control's (`store/control/privacy-label.md`); Photos has no sign-in UI.
