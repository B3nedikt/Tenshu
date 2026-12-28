package org.tenshu.systemtest

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.collection.list.fields
import org.tenshu.core.collection.list.relations
import org.tenshu.core.collection.list.search
import org.tenshu.core.collection.list.select
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.content.contentSegmentsOf
import org.tenshu.core.entity.DataId
import org.tenshu.core.equalTo
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.Data
import org.tenshu.core.file.File
import org.tenshu.core.file.files
import org.tenshu.core.file.path
import org.tenshu.core.file.system.deleteFile
import org.tenshu.core.file.system.uploadFile
import org.tenshu.core.resolve
import org.tenshu.core.schema.propertyRef
import org.tenshu.file.client.fileService
import org.tenshu.sync.approvePairingRequest
import org.tenshu.sync.client.syncService
import org.tenshu.sync.common.ContentBlobStore
import org.tenshu.sync.common.manifestRefOf
import org.tenshu.sync.getPairingStatus
import org.tenshu.sync.getPendingPairingRequests
import org.tenshu.sync.initiatePairing
import org.tenshu.sync.startPairing
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Segmented content against a **deployed** relay (`file-large-file-segments.md` §8, S4): two devices of one new
 * realm, the cut lowered to two chunks, a file of three segments. One uploads, the other reads it whole; the file is
 * deleted and the relay is asked until it serves none of the index or the segments' manifests.
 *
 * ⚠ Opt-in: it does nothing unless `TENSHU_SEGMENT_RUN_RELAY` names the relay. It then makes a new realm there, and
 * with `TENSHU_SEGMENT_RUN_COMMERCE` a new account, and leaves them, so it is for a test plane alone. With no
 * commerce named the relay must ask for no entitlement (a relay started on this machine).
 * ⚠⚠ Content cut at a lowered size is unreadable to every device cutting at the real one: never a realm in use.
 *
 * ```
 * TENSHU_SEGMENT_RUN_RELAY=https://relay.<dev> TENSHU_SEGMENT_RUN_COMMERCE=https://commerce.<dev> \
 *   TENSHU_SEGMENT_RUN_MAIL=https://mail.<dev> TENSHU_DEV_MAILPIT_TOKEN=… \
 *   ./gradlew --no-configuration-cache :system-test-utils:test --tests '*SegmentedContentOnADeployedRelayRun*' -i --rerun
 * ```
 *
 * ⚠⚠ `--no-configuration-cache`: the variables are no input Gradle knows, and a cached run goes to the relay the
 * run before it named. The same holds for a relay started with `./gradlew :sync-relay-server:run`.
 * ⚠ The last step needs a relay with a durable store and an armed sweep: without `DATABASE_URL` a relay frees
 * content in its books and keeps the bytes, so it never answers "not here".
 * ⚠ "Not here" is the relay no longer serving a blob, which it stops once the blob is queued to be freed: that the
 * bytes are deleted is read from the relay's log. And the question is a read, which the relay counts as use.
 *
 * `TENSHU_SEGMENT_RUN_FREED_MINUTES` is how long it waits for the relay to free the content (default 30; 0 skips).
 *
 * ⚠ What it does not cover: the real cut (segments of 4,032 chunks), an interrupted upload, a shared realm, and
 * the relay's own books (it sees the relay only as a device does).
 */
class SegmentedContentOnADeployedRelayRun {

    private val chunk = 2 * 1024 * 1024
    private val cut = 2L * chunk
    private val payload by lazy { ByteArray((2 * cut + 777).toInt()) { (it * 31 + 7).toByte() } }
    private val path = "/segmented.bin"

