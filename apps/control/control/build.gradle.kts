import com.android.build.api.artifact.SingleArtifact

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlinx.serialization)
}

kotlin {
    jvmToolchain(17)
}

// ⚠⚠ No telemetry library in a build for outside Play (`-Ptenshu.android.billingRail=stripe`).
// MediaPipe Tasks pulls in Google's `datatransport` runtime and upload backend, and with them
// `com.google.firebase.encoders`, which F-Droid's APK scanner refuses by package name. On this rail
// MediaPipe is their only user, through one class (`RemoteLoggingClient`), so both are left out and
// `src/noTelemetry` supplies the three types that class links against, which drop every event.
// The Play rail keeps the real runtime, which the Play Billing Library also calls; there the upload
// is disarmed in the manifest instead. `checkNoTelemetryLibrary` below holds this rail to it.
val outsidePlay: Boolean =
    (findProperty("tenshu.android.billingRail") as String?)?.trim() == "stripe"
if (outsidePlay) {
    configurations.configureEach {
        exclude(group = "com.google.android.datatransport", module = "transport-runtime")
        exclude(group = "com.google.android.datatransport", module = "transport-backend-cct")
    }
}

android {
    namespace = "app.tenshu.control.android"
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    defaultConfig {
        applicationId = "app.tenshu.control.android"
        minSdk = 24
        targetSdk = 37

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // `-Ptenshu.control.testBuildType=release` runs the instrumented tests against the R8-processed
    // build — the only way to see a keep rule missing for code that reaches classes reflectively
    // or by counting stack frames (`ReleaseStackWalkerInstrumentedTest`, android-release.md).
    testBuildType = (findProperty("tenshu.control.testBuildType") as String?) ?: "debug"
    // The test APK leans on the app for every library they share, so R8 must keep what the test
    // runner reaches in the app (androidx.tracing). Only under the property: a shipped release
    // never carries these keeps.
    if (testBuildType == "release") {
        buildTypes.getByName("release").proguardFile("release-test-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        compose = true
    }

    if (outsidePlay) {
        sourceSets.getByName("main").java.srcDir("src/noTelemetry/java")
    }
}

dependencies {

    implementation(project(":control-shared"))
    // TS-3 (core-task-composite.md §6): ProxyService injects TaskRegistry so live
    // bulk tasks contribute to the foreground-service liveness sum.
    implementation(project(":sync-service-proxy"))
    // §14.1 (drive-upload-progress.md): ProxyService injects IngestRunRegistry so the
    // foreground notification stands down while an app narrates its own ingest run.
    implementation(project(":ingest-service-proxy"))
    // §34: `ProxyService` renders the index pass's position in the foreground notification, and
    // reads it from the same `IndexProgressHolder` singleton the indexer ticks.
    implementation(project(":inference-service-proxy"))
    implementation(project(":ui-core"))
    implementation(project(":core"))
    implementation(project(":core-aidl"))
    implementation(project(":core-common"))
    implementation(project(":file-service"))
    implementation(project(":file-service-common"))
    implementation(project(":file-service-client"))
    implementation(project(":file-service-proxy"))
    implementation(project(":notification-service"))
    implementation(project(":notification-service-common"))
    implementation(project(":notification-service-client"))
    implementation(project(":notification-service-proxy"))
    implementation(libs.core.ktx)
    implementation(libs.lifecycle.runtime.ktx)
    implementation(libs.lifecycle.process)
    implementation(project(":app-liveness"))
    // ⚠ Both named by THIS module's manifest, so both are direct dependencies rather than riding in
    // transitively through `:control-shared-proxy`'s `implementation` edge, which keeps them off
    // this module's compile classpath: `AlertActionReceiver` (CA-5f's Snooze / Dismiss) and
    // WorkManager's `SystemForegroundService`, whose foreground types the manifest overrides.
    // Lint's MissingClass check resolves manifest classes against that classpath.
    implementation(project(":app-notify"))
    implementation(libs.androidx.work.runtime)
    implementation(libs.activity.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.ui)
    implementation(libs.ui.graphics)
    implementation(libs.ui.tooling.preview)
    implementation(libs.material3)
    implementation(libs.material.icons.extended)

    implementation(libs.navigation3.runtime)
    implementation(libs.navigation3.ui)
    implementation(libs.lifecycle.viewmodel.navigation3)
    implementation(libs.kotlinx.serialization.core)
    implementation(libs.kotlinx.datetime)

    implementation(libs.koin)

    implementation(libs.paging.runtime)
    implementation(libs.paging.compose)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.ext.junit)
    androidTestImplementation(libs.espresso.core)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.ui.test.junit4)
    // `ReleaseStackWalkerInstrumentedTest` calls MediaPipe directly; the copy that runs is the app's.
    androidTestImplementation(libs.mediapipeTasksVision)
    // What `src/noTelemetry` implements. Not shipped from here: MediaPipe brings its own copy.
    if (outsidePlay) compileOnly(libs.datatransportApi)
    debugImplementation(libs.ui.tooling)
    debugImplementation(libs.ui.test.manifest)
}

