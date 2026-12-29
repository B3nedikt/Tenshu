---
# Tenshu Photos support — store-presence-and-support-pages.md §4 (S6). First-draft copy.
# Body format: support-pages/generate.ts (platform blocks, shot: slots, {source: …}).
# Every feature claim follows store/photos/claims.md (iOS) and the code it names: photos-ios for
# iPhone and iPad, photos-shared-ui and photos-shared-logic for Android and Windows (photos-desktop,
# and store/photos/windows/ for the Microsoft Store listing it matches). Photos is not distributed
# on macOS or the web yet, so it has no page there. Windows slots are placeholders (no Windows
# capture pipeline); each names a screen screens.test.ts accepts. iOS slots resolve to the published iPhone
# captures (ios/iphone69, light, en); Photos has no published Android phone captures
# (android/phone), so the Android block shows Control's only.
# ⚠ iOS has no share action; search by description is on since 2026-11-27 and face grouping since
# 2026-11-29 (both iOS 26+, set up in Photos' own Settings → Models, not Control's): keep the two
# platform blocks apart rather than describing Android's People on the iPhone page. No platform can
# share or export a photo yet (PH-G11). Every one edits: crop, adjust, filters and markup, saved
# beside the original or as a copy (photos-editing.md ED-1…ED-4; PhotoEditorScreen.kt, EditEngine.*.kt,
# ios/photos-ios/Sources/PhotoEditorScreen.swift). Windows groups people and pets in Control's
# Settings → Models, like Android (YuNet + AuraFace, onnx+yunet; docs/proposals/photos-ai-windows.md),
# and opens HEIC through WIC once the HEIF and HEVC Store extensions are installed
# (ui-core ImageCodecAdvice.kt names the missing one), and camera RAW through WIC once the Raw Image
# Extension is installed (desktop-windows-port.md §3.13; verified on generated DNGs only). It has no
# video posters yet (store/photos/windows/en-US/description.txt claims none).
app: photos
name: Tenshu Photos
lang: en
title: Tenshu Photos support
description: Help for Tenshu Photos on {platform}: how to get started, how your photos stay private, answers to common problems, and how to reach support.
platforms: ios, android, windows
defaultPlatform: ios
---

## Get started {#get-started}

Tenshu Photos shows your photos and videos in one library, the same on each of your devices.
Tenshu Drive backs up your photos, and Photos shows what has been backed up, from this device and
your others. Photos works together with Tenshu Control, which holds your keys and connects your
devices. Set up Control first.

::: ios
On iPhone and iPad, Tenshu Drive backs up your photos when it is installed. Without Drive, Photos can back them up itself: **Settings** → **Backup**.

