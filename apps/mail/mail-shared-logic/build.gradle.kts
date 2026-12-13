plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

// The Mail app's repository and view models (`docs/proposals/mail-private-email-service.md` §3.9).
//
// ⚠ Compose-free by construction, like every `*-shared-logic`: this is the half an iOS shell could
// consume, so no Compose dependency may be added here. The Compose UI is `:mail-shared-ui`.
//
// ⚠ One target, `jvm()`, on purpose: Mail is a desktop-only app for now. Android and iOS targets
// arrive with their shells, not before — a target with no consumer only adds build time and
// actuals nobody runs. Nothing in `commonMain` may use a `java.*` API all the same, so adding
// them later is a build-file change.
kotlin {
    jvmToolchain(17)
    jvm()

    sourceSets {
        getByName("commonMain") {
            dependencies {
                api(project(":mail-service"))
                api(project(":mail-service-common"))
                api(project(":mail-service-client"))
                // The address book a message is addressed from: mail goes to contacts.
                api(project(":contact-service"))
                api(project(":contact-service-client"))
                api(project(":core-common"))
                // `ErrorCopyKey`: a failure carries a key, never a sentence (docs/agent.md, Errors).
                api(project(":app-error-handling"))
                // The one Control-reachability engine the shell reads to explain an empty screen.
                api(project(":app-reachability"))
                api(project(":sync-service"))
                api(project(":sync-service-client"))
                api(project(":preference-service"))
                api(project(":preference-service-common"))
                api(project(":preference-service-client"))
                // ⚠ `lifecycle-viewmodel` only, never the `-compose` sibling.
                api(libs.lifecycle.viewmodel)
            }
        }
        getByName("commonTest") {
            dependencies {
                implementation(project(":viewmodel-test-utils"))
                implementation(libs.kotlin.test)
                implementation(libs.kotlinx.coroutines.test)
                implementation(project(":core-test-utils"))
                implementation(project(":mail-service-test-utils"))
                implementation(project(":mail-service-proxy"))
                // The trusted-senders round trip drives real REALM preference rows.
                implementation(project(":preference-service-proxy"))
                // The contact relations the repository reads names from.
                implementation(project(":contact-service-proxy"))
            }
        }
    }
}
