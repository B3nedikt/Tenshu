plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
}

@OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)
kotlin {
    jvmToolchain(17)
    applyDefaultHierarchyTemplate()

    android {
        namespace = "org.tenshu.sync"
        compileSdk = 37
        minSdk = 24
    }

    jvm()

    js {
        browser()
    }

    listOf(
        iosX64(),
        iosArm64(),
        iosSimulatorArm64()
    )

    sourceSets {
        getByName("commonMain") {
            dependencies {
                api(project(":core"))
                api(project(":identity-service"))
                // The contentFetchProgress stream surfaces as a Flow.
                implementation(libs.kotlinx.coroutines)
            }
        }
    }
}
