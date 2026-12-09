package app.tenshu.drive.android

import android.content.Intent

/** What the launch `Intent` asks Drive to open. */
internal data class LaunchRequest(
    val inviteLink: String?,
    val openSyncedFolders: Boolean,
)

/**
 * ⚠⚠ [isRestored] answers with nothing: a recreated activity is handed the **same** `Intent`, and
 * its request was already acted on. Reading it again reopens *Redeem an invite* or Synced Folders
 * on every rotation, over wherever the user had moved on to.
 *
 * [dataString] keeps the URI fragment, which is the invite link's payload half.
 */
internal fun launchRequest(
    isRestored: Boolean,
    action: String?,
    dataString: String?,
    openSyncedFoldersExtra: Boolean,
): LaunchRequest {
    if (isRestored) return LaunchRequest(inviteLink = null, openSyncedFolders = false)
    return LaunchRequest(
        inviteLink = dataString
            ?.takeIf { action == Intent.ACTION_VIEW }
            ?.takeIf { it.startsWith("tenshu-invite:") || it.startsWith("https://tenshu.app/i") },
        openSyncedFolders = openSyncedFoldersExtra,
    )
}