    @Test
    fun aSegmentedFile_isUploaded_readOnAnotherDevice_andFreedAfterItsDelete() {
        val relay = System.getenv("TENSHU_SEGMENT_RUN_RELAY")?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: return
        // No commerce named: a relay that asks for no entitlement, and no account is made.
        val commerce = System.getenv("TENSHU_SEGMENT_RUN_COMMERCE")?.trimEnd('/')?.takeIf { it.isNotBlank() }
        val mail = System.getenv("TENSHU_SEGMENT_RUN_MAIL")?.trimEnd('/').orEmpty()
        val mailToken = System.getenv("TENSHU_DEV_MAILPIT_TOKEN").orEmpty()
        check(commerce == null || (mail.isNotBlank() && mailToken.isNotBlank())) { "with commerce: TENSHU_SEGMENT_RUN_MAIL and TENSHU_DEV_MAILPIT_TOKEN" }
        val freedMinutes = System.getenv("TENSHU_SEGMENT_RUN_FREED_MINUTES")?.toIntOrNull() ?: 30

        val http = HttpClient(OkHttp) {
            install(ContentNegotiation) { json() }
            install(HttpTimeout) { requestTimeoutMillis = 120_000 }
        }
        runBlocking {
            val system = TestSystem.builder().build()
            try {
                run(system, DeployedRelay(relay, http), commerce, mail, mailToken, freedMinutes)
            } finally {
                try {
                    system.shutdown()
                } finally {
                    http.close()
                }
            }
        }
    }

    private suspend fun run(
        system: TestSystem,
        relay: DeployedRelay,
        commerce: String?,
        mail: String,
        mailToken: String,
        freedMinutes: Int,
    ) {
        val stamp = System.currentTimeMillis()
        var token: String? = null
        val a = system.client("seg-a-$stamp", TestClientRole.RealmHost, entitlementTokenProvider = { token },
            contentSegmentBytes = cut, deployedRelay = relay)
        val b = system.client("seg-b-$stamp", TestClientRole.JoiningDevice, entitlementTokenProvider = { token },
            contentSegmentBytes = cut, deployedRelay = relay)

        a.bootstrapAsHost(deviceName = "Segment run A").valueOrFail("bootstrapAsHost")
        val ownerId = requireNotNull(a.syncManager.currentOwnerId) { "no owner id after the bootstrap" }
        step("realm created on ${relay.url}")
        if (commerce != null) {
            token = signUp(relay.httpClient, commerce, mail, mailToken, "segment-run-$stamp@tenshu.xyz", ownerId)
            step("account made and bound to the realm; entitlement token held")
        }

        pair(a, b)
        step("second device paired")

        val fs = a.tenshuClient.fileService.defaultFileSystem
        assertTrue(fs.uploadFile("/", "segmented.bin", payload) is TResult.Success<*>, "the upload is taken")
        val contentId = await("the uploader's row names its content", 60) { a.contentId() }
        val segments = contentSegmentsOf(contentId, payload.size.toLong(), cut)
        assertEquals(3, segments.size)
        val refs = listOf(manifestRefOf(contentId)) + segments.map { manifestRefOf(it.contentId) }
        val store: ContentBlobStore = a.koinApp.koin.get()
        await("the relay holds the index and every segment's manifest", 600) {
            true.takeIf { refs.all { store.hasChunk(it) == true } }
        }
        step("index and three segment manifests on the relay")

        await("the second device has the row", 300) { b.contentId().takeIf { it == contentId } }
        val read = await("the second device reads the file whole", 600) { b.open() }
        assertContentEquals(payload, read)
        step("second device read ${read.size} bytes, equal to what was uploaded")

        assertTrue(fs.deleteFile(path) is TResult.Success<*>, "the delete is taken")
        await("the second device lost the row", 300) { true.takeIf { b.contentId() == null } }
        step("deleted; the second device no longer lists it")
        if (freedMinutes <= 0) return
        await("the relay freed the index and every segment's manifest", freedMinutes * 60, everyMs = 30_000) {
            val present = refs.map { store.hasChunk(it) }
            println("  presence of index + segment manifests: $present")
            true.takeIf { present.all { it == false } }
        }
        step("the relay serves none of the index or the segments' manifests")
    }

