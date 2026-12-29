# Settings topics: an app sends the user to the right setup page

**Status:** v0.11, accepted 2026-11-24. **ST-1 to ST-7 are built (§11–§17).** Every planned phase has shipped.
**Date:** 2026-11-22
**Extends:** [`control-cross-app-open.md`](control-cross-app-open.md) (the delivery this reuses)
**Depends on:** [`inference-service.md`](inference-service.md) IN-D3/IN-D10,
[`ios-control-offline-maps.md`](ios-control-offline-maps.md),
[`desktop-basemap-renderer.md`](desktop-basemap-renderer.md),
[`ios-apple-maps-option.md`](ios-apple-maps-option.md)

## 1. The problem

An app often knows what the user needs and cannot supply it. Fit has a route and no map region.
Photos has a feature whose model is not installed. Today the best it can do is say so, or open
Control's front page and leave the user to find the setting.

The goal: **one tap from "this needs X" to the page where the user can get X, and Back returns them
to where they were.** The same mechanism should serve maps, models, storage and later settings.

## 2. The design in one paragraph

An app calls the existing `openTarget` with a new kind of `DataId`, a **settings topic** such as
`maps.offline` or `models.capability/petRecognition`. The platform resolves the topic to whichever
app owns that setup page **on this device**, opens that page and shows the user what would happen.
The calling app never starts the download and never changes a setting. It finds out what the user
did by watching the state it already observes.

## 3. What exists today

| Piece | State | Used here? |
|---|---|---|
| `openTarget`, `HandlerTable`, installed-app check | Shipped on Android, desktop and iOS | Yes, unchanged in shape |
| Delivery: IPC push, Android launch ticket, desktop launch, iOS URL | Shipped | Yes |
| Typed refusals (`OpenTargetUnavailable`) | Shipped | Yes |
| Back returns to the sender (CO-D11) | Shipped for row handlers | Yes, Control must adopt it |
| Control's `EXTRA_DEEPLINK` on Android | Three fixed pages, strings copied between modules | Replaced (ST-6): only Control's own notifications use it now |
| `tenshu-control://` on iOS | ⚠ **Opens Control only.** `control-ios` has no `onOpenURL`, so `services` and `setup` land on the same screen | Not relied on |
| Control pages: `OfflineMaps`, `Models`, `ModelFeature(capabilityId)` | Shipped in Compose Control | Destinations |
| iOS model management | ⚠ In **Photos** (`ios/photos-ios/Sources/ModelsScreen.swift`), not Control | iOS destination |
| iOS map regions | ⚠ Per-app management, led by Maps' picker. Control on iOS has no map surface | iOS destination |

## 4. Decisions

### ST-D1: the address is a topic, not an app and not a screen

This keeps CO-D1's rule. "Control opens the page" is true on Android and desktop and **false on
iOS**, where models live in Photos and regions are per-app. A caller naming Control would be wrong
on one platform and would compile everywhere. A caller naming a topic stays correct.

A topic is also not a `Destination`: those are Control's private navigation types, and exposing them
would make every internal screen move a cross-app contract.

### ST-D2: a closed allowlist in shared code

Topics are declared once, in `:core-common` beside `HandlerTable`:

| Topic | Android / desktop | iOS |
|---|---|---|
| `maps.offline` | Control → Offline maps | Maps' region picker, see ST-D6 |
| `maps.offline/<regionId>` | Same page, that region highlighted | Same |
| `models` | Control → Models | Photos → Models |
| `models.capability/<id>` | Control → that feature | Photos → that feature |
| `storage` | Control → Services | Control's root, until it routes URLs |

⚠⚠ **Never on the list:** recovery phrase, pairing, device removal, account deletion, keys, app
permissions, or anything else where landing a user on the page is itself an attack aid. An unknown
topic is refused with `NO_HANDLER`, the same answer as a topic this build does not know.

### ST-D3: pages, not arbitrary preference ids

The original idea was "give it a preference id". Most preferences have no page of their own, and
accepting any id would let a caller aim at every setting. So a **preference that wants to be
reachable declares a topic**. Adding one is a line in the table, and the review of that line is the
security review.

### ST-D4: an app asks, the owner's page acts

⚠⚠ **No topic downloads, enables or consents to anything on arrival.** The page opens with the
relevant row in view, showing size, network and what the feature does. The user's tap there is the
action.

This is not caution for its own sake. IN-D10 makes Settings → Models the only route by which a model
reaches a device, and IN-D3 requires two separate consents with absence meaning no. A cross-app call
that set either one would let any app consent on the user's behalf.

### ST-D5: no result callback

The caller observes installed regions or models, as it already can. That handles every real ending:
the user downloads now, cancels, leaves and returns tomorrow, or finishes on another device. A
callback could report only the first of these and would need holding across process death, which
CO-D8 rules out.

### ST-D6: a topic with nothing useful behind it is refused, not opened

- **Windows maps:** no renderer existed when this was decided, so downloading a region changed nothing on
  screen, and `maps.offline` is **unrouted on Windows**. ⚠ A renderer shipped on Windows x64 on 2026-12-24
  (`desktop-basemap-renderer.md` §11): routing the topic there is owed, not done. macOS has MapLibre and is routed.
