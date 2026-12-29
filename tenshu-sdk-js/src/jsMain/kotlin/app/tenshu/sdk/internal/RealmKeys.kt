package app.tenshu.sdk.internal

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Waits until this browser can sign and name things for its realm. A browser loads the realm's keys
 * in the background after the page opens, so a call made right away finds none.
 *
 * False when they do not arrive; true at once in a browser that is in no realm, which has none to
 * wait for.
 */
internal suspend fun awaitRealmKeys(waitMillis: Long = KEY_WAIT_MILLIS): Boolean {
    val syncManager = JsRuntime.syncManager
    return withTimeoutOrNull(waitMillis) {
        while (!syncManager.isEnabled() && syncManager.residentOwnerId != null) delay(KEY_POLL_MILLIS)
        true
    } ?: false
}

internal const val KEY_WAIT_MILLIS = 15_000L
private const val KEY_POLL_MILLIS = 50L
