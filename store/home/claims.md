# Tenshu Home — the source of every claim in the store descriptions

Design §4.4: a claim with no source is not published. `scripts/store-listing.py check` fails when a
sentence under a description's `HOW … PRIVATE` heading is not quoted here (`> ` line, verbatim)
with at least one `- source:` whose path exists. The App Store copy (`en-US/`, `de-DE/`) and the Play
copy (`play/`) share the sync claims; each has claims of its own below. ⚠ A threat-model amendment
that weakens one of these has to change the listing too (House Rule 2).

⚠⚠ **Home is not ready for App Store review** (`docs/how-to/ios-5-6-audit.md`, Home). The copy is
written from what the iPhone app does; what a first submission still needs is under *Before a first
submission* below. Home is copy-only in `scripts/store-listing.py`: no `listing.json`, and nothing
pushes it.

## Privacy sentences (checked)

> Your devices, automations and their activity are encrypted on your device before they are uploaded.
- source: docs/sync/threat-model.md — invariant I1 (confidentiality): realm data is sealed on the device

> Tenshu's servers store only encrypted data, and they don't have the keys to read it.
- source: AGENTS.md — House Rule 1: the relay sees ciphertext only
- source: docs/sync/threat-model.md — invariant I1

> The server can still see some facts it needs to sync: how much you store, how many devices you have, and when they sync.
- source: docs/sync/threat-model.md — asset A6 (metadata) and T-T-07 (metadata analysis)

## App Store only (en-US/)

> Home asks for no permission on your iPhone.
- source: ios/home-ios/project.yml — no usage-description key and no capability beyond the Keychain and App Group
- source: ios/home-ios/Home.entitlements — keychain-access-groups and application-groups only; no HomeKit

> Without a storage plan, your automations stay on this device.
- source: docs/adr/0019-storage-capacity-gating.md — no subscription ⇒ zero relay traffic

## Feature claims (reviewed by hand, not by the checker)

Checked against the iOS code on 2026-12-21 (`ios/home-ios/Sources` and the shared modules). A bare
file name is in `ios/home-ios/Sources/`.