- **iOS maps from Fit or Timeline:** each app keeps its own install index, so whether a download made
  in Maps serves them must be **proven on a real device** before this route ships. Until then, the
  honest iOS answer may be a picker inside the calling app.
- **A device without the owning app:** the existing `NOT_INSTALLED_HERE` refusal, with the existing
  Control or store route.

### ST-D7: Control becomes a handler, and a locked Control still works

Control has never been a `HandlerTable` target. It needs the receiving half: a launch or a push must
reach its navigation, including when it is **locked or not yet onboarded**. The topic waits through
unlock in memory and is dropped on process death (CO-D8), and the user simply lands on Control's
home. ⚠ As built (§11), the topic reaches Control in-process, not on the launch intent, so this path
never `recreate()`s. Since ST-6 no other app sets `EXTRA_DEEPLINK` (§16).

## 5. The call

```kotlin
// A tap on "Download map for this area"
when (opener.open(SettingsTopic.offlineMaps(context, regionId))) {
    OpenTargetResult.Delivered, OpenTargetResult.LaunchRequested -> Unit
    is OpenTargetResult.Refused -> showReason()
    OpenTargetResult.Unreachable -> showOpenControl()
}
```

`SettingsTopic` builds a `DataId.StringDataId` of a new type. No new operation is added. ⚠ Whether
that touches the pinned schema shape is for `SchemaShapeBaselineEnforcementTest` to answer in ST-1.
If it does, House Rule 9's bump and migration apply.

⚠ **Version skew:** an older Control answers `NO_HANDLER`. Callers must treat that as "use the plain
Open Control route", never as "this feature does not exist".

## 6. Worked flows

**Fit on Android, no region.** Workout map → *Download map for this area* → Control's Offline maps
with the region in view, size and Wi-Fi state shown → user taps Download → Back → Fit. Its region
observation picks up the install and the map appears.

**Photos on Android, pets.** People and pets → *Set up pet recognition* → Control's feature page →
user turns on the realm and device switches, and the page offers the model → Back → Photos shows
progress or the feature.

**Photos on iOS, pets.** The same tap resolves to Photos' own Models screen. No app switch.

## 7. Onboarding

⭐ **Decided by the maintainer, 2026-11-22: pet recognition may be offered in onboarding as a neutral,
unticked choice.** This amends `photos-pets.md` PT-D2.

The earlier bar was IN-D3's argument about face clustering, applied to pets in one sentence. That
argument is sound for faces: many people refuse them, other people's faces are processed, and the
legal position is a counsel item. It does not carry over, because PT-D2 itself says pet data is not
sensitive, and because **asking is not defaulting**. An unticked, skippable choice leaves the
capability off until the user acts.

The onboarding row must:

- be **unticked**, with skipping as easy as choosing, and no copy that argues for it;
- state the **download size** and the **battery cost** of the first indexing run before the choice;
- lead to the same two consents (realm and device), so choosing it writes nothing by itself until the
  owner's page confirms it (ST-D4).

