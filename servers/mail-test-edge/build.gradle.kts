plugins {
    id("org.jetbrains.kotlin.jvm")
    application
    alias(libs.plugins.kotlinx.serialization)
}

kotlin {
    jvmToolchain(17)
}

// The M1a **test edge** (docs/proposals/mail-private-email-service.md §3.10 *Build order*): seals
// `.eml` files for a registered address exactly as the mail edge will, and appends them to the
// mail server's inbox. No SMTP, no spam filter: the verdicts are the caller's.
// ⚠ A development tool. It holds the edge credential it is given and nothing else.
dependencies {
    // The inbox wire format (`MailInboxWire`), shared with the device that opens what this seals.
    implementation(project(":mail-service-common"))
    implementation(project(":core-common"))
    implementation(libs.ktorClientCore)
    implementation(libs.ktorClientCio)
    implementation(libs.ktorSerializationJson)

    testImplementation(libs.kotlin.test)
}

application {
    mainClass.set("org.tenshu.mail.testedge.MainKt")
}

tasks.named<JavaExec>("run") {
    // Gradle runs from the module's directory; relative `.eml` paths are the caller's.
    workingDir = rootProject.projectDir
}
