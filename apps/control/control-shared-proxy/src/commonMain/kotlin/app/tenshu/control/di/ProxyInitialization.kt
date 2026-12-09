package app.tenshu.control.di

/**
 * Koin name of a host's process initialisation, an `SessionContext.() -> Unit` that the
 * registry runs on its proxy caller, inside `ClientRegistry`'s `proxyInitialization`
 * (`core-session-proxy-context.md` SC-D6): once per proxy graph, before the first session is built.
 * It holds the host's whole service wiring, the sync engine's build, schedule registrations,
 * holders and the consumers an OS-woken worker reads. Its receiver is the proxy caller, so a
 * holder it fills is filled with a context that ends only with the graph.
 *
 * ⚠⚠ An attempt can fail and be thrown away whole (a store refusal on iOS Control). The hook must
 * not reach a session of its own registry synchronously on its own thread (a final failure), and
 * what it starts on other threads that reaches a session waits until it has returned.
 *
 * The session hook stays under `platformProxyInitialization`: what is left per session is its part
 * in the sync engine and the recorder it reports through.
 */
const val PROXY_PROCESS_INITIALIZATION = "platformProxyProcessInitialization"

/**
 * Koin name of the host's step for a wait on an attempt at the proxy's initialisation, a
 * `() -> Unit` (`ClientRegistry.proxyInitWait`). A host binds it when the thread inside that attempt
 * can be stopped by something only a waiting thread can lift: Control on iOS, for the shared store's
 * gate. A host that binds nothing has waiters block.
 */
const val PROXY_INIT_WAIT = "proxyInitWait"
