package app.tenshu.control.android.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.tenshu.contact.CompleteContactHandshake
import org.tenshu.contact.TenshuIdentity
import org.tenshu.contact.client.contactService
import org.tenshu.contact.completeContactHandshake
import org.tenshu.contact.createContactInvite
import org.tenshu.contact.fingerprint
import org.tenshu.contact.grantSeed
import org.tenshu.contact.ContactInvite
import org.tenshu.contact.awaitInviteAck
import org.tenshu.contact.listPendingRedemptions
import org.tenshu.contact.claimedFingerprint
import org.tenshu.contact.inviteId
import org.tenshu.contact.status
import org.tenshu.contact.personId
import org.tenshu.contact.redeemContactInvite
import org.tenshu.core.TBoolean
import org.tenshu.core.TByteArray
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.collection.list.fields
import org.tenshu.core.collection.list.getAll
import org.tenshu.core.collection.list.select
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.util.sha256
import org.tenshu.core.common.util.toHexLower
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.shared.SharedFileRow
import org.tenshu.core.file.system.createFolder
import org.tenshu.core.file.system.deleteFile
import org.tenshu.core.file.system.listSharedFolder
import org.tenshu.core.file.system.mountSharedRealm
import org.tenshu.core.file.system.moveFile
import org.tenshu.core.file.system.readSharedFile
import org.tenshu.core.file.system.replaceFile
import org.tenshu.core.file.system.shareFolderIntoRealm
import org.tenshu.core.file.system.uploadFile
import org.tenshu.core.common.TenshuClient
import org.tenshu.file.client.fileService
import org.tenshu.identity.client.identityService
import org.tenshu.identity.getSharedRealmMemberships
import org.tenshu.sync.acceptSharedRealmGrant
import org.tenshu.sync.client.syncService
import org.tenshu.sync.createSharedRealm
import org.tenshu.sync.grantSharedRealmMembership
import org.tenshu.sync.pollPendingGrants
import org.tenshu.sync.proxy.RealmRegistryHolder

/**
 * ⚠⚠ **Debug builds only** (`src/debug/`), like [MaintenancePassReceiver]: it cannot exist in a release APK.
 *
 * Drives a two-account live-folder pass (`shared-realm-lifecycle.md` SL-5) on emulators from the shell. Every step is
 * one of the operations Drive calls over IPC, run on Control's in-process client, so the share, the personal file
 * changes and the member's reads go through the same proxy code as the apps; only the taps are skipped.
 *
 * ```
 * adb shell am broadcast -n app.tenshu.control.android/.debug.LiveFolderDeviceReceiver \
 *     -a app.tenshu.control.debug.LIVE_FOLDER --es op put --es path /trip/inner/a.txt --es text hello
 * adb logcat -s System.out | grep LiveFolder
 * ```
 *
 * Ops: `mkdir path`, `put path text`, `replace path text`, `move path target`, `delete path`, `share path`,
 * `invite`, `redeem link`, `complete`, `grant realm`, `accept`, `tree`, `state realm`.
 */
class LiveFolderDeviceReceiver : BroadcastReceiver(), KoinComponent {

    private val client: TenshuClient by inject()
    private val registryHolder: RealmRegistryHolder by inject()

