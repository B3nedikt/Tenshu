// The photo-library backup's iPhone half (`docs/proposals/photos-ios-standalone-library.md` §6.2):
// the PhotoKit source, the `phasset://` reader, the background `URLSession` upload and the surface
// the Swift settings read. A library, not a framework: `:tenshu-sdk-ios-drive` and
// `:tenshu-sdk-ios-photos` each link it, and neither depends on the other
// (`ios-per-app-frameworks.md` §3.3, §5.3).
//
// ⚠ It imports PhotoKit, so only an app whose binary may carry `Photos.framework` depends on it
// (`scripts/ios-archive.sh` `allowed_sensitive_for`). Never `:tenshu-sdk-ios-core`.
plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

kotlin {
    jvmToolchain(17)
    applyDefaultHierarchyTemplate()

    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        getByName("iosMain") {
            dependencies {
                api(project(":tenshu-sdk-ios-core"))
                // The engine, its preferences and the one-drainer lease.
                api(project(":app-ingest"))
                implementation(libs.kotlinx.coroutines)
            }
        }
        getByName("iosTest") {
            dependencies {
                implementation(libs.kotlin.test)
                implementation(libs.kotlinx.coroutines.test)
            }
        }
    }
}
