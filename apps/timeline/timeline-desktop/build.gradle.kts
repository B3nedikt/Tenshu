import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.jetbrains.compose)
    alias(libs.plugins.kotlin.compose)
}

// Shared macOS code-signing (desktop-ipc-client-identity.md P0): registers
// `signDesktopApp`, which signs this module's .app with the configured Apple
// identity so the desktop IPC peer-credential gate can attest it. Self-skips when
// unconfigured; see the script for why hardened runtime is opt-in.
apply(from = rootProject.file("gradle/desktop-app-signing.gradle.kts"))

// Timeline desktop run target (docs/proposals/timeline-app.md). `./gradlew
// :timeline-desktop:run` opens the app over the mock repository. Mirrors
// :drive-desktop — same Compose resolutionStrategy + desktop ViewModelStore shims.
/**
 * JDK for this app: compiles it AND becomes its jpackage-bundled runtime. 22+ because the client side
 * of the IPC gate (`ControlServerCheck` → `MacPeerAttestation`) calls `java.lang.foreign`, final in
 * 22: on a bundled 21 every attestation fails with `NoSuchMethodError` and the app refuses the
 * genuine Control. Same JDK as control-desktop and drive-desktop, which explain the toolchain split.
 */
val FFM_JDK = 25

kotlin {
    jvmToolchain(FFM_JDK)
    jvm()
    // The window's own icon on Windows — title bar, Alt+Tab (TenshuWindowIcon; ADR 0026 §6b).
    sourceSets.named("jvmMain") { resources.srcDir("icons/windows/window") }

    sourceSets {
        getByName("jvmMain") {
            dependencies {
                implementation(project(":timeline-shared-ui"))
                implementation(project(":ui-map"))
                // The live map on macOS, Linux and Windows (`docs/proposals/desktop-basemap-renderer.md` §7, §8, §11).
                // ⚠ On Linux and in an MSIX its natives (LWJGL, the engine) leave their jars at packaging:
                // `scripts/linux_stage_natives.py` / `stageWindowsMapNatives` stage them and fail on any they do not know.
                val buildOs = System.getProperty("os.name").orEmpty()
                if (listOf("Mac", "Linux", "Windows").any { buildOs.startsWith(it, ignoreCase = true) }) {
                    runtimeOnly(project(":ui-map-maplibre"))
                }
                implementation(project(":ui-core"))
                // DesktopViewModelStoreOwner / DesktopSavedStateRegistryOwner.
                implementation(project(":core-common"))
                // The in-process proxy + the Google-Timeline file importer (I2b), for the
                // File → "Import Google Timeline…" menu; :core supplies TContext.
                implementation(project(":timeline-shared-data"))
                implementation(project(":core"))
                implementation(compose.desktop.currentOs)
                // material3 AlertDialog/Text/TextButton for the import guide + result dialogs.
                implementation(compose.material3)
                implementation(libs.koinCore)
                implementation(libs.koinMultiplatform)
                implementation(libs.koinComposeViewmodel)
                implementation(libs.lifecycle.viewmodel.compose)
                implementation(libs.lifecycle.runtime.compose)
                implementation(libs.savedstate)
                implementation(libs.savedstate.compose)
                implementation(libs.kotlinx.coroutines.swing)
                // JVM engine for the Photon reverse-geocoding tier (place-geocoding.md G3);
                // ktor-client-core rides in via :timeline-shared-data's api dependency.
                implementation(libs.ktorClientOkhttp)
                implementation("org.slf4j:slf4j-simple:2.0.20")
            }
        }
    }
}

// The client side of the desktop IPC gate (`ControlServerCheck` → `MacPeerAttestation`): FFM, and
// the two opens `PeerAuditToken` needs to reach a channel's file descriptor. ⚠⚠ Without the opens
// every attestation is `Unavailable` and a packaged app refuses the genuine Control; a dev run hides
// it (developer mode admits). Applied at BOTH JVM sites, `run` and the packaged app, as in
// control-desktop; `ControlServerCheckTest` checks every desktop app has them.
val PEER_GATE_JVM_ARGS = listOf(
    "--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED",
    "--add-opens", "java.base/java.io=ALL-UNNAMED",
    "--enable-native-access=ALL-UNNAMED",
)

