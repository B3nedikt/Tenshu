# iOS standalone first launch — any first-party app can create the realm

**Status: Draft v0.11 · 2026-12-11. S1–S4 built** (§9.3, §9.6–§9.10 are as-built): every route-1
app's first launch offers to set this phone up itself and goes straight in (v0.10: no phrase there,
it is Control's Turn on sync's first step, §9.10), and its sync strip
says the data is on this iPhone only while Control is absent; Control, installed later, adopts the
realm and owes two prompts. Next: resubmit Drive. Scoping doc, written after App Review rejected Drive under
guideline 4.2.3(i). v0.2 folds in a code-checked review (§10).

Relates to: [ADR 0022](../adr/0022-ios-forward-to-control-surface.md) §Decision 6 (the gate
this replaces), [ADR 0019](../adr/0019-storage-capacity-gating.md) (relay registration waits for storage),
[`ios-first-party-route-1-migration.md`](ios-first-party-route-1-migration.md) §4 (Decision C),
[`ios-drive-parity.md`](ios-drive-parity.md) §11.6,
[`onboarding-low-friction.md`](onboarding-low-friction.md) §4 (headless genesis).

---

## 1. Problem

App Review, Drive, guideline **4.2.3(i) Minimum Functionality**: *"Apps should be able to run
on launch, without requiring additional apps to be installed."* (Their note says "Tenshu
Drive"; the app they had to install was Tenshu Control.)

That is exactly what ADR 0022 §Decision 6 builds: an app Control never provisioned shows the
full-screen `ControlSetUpGate` → *Set Up Tenshu Control* → App Store. `RootView.recheck()` lands
on `.absent` whenever `DriveLocalRuntime.isProvisioned()` is false. Every route-1 app (Drive,
Photos, Calendar, Contacts, Maps, Timeline, Fit, Home, Mia) shares the gate, so every one of
them fails this guideline the same way. An appeal has no ground to stand on: Apple's exceptions
are hardware accessories, Watch companions and enterprise/MDM apps.

## 2. Goal

The user installs any first-party app and can use it straight away. Installing more apps adds
apps to the **same** realm, never a second one. Installing Control adds what Control is for:
account and storage (sync to the relay), other devices, recovery, settings. The realm, its keys,
the replica and the sync protocol do not change; what changes is **who may run genesis**, and
**where this device's identity is kept** (§4.2).

Non-goal: an "offline realm" later merged into a "real" one. §5 shows why no merge is needed for
the cases this covers, and names the one case that still needs one.

## 3. What already exists

Checked in code, 2026-12-10:

| Fact | Where | Consequence |
|---|---|---|
| Genesis is **local-first**: the realm is created and seeded into the shared SQLite replica with **no relay**; `StorageSyncGate` defers registration until a storage subscription. | `CreateRealmImplementation.kt`, iOS `PlatformProxyModule`, ADR 0019 | A realm on a phone with no account is already a normal, complete realm. "Offline mode" is not a new mode. |
| Every route-1 app runs the **production** proxy graph (`buildProxyModule()` + `buildPlatformProxyModule()`), `SyncManagerImpl` and the `CreateRealm` op included, with no per-op caller restriction. | `FirstPartyLocalRuntime` | Genesis code is already linked into every app. |
| Apps adopt the realm from one shared blob, `RealmKeyMaterial` (derived keys incl. the volume key, A4, A13, ownerId/deviceId, on-relay flag) in the `app.tenshu.shared` Keychain group — **never A9, never A1**. | `RealmKeyMaterialBridge`, `ControlSurface.publishRealmKeysToSharedKeychain` | Once the bridge is published, the minting app can run as an ordinary joiner. |
| All apps share one Keychain group and one App Group container (`group.app.tenshu.shared`). | `*.entitlements`, `*.device.entitlements` | "Already set up on this phone" is visible to every app. |
| Control's device identity is the whole `SecureStorageDelegate` its `SyncManagerImpl` reads — every `Keys.CUSTODY_SLOTS` entry: DEVICE_ID, DEVICE_SIGNING_KEY (A4), REALM_DEVICE_KEYS, RECOVERY_PHRASE (A9), UNLOCK/BIOMETRIC wrappers, OWNER_ID, the relay + funded latches, SEEDED_REALM_EPOCH, CONTENT_DESCRIBED_FROM_GENESIS — under service `app.tenshu.control.ios.secure-storage`, in **Control's own access group**. | `SyncManagerImpl.Keys`, `PlatformProxyModule.kt` (service), `IosSecureStorageDelegate` | ⚠ The real gap: a realm minted by Drive today would leave its identity where Control can never read it. §4.2. |
| `CreateRealm` writes a `Device{isAuthorized=true}` row naming the **minter's** A4 and deviceId. | `CreateRealmImplementation.kt` | Whoever adopts later must adopt *that* A4, or the phone ends up with two device identities. |
| `SecurityFrameworkKeychain` never set `kSecAttrAccessGroup`: adds land in the app's first (private) group, reads match every group the app can see. | `SecurityFrameworkKeychain.baseQuery` | Moving custody needs explicit group scoping. *(S1 added it.)* |
| The wrap key is never gated: `gateSecretBucket` is false everywhere, so it is `AFTER_FIRST_UNLOCK_THIS_DEVICE_ONLY`, and default onboarding is headless (A9 sealed under that key, no prompt). | `IosSecureStorageDelegate`, `PlatformProxyModule.kt:271`, `NewUserViewModel` | Sets the real security floor of §6. |
| Control's genesis generates A9 **silently** and never shows it. | `NewUserViewModel` (§4 flow) | With no account, the phrase is the only backup (§4.4). |
| Control's RG-1 reinstall gate fires when custody holds an identity and Control's own install sentinel (`UserDefaults`) is absent; its *start over* runs `wipeDeviceState`. | `ControlIosApp.swift` RG-1, `ControlSurface.hasResidentIdentity` | ⚠ Would misread an app-minted identity as a reinstall (§4.6). |
| An app whose bridge vanished deprovisions, and `purgeCustody` **wipes the shared SQLite replica first** (`wipeBeforeCustodyPurge`). | `RootView.recheck`, `FirstPartyLocalRuntime.purgeCustody` | ⚠ With no relay copy, a missing bridge destroys the only copy of the data (§4.7). The comment at `RootView.swift` saying the replica is untouched is wrong. |

