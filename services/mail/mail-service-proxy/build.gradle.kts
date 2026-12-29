plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    alias(libs.plugins.kotlinx.serialization)
}

@OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)
kotlin {
    jvmToolchain(17)
    applyDefaultHierarchyTemplate()

    android {
        namespace = "org.tenshu.mail.proxy"
        compileSdk { version = release(37) { minorApiLevel = 2 } }
        minSdk = 24
    }

    jvm()

    js {
        browser()
    }

    // iOS targets stay declared so commonMain remains KMP-honest; no framework is produced here.
    iosX64()
    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        getByName("commonMain") {
            dependencies {
                api(project(":mail-service-common"))
                api(project(":core-proxy"))
                // TombstoneEmitter and SemanticMerger.
                api(project(":sync-service-common"))
                // The contact keyring: who can be mailed, and with which keys. Read-only, and only
                // the row type — never `:contact-service-proxy`.
                implementation(project(":contact-service"))
                // RestMailRelayClient.
                implementation(libs.ktorClientCore)
                implementation(libs.ktorClientContentNegotiation)
                implementation(libs.ktorSerializationJson)
                implementation(libs.kotlinx.serialization.json)
            }
        }
        getByName("commonTest") {
            dependencies {
                implementation(libs.kotlin.test)
                implementation(libs.kotlinx.coroutines.test)
                implementation(project(":core-test-utils"))
                implementation(project(":mail-service-client"))
                implementation(project(":mail-service-test-utils"))
                // RestMailRelayClientTest: what the client sends, with no server.
                implementation(libs.ktorClientMock)
            }
        }
        getByName("jvmTest") {
            dependencies {
                // ImapClientServerTest: the IMAP client against a real server, in the test's JVM.
                implementation(libs.greenmail)
                // JvmImapConnectorTlsTest: certificates for a test TLS server.
                implementation(libs.bouncycastlePkix)
            }
        }
    }
}
