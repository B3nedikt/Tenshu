plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.jetbrains.compose)
    alias(libs.plugins.kotlin.compose)
}

// The live desktop map. ⚠⚠ A separate module because `maplibre-compose-jvm` is Java 25 bytecode and
// `:ui-map` targets 17. Only the desktop shells, which run 25, depend on it; `:ui-map` finds it at
// runtime through ServiceLoader (`docs/proposals/desktop-basemap-renderer.md`).
val FFM_JDK = 25

// The engine's native runtime is per OS, picked by the build host like the shells' gate on this module.
// ⚠ Packaging moves its natives out of the jars: `scripts/linux_stage_natives.py` on Linux,
// `stageWindowsMapNatives` in `gradle/desktop-msix.gradle.kts` on Windows.
// ⚠ Linux and Windows keep every LWJGL binding: Linux's OpenGL runtime presents through GL and EGL, and its
// surface code loads Vulkan classes too (`NoClassDefFoundError: VkPhysicalDevice` without them); Windows'
// Direct3D 12 bridge opens its Vulkan device through LWJGL.
val buildOs = System.getProperty("os.name").orEmpty()
val onMac = buildOs.startsWith("Mac", ignoreCase = true)
val onLinux = buildOs.startsWith("Linux", ignoreCase = true)
val onWindows = buildOs.startsWith("Windows", ignoreCase = true)
val onArm = System.getProperty("os.arch").orEmpty().let { it == "aarch64" || it == "arm64" }

val stageBasemapAssets by tasks.registering(Sync::class) {
    group = "build"
    description = "Stages :ui-map's offline archive and glyphs as this jar's resources."
    from(rootProject.layout.projectDirectory.dir("ui/ui-map/src/androidMain/assets"))
    into(layout.buildDirectory.dir("generated/basemapAssets/tenshu-basemap"))
}

tasks.withType<Test>().configureEach {
    if (System.getProperty("os.name").orEmpty().startsWith("Mac", ignoreCase = true)) {
        jvmArgs("--add-exports", "java.desktop/com.apple.eawt.event=ALL-UNNAMED")
        jvmArgs("--add-opens", "java.desktop/com.apple.eawt.event=ALL-UNNAMED")
    }
}

kotlin {
    jvmToolchain(FFM_JDK)
    jvm()

    sourceSets {
        getByName("jvmMain") {
            resources.srcDir(stageBasemapAssets.map { layout.buildDirectory.dir("generated/basemapAssets") })
            dependencies {
                implementation(project(":ui-map"))
                implementation(project(":basemap-core"))
                implementation(project(":core-common"))
                implementation(project(":macos-helpers"))
                implementation(compose.runtime)
                implementation(compose.foundation)
                implementation(compose.material3)
                implementation(compose.ui)
                implementation(compose.desktop.common)
                // On a Mac only the Metal backend runs, so the other graphics bindings are left out (not on Linux
                // or Windows, above).
                implementation(libs.maplibre.compose.asProvider().get().toString()) {
                    if (onMac) {
                        exclude(group = "org.lwjgl", module = "lwjgl-vulkan")
                        exclude(group = "org.lwjgl", module = "lwjgl-opengl")
                        exclude(group = "org.lwjgl", module = "lwjgl-opengles")
                        exclude(group = "org.lwjgl", module = "lwjgl-egl")
                    }
                }
                if (onMac) {
                    runtimeOnly(libs.maplibre.compose.runtime.macos.arm64.get().toString()) {
                        exclude(group = "org.lwjgl", module = "lwjgl-vulkan")
                        exclude(group = "org.lwjgl", module = "lwjgl-opengl")
                        exclude(group = "org.lwjgl", module = "lwjgl-opengles")
                        exclude(group = "org.lwjgl", module = "lwjgl-egl")
                    }
                }
                if (onLinux) {
                    val linuxRuntime = if (onArm) libs.maplibre.compose.runtime.linux.arm64
                    else libs.maplibre.compose.runtime.linux.x64
                    runtimeOnly(linuxRuntime.get().toString())
                }
                // x64 only, like the MSIX packages: a Windows arm64 build host gets no runtime, and
                // `MapLibreDesktopHost` answers no map there.
                if (onWindows && !onArm) {
                    runtimeOnly(libs.maplibre.compose.runtime.windows.x64.get().toString())
                }
            }
        }
        getByName("jvmTest") {
            dependencies {
                implementation(libs.kotlin.test)
                implementation(libs.kotlinx.coroutines.test)
                // `PhotoSceneDemo` only: a window and the theme.
                implementation(compose.desktop.currentOs)
                implementation(project(":ui-core"))
            }
        }
    }
}

// A look at the photo places map scene on a real desktop (`photos-places-map.md` PM-1):
// `./gradlew :ui-map-maplibre:runPhotoSceneDemo`. Fake photos over the bundled Firenze demo; no Control,
// no relay, no user data, and a throwaway data dir under build/. ⚠ Needs a GPU-backed window: Skiko
// refuses Mesa's llvmpipe and virgl, so a headless or GPU-less Linux shows "Map not available", and so
// does a Windows PC with no Vulkan device.
val runPhotoSceneDemo by tasks.registering(JavaExec::class) {
    group = "application"
    description = "Opens the PM-1 photo places map scene over fake photos."
    val test = kotlin.jvm().compilations.getByName("test")
    classpath = files(test.output.allOutputs, test.runtimeDependencyFiles)
    mainClass.set("app.tenshu.ui.map.desktop.PhotoSceneDemoKt")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(FFM_JDK)) })
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    if (onMac) {
        // A trackpad pinch on the map, as the app shells pass it (`MacPinchGesture`).
        jvmArgs("--add-exports", "java.desktop/com.apple.eawt.event=ALL-UNNAMED")
        jvmArgs("--add-opens", "java.desktop/com.apple.eawt.event=ALL-UNNAMED")
    }
    systemProperty("tenshu.data.dir", layout.buildDirectory.dir("photo-scene-demo").get().asFile.absolutePath)
}