## 4. Design

### 4.1 First app wins

On launch, every route-1 app (Control included) asks: **does this device have an identity?**
= the shared custody bucket (§4.2) holds OWNER_ID.

- **Yes, bridge present** → today's paths: an app adopts `RealmKeyMaterial`; Control lands on
  unlock/Home.
- **Yes, bridge absent** → re-publish the bridge from custody (§4.7), then as above.
- **No** → first-run setup *in this app* (§4.4).

The device identity belongs to the **device**, not to an app: one A4, one deviceId, one Device
row, whichever app minted it.

### 4.2 One custody bucket, shared

The **custody bucket** is Control's whole `SecureStorageDelegate` (every `CUSTODY_SLOTS` entry,
plus its wrap key), moved to the `$(AppIdentifierPrefix)app.tenshu.shared` access group under one
fixed service name. Not a subset: moving only "the master-key parts" leaves Control minting a
second A4 that no Device row names.

- **Control** binds its graph's delegate to the shared bucket. Otherwise unchanged.
- **In-app genesis** runs in a short-lived **custodian graph** over the shared bucket (the app's
  normal graph binds exactly one delegate — its per-app joiner bucket, `Config.secureStorageService`
  — so genesis cannot run there). The custodian graph runs `CreateRealm`, publishes the bridge,
  shuts down; the app then builds its normal joiner graph via `assembleBase(handedOffMaterial=…)`.
  So the app's runtime does change: it gains the custodian-graph step.
- **`SecurityFrameworkKeychain`** gains an explicit access group, used for every query on this
  bucket. ⚠ No fallback to an app-local item on `errSecMissingEntitlement` (as
  `ControlSessionProvisioner` does): a custody write that silently lands app-local recreates the
  lost-identity case. Fail instead.
- **Existing installs:** Control moves its bucket private → shared on upgrade by **copy, verify,
  then delete**, never delete-first; idempotent across a kill mid-move.

Rejected: a pending-handoff item that Control later moves into its private group. More states,
and "minter deleted before Control adopted" loses the identity.

### 4.3 The race: two apps' first launch at once

The claim is taken **at the `CreateRealm` call**, not at the chooser (or a loser would wait on a
human): `SecItemAdd` of a claim item carrying a random nonce, in the shared group.

- `errSecDuplicateItem` ⇒ someone else is minting: wait for custody + bridge, then adopt.
- The claimant re-reads the nonce **before each custody write and before publishing the bridge**;
  a mismatch aborts. That covers an app suspended (not killed) mid-genesis whose claim was taken
  over meanwhile.
- A claim with no custody behind it after a timeout may be taken over (new nonce).

### 4.4 First-run screens in a non-Control app

Replace `ControlSetUpGate`'s blocking screen with the setup chooser:

1. **Start fresh** — in-app genesis (§4.2), device protection by default as in Control.
   ⚠ *Superseded v0.10 (§9.10):* v0.2 showed the recovery phrase here, "the only backup". It is not
   one yet: with no account nothing has left the phone, so losing it loses the data whatever the
   phrase, and deleting the last Tenshu app deletes the replica with it. The phrase starts to restore
   something when sync is turned on, so **Control shows it as Turn on sync's first step**, and the
   app goes straight in.
2. **I already use Tenshu on another device** — v1: explain and route to Control (pairing lives
   there). The app still works at launch for a new user, which is what 4.2.3(i) asks. v2
   (optional): the joiner pairing wizard in-app.
3. **Restore from recovery phrase** — v1: route to Control, like (2).

⚠ Option 2/3 routing to Control is the review risk to watch: if the reviewer reads it as
"requires another app", v2 moves pairing into the shared surface too.

### 4.5 What "install Control → gain sync" really means

Technically sync is not gated on Control: a route-1 app encrypts and uploads itself once the
realm is on the relay. The gate is **relay registration**, which waits for an account / storage
subscription, and sign-up (`FreeAccountSignupViewModel`) and billing live only in Control. As
long as apps offer no sign-up, the product statement holds: *your apps work on this phone;
Control adds sync, other devices and backup.* Keeping commerce out of the apps also keeps
3.1.1 (in-app purchase) questions confined to Control.

The apps' not-syncing surface (ADR 0022 §Decision 5 banner) gets a new posture, never blocking:
*Saved on this iPhone only. Deleting the Tenshu apps deletes it. Install Tenshu Control to sync
and back up.*

### 4.6 Control's first launch on a device that already has a realm