*(Superseded: the flag is `true` since OB-4, by the maintainer's amendment below.)* The flag stayed `false` until the feature could deliver what the row promises. On a real device,
four photographs of one dog produced an empty People & pets (`photos-pets.md` §11.1), because
PT-D11's safe 0.85 cut leaves such animals ungrouped. Promoting that at first run would show a new
user a feature that appears not to work. Flip `PET_RECOGNITION` to `offerableInOnboarding = true`
when **both** hold:

1. PT-5a's *"Are these the same pet?"* has shipped and passed M7 (`photos-pets.md` §11.3).
2. The cross-day re-measurement PT-D11 owes shows no automatic merge (§10.8).

⭐ **Amended 2026-12-17 ([`photos-feature-onboarding.md`](photos-feature-onboarding.md) OB-D5):** gate 2 is
dropped by the maintainer; 0.85 stays and changes only if real users report wrong merges. Gate 1 stands.
⭐ **Amended again 2026-12-18 (maintainer): pets ship in OB-4 before M7's second half runs.** Its local run follows; if it moves 0.65 / 0.05, only `PetCandidateRules.BestGuess` changes. The flag is `true` (`photos-feature-onboarding.md` §17).
Face clustering joins onboarding as an unticked row there (OB-D4), which supersedes the line below.

⚠⚠ **Face clustering stays out of onboarding.** Its flag is not part of this decision.

The property still gates the mechanism: onboarding may build topics only for
`InferenceCapability.offerable`, and a test pins that a non-offerable capability cannot appear there.

## 7a. Choosing the map at first use

**Direction from the maintainer, 2026-11-23:** on Apple platforms, a map-using app offers both maps as
alternatives and names the consequence plainly: data protection against the native Apple look. This
**amends** `ios-apple-maps-option.md` §4, which argued against any onboarding choice. D1 still holds:
anyone who skips the question stays on Tenshu Maps.

### What each choice really costs

| | Tenshu Maps (MapLibre) | Apple Maps |
|---|---|---|
| **Who sees which area you view** | Our tile host, as a coarse pattern with your IP. **Nobody** once the region is downloaded | Apple, whichever place, trip or workout you open, and when. Downloading a region does not change this |
| **Offline** | Yes, for downloaded regions | No |
| **Look and coverage** | Our style, where a region exists | Native, worldwide |
| **Extra storage to choose it** | None up front. Streamed tiles use a bounded cache (50 MB per desktop app, 128 MB on Android) | None up front. The OS manages its own shared map cache |
| **App size** | The engine ships in the app | ⚠ **Saves nothing**: the engine still ships, because Tenshu Maps must stay available |

⚠ So "Apple Maps takes no space" is true and is **not a difference worth advertising**. Neither option
needs a download. The real trade is privacy and offline against coverage and familiarity.

⚠⚠ **The copy must not call Tenshu Maps "fully private" or "offline" while it streams.** That is false
until a region is downloaded (T-MR-03). The attribution chip had the same problem; it no longer
claims "Offline".

### The screen

Two equal cards, **nothing preselected**, and a quiet *Decide later* that means Tenshu Maps:

> **Which map should Fit use?**
>
> **Tenshu Maps.** *Better for your privacy.* Apple never sees where you look. Our map server sees only
> the rough area, and nothing at all once you download it. Works offline after a download.
>
> **Apple Maps.** *The familiar look, everywhere.* Apple sees which places, trips and workouts you open,
> and when. Needs a connection.
>
> You can change this in Settings at any time. This applies in this app only.

German:

> **Welche Karte soll Fit verwenden?**
>
> **Tenshu Karten.** *Besser für deine Privatsphäre.* Apple sieht nie, wo du hinschaust. Unser
> Kartenserver sieht nur die ungefähre Gegend und nach einem Download gar nichts mehr. Funktioniert nach
> einem Download offline.
>
> **Apple Karten.** *Der vertraute Look, überall.* Apple sieht, welche Orte, Fahrten und Trainings du
> öffnest und wann. Braucht eine Verbindung.
>
> Du kannst das jederzeit in den Einstellungen ändern. Das gilt nur für diese App.

### Rules

- **Apple platforms only.** Android has no election (`ios-apple-maps-option.md` §9 Q4). Windows has no
  Apple map. Those apps never show the question.
- **Per app, device-local, revocable** (D3, D9, D10). No request reaches Apple until the user picks it.
- **Asked when it can mean something.** §4's strongest objection was that onboarding "asks cold", with
  no data to judge. Fit has an onboarding flow and can ask there. Timeline and Maps have none, so they
  ask **the first time a map would draw**, with the real place or route behind the question.
- **No nudge.** Equal size and weight, no recommended badge, and the benefit of each named in its own
  terms. *Decide later* does not ask again on every launch, and Settings stays the way back.
- **Failure is honest.** If Apple is chosen and its map fails, the surface says no map is available.
  It does not silently switch engine.

⭐ **Decided by the maintainer, 2026-11-23: an elected Apple Maps also draws full-screen maps.** One choice
must mean one map. That path has shipped on macOS and iOS, as built in `ios-apple-maps-option.md` §8.6.
✅ The full-screen map was opened on iOS at runtime before the first-use choice shipped (§17).

### Full-screen Apple Maps on macOS: spike record (2026-11-23)

This table records the spike that justified the build. The current behaviour is in §8.6 of the Apple Maps
design.

**Passed with conditions.** A throwaway harness, with synthetic public routes and no Tenshu data, ran a
real `MKMapView` as a child `NSView` of the Compose window's content view, through a small Swift dylib
over FFM. A borderless child window also worked but adds a second window to manage. `SwingPanel`/JAWT
was rejected unbuilt, because its surface exposes a `CALayer` and MapKit needs a real view.

| Check | Result | Evidence |
|---|---|---|
| Map, `MKPolyline`, Compose top bar and Back | Works | Observed |
| Drag and double-click | Work | Observed |
| Two-finger scroll and pinch | ⚠ Not proven: synthetic scroll did nothing, pinch cannot be synthesised | **Needs a real trackpad** |
| Move, resize, full-screen, return | 0.00 pt error, never covers the top bar, removed on leave | Observed. Live drag and mixed DPI untested |
| Apple logo and Legal | Visible. Legal resolved Apple's page 5/5 in isolation, intermittently in one long run | **Needs a real click** |
| Light and dark | Correct | Observed |
| Consent | No bridge and no `geod` traffic before election, none after revoke | Observed, no packet capture |
| Hardened runtime, library validation | Works, and an ad-hoc bridge is refused | Observed. Notarization untested |
| App Sandbox | Works **without** `network.client`, because `geod` fetches | Observed. ⚠ Undocumented, App Review untested |
| 150 open/close cycles | 0 crashes, 0 failed renders | Observed |
| Memory (bare harness) | 190 MiB → **423 MiB open (+233)**, +35 to +46 MiB after leaving | Observed, machine load up to 59 |

**What became of the conditions:**

1. **Compose above the map:** the native view hides while a Compose dialog, menu, popup or tooltip is
   open. ⚠ Content drawn in the same Compose layer, such as an in-screen snackbar, still goes underneath.
2. **Consent:** the gate is on creating the view, and is re-checked on every pass.
3. **Occlusion:** MapKit stops drawing while the window is occluded or the screen is locked. This is normal.
4. **Entitlement:** macOS claims no `com.apple.developer.maps`.
5. **Memory:** the spike's cost, about twice MapLibre's full-screen cost, applies only to users who chose Apple.

The maintainer has since confirmed two-finger scroll, pinch and Legal on a real trackpad. A35(f) and
T-MR-05 were amended with the code. ⚠ Notarization, a provisioned Mac App Store build and mixed-DPI
displays remain unexercised.

## 8. Threat model

An amendment is owed **with the first code** (House Rule 2), under the cross-app channel recorded in
`control-cross-app-open.md` §4:

- **Steering:** a malicious app could push a user towards a page. The allowlist and ST-D4 bound this
  to showing a harmless page. ⚠ CO-D6 requires a user gesture; ST-1 must check whether it is
  **enforced** or only stated, and enforce it for topics if not.
- **Spoofed context:** the page must not show caller-supplied text. If it says "Photos asked for
  this", the name comes from the verified client connection.
- **Disclosure:** `regionId` tells the owner which area the user is viewing. It stays on the device
  and is not persisted.

## 9. Phases

Estimates are rough, and exclude review.

| Phase | Scope | Size |
|---|---|---|
| **ST-1** ✅ | Topic type, allowlist, Control as receiver on Android and desktop, gesture check, threat-model amendment (§11) | 2–3 days |
| **ST-2** ✅ | First caller: Photos → model feature on Android and desktop, device-verified (§12) | 1–2 days |
| **ST-3** ✅ | Onboarding uses topics for offerable capabilities, gated by the property. Pets join when §7's two conditions hold (§13) | 1 day |
| **ST-4** ✅ | iOS: Photos resolves model topics to itself, Control handles its URL (§14) | 2–3 days |
| **ST-5** ✅ | Maps: Android and macOS (§15). Windows after a renderer ships, iOS after the shared-store proof | 2–4 days |
| **ST-7** ✅ | First-use choice (§7a), after opening the full-screen Apple map on iOS at runtime (§17) | Not sized |
| **ST-6** ✅ | Migrate `EXTRA_DEEPLINK` and `ControlLauncher` callers, then remove them (§16) | 1 day |

ST-2 comes first because it works on every desktop and Android device today.

## 10. Decisions for the maintainer

- **Q1. Pets in onboarding?** ✅ Decided 2026-11-22: yes, as a neutral unticked choice, once §7's
  conditions hold. Faces stay out.
- **Q2. Should iOS move model management into Control?** ✅ Decided 2026-11-24: no. Photos keeps it,
  and a model topic resolves to Photos' own Models screen.
  - ⚠⚠ **Only the app that runs can run the model.** Under route 1, Control is not a resident service
    on iOS. Photos indexes in its own foreground and background time, so it must hold the model.
  - ⚠⚠ **There is nowhere else to put the stores.** Models, their index, vectors and face templates
    live in Photos' private, backup-excluded container (`ios-on-device-inference.md` §3.1, PIO-D10).
    The App Group would need a cross-process lock, which reopens the `0xdead10cc` suspension kill.
    Control's private container is unreadable by Photos.
  - **It is the iOS shape.** Each app owns its downloadable assets in its own container, App Groups
    carry small shared data, and iPhone Storage already reports per app.
  - **If a second app needs the same model,** name one owning app for that model, as Mia's photo
    search already asks Photos. A Control overview, if wanted, is read-only and links to each owner.
- **Q3. Which comes first after approval?** ✅ Decided 2026-11-24: ST-1 and ST-2.
- **Q4. Should an elected Apple Maps also draw full-screen maps?** ✅ Decided 2026-11-23: yes, on iOS and
  macOS, as a live `MKMapView`. Shipped, with D6, D7 and T-MR-05 amended.

## 11. ST-1 as built (2026-11-24)

**The type.** `SettingsTopic` in `:core-common` (`org.tenshu.core.common.app`) is the allowlist: five
topics, a `DataId.StringDataId` of type `tenshu/settings/topic`, and ids limited to
`[A-Za-z0-9._-]{1,64}`. `SettingsTopicTest` pins the list and the never-list. No schema changed: the topic
rides the existing `OpenTargetRequest`, so House Rule 9 does not apply.

**The resolver.** `OpenTargetImplementation` routes the topic type before `HandlerTable`, in this order:
allowlist, then the platform's owner (`SettingsTopicRoutes`), then the caller-in-front check, then
delivery. ⚠ The host (Control) needs no `AppRegistration` row, because it is the process answering.
Any other owner (Photos on iOS, ST-4) still must be registered here.

| Platform | Owner | Who-is-in-front check |
|---|---|---|
| Android | Control | Control itself: refused while Control is on screen, dropped unless Control comes up within 10 s, which needs the caller to fire its ticket from the foreground |
| macOS | Control | `MacFrontmostApplication`: the caller's attested id must be the frontmost bundle id |
| Windows | ⚠ None yet | No check exists, so no topic is routed and callers use the plain Open Control route |
| iOS | ⚠ None until ST-4 | — |

**The receiver.** `ControlTopics` (in `:control-shared-proxy`) holds one topic until Control's navigation
consumes it. ⚠⚠ It deliberately does not replay: a replaying inbox reopened the topic page after every
Android rotation. Control enters the page as the only screen (CO-D11), and only once the active app is
up (`topicMayEnter`), so a topic waits through the hard lock and onboarding. ⚠ It also waits behind a
flow the user started (pairing, checkout, account deletion and the like), because entering clears the
stack. It also waits while the forget-this-device confirmation is open, because that dialog shows
the recovery phrase and sits outside the stack. ⚠⚠ A waiting topic is dropped after five minutes (`ControlTopics.MAX_WAIT`), so a tap the user
abandoned at the lock screen does not open on their next ordinary visit. A new `backOrLeave` keeps
Back from crashing `NavDisplay` at a single entry: it leaves the app on Android and goes to Home on
desktop.
- **Android:** the proxy runs in Control's own process, so `AndroidTargetDelivery` hands the topic to
  `ControlTopics` in-process and the caller's ticket only raises Control, with no payload. ⚠⚠ *Changed
  in ST-2, after the first device run (2026-11-24):* ST-1 put the topic on the ticket's intent, and on a
  real launch it never arrived. A launch whose intent matches the task's root intent only brings the
  task forward and delivers no intent, and when it does not match, Android stacks a second Control
  activity. ⚠⚠ So only a **started** screen consumes a topic: in that run the hidden activity took it
  while the visible one stayed on Home. With no payload on the ticket, the Recents replay and the
  exported-activity paths are gone too. ⚠⚠ *Reviewed the same day:* delivering in-process before any foreground
  check let a background app move the page under a user who was in Control, and left a topic pending
  when the ticket never fired. So Control now refuses a topic while one of its screens is started, hands
  it over only after the ticket reached the caller, and drops it unless Control comes up within ten
  seconds (`ControlTopics.CLAIM_WINDOW`).
- **Desktop:** Control's window is in the daemon and never connects as a client, so
  `DesktopTargetDelivery` hands the host's request to `ControlTopics` in-process, shows the window, and
  activates Control through LaunchServices, as it does for any app. ⚠ Only in a packaged build: a `:run`
  daemon is not the bundle LaunchServices knows, so `open -b` would start the installed Control.

**Not done here:** ⚠ `maps.offline/<regionId>` opens Offline maps without the highlight (ST-5). Topics
on Windows and iOS. The old `EXTRA_DEEPLINK` routes are unchanged until ST-6. ⚠ Not yet exercised on a
device or in a packaged macOS build: the gate covers the logic, and ST-2's first caller is where it gets
a real tap.

## 12. ST-2 as built (2026-11-24)

**The caller.** Photos shows **Open in Control** under a status line whose reason a tap can fix:
- People: no consent or no face model → `models.capability/faceClustering`.
- Search by description: no consent or no model → `models.capability/semanticImageSearch`.

`ModelSetup` (`photos-shared-logic`) decides this, and `ModelSetupTest` pins it. Not indexed and the
reasons with no remedy get no button, nor does iOS, where Photos owns the Models screen (ST-4). The
button only opens the page (ST-D4); Photos learns what the user did from the status it already reads.

**Where it is drawn.** `ModelSetupOpener` is bound on Android and macOS only. Windows routes no topic, and
a button that can only answer "open it yourself" would be worse than the line above it. A failed open
says why (CO-D7). ⚠ `NO_HANDLER` means an older Control and says "Open Control and go to Settings →
Models", never that the feature does not exist.

**Device run (2026-11-24, Android emulator, API 37, local realm, no sync).** Search → "beach" → the note
"needs a model on this device" with **Open in Control** → Control came forward on *Search photos by
description*. System Back and the page's back arrow both returned to Photos, including with Control's
activity closed and its process running. ⚠⚠ The first run failed, and that changed ST-1's Android
receiver (§11): see the Android bullet there.

**Not exercised:** ⚠ the People line on a device (it needs a library with photos); macOS, where Control
activates through LaunchServices; a cold Control process.

## 13. ST-3 as built (2026-11-24)

**Decided by the maintainer, 2026-11-24:** the first-run offer is a one-time card at the top of Photos,
not a step in Control's realm setup, so it asks once there are photos to judge by (§7a's "asks cold"
objection).

