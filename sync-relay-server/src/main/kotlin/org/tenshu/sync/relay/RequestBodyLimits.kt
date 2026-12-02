package org.tenshu.sync.relay

import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.request.httpMethod
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingPipelineCall
import io.ktor.server.routing.path

/**
 * How many request-body bytes each route will read (threat model T-R-15).
 *
 * Ktor buffers a whole body before a handler sees it, and neither Ktor nor Netty has a limit of its
 * own. This table is therefore the relay's ONLY bound on a request body: the proxy in front has a
 * single cap for every route, sized for the largest. Without it a few unauthenticated requests to
 * any JSON route exhaust the heap of the one relay process, and every realm's sync with it.
 *
 * ⚠⚠ **Small by default, large by name.** Every route gets [DEFAULT_BYTES] unless it is listed in
 * [LARGE_ROUTES], so a route added later is bounded without anyone remembering this file. The
 * failure of forgetting is then loud and safe: the new route answers `413` in its first test.
 * `RequestBodyLimitsTest` fails if an entry here stops naming a real route.
 *
 * ⚠ Keyed on the route TEMPLATE, never the request path, which this module does not read
 * (`RouteTemplateLogging`). That is also why the plugin is installed on the routing root and not
 * on the application: the template exists only once routing has resolved the call.
 */
internal object RequestBodyLimits {

    private const val KIB = 1024L
    private const val MIB = 1024L * KIB

    /**
     * Every route not named below. The largest legitimate body here is an EPC frame
     * (`MAX_RENDEZVOUS_FRAME_BYTES`, 64 KiB, ~88 KiB as base64 in JSON); everything else is keys,
     * signatures and sealed blobs of a few KiB.
     */
    const val DEFAULT_BYTES: Long = 256 * KIB

    /**
     * One content or share chunk. Twice the 8 MiB the routes accept, so their own `413` (which names
     * the cap) still answers a modest overshoot and this only stops what they would never read.
     */
    const val BLOB_BYTES: Long = 16 * MIB

    /** A content description, a reap list or a share descriptor: lists the routes cap by count. */
    const val DESCRIPTOR_BYTES: Long = 4 * MIB

    /**
     * A pushed block or tombstone. These routes authenticate BEFORE reading, so this is not what
     * stands between an anonymous caller and the heap. ⚠ Deliberately generous: no client-side
     * maximum block size is specified anywhere, and a block the relay refuses for size can never
     * sync. Tighten it only with a measured figure.
     */
    const val BLOCK_BYTES: Long = 64 * MIB

    /** `"METHOD template"` → limit, for the routes that carry more than [DEFAULT_BYTES]. */
    val LARGE_ROUTES: Map<String, Long> = mapOf(
        "PUT /sync/content/{ref}" to BLOB_BYTES,
        "PUT /share/{shareId}/chunk/{chunkIndex}" to BLOB_BYTES,
        "POST /sync/content/declare" to DESCRIPTOR_BYTES,
        "POST /sync/content/reap" to DESCRIPTOR_BYTES,
        "POST /share" to DESCRIPTOR_BYTES,
        "POST /sync/push" to BLOCK_BYTES,
        "POST /sync/push-tombstone" to BLOCK_BYTES,
    )

    fun limitFor(method: HttpMethod, routeTemplate: String): Long =
        LARGE_ROUTES["${method.value} $routeTemplate"] ?: DEFAULT_BYTES

    fun limitFor(call: ApplicationCall): Long {
        val template = (call as? RoutingPipelineCall)?.route?.path?.ifEmpty { "/" } ?: call.routeTemplate()
        return limitFor(call.request.httpMethod, template)
    }
}

/**
 * Bound every route under this node per [RequestBodyLimits]. Call it once, on the routing root.
 * A declared `Content-Length` over the limit is refused before a byte is read; a body with no
 * declared length is cut off at the limit while it streams.
 */
internal fun Route.limitRequestBodies() {
    install(RequestBodyLimit) {
        bodyLimit { call -> RequestBodyLimits.limitFor(call) }
    }
}
