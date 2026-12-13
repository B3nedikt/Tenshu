// The tests of a module that reach `:windows-helpers`' FFM code (WIC, `WicImageDecoder`) need a JVM with
// final FFM — 22+, and the desktop apps' own runtime is 25 — while every other test of that module stays on
// the module's default toolchain. ⚠ Moving a whole module's tests to 25 would make 25 a requirement of
// modules that are not desktop shells, and a JDK-21-only, foojay-blocked environment could then run none of
// them (`apps/drive/drive-desktop/build.gradle.kts` has that history).
//
// Applied from a KMP module AFTER its `kotlin {}` block, with, in `extra`:
//     extra["tenshu.ffmTest.base"]    = "jvmTest"                          // the module's test task
//     extra["tenshu.ffmTest.classes"] = listOf("org.example.WicThingTest") // the classes that need FFM
//
// It moves those classes out of the base task into `<target>FfmTest`, run by a JDK 25 launcher and
// finalising the base task — so every `jvmTest`/`desktopTest` run, `scripts/run-gate.sh` included, runs
// them too, and the gate reads their results from `build/test-results/<target>FfmTest/`.
// ⚠⚠ The JDK 25 is resolved TOLERANTLY: where none can be found or provisioned, `<target>FfmTest` is a
// task that only says so, instead of a configuration failure that takes every build down with it. The
// classes then run nowhere on that machine — the warning is the only trace, so read it.

val ffmBase = extra["tenshu.ffmTest.base"] as String
@Suppress("UNCHECKED_CAST")
val ffmClasses = extra["tenshu.ffmTest.classes"] as List<String>
val ffmTaskName = ffmBase.removeSuffix("Test") + "FfmTest"
val ffmJdk = 25

val ffmLauncher: JavaLauncher? = runCatching {
    extensions.getByType(JavaToolchainService::class.java)
        .launcherFor { languageVersion.set(JavaLanguageVersion.of(ffmJdk)) }
        .get()
}.getOrNull()

val baseTest = tasks.named<Test>(ffmBase) {
    filter { ffmClasses.forEach { excludeTestsMatching(it) } }
}

val ffmTest = if (ffmLauncher != null) {
    tasks.register<Test>(ffmTaskName) {
        description = "The FFM (WIC) tests of $ffmBase, on JDK $ffmJdk: ${ffmClasses.joinToString()}"
        group = "verification"
        val base = baseTest.get()
        testClassesDirs = base.testClassesDirs
        classpath = base.classpath
        useJUnit()
        filter { ffmClasses.forEach { includeTestsMatching(it) } }
        javaLauncher.set(ffmLauncher)
        jvmArgs("--enable-native-access=ALL-UNNAMED")
        testLogging { events("passed", "failed", "skipped") }
    }
} else {
    tasks.register(ffmTaskName) {
        description = "Would run the FFM (WIC) tests of $ffmBase on JDK $ffmJdk; no such JDK is available here."
        group = "verification"
        // A local, so the action captures a string and not this script (the configuration cache stores no script).
        val warning = "NOT RUN — no JDK $ffmJdk toolchain found or provisionable, so these tests ran nowhere: " +
            ffmClasses.joinToString()
        doLast { logger.warn("⚠ $path: $warning") }
    }
}

baseTest.configure { finalizedBy(ffmTest) }
tasks.named("check") { dependsOn(ffmTest) }
