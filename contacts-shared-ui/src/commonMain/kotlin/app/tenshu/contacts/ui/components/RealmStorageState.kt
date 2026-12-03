package app.tenshu.contacts.ui.components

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
 * ⚠⚠ Separate from `:ui-core`'s `RealmStorageStrip` because Contacts' shell applies
 * `windowInsetsPadding(statusBars)` only while a banner is up — the banner is then the shell's top
 * element and owns the inset for the whole column. A banner that decides internally whether to
 * render cannot answer that question in time, and the first device build of the Fit twin proved it:
 * the strip drew **underneath the status bar**, with the clock on top of its text.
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
