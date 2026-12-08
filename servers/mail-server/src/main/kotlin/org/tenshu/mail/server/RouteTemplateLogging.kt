package org.tenshu.mail.server

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.calllogging.processingTimeMillis
import io.ktor.server.request.httpMethod
import io.ktor.server.routing.RoutingRoot
import io.ktor.server.routing.path
import io.ktor.util.AttributeKey

/**
 * The **route template** a call matched (`/mail/{address}`), recorded so that every log line
 * about a request can name the route without naming the request.
 *
 * ⚠⚠ **Never log `request.path()` or `request.uri` here** (`docs/how-to/server-logging.md`). A
 * mailbox address travels in a path segment and is a capability: whoever knows one can read and
 * delete the mail queued at it. Same rule, and same code, as the relay's `RouteTemplateLogging`.
 *
 * A call routing never resolved reads as [UNMATCHED_ROUTE] — never as its raw path, which is
 * attacker-chosen text.
 */
internal val RouteTemplateKey: AttributeKey<String> = AttributeKey("tenshu.mail.routeTemplate")

/** What a log line names when routing matched nothing. Fixed text, never the request's path. */
internal const val UNMATCHED_ROUTE = "<unmatched>"

/**
 * Record the matched route's template on every routed call. Install it before the server takes
 * traffic. The template is read off the resolved [io.ktor.server.routing.RoutingNode] via Ktor's
 * own `Route.path`, which renders only path selectors, so `rateLimit { }` and method selectors
 * never appear in it.
 *
 * ⚠ `RoutingCall.attributes` is the engine call's attribute map, so the value is visible to
 * `CallLogging` and `StatusPages`, which see the outer call rather than the routing one.
 */
internal fun Application.recordRouteTemplates() {
    monitor.subscribe(RoutingRoot.RoutingCallStarted) { call ->
        call.attributes.put(RouteTemplateKey, call.route.path.ifEmpty { "/" })
    }
}

/** The template this call matched, or [UNMATCHED_ROUTE]. Safe to put in any log line. */
internal fun ApplicationCall.routeTemplate(): String =
    attributes.getOrNull(RouteTemplateKey) ?: UNMATCHED_ROUTE

/**
 * The one-line-per-request call log: `200 OK: GET /mail/{address} in 12ms`.
 *
 * Same fields as Ktor's default format (status, method, route, duration) with the concrete path
 * replaced by [routeTemplate]. Still no query string, client IP or header — keep it that way.
 */
internal fun formatCallLogLine(call: ApplicationCall): String {
    val status = call.response.status()?.let(HttpStatusCode::toString) ?: "Unhandled"
    return "$status: ${call.request.httpMethod.value} ${call.routeTemplate()} in ${call.processingTimeMillis()}ms"
}
