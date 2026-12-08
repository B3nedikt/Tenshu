plugins {
    id("org.jetbrains.kotlin.jvm")
}

/**
 * The Linux twin of `:macos-helpers` and `:windows-helpers`: the kernel calls a Linux Control needs
 * and the JDK does not expose, over FFM (`java.lang.foreign`). The IPC peer gate is the first
 * (`docs/proposals/desktop-linux-port.md` §3.1).
 *
 * ⚠⚠ Same toolchain split as the other two (read `:macos-helpers`' build file for the reasoning):
 * COMPILE against a final-FFM JDK, EMIT JVM-17 bytecode, so the ~100 shared modules on
 * `jvmToolchain(17)` can consume it. Keep [FFM_JDK] equal to the desktop apps' bundled runtime,
 * which is what FFM runs on.
 *
 * ⚠⚠ Every binding here must load on a JVM without `java.lang.foreign` (the JDK-17 test JVMs of the
 * shared modules): FFM types live in a private class that is loaded inside `runCatching`, never in
 * the fields or signatures of a public one. `LinuxHelpersLoadWithoutFfmTest` pins it.
 */
val FFM_JDK = 25

kotlin {
    jvmToolchain(FFM_JDK)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    testImplementation(libs.kotlin.test)
}

// `LinuxPeerSocket` reads a socket's file descriptor by reflection, as `:macos-helpers`'
// `PeerAuditToken` does, so the test JVM needs the same opens the desktop apps pass.
tasks.withType<Test>().configureEach {
    jvmArgs(
        "--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED",
        "--add-opens", "java.base/java.io=ALL-UNNAMED",
        "--enable-native-access=ALL-UNNAMED",
    )
}