    /** The harness's pairing handshake, without its bootstrap: the realm exists before the account does. */
    private suspend fun pair(host: TestClient, joiner: TestClient) {
        host.tenshuClient.syncService.startPairing().valueOrFail("startPairing")
        val parsed = PairingUri.parse(requireNotNull(host.syncManager.getPairingString()) { "no pairing string" })
        joiner.tenshuClient.syncService.initiatePairing(
            ownerId = parsed.ownerId,
            pairingSecret = parsed.secret,
            deviceName = "Segment run B",
            otherDevicePublicKey = parsed.hostPairingPublicKey,
        ).valueOrFail("initiatePairing")
        val request = await("the host sees the pairing request", 60) {
            (host.tenshuClient.syncService.getPendingPairingRequests() as? TResult.Success)?.value?.toList()?.singleOrNull()
        }
        host.tenshuClient.syncService.approvePairingRequest(request.deviceId.get()).valueOrFail("approvePairingRequest")
        await("the joiner is paired", 120) {
            val status = joiner.tenshuClient.syncService.getPairingStatus(
                pairingSecret = parsed.secret,
                otherDevicePublicKey = parsed.hostPairingPublicKey,
            )
            true.takeIf { status is TResult.Success && status.value?.get() == true }
        }
    }

    /** Registers [email], reads its code from the plane's mail endpoint, binds the account to [ownerId]; a token. */
    private suspend fun signUp(http: HttpClient, commerce: String, mail: String, mailToken: String, email: String, ownerId: String): String {
        suspend fun postJson(url: String, body: String): HttpResponse =
            http.post(url) { contentType(ContentType.Application.Json); setBody(body) }
        val registered = postJson("$commerce/commerce/account/register", """{"email":"$email","tosVersion":"run","privacyVersion":"run"}""")
        check(registered.status.value in 200..299) { "register: ${registered.status} ${registered.bodyAsText()}" }
        val code = await("the sign-up code arrives", 120) {
            val found = http.get("$mail/api/v1/search?query=${"to:$email".encodeURLParameter()}") { bearerAuth(mailToken) }
            check(found.status.value == 200) { "mail search: ${found.status}" }
            val id = runCatching {
                Json.parseToJsonElement(found.bodyAsText()).jsonObject["messages"]!!.jsonArray.first().jsonObject["ID"]!!.jsonPrimitive.content
            }.getOrNull() ?: return@await null
            val message = http.get("$mail/api/v1/message/$id") { bearerAuth(mailToken) }.bodyAsText()
            val text = Json.parseToJsonElement(message).jsonObject["Text"]?.jsonPrimitive?.content.orEmpty()
            Regex("""\b(\d{6})\b""").find(text)?.groupValues?.get(1)
        }
        val verified = postJson("$commerce/commerce/account/verify", """{"email":"$email","code":"$code","ownerId":"$ownerId"}""")
        check(verified.status.value == 200) { "verify: ${verified.status} ${verified.bodyAsText()}" }
        val session = Json.parseToJsonElement(verified.bodyAsText()).jsonObject["sessionToken"]!!.jsonPrimitive.content
        val minted = postJson("$commerce/commerce/entitlement/token", """{"sessionToken":"$session"}""")
        check(minted.status.value == 200) { "token: ${minted.status} ${minted.bodyAsText()}" }
        return Json.parseToJsonElement(minted.bodyAsText()).jsonObject["token"]!!.jsonPrimitive.content
    }

    private suspend fun <T : Any> await(what: String, seconds: Int, everyMs: Long = 1_000, probe: suspend () -> T?): T {
        val until = System.currentTimeMillis() + seconds * 1_000L
        while (true) {
            probe()?.let { return it }
            // wall-clock: the other side is a relay process with its own clock and sweep; an opt-in run, never in the gate.
            check(System.currentTimeMillis() < until) { "after $seconds s: not yet: $what" }
            delay(everyMs)
        }
    }

    private fun step(what: String) = println("SEGMENT RUN -> $what")

    private suspend fun TestClient.open(): ByteArray? {
        tenshuClient.fileService.defaultFileSystem.root.files
            .select { fields(File.Field.PATH); relations(File.Data) }
            .search<File> { this.path equalTo this@SegmentedContentOnADeployedRelayRun.path }
            .resolve()
        return fileDatabase.readBytes(path)?.get()?.takeIf { it.size == payload.size }
    }

    private fun TestClient.contentId(): String? = sessionContext.database.getData(
        DataId.StringDataId.create(context = sessionContext.context, type = File.ID, keyValue = path),
    )?.let { (sessionContext.resolveProperty(it, propertyRef(File.ContentId.id)) as? TString)?.get() }
}