Custody holds an identity ⇒ Control is a realm device: skip Welcome, land on unlock/Home. ⚠ But
RG-1 must not fire: today "identity present, Control's `UserDefaults` sentinel absent" means *the
Keychain outlived a delete*, and its *start over* wipes the device — here, the user's only copy.

Fix: move the install sentinel from Control's `UserDefaults` into the **App Group container**,
written by whichever app mints (and by Control on its own genesis/upgrade). The App Group is
deleted with the last Tenshu app while the Keychain survives, so "custody present, App Group
sentinel absent" still means exactly *reinstall after all apps were deleted*, and "custody
present, sentinel present" means *another app set this phone up*. Existing installs: Control
writes the App Group sentinel on upgrade when its `UserDefaults` one is set.

Then two prompts Control owes this user: **back up the recovery phrase** (since v0.10 the app never
shows it, §9.10) and **turn on sync**.

### 4.7 Teardown

Today an app whose bridge vanished deprovisions, and deprovision wipes the shared replica first.
With an app-minted, relay-less realm that is data loss from any transient absence (a migration, a
race, a reset elsewhere). New rule:

- **Bridge absent, custody absent** → deprovision as today (a real reset/sign-out).
- **Bridge absent, custody present** → not a teardown: re-publish the bridge from custody through
  a custodian graph (headless, since the wrap key is ungated, §6), then adopt.

A deliberate reset therefore clears **custody first** (then the bridge), so every app reads the
reset unambiguously. Open (§8 Q2): where "remove Tenshu data from this iPhone" lives when there
is no Control.

## 5. Merge — when it is and isn't needed

| Case | Merge? | Why |
|---|---|---|
| User installs Drive, then Photos, then Fit | No | Photos and Fit find the identity (§4.1) and adopt it. |
| Two apps' first launch at the same moment | No | §4.3 claim; the loser never wrote. |
| User installs Control later | No | Control finds custody (§4.2, §4.6). |
| Existing user (realm on Android) installs Drive first and picks **I already use Tenshu** | No | Pairing makes this phone a device of the existing realm. |
| Existing user picks **Start fresh** by mistake, adds files, later wants their Android realm | **Yes** | Two realms. ⚠ Not new: Control's own *Start fresh* has the same failure today. Mitigation is chooser copy; a real realm merge is out of scope. |

## 6. Security / threat model

Required amendment (House Rule 2): **this device's A4 custody and A9 move from Control's private
Keychain group to the shared first-party group.**

The honest increment: today, with headless onboarding and an ungated wrap key, Control can read
A9 with no prompt. After the move **every first-party app's process can silently read A9 and so
derive A1** — sign revocations and admissions, act as the realm's genesis device — not just
decrypt content, which Decision C already grants them via `RealmKeyMaterial`. A1 itself is never
at rest; it is derived from A9.

Two options for the amendment:

- **Accept** under Decision C: first-party apps are realm co-owners on iOS, one team, one
  signing identity; the extra power is A1 operations, and a compromised first-party binary
  already reads all content.
- **Gate** the shared wrap key (`BIOMETRY_OR_PASSCODE`): A9 then prompts in every reader. ⚠ That
  breaks headless genesis/background autoload (`onboarding-low-friction.md` §4) and the §4.7
  headless bridge re-publish, so it is a product change, not a hardening.

Recommendation: accept, and write the A1 consequence into A4/A9 explicitly. Unchanged: the relay
still sees ciphertext only (HR 1); no key leaves the device; the sync protocol is untouched.

## 7. Phases

| Phase | Scope | Size |
|---|---|---|
| S1 ✅ | Access-group-scoped `SecurityFrameworkKeychain`; Control's custody bucket in the shared group (`ControlCustodyKeychain`), with the copy-verify-delete move for existing installs (`CustodyGroupMigration`). Threat-model amendment (§6). | M — ships alone, invisible to users. |
| S2 | Custodian graph + in-app genesis behind the claim (§4.2, §4.3); deprovision only when custody is absent too (§4.7) — ⚠ must land with the first app-minted realm, not after; extract genesis/unlock setup from `:control-shared-logic` into something every app SDK can export; SwiftUI screens from `control-ios` into `ios/ios-onboarding`; phrase display. | L |
| S3 | Replace `ControlSetUpGate`'s blocking screen with the chooser (§4.4) in every route-1 app; "saved on this iPhone only" banner (§4.5). Amend ADR 0022/0025. | M |
| S4 ✅ | RG-1 sentinel into the App Group (§4.6; built in S2a); Control's adopt-on-first-launch path + backup/sync prompts (§4.6, §9.8). | S |

| S5 (opt.) | In-app pairing + recovery (§4.4 v2), if review pushes back on v1. | L — `PairingView` is ~1.1k lines. |

S1 left §4.6 and §4.7 to S2/S4 on purpose: while Control is the only app that runs genesis,
neither state they guard ("custody minted by another app", "custody present, bridge absent" outside
a Control forget) can arise. Both become reachable the moment S2 ships, so S2 cannot ship without
them.

Resubmit Drive after S1–S4. Every other route-1 app gets it through the shared surface.

## 8. Open questions

- **Q1** — *Decided v0.4 (§9.1):* neither. In-app genesis is the headless path only, which needs
  no view model from `:control-shared-logic`.
- **Q2** — "Remove Tenshu data from this iPhone" without Control (§4.7).
- **Q3** — *Decided v0.2:* in-app genesis shows the recovery phrase (§4.4). *Reversed v0.10
  (§9.10):* it does not; Control shows it before turning on sync.
