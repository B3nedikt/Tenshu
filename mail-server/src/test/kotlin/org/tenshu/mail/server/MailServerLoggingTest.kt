package org.tenshu.mail.server

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.joran.JoranConfigurator
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.OutputStreamAppender
import ch.qos.logback.core.read.ListAppender
import ch.qos.logback.core.status.Status
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.slf4j.LoggerFactory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ⚠⚠ **A mailbox address never reaches the log** (`docs/how-to/server-logging.md`). It travels in
 * the path and is a capability: whoever reads one from a log can read and delete the mail queued
 * there. Neither does a sender's token or key.
 *
 * Captures every log event the server emits while it serves the mailbox routes, and separately
 * renders Ktor's own failure line through the shipped `logback.xml`.
 */
class MailServerLoggingTest {

    private val appender = ListAppender<ILoggingEvent>()
    private val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
    private val appLoggers = listOf("io.ktor.test", "io.ktor.server.Application").map { LoggerFactory.getLogger(it) as Logger }
    private val savedLevels = appLoggers.map { it.level }

    @BeforeTest
    fun attach() {
        appender.start()
        root.addAppender(appender)
        appLoggers.forEach { it.level = Level.DEBUG }
    }

    @AfterTest
    fun detach() {
        root.detachAppender(appender)
        appender.stop()
        appLoggers.zip(savedLevels).forEach { (logger, level) -> logger.level = level }
    }

    private fun logText(): String = synchronized(appender.list) {
        appender.list.joinToString("\n") { event ->
            buildString {
                append(event.formattedMessage)
                var cause = event.throwableProxy
                while (cause != null) {
                    append(" | ").append(cause.message)
                    cause = cause.cause
                }
            }
        }
    }

    /** CallLogging writes once the response is sent, which can land just after the client has its answer. */
    private suspend fun awaitLine(fragment: String) {
        repeat(100) {
            if (logText().contains(fragment)) return
            delay(20)
        }
        fail("no log line containing `$fragment`; log was:\n${logText()}")
    }

    @Test
    fun mailboxRoutesLogTheirTemplate_andNeverTheAddressOrTheSender() = testApplication {
        val issuer = TestIssuer()
        application {
            module(
                MailServerConfig(devMode = false, entitlementIssuerPublicKeyB64 = issuer.publicKeyB64),
                nowEpochMillis = { TestIssuer.NOW_MS },
            )
        }
        val address = "c0ffee0123456789abcdef0123456789"
        val witness = "WITNESScapability0123456789abcdef"
        val owner = "OWNERIDcapability0123456789abcdef"
        val token = issuer.token(ownerId = owner, accountWitness = witness)
        val unmatched = "UNMATCHEDcapability0123456789abc"

        val sent = client.post("/mail/$address") {
            header("X-Entitlement", token)
            contentType(ContentType.Application.Json)
            setBody("""{"sealedMessage":"AQID"}""")
        }
        assertEquals(HttpStatusCode.OK, sent.status)
        client.post("/mail/$address") { header("X-Entitlement", "$token-broken"); setBody("{}") }
        client.get("/mail/$address?after=0")
        client.post("/mail/$address/ack") { contentType(ContentType.Application.Json); setBody("""{"seqs":[1]}""") }
        assertEquals(HttpStatusCode.NotFound, client.get("/no/such/route/$unmatched").status)

        awaitLine("200 OK: POST /mail/{address} in ")
        awaitLine("401 Unauthorized: POST /mail/{address}")
        awaitLine("GET /mail/{address}")
        awaitLine("POST /mail/{address}/ack")
        awaitLine("404 Not Found: GET $UNMATCHED_ROUTE")

        val log = logText()
        for (secret in listOf(address, witness, owner, unmatched, token.substringAfterLast('.'))) {
            assertTrue(!log.contains(secret.take(LOG_ID_PREFIX)), "the log names `$secret`:\n$log")
        }
    }

    /**
     * Ktor's ENGINE logs a failure that escapes the pipeline itself, as `<status>: GET - <path>`,
     * and templating cannot reach it. The shipped `logback.xml` masks the path in that shape.
     */
    @Test
    fun theEngineFailureLineReachesDiskWithoutItsPath() = testApplication {
        val secret = "ENGINEcapability0123456789abcdef"
        environment { config = MapApplicationConfig("ktor.test.throwOnException" to "false") }
        application {
            module(devConfig())
            routing { get("/test-only/gone/{capability}") { throw CancellationException("client went away") } }
        }

        client.get("/test-only/gone/$secret")

        awaitLine(" - /test-only/gone/")
        val event = synchronized(appender.list) { appender.list.last { " - /test-only/gone/" in it.formattedMessage } }
        // The leak this guards: Ktor itself names the concrete path. If this stops holding, Ktor
        // changed its failure line and the logback mask needs a fresh look.
        assertTrue(secret in event.formattedMessage, event.formattedMessage)

        for (level in listOf("DEBUG", "INFO")) {
            val line = productionLogback(logLevel = level).renderLine(event)
            assertTrue(!line.contains(secret.take(LOG_ID_PREFIX)), "the on-disk line names the path:\n$line")
            assertTrue("GET - <path>" in line, line)
        }
    }

    @Test
    fun theUnhandledExceptionLineNamesTheTemplate() = testApplication {
        val secret = "BOOMcapability0123456789abcdef"
        application {
            module(devConfig())
            routing { get("/test-only/boom/{capability}") { error("boom") } }
        }

        assertEquals(HttpStatusCode.InternalServerError, client.get("/test-only/boom/$secret").status)

        awaitLine("Unhandled exception serving /test-only/boom/{capability}")
        assertTrue(!logText().contains(secret.take(LOG_ID_PREFIX)), "the log names the path's capability:\n${logText()}")
    }

    /** The shipped `logback.xml` in a private context — the config the fat jar carries. */
    private fun productionLogback(logLevel: String): LoggerContext {
        val url = assertNotNull(javaClass.classLoader.getResource("logback.xml"), "logback.xml is not on the classpath")
        return LoggerContext().apply {
            putProperty("LOG_LEVEL", logLevel)
            JoranConfigurator().also { it.context = this }.doConfigure(url)
            val problems = statusManager.copyOfStatusList.filter { it.level >= Status.WARN }
            assertTrue(problems.isEmpty(), "logback reported problems loading logback.xml: $problems")
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun LoggerContext.renderLine(event: ILoggingEvent): String {
        val appender = getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).getAppender("STDOUT") as OutputStreamAppender<ILoggingEvent>
        return String(appender.encoder.encode(event), Charsets.UTF_8)
    }

    private companion object {
        /** Not even a prefix of a secret may appear. */
        const val LOG_ID_PREFIX = 12
    }
}