**The card** (`FeatureOfferCard`, above the feed rather than in its grid, whose scroll anchoring and
scrubber address every line) shows the feature's own name, the download size from the proxy's catalog,
and when indexing runs. **Set up in Control** opens the feature page through the topic, and **Not now**
has the same weight. Either one ends the offer on this device (`photos.onboarding.featureOfferAnswered`,
a DEVICE preference). A failed open says why and keeps the card. It shows only with photos in the feed
and no selection, and only where a `ModelSetupOpener` is bound: Android and macOS.

**What it may offer** (`FeatureOffer`): ⚠⚠ an `InferenceCapability.offerable` member that Photos has copy
for, with a model in the catalog and none installed here. Today that is search by description alone.
Pets appear the day `PET_RECOGNITION` becomes offerable (§7's two conditions). ⚠⚠ Faces have no copy and
are not offerable, so they cannot appear by either route. ⚠ Unknown is no: no catalog answer, no install
answer or no size means no card. `FeatureOfferTest` and `FeatureOfferCardTest` pin this.

**Held for the run, not the screen** (`FeatureOfferState`, process-wide). ⚠⚠ The first build held it in
the feed: every return from a photo re-queried the catalog and popped the card in above the grid, and an
answer written from the screen's scope was cancelled by tapping away at once. ⚠⚠ The answered flag is read
with `readOnceForDeviceOrNull`: the plain read answers a failure with `false`, which brought a dismissed
card back whenever Control was slow. With several models for one feature the card shows the largest as
"up to", and it says plainly that indexing uses battery.

**After-the-fact review (2026-11-24, merged without Codex).** ⚠⚠ The card now sits **over** the grid,
above the navigation, and never in its layout: arriving after the catalog read, or leaving on a
selection, it had moved the photographs under the user's finger. `FeatureOfferState.refresh` runs each
time the feed shows but reads only while the question is open: again after an **unknown** read (a slow
Control at start no longer hides the offer for the whole run), and, while a card is up, the **local
install list** alone, so a model installed meanwhile takes the card away. *Set up* runs in the holder's
scope, so leaving mid-open cannot lose the answer, and a second tap does nothing. `answeredFrom` pins the
failed-read rule that the second commit fixed without a test. ⚠ Codex, run afterwards, found the offer's words and ST-2's
button hard-coded in English; Compose now draws them from Photos' string resources (`photos_offer_*`,
`photos_model_setup_*`, German included), and `ModelSetup.failureKind` replaces the English sentence.

