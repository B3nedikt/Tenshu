package org.tenshu.mail.edge

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.runBlocking
import kotlinx.io.readByteArray
import org.tenshu.core.common.security.createDefaultSyncCryptoManager
import org.tenshu.mail.server.EdgeAuth
import org.tenshu.mail.server.MailServerConfig
import org.tenshu.mail.server.inbox.AddressRegistry
import org.tenshu.mail.server.inbox.InboxStore
import org.tenshu.mail.server.inbox.MemoryAddressRegistry
import org.tenshu.mail.server.inbox.MemoryInboxStore
import org.tenshu.mail.server.module

const val EDGE_SECRET = "edge-secret-for-tests"

/** The real mail server (its `module`, routes and stores) on a free loopback port. */
class MailServerHarness(
    val registry: AddressRegistry = MemoryAddressRegistry(),
    val store: InboxStore = MemoryInboxStore(),
    maxMessagesPerInbox: Int = 1_000,
) : AutoCloseable {
    private val config = MailServerConfig(
        devMode = true,
        bindHost = "127.0.0.1",
        edgeCredentialSha256Hex = EdgeAuth.sha256(EDGE_SECRET.encodeToByteArray()).joinToString("") { "%02x".format(it) },
        mailDomain = "tenshu.example",
        maxMessagesPerInbox = maxMessagesPerInbox,
    )
    private val server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration> =
        embeddedServer(Netty, port = 0, host = "127.0.0.1") {
            module(config, addressRegistry = registry, inboxStore = store)
        }.start(wait = false)

    val url: String = "http://127.0.0.1:" + runBlocking { server.engine.resolvedConnectors().first().port }

    /** Registers [address] (canonical) for [inbox] under its own account, as a device would. */
    fun register(address: String, inbox: TestInbox, account: String = address) {
        val result = registry.register(address, account, AddressRegistry.Entry(inbox.inboxId, inbox.keyId, inbox.publicKey), 1L)
        check(result == AddressRegistry.RegisterResult.Registered) { "not registered: $result" }
    }

    /** Every message queued in [inbox], opened with its key: the header and the raw bytes. */
    fun drain(inbox: TestInbox): List<Pair<org.tenshu.mail.common.InboxHeader, ByteArray>> {
        val crypto = createDefaultSyncCryptoManager()
        return store.list(inbox.inboxId, 0, 1_000, System.currentTimeMillis()).map { queued ->
            val opened = org.tenshu.mail.common.openInboxHeader(crypto, queued.header, inbox.inboxId) { id -> inbox.privateKey.takeIf { id == inbox.keyId } }
            val header = (opened as org.tenshu.mail.common.OpenedInboxHeader.Opened).header
            val chunks = (0 until queued.chunkCount).map { store.chunk(inbox.inboxId, queued.seq, it, System.currentTimeMillis()) }
            header to (org.tenshu.mail.common.openInboxChunks(crypto, header, chunks) ?: error("chunks did not open"))
        }
    }

    override fun close() = server.stop(100, 1_000)
}

/**
 * A stand-in for rspamd's `/checkv2` over HTTP, so [RspamdClient] is the real one: it answers
 * [reply] (rspamd's JSON) and records the request headers it was sent. [onCheck] runs first.
 */
class FakeRspamd(
    @Volatile var reply: String = RSPAMD_CLEAN,
    @Volatile var status: HttpStatusCode = HttpStatusCode.OK,
    @Volatile var onCheck: () -> Unit = {},
) : AutoCloseable {
    val requests = ArrayList<Map<String, List<String>>>()

    private val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") {
        routing {
            post("/checkv2") {
                onCheck()
                val body = call.receiveChannel().readRemaining().readByteArray()
                synchronized(requests) {
                    requests += call.request.headers.entries().associate { it.key to it.value } + ("_size" to listOf(body.size.toString()))
                }
                // Real rspamd scores an empty body COMPLETELY_EMPTY and rejects it; so does this stand-in,
                // so a client that loses the body fails here too.
                if (body.isEmpty() || call.request.headers["Upgrade"] != null) {
                    call.respondText(RSPAMD_EMPTY, ContentType.Application.Json, status)
                    return@post
                }
                call.respondText(reply, ContentType.Application.Json, status)
            }
        }
    }.start(wait = false)

    val url: String = "http://127.0.0.1:" + runBlocking { server.engine.resolvedConnectors().first().port }

    override fun close() = server.stop(100, 1_000)
}

const val RSPAMD_EMPTY = """{"score":15.0,"required_score":15.0,"action":"reject","symbols":{"COMPLETELY_EMPTY":{}}}"""

const val RSPAMD_CLEAN =
    """{"is_skipped":false,"score":0.4,"required_score":15.0,"action":"no action",""" +
        """"symbols":{"R_SPF_ALLOW":{"name":"R_SPF_ALLOW","score":-0.2},"R_DKIM_ALLOW":{"name":"R_DKIM_ALLOW","score":-0.2},"DMARC_POLICY_ALLOW":{"name":"DMARC_POLICY_ALLOW","score":-0.5,"options":["internet.example","reject"]}}}"""

/** The real HTTP clients of the edge, as [main] builds them. */
fun edgeHttp(): HttpClient = HttpClient(CIO) {
    install(io.ktor.client.plugins.HttpTimeout) { requestTimeoutMillis = 30_000 }
    expectSuccess = false
}
