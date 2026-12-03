package app.tenshu.control.di

import org.tenshu.core.common.proxy.ClientRegistry
import org.tenshu.core.common.proxy.ExecutionContext

/**
 * The three parts of a host's session initialisation (`sync-runtime-process-owner.md` §2 and its
 * "P1 as built" section, which holds the per-call classification).
 *
 * Every statement of a host's `platformProxyInitialization` sits inside exactly one of the three
 * blocks below. The blocks are interleaved in the host files, in the order the statements have
 * always run, because that order carries meaning the parts do not: observers fire in registration
 * order, and a launch placed before `initSyncService` races it differently from one placed after.
 *
 * - [perContext]: what any context that saves or ingests needs. Runs on every context.
 * - [perClient]: what only an app's session needs. Never runs on the proxy's own system session
 *   (`ClientRegistry.systemContext`).
 * - [perProcess]: what must exist once per process. Runs on the context that owns the process's
 *   work ([ExecutionContext.ownsProcessWork]): the system session alone on a host that mints one,
 *   and every session on a host that does not. ⚠ On the second kind of host nothing outlives the
 *   sessions, so each one installs its own copy and overwrites the holders.
 *
 * ⚠⚠ A call in the wrong part fails silently: an observer missing from the context that ingests
 * leaves rows in the store that nothing derives from. `SessionInitPartsWiringTest` pins every
 * statement's part in all three host files and fails on one that sits outside the blocks.
 */
class SessionInitParts(
    clientId: String?,
    /** Whether the host's `ClientRegistry` mints a system session (`mintSystemSession`). */
    hostMintsSystemSession: Boolean = false,
) {

    /** Whether this context is the proxy's own session, which belongs to no app. */
    val isSystemSession: Boolean = clientId == ClientRegistry.SYSTEM_CLIENT_ID

    /**
     * Whether [perProcess] runs here. A host reads it where one argument of a per-context call
     * belongs to the process (a holder that call fills): pass it only when this is `true`.
     */
    val runsProcessPart: Boolean = !hostMintsSystemSession || isSystemSession

    inline fun <T> perContext(block: () -> T): T = block()

    inline fun perClient(block: () -> Unit) {
        if (!isSystemSession) block()
    }

    inline fun perProcess(block: () -> Unit) {
        if (runsProcessPart) block()
    }
}

/**
 * Koin name of the host's choice to mint a system session, a `Boolean`. A host that binds `true`
 * gets one sync engine on a context that belongs to no app and ends only with the proxy graph;
 * a host that binds nothing keeps one runtime on whichever session initialises first
 * (`sync-runtime-process-owner.md`).
 */
const val MINT_SYSTEM_SESSION = "mintSystemSession"

/**
 * Koin name of the host's step for a wait on the system session's mint, a `() -> Unit`
 * (`ClientRegistry.systemMintWait`). A host binds it when the thread inside the system
 * initialisation can be stopped by something only a waiting thread can lift: Control on iOS,
 * for the shared store's gate. A host that binds nothing has waiters block.
 */
const val SYSTEM_MINT_WAIT = "systemMintWait"

/** The parts this context's initialisation runs. A host obtains them here and nowhere else. */
fun ExecutionContext.sessionInitParts(): SessionInitParts =
    SessionInitParts(clientId, hostMintsSystemSession)
