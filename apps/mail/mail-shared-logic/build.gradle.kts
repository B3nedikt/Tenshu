import java.time.Duration

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
}

// The Mail app's repository and view models (`docs/proposals/mail-private-email-service.md` §3.9).
//
// ⚠ Compose-free by construction, like every `*-shared-logic`: this is the half an iOS shell could
// consume, so no Compose dependency may be added here. The Compose UI is `:mail-shared-ui`.
//
// Targets, one per shell: `jvm()` for `:mail-desktop`, `android` for `:mail-android`, and iOS for
// `ios/mail-ios` (through `:tenshu-sdk-ios-mail`, §3.9 *The iOS app*). Nothing in `commonMain` may
// use a `java.*` API: Kotlin/Native rejects it, so the iOS targets are the portability canary.
//
// ⚠ No `iosX64()`, like every sibling `*-shared-logic`: the app frameworks cannot link an
// Intel-simulator slice (`androidx.paging` ships no iosX64 klib), and `ios/mail-ios/project.yml`
// excludes x86_64 on the simulator.
@OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)
kotlin {
    jvmToolchain(17)
    applyDefaultHierarchyTemplate()

    android {
        namespace = "app.tenshu.mail.logic"
        compileSdk { version = release(37) { minorApiLevel = 2 } }
        minSdk = 24

        // MR-0 on a phone, in-process (`mail-mailbox-thread-index.md` §2.1): an instrumented
        // measurement, run by hand with `am instrument`, never by a gate.
        withDeviceTest {
            instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        }
    }

    jvm()
    iosArm64()
    iosSimulatorArm64()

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
                // The mailbox's keyset pager (`mail-mailbox-thread-index.md` MR-2). `api`: the view
                // model's `Flow<PagingData<…>>` is paging-common's type in the public surface.
                api(project(":core-paging"))
                // ⚠ `lifecycle-viewmodel` only, never the `-compose` sibling.
                api(libs.lifecycle.viewmodel)
            }
        }
        getByName("commonTest") {
            dependencies {
                implementation(project(":viewmodel-test-utils"))
                implementation(libs.kotlin.test)
                implementation(libs.kotlinx.coroutines.test)
                // `asSnapshot()`: a paged listing collected into a plain list.
                implementation(libs.paging.testing)
                implementation(project(":core-test-utils"))
                implementation(project(":mail-service-test-utils"))
                implementation(project(":mail-service-proxy"))
                // The trusted-senders round trip drives real REALM preference rows.
                implementation(project(":preference-service-proxy"))
                // The contact relations the repository reads names from.
                implementation(project(":contact-service-proxy"))
            }
        }
        // MR-0's harness (`mail-mailbox-thread-index.md` §2.1). ⚠⚠ Not a gate: the measurement
        // returns at once unless `TENSHU_MAIL_BENCH` names sizes, as `FilteredWindowFusionBenchmarkTest`
        // does, so the normal `jvmTest` runs only the shape check. Two directories, not a source
        // set, so the harness stays TEST-scoped (the `harnessShared` precedent in
        // `:inference-service-proxy`): `benchShared` is repository-level and is also compiled into
        // `:mail-android`'s Binder run; `benchInProcess` builds a Control in the process.
        getByName("jvmTest") {
            kotlin.srcDir("src/benchShared/kotlin")
            kotlin.srcDir("src/benchInProcess/kotlin")
            dependencies {
                // The production store pair: `SqliteObjectStore` over the bundled driver.
                implementation(libs.androidx.sqlite.bundled)
            }
        }
    }
}

kotlin {
    sourceSets {
        getByName("androidDeviceTest") {
            kotlin.srcDir("src/benchShared/kotlin")
            kotlin.srcDir("src/benchInProcess/kotlin")
            dependencies {
                implementation(libs.runner)
                implementation(libs.androidxTestCore)
                implementation(libs.ext.junit)
                implementation(project(":core-test-utils"))
                implementation(project(":mail-service-test-utils"))
                implementation(project(":mail-service-proxy"))
                implementation(project(":contact-service-proxy"))
                implementation(project(":preference-service-proxy"))
            }
        }
    }
}

// The bench holds a Takeout-sized mailbox twice over (the store and the old whole-mailbox answer):
// more heap than a test JVM's default, and only when it is asked for.
// ⚠ Every `TENSHU_MAIL_BENCH*` variable is read HERE and forwarded: with the configuration cache, a
// variable the build script never read does not invalidate the cached task, and the test JVM gets
// the environment of the run that was cached.
tasks.withType<Test>().configureEach {
    // Prefixed, so only these variables are configuration-cache inputs, not the whole environment.
    val bench = providers.environmentVariablesPrefixedBy("TENSHU_MAIL_BENCH").get()
    if ("TENSHU_MAIL_BENCH" in bench) {
        maxHeapSize = bench["TENSHU_MAIL_BENCH_HEAP"] ?: "6g"
        environment(bench)
        // The environment is not a task input: without this a second run is UP-TO-DATE and measures nothing.
        outputs.upToDateWhen { false }
        // A 100k run outlasts the root build's 20-minute test-task timeout (`tenshu.testTaskTimeoutMinutes`).
        timeout.set(Duration.ofHours(6))
        testLogging { showStandardStreams = true }
    }
}
