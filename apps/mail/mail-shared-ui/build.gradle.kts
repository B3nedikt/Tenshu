plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    alias(libs.plugins.jetbrains.compose)
    alias(libs.plugins.kotlin.compose)
}

// The Mail app's Compose UI (`docs/proposals/mail-private-email-service.md` §3.9).
//
// ⚠ android + desktop only, like every `*-shared-ui`: no CMP UI ships on iOS (the B-1 rule), so an
// iOS shell would be SwiftUI over `:mail-shared-logic`. `commonMain` holds everything that is not a
// platform API; each shell's source set binds the client transport, `MailFiles` and `MailImages`.
@OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)
kotlin {
    jvmToolchain(17)
    applyDefaultHierarchyTemplate()

    android {
        namespace = "app.tenshu.mail.shared"
        compileSdk { version = release(37) { minorApiLevel = 2 } }
        minSdk = 24
        androidResources {
            enable = true
        }
    }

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
                // The mailbox's rows (`mail-mailbox-thread-index.md` MR-2); `PagingData` itself comes
                // from `:mail-shared-logic`, which `api`-exposes `:core-paging`.
                implementation(libs.paging.compose)
                implementation(libs.lifecycle.runtime.compose)
                implementation(libs.koinCore)
                implementation(libs.koinMultiplatform)
                implementation(libs.koinComposeViewmodel)
            }
        }
        getByName("androidMain") {
            dependencies {
                // The `ActivityResult` launchers behind `OpenDocument` / `CreateDocument`, and
                // `BackHandler`. ⚠ No storage permission comes with them, and none is declared: the
                // Storage Access Framework's grant is scoped to the one file the user chose.
                implementation(libs.activity.compose)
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