- **Q4** — Android/desktop: same rule, or keep Control mandatory there? Google Play has no
  equivalent rule today; ADR 0025 governs. Out of scope until iOS ships.
- **Q5** — §6: accept or gate. Recommendation: accept.

## 9. S2 design (v0.4)

### 9.1 Genesis in an app is the headless path only

Control's default genesis (`NewUserViewModel.onUseDeviceProtection`) is a fresh BIP-39 mnemonic and
one `syncService.createRealm(phrase, deviceName)` call; the passphrase/Face ID lock is an opt-in on
top. An app does exactly the default, and nothing else: the lock stays a Control setting the user
can add later. So no view model moves, `:control-shared-logic` stays Control's, and the app holds
the mnemonic it generated, which is what §4.4 needs to show it. Q1 closed.

### 9.2 Every Control-only duty an app-minted realm needs

| Duty | Today | Without Control (S2) |
|---|---|---|
| Genesis over the custody bucket | Control's graph | the **custodian** (§9.3) |
| Declare the shared store `sqlite` (`SharedReplicaChoice`) | `ControlSharedReplica.runtimeModule` | the custodian binds through `ControlSharedReplica` too, so it declares. ⚠ Without this no app ever leaves the not-ready stand-in. |
| Publish `RealmKeyMaterial` (the bridge) | `ControlSurface.publishRealmKeysToSharedKeychain` | the same code, moved to `:tenshu-sdk-ios-core`; the custodian publishes after genesis and when the bridge is gone but custody is not (§4.7) |
| Install sentinel (RG-1) | Control's `UserDefaults` | an App Group file, written by whoever mints, and by Control (§4.6) |
| Forget / wipe the device | Control's `wipeDeviceState` | Control only (Q2 stays open). It now writes a **forget marker** first (§9.4). |
| Snapshot of a corrupt store (B.18) | Control's binding only | none. ⚠ Accepted: with no Control a corrupt store is wiped without a copy kept; recorded, not built. |
| Relay registration, account, commerce bridge | Control | none — by design (§4.5) |

### 9.3 The custodian (as built, S2b)

`StandaloneCustodian` in `:tenshu-sdk-ios-core`, over a short-lived graph of its own
(`FirstPartyLocalRuntime.assembleCustodian`), closed before it returns. The app calls it **before**
assembling its own graph, then takes its normal path (bridge present → adopt).

- **Assembly:** `buildProxyModule()` + `buildPlatformProxyModule()`, the proxy-init wait step, and:
  - **custody** = `ControlCustodyKeychain.sharedGroupDelegate`: the device's bucket in the shared group,
    never through Control's move into it. A write the group refuses throws, so custody is never written
    app-local (the lost-identity case);
  - **the SQLite store bound whatever the replica choice reads**, and declared `sqlite` once a store
    took the open, as Control does. Not through `ControlSharedReplica`: that also installs Control's
    corrupt-store snapshot exporter and binds the process's binding under Control's client id;
  - **this app's identity** on the realm (`platformPackageName` / `hostAppId`), not Control's.
- **`mint()`:** refuses when the bridge is there, custody is present (`IDENTITY_PRESENT`: republish
  instead) or a forget is under way. Otherwise claim (§4.3, `StandaloneClaim`: an add-only Keychain
  item, a live claim refused, one older than 2 minutes taken over) → a new BIP-39 phrase → re-check the
  claim → `createRealm` → re-check the claim (⚠ lost here ⇒ nothing published: another app may be
  minting) → publish the bridge → App Group sentinel → close → release. Returns the phrase, once.
- **`republish()`:** custody present, bridge absent, no marker, and no passphrase/Face ID wrapper →
  claim → assemble; the realm unlocks itself from the phrase in custody (`SyncManagerImpl`'s
  construction-time load) → publish → close. A wrapper means only Control can open it:
  `LOCKED_IN_CONTROL`, and the app says *Open Tenshu Control to unlock*.
