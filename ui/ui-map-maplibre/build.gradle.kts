plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.jetbrains.compose)
    alias(libs.plugins.kotlin.compose)
}

// The live desktop map. ⚠⚠ A separate module because `maplibre-compose-jvm` is Java 25 bytecode and
// `:ui-map` targets 17. Only the desktop shells, which run 25, depend on it; `:ui-map` finds it at
// runtime through ServiceLoader (`docs/proposals/desktop-basemap-renderer.md`).
val FFM_JDK = 25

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
                // Only the Metal backend runs here, so the other graphics bindings are left out.
                implementation(libs.maplibre.compose.asProvider().get().toString()) {
                    exclude(group = "org.lwjgl", module = "lwjgl-vulkan")
                    exclude(group = "org.lwjgl", module = "lwjgl-opengl")
                    exclude(group = "org.lwjgl", module = "lwjgl-opengles")
                    exclude(group = "org.lwjgl", module = "lwjgl-egl")
                }
                runtimeOnly(libs.maplibre.compose.runtime.metal.macos.get().toString()) {
                    exclude(group = "org.lwjgl", module = "lwjgl-vulkan")
                    exclude(group = "org.lwjgl", module = "lwjgl-opengl")
                    exclude(group = "org.lwjgl", module = "lwjgl-opengles")
                    exclude(group = "org.lwjgl", module = "lwjgl-egl")
                }
            }
        }
        getByName("jvmTest") {
            dependencies {
                implementation(libs.kotlin.test)
                implementation(libs.kotlinx.coroutines.test)
            }
        }
    }
}
