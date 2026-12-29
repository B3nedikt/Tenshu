package org.tenshu.mail.server

import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.request.httpMethod
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingPipelineCall
import io.ktor.server.routing.path

/**
 * How many request-body bytes each route will read (threat model, surface #21).
 *
 * Ktor reads a whole JSON body into memory before a handler sees it, and neither Ktor nor Netty has a limit of its own.
 * `/registry/closure` and the two acks take one from anybody, and every other route before its fields are checked. The
 * proxy in front has a cap too, but one for every route, sized for the largest.
 *
 * ⚠⚠ **Small by default, large by name**, as on the relay (`org.tenshu.sync.relay.RequestBodyLimits`): a route added later
 * gets [DEFAULT_BYTES] without anyone remembering this file, and answers `413` in its first test if that is too small.
 *
 * ⚠ Keyed on the route TEMPLATE, never the request path, which holds a mailbox address (`RouteTemplateLogging`).
 */
internal object RequestBodyLimits {

    private const val KIB = 1024L
    private const val MIB = 1024L * KIB

    /** Every route not named below: an inbox commit's 16 KiB header as base64 is the largest of them. */
    const val DEFAULT_BYTES: Long = 64 * KIB

    /** A sealed message, 64 KiB at most and so ~88 KiB as base64. Above that the route names its own cap. */
    const val MESSAGE_BYTES: Long = 256 * KIB

    /** One staged chunk (`MAX_INBOX_CHUNK_BYTES`, 1 MiB + 1 KiB), which the route bounds itself. */
    const val CHUNK_BYTES: Long = 2 * MIB

    /** A batch commit: 100 items of a 16 KiB header each, ~2.3 MiB as base64 in JSON. */
    const val BATCH_BYTES: Long = 3 * MIB

    /** `"METHOD template"` → limit, for the routes that carry more than [DEFAULT_BYTES]. */
    val LARGE_ROUTES: Map<String, Long> = mapOf(
        "POST /mail/{address}" to MESSAGE_BYTES,
        "PUT /inbox/{inboxId}/stage/{stageId}/{index}" to CHUNK_BYTES,
        "POST /inbox/batch" to BATCH_BYTES,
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