**Not exercised:** ⚠ a device. The card needs photos in the realm, and the tap it makes is the one ST-2
verified on an emulator.

## 14. ST-4 as built (2026-11-24)

**Routing.** `SettingsTopicRoutes.IOS` sends `models` and `models.capability/<id>` to Photos
(`app.tenshu.photos`), which owns Settings → Models under route 1 (Q2). ⚠ Map topics wait for ST-5. ⚠
`storage` is **not** routed on iOS: Control there is not a registered app, so the existing
`tenshu-control://` route stays the way to it (the path never mattered, §16). The gesture check answers `true`: under route 1
the proxy is the caller's own process, and the URL it returns opens nothing unless that app, in front,
opens it.

**Photos receives it.** A scene delegate (`PhotosOpenUrlSceneDelegate`, as Drive's §5i.7 fix: with an
app-delegate adaptor `.onOpenURL` was measured not to fire) → `photosModelsTopicFrom` (`tenshu-sdk-ios-photos`) → a
`PhotosModelsRequest` that the connected shell presents as a **sheet** over whatever is showing: the
Models list, or that feature's screen, with *Done*. ⚠ A sheet, not a push: a request can arrive on any
tab, or before the shell exists (a launch URL), and closing it returns the user to where they were.
Anything that is not a model topic is "not for me". ⚠ A request that arrives while another sheet is up
(the album picker, the viewer) is not presented, because SwiftUI refuses a second sheet from that view;
it stays held, and is lost if the other sheet's close does not re-present it.

