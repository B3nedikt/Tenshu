package app.tenshu.photos.ui

import app.tenshu.photos.ui.screens.collections.IndexingRemedy

/**
 * What People's not-indexed line asks the user to do (`peopleStatusLine`): the Control this Photos
 * talks to indexes on its own schedule, and that schedule is the platform's.
 *  - **Android = [IndexingRemedy.WAIT_FOR_IDLE_AND_CHARGING]**: WorkManager runs the pass while the
 *    phone is idle and charging, Control open or not.
 *  - **Desktop = [IndexingRemedy.INDEX_NOW]**: the scheduled pass runs only inside a running Control,
 *    on mains power and after five minutes without input, so *Index now* is the remedy to name
 *    (`inference-service.md` §32.9, §34).
 */
expect val indexingRemedyHere: IndexingRemedy

/**
 * Whether the Control this Photos talks to can group faces at all, and so whether the People
 * section may explain itself when it is empty (`photos-people-and-pets.md` §6a).
 *
 * ⚠⚠ A build fact, mirroring Control's own `faceClusteringRunsHere`, for the same reason: the proxy
 * answers `NO_BACKEND` **before** it looks at consent, so on a platform that cannot run the face
 * pipeline that is the only reason it ever gives. From here it is indistinguishable from an Android
 * phone that has not downloaded the models yet, and only the second has a remedy. Without this flag
 * desktop Photos would tell its user to download a model desktop Control does not offer.
 *  - **Android = true**: Photos always talks to the Control on the same phone.
 *  - **Desktop = true**, with Control's: macOS Control runs Apple Vision + ORT
 *    (`ios-face-grouping.md` §10.8), every other desktop Control YuNet + ORT (`photos-ai-windows.md` §3).
 *
 * ⚠⚠ **A build fact says what a Control OF THIS BUILD can do, not the one actually installed.** An older
 * Windows or Linux Control has no face backend, and House Rule 9's lockstep is a release practice, not a
 * guarantee on a user's machine. So the one claim that needs a remedy the Control must hold — "download
 * the face models" and its button — is also gated on what Control's catalog lists here
 * (`ControlModelOffer`, `rememberFaceModelOffered`); everything else stays on this fact.
 */
expect val faceGroupingRunsHere: Boolean

/**
 * Whether the Control this Photos talks to can group pets, and so whether the *People & pets* section
 * can exist here to say it is loading or that its read failed (`photos-ai-windows.md` A2). Its own
 * fact, mirroring Control's `petRecognitionRunsHere`: the pet pair needs no OS face detector, so it
 * runs where faces do not. ⚠ It gates only the section's loading, failure and empty handling — every
 * line that talks about faces stays on [faceGroupingRunsHere].
 *  - **Android = true**: the phone's Control runs RF-DETR + DINOv2-S on ORT.
 *  - **Desktop = true**: every desktop Control runs the pet pair, a Mac without Vision included.
 *
 * ⚠ Not gated on Control's catalog, unlike faces' download line: nothing this fact gates asks for a
 * download or names a remedy. Beside an older Control without the pet pair the pet read fails or answers
 * `NO_BACKEND`, which Photos reads as no pets (`photos-pets.md` §10.12), so the section says only what it
 * already says on a library with nobody in it.
 */
expect val petGroupingRunsHere: Boolean

/**
 * Whether the places map (`photos-places-map.md` PM-2) is offered here, as a tile on the Collections tab.
 *  - **Desktop = true**: map and list side by side (PM-D4).
 *  - **Android = true**: the map over the list's sheet on a phone (PM-4).
 */
expect val placesMapHere: Boolean

/**
 * Whether the setup sheet offers *Also use mobile data* (`photos-feature-onboarding.md` OB-D2): on
 * phones and tablets only. **Android = true**, **desktop = false** (a desktop's network is not metered
 * in a way the user chooses here).
 */
expect val setupOffersMobileData: Boolean
