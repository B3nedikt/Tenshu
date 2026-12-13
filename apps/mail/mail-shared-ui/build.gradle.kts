plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.jetbrains.compose)
    alias(libs.plugins.kotlin.compose)
}

// The Mail app's Compose UI (`docs/proposals/mail-private-email-service.md` §3.9).
//
// ⚠ One target, `jvm("desktop")`: Mail is a desktop-only app for now. `commonMain` holds
// everything that is not a desktop API, so an Android target is a build-file change plus the
// actuals in `desktopMain` (the client transport and the file dialogs).
@OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)
kotlin {
    jvmToolchain(17)
    applyDefaultHierarchyTemplate()

    jvm("desktop")

    sourceSets {
        getByName("commonMain") {
            dependencies {
                implementation(project(":app-error-handling"))
                implementation(project(":ui-core"))
                // `api` so the desktop shell gets the view model and repository types.
                api(project(":mail-shared-logic"))
                implementation(project(":core-common"))
                implementation(project(":storage-service-common"))
                implementation(project(":storage-service-client"))
                implementation(project(":sync-service-common"))
                implementation(project(":contact-service-common"))

                implementation(compose.runtime)
                implementation(compose.foundation)
                implementation(compose.material3)
                implementation(compose.components.resources)
                implementation(compose.materialIconsExtended)
                implementation(libs.kotlinx.datetime)
                implementation(libs.lifecycle.viewmodel.compose)
                implementation(libs.lifecycle.runtime.compose)
                implementation(libs.koinCore)
                implementation(libs.koinMultiplatform)
                implementation(libs.koinComposeViewmodel)
            }
        }
        getByName("desktopMain") {
            dependencies {
                // `Dispatchers.Swing`: an AWT `FileDialog` is modal and must open on the event thread.
                implementation(libs.kotlinx.coroutines.swing)
                // Remote images: its `Dns` hook makes the address checked the address connected to.
                implementation(libs.okhttp)
            }
        }
        getByName("desktopTest") {
            dependencies {
                implementation(project(":core-test-utils"))
                implementation(project(":ui-test-utils"))
                implementation(project(":viewmodel-test-utils"))
                implementation(compose.desktop.uiTestJUnit4)
                implementation(compose.desktop.currentOs)
                implementation(kotlin("test"))
            }
        }
    }
}

compose.resources {
    packageOfResClass = "app.tenshu.mail.shared.resources"
    generateResClass = always
}