1. **Install Tenshu Control** from the App Store, and open it.
   ![Tenshu Control's welcome screen on iPhone, with the buttons "Start fresh on this device", "I have Tenshu on another device" and "Recover from a recovery phrase"](shot:control/01-welcome)
2. **Set up Control.** Tap **Start fresh on this device**, then **Continue**. Write down your
   recovery phrase and keep it somewhere safe. Then tap **Turn on sync** and enter your email
   address to get a storage plan. Without one, your data stays on this iPhone. If you already use
   Tenshu on another device, tap **I have Tenshu on another device** instead, so your photos can
   reach this iPhone.
   ![Tenshu Control saying "You're set up", with a "Turn on sync" link above the 24 words of the recovery phrase](shot:control/03-recovery-phrase)
3. **Back up your photos with Tenshu Drive.** To put photos from this iPhone in your library,
   install Tenshu Drive from the App Store and back up your photos there. Drive asks for access to
   your photo library. Without Drive, turn on **Back up my photos** in Photos' **Settings**
   instead: Photos asks for access only then. If your photos are backed up from another device
   already, you can skip this step.
4. **Install Tenshu Photos** from the App Store, and open it. Photos finds Control on its own. If
   it asks you to set up Tenshu Control, finish step 2 first. Photos opens on **Library**, which
   says **No Photos Yet** until your backed-up photos arrive.
   ![Tenshu Photos' library on iPhone: a mosaic of photos, grouped by day](shot:01-library)
5. **Browse your library.** The button at the top of **Library** changes how it is grouped: a
   mosaic, or by day, month or year. Drag the scrubber at the side to jump through the years.
   ![Tenshu Photos' library grouped by month](shot:05-months)
6. **Open a photo.** Tap it to see it full screen. Pinch to zoom, and swipe to the next one. Tap
   the heart to add it to your **Favourites**. Under **More**, **About** shows its date, details
   and albums, and you can **Add to Album** or **Move to Trash**.
   ![One photo full screen in Tenshu Photos, marked as a favourite with its heart](shot:04-viewer)
7. **Make albums.** Open **Collections** and tap **New album**. To add photos, touch and hold one
   in **Library**, tap the others you want, and tap **Add to Album**. In an album, the
   **Album options** button renames or deletes it. Deleting an album keeps its photos.
   ![An album in Tenshu Photos, with its photos in a grid](shot:03-album)
8. **Find duplicates and empty the trash.** **Collections** also has your **Favourites**, your
   years, **Duplicates** and the **Trash**. **Duplicates** finds exact copies of the same photo.
   Each set says **N identical copies — tap the one to keep**: tap that copy, and confirm **Move
   the other copies to the trash?** with **Move to Trash**. With the **Delete permanently** switch
   on, the other copies are deleted for good instead (**Delete for Good**). In the **Trash**, restore a photo,
   delete it for good, or empty the whole trash.
   ![Tenshu Photos' Collections: Favourites, Duplicates, albums with their covers, the years and the Trash](shot:02-collections)
9. **Search.** Tap **Search** and type part of a file name, such as `IMG_74`.
10. **Group photos by people (optional).** On iOS 26 or later, Photos can show the people in your
    photos under **Collections** → **People & pets**. It is off until you turn it on: in Photos,
    open **Settings** → **Models**, download the face model, open **Group photos by people** and
    turn it on for this iPhone. People appear after Photos has looked through your photos, which
    it does while the iPhone is idle and charging, or straight away when you tap **Index now**. To
    correct a name, open the person and tap **Rename**.
:::

::: android
1. **Install Tenshu Control** from Google Play, and open it.
   ![Tenshu Control's welcome screen on Android, with the buttons "Start fresh on this device", "I have Tenshu on another device" and "Recover from a recovery phrase"](shot:control/01-welcome)
2. **Set up Control.** Tap **Start fresh on this device**, then **Continue**. On **You're set
   up**, tap **Turn on sync** and enter your email address to get the free storage plan, so
   your photos can reach your other devices. Then tap **Continue**. Without a plan, your data stays on
   this phone, and you can pick one later under **Services**. Write down your recovery phrase
   under **Settings** → **Set up account recovery**, and keep it somewhere safe.
   ![Tenshu Control's "Pick a plan" screen with the Free plan](shot:control/10-services)
3. **Back up your photos with Tenshu Drive.** To put photos from this phone in your library,
   install Tenshu Drive from Google Play and set up backup there. If your photos are backed up from
   another device already, you can skip this step.
4. **Install Tenshu Photos** from Google Play, and open it. Photos connects to Control on its
   own. If it says **Set up Tenshu Control**, finish step 2 first. Photos opens on **Photos**,
   your library.
5. **Browse your library.** The button at the top changes how it is grouped: a mosaic, or by day,
   month or year. Drag the scrubber at the side to jump through the years. Tap a photo to see it
   full screen, pinch to zoom, and swipe to the next one. Tap the star to make it a favourite.
6. **Make albums.** Open **Collections** and tap **New album**. To add photos, touch and hold one
   in your library, tap the others you want, and tap the **+** icon (**Add to album**). The bin
   icon moves them to the trash. In a photo, **More** offers the same two.
7. **Find duplicates and empty the trash.** **Collections** also has your favourites, your years,
   **Duplicates** and the **Trash**. **Duplicates** finds exact copies of the same photo. Each set
   says **N identical copies — tap the one to keep**: tap that copy, and confirm **Move the other
   copies to the trash?** with **Move to Trash**. With the **Delete permanently** switch on,
   the other copies are deleted for good instead (**Delete for Good**). In the **Trash**, which **Settings** opens
   too, restore a photo, delete it for good, or empty the whole trash.
8. **Search.** Tap the magnifying glass at the top of your library and type part of a file name.
9. **Back up from Photos, and see what is backing up.** Once this phone backs up at least one
   folder, **Settings** lists them under **Backed up from this device**, with what each is doing.
   Turning one off stops it backing up. Below it:
   - **Back up a folder** lists this phone's photo folders. A folder you turn on is backed up by
     Photos or Drive, whichever is running: the two share one backup. Photos does not ask for
     access to your photos itself, so if the list is empty, allow it in your phone's **Settings**
     → **Apps** → **Photos** → **Permissions** → **Photos and videos**.
   - **Skip photos already in Tenshu** doesn't upload a photo whose exact copy is already saved,
     even from another device.
   - **Play videos in the grid** lets videos play silently in your library, one at a time.

   With nothing backed up from this phone yet, **Settings** lists no folders and says to set up
   backup in Tenshu Drive.
10. **Group photos by people (optional).** On Android, Photos can show the people in your photos
    under **Collections** → **People**. It is off until you turn it on: in Tenshu Control, open
    **Settings** → **Models**, download the face models, and turn on **Group photos by people**
    for **This device**. People appear after the phone has looked through your photos, which it
    does while it is idle and charging.
:::

::: windows
On Windows, Photos shows the photos in your Tenshu library. Tenshu Drive adds photos from this PC.

1. **Install Tenshu Control** from the Microsoft Store, and open it. Control lives in the
   notification area, next to the clock.
   ![Tenshu Control's welcome window on Windows, with the buttons "Start fresh on this device", "I have Tenshu on another device" and "Recover from a recovery phrase"](shot:control/01-welcome)
2. **Set up Control.** Click **Start fresh on this device**. Then open **Services** and pick a
   storage plan, so your photos can reach your other devices. Without one, your photos stay on
   this PC. Write down your recovery phrase when Control shows it, and keep it somewhere safe. If
   you already use Tenshu on another device, choose **I have Tenshu on another device** instead,
   so your photos can reach this PC.
   ![Tenshu Control's Services screen with the Free, Basic and Premium plans](shot:control/10-services)
3. **Add photos with Tenshu Drive.** To put photos from this PC in your library, install Tenshu
   Drive from the Microsoft Store and upload them there. If your photos are backed up from another
   device already, you can skip this step.
4. **Install Tenshu Photos** from the Microsoft Store, and open it. Photos connects to Control on
   its own. If it says **Set up Tenshu Control**, finish step 2 first. Photos opens on **Photos**,
   your library.
   ![Tenshu Photos' library on Windows: a mosaic of photos, grouped by day](shot:01-library)
5. **Browse your library.** The button at the top changes how it is grouped: a mosaic, or by day,
   month or year. Drag the scrubber at the side to jump through the years. Click a photo to see it
   full size, zoom in, and move to the next one. Under **More**, **About** shows its date, details
   and albums.
6. **Make albums and favourites.** In a photo, click the star to make it a favourite. Open
   **Collections** and click **New album**. In a photo, **Add to** puts it in an album and **Bin**
   moves it to the trash.
7. **See your photos by place.** If you use Tenshu Timeline, **Places** in **Collections** shows
   your photos by the places you visited.
8. **Edit a photo.** In a photo, click **Edit**. **Crop** crops, turns and straightens it,
   **Adjust** changes its light and colour, **Filters** gives it a look, and **Markup** draws on
   it, adds text or blacks out what you want to hide. **Save** keeps your original: **Revert to
   original**, in the photo, brings it back. **Save as copy**, under **More options**, makes a new
   photo instead.
9. **Find duplicates and empty the trash.** **Collections** also has your favourites, your years,
   **Duplicates** and the **Trash**. **Duplicates** finds exact copies of the same photo. Each set
   says **N identical copies. Choose the one to keep.**: click that copy, and confirm **Move the
   other copies to the trash?** with **Move to Trash**. In the **Trash**, restore a photo, delete it
   for good, or empty the whole trash.
10. **Search.** Click **Search** at the top of your library and type part of a file name. To
    search by what is in your photos, such as `beach` or `dog`, open Tenshu Control, go to
    **Settings** → **Models**, download the model and turn on **Search photos by description**.
    The search then runs on this PC.
11. **Group photos by people and pets (optional).** Photos can show the people in your photos
    under **Collections** → **People**. It is off until you turn it on: in Tenshu Control, open
    **Settings** → **Models**, download the face models, and turn on **Group photos by people**
    for this PC. To group your pets too, download the pet models and turn on **Recognise your
    pets** in the same screen;
    **Collections** then shows **People & pets**. People appear after this PC has looked through
    your photos: click **Index now** in the same screen to start straight away, and leave Control
    running.

**HEIC photos**, such as those from an iPhone, open on Windows with two extensions from the
Microsoft Store: the free **HEIF Image Extension** and the **HEVC Video Extensions**, which are a
paid item on some PCs. Many PCs have both already. With both, HEIC photos get thumbnails, open in
the viewer, and are looked through for search and **People**. If one is missing, Photos says
**This format can't be opened on this PC**, names the extension to install, and offers **Open
Microsoft Store**.

**RAW photos** from a camera open on Windows with Microsoft's free **Raw Image Extension** from
the Microsoft Store. With it, RAW photos added on this PC get thumbnails, open in the viewer,
and are looked through for search and **People**. If it is missing, Photos says **This format
can't be opened on this PC**, names the extension, and offers **Open Microsoft Store**.

**Not on Windows yet:** Videos show no preview frame and don't play in the grid.
:::

## How Tenshu Photos keeps your photos private {#privacy}

- **Your photos are encrypted on your device before they are uploaded.** Tenshu's servers store
  only encrypted data, and they don't have the keys to read it. Only your own devices can read
  your photos. Your albums and favourites are encrypted too. The server can still see some facts
  it needs to sync: how much you store, how many devices you have, and when they sync.
  {source: docs/sync/threat-model.md | Threat model, invariant I1, assets A5 (user data) and A6 (metadata), T-T-07}
  {source: AGENTS.md | House Rule 1: the relay sees ciphertext only}
- **Photos has no ads and no analytics.**
  {source: store/photos/privacy-label.md | Photos' privacy label: no tracking, no advertising or analytics SDK}
  {source: ios/photos-ios/Resources/PrivacyInfo.xcprivacy | Photos' iOS privacy manifest: no tracking, nothing collected}
- **Without a storage plan, your photos stay on this device.** Your photos only go to Tenshu's
  servers, encrypted, once you turn on sync.
  {source: docs/adr/0019-storage-capacity-gating.md | ADR 0019, storage capacity gating: no subscription means zero relay traffic}

::: ios
- **Photos reads the photo library on your device only after you turn on Backup.** Until then it
  sees only the photos you pick. With Tenshu Drive installed, Drive runs the backup and Photos
  does not read the photo library.
  {source: ios/photos-ios/Sources/PhotoBackup.swift | The backup switch is the one place Photos asks for the photo library}
  {source: store/photos/privacy-label.md | "Photos reads the photo library only after the user turns on Settings → Backup"}
- **Grouping by people happens on your iPhone, and only once you turn it on.** Photos finds and
  compares the faces on the device, with Apple's Vision and a face model it downloads from Tenshu.
  What it learns about a face never leaves your iPhone. The names you give people are kept in your
  encrypted library, like your albums.
  {source: docs/sync/threat-model.md | Threat model A40: face templates stay on the device; person names are encrypted realm data}
  {source: docs/proposals/ios-face-grouping.md | Faces on iOS: Apple Vision and AuraFace on Core ML, two-switch consent}
:::

::: android
- **On Android, Photos cannot use the internet itself.** Your photos reach your other devices
  through Tenshu Control, encrypted. If you allow it to see your photos and videos, Photos uses
  that only to list this phone's folders for **Back up a folder**, and backs up only the folders
  you turn on.
  {source: apps/photos/photos-android/src/main/AndroidManifest.xml | Android manifest: the INTERNET permission is removed; READ_MEDIA_IMAGES and READ_MEDIA_VIDEO to list the phone's folders}
  {source: apps/photos/photos-shared-ui/src/commonMain/kotlin/app/tenshu/photos/ui/screens/settings/SettingsScreen.kt | Settings: Back up a folder, one backup shared with Drive}
- **Grouping by people happens on your phone, and only once you turn it on.** Tenshu Control
  finds the faces on the phone. The face library it uses, MediaPipe, sends nothing to Google or
  anyone else. The groups are kept in your encrypted library, like your albums.
  {source: docs/proposals/inference-service.md | Inference service: on-device models, two-switch consent where absence means no}
  {source: apps/control/control/src/main/AndroidManifest.xml | Control's Android manifest removes the Google datatransport upload backend}
:::

::: windows
- **Searching by what is in your photos happens on your PC, and only once you turn it on.** The
  model is downloaded once, and Tenshu Control runs it on this PC. Your photos are never sent to
  a server to be analysed.
  {source: docs/proposals/inference-service.md | Inference service: on-device models, two-switch consent where absence means no}
  {source: store/photos/windows/en-US/description.txt | Photos' Microsoft Store listing: the AI features run on the device}
- **Grouping by people and pets happens on your PC, and only once you turn it on.** Tenshu
  Control finds the faces and your cats and dogs on this PC. What it learns about a face or a pet
  never leaves your PC. Only the names you give them sync, kept in your encrypted library like your
  albums.
  {source: docs/sync/threat-model.md | Threat model A40: face templates stay on the device; person names are encrypted realm data}
  {source: docs/proposals/photos-ai-windows.md | Photos AI on Windows: faces and pets found by Control on the PC, YuNet and AuraFace}
:::

## Common problems {#problems}

### Photos asks you to set up Tenshu Control

Photos keeps your library in Tenshu Control, so Control has to be installed and set up on the
same device first. Install Tenshu Control, open it, and choose **Start fresh on this device**, or
**I have Tenshu on another device** if you already use Tenshu. Then open Photos again.

::: ios
Once Control is set up, it does not need to stay open. Photos works on its own.
:::

### Photos says "Can't reach Tenshu Control"

::: ios
Photos shows what it already has, but cannot load anything new. Tap **Set up** and follow the
steps in Tenshu Control, then return to Photos.
:::

::: android
Your photos appear once Control is running again. Tap **Open Control** and check that Tenshu
Control is installed and set up, then return to Photos.
:::

::: windows
Your photos appear once Control is running again. Open Tenshu Control from the Start menu and
check that it is set up, then return to Photos.
:::

### My library is empty

Photos shows only what Tenshu Drive has backed up, on this device or another one in your realm.
Check these, in order:

1. Tenshu Drive is backing up photos on at least one of your devices.
2. The device that backs them up has a storage plan, if the photos come from another device (see
   below).
3. Both devices are online. Open Photos on both and give it a few minutes.

::: ios
### A photo says "This photo hasn't been downloaded to this device yet"

The photo is in your library, but its image has not reached this iPhone yet. It arrives once the
device that backed it up has uploaded it and both devices are online. That device needs a storage
plan (see below).

### Photos says "Not syncing. This device has no storage plan"

The banner at the top of Photos says your data stays on this device, which here means your photos. They are safe, but they cannot
reach your other devices yet. Tap **Set up storage** to open Tenshu Control, then pick a storage
plan (see below).

### Photos says "Storage full"

The banner shows how much of your plan is used. Your photos stay on this device and nothing is
deleted, but new photos can't sync until you free up space or get more. Tap **Manage storage** to
open Tenshu Control, and choose a larger plan under **Storage**.

### My photos stay on this iPhone

Open Tenshu Control and go to **Settings**. If it says **Local only**, this realm has no storage
plan yet, so your data stays on this iPhone. Open **Storage** and pick a plan. The free plan needs
a verified email address. A redemption code works without one.

### People stays empty on my iPhone

Photos on iPhone and iPad does not group faces itself yet. **People** shows the people grouped
on an Android phone in your realm, once they have synced. **Places** shows the places Tenshu
Timeline has synced.
:::

::: android
### Photos says "Not syncing. This device has no storage plan"

Your photos are safe on this device, but they cannot reach your other devices yet. Tap **Set up
storage**, or open Tenshu Control and pick a storage plan under **Services**. The free plan needs
a verified email address. A redemption code works without one.

### Photos says "Storage full"

Your photos stay on this device and nothing is deleted, but new photos can't sync. Free up space,
or tap **Manage storage** and choose a larger plan in Tenshu Control under **Services**.

### Photos says it is newer or older than Tenshu Control

Photos and Control on the same device have to be from matching versions to keep syncing. Update
both from Google Play. Everything already on the device is safe.

### People is empty

The line under **People** says why:

- **To see people here, turn on "Group photos by people"**: open Tenshu Control, **Settings** →
  **Models**, and turn it on for **This device**.
- **To see people here, download the face models**: download them in Tenshu Control, under
  **Settings** → **Models**.
- **People appear after this device indexes your photos**: the phone looks through your photos
  while it is idle and charging. Leave it on the charger for a while.
:::

::: windows
### Photos says "Not syncing. This device has no storage plan"

Your photos are safe on this PC, but they cannot reach your other devices yet. Open Tenshu
Control and pick a storage plan under **Services**. The free plan needs a verified email address.
A redemption code works without one.

### Search doesn't find photos by what is in them

The line under the search says why:

- **Searching photos by what's in them is switched off for this device**: open Tenshu Control,
  **Settings** → **Models**, and turn on **Search photos by description**.
- **Searching photos by what's in them needs a model on this device, and there isn't one yet**:
  download the model in Tenshu Control, under **Settings** → **Models**.
- **Your photos haven't been looked through on this device yet**: leave Tenshu Control running
  for a while, then search again.

RAW photos added on this PC are found this way once Microsoft's **Raw Image Extension** is
installed (see **Get started**).

### People is empty

The line under **People** says why:

- **To see people here, turn on "Group photos by people" for this device in Control, under
  Settings → Models.** Open Tenshu Control, **Settings** → **Models**, and turn it on for this
  PC.
- **To see people here, download the face models in Control, under Settings → Models.**
  Download them there.
- **People appear after this device looks through your photos. To start now, choose Index now
  in Control, under Settings → Models.** Click **Index now** in Tenshu Control's **Settings** →
  **Models** to start straight away, and leave Control running while it looks through your
  photos.
- **Control doesn't offer a face model for this device yet. Update Control, or try again later.**
  Update Tenshu Control from the Microsoft Store, or try again later.

### Nothing syncs after I restart my PC

Tenshu Control does the syncing, and only while it's running. Open it once and it catches up. To
have that happen on its own, turn on **Start at login** in Control's **Settings**. If the switch
sends you to Windows, turn Tenshu Control on there, under **Settings** → **Apps** → **Startup**.
:::

### I can't share or export a photo

Photos cannot share or export photos yet. To edit a photo, open it and choose **Edit**.

## Requirements {#requirements}

::: ios
- iOS 16 or later, on iPhone or iPad.
- Tenshu Control, installed and set up on the same device.
- To back up photos from this device: a storage plan. Tenshu Drive is optional.
:::

::: android
- Android 7.0 or later.
- Tenshu Control, installed and set up on the same device.
- Tenshu Drive, to back up photos from this device.
:::

::: windows
- Windows 10 version 1809 or later, or Windows 11, on a 64-bit (x64) PC.
- Tenshu Control, installed and set up on the same PC.
- Tenshu Drive, to add photos from this PC.
:::

- To sync between devices: a storage plan. The free plan has 5 GB.

## Contact {#contact}

Write to [support@tenshu.app](mailto:support@tenshu.app). Tell us which app and device you use,
and what you see on screen.

**Support will never ask for your recovery phrase.** Nobody at Tenshu needs it, ever. Anyone who
has it can open everything in your account.
