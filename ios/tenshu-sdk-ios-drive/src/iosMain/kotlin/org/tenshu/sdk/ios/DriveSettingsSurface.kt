package org.tenshu.sdk.ios

import app.tenshu.ingest.backup.MediaSourceProvider
import app.tenshu.ingest.backup.SyncedFolderController
import app.tenshu.drive.data.NoopSyncRulesPreferences
import app.tenshu.drive.data.OfflinePreferences
import app.tenshu.drive.data.SyncRulesPreferences
import app.tenshu.drive.ui.screens.settings.SyncPreferencesViewModel
import kotlinx.coroutines.flow.StateFlow

/**
 * Wires the Drive **settings** view models for the SwiftUI client (full-parity step B).
 *
 * Sync Preferences (`SyncPreferencesViewModel`) binds cleanly: its only dependencies are the offline +
 * sync-rule preference seams, which have Noop impls on iOS today (the real per-device preference store
 * is `:preference-service` over the proxy — the on-device data path). Toggles update optimistically and
 * persist once a real Control serves prefs.
 *
 * The **Synced Folders** settings screen is deliberately not here: it needs the auto-backup infra
 * (`SyncedFolderController` / `MediaSourceProvider` / `BackupFolderGrants`), which is the iOS-hostile,
 * Phase-4-gated feature (reframe-not-port, proposal §9.4) with no iOS implementation yet.
 */
object DriveSettingsSurface {

    /**
     * Sync Preferences over the INSTALLED preference seams (P5): the real `:preference-service`
     * store once a live runtime installed it, the Noop defaults over the fakes.
     */
    fun syncPreferences(): SyncPreferencesViewModel =
        syncPreferences(
            DriveReadSurface.installedOfflinePreferences(),
            DriveReadSurface.installedSyncRulesPreferences(),
        )

    /** Canonical builder — explicit preference seams (tests inject recording fakes). */
    fun syncPreferences(
        offlinePreferences: OfflinePreferences,
        syncRulesPreferences: SyncRulesPreferences,
    ): SyncPreferencesViewModel = SyncPreferencesViewModel(offlinePreferences, syncRulesPreferences)

    /**
     * *Search inside documents* (`drive-content-search.md` §22), or `null` when Settings offers no
     * such row: before the route-1 runtime is installed, and over the fakes. ⚠ A new binding per
     * call, which the screen closes when it goes ([DriveDocumentSearchBinding.close]).
     *
     * ⚠⚠ The count is read BEFORE the factory, and [DriveReadSurface.installDocumentSearch] writes
     * them the other way round: an install between the two reads leaves a binding of an earlier
     * install over the later graph, which builds once more than it had to. Read the other way round
     * it would be the later install's count over the graph that was stopped, and never built again.
     */
    fun documentSearch(): DriveDocumentSearchBinding? {
        val install = DriveReadSurface.documentSearchInstalls.value
        return DriveReadSurface.installedDocumentSettings()?.invoke()?.also { it.install = install }
    }

    /**
     * Counts every change of what *Search inside documents* is built over. A screen whose binding's
     * [DriveDocumentSearchBinding.install] differs holds a stopped graph's client, and builds again.
     */
    val documentSearchInstalls: StateFlow<Int> get() = DriveReadSurface.documentSearchInstalls

    /** Whether Settings shows the *Search inside documents* row; builds nothing. */
    fun documentSearchOffered(): Boolean = DriveReadSurface.installedDocumentSettings() != null
}
