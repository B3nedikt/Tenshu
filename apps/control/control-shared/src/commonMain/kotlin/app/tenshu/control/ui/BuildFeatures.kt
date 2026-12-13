package app.tenshu.control.ui

import app.tenshu.control.data.BillingRail

/**
 * Whether this build ships the **in-app "Subscribe to a paid tier" CTA** (the Stripe checkout shortcut
 * in the plan picker) **and the Services screen's "Manage subscription" button** (the Stripe billing
 * portal, where plans and payment methods change — external payment just the same). Purchase always happens on Stripe's hosted page in the system browser — the
 * in-app CTA is only a *steering shortcut* to it, so gating it is a distribution-channel concern, not a
 * change to how buying works.
 *
 * Defaulted per platform:
 *  - **Desktop = true** — no app store; "Get more storage" → browser → Stripe is the natural funnel.
 *  - **Android = false** — a Play-Store build must not steer users to external payment (Google Play
 *    Payments policy). The account still *reflects* whatever tier the entitlement grants (the Services
 *    screen reads the synced `StorageStatus` regardless), and users subscribe on the web; only the
 *    in-app purchase CTA is dropped.
 *
 * Paid storage is a cross-platform service, so this "buy on the web, reflect entitlement in-app" model
 * keeps the store builds policy-clean **without native IAP** (a separate track). A
 * sideloaded Android build (not distributed through Play) can flip its actual to `true` — Play's rules
 * don't apply off Play. Control has no iOS UI; the web app (drive.tenshu.app) is a separate TypeScript
 * project that gates this itself. See docs/proposals/commerce-accounts-and-sessions.md §9.4c.
 */
expect val inAppCheckoutEnabled: Boolean

/**
 * The rail this build sells paid plans through (`commerce-store-link-out.md` D1–D3): Play Billing in
 * a Play build, Stripe on desktop and in an Android APK distributed outside Play
 * (`-Ptenshu.android.billingRail=stripe`). [inAppCheckoutEnabled] is true exactly on the Stripe rail.
 */
expect val billingRail: BillingRail

/**
 * Whether this build can run the face pipeline, and so whether Settings offers **Group photos by
 * people** (`photos-people-and-pets.md` §12.12).
 *
 * ⚠⚠ A build fact, not a catalog guess: inferring it from the catalog conflates
 * "this platform cannot" with "the catalog is unreachable", and any fallback between the two gets
 * one of them wrong. Each face pair needs a detector only some platforms have:
 *  - **Android = true**
 *  - **Desktop = true** on macOS, Windows and Linux: Apple Vision detects where it runs
 *    (`FaceModel.ONNX_VISION_RUNTIME`, `ios-face-grouping.md` §10.8), YuNet on ORT everywhere else
 *    (`FaceModel.ONNX_YUNET_RUNTIME`, `photos-ai-windows.md` §3); ORT embeds on both.
 */
expect val faceClusteringRunsHere: Boolean

/**
 * Whether this build can run the pet pipeline, and so whether Settings offers **Recognise your pets**
 * (`photos-pets.md` §10.9). The same kind of build fact as [faceClusteringRunsHere], and no longer the
 * same answer: the pet pair needs no OS detector, only ORT and an upright decode.
 *  - **Android = true**
 *  - **Desktop = true** on macOS, Windows and Linux (`photos-ai-windows.md` A2): macOS decodes with
 *    ImageIO, the others with `javax.imageio`.
 */
expect val petRecognitionRunsHere: Boolean

/**
 * Whether the pairing wizard's Scan tab tells the user how to pair a browser **on this same
 * computer**, which can neither be scanned by this device's camera nor scan its screen: Show and
 * copy the code, or paste the browser's code via "Enter code instead". Desktop only; on a phone the
 * browser is on another screen and the camera works.
 */
expect val pairingScanHintsSameComputer: Boolean

/**
 * Whether Settings offers **Unlock** (biometric unlock) and **Advanced → Security** (the app lock).
 *
 * ⚠ False on **Windows**: there is no Windows Hello path yet, so the Unlock page could only say
 * "biometric isn't available", and the at-rest switch under Security cannot be turned off there.
 * Hidden until Windows Hello lands (planned for the next release), rather than shown broken.
 */
expect val unlockSettingsShown: Boolean
