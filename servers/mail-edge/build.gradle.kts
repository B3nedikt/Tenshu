plugins {
    id("org.jetbrains.kotlin.jvm")
    alias(libs.plugins.ktor.plugin)
    alias(libs.plugins.kotlinx.serialization)
}

// Pinned as `:mail-server` is: without a toolchain the bytecode level is the Gradle daemon's JDK.
kotlin {
    jvmToolchain(17)
}

// The mail edge (docs/proposals/mail-private-email-service.md §3.10 *M1b: the plan*, M1b-2): the
// SMTP server Postfix's `smtpd_proxy_filter` hands each session to. It checks recipients against the
// mail server's registry, asks rspamd, seals the message once per recipient and batch-commits it to
// the mail server before it answers `250`.
// ⚠⚠ The plaintext lives in this process's memory for one SMTP session and nowhere else: nothing
// here writes a message, an address or an inbox id to disk or to a log line.
dependencies {
    // The inbox wire format (`sealInboxDelivery`) and the registry's canonical form, shared with the
    // device that opens what this seals and with the mail server that routes it.
    implementation(project(":mail-service-common"))
    implementation(project(":core-common"))
    implementation(libs.kotlinx.coroutines)
    implementation(libs.ktorClientCore)
    implementation(libs.ktorClientCio)
    implementation(libs.ktorSerializationJson)
    implementation(libs.logback.classic)

    testImplementation(libs.kotlin.test)
    // Test-only: the real mail server's routes and stores, so the batch commit and the registry are the
    // real ones (MailEdgeEndToEndTest, MailEdgeCrashTest). ⚠ Never a main dependency.
    testImplementation(project(":mail-server"))
    testImplementation(libs.ktor.server.core)
    testImplementation(libs.ktor.server.netty)
    testImplementation(libs.ktor.server.content.negotiation)
}

ktor {
    fatJar {
        // Distinct from the plain `jar` output, which shares build/libs/: see `:sync-relay-server`.
        archiveFileName.set("mail-edge-all.jar")
    }
}

application {
    mainClass.set("org.tenshu.mail.edge.MainKt")
}

tasks.withType<Test>().configureEach {
    // The crash test starts the edge in a child JVM and kills it; give the suite room.
    maxHeapSize = "1g"
    // PostfixContainerTest runs only when the container stack is up (postfix-test/run.sh sets these).
    listOf("MAIL_EDGE_POSTFIX_SMTP", "MAIL_EDGE_POSTFIX_MAIL_SERVER", "MAIL_EDGE_POSTFIX_CONTAINER", "MAIL_EDGE_POSTFIX_MAIL_SERVER_CONTAINER").forEach { name ->
        providers.environmentVariable(name).orNull?.let { environment(name, it) }
    }
    // Rerun when the container stack's files change, so a green run is about the files in the tree.
    inputs.files(fileTree("postfix-test")).withPathSensitivity(PathSensitivity.RELATIVE)
}