- **Two graphs in one process** (custodian, then the app's): settled. The app's assembly gets the store
  the custodian opened (one runtime handle per path per process), and the custodian's graph is never
  handed to the host. Covered by `SharedReplicaBindingTest` and on the simulator.
- ⚠⚠ The claim is re-checked **before every custody write** (`ClaimGatedCustody`, the custodian's
  delegate): an app suspended mid-genesis (inside the Argon2 stretch, before its first write) whose
  claim was taken over meanwhile must never write over the winner's custody, and a check only before
  and after `createRealm` would let it (review of S2b). Bridge and custody are re-read once the claim
  is held, and a stale claim is deleted only if a re-read finds it unchanged.
- ⚠ `republish` re-reads custody just before publishing: Control's forget takes no claim, and one that
  began during the unlock wait must not get its identity back (§9.4).
- **Seen on a simulator with no Control (S2b):** Drive `-standaloneSetUp` → `MINTED` → Files; a plain
  relaunch adopts; Control installed afterwards opens the same realm with no reinstall screen
  (`sentinel=true identity=true landing=active`).

### 9.4 The forget marker

`wipeDeviceState` clears the bridge first and custody last, with a relay round trip (retiring the
device row) between. From S2 on, an app seeing *bridge absent, custody present* would republish —
**resurrecting the identity being forgotten.** So the forget writes a marker item into the custody
bucket before anything else and removes it after custody; an app that sees it treats the device as
being reset (deprovision as today, never republish). A forget interrupted mid-way leaves the
marker and the custody: the apps say *Open Tenshu Control to finish removing this iPhone*. A bridge
published by Control again (it is unlocked and in ordinary use) clears the marker: the forget was
abandoned, and a marker left beside live custody would turn the §4.7 guard off for good.

Two rules of the probe itself: a Keychain that cannot say whether the custody item exists (a launch
before first unlock) reads as *present*, never *absent*, so a failed probe never licenses a wipe; and
the apps read the bucket in the shared group directly, never through Control's move into it (S1),
whose probe item a second process could delete under Control's feet.

### 9.5 Slices

| Slice | Scope | Visible change |
|---|---|---|
| **S2a** ✅ | Bridge publisher into `:tenshu-sdk-ios-core`; App Group install sentinel (Control writes it beside `UserDefaults`, RG-1 reads either); forget marker in `wipeDeviceState`; deprovision guard in `FirstPartyLocalRuntime` (custody present + no marker ⇒ no purge, no store wipe). | None while Control is the only minter. |
| **S2b** ✅ | The custodian: claim, genesis, declare, publish, sentinel, republish. A DEBUG launch argument on Drive drives it on a simulator with no Control installed. | None in release (no UI calls it yet). |
| **S3a** ✅ | The chooser + phrase screens calling S2b, in all nine route-1 apps (§9.6). ADR 0022 §Decision 7. | The review fix. |
| **S3b** ✅ | "Saved on this iPhone only" strip (§4.5, §9.7). | A not-syncing posture. |

### 9.6 The first-run screens (as built, S3a)

- `StandaloneCustodian.setUp()` is the one call: republish when custody is present, mint
  otherwise. Each `<App>LocalRuntime.setUpStandalone()` calls it over the app's runtime.
  `StandaloneOutcome.route` reduces the outcome to what the screen does next (`phrase`, `ready`,
  `wait`, `locked`, `removing`, `failed`), because the shared Swift is compiled into every app
  target and imports none of their frameworks.
- `ios-onboarding`: `ConnectToControlView(…, setUpHere:)` is the chooser; without the closure it
  is the old forward-to-Control screen. *Start Using \<App\>* runs it; *Open / Get Tenshu
  Control* stays for joining and restoring (§4.4 v1).
- *Removed v0.10 (§9.10):* the in-app phrase screen (`RecoveryPhrasePrompt`, a full-screen cover at
  the host's root) and the `phrase` route.
- ⚠⚠ **A purge waits for a live claim** (`FirstPartyLocalRuntime.purgeCustody`,
  `StandaloneClaim.isLive`). A genesis reads `ABSENT` until its first custody write, and has bound
  and declared the store already; a host recheck in the same app (a scene-phase change), or
  another app holding stale adopted custody, would otherwise wipe the store under it. A dead
  app's claim stops holding anything up once it goes stale (2 min).
- Device protection: none at genesis, as §9.1 decided; the lock is Control's to add.
- German strings for both screens in all nine catalogues.

### 9.7 The standalone strip (as built, S3b)

- `RealmStorageSurface.observeStrip(controlInstalled:)`: *no plan* with Control **not installed**
  is a strip of its own, key `this_iphone_only` — *"Saved on this iPhone only. Deleting the Tenshu
  apps deletes it. Get Tenshu Control to sync and back it up."* — information tone, with a *Get
  Tenshu Control* button to Control's App Store page (none while the store id is unconfigured).
  With Control installed nothing changes: *no plan* and *Set up storage*, into Control.
- ⚠⚠ "Not installed" is `canOpenURL("tenshu-control://…")` false, which means *absent* only because
  every route-1 app declares `tenshu-control` in `LSApplicationQueriesSchemes`. An app without that
  entry would tell its owner to install an app they have (ADR 0025's tri-state presence).
- Presence is read once per observation (each return to the foreground), so installing Control and
  coming back turns the strip into *no plan*.
- Control's App Store URL moved into `ios-storage` (`ControlAppStore`), which every app compiles,
  Control included; `ios-onboarding`'s `Control.appStoreURL` forwards to it.
- ⚠ Not covered: *locked*, *device unrecognised* and *needs attention* still say *Open Control*. None
  of them arises on a phone no Control ever touched; a phone whose Control was deleted after use is
  §4.7's teardown, not this strip.

### 9.8 Control on a phone an app set up (as built, S4)

- The adopt path needed nothing new: RG-1 already reads either sentinel (S2a), so Control's first
  launch on an app-made realm is `sentinel=true identity=true landing=active -> normal`, straight to
  Home (no Welcome, no reinstall gate). Seen on a simulator in S2b and again here.
- ⚠ The **one-shot moment** is RG-1's new branch: App Group sentinel set, identity present, Control's
  own sentinel absent. Control arms the two prompts (`StandalonePrompts`) and writes its own sentinel
  in the same step, so the branch fires once. Seen: first launch logs `prompts armed`, the next does
  not.
- Home's first section, *Finish setting up*: **Back up your recovery phrase** (the existing
  `RecoveryPhraseScreen`, behind its re-auth) and **Turn on sync** (the existing `ServicesView`).
  Each row goes once the user has been to its screen and come back; *Hide* clears both, and so does
  Forget this device (a new identity after it owes none). Control's own `UserDefaults`, nothing in
  the realm. ⚠ v0.10 changed *Hide* and the phrase row, §9.10.
- ⚠⚠ The rows navigate **by value**, with the destinations registered on Home's list outside the
  section's condition. A `NavigationLink(destination:)` row would pop its own screen the moment the
  row cleared (the review of S4 caught it before it shipped).
- ⚠ The same branch also fires for Control reinstalled beside an app that stayed (its identity, its
  realm, possibly a plan already): the prompts are then redundant, never wrong. Telling the two apart
  would need a "minted by" mark in custody, a new custody slot for a cosmetic gain.
- Seen on a simulator (Drive set the phone up, then Control): the section renders under *Recent
  Events*; *Turn on sync* opens Storage and it stays up; back on Home only the phrase row is left;
  the phrase screen stays up too, and back on Home the section is gone.

### 9.9 Fixes from the whole-track review (as built)

A second independent review read S1–S4 as one system and found three paths the per-slice reviews
could not see. All three are closed:

- ⚠⚠ **Two identities through Control's own onboarding.** Control sitting on Welcome while Drive set
  the phone up kept reading "no realm": its `SyncManager` reads the custody once, when it is built.
  Start fresh, a recovery or a pairing would then write a second identity over Drive's in the shared
  custody and publish its bridge over the one the apps adopted, stranding Drive's data. Two halves:
  - RG-1's probe, whenever custody holds an identity the manager has not loaded, starts the
    construction-time load again (`SyncManagerImpl.loadPersistedIdentity`, through
    `ControlSurface.adoptResidentIdentity`), in the background as at a cold start (a running load is
    joined, not doubled). ⚠⚠ Not keyed on the landing key: that reads the owner id from the slot
    when the session has none, so it already says `active` for Drive's realm with no keys loaded
    (the stand-in review of the fix caught the first version keyed on `first_time`, which never
    ran). Control's own sentinel was written on Welcome, so §9.8's branch did not fire: when Control
    was on Welcome, the adopt arms the two prompts itself (the app showed the phrase once). Control's
    own genesis or recovery, between its custody write and its keys, is not taken for an app's
    (`GenesisGuardedSyncRepository.running`).
  - ⚠ An identity the manager cannot load (a joiner payload that does not decode, a phrase
    `initialize` refuses) would leave Welcome with every route refused. On Welcome the probe waits
    for the load (`residentIdentityLoaded`; a cold launch never waits) and routes a failed one to
    RG-1's gate. Its *Start fresh* is the way out, behind its confirmation; ⚠ it wipes the shared
    store, so an app still working from its own bridge loses its data on this phone. The reload
    catches a refused phrase (`loadPersistedIdentity(contained = true)`); the construction-time
    load is unchanged.
  - Behind it, `GenesisGuardedSyncRepository` refuses a new realm, a recovery and both ways of
    joining by pairing while the custody holds an identity, and a new realm or a recovery holds the
    standalone claim for its run (so no app mints, takes over or purges meanwhile: the reviewer's
    smaller variant). ⚠ "Holds an identity" means one Control's own manager does not hold: a
    genesis writes custody before its relay step, which can fail and be retried. ⚠ With no shared
    group resolved (S1's move did not happen), Control's custody is its own and takes no claim: the
    claim lives in that group and could only be refused, which would fail every genesis. ⚠ Pairing is checked only when it starts: its wait can outlast the claim's stale
    time, and so can a new realm's or a recovery's relay step before it writes custody. An app
    minting in one of those waits is the window left; it needs the user to start Drive's setup in
    the middle of setting up Control. ⚠⚠ Pairing's commit (`PairingKeyInstaller`) then discards
    the realm it supersedes, so the app's data is not merely stranded. The planned fix takes the
    claim at each identity commit and gates the writes on it (tracked separately).
- ⚠⚠ **A returning user stuck with no Control.** Deleting every Tenshu app takes the App Group (and
  its `replica.choice`) but leaves the bridge and custody in the Keychain. Drive reinstalled alone is
  provisioned at once, so neither custodian path runs, and it waited on the stand-in for good. Now a
  provisioned app that reads `UNDECLARED` with Control not installed binds the store and declares it
  itself (`FirstPartyLocalRuntime.declaresForControl`), as the custodian does at a genesis. `reset`
  (Control's forget) and an installed Control still mean wait.
- ⚠⚠ **RG-1 offering to start over from an app's data.** The App Group sentinel was written only by
  mint and republish. An app that adopted a bridge left in the Keychain wrote none, so Control,
  installed later, saw an identity under no sentinel and offered *Start fresh on this device*, which
  wipes the shared store: the only copy of an app-made realm. Now every adoption writes the sentinel
  (`assembleBase`); a mint writes it before its first custody write, and a republish before the
  bridge, so a run killed part-way leaves no realm under no sentinel.
  - ⚠ **A deliberate change to RG-1:** after every Tenshu app was deleted with the identity left in
    the Keychain, Control is now offered the reinstall gate only if it is the first app back. Any
    app launched first adopts the identity (it always did, from the bridge) and writes the sentinel,
    so Control then adopts it too, whether the realm was the app's or Control's, and even if the
    device was revoked meanwhile (that surfaces as revoked, not as the gate). Once an app is using
    the identity, starting over from it would wipe that app's data.

Not changed: the reviewer's fourth item (an app minting during Control's S1 move, rare and only on an
upgrade from a pre-S1 Control) and fifth (redundant prompts, §9.8).

### 9.10 The recovery phrase moves to Turn on sync (v0.10, as built)

An app-minted realm with no account exists on this phone only: losing the phone loses the data, and
deleting the last Tenshu app deletes the replica, whatever the phrase. So the app's first launch
showed a phrase that restored nothing yet, under copy saying it was "the only way to get your data
back" (App Review reads that screen; the maintainer's call, 2026-12-11). Now:

- `StandaloneOutcome` carries **no phrase**, and `MINTED` routes `ready`: the app goes straight in.
  The words stay in custody (A9) and never pass through an app's memory, a small gain over v0.2.
  `SetUpHereResult` is the route alone; the screen, its holder and its strings are gone from all nine
  apps.
- ⚠⚠ **Control's sign-in past onboarding goes through `TurnOnSyncFlow`, never `SignInView`
  directly.** Until `StandalonePrompts.phraseAcknowledged` is set, the flow shows the phrase first
  (behind the re-auth) and offers *I've saved it* only once the words have been on screen, or once
  custody holds none (`residentPhraseState() == "none"`, a joiner; a read that merely failed keeps it
  disabled). ⚠⚠ Keyed on that record, **not** on the Home row's armed flag: RG-1 notices an app's realm
  only on Control's first launch over it, so a Control that already ran (left on Welcome, killed, then
  an app set the phone up) cold-launches into it unarmed (review of v0.10). Control's own genesis sets
  it on *I've saved it*; *I'll do this later* leaves the step owed. Forget this device clears it. The one sign-in entry past onboarding
  is `ServicesView`'s; Home's *Turn on sync* row leads there.
- ⚠⚠ *Hide* hides the section and drops the sync row, but **never clears the owed phrase**: hiding a
  Home section must not skip Turn on sync's first step. Forget this device is `reset()`, which clears
  everything. The phrase row now counts only once the words were on screen, not on any visit.
- ⚠ The store texts and review notes of the 1.0.1 builds still describe the phrase at first launch;
  they change with the release that carries this (`store/<app>/`, `app-store-release.md` §5).

### 9.11 Drive shows what needs sync and says why (v0.11, as built)

Every kind of Drive sharing (Share Link, folder Share and its invites) and Photo Backup goes through
the encrypted copy on the relay, so it needs sync, and a plan comes only through Control.

⚠⚠ **Shown and explained, never hidden.** v0.10 hid them on a phone with no Control and no plan, and
App Review rejected that build under guideline **5.6** (*"features that appear to have been
intentionally hidden during the review process"*, 2026-12-11): the reviewer's clean device is that
phone, the listing names the features, and the review notes said they "do not appear". As built:

- *Share*, *Share Link* and a folder's toolbar share button are always offered. Without a plan,
  Share Link's sheet and folder Share's alert say that sharing needs sync and that it comes with
  Tenshu Control (the two-variant copy: *Open* where Control is installed, otherwise a free app).
- Settings' *Photo Backup* is always shown. Without sync its switch is off and disabled, with a line
  saying it needs sync (it asked for full library access, then sat at *Paused*). `SyncAvailability`
  decides only that switch: Control installed, or a plan confirmed (`observeHasPlan()`, ⚠ not the
  strip's key, which shows one problem at a time).
- Settings' *Connection* says *Saved on this iPhone* rather than "Connected through Control", with
  *Get Tenshu Control* (store id permitting) in place of a dead *Open Tenshu Control*.
- ⚠ The review notes describe the features as present and explained, never as absent.

### 9.12 Control uninstalled after sync was on (traced, not device-tested)

Traced from code on 2026-12-11, after a device check found Share still working with Control gone.
⚠ The expiry half has not been run on a device.

- **Sync goes on.** Every route-1 app runs its own sync engine (`FirstPartyLocalRuntime`): it pushes
  and pulls with the device key from the shared keychain, and reads the plan Control saved in the
  shared store at each foreground. Uninstalling Control leaves the App Group and the keychain items
  while any Tenshu app remains, so Share Link and folder Share keep working. By design (A4, Decision C).
- **The plan is renewed only by Control.** The personal plan record is minted by Control's
  `CommerceEntitlementMintClient` over Control's own commerce session; a co-resident app's own client
  is never signed in, and it reads the bridged session (`CommerceSessionWiring`) for the shared-realm
  allowance only. Record windows: a paid plan's lasts `DEFAULT_ENTITLEMENT_TTL_HOURS` (168 h); a free
  account's `FREE_ENTITLEMENT_WINDOW_MS` (ten years).
- **So a paid plan without Control lapses to Free within about a week.** Past `validUntil` the relay
  floors the record to the free limit (`RelayEntitlementVerifier`), and so does the device
  (`entitlementToFigures`). Under the free limit nothing changes; over it the strip reads *Storage
  full*, pushes stop, nothing is deleted, and sharing shows its *Storage full* alert. The bearer
  token (72 h) needs no renewal here: an app has none, and a write without it carries the record proof.
- ⚠ A **shared folder's** allowance has no free floor: past its window the relay stops that realm's
  writes and keeps it readable (`RelayEntitlementVerifier`). An app can renew it from the bridged
  session, which slides up to `DEFAULT_SESSION_TTL_HOURS` (720 h) per use but never past the
  session's absolute lifetime; after that only a sign-in in Control renews it.
- The strip's button follows Control's presence: with Control installed it opens Control (*Manage
  storage*, *Open Control*); without it, any strip whose answer is in Control offers *Get Tenshu
  Control* (its App Store page), and no button while the store id is unset. Reinstalling Control
  renews the plan at its next start. Not a review path (a clean device never has a plan).

### 9.13 A realm with no plan sends no file content (as built, 2026-12-22)

Seen on the simulator on 2026-12-22 (Photos, no Control, no account, production relay): the
scheduler held its pushes, and each photo added still `PUT` its ciphertext, file and every thumbnail
class, from inside `UploadFile`. The relay refused each one (`401`, or a dropped connection).

- **Why.** ADR 0019's gate sat in `SyncScheduler` alone. The upload's own content emit
  (`SyncObserver.emitFileContentOwned`) knew the network rule, a full realm and a waiting plane, and
  nothing about the plan.
- **Now.** `SyncObserver` takes the same gate (`personalPushGate`, the `storageGate` handed to
  `initSyncService`). While it is shut, personal content is journalled and nothing is sent: no
  upload, no repair, no small piece, no revive, no describe. The op returns as soon as the bytes are
  local. The scheduler's content drain, already inside the push gate, sends the journal on the first
  tick after a plan is bound. *Upload over mobile data* does not pass it, and is kept for that tick.
- ⚠⚠ **An ensure journals too** (`ensureContentOnRelay`). A thumbnail minted on view and a mail
  piece reach the relay through an ensure alone, and both callers record the piece as handled
  whatever it answers, so an ensure that left nothing would lose them for good.
- ⚠ **Nothing wakes the scheduler when the gate opens.** The journal goes on the next tick: a local
  save, a foreground, or the poll (30 s). On a device with a plan the gate is shut only until the
  storage figures load (milliseconds at an unlocked start, up to about a second after an unlock),
  so an upload made in that window waits for that tick where it used to go inline. Blocks already
  waited the same way.
- **Asking** (a manifest read, a presence check) follows the pull rule: held only while the realm was
  also never registered at the relay. The answer is then `UNKNOWN`, never `ABSENT`, so no caller
  deletes or re-mints on it.
- **A shared folder's inline upload is not held.** Its owner funds it, and the gate asks about the
  personal realm only. ⚠ Its *journalled* content (a failed or Wi-Fi-deferred upload) still waits:
  the scheduler runs the one content drain inside the personal push gate. Open.
- ⚠ **Not held: `OnDemandResolution`'s reads.** It fetches a manifest by content id for any content
  whose bytes are not local, which in a realm with no plan is a thumbnail class not minted yet: one
  small `GET` the relay refuses, after which the class is minted here. No file bytes leave. It has
  no gate to ask (`OnDemandResolutionImpl` is built without one); open.
- Android and desktop share the path. With Control installed and no plan they made the same refused
  uploads; they now journal the same way, and *Local only* reads as before.
- Pinned by `SyncSchedulerGateTest` (held, then sent once the gate opens),
  `EnsureContentOnRelayTest` (nothing asked or sent) and `MultiRealmFileContentEmitTest` (a shared
  realm's content goes).

### 9.14 The standalone strip can be closed (as built, 2026-12-27)

Maintainer, 2026-12-27: someone who wants one app and no sync should not read the strip on every
screen for good.

- *Saved on this iPhone only* has a close button. Closed, that app does not show it again
  (`RealmStorageSurface.dismissStandaloneNotice`, the app's own `UserDefaults`): each app says it
  once, and deleting the app forgets the answer.
- ⚠⚠ **Only this strip.** It is a notice about a phone that works. *No plan* with Control
  installed, *Storage full*, *locked* and the rest are problems with sync and cannot be closed
  (`stripCopy`, pinned by `RealmStorageStripTest`). Installing Control turns a closed notice into
  *no plan* at the next foreground, as §9.7 has it.
- Closed is silence, not *no plan*: that strip's button opens a Control that is not there.
- What needs sync still says so where it is used (§9.11), closed or not.
- ⚠ Only Drive's Settings repeats the fact (*Connection: Saved on this iPhone*). In the other apps a
  closed notice leaves no place that says the data is on this phone only; the maintainer left a
  Settings line for them out (2026-12-27).
- The sync capsule yields to the strip only while the strip shows: it reads the same
  `observeStrip(controlInstalled:)` decision, so a closed notice leaves the capsule free.
- The close button is drawn at 28 pt and tappable at 44 pt, so the bar keeps its height.
- ⚠ Not run on a device or the simulator.

## 10. Review log

- **v0.2 (2026-12-10)** — an independent code-checked review (Codex was quota-limited) found: the
  custody bucket must be all of `CUSTODY_SLOTS`, not "master-key wrappers" (two-A4 risk); RG-1
  would wipe an app-minted realm; the wrap key is ungated, so §6's floor was overstated;
  `SecurityFrameworkKeychain` has no access-group scoping; the claim needed a nonce at
  `CreateRealm`; deprovision wipes the replica; Control never shows A9. All folded in above.
- **v0.3 (2026-12-10)** — S1 built. §4.6's sentinel and §4.7's deprovision rule moved to S4/S2
  (§7 says why). S1 as built: `ControlCustodyKeychain` resolves the bucket's group once per process
  via `CustodyGroupMigration` (probe the shared group, copy every item, verify, then delete the
  originals; anything short of that answers "no group", the pre-S1 behaviour). A grouped
  `SecurityFrameworkKeychain` throws on a failed add instead of dropping it.

- **v0.10 (2026-12-11):** the phrase moved to Control's Turn on sync and Drive hides what needs sync
  without Control (§9.10, §9.11). Review: Turn on sync's step was first keyed on RG-1's armed flag,
  which a Control that already ran never sets over an app's realm (fixed: `phraseAcknowledged`); a
  failed phrase read passed as a joiner (fixed: custody's own answer).
- **v0.11 (2026-12-11):** App Review rejected Drive under 5.6 for v0.10's hidden sharing; §9.11 now
  shows and explains instead.