**Photos' own lines.** On iOS the People line and the search note now carry **Open Settings → Models**
for a reason the screen can fix (`ModelSetup` with `ModelsSwitchHome.THIS_APP`), and it opens the same
sheet with no URL. ⚠⚠ *No model yet* opens the **Models list**, not the feature page: on iOS the
download is there, and a feature page without one, as a sheet's root, was a dead end (review,
2026-11-24). ⚠ The People line also offers it for *not indexed*, because iOS's line names the
*Index now* button on that screen; Android indexes on its schedule and gets no button there. ⚠ Not
for *no model* while the face model is still being prepared: that line says it will be ready.

**Verified:** `PhotosSettingsTopicsTest` (iOS simulator) decodes real URLs from the production encoder;
`ModelSetupTest` and `SettingsTopicTest` pin the rules; `scripts/ios-smoke.sh --build-only photos`
compiles the Swift. ⚠ **Not exercised:** the sheet in a running simulator or on a phone, and a caller
from another app (none exists yet).

## 15. ST-5 as built (2026-11-27)

**What it is for.** Maps and Timeline already download a region themselves (`maps-region-delivery.md`
track 3d), and Fit never does. ⚠ The gap ST-5 closes is the failed download: on mobile data the proxy
refuses it (track 5b) and the apps cannot yet ask, so Control's list, which asks before using mobile data,
was the only way through and nothing led there.

**Control.** `maps.offline/<regionId>` opens a new `Destination.OfflineMapsRegion`: the Offline maps
list with that region **pinned at the top** under *This map area*, with the same Download and the same
mobile-data question. ⚠ Pinned rather than scrolled to: the list is grouped under sticky headings. An
id not in the list pins nothing. `maps.offline` alone opens the plain list.