| Claim | Evidence |
|---|---|
| Opens and sets up its keys with no Hub and no Control | `HomeIosApp.swift` (`ControlSetUpGate(setUpHere:)`, `HomeLocalRuntime.setUpStandalone`) |
| Without a Hub: no devices, and no automation can be saved | `DevicesView.swift` (empty state); `AutomationEditorView.swift` (the Do section's explanation, *Save* off); `apps/home/home-shared-logic/.../data/AutomationProgramMapper.kt` (`unsupportedReason`: every runnable action targets a device or another automation) |
| Devices with their last reported state: light, sensor, Hub storage | `DevicesView.swift` (`DeviceRow.stateLine`); `apps/home/home-shared-logic/.../data/HomeRepositories.kt` (`syncedHomeDevicesRepository`) |
| Create an automation at a time of day that turns devices on or off, or runs another automation | `AutomationEditorView.swift`; `ios/tenshu-sdk-ios-home/.../HomeLocalRuntime.kt` (`automationAuthoringHomeRepositories`); `HomeLocalRuntimeTest.anAutomationIsCreatedEditedSwitchedOffAndDeleted` |
| Edit, switch off, delete | `AutomationsView.swift` (row tap, the switch, swipe *Delete*); `AutomationEditorView.swift` (*Delete automation*) |
| Activity: when each automation ran and how it went | `ActivityView.swift`; `apps/home/home-shared-logic/.../data/SyncedHomeActivityRepository.kt` |
| Does not switch or pair devices on iPhone | `ios/tenshu-sdk-ios-home/.../HomeSurface.kt` (`DevicesViewModel` built with no control or pairing source) |
| Automations do not run on iPhone; they run on the Hub, a computer or an Android phone | `docs/proposals/routines-engine.md` RE-D13; `apps/control/control-shared-proxy/src/iosMain/.../PlatformProxyModule.kt` (`RoutineExecution.NEVER`), the Android and desktop twins (`EXECUTES`) |
| Switching and pairing are done in Home on Android | `store/home/play/en-US/full_description.txt`; `apps/home/home-shared-ui/.../di/HomeClientModule.kt` (`ClientDeviceControlSource`, `ClientDevicePairingSource`) |
| A Hub is an early, self-built home server for Zigbee devices | the Play listing's wording; `docs/proposals/home-device-service.md` |
| iOS 16, iPhone and iPad | `ios/home-ios/project.yml` (`deploymentTarget` 16.0; XcodeGen's default device family 1,2) |

**Left out on purpose, because the iPhone app does not do it:** switching and dimming a device,
pairing, sunrise and sunset triggers and conditions (the iPhone editor shows them on an automation
made elsewhere and builds none), rooms, notifications, "run now".

## Before a first submission (owed)

1. **Something a reviewer can do on one phone.** With no Hub, Home shows three explained empty
   screens and an editor that cannot save. That is guideline 4.2 before it is 5.6. No standalone
   function exists in shared code today (`ios-5-6-audit.md`, Home, H1).
2. **A demo realm with a reporting Hub**, and its sign-in details in App Review Information, so the
   reviewer's phone has devices: `review/notes.txt` marks the two places with `[OWED]`.
3. **A video** of the same steps on a phone in that realm, linked from the notes.
4. **`listing.json` and the captures in `screens.json`'s `planned`**, the age rating, the primary
   category, and the support page `web/apex/content/apps/home/support/` the support URL names.
5. ⚠ The description says a Hub's devices arrive through sync, which is turned on in Tenshu Control.
   Apple rejected Drive under 4.2.3(i) while its listing said it needed Control; whether this
   wording is far enough from that is not settled.

## Google Play only (store/home/play/)

> Home has no internet access of its own: it reaches your Hub and your other devices only through Tenshu Control.
- source: apps/home/home-android/src/main/AndroidManifest.xml — INTERNET `tools:node="remove"`; `<queries>` names Control
- source: apps/home/home-shared-ui/src/androidMain/kotlin/app/tenshu/home/di/HomePlatformClientModule.kt — every read and command goes over Binder to Control

## Deutsch (de-DE)

The German listings' privacy sentences (`play/de-DE/`, `de-DE/`). Each names the English claim it renders in
its `- translates:` line and cites that claim's sources. `check` holds the mechanics: every German
claim names an English claim that exists, the section renders the English Play listing's claims one
for one and in order (a dropped caveat fails), and a changed English claim flags its translation.
Whether the German says the same thing is review's job.

> Home hat keinen eigenen Internetzugang: Es erreicht deinen Hub und deine anderen Geräte nur über Tenshu Control.
- translates: "Home has no internet access of its own: it reaches your Hub and your other devices only through Tenshu Control."
- source: apps/home/home-android/src/main/AndroidManifest.xml — INTERNET `tools:node="remove"`; `<queries>` names Control
- source: apps/home/home-shared-ui/src/androidMain/kotlin/app/tenshu/home/di/HomePlatformClientModule.kt — every read and command goes over Binder to Control

> Deine Geräte, Automationen und ihre Aktivität werden auf deinem Gerät verschlüsselt, bevor sie hochgeladen werden.
- translates: "Your devices, automations and their activity are encrypted on your device before they are uploaded."
- source: docs/sync/threat-model.md — invariant I1 (confidentiality): realm data is sealed on the device

> Die Server von Tenshu speichern nur verschlüsselte Daten und haben nicht die Schlüssel, um sie zu lesen.
- translates: "Tenshu's servers store only encrypted data, and they don't have the keys to read it."
- source: AGENTS.md — House Rule 1: the relay sees ciphertext only
- source: docs/sync/threat-model.md — invariant I1

> Einige Fakten, die der Server zum Synchronisieren braucht, sieht er trotzdem: wie viel du speicherst, wie viele Geräte du hast und wann sie synchronisieren.
- translates: "The server can still see some facts it needs to sync: how much you store, how many devices you have, and when they sync."
- source: docs/sync/threat-model.md — asset A6 (metadata) and T-T-07 (metadata analysis)

### App Store only (de-DE/)

> Home fragt auf deinem iPhone nach keiner Berechtigung.
- translates: "Home asks for no permission on your iPhone."
- source: ios/home-ios/project.yml — no usage-description key and no capability beyond the Keychain and App Group
- source: ios/home-ios/Home.entitlements — keychain-access-groups and application-groups only; no HomeKit

> Ohne Speicherplan bleiben deine Automationen auf diesem Gerät.
- translates: "Without a storage plan, your automations stay on this device."
- source: docs/adr/0019-storage-capacity-gating.md — no subscription ⇒ zero relay traffic
