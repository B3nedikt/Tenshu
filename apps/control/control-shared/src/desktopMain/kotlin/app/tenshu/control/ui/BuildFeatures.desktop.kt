package app.tenshu.control.ui

/** On for desktop: there's no app store, so the in-app checkout CTA (→ Stripe in the browser) is fine. */
actual val inAppCheckoutEnabled: Boolean = true

/** No store on desktop: Stripe, in the browser. */
actual val billingRail: app.tenshu.control.data.BillingRail = app.tenshu.control.data.BillingRail.STRIPE

/**
 * True on every desktop (`photos-ai-windows.md` §3): the proxy binds a face pair by capability, not by
 * OS (`DesktopFaces`) — Apple Vision + the ONNX embedder where `MacFaces.runsHere`, YuNet + the ONNX
 * embedder everywhere else, a Mac without Vision included — and declares that pair's runtime on each
 * (`desktopSupportedModelRuntimes`). Keep the two in step.
 */
actual val faceClusteringRunsHere: Boolean = true

/**
 * True on every desktop (`photos-ai-windows.md` A2): the pet pair is ORT plus an upright decode, and the
 * proxy binds one by capability, not by OS (`DesktopPets`) — the Vision path's ImageIO where
 * `MacFaces.runsHere`, `javax.imageio` everywhere else, a Mac without Vision included — and declares
 * the pet runtime on each (`desktopSupportedModelRuntimes`). Keep the two in step.
 */
actual val petRecognitionRunsHere: Boolean = true

actual val pairingScanHintsSameComputer: Boolean = true

/** Off on Windows until Windows Hello lands; macOS and Linux keep the entries. */
actual val unlockSettingsShown: Boolean =
    !System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
