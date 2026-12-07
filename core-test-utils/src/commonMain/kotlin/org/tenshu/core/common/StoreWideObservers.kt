package org.tenshu.core.common

import org.tenshu.core.common.proxy.DataObserver
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.ProxyContext

/**
 * Where copies of an observer matching [matches] are registered, as seen from [contexts]: `"proxy"`
 * once per copy on [proxy]'s store-wide registry, then, for each other proxy some of [contexts] are
 * on, the first such context's client id (`"caller"` for a proxy caller) once per copy on that
 * proxy's registry. Those contexts' saves dispatch that registry and miss [proxy]'s copies.
 *
 * A store-wide observer answers `listOf("proxy")`: one copy, which every save through any of
 * [contexts] reaches once (`core-session-proxy-context.md` §2). A context has no registry of its
 * own, so no save can reach a copy twice through one.
 */
fun storeWideCopiesOf(
    proxy: ProxyContext,
    contexts: List<ExecutionContext>,
    matches: (DataObserver) -> Boolean,
): List<String> {
    val others = mutableListOf<Pair<ProxyContext, ExecutionContext>>()
    for (context in contexts) {
        if (context.proxy !== proxy && others.none { it.first === context.proxy }) others += context.proxy to context
    }
    return proxy.observerRegistry.snapshot().filter(matches).map { "proxy" } +
        others.flatMap { (other, context) ->
            val name = if (context === other.caller) "caller" else context.clientId ?: "?"
            other.observerRegistry.snapshot().filter(matches).map { name }
        }
}
