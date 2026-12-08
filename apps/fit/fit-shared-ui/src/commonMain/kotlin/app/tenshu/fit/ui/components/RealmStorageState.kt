package app.tenshu.fit.ui.components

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
 * The realm's storage state, hoisted so the **shell** can see it.
 *
 * ⚠⚠ Separate from `:ui-core`'s `RealmStorageStrip` for one measured reason. Fit's shell applies
 * `windowInsetsPadding(statusBars)` *only while a banner is showing* — the banner is the one thing
 * above the screens, so it owns the inset instead of the top bar. When the first device build
 * rendered this banner while `controlReachable` was true, the shell did not know a banner was up
 * and the strip drew **underneath the status bar**, with the clock sitting on top of the text.
 * Whether a banner will render has to be answerable *before* laying out, which a composable that
 * decides internally and returns early cannot do.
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