    override fun onReceive(context: Context, intent: Intent) {
        val op = intent.getStringExtra("op").orEmpty()
        val path = intent.getStringExtra("path").orEmpty()
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                log("$op ${run(op, path, intent)}")
            } catch (e: Exception) {
                log("$op failed: $e")
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun run(op: String, path: String, intent: Intent): String {
        val fs = client.fileService.defaultFileSystem
        val parent = path.substringBeforeLast('/').ifEmpty { "/" }
        val name = path.substringAfterLast('/')
        return when (op) {
            "mkdir" -> fs.createFolder(path).toString()
            "put" -> fs.uploadFile(parent, name, intent.getStringExtra("text").orEmpty().encodeToByteArray()).toString()
            "replace" -> fs.replaceFile(parent, name, intent.getStringExtra("text").orEmpty().encodeToByteArray()).toString()
            "move" -> fs.moveFile(path, intent.getStringExtra("target").orEmpty()).toString()
            "delete" -> fs.deleteFile(path).toString()
            "share" -> {
                val realmId = ((client.syncService.createSharedRealm() as TResult.Success).value as TString).get()
                val shared = fs.shareFolderIntoRealm(path, realmId)
                val mounted = fs.mountSharedRealm(sharedRealmId = realmId, parentPath = parent, name = name)
                "realm=$realmId share=$shared mount=$mounted"
            }
            "invite" -> "link=" + ((client.contactService.createContactInvite() as TResult.Success).value as TString).get()
            "redeem" -> client.contactService.redeemContactInvite(intent.getStringExtra("link").orEmpty(), selfAssertedName = "Member").toString()
            "complete" -> {
                val redeemed = client.contactService.contactInvites
                    .select { fields(ContactInvite.Field.INVITE_ID, ContactInvite.Field.STATUS, ContactInvite.Field.CLAIMED_FINGERPRINT) }
                    .getAll().let { (it as TResult.Success).value?.toList().orEmpty() }
                    .filter { it.status.get() == ContactInvite.Status.REDEEMED }
                redeemed.map { invite ->
                    client.contactService.completeContactHandshake(
                        inviteId = invite.inviteId.get(),
                        decision = CompleteContactHandshake.Decision.ACCEPT,
                        shownFingerprint = invite.claimedFingerprint.get(),
                        newPersonName = "Member",
                        selfAssertedName = "Owner",
                        sasConfirmed = true,
                    ).toString()
                }.joinToString().ifEmpty { "nothing redeemed yet" }
            }
            "ack" -> {
                val waiting = (client.contactService.listPendingRedemptions() as TResult.Success).value?.toList().orEmpty()
                waiting.map { client.contactService.awaitInviteAck(it.inviteId.get()).await().toString() }
                    .joinToString().ifEmpty { "nothing waiting" }
            }
            "grant" -> {
                val identity = client.contactService.tenshuIdentities
                    .select { fields(TenshuIdentity.Field.PERSON_ID, TenshuIdentity.Field.FINGERPRINT, TenshuIdentity.Field.GRANT_SEED) }
                    .getAll().let { (it as TResult.Success).value?.toList().orEmpty() }
                    .firstOrNull { it.grantSeed.get().isNotEmpty() } ?: return "no grantable contact"
                client.syncService.grantSharedRealmMembership(path, identity.personId.get(), label = "Trip").toString()
            }
            "accept" -> {
                val grants = (client.syncService.pollPendingGrants() as TResult.Success).value?.toList().orEmpty()
                grants.map { client.syncService.acceptSharedRealmGrant(it.grantorFingerprint.get()).toString() }
                    .joinToString().ifEmpty { "no grant waiting" }
            }
            "tree" -> tree()
            "state" -> {
                val registry = registryHolder.realmRegistry
                "paused=${registry?.shareReconciler?.isPaused(path)} passes=${registry?.shareReconciler?.passesRun} " +
                    "reclaim=${registry?.sharedRealmFiles?.reclaimState(path)}"
            }
            else -> "unknown op"
        }
    }

    /** Every shared realm this device holds, as `path fileId sha256-prefix`, walked by the current parent. */
    private suspend fun tree(): String {
        val fs = client.fileService.defaultFileSystem
        val memberships = (client.identityService.getSharedRealmMemberships() as TResult.Success).value?.toList().orEmpty()
        val out = StringBuilder()
        for (membership in memberships) {
            val realmId = membership.sharedRealmId.get()
            out.append("\nrealm $realmId (${membership.role.get()})")
            suspend fun walk(parentId: String, prefix: String) {
                val rows = (fs.listSharedFolder(realmId, parentId) as? TResult.Success)?.value?.toList().orEmpty()
                    .mapNotNull(SharedFileRow::of)
                for (row in rows) {
                    if (row.parentFileId != parentId) continue
                    val p = "$prefix/${row.name}"
                    if (row.isFolder) {
                        out.append("\n  $p/ ${row.fileId}")
                        walk(row.fileId, p)
                    } else {
                        val read = fs.readSharedFile(realmId, row.fileId)
                        val bytes = ((read as? TResult.Success)?.value as? TByteArray)?.get()
                        val digest = bytes?.let { "${it.decodeToString().take(24)} sha=${sha256(it).toHexLower().take(12)}" } ?: "unreadable: $read"
                        out.append("\n  $p ${row.fileId} $digest")
                    }
                }
            }
            walk(SharedFile.ROOT_PARENT, "")
        }
        return out.toString()
    }

    private fun log(line: String) = println("LiveFolder -> $line")
}
