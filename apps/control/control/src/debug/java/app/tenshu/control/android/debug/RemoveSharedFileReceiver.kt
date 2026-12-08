package app.tenshu.control.android.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.tenshu.sync.proxy.RealmRegistryHolder

/**
 * ⚠⚠ **Debug builds only** (`src/debug/`), like [MaintenancePassReceiver]: it cannot exist in a release APK.
 *
 * Soft-deletes a shared file by name from the folders this account owns (`shared-realm-lifecycle.md` §4.1). SL-4
 * builds the delete and the reclaiming of its bytes, while the only production caller, the live-folder reconciler,
 * is SL-5. Until then this is how a person checks on a device that a delete reaches members and that the bytes
 * leave the relay after its sweep.
 *
 * ⚠ It only writes what the reconciler will write: a row moved to the sentinel parent, owner devices only. The relay
 * still applies its entitlement and member guards.
 *
 * ```
 * adb shell am broadcast -a app.tenshu.control.debug.REMOVE_SHARED_FILE --es name doc.bin \
 *     -n app.tenshu.control.android/app.tenshu.control.android.debug.RemoveSharedFileReceiver
 * adb logcat | grep RemoveSharedFileReceiver
 * ```
 */
class RemoveSharedFileReceiver : BroadcastReceiver(), KoinComponent {

    private val registryHolder: RealmRegistryHolder by inject()

    override fun onReceive(context: Context, intent: Intent) {
        val name = intent.getStringExtra(EXTRA_NAME)
        val files = registryHolder.realmRegistry?.sharedRealmFiles
        if (name.isNullOrBlank() || files == null) {
            println("RemoveSharedFileReceiver -> nothing removed (name=$name, sync running=${files != null})")
            return
        }
        val matches = files.liveFilesNamed(name)
        if (matches.size != 1) {
            println("RemoveSharedFileReceiver -> ${matches.size} live shared files are named '$name'; removing none")
            return
        }
        val (realmId, fileId) = matches.single()
        // ⚠ Off the main thread: the remove asks the realm's relay whether each file can be opened under its current key.
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val written = files.remove(realmId, fileId)
                println(
                    "RemoveSharedFileReceiver -> removed '$name' from realm $realmId ($written row(s)); " +
                        "reclaim state ${files.reclaimState(realmId)}",
                )
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val EXTRA_NAME = "name"
    }
}
