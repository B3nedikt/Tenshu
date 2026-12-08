package app.tenshu.timeline.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import org.tenshu.storage.common.RealmStorageState
import org.tenshu.storage.common.evaluateRealmStorage
import org.koin.compose.koinInject
import org.tenshu.core.common.TenshuClient
import org.tenshu.storage.client.status
import org.tenshu.storage.client.storageService

/**
 * The realm's storage state, hoisted so the **shell** can see it (`ADR 0025`).
 *
 * ⚠⚠ Load-bearing, not a refactor for tidiness. `AdaptiveNavScaffold` passes
 * `contentWindowInsets = 0`, so whichever banner is the shell's top element must carry the
 * status-bar inset — and the shell cannot apply it without knowing whether a banner will render at
 * all. While this state lived inside the host, the storage banner drew UNDER the clock and battery
 * icons, which is what a device pass found. Mirrors `:contacts-shared-ui`, which already had it.
 */
@Composable
fun rememberRealmStorageState(client: TenshuClient = koinInject()): RealmStorageState {
    val status by remember(client) { client.storageService.status() }.collectAsState(null)
    return evaluateRealmStorage(
        hasStorage = status?.hasStorage?.get(),
        usedBytes = status?.usedBytes?.get() ?: 0L,
        limitBytes = status?.limitBytes?.get() ?: 0L,
    )
}
