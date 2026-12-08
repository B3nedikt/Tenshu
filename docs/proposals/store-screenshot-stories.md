# Store screenshot stories — one story per app, and desktop captures

**Status:** v0.1 (2026-11-19) — **plan, no code.** The per-app sets in §3 are agreed with the
maintainer; nothing is captured yet. Feeds the apex hero redesign (§5), the store listings and
the support pages.

**Scope:** which screens each first-party app's screenshot set shows and in what order, for
Drive, Photos, Calendar, Contacts and Fit; the desktop captures none of them have today; the
seeded content those captures need. The capture *mechanics* stay in
[`how-to/store-screenshots.md`](../how-to/store-screenshots.md), the listing plumbing in
[`store-presence-and-support-pages.md`](store-presence-and-support-pages.md).

---

## 1. Why

The current sets are whatever screens the UI tests reached first (`01-files`, `02-photos`,
`03-preview` …). They show that each app exists, not why anyone would pick it: none of
Photos' People, search by content, Contacts' invitation handshake or Drive's Finder integration
appears in any published set. And there are **no desktop captures at all** — every
`store/<app>/screenshots.manifest.json` carries only `android/phone`, `ios/iphone69` and
`ios/ipad13` (plus the `*landing` stock-content sets for Drive and Photos, phone only).

## 2. Rules every set follows

1. **Frame 1 is the promise** — the app's everyday main screen with believable content. It is
   also the frame the apex hero cycles through (§5), so it must read at a glance and at small size.
2. **Frames 2–3 are what only Tenshu does** — the privacy-shaped features a reader would not
   expect from an encrypted app (on-device face grouping, no directory, a link the server can't
   open).
3. **The rest are everyday parity** — the features whose absence would put someone off.
4. **3–5 frames, never more.** A set is a story, not a feature inventory.
5. **A platform shows only what it ships.** Where a frame's feature is missing on a platform, that
   platform's set drops the frame — never a capture of a disabled or flagged-off screen. The ⚠
   notes in §3 record today's gaps; re-check them when capturing, they close fast.
6. **Same content everywhere.** Phone, tablet and desktop captures of one frame show the same
   seeded realm, so a laptop and a phone side by side show the *same* files (§5 depends on it).

## 3. The sets

### Drive — "Your files, everywhere, readable only by you"

| # | Frame | Notes |
|---|-------|-------|
| 1 | One folder of real-looking files | Hero frame. Desktop and phone show the same folder. |
| 2 | Finder integration — *Tenshu Drive* in the Finder sidebar, files opening as ordinary files | **Manual** (§4.2), macOS only. Drive's File Provider extension, `apps/drive/drive-desktop/macos/FileProviderExtension/`. |
| 3 | Automatic backup — the photo-library backup on the phone, Synced Folders on desktop, with progress | "You don't have to remember." |
| 4 | Share by link — the link sheet | Caption: the key lives in the link, the server can't open the file. |
| 5 | Built-in viewer — a PDF or video open in the app | |

### Photos — "A library that knows your photos, without anyone else seeing them"

| # | Frame | Notes |
|---|-------|-------|
| 1 | The mosaic with the year scrubber | Hero frame. |
| 2 | People — faces grouped into people, ideally with the *"Is this Anna?"* suggestion | ⚠ Android, macOS desktop, and iOS since 2026-11-29 (`TENSHU_PHOTOS_FACES` = `YES`, [`ios-face-grouping.md`](ios-face-grouping.md) §17.7); web shows named people only. [`photos-people-and-pets.md`](photos-people-and-pets.md). |
| 3 | Search by what's in the photo ("beach", "dog") | ⚠ Not on iOS yet (PIO-7, [`ios-on-device-inference.md`](ios-on-device-inference.md)), hidden on web. Caption: it runs on your device. ⚠ Pick queries the stock content answers well — the relevance floor ([`inference-service.md`](inference-service.md) §35) shows nothing for a weak match. |
| 4 | Editing — crop, adjust, filters | [`photos-editing.md`](photos-editing.md). |
| 5 | Duplicate cleanup — choose the copy to keep | |

### Calendar — "Your schedule, private even on the lock screen"

| # | Frame | Notes |
|---|-------|-------|
| 1 | Week or month view with several coloured calendars | Hero frame. |
| 2 | Subscribed calendars — public holidays, a team schedule, updating on their own | [`calendar-external-sources.md`](calendar-external-sources.md). |
| 3 | A reminder with its title hidden on the lock screen | System UI: captured on the emulator / simulator, not by the app's UI test (§4.2). |
| 4 | Bring your calendar over — `.ics` import once, or *Keep in sync* | |

### Contacts — "No directory. People find you only if you let them."

| # | Frame | Notes |
|---|-------|-------|
| 1 | The contact list, with portraits | Hero frame. |
| 2 | Connect by invitation — the QR / link | The story only Tenshu tells: [`contact-invitation-handshake.md`](contact-invitation-handshake.md). |
| 3 | Verify a person — the six-digit code, and the key-change warning | |
| 4 | Import — the address book, one contact, or a `.vcf` file | The import sheet ([`contacts-app.md`](contacts-app.md) §9.5) lists what the platform supports: Android all three sources, desktop `.vcf` only. ⚠ Not on iOS (no add/edit there yet). |
| 5 | Duplicates and merge | Typically follows an import, so it sits right after it. |

⚠ On iOS the set is frames 1–3 and 5: there is no add, edit or import on iPhone and iPad yet.

### Fit — "Your whole training history, without the cloud"

| # | Frame | Notes |
|---|-------|-------|
| 1 | Home — today's active minutes against the goal | Hero frame. |
| 2 | Recording live — route on the map, pace, heart rate from a Bluetooth strap | The strap has to be faked in the fixture; a live recording can't run in a UI test. |
| 3 | Workout detail — route, laps, heart-rate curve | |
| 4 | Sleep | |
| 5 | Bring your history — Apple Health / Health Connect, Google Takeout, `.gpx` / `.tcx` | |

## 3a. The sets with captions, v2 (2026-11-22, draft for the maintainer's review)

Supersedes §3's frame lists once agreed. One story per app for every surface (§5b): the caption sits
above the capture on stores and app pages, the hero shows frame 1 bare. Every frame 1 ends the same
way ("readable only by you"), so the sets read as one family. ⚠ *Where* is a claim about what ships:
check it again when capturing (rule 5). Windows follows Mac unless a row names it, and is unverified
until the frame is captured there.

### Control: "Your account lives on your devices"

