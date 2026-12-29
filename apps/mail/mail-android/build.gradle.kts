plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Mail Android app shell (`docs/proposals/mail-private-email-service.md` §3.9, §9 *The phone apps'
// layout*). ComponentActivity + Application that start Koin and render the shared App() inside
// TenshuTheme. Mirrors :photos-android: the Binder client to Control, with INTERNET stripped in the
// manifest: every byte this app shows comes through Control.
//
// ⚠⚠ Internal, and in no release (§9 *No release work until parity*): it is not in
// `scripts/lib/app-catalogue.sh`, `store/android-release.json` or any store or F-Droid listing, and
// it has no Play signing key. A debug build reaches a debug Control because both carry the same
// debug key (`FirstPartySigning.UNLISTED_PACKAGES`).
kotlin {
    jvmToolchain(17)
}

android {
    namespace = "app.tenshu.mail.android"
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    defaultConfig {
        applicationId = "app.tenshu.mail.android"
        minSdk = 24
        targetSdk = 37
        // MR-0 over Binder (`mail-mailbox-thread-index.md` §2.1): `MailboxBinderBenchmark`, run by
        // hand with `am instrument` against a throwaway realm, never by a gate.
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // The repository-level half of MR-0's harness, one copy with `:mail-shared-logic`'s test-scoped
    // `benchShared` (the shape and the probe): TEST-scoped here too.
    sourceSets {
        getByName("androidTest") {
            kotlin.srcDir("../mail-shared-logic/src/benchShared/kotlin")
        }
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    configurations.all {
        resolutionStrategy {
            force("androidx.compose.material3:material3:${libs.versions.material3.get()}")
            force("androidx.compose.material3:material3-android:${libs.versions.material3.get()}")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(project(":mail-shared-ui"))
    implementation(project(":ui-core"))
    // The manifest declares org.tenshu.core.common.ClientCallbackService (the reverse Binder
    // channel). :mail-shared-ui only pulls core-common transitively as `implementation`, so lint's
    // MissingClass check can't see it on the app's compile classpath, so depend on it directly like
    // :drive-android does. Also carries the schema-lockstep beacon.
    implementation(project(":core-common"))
    implementation(libs.core.ktx)
    implementation(libs.appcompat)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.lifecycle.runtime.compose)

    val composeBom = platform(libs.compose.bom)
    implementation(composeBom)

    implementation(libs.material3)
    implementation(libs.material.icons.extended)
    implementation(libs.ui.tooling.preview)
    debugImplementation(libs.ui.tooling)

    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel.compose)

    implementation(libs.koin)

    androidTestImplementation(libs.runner)
    androidTestImplementation(libs.androidxTestCore)
    androidTestImplementation(libs.ext.junit)

    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
}

repositories {
    mavenCentral()
    google()
}
