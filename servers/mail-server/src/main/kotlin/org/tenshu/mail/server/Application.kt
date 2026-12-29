package org.tenshu.mail.server

import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.install
import io.ktor.server.application.log
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.forwardedheaders.XForwardedHeaders
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.event.Level
import org.tenshu.core.common.security.BouncyCastleEd25519Backend
import org.tenshu.core.common.security.Ed25519Backend
import org.tenshu.mail.server.inbox.AddressRegistry
import org.tenshu.mail.server.inbox.InboxStore
import org.tenshu.mail.server.inbox.MemoryAddressRegistry
import org.tenshu.mail.server.inbox.MemoryInboxStore
import org.tenshu.mail.server.mailbox.MailRegistry
import org.tenshu.mail.server.mailbox.MailStore
import org.tenshu.mail.server.routing.CLAIMS_PER_ACCOUNT_PER_DAY
import org.tenshu.mail.server.routing.configureInboxBatchRouting
import org.tenshu.mail.server.routing.configureInboxRouting
import org.tenshu.mail.server.routing.configureMailRouting
import org.tenshu.mail.server.routing.configureRegistryRouting
import org.tenshu.mail.server.storage.DiskFloor
import org.tenshu.mail.server.storage.MailDatabase
import org.tenshu.mail.server.storage.SqliteAddressRegistry
import org.tenshu.mail.server.storage.SqliteInboxStore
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
                "reach this port can send as any sender, and, with no EDGE_CREDENTIAL_SHA256, the `dev-edge` " +
                "credential lets them append to any inbox and look up any address. Unset DEV_MODE for any " +
                "shared deployment."
        )
    }
    config.validate()

    val database = config.databaseUrl?.let { MailDatabase(it) }
    val mailStore: MailRegistry = database?.let { SqliteMailStore(it) } ?: MailStore()
    val addressRegistry: AddressRegistry = database?.let { SqliteAddressRegistry(it, config.maxNewAddressesPerYear) }
        ?: MemoryAddressRegistry(config.maxNewAddressesPerYear)
    val inboxStore: InboxStore = database?.let { SqliteInboxStore(it) } ?: MemoryInboxStore()
    println(
        if (config.databaseUrl != null) "Mail persistence: SQLite (${config.databaseUrl})"
        // ⚠ Out loud, because the two backends answer identically until the first restart.
        else "Mail persistence: IN-MEMORY — queued mail is lost on restart (set DATABASE_URL to persist)"
    )

    println("Mail registry: addresses are claimed on ${config.claimableDomain}" +
        if (config.reservedAddressNames.isEmpty()) "" else ", ${config.reservedAddressNames.size} extra reserved name(s)")

    val diskFloor = database?.takeIf { config.minFreeDiskMib > 0 }?.let { db ->
        val volume = File(config.databaseUrl.removePrefix("jdbc:sqlite:")).absoluteFile.parentFile
        DiskFloor(config.minFreeDiskMib * BYTES_PER_MIB, volumeBytes = volume::getUsableSpace, reusableBytes = db::freePageBytesOrNull)
    }

    embeddedServer(Netty, port = config.port, host = config.bindHost, module = {
        module(config, mailStore = mailStore, addressRegistry = addressRegistry, inboxStore = inboxStore, diskFloor = diskFloor)
    }).start(wait = true)
}

private const val BYTES_PER_MIB = 1024L * 1024
private const val DAY_MS = 24L * 60 * 60 * 1_000

/** Production and test entry point. */
fun Application.module(
    config: MailServerConfig,
    mailStore: MailRegistry = MailStore(),
    addressRegistry: AddressRegistry = MemoryAddressRegistry(config.maxNewAddressesPerYear),
    inboxStore: InboxStore = MemoryInboxStore(),
    ed25519: Ed25519Backend = BouncyCastleEd25519Backend(),
    nowEpochMillis: () -> Long = { System.currentTimeMillis() },
    rateLimits: AnonymousRateLimits = AnonymousRateLimits.fromConfig(config),
    diskFloor: DiskFloor? = null,
) {
    val appLogger = log
    val senderAuth = SenderAuth.fromConfig(config, ed25519, nowSec = { nowEpochMillis() / 1000 })
    val edgeAuth = EdgeAuth.fromConfig(config)
    val closureAuth = ClosureAuth.fromConfig(config, ed25519, nowSec = { nowEpochMillis() / 1000 })

    install(ContentNegotiation) { json() }
    // The anonymous routes' budgets key on the client address. Behind Caddy every request comes from
    // Caddy's address, so without this one client would spend everybody's budget. Caddy is the only
    // ingress (the compose file publishes no port of this container) and sets X-Forwarded-For itself.
    if (rateLimits.enabled) install(XForwardedHeaders)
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
            // A body over its route's limit (RequestBodyLimits), looked for down the cause chain: one cut off mid-read
            // arrives wrapped in whatever was reading it. ⚠ Not an ERROR and no stack trace: anybody can send one.
            if (generateSequence(cause) { it.cause }.take(8).any { it is PayloadTooLargeException }) {
                call.respond(HttpStatusCode.PayloadTooLarge, mapOf("error" to "payload_too_large"))
                return@exception
            }
            appLogger.error("Unhandled exception serving ${call.routeTemplate()}", cause)
            call.respond(HttpStatusCode.InternalServerError, mapOf("error" to "internal_error"))
        }
    }

    routing {
        limitRequestBodies()
        get("/") { call.respondText("Tenshu mail server is running.") }
        // "Can this server accept and keep a message?" — a real read of the queue's store, so a
        // database that cannot be opened or queried fails the check, and so does a volume it refuses mail over.
        get("/health") {
            val healthy = runCatching { mailStore.recordCount(); diskFloor?.requireRoom() }.isSuccess
            if (healthy) call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
            else call.respond(HttpStatusCode.ServiceUnavailable, mapOf("status" to "unavailable"))
        }
        configureMailRouting(
            config = config,
            senderAuth = senderAuth,
            mailStore = mailStore,
            rateLimits = rateLimits,
            diskFloor = diskFloor,
            nowEpochMillis = nowEpochMillis,
        )
        configureRegistryRouting(
            senderAuth = senderAuth,
            edgeAuth = edgeAuth,
            closureAuth = closureAuth,
            registry = addressRegistry,
            claimableDomain = config.claimableDomain,
            reservedNames = config.reservedAddressNames,
            claimBudget = ClientRateLimiter(limit = CLAIMS_PER_ACCOUNT_PER_DAY, periodMs = DAY_MS, nowMs = nowEpochMillis),
            nowEpochMillis = nowEpochMillis,
        )
        configureInboxRouting(
            edgeAuth = edgeAuth,
            inboxStore = inboxStore,
            limits = config.inboxLimits,
            rateLimits = rateLimits,
            diskFloor = diskFloor,
            nowEpochMillis = nowEpochMillis,
        )
        // M1b-2: one message's headers for all of its recipients, in one transaction.
        configureInboxBatchRouting(
            edgeAuth = edgeAuth,
            inboxStore = inboxStore,
            registry = addressRegistry,
            limits = config.inboxLimits,
            nowEpochMillis = nowEpochMillis,
        )
    }

    val gcJob = launch {
        while (isActive) {
            delay(MailServerConfig.GC_SWEEP_INTERVAL_MS)
            try {
                mailStore.gcSweep(nowEpochMillis())
                inboxStore.gcSweep(nowEpochMillis())
                addressRegistry.sweep(nowEpochMillis())
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                appLogger.error("Mail GC sweep failed; continuing", t)
            }
        }
    }
    monitor.subscribe(ApplicationStopped) { gcJob.cancel() }
}
