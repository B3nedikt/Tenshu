package org.tenshu.sync.proxy

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.tenshu.sync.common.ShareRead
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * [RestShareReader] against the relay's two anonymous share routes: what each reply maps to, and
 * that it sends no credential.
 */
class RestShareReaderTest {

    private class Request(val path: String, val authorization: String?)

    private fun reader(
        requests: MutableList<Request> = ArrayList(),
        reply: (path: String) -> Pair<HttpStatusCode, ByteArray>,
    ): RestShareReader {
        val client = HttpClient(
            MockEngine { request ->
                requests += Request(request.url.encodedPath, request.headers[HttpHeaders.Authorization])
                val (status, body) = reply(request.url.encodedPath)
                respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
            },
        )
        // A trailing slash on the configured URL must not produce `//share/…`.
        return RestShareReader("https://relay.example/", client)
    }

    @Test
    fun aDescriptorIsReadFromTheShareRoute_withNoCredential() = runTest {
        val requests = ArrayList<Request>()
        val reader = reader(requests) {
            HttpStatusCode.OK to """{"shareId":"s1","sealedMeta":"AQID","chunkCount":2,"chunkHashes":[],"opensRemaining":null}""".encodeToByteArray()
        }

        val descriptor = assertIs<ShareRead.Ok<*>>(reader.descriptor("s1")).value as org.tenshu.sync.common.ShareReader.Descriptor

        assertContentEquals(byteArrayOf(1, 2, 3), descriptor.sealedMeta)
        assertEquals(2, descriptor.chunkCount)
        assertEquals("/share/s1", requests.single().path)
        // ⚠ Anonymous on purpose: a credential would tell the relay which device opened the share.
        assertNull(requests.single().authorization)
    }

    @Test
    fun aChunkIsReadAsRawBytes() = runTest {
        val requests = ArrayList<Request>()
        val reader = reader(requests) { HttpStatusCode.OK to byteArrayOf(9, 8, 7) }

        val chunk = assertIs<ShareRead.Ok<*>>(reader.chunk("s1", 4)).value as ByteArray

        assertContentEquals(byteArrayOf(9, 8, 7), chunk)
        assertEquals("/share/s1/chunk/4", requests.single().path)
    }

    /**
     * ⚠ An error for one share is [ShareRead.Failed], not [ShareRead.Unreachable]: a caller stops
     * its whole run on the second, and one share that always errors must not starve the rest.
     */
    @Test
    fun goneIsGone_andAnErrorReplyIsThisSharesFailure() = runTest {
        val gone = reader { HttpStatusCode.Gone to ByteArray(0) }
        assertEquals(ShareRead.Gone, gone.descriptor("s1"))
        assertEquals(ShareRead.Gone, gone.chunk("s1", 0))

        for (status in listOf(HttpStatusCode.InternalServerError, HttpStatusCode.NotFound, HttpStatusCode.TooManyRequests)) {
            val failing = reader { status to ByteArray(0) }
            assertEquals(ShareRead.Failed, failing.descriptor("s1"), "$status")
            assertEquals(ShareRead.Failed, failing.chunk("s1", 0), "$status")
        }
    }

    @Test
    fun aMalformedDescriptorIsThisSharesFailure_notAThrow() = runTest {
        for (body in listOf("not json", """{"shareId":"s1"}""", """{"sealedMeta":"!!!","chunkCount":1}""")) {
            val reader = reader { HttpStatusCode.OK to body.encodeToByteArray() }
            assertEquals(ShareRead.Failed, reader.descriptor("s1"), body)
        }
    }

    @Test
    fun noAnswerAtAllIsUnreachable() = runTest {
        val client = HttpClient(MockEngine { throw IllegalStateException("connection refused") })
        val reader = RestShareReader("https://relay.example", client)
        assertEquals(ShareRead.Unreachable, reader.descriptor("s1"))
        assertEquals(ShareRead.Unreachable, reader.chunk("s1", 0))
    }
}