tasks.withType<JavaExec> {
    if (name == "run" || name == "jvmRun") {
        mainClass.set("app.tenshu.timeline.MainKt")
        // ⚠⚠ The dev-run flags go in `doFirst`, not here. Compose's `configureRunTask` calls
        // `setJvmArgs(app.jvmArgs)` AFTER this block and REPLACES the list, so anything set at
        // configuration time never reaches the JVM. `PEER_GATE_JVM_ARGS` reaches the dev run through
        // `compose.desktop.application.jvmArgs`, below. ⚠ Never move these flags onto that list: it
        // also feeds the packaged app, which must never carry `tenshu.release=false`.
        val devArgs = buildList {
            // Dev run is not a release build: A16 developer mode lets it reach a dev-run Control, an
            // unsigned `java` process (`ControlServerCheck`).
            add("-Dtenshu.release=false")
            // Keeps the Apple Maps election per app in a dev run too (`ios-apple-maps-option.md` D10).
            add("-Dtenshu.appId=timeline-dev")
            // A Skiko UnsatisfiedLinkError fix on macOS only: METAL is not a Windows/Linux renderer.
            if (System.getProperty("os.name").orEmpty().startsWith("Mac", ignoreCase = true)) {
                add("-Dskiko.renderApi=METAL")
            }
        }
        doFirst { (this as JavaExec).jvmArgs(devArgs) }
    }
}

// jpackage embeds `javaHome`, defaulting to the Gradle daemon's JVM: point it at the FFM toolchain,
// resolved tolerantly (control-desktop explains why a missing 25 must not fail configuration).
val ffmRuntime: String? = runCatching {
    javaToolchains
        .launcherFor { languageVersion.set(JavaLanguageVersion.of(FFM_JDK)) }
        .get().metadata.installationPath.asFile.absolutePath
}.getOrNull()

compose.desktop {
    application {
        ffmRuntime?.let { javaHome = it }
        // The packaged twin of the `run` args: see PEER_GATE_JVM_ARGS.
        jvmArgs += PEER_GATE_JVM_ARGS
        // Linux packages only: no JVM Attach API, which the Linux peer gate cannot see (see drive-desktop).
        if (System.getProperty("os.name").orEmpty().startsWith("Linux", ignoreCase = true)) {
            jvmArgs += "-XX:+DisableAttachMechanism"
        }
        // A trackpad pinch on the map: Compose does not report one (`MacPinchGesture`).
        if (System.getProperty("os.name").orEmpty().startsWith("Mac", ignoreCase = true)) {
            jvmArgs += listOf("--add-exports", "java.desktop/com.apple.eawt.event=ALL-UNNAMED")
        }
        mainClass = "app.tenshu.timeline.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Pkg)
            packageName = "TenshuTimeline"
            packageVersion = "1.0.8"
            // Windows: the launcher .exe's icon (ADR 0026 §6b; scripts/windows-app-icons.py).
            windows { iconFile.set(project.file("icons/windows/timeline.ico")) }
            // The 1024 px tile scripts/linux-package.sh cuts the hicolor set from (see drive-desktop).
            linux { iconFile.set(project.file("icons/linux/timeline.png")) }
            macOS {
                // Pin the CFBundleIdentifier explicitly — the desktop IPC gate
                // authenticates on the signed identifier, so it must not be left to the
                // plugin's derivation (desktop-ipc-client-identity.md P0.2).
                bundleID = "app.tenshu.timeline.ios"
                // LSMinimumSystemVersion (D10); jpackage's default (10.13) is refused for arm64-only.
                minimumSystemVersion = project.property("tenshu.macosDeploymentTarget").toString()
                // ⚠ macOS .icns follows Apple's icon grid: the body is inset to
                // ~824/1024 (~100px transparent margin) with a continuous squircle —
                // NOT the full-bleed tile/timeline.svg, which makes the Dock icon ~25%
                // oversized vs every other app. Regen recipe: docs/design/tenshu-icons
                // docs/adr/0026-app-icon-system.md §6.
                iconFile.set(project.file("icons/timeline.icns"))
            }
        }
    }
}
