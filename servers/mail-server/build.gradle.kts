plugins {
    id("org.jetbrains.kotlin.jvm")
    alias(libs.plugins.ktor.plugin)
    alias(libs.plugins.kotlinx.serialization)
}

// Pinned for the same reasons as `:sync-relay-server` and `:commerce-service`: without a toolchain
// the bytecode level is whatever JDK the Gradle daemon runs on.
kotlin {
    jvmToolchain(17)
}

dependencies {
    // EntitlementTokenVerifier + the Ed25519 backend. ⚠ Deliberately NOT `:sync-service-common`
    // or anything of the relay's: this server authenticates a sender by the commerce-signed
    // entitlement token alone and knows nothing about devices or realms
    // (docs/proposals/mail-private-email-service.md §3.5).
    implementation(project(":core-common"))

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.server.call.logging)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktorSerializationJson)
    implementation(libs.logback.classic)

    // The queue. SQLite for the same reason the relay uses it: single node, no container.
    implementation(libs.sqlite.jdbc)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.ktor.server.test.host)
    // Test-only: the real mail client and feature service, driven against the real routes
    // (MailServerEndToEndTest). ⚠ Never a main dependency — this server must stay ignorant of
    // messages, contacts and realms.
    testImplementation(project(":mail-service-test-utils"))
}

ktor {
    fatJar {
        // Distinct from the plain `jar` output, which shares build/libs/ — see `:sync-relay-server`.
        archiveFileName.set("mail-server-all.jar")
    }
}

application {
    mainClass.set("org.tenshu.mail.server.ApplicationKt")
}

// `MailServerConfig.fromEnv` fails CLOSED: an unset DEV_MODE means the X-Dev-Sender bypass is OFF.
// Only this task opts in, and a DEV_MODE already in the caller's shell wins. 8083 because the relay's
// `run` holds 8080 and the local stack's commerce and its admin console hold 8081 and 8082.
tasks.named<JavaExec>("run") {
    environment("DEV_MODE", providers.environmentVariable("DEV_MODE").getOrElse("true"))
    environment("PORT", providers.environmentVariable("PORT").getOrElse("8083"))
}
