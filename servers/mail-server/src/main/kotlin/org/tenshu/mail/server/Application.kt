package org.tenshu.mail.server

import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.install
import io.ktor.server.application.log
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.event.Level
import org.tenshu.core.common.security.BouncyCastleEd25519Backend
import org.tenshu.core.common.security.Ed25519Backend
import org.tenshu.mail.server.mailbox.MailRegistry
import org.tenshu.mail.server.mailbox.MailStore
import org.tenshu.mail.server.routing.configureMailRouting
import org.tenshu.mail.server.storage.MailDatabase
import org.tenshu.mail.server.storage.SqliteMailStore

/**
 * The mail server: a queue of sealed messages between two Tenshu contacts
 * (`docs/proposals/mail-private-email-service.md` §3.5).
 *
 * ⚠⚠ **It is not the sync relay and must not grow into it.** It has its own host, database and
 * deploys, so that mail load, a mail bug or a mail release cannot degrade sync, and so that no one
 * service holds both "this account sent to mailbox X" and "this device polls mailbox X". It knows
 * no device, realm or owner: a sender is whoever holds a valid entitlement token ([SenderAuth]).
 *
 * It stores ciphertext and routing metadata only. Nothing in this module can decrypt a message.
 */
fun main() {
    val config = MailServerConfig.fromEnv()
    if (config.isDevModePubliclyExposed()) {
        System.err.println(
            "WARNING: mail server starting with DEV_MODE=true on a non-loopback bind " +
                "(${config.bindHost}:${config.port}). The X-Dev-Sender bypass is ACTIVE: anyone who can " +
                "reach this port can send as any sender. Unset DEV_MODE for any shared deployment."
        )
    }
    config.validate()

    val mailStore: MailRegistry = config.databaseUrl?.let { SqliteMailStore(MailDatabase(it)) } ?: MailStore()
    println(
        if (config.databaseUrl != null) "Mail persistence: SQLite (${config.databaseUrl})"
        // ⚠ Out loud, because the two backends answer identically until the first restart.
        else "Mail persistence: IN-MEMORY — queued mail is lost on restart (set DATABASE_URL to persist)"
    )

    embeddedServer(Netty, port = config.port, host = config.bindHost, module = {
        module(config, mailStore = mailStore)
    }).start(wait = true)
}

/** Production and test entry point. */
fun Application.module(
    config: MailServerConfig,
    mailStore: MailRegistry = MailStore(),
    ed25519: Ed25519Backend = BouncyCastleEd25519Backend(),
    nowEpochMillis: () -> Long = { System.currentTimeMillis() },
) {
    val appLogger = log
    val senderAuth = SenderAuth.fromConfig(config, ed25519, nowSec = { nowEpochMillis() / 1000 })

    install(ContentNegotiation) { json() }
    // One line per request, naming the route TEMPLATE and never the path: the mailbox address in
    // the path is a capability (docs/how-to/server-logging.md). No query string, IP or header.
    recordRouteTemplates()
    install(CallLogging) {
        level = Level.INFO
        format(::formatCallLogLine)
    }
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            if (cause is CancellationException) throw cause
            appLogger.error("Unhandled exception serving ${call.routeTemplate()}", cause)
            call.respond(HttpStatusCode.InternalServerError, mapOf("error" to "internal_error"))
        }
    }

    routing {
        get("/") { call.respondText("Tenshu mail server is running.") }
        // "Can this server accept and keep a message?" — a real read of the queue's store, so a
        // database that cannot be opened or queried fails the check.
        get("/health") {
            val healthy = runCatching { mailStore.recordCount() }.isSuccess
            if (healthy) call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
            else call.respond(HttpStatusCode.ServiceUnavailable, mapOf("status" to "unavailable"))
        }
        configureMailRouting(
            config = config,
            senderAuth = senderAuth,
            mailStore = mailStore,
            nowEpochMillis = nowEpochMillis,
        )
    }

    val gcJob = launch {
        while (isActive) {
            delay(MailServerConfig.GC_SWEEP_INTERVAL_MS)
            try {
                mailStore.gcSweep(nowEpochMillis())
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                appLogger.error("Mail GC sweep failed; continuing", t)
            }
        }
    }
    monitor.subscribe(ApplicationStopped) { gcJob.cancel() }
}
