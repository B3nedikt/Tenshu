plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
}

/**
 * A generic ZIP reader — a **pure, dependency-free** KMP module. Central directory, STORED +
 * DEFLATE, zip64. Two consumers: a Google Takeout export (`:takeout-import`,
 * `docs/proposals/takeout-import-and-recall.md` B1) and an Office document's parts
 * (`:file-service-proxy`, `docs/proposals/drive-content-search.md` §25).
 *
 * Two inflates, for two kinds of caller:
 * - **Injected** ([org.tenshu.zip.Inflate], TB-D1): a caller that owns its platform hands in the
 *   system's — [org.tenshu.zip.jvmInflate] on the JVM and Android. Fast, and right for a 40 GB
 *   export.
 * - **[org.tenshu.zip.inflateRaw], in `commonMain`** (CS4-D2): for a caller that must run
 *   everywhere with one implementation and parses files it did not write. It stops at a limit the
 *   caller sets, which an injected system inflate sized by the archive's own claim does not.
 *
 * And one compressor, [org.tenshu.zip.platformDeflate] (CS3-D7): the platform's own raw DEFLATE,
 * `null` on the web, for an extracted-text blob that every peer reads with [org.tenshu.zip.inflateRaw].
 */
@OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)
kotlin {
    jvmToolchain(17)
    applyDefaultHierarchyTemplate()

    android {
        namespace = "org.tenshu.zip"
        compileSdk { version = release(37) { minorApiLevel = 2 } }
        minSdk = 24
    }

    jvm()

    js {
        browser()
    }

    iosX64()
    iosArm64()
    iosSimulatorArm64()
    // ⚠ Not shipped anywhere: it runs `appleMain`'s zlib binding as a plain Mac test binary
    // (`:zip-archive:macosArm64Test`), with no simulator to boot.
    macosArm64()

    sourceSets {
        // ⚠ `java.util.zip` is the inflate on **both** JVM targets, and the default hierarchy has
        // no jvm+android group — without this intermediate set, Android could not see it.
        val jvmSharedMain by creating { dependsOn(getByName("commonMain")) }
        getByName("jvmMain").dependsOn(jvmSharedMain)
        getByName("androidMain").dependsOn(jvmSharedMain)

        getByName("appleTest") {
            dependencies {
                implementation(libs.kotlin.test)
            }
        }
        getByName("commonTest") {
            dependencies {
                implementation(libs.kotlin.test)
            }
        }
    }
}
