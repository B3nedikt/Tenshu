// Mail's own iOS framework (`docs/proposals/ios-per-app-frameworks.md` P4,
// `docs/proposals/mail-private-email-service.md` §3.9 *The iOS app*): the `TenshuSdk` that mail-ios
// links, built from Mail's surface and runtime and `:tenshu-sdk-ios-core` only.
//
// SKIE with analytics off, `baseName = "TenshuSdk"`, static, the base exports and
// `api(:tenshu-sdk-ios-core)` are applied to this module BY NAME from the root build.gradle.kts
// ("iOS app frameworks"). This file adds only what Mail's Swift reads beyond that base.
//
// ⚠ `export(...)` is not transitive, and the failure is loud only in Swift: a type Mail's Swift
// names that is missing here compiles as a prefixed name with no members. Only
// `scripts/ios-smoke.sh --build-only mail` proves this list.
// ⚠ Run `scripts/check-objc-clashes.py --add :mail-shared-logic :mail-service` on a Mac before
// widening the exports: two exported modules with a same-named top-level type clash in Objective-C.
plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

kotlin {
    jvmToolchain(17)
    applyDefaultHierarchyTemplate()

    // No iosX64: `androidx.paging` ships no iosX64 klib.
    listOf(
        iosArm64(),
        iosSimulatorArm64(),
    ).forEach { target ->
        target.binaries.framework {
            // Mail's view-model/repository layer: the four view models, their UI states, the
            // models they carry (`MailConversation`, `MailMessageDetail`, `MailReadingBlock`, …).
            export(project(":mail-shared-logic"))
        }
    }

    sourceSets {
        getByName("iosMain") {
            dependencies {
                // Paired with the export above — an export must be an `api` dependency.
                api(project(":mail-shared-logic"))
                // ⚠ Unexported, but on the compile classpath: `MailLocalRuntime` builds
                // `TenshuMailRepository` over the client (`client.mailService`), and
                // `MailSurface` names `MailFolder`/`MailLabel` constants for Swift. Swift never
                // names a `:mail-service` type: `MailSurface` hands it plain values.
                implementation(project(":mail-service"))
                implementation(project(":mail-service-client"))
            }
        }
        getByName("iosTest") {
            dependencies {
                implementation(libs.kotlinx.coroutines.test)
                // `OwnedViewModels`: every view model a test builds is joined before the test ends
                // (`docs/testing.md` §11).
                implementation(project(":viewmodel-test-utils"))
            }
        }
    }
}
