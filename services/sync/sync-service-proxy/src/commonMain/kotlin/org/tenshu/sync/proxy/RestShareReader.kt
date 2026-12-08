package org.tenshu.sync.proxy

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.tenshu.sync.common.ShareRead
import org.tenshu.sync.common.ShareReader

/**
 * [ShareReader] over the relay's two anonymous share routes. The recipient-side sibling of
 * [RestShareRelayClient].
 *
 * ⚠ Sends **no** credential, on purpose: these reads are anonymous by design, and attaching the
 * device JWT would tell the relay which device opened which share.
 */
class RestShareReader(
    baseUrl: String,
    private val httpClient: HttpClient,
) : ShareReader {
    private val baseUrl: String = baseUrl.trimEnd('/')

    @OptIn(ExperimentalEncodingApi::class)
    override suspend fun descriptor(shareId: String): ShareRead<ShareReader.Descriptor> = read {
        val response = httpClient.get("$baseUrl/share/$shareId")
        if (response.status == HttpStatusCode.Gone) return@read ShareRead.Gone
        if (!response.status.isSuccess()) return@read ShareRead.Failed
        val text = response.bodyAsText()
        // A reply that is not a descriptor is this share's failure, not the relay being away.
        try {
            val dto = json.decodeFromString(DescriptorDto.serializer(), text)
            val sealed = Base64.UrlSafe.decode(dto.sealedMeta + "=".repeat((4 - dto.sealedMeta.length % 4) % 4))
            ShareRead.Ok(ShareReader.Descriptor(sealedMeta = sealed, chunkCount = dto.chunkCount))
        } catch (e: IllegalArgumentException) {
            // `SerializationException` is one, and so is a bad base64 string.
            ShareRead.Failed
        }
    }

    override suspend fun chunk(shareId: String, chunkIndex: Int): ShareRead<ByteArray> = read {
        val response = httpClient.get("$baseUrl/share/$shareId/chunk/$chunkIndex")
        if (response.status == HttpStatusCode.Gone) return@read ShareRead.Gone
        if (!response.status.isSuccess()) return@read ShareRead.Failed
        ShareRead.Ok(response.bodyAsBytes())
    }

    /** A transport failure is [ShareRead.Unreachable], never a throw. */
    private suspend fun <T> read(block: suspend () -> ShareRead<T>): ShareRead<T> = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        ShareRead.Unreachable
    }

    /** The relay's `GET /share/{shareId}` body; only what a reader uses. */
    @Serializable
    private class DescriptorDto(val sealedMeta: String = "", val chunkCount: Int)

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
    }
}
