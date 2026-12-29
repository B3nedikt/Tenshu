import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.jetbrains.compose)
    alias(libs.plugins.kotlin.compose)
}

// Shared macOS code-signing (desktop-ipc-client-identity.md P0), so the desktop IPC
// peer-credential gate can attest this app. Self-skips when unconfigured.
apply(from = rootProject.file("gradle/desktop-app-signing.gradle.kts"))

// Photos desktop run target (`docs/proposals/photos-app.md` PH-1): `./gradlew :photos-desktop:run`.
// Mirrors :contacts-desktop — same desktop ViewModelStore / SavedState shims, and the same
// requirement that Control-desktop be running, since the feed is a read against its proxy.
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
                implementation(project(":photos-shared-ui"))
                implementation(project(":ui-map"))
                // The live map on macOS, Linux and Windows (`docs/proposals/desktop-basemap-renderer.md` §7, §8, §11).
                // ⚠ On Linux and in an MSIX its natives (LWJGL, the engine) leave their jars at packaging:
                // `scripts/linux_stage_natives.py` / `stageWindowsMapNatives` stage them and fail on any they do not know.
                val buildOs = System.getProperty("os.name").orEmpty()
                if (listOf("Mac", "Linux", "Windows").any { buildOs.startsWith(it, ignoreCase = true) }) {
                    runtimeOnly(project(":ui-map-maplibre"))
                }
                implementation(project(":ui-core"))
                implementation(project(":core-common"))
                // The motion log (MotionTrace -> diagnostics/motion.log): a packaged app has no console.
                implementation(project(":diagnostics"))
                implementation(compose.desktop.currentOs)
                implementation(libs.koinCore)
                implementation(libs.koinMultiplatform)
                implementation(libs.koinComposeViewmodel)
                implementation(libs.lifecycle.viewmodel.compose)
                implementation(libs.lifecycle.runtime.compose)
                implementation(libs.savedstate)
                implementation(libs.savedstate.compose)
                implementation(libs.kotlinx.coroutines.swing)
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
        mainClass.set("app.tenshu.photos.MainKt")
        // ⚠⚠ The dev-run flags go in `doFirst`, not here. Compose's `configureRunTask` calls
        // `setJvmArgs(app.jvmArgs)` AFTER this block and REPLACES the list, so anything set at
        // configuration time never reaches the JVM. `PEER_GATE_JVM_ARGS` reaches the dev run through
        // `compose.desktop.application.jvmArgs`, below. ⚠ Never move these flags onto that list: it
        // also feeds the packaged app, which must never carry `tenshu.release=false`.
        val devArgs = buildList {
            // Dev run is not a release build: A16 developer mode lets it reach a dev-run Control, an
            // unsigned `java` process (`ControlServerCheck`).
            add("-Dtenshu.release=false")
            // The map's tile cache per app in a dev run too (`desktopBasemapCacheDir`).
            add("-Dtenshu.appId=photos-dev")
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
// ⚠ `-Ptenshu.jpackageJavaHome` overrides the pick for a machine whose only JDK 25 is the JBR, which has
// no `jpackage` — see the same block in control-desktop/build.gradle.kts.
val ffmRuntime: String? =
    ((project.findProperty("tenshu.jpackageJavaHome") as String?) ?: System.getenv("TENSHU_JPACKAGE_JAVA_HOME"))
        ?.takeIf { it.isNotBlank() }
        ?: runCatching {
            javaToolchains
                .launcherFor { languageVersion.set(JavaLanguageVersion.of(FFM_JDK)) }
                .get().metadata.installationPath.asFile.absolutePath
        }.getOrNull()

val desktopMarketingVersion = "1.0.8"

// Windows MSIX (desktop-windows-port.md §5.2, W5): `:photos-desktop:packageMsix`; the Store build is
// docs/how-to/windows-store-submission.md. The identity name is Partner Center's Package/Identity/Name (Store ID
// 9NFXJLSK76WG, reserved 2026-12-11), and must equal Photos' ClientBinding.WindowsPackage in BundledAppCatalogue,
// or Control's peer gate will not admit this package, and WINDOWS_STORE_IDS' key in WindowsStoreRoutes, or the
// update prompt loses its Store page (packageMsix checks both pins).
extra["tenshu.msix.identityName"] = "62647B3nedikt.TenshuPhotos"
extra["tenshu.msix.identityReserved"] = true
extra["tenshu.msix.identityPins"] = listOf(
    "apps/control/control-shared-logic/src/commonMain/kotlin/app/tenshu/control/data/BundledAppCatalogue.kt",
    "ui/ui-core/src/desktopMain/kotlin/app/tenshu/ui/storage/WindowsStoreRoutes.kt",
)
extra["tenshu.msix.displayName"] = "Tenshu Photos"
extra["tenshu.msix.appId"] = "Photos"
extra["tenshu.msix.executable"] = "TenshuPhotos"
extra["tenshu.msix.version"] = desktopMarketingVersion
apply(from = rootProject.file("gradle/desktop-msix.gradle.kts"))

compose.desktop {
    application {
        ffmRuntime?.let { javaHome = it }
        // The packaged twin of the `run` args: see PEER_GATE_JVM_ARGS.
        jvmArgs += PEER_GATE_JVM_ARGS
        // A trackpad pinch on the map: Compose does not report one (`MacPinchGesture`).
        if (System.getProperty("os.name").orEmpty().startsWith("Mac", ignoreCase = true)) {
            jvmArgs += listOf("--add-exports", "java.desktop/com.apple.eawt.event=ALL-UNNAMED")
        }
        // Linux packages only: no JVM Attach API, which the Linux peer gate cannot see (see drive-desktop).
        if (System.getProperty("os.name").orEmpty().startsWith("Linux", ignoreCase = true)) {
            jvmArgs += "-XX:+DisableAttachMechanism"
        }
        mainClass = "app.tenshu.photos.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Pkg)
            packageName = "TenshuPhotos"
            packageVersion = desktopMarketingVersion
            // Windows: the launcher .exe's icon (ADR 0026 §6b; scripts/windows-app-icons.py).
            windows { iconFile.set(project.file("icons/windows/photos.ico")) }
            // The 1024 px tile scripts/linux-package.sh cuts the hicolor set from (see drive-desktop).
            linux { iconFile.set(project.file("icons/linux/photos.png")) }
            macOS {
                // Pinned explicitly: the desktop IPC gate authenticates on the signed identifier,
                // so it must not be left to the plugin's derivation.
                bundleID = "app.tenshu.photos.ios"
                // LSMinimumSystemVersion (D10); jpackage's default (10.13) is refused for arm64-only.
                minimumSystemVersion = project.property("tenshu.macosDeploymentTarget").toString()
                // ⚠ macOS .icns must follow Apple's icon grid: the body is inset to
                // ~824/1024 (~100px transparent margin) with a continuous squircle —
                // NOT the full-bleed iOS/PWA tile, which makes the Dock icon ~25%
                // oversized vs every other app. Regen recipe: docs/adr/0026-app-icon-system.md §6.
                iconFile.set(project.file("icons/photos.icns"))
            }
        }
    }
}
