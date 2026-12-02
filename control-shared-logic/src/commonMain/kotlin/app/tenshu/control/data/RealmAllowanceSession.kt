package app.tenshu.control.data

/**
 * The commerce session a shared realm's allowance request uses: this process's own [PublisherClient] session first,
 * then [bridgedSession], the one a co-resident first-party app publishes (iOS route 1, `CommerceSessionBridge`).
 *
 * ⚠ The order matters: a process signed in on its own never takes a bridged session, so the bridge can only fill the
 * gap in an app that has no sign-in surface (Drive on iOS), never replace a live session.
 */
fun realmAllowanceSessionToken(
    ownSession: () -> String?,
    bridgedSession: () -> String?,
): () -> String? = {
    ownSession()?.takeIf { it.isNotBlank() } ?: bridgedSession()?.takeIf { it.isNotBlank() }
}

/**
 * Who writes and who reads the bridged commerce session on iOS route 1 (`CommerceSessionBridge`), decided once per
 * process by [publishesSession], which only Control's own module sets.
 *
 * - **Control** ([publishesSession] true) is the only writer: every session change, and its state at start, null
 *   included, so a stale bridged token from a session that ended while nothing was listening is cleared. It never
 *   reads the bridge.
 * - **Every co-resident first-party app** never writes (its own client is never signed in, and a write from it could
 *   only clear Control's) and reads the bridge as the fallback for the realm allowance only.
 */
class CommerceSessionWiring(
    private val publishesSession: Boolean,
    private val publish: (String?) -> Unit,
    readBridged: () -> String?,
) {
    /** Hand to `CommercePublisherClient(onSessionChanged = …)`. */
    val onSessionChanged: (String?) -> Unit = { token -> if (publishesSession) publish(token) }

    /** Call once the process's client has loaded its stored session, with that session (or null). */
    fun afterStart(ownSession: String?) {
        if (publishesSession) publish(ownSession?.takeIf { it.isNotBlank() })
    }

    /** The bridged-session reader for [realmAllowanceSessionToken]: none in Control, the bridge everywhere else. */
    val bridgedSession: () -> String? = if (publishesSession) { { null } } else readBridged
}