| # | Caption (en) | Caption (de) | Screen | Where |
|---|---|---|---|---|
| 1 | Your apps and devices, in one place | Deine Apps und Geräte an einem Ort | Home | All |
| 2 | Only your devices hold the keys | Nur deine Geräte haben die Schlüssel | Protected / keys | Native |
| 3 | 24 words bring your account back | 24 Wörter holen dein Konto zurück | Recovery phrase | Native, Web |
| 4 | Add a device with a code | Füge ein Gerät per Code hinzu | Add device | Native |
| 5 | Sync free up to 5 GB | Bis 5 GB kostenlos synchronisieren | Storage, no prices | All |

### Drive: "Your files, readable only by you"

| # | Caption (en) | Caption (de) | Screen | Where |
|---|---|---|---|---|
| 1 | Your files, readable only by you | Deine Dateien, lesbar nur für dich | Root folder list | All |
| 2 | Right in Finder / File Explorer | Direkt im Finder / Explorer | System file manager | Mac, Windows |
| 3 | Backs up on its own | Sichert sich von selbst | Photo backup; Synced Folders on desktop | Native |
| 4 | A share link our server can't open | Ein Link, den unser Server nicht öffnen kann | Link sheet | All |
| 5 | Open photos, PDFs and videos | Öffne Fotos, PDFs und Videos | Built-in viewer | All |