**Callers.** `SettingsTopicOpener` (in `:core-common`) and `OpenOfflineMapsButton` (in `:ui-core`, its
words and failure sentences in `ui-core`'s catalogue, German included) are shared:
- **Maps:** under a failed *keep this area offline*, pinned to that region.
- **Timeline:** under a failed trip offer, pinned when one region is missing, else the plain list.
- **Fit:** under the workout's route map whenever part of the route has no downloaded region
  (`RegionBundleResolver.missingRegionIds`, over `RegionTerminus.missingForRoute`). ⚠⚠ Not
  `offersForRoute`'s `installed` flag: that resolves each point to its *tightest* region, so a route under
  a larger downloaded region read as missing and Fit prompted for a map it was already showing offline
  (review, 2026-11-27). ⚠ A failed read is unknown and offers nothing, and no catalog is fetched where no
  button can be drawn.

Bound on Android and macOS only; Windows and iOS route no map topic, so they get no button.

**Verified:** `OfflineMapsPinnedRegionTest` (Compose: pinned row, Download from it, unknown id),
`SettingsTopicTest` (failure kinds), `SettingsTopicNavigationTest`, `MissingRegionsForRouteTest` (a larger downloaded region
satisfies the route), and a Fit view-model test.

**Device run (2026-11-27, Android emulator, API 37, local realm).** Timeline, with a generated Google
Takeout imported through its own picker and the Florence trip accepted: the network cut, *Keep Firenze
(test) offline* failed, **Open offline maps in Control** appeared, and a tap brought Control forward on
Offline maps. Back returned to the trip. ⚠⚠ **With no network at all, Control cannot load the region
list**, so the page says so and the pinned row appears only after *Try again* once the network is back.
The usual failure (mobile data) leaves the list loadable, so this costs the pin only when fully offline.
⚠ Not exercised: Maps and Fit callers, a cold Control process, and macOS.

**Fixed (2026-11-28): the last list is kept.** Every catalog Control reads (signed, verified by the
proxy) is saved in the device-local string bucket the install index uses, and when the catalog cannot be
read, Offline maps lists that copy joined with what is installed. So the pinned row appears offline, and
Download works once the network is back. ⚠ The page still says it could not check, and **no row offers an
update** from the old copy: it can disagree with a newer resident build. ⚠ Never the preference service,
which syncs. `OfflineMapsLastCheckTest`. A device that has never read the catalog still shows only what is
installed. Device run (Android emulator, API 37, fresh realm): the list loaded, Wi-Fi and data went off,
Control was force-stopped and reopened, and Offline maps showed all six regions under the note; Download
failed with *Couldn't download that region*, then worked with the network back.

## 16. ST-6 as built (2026-11-27)

**Two kinds of "open Control".** Every caller now says which one it means:

- **A page inside Control** is a settings topic. Storage buttons (`RealmStorageStrip`, the
  storage-full strip in `SuiteSyncBanner`, and Drive's sync banner, storage-gate dialog, Synced Folders
  card and needs-account card) call `rememberStorageSetupAction()` in `:ui-core`, which opens `storage`.
- **Control itself** is a plain launch with no destination: `rememberControlLauncher()`. It serves the
  banners that fire because Control is the problem (unreachable, not set up, locked, needs attention,
  this device not recognised). ⚠⚠ Those cannot be topics: `openTarget` goes through Control's proxy, so
  it fails exactly when they are shown.

**The fallback.** `rememberSettingsTopicAction` falls back to the plain launch when the topic does not
open (unreachable, an older Control with no handler). A banner has no room for `SettingsTopicButton`'s
sentence, and landing on Control's home beats a tap that does nothing (CO-D7). ⚠ So with no plain launch
to fall back to there is **no button**, even with an opener bound: Control not installed or not visible on
Android and iOS, and always on desktop, where the launcher is `null` by construction. macOS storage
banners therefore still have no button; a macOS page opens only through `SettingsTopicButton`, which can
say why it did not.

⚠⚠ **The open outlives the screen.** It runs in a process-lifetime `MainScope`, not the caller's
composition: Drive's storage-gate dialog closes on the same tap, and a composition scope cancelled the
open before Control answered (found in review).

**One binding.** `settingsTopicOpenerModule` (`:core-common`, Android and desktop actuals) binds the
opener; every first-party app's platform client module includes it, replacing ST-5's three inline
copies. ⚠ The desktop module binds nothing off macOS.

**What was removed.** Drive's `StorageSetupLauncher` and its Android and desktop implementations (the
desktop one drew a button that did nothing), `rememberControlServicesLauncher`, and Control's
`DEEPLINK_SERVICES`. ⚠ `EXTRA_DEEPLINK` itself stays for Control's own notifications (the center, the
Sync surface). `MainActivity` is the exported launcher, so any app can still set it, and it must only
ever name pages that are harmless to land on. On iOS the Compose launcher opens `tenshu-control://`;
Control on iOS has no URL handler, so the old `services` path never chose a page.