// `CheckoutReturnLinkTest` reads these two files as text. ⚠ Without them as inputs the test task is
// UP-TO-DATE after either changes, and a renamed return link passes without the test running.
tasks.withType<Test>().configureEach {
    inputs.file(layout.projectDirectory.file("src/main/AndroidManifest.xml"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.layout.projectDirectory.file("servers/commerce-service/src/main/kotlin/org/tenshu/commerce/CommerceConfig.kt"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

// ⚠⚠ Control uploads no Google telemetry (AndroidManifest.xml, the TransportBackendDiscovery
// removal): MediaPipe and Play Billing log through `datatransport`, which can only send once a
// `backend:` entry reaches the merged manifest. A dependency bump that renames the service, or
// adds a second discovery entry, would silently re-enable the upload — so every assemble, bundle
// and install of Control fails if one is there.
abstract class CheckNoTelemetryBackend : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val mergedManifest: RegularFileProperty

    @TaskAction
    fun check() {
        val manifest = mergedManifest.get().asFile.readText()
        val found = listOf("TransportBackendDiscovery", "backend:com.google.android.datatransport")
            .filter { it in manifest }
        if (found.isNotEmpty()) {
            throw GradleException(
                "Control's merged manifest re-enables Google telemetry upload ($found): strip it " +
                    "with tools:node=\"remove\" in apps/control/control/src/main/AndroidManifest.xml.",
            )
        }
    }
}

// The other half, for a build outside Play: the libraries themselves are absent. An exclusion names
// two modules, so a MediaPipe bump that reaches the same code through a renamed or third module
// would bring it back without a word.
abstract class CheckNoTelemetryLibrary : DefaultTask() {
    @get:Input
    abstract val runtimeComponents: ListProperty<String>

    @TaskAction
    fun check() {
        val found = runtimeComponents.get().filter {
            it.startsWith("com.google.firebase:") ||
                (it.startsWith("com.google.android.datatransport:") &&
                    !it.startsWith("com.google.android.datatransport:transport-api:"))
        }
        if (found.isNotEmpty()) {
            throw GradleException(
                "Control's build for outside Play carries Google's telemetry library again " +
                    "($found): F-Droid refuses it. See \"No telemetry library\" in apps/control/control/build.gradle.kts.",
            )
        }
    }
}

androidComponents {
    onVariants { variant ->
        val name = variant.name.replaceFirstChar { it.uppercase() }
        if (outsidePlay) {
            val libraries = tasks.register<CheckNoTelemetryLibrary>("checkNoTelemetryLibrary$name") {
                runtimeComponents.set(
                    variant.runtimeConfiguration.incoming.resolutionResult.rootComponent.map { root ->
                        val seen = LinkedHashSet<ResolvedComponentResult>()
                        val queue = ArrayDeque(listOf(root))
                        while (queue.isNotEmpty()) {
                            val component = queue.removeFirst()
                            if (!seen.add(component)) continue
                            component.dependencies.filterIsInstance<ResolvedDependencyResult>()
                                .forEach { queue.add(it.selected) }
                        }
                        seen.map { it.id.displayName }.sorted()
                    },
                )
            }
            tasks.matching { it.name in setOf("assemble$name", "bundle$name", "install$name") }
                .configureEach { dependsOn(libraries) }
            tasks.matching { it.name == "check" }.configureEach { dependsOn(libraries) }
        }
        val check = tasks.register<CheckNoTelemetryBackend>("checkNoTelemetryBackend$name") {
            mergedManifest.set(variant.artifacts.get(SingleArtifact.MERGED_MANIFEST))
        }
        tasks.matching { it.name in setOf("assemble$name", "bundle$name", "install$name") }
            .configureEach { dependsOn(check) }
        tasks.matching { it.name == "check" }.configureEach { dependsOn(check) }
    }
}
