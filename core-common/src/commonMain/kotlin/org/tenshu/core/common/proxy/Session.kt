package org.tenshu.core.common.proxy

/**
 * One app's session with the proxy, as a stable handle (`core-session-proxy-context.md` SC-D1).
 *
 * Created once per session by [ClientRegistry] and shared by every per-request context of that
 * session ([ExecutionContext.withEvaluationScope] passes it on, as it does the stream registry), so
 * it is the key for anything kept per session. ⚠⚠ Never key such state on the [ExecutionContext]:
 * an operation runs on a per-request context, a new object per request, so a map keyed by it holds
 * one entry per request.
 *
 * Identity is the object, not [clientId]: a re-bind under the same id mints a new session, and
 * so a new handle.
 *
 * Who has one: every session [ClientRegistry] mints, the system session included (it is a session until the
 * design doc's SC3 deletes it). The proxy caller ([ProxyContext.caller]) has none, because it
 * runs for no app. A context built outside a registry has one only when it was given a client id.
 */
class Session(
    /** The attested identity this session belongs to; see [ExecutionContext.clientId]. */
    val clientId: String,
) {
    override fun toString(): String = "Session($clientId)"
}