**Device run (2026-11-27, Android emulator).** Maps' *Storage needs attention* strip: **Open Control**
brought Control up on its home screen, and Back returned to Maps. **Storage button (2026-11-28, a fresh
emulator, a new realm with sync left off):** Drive's Synced Folders **Get storage** and Maps' *Not
syncing* strip **Set up storage** each brought Control forward on **Services** (*Tenshu Storage, Not
signed in*), about 2–3 s after the tap, and Back returned to the app.

**Fallback and full realm (2026-11-29, Android emulator, API 37).**
- *Fallback.* ⚠ A force-stopped Control is **not** a failure: Drive's bind restarted it at once and the
  topic opened Services. The real case is an older Control, so Control built from just before ST-1 was
  installed over the current one: Drive's **Get storage** then brought Control up on its **home** screen
  within 2 s (refused as `NO_HANDLER`, so the plain launch), and Back returned to Drive.
- *Full realm*, against `scripts/local-commerce-stack.sh` (enforcement on), with `StorageTiers.FREE_BYTES`
  patched to 20 MiB in a throwaway checkout, never committed. ⚠ No config shrinks a plan: commerce keeps
  an account's highest-quota entitlement, so a redeemed small tier loses to Free, and `STORAGE_CEILING_GIB`
  is a relay-wide disk cap in whole GiB. A 25 MB upload got Drive's *Out of storage* dialog before any
  byte left; its **Get more storage** opened Services. A file of exactly 20 MiB passed that check and the
  relay answered `507`; Drive's Files tab then showed *Storage full: 18 MB of 20 MB used* and Maps its
  *Storage full* strip. Each **Manage storage** opened Control on Services (*18 MB of 20 MB used*) within
  2 s, and Back returned to the app. The dialog then said *"You have used all of your Tenshu storage"* when
  0 B was used and the file merely did not fit; it now says *Not enough storage* (2026-11-29). The same run
  found Control's *You're set up* still offering **Turn on sync** after sign-in popped back to it; it now
  says sync is on, gated on funded storage rather than the session.

## 17. ST-7 as built (2026-11-27)

**Where it asks.** Under the map hero, in all three apps, on macOS and iOS: `MapChoicePrompt` in
`:ui-map` (Compose, empty on Android, iOS and Windows) and `MapChoiceCard` in `ios-basemap` (SwiftUI).
⚠ **Fit asks under its workout route too, not in onboarding.** §7a allowed onboarding for Fit, but the
hero is where the real workout is in front of the user (§4's "asks cold" objection), and one placement
means one rule to keep. It shows only on a screen that has a map, so an app whose user never opens one
never asks.

**What an answer does.** Per app and device-local, beside the election (D3, D9): `choiceAsked` in
`DesktopMapRendererControl` (a `Preferences` key) and `MapRendererControl` (`tenshu_basemap_choice_asked`).
Tenshu Maps, Apple Maps and *Decide later* all set it, and only Apple Maps elects. ⚠ A user who had
already elected Apple Maps counts as asked. The card disappears on the tap; nothing asks again, and
Settings stays the way back. On iOS, `BasemapElectionAffordance` ("Use Apple Maps here") waits until
the question is answered, so the two never show together.

**⚠⚠ The Tenshu Maps copy differs by platform, deliberately.** §7a's text names "our map server" and
"offline after a download", which is true on macOS, where heroes stream through Control. **iOS heroes
never stream** (the streamed source cannot be built from Swift), so there that text would be false:
nobody sees where the user looks, the map always works offline, and areas without map data show a
sketch. iOS says exactly that. ⚠ If iOS ever streams, its copy becomes false and must change with it.
⚠ Maps on iOS words the question itself (`MapChoiceSection` in `ios/maps-ios`): shorter, about places
only, and naming *Offline maps* as the way back because Maps has no Settings screen. The same is true
of its switch's disclosure (`RegionPickerView`). A change to either rule has to reach both copies.

**"Change this in Settings" had to be made true.** Maps on desktop had no renderer setting at all. It now
sits at the top of the screen Maps' settings gear opens, as it does on iOS (`RegionPickerScreen`).

**Found in review, fixed before merge.** ⚠⚠ Maps' place page says the map never leaves the device;
that line is now hidden while Apple draws the map, on macOS (`appleMapsDrawHere`) and iOS, where it had
already been false for anyone who elected Apple in Settings. On macOS the question shows only under a
place with a real coordinate, as on iOS (D11), and Maps' renderer row is added only where Apple Maps can
be drawn, so Android and Windows get no empty gap.

**Exercised (2026-11-27).** On an iPhone simulator, over Fit's real screens and the store fixture's
workouts: the card under a route; Apple Maps switching the hero live and removing the card; the
full-screen Apple map opening with the route, Apple's logo and Legal, panning, closing; the answer
surviving a relaunch; and revoking in Profile returning the hero to MapLibre with no second question.
The macOS card was rendered off-screen in English and German, light and dark: equal options, the German
wording fits. On an Android emulator Maps' settings screen opens straight on its region text, with no
gap where the renderer row is absent. ⚠ **Not exercised:** the card inside a running macOS app, and
Timeline and Maps on iOS (same view and store as Fit).