**Shared folders, end-to-end encrypted** (`06-share-folder`, the owner's *Manage access*, titled *Share <folder>*; Android, iPhone and Mac) joined after the
share lifecycle shipped, placed after 04 in the story: see §5f. German *Geteilte Ordner,
Ende-zu-Ende-verschlüsselt*.

### Photos: "A library that knows your photos, without anyone else seeing them"

| # | Caption (en) | Caption (de) | Screen | Where |
|---|---|---|---|---|
| 1 | Your photos, readable only by you | Deine Fotos, lesbar nur für dich | Library by month | All |
| 2 | People and pets, recognised on your device | Personen und Tiere, erkannt auf deinem Gerät | People & pets | Android, Mac |
| 3 | Search what's in your photos, on your device | Suche nach Bildinhalten, direkt auf dem Gerät | Search results | Android, Mac |
| 4 | Crop, adjust and add filters | Zuschneiden, anpassen, Filter wählen | Editor | Native |
| 5 | Clear out duplicates | Räume Duplikate auf | Duplicate review | Native |

### Calendar: "Your schedule, private even on the lock screen"

| # | Caption (en) | Caption (de) | Screen | Where |
|---|---|---|---|---|
| 1 | Your schedule, readable only by you | Dein Kalender, lesbar nur für dich | Month | All |
| 2 | Holidays and team calendars, kept up to date | Feiertage und Teamkalender, immer aktuell | *Calendars*, with the subscribed holidays | Native |
| 3 | Reminders that keep the title private | Erinnerungen, die den Titel verbergen | Lock-screen reminder | Android, iOS |
| 4 | Bring your calendar with you | Nimm deinen Kalender mit | `.ics` import | All |

### Contacts: "No directory. People find you only if you let them."

| # | Caption (en) | Caption (de) | Screen | Where |
|---|---|---|---|---|
| 1 | Your contacts, readable only by you | Deine Kontakte, lesbar nur für dich | List with portraits | All |
| 2 | No directory: you choose who finds you | Kein Verzeichnis: Du entscheidest, wer dich findet | Invitation QR / link | Android, desktop, Web |
| 3 | Check it's really them | Prüfe, ob es wirklich die Person ist | Six-digit code | Android, desktop, Web |
| 4 | Bring your contacts with you | Nimm deine Kontakte mit | Import sheet | Android, desktop, Web |
| 5 | Find and merge duplicates | Finde und vereine Duplikate | Duplicates | All |

### Fit: "Your whole training history, without the cloud"

| # | Caption (en) | Caption (de) | Screen | Where |
|---|---|---|---|---|
| 1 | Your activity, readable only by you | Deine Aktivität, lesbar nur für dich | Home | All |
| 2 | Record runs, rides and walks | Zeichne Läufe, Touren und Spaziergänge auf | Live recording | Android, iOS |
| 3 | Route, pace and heart rate | Route, Tempo und Herzfrequenz | Workout detail | All |
| 4 | See how you slept | Sieh, wie du geschlafen hast | Sleep | Native |
| 5 | Bring your history with you | Nimm deinen Verlauf mit | Import | Native, Web (GPX/TCX) |

## 4. What has to exist first

### 4.1 Seeded content for Calendar, Contacts and Fit

Only Drive and Photos have a stock-content realm today (`store/fixtures/landing/`,
`how-to/store-screenshots.md` §9), and only for the phone. The others need their own, or frames
2–5 read as test data:

- **Contacts:** the existing invented address book (`store/fixtures/contacts/manifest.json`,
  28 people) gains **portraits of generated people** (§4.1a) through
  `generate_contacts.py <out> --portraits DIR`, which embeds each as the card's `PHOTO` — the path
  a real address-book export takes. Still owed: one pending invitation, one verified contact, one
  key-change warning (the duplicate pairs exist).
- **Calendar:** a believable week across 3–4 calendars, one subscribed holiday calendar, a
  repeating event.
- **Fit:** a few months of history with real GPS routes (from an open source of tracks, not the
  maintainer's own), laps, heart rate, sleep nights.
- **Photos:** ⭐ **the maintainer's own photos, not stock** (decided 2026-11-19: the Unsplash set
  reads as artificial and lacks variety), staged by `store/fixtures/promo/stage_photos.py` from
  `~/Movies/Tenshu promo/photos/<Album>/`, which strips everything but capture date and
  orientation. Today that is 19 photos from one week (Sintra, two cats); it needs ~40 more across
  the §3 search subjects (dog, food, coffee, bicycle, autumn, rain, night lights, snow), Fit-adjacent
  scenes and home life. Capture dates are spread over months and years in the fixture, so the
  scrubber has a history without needing old photos. **Faces for People come from generated
  people (§4.1a)**, never from the maintainer's own library.

### 4.1a Generated people

⭐ **Decided 2026-11-19:** People and Contacts show **generated people**, not stock models, not
historical portraits (an endorsement reading and estates enforcing publicity rights, plus narrow
variety), not real friends (a face on a public page for good). A generated person has no
copyright and no personality right, and the cast can be chosen for variety.

⚠ The rule for the maintainer's own photos — *no people, brands, legible signs or number plates*
— stands. Generated people are the only faces in any fixture.

**Five recurring people** appear in Photos (People needs 5–8 photos of each) **and** in Contacts
with the same face, so *"Anna"* in People is Anna in Contacts:

| Contact (manifest) | Who | Fixed look |
|--------------------|-----|------------|
| Hannah Becker | family (sister), 26, German | long wavy dark-blonde hair in a messy bun, light freckles, gold hoops, no glasses |
| Elena Petrova | family (mum), 54, piano teacher | chin-length ash-brown bob, fair skin, laugh lines, small pearl studs |
| Amara Okafor | friend, 29, paediatrician | long thin twists half-up in a bun, deep brown skin, small gold hoops |
| Tomás Oliveira | friend, 28, coffee roaster | dark curly hair, full trimmed beard, olive skin |
| Kwame Mensah | friend, 33, solicitor | short twists, full beard, dark skin, gold hoop in one ear |

**Fourteen single portraits** for Contacts only: Aiko Tanaka (30, Japanese, sleek bob), Ana Lucía
Torres (34, Mexican, hair tied back), Chloé Martin (27, French, curly red hair), Daniel Weber (31,
German, short beard), Devika Rao (28, Indian, long braid), Farah Haddad (31, Lebanese, dark wavy
hair), Grace Liu (41, Chinese-American, short hair), Isabela Costa (24, Brazilian,
sun-lightened curls), Layla Hassan (29, wears a hijab), Mateo Fernández (26, Spanish,
headphones round his neck), Mei Chen (68, Chinese, short grey hair), Noah Bergström (23, Swedish,
beanie), Yusuf Demir (32, Turkish, moustache), Zanele Dlamini (25, South African, braids).
⭐ The cast skews 20s–early 30s, like the users the apps are for (maintainer, 2026-11-19); Elena
(a parent), Grace (a firm's partner) and Mei (the neighbour) are the deliberate older faces, and
the manifest's birthdays match these ages. The other
nine contacts keep their monogram, as a real address book does — including *Tom Oliveira*, the
photo-less duplicate of Tomás.

**The prompts, ready to paste:** [`store/fixtures/people/prompts.md`](../../store/fixtures/people/prompts.md) — every one with the file name, album and capture date it gets.

**The style block, in every prompt** — this is what keeps them from reading as artificial:

> Candid photo taken on a recent smartphone's main camera, natural available light, ordinary
> framing, slight sensor noise, realistic skin texture with pores and small imperfections, not
> retouched, no studio lighting, no exaggerated background blur. No text, no logos, no brand
> names, no readable signs.

**Per recurring person**, the portrait first, then the rest with it attached as the face reference
(*"the same person as in the reference image"*):

1. Contacts portrait — head and shoulders, outdoors, plain soft background, looking at the camera.
2. Laughing at a café table, seen across the table.
3. Walking on an autumn path, three-quarter view.
4. Cooking or at a dinner table at home, evening lamp light.
5. On a trip — a seaside viewpoint or old town street, a little farther away.
6. A selfie, arm's length, slightly off-centre.

**Four group photos**, so People sees faces in company: Hannah and Elena with a birthday cake;
Amara, Tomás and Kwame at a dinner table; Hannah and Tomás on a hike; all five at a picnic.

**Where they go:** portraits as `~/Movies/Tenshu promo/people/contacts/<Given> <Family>.jpg`
(the generator fails on a file matching nobody); the People photos as albums under
`~/Movies/Tenshu promo/photos/` beside the maintainer's own (*Hannah's birthday*, *Dinner at
Amara's* …), so `stage_photos.py` takes them like any album. Neither is ever committed. ⚠ A
generated image has no capture date and `stage_photos.py` falls back to the file's mtime — set one
before staging, or every person lands on the day they were generated.

**Before capturing:** run [`check_people.py`](../../store/fixtures/people/check_people.py) — desktop's
People pipeline ported (Vision → AuraFace int8 → `clusterFaces` at 0.44, file-path order) over the
staged promo set — and expect every visible group to be one person; a cast the clusterer splits or
merges makes frame 2 a bug report. The app on the seeded realm is still the proof.

⭐ **Measured 2026-11-19, and it changed the cast to four.** With every generated photo in:
- ⚠⚠ **Hannah and Elena merged** into one 11-face person: all five Elena scene shots drew a blonde
  woman of ~40, not the 54-year-old portrait — the model ages women down towards its default.
- Hannah's two newest shots (a later session) formed a **second Hannah**.
- **Profile faces split** off as two unnamed "people" (Amara and Tomás side-on in the F2 group).

Held out (moved to `~/Movies/Tenshu promo/held-out/`, not deleted): Elena's five, Hannah's café
`IMG_1612`, F2 `IMG_1661`. **People now shows four: Tomás 6, Amara 5, Kwame 5, Hannah 4**, every
other face a hidden group of one. Elena stays in Contacts only until a set of her that looks 54
clusters on its own.

⚠⚠ **The four are only stable in this exact set.** Kwame and Tomás sit at **0.41–0.51** on several
pairs (both bearded, one generator's golden-hour style); in 300 shuffled visiting orders they merge
in ~37%, and pruning the worst bridges only gets that to ~3%. The product's order is fixed by file
path, so the fixture is deterministic — but **adding, removing or renaming any promo photo is a
re-run of the check**, never a safe edit.

The F1/F4 third attempts (right faces, Elena finally looking her age) were tried and held out too:
both come out clean in path order — F1 gives Hannah 6; F1 + F4 without F3 gives a fifth person,
Elena — but a wrong grouping in **271 of 300** shuffled orders against the current set's **115**.
A grouping that thin flips on desktop's own decode, so **frame 2 ships with four**.

### 4.2 Desktop captures — automated vs manual

Each app gets the frames of §3 that are its own windows, at **one fixed window size** (the hero's
laptop screen, §5), light + dark, `en` + `de`, captured from the same seeded realm.
They are published as a new device, `desktop/macos` (and `desktop/macoslanding` for the
stock-content set), in the existing manifest.

**Automated:** everything inside an app window — `scripts/store-screenshots-desktop.sh` drives the
installed apps over a capture realm through macOS Accessibility and captures the window
([`store-screenshots.md`](../how-to/store-screenshots.md) §10). An offscreen Compose test was the
first plan; driving the shipping app over a real realm shows real thumbnails, sync state and
People groups, which a test fixture would have to fake.

**Manual, once per language × theme:** what is OS chrome rather than our window — the Finder
sidebar with the File Provider location (Drive 2), the Control tray menu, macOS notifications.
Scripting these (AppleScript plus `screencapture -l <window>`) is fragile and they rarely change,
so they are taken by hand and published under the same keys; the doc records how each was set up.
The phone lock-screen reminder (Calendar 3) is system UI too, but `adb` and `simctl` can capture
it, so it stays scripted.

## 5. The apex hero this feeds

The landing hero shows the five apps (Drive, Photos, Calendar, Contacts, Fit) as an icon row
under the headline, Proton-style. The graphic cycles through each app's **frame 1**:

- **Desktop:** a laptop and a phone side by side, both switching to the same app at the same
  moment, showing the same content (rule 6) — "your data on every device" without a word.
- **Mobile:** the phone alone.
- One clock drives the icon row and both devices; hovering or tapping an icon stops on that app;
  reduced motion shows Drive's still frame. Icons jump to that app's card in the Apps carousel.

The current hero art (`M1Hero`, devices around the relay) moves to the *How it should be* block
it illustrates, and the "app ecosystem" sentence moves into the *Publish anywhere, trusted
everywhere* block. The hero waits on the `desktop/macoslanding` frame 1 of all five apps.

**As built (2026-11-20)** — `web/apex/src/landing/hero/` (`HeroShowcase.tsx`, `hero.css`), data in
`carousel/landingApps.ts` `HERO_APPS` / `desktopShot`:

- The laptop shows the published `desktop/macoslanding` frame 1 of all five apps, and the phone
  `android/phonehero` — an Android emulator paired into the same realm (`store-screenshots.md`
  §10.3) — so both devices show the same content (rule 6), en/de, light/dark.
- Icon order and the clock: Drive, Photos, Calendar, Contacts, Fit, every 4 s (`ADVANCE_MS`). A
  hover or keyboard focus holds an app. Every icon links to its app's own page (`/apps/<app>`, not
  the Apps section below — scrolling the visitor down read as a broken link); on touch the first
  tap shows the app and stops the clock, a tap on the showing app opens its page.
- The pause/play button (WCAG 2.2.2) sits in the laptop screen's corner and appears only on hover
  over the devices or keyboard focus; beside the icons it read as a sixth app. Never on touch.
- ⚠ The devices are sized by the viewport's **height** as well as its width, so headline, row,
  devices, CTA and *Learn more* fit one screen from a 768 px-tall window up (`hero.css`).
- Not done from the plan above: `M1Hero` was **not** moved into *How it should be* — that block
  already has its own drawing (`AnswerArt`), so `M1Hero` is simply off the page; and the "app
  ecosystem" lede stayed in the hero.

## 5a. As built: the app pages' platform switch (2026-11-22)

Every app page (`/apps/<app>/<lang>`) now shows **Mac | Android | iOS | Windows | Linux | Web**, and below
the switch that platform's one way to get the app: Platform first, Distribution second.

- **One table:** `web/apex/support-pages/platforms.ts`. The panels and the *Every device* row are
  derived from it, so availability can no longer drift per app and language.
- **URLs:** `/apps/<app>/<lang>/<platform>` is a static page, canonical to the language page. The
  language page selects the visitor's system before first paint; ChromeOS and unknown systems get Web.
- **Linux** (added 2026-12-05) follows the committed `store/linux-release.json`: available exactly when
  the release lists the app's package, linking its APT download page (`desktop-linux-port.md` §15).
  No Linux captures exist, so the tab shows the Android story, like Windows.
- **iOS** stays `soon` until App Review lets the apps through.
- **Windows** goes through the Microsoft Store (`desktop-windows-port.md` D7). ⚠ An app turns
  available only by setting `published: true` in `MICROSOFT_STORE`, after its listing is live.
  **Control and Drive go first;** the other four follow in one go once the review has proven itself.
- **Web** is `limited`, with a per-app note of what the browser lacks, checked against the code on
  2026-11-22. ⚠ Re-check a note when that web app gains the feature.
- ⚠ A first-time visitor to an app route now lands in onboarding (`SessionLayout`), not the landing
  page, or "Open in your browser" would drop them back on the homepage.

## 5b. Decisions for the next iteration (2026-11-22)

1. **One story per app, for every surface.** Hero = frame 1, overview carousel = frames 1–3, app
   page and stores = that platform's full set (§3). Today each surface has its own list of screens.
2. **Captions above the screenshot, in the style of the Control and Photos Android frames**,
   consistently for every app on stores and app pages. The hero stays bare (closes Q1).
3. **Control gets a story too.** §3 does not cover it, and it is the first install on every native
   platform.
4. **Finished marketing assets live in the `tenshu-marketing` repository**, beside the product video.
   This repository keeps the story definitions and manifests; nothing binary goes under `store/`.
5. **Windows:** reserve every app in Partner Center, publish Control and Drive first.

## 5c. As built: the site reads one story table (2026-11-22)

`web/apex/support-pages/stories.ts` holds each app's published frames and their captions. The landing
carousel shows them bare on Android. The app pages show them with the caption above the phone. The
hero stays on each app's frame 1.

- ⚠ A frame joins the table only once it is published under `android/phonehero`, so the stories are
  short until the rest are captured: Drive 4, Calendar 3, Contacts 5, Fit 3, Photos 5.
- ⚠ The landing carousel and the story apps' pages show the Android story to every visitor, with no
  iPhone switch. The carousel defaults by OS, so Mac and iPhone visitors would otherwise get the old
  captures. Bring the switch back per app once that app has iPhone story frames.
- ⚠ Control's own page keeps its old captures and its switch. A caption must never sit over another screen.
- The narrow landing cards and the support hub are unchanged. French captions are unreviewed.
- **The app page's carousel follows its platform switch (decision 1, 2026-11-24).** Mac shows the
  same frames and captions from the Mac window captures (`desktop/macoslanding/<lang>/NN-screen`,
  2560 × 1600 with the title bar), in no device frame: the image's own 16:10, a small radius and the
  frames' shadow, as wide as the hero column. Android, iOS, Windows and Web show the Android story,
  since iPhone, Windows and web story frames do not exist yet. The carousel's own switch never
  offers the Mac.
  - ⚠ A frame with no Mac capture is skipped on Mac, and an app with none at all shows its Android
    story there. Drive has its whole story on the Mac since 2026-11-25 (03-backup needed the desktop Synced Folders fix that reads Control's backup row, `drive-synced-folders-phase2.md` §4.2; ⚠ capture it mid-pass: add photos with distinct bytes, since Drive dedupes content and a re-added batch never starts a pass), and 06-share-folder since 2026-11-27 (§5f), Contacts 3 of 5, the others their whole story. ⚠ The Mac 04-share-link frames show links revoked right after capture. A throwaway realm on the Mac is a DEV run of the desktop apps with their own data root (`TENSHU_DATA_DIR`/`TENSHU_IPC_DIR`, as `run-control-desktop-local-commerce.sh` sets): the capture realm and the installed apps stay untouched (§5f).
  - How: the entry carries `macShots` and a `shotSet` (`data-hub-set` on its panel; generate.ts
    `appShotSet`). Each platform page renders its set already selected, so it works without
    JavaScript; the language page renders the default (Mac) and its pre-paint script, now at the
    hero's end, rewrites the set with the download panel. The hub script honours `data-hub-set` over
    the stored `tenshu.shotPlatform`, so a landing page choice never overrides an app page. Switching
    platforms is still navigation; there is no client-side switch to keep in step.
  - The landing carousel and the support hub never set either, so they are unchanged.

## 5d. Plan: the iPhone story round (2026-11-24)

The app pages' switch (§5c) shows the Android story on iOS until this round lands; the same
captures then serve the App Store screenshots and Apple's header and search-results assets
(iOS 27 only, never an Android device: Guideline 2.3.10). Published under `ios/iphonehero`, and the
app pages map iOS to that set exactly as they map Mac to `desktop/macoslanding`.

**What iOS can show (rule 5: a platform shows only what it ships).** The renderer skips a frame
with no capture, so a shorter story needs no second caption table.

| App | Frames on iPhone | Left out, and why |
|---|---|---|
| Drive | 01-files, 03-backup, 04-share-link, 06-share-folder (§5f, 2026-11-27), 05-viewer | none |
| Photos | 01-library, 03-search, 04-editor, 05-duplicates | 02-people. ⚠ Not for want of the feature (`TENSHU_PHOTOS_FACES` is `YES` since 2026-11-29): faces cannot run on a simulator, whose Vision returns wrong landmarks, so the shipping build's face check fails there (3 of 3, `ios-face-grouping.md` §14.4), and the 6.9" frames are simulator-only. A 6.1" phone capture was offered and declined (maintainer, 2026-11-29) |
| Calendar | 01-month, 02-calendars, 04-import | none. ⚠ Never press *Copy from this iPhone* |
| Contacts | 01-contacts, 03-verify, 05-duplicates | 02-invite and 04-import (not on iOS yet) |
| Fit | 01-home, 03-workout, 04-sleep | none. ⚠ Never run its Apple Health import into the capture realm |

**Steps**

1. **One build.** Every first-party iOS app from one master commit (≥ 1.0.1, or the skew fence trips),
   on a new simulator `tenshu-story-iphone69` (iPhone 17 Pro Max, 1320 × 2868). Never the
   `tenshu-shots-*` sims: `store-screenshots.sh` erases them. A fresh sim, because left-over route-1
   key material changes routing (`tech-debt.md`).
2. **Join the capture realm, once for the device.** Control → *I have Tenshu on another device*; the
   maintainer reads the code from the Mac's Control (*Realm Devices → Add new device*), it is typed
   on the sim (no camera), and the maintainer approves after comparing the codes. Then unlock Control
   once, or every app shows *Can't reach Tenshu Control* (route-1 provisioning publishes on unlock).
3. **Walk the capture-realm frames,** light and dark, en and de (per-launch
   `-AppleLanguages`/`-AppleLocale`, so the sim is never erased), status bar pinned with
   `simctl status_bar`. By simulator taps first; the XCUITest walks seed their own data and cannot
   be reused as they are (`FitScreenshots.testStoreScreenshotsFromSyncedRealm` is the one synced
   precedent). Check folder and list counts against the Mac before capturing.
4. **The secret frames from a throwaway realm** (Drive 03-backup and 04-share-link, Contacts
   03-verify): a second sim with Debug builds launched with `TENSHU_DEV_RELAY` /
   `TENSHU_COMMERCE_URL` at the local stack (`scripts/local-commerce-stack.sh`). ⚠ Plain http to
   localhost under ATS is unconfirmed; try it first. Contacts' verify needs a connected contact: an
   invitation from the Android throwaway emulator, redeemed in Drive's paste sheet. 03-backup is the
   throwaway too, so the sim's photo library never backs up into the capture realm.
5. **Review, publish, wire, render.** Look at every capture; publish only the new group; map iOS to
   `ios/iphonehero` in `buildAppPages`; add an iPhone frame target to the marketing renderer.
   ⚠ The App Store upload does not read `ios/iphonehero`: it takes the `ios/iphone69` / `ios/ipad13`
   keys each `listing.json` names. Point each story app's iOS listing at the captioned renders
   (the marketing repo's set, as `store-images/play.py` does for Play) before claiming the App Store
   shows the story. ⚠ The uploader applies one `screens` list to both `iphone69` and `ipad13`, and
   this round captures no iPad: an iPad story needs its own pass, so until then the switch must
   leave the iPad's set as it is (a per-device list, or an iPad pass in the same change).
   **As built (2026-11-24):** all 16 frames captured in en/de, light and dark, and published under
   `ios/iphonehero`; `buildAppPages` gives a story app's iOS page that set (`IOS_STORY_DEVICE`,
   `appShotSet('ios')`), skipping frames with no iPhone capture, and the language page's pre-paint
   script sends iPhone and iPad visitors to it.
   **As built, the App Store switch (2026-11-24):** `listing.json`'s `ios.screenshots` is one entry
   per device slot now (`iphone69`, `ipad13`), each with its own `framed` and `screens`
   ([`store-listings.md`](../how-to/store-listings.md) §4). The marketing renderer's iPhone target
   (`store-images/render.ts --target iphone`, 1320 × 2868, captions from `STORIES`) is published as
   `ios/iphone69framed/<lang>/NN-frame` for the five story apps, and each one's `iphone69` entry
   names those frames, `framed: true`, in story order. Calendar and Photos list `de-DE` → `en` for
   their plain captures (no German ones), so their iPhone entry overrides it with `"languages": {"de-DE": "de"}`. Every `ipad13` entry is unchanged, plain
   captures; Control, Timeline and Mia are unchanged on both. A framed set is checked against the
   manifest, not `screens.json`, since story frame names are not capture names. Nothing has been
   pushed to App Store Connect: the next `store-push.sh` run sends it.
   **Photos 03-search, added 2026-11-28**, once `TENSHU_PHOTOS_ON_DEVICE_AI` shipped on master: captured
   on `tenshu-story-iphone69` from every app built at one master commit, after downloading SigLIP on the
   sim, switching search on and *Index now* over the capture realm's 114 photos. Query "sunset" (en) and
   "Sonnenuntergang" (de). ⚠ The German keyboard's first use draws a wide black Dynamic Island for about a
   minute (iOS, not Photos): wait it out before capturing. Published under `ios/iphonehero` and, rendered,
   `ios/iphone69framed`; listed in story order (`01-library, 03-search, 04-editor, 05-duplicates`).
   ⚠ Contacts 03-verify on iOS is the contact page with the Verified badge and key, not the six-digit
   code: Contacts iOS cannot send an invite, so the code shows only in Drive's redeem sheet.
6. **Clean up.** The maintainer removes the sim from *Realm Devices*; shut both sims down. A booted
   sim left on an old build has been a phantom relay client before.

The maintainer's steps: the pairing code and its approval (2), and removing the device (6).

## 5e. Plan: Control's story round (2026-11-25)

§3a designed Control's five frames and §5b decided it gets a story, but the iPhone round (§5d) and
§5c's table covered only the five apps with seeded content: `STORIES` has no `control` entry, so
Control's app page, its App Store and Play images and its header/search asset still use the old plain
captures. This round closes that, in the §5d order.

| # | Frame (§3a) | Screen | Realm | Platforms |
|---|---|---|---|---|
| 01-home | Your apps and devices, in one place | Home | capture | Android, iPhone, Mac |
| 02-protected | Only your devices hold the keys | Onboarding "Protected by your device" | throwaway | Android, iPhone, Mac |
| 03-recovery | 24 words bring your account back | Recovery phrase | ⚠⚠ throwaway only | Android, iPhone, Mac |
| 04-add-device | Add a device with a code | Add a device, code showing | throwaway | Android, iPhone, Mac |
| 05-storage | Sync free up to 5 GB | Storage, no prices | capture | Android, iPhone, Mac |

- ⚠⚠ **03-recovery shows a real phrase**: capture it only from a throwaway realm that is deleted after,
  never the capture realm, whose phrase would then be public. 02 and 04 are onboarding and pairing
  screens, so they come from a fresh throwaway install too (a code shown is never approved).
- ⚠ **Throwaway frames on the Mac** need the desktop apps as DEV runs with their own data root (§5c, §5f); the
  installed apps were not tried (`DesktopAppPaths.explicitDir()` reads `TENSHU_DATA_DIR` in any build). Control's 02–04 were left out of the Mac set before that was tried.
- ⚠ Rule 5 still holds: a frame a platform does not ship is skipped, not drawn. Check each screen
  exists on each platform before capture; drop the frame for that platform if it does not.
- **Steps:** capture `android/phonehero`, `ios/iphonehero` and `desktop/macoslanding` (en/de,
  light/dark); add `control` to `STORIES` with §3a's captions; then Control's page drops its old
  captures and switch (§5c ⚠), the marketing renderer's targets publish its framed sets, its
  `listing.json` entries point at them (iPad unchanged, §5d step 5), and its header/search asset moves
  to `iphonehero` in `store/creative/apps.json`.
- Header/search assets for all six apps stand on the apex website's white (`--surface`), like the
  captioned iPhone and Mac images (`store-listings.md` §6a).

**As built (2026-11-25).** Four frames on Android and iPhone, en/de, light and dark: 02-protected,
03-recovery, 04-add-device, 05-storage. No Mac set this round.

- ⚠⚠ **No frame 1, on any platform (maintainer, 2026-11-25).** iPhone's Home is an event list, empty in
  a fresh realm, and its Apps tab says *No apps installed.*: route-1 apps never register with Control.
  Android's Apps screen lists the apps, but with one generic icon for all and no working permissions, so
  it does not carry *Your apps and devices, in one place* either. The frame comes back when the Apps tab
  is worth showing.
- **Every frame comes from a throwaway realm**, 05-storage included, so no capture-realm account or
  phrase is ever on a store image. iPhone: `store-screenshots.sh control` against
  `local-commerce-stack.sh` (`TENSHU_SHOTS_RELAY` / `_COMMERCE` / `_MAIL`, with a mailbox stand-in that
  reads the OTP from the commerce log), the story frames copied from `ios/iphone69` under the story's
  names. Android: the same walk (`android_shots.py control`) on a private AVD built against the same
  stack. ⚠ `TENSHU_SHOTS_ACCOUNT_EMAIL=alex@example.com` pins the address the Storage frame shows; a
  pinned address signs up once per pass, so raise the local commerce's `OTP_SEND_PER_EMAIL_PER_HOUR`
  (the default budget runs out after about five passes).
- **Wired:** `STORIES.control`, Control's landing carousel on Android, `listing.json`'s `iphone69` on
  the captioned renders (`ios/iphone69framed`, iPad unchanged), and the header asset on `iphonehero`
  02-protected + 04-add-device. Play's captioned set is rendered, not uploaded.

## 5f. Drive's folder-sharing frame (2026-11-27)

The share lifecycle (`shared-realm-lifecycle.md`, SL-0 to SL-8) makes a shared folder live, so §3a's reserved
frame joins Drive's story as `06-share-folder`, after 04-share-link: the two sharing frames read as one pair, and
the story stays at five (rule 4) on every platform: row 2 (Finder) is in no platform's set, so a Mac that ever gains it
has to drop one. Caption *Shared folders, end-to-end encrypted*; it fits the owner's and the
member's side alike.

- **Screen:** the owner's *Manage access* (its title reads *Share <folder>*) for *Lisbon with Hannah*: the notice *Files you add to this folder later
  are shared too*, *You* (Owner) and *Hannah Becker* (Member).
- **Realms:** two throwaway realms on `local-commerce-stack.sh`, never the capture realm. The member is a real
  second realm that redeemed the invite and accepted the grant, so the roster is the app's own.
- **Names come from the handshake,** not commerce: the redeemer types *Your name as they'll see it* (shown on the
  owner's list), the inviter types theirs in *Save contact* (shown on the member's *Pending* card).
- **Mac (2026-11-27).** The owner is a DEV run of Control, Drive and Contacts on the Mac with their own data root
  (`TENSHU_DEV_ROOT=~/.tenshu-sharestory scripts/run-control-desktop-local-commerce.sh`, and the same
  `TENSHU_DATA_DIR`/`TENSHU_IPC_DIR` for `:drive-desktop:run` and `:contacts-desktop:run`), so the capture realm and the
  installed apps are untouched; the member is Android. The window matches the installed app's (title, chrome,
  1280 × 800 pt). ⚠ Gradle runs are processes named `java`, so `desktop_shots` cannot tell them apart by name, and the
  Add/actions sheet rows carry no AX labels; the round used a private copy that takes `pid:<n>` and clicks by window
  point. ⚠ A `-Duser.language` in `JAVA_TOOL_OPTIONS` did not take on the run task (Gradle's own `-Duser.language` on the
  forked command line wins): pass it through the task's `jvmArgs` in `doFirst` (an init script), and the appearance as `--args="-AppleInterfaceStyle Light|Dark"`. No Keychain prompt this time.
- **Android and iPhone.** The round found that iOS Drive could not share as the owner (a 402 on the share's first
  upload: Drive's process had no commerce session to ask for the folder's allowance). The iPhone frames were captured
  after that fix (`c036735b`), from a fresh realm whose Control signed in to storage **before** Drive first opened;
  otherwise Drive is elected the runtime and gets 401s. The member is Android in both captures.
- **Photos:** the iPhone owner's folder holds the generated *Lisbon with Hannah* photos (`store/fixtures/people/prompts.md` A5, D5),
  which live outside the repo in `~/Movies/Tenshu promo/photos/`. The frame itself shows none.
- ⚠ **Mechanics.** On the emulator, `cmd uimode night` and `cmd locale set-app-locales` both restart Drive onto Home:
  navigate back to the screen after each switch, then capture. `settings put global sysui_demo_allowed 1` before
  the demo status bar. `store-publish.sh` replaces each `<platform>/<device>/<lang>` folder whole, so the published
  01–05 go back into the folder (by their manifest hashes) before 06 is published beside them.

## 5g. Plan: the web story round (2026-11-28)

Every app page's Web view shows the Android story today: no app has a browser capture. This round
captures the story frames the web apps ship, in the browser, so the Web view shows them the way the Mac
view shows its window captures.

**Format.** `web/webhero/<lang>/[dark/]NN-screen`, 2560 × 1600: the web app's page at 1280 × 800 CSS px
and device scale 2, with no browser chrome, drawn on the page as a plain window like the Mac captures
(`appCarousel.css .hub-shot--web`). Same frame names as every other platform, so the captions apply
unchanged.

**What the web can show (rule 5).** From §3a's *Where* column and each app's web note
(`support-pages/platforms.ts` `webNotes`); check each again on screen before capturing it:

| App | Frames on web | Left out, and why |
|---|---|---|
| Control | 03-recovery, 05-storage | 02-protected (a device keystore screen; the browser holds keys differently), 04-add-device (approving needs a native app) |
| Drive | 01-files, 04-share-link, 05-viewer, 06-share-folder | 03-backup (backup and synced folders need a native app) |
| Photos | 01-library | 02-people (named people only, no grouping), 03-search (content search not on web), 04-editor and 05-duplicates (native, §3a) |
| Calendar | 01-month, 04-import | 02-calendars (§3a: native; check whether the web list shows the subscribed holidays, and capture it if it does) |
| Contacts | 01-contacts, 02-invite, 03-verify, 05-duplicates | 04-import (a file-picker button, no screen) |
| Fit | 01-home (History), 03-workout | 04-sleep (§3a: native) |

**The tool.** `pnpm -C web --filter @tenshu/store-frame web-shots` (`web/store-frame/src/webShots.ts`):
one visible Chromium window on a saved profile (`~/.tenshu-web-shots`, mode 0700), driven over
127.0.0.1:9333 (`/open` with locale and colour scheme, `/goto`, `/click`, `/fill`, `/text`, `/shot`).
⚠ Every request carries the token the driver writes at start (`~/.tenshu-web-shots.token`, mode 0600,
header `x-web-shots-token`) and a loopback Host: loopback alone would let any page in an everyday browser
drive the window, and a DNS-rebinding page read the realm's text.
`/shot` writes the published key form under `store/<app>/screenshots/web/webhero/…` and refuses a frame
that is not 2560 × 1600. Once per machine it needs the full browser:
`pnpm -C web --filter @tenshu/store-frame exec playwright-core install chromium`.

**Steps**

1. **Join the capture realm, once.** `/open`, `/goto https://tenshu.app/start` and take the web
   onboarding's path for joining as another device; the maintainer approves it in the Mac's Control
   (*Realm Devices → Add new device*) after comparing the codes. The profile keeps the session for the whole round. Check that every app
   opens with the capture realm's content (folder and list counts as on the Mac) before the first frame.
2. **Walk the capture-realm frames,** en and de, light and dark (`/open` with `locale` and
   `colorScheme`; the web apps follow both). Drive, Photos, Calendar, Contacts and Fit, per the table.
3. **Frames that show a secret or need a second person come from throwaways,** as on the other
   platforms: Drive 04-share-link and Contacts 02-invite/03-verify show a real link or code
   (revoke the link and cancel the invite right after the frame), Drive 06-share-folder needs a member
   (§5f's local pair), and Control's 03-recovery shows a real phrase. Control's frames come from a fresh
   browser profile on a local apex against `local-commerce-stack.sh` (`WEB_SHOTS_PROFILE=<scratch dir>`,
   Turnstile off), never the capture realm, so its phrase and its throwaway account never reach a store
   image; 05-storage shows the pinned `alex@example.com` (§5e).
4. **Review, publish, wire.** Look at every frame; `scripts/store-publish.sh <app>` publishes the
   `web/webhero` groups (nothing else is local); the app pages pick them up (as built below); deploy apex.
5. **Clean up.** The maintainer removes the browser from *Realm Devices*; delete `~/.tenshu-web-shots`.

The maintainer's steps: the pairing approval (1) and removing the device (5).

**As built, the capture-realm frames (2026-11-28).** 36 frames published, en/de × light/dark: Drive
01-files and 05-viewer (`IMG_5116`, as on the Mac), Photos 01-library, Calendar 01-month and 04-import
(`/transfer`), Contacts 01-contacts (Aiko Tanaka open) and 05-duplicates, Fit 01-home and 03-workout.
- **Contacts 04-import is left out on web:** it is only a button that opens the system file picker, so
  there is no screen to show, and importing would add contacts to the capture realm.
- **Calendar 02-calendars stays native:** the web Subscriptions page is one row and a note that the
  phone and desktop fetch subscriptions.
- **Fit 01-home is History on web:** the dashboard shows today, and the seeded activity is from the week
  of Nov 16, so its rings read 0.
- ⚠ **Web Drive was not translated yet:** its German frames show English UI (see the second batch below).
- ⚠ Driving it: a hash URL does not open a Drive folder or the viewer on a fresh load, and Fit's workout
  hash only works from History, so the walk clicks through (folder names and workout titles are the
  same in every language). Move the mouse out of the frame before each shot (`/move`), or a row keeps
  its hover. `WEB_SHOTS_CHANNEL=chrome` drives the installed Chrome when playwright-core's Chromium
  download is unavailable.
- ⚠ Check the realm's root before the first frame: a cleanup done in the Mac Finder left a visible
  `Trash` folder at the root (removed by hand, with the maintainer's OK).

**As built, the second batch (2026-11-28).** 12 more frames, en/de × light/dark:
- **Drive 04-share-link and Contacts 02-invite** come from the capture realm. Each link or invitation
  was revoked right after its frame (Drive → Shared links, Contacts → Invitations), so the realm keeps
  no live link.
- **Control 05-storage is the only Control frame on web.** It comes from a throwaway Free account
  (`alex@example.com`) on `scripts/local-commerce-stack.sh` and a local apex (`:5173`), so the
  maintainer's plan and email never show. Control web has no recovery-phrase screen yet ("coming
  soon"), so 03-recovery stays native.
- ⚠ **The apex keeps a stored language** and ignores the browser locale once one is set. Pick it in
  Settings with `/select {"selector":"select","value":"de"}` (it is a native `<select>`), and set it
  back to `auto` afterwards.
- ⚠ **Hide the dev server's own overlay** ("mock devtools", "Reset local state") before a local-apex
  shot: `/style {"css":".fixed.bottom-3.z-50{display:none!important}"}`.
- **Contacts 03-verify** comes from two throwaway accounts on the local stack: Alex invites, Sam
  redeems, and Alex's *Review* dialog shows the six digits, with *The codes match* ticked and *Your
  name* filled. The invitation stays accepted but unsaved, so every pass reopens the same dialog.
  The web Contacts UI follows the apex's stored language, so each pass sets it first (`/select`).
- **Drive 06-share-folder** is the owner's Share screen for *Lisbon with Hannah*, as on the native
  platforms: Alex shared the folder with the contact (renamed *Hannah Becker* in Contacts), and Sam
  accepted the grant, so the roster is the app's own. The web screen keeps its notice that the browser
  does not publish shared changes itself. It needed the roster to name *You* and the contact
  (`web/drive/src/lib/members.ts`); before that, both rows read *Unnamed*.
- ⚠ The pair needs accounts that sync. Before the `EntitlementWriter.saveSignedEntitlement` fix, a
  web-only sign-up kept its dev-signed genesis entitlement and the relay refused every push
  (`402 entitlement_invalid`) while the UI showed a working Free plan.
- ⚠ **Redeeming on the local stack:** the link names `tenshu.app`, and the redeem page hands the
  parser the URL as opened, which only accepts `https://tenshu.app/i#`, so a `localhost` redeem fails
  as "Couldn't connect right now". The round patched `redeem.tsx` locally (not committed) to pass
  the canonical prefix. Open each new link from `about:blank`: a hash-only navigation on `/i` keeps
  the previous link's error. `/value` reads a link out of its input, `/console` the page's console.
- **German web Drive retaken (2026-11-28)** once drive.tenshu.app ran the translated build: 01-files,
  05-viewer and 04-share-link, light and dark, from the capture realm, each link revoked after its frame.
- ⚠ **A capture profile can lose its realm.** Twice the browser's IndexedDB for tenshu.app was gone
  at a window reopen (`/open`), both after the disk had filled while the window was open: Chrome
  logged "Creating DB … since it was missing". Re-pair it, and check the root before a frame. To pair a
  browser with desktop Control, copy the code under the QR on Add new device's **Show** tab into the
  browser's "Or paste the pairing code". Pairing through a phone joins the phone's realm. Judge the
  realm only after its first sync has finished (a few minutes): mid-sync the root shows a partial,
  misleading listing.
- ⚠ Photos' trash folder (`Trash`, UUID-prefixed names) came back at the capture realm's root within
  hours of being deleted, with an older stray photo: check the root and clear it before 01-files.

**As built, the site side (2026-11-28).** `ShotPlatform` gained `web` and an entry `webShots`;
`buildAppPages` reads `web/webhero` (`WEB_STORY_PLATFORM` / `WEB_STORY_DEVICE`, stories.ts), the Web view
selects that set (`appShotSet('web')`) and the language page's pre-paint script does too; an app with no
web frames still shows Android there. The Mac window rules have `web` twins (`appCarousel.css`,
`support.css`). `CAROUSEL_MAC_SHOT_SIZES` now names the wide right column, which it had lagged since the
column grew.

## 5h. As built: the Linux story (2026-12-06)

Every Mac frame but Fit's 03-workout now has a Linux twin, captured in the GNOME VM over the same capture realm
(`desktop/linuxlanding`, `docs/how-to/store-screenshots.md` §10.4), and each app page's Linux view
shows them (`appShotSet('linux')`) where it used to show the Android story. Windows still shows Android.

| App | Frames |
|-----|--------|
| Drive | 01-files, 03-backup, 04-share-link, 05-viewer, 06-share-folder |
| Photos | 01-library, 02-people (cover photos only: Linux has no face backend), 03-search, 04-editor, 05-duplicates |
| Calendar | 01-month, 02-calendars, 04-import |
| Contacts | 01-contacts, 04-import, 05-duplicates |
| Fit | 01-home, 04-sleep |

- Fit's 03-workout is missing: the VM has no map region, so the route reads *Map not available*.
  Download one in Maps, then capture it.
- ⚠ Fit's frames show its in-window *File* menu bar, unthemed in dark mode: desktop Fit has no other
  import route. Retake them once it does.
- 06-share-folder's member is a second throwaway realm in the same VM, not a phone (§5f's owner/member
  rules otherwise unchanged).

## 6. Order of work

1. Seeded content (§4.1), Calendar / Contacts / Fit first — every later step reads it.
2. Desktop frame 1 for all five apps — unblocks the hero (§5).
3. The hero itself, in `web/apex`.
4. The remaining frames of §3 on every platform, then the manual desktop captures.
5. Re-point each `store/<app>/listing.json` `ios.screenshots.<device>.screens` and `landingApps.ts`
   `LANDING_SCREENS` at the new keys, in §3's order.

## 7. Open questions

- **Q1 — captions.** Closed: §5b.2.
- **Q2 — Windows.** Open: desktop captures are macOS-only here, and the Store listings for Control
  and Drive now need a Windows set.
