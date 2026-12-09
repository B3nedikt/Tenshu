package org.tenshu.sdk.ios

import app.tenshu.drive.ui.screens.preview.FilePreviewSupport
import app.tenshu.drive.ui.screens.preview.FilePreviewUiState
import app.tenshu.drive.ui.screens.preview.FilePreviewViewModel
import app.tenshu.drive.ui.screens.preview.FileRole
import app.tenshu.drive.ui.screens.preview.FileSource

/**
 * The one file viewer for SwiftUI (`drive-content-preview.md` §2.1): the same [FilePreviewViewModel] as Android and
 * desktop, for a personal file and a shared one alike. The source decides how the bytes load and which actions the
 * Swift screen offers ([isMember]).
 *
 * ⚠ SwiftUI has no `ViewModelStore`: the host must call [FilePreviewViewModel.release] when the screen goes away,
 * or the private copy stays on disk until the store's sweep.
 */
object DriveFileViewerSurface {

    /** A file in this account's own Drive: its owner's viewer. */
    fun personalFile(path: String): FilePreviewViewModel = viewer(FileSource.Personal(path))

    /** A file in a shared folder this device is a member of: read-only, and it closes when access ends. */
    fun sharedFile(realmId: String, fileId: String, name: String): FilePreviewViewModel =
        viewer(FileSource.Shared(realmId, fileId, name))

    private fun viewer(source: FileSource): FilePreviewViewModel = FilePreviewViewModel(
        source = source,
        filesRepository = DriveReadSurface.installedRepository(),
        // AVPlayer plays from the range stream through `StreamingVideoLoader`, and ImageIO draws every image kind.
        support = FilePreviewSupport(streamVideo = true),
        endedShares = DriveShareSurface.endedSharesMonitor.ended,
        isEndedNow = DriveShareSurface.endedSharesMonitor::isEndedNow,
    )

    /** Save a copy and the read-only actions, rather than the owner's. */
    fun isMember(state: FilePreviewUiState): Boolean = state.role == FileRole.MEMBER

    /** Whether this file's folder ended, so the host closes the screen. */
    fun accessEnded(state: FilePreviewUiState): Boolean = state.accessEnded

    /** `"image" | "pdf" | "video" | "text" | "other"`, the viewer to build. */
    fun kind(state: FilePreviewUiState): String = state.kind.name.lowercase()

    /** `"loading" | "ready" | "unavailable"`. */
    fun phase(state: FilePreviewUiState): String = state.phase.name.lowercase()

    /** `"saved" | "save_failed" | "open_failed"`, or null when there is nothing to report. */
    fun result(state: FilePreviewUiState): String? = state.result?.name?.lowercase()

    fun isBusy(state: FilePreviewUiState): Boolean = state.action != null

    /** Why a personal file could not load, as copy; `null` for a shared one, which has a sentence of its own. */
    fun unavailableMessage(state: FilePreviewUiState): String? =
        state.error?.let { ErrorCopySurface.labelForKey(it) }

    /** The video stream as the session `StreamingVideoLoader` drives. */
    fun videoSession(state: FilePreviewUiState): IosContentStreamSession? =
        state.videoStream?.let { IosContentStreamSession(it) }

    /** Swift cannot pass a Kotlin `Boolean?` directly. */
    fun saved(viewModel: FilePreviewViewModel) = viewModel.onSaveFinished(true)

    fun saveFailed(viewModel: FilePreviewViewModel) = viewModel.onSaveFinished(false)

    fun saveCancelled(viewModel: FilePreviewViewModel) = viewModel.onSaveFinished(null)
}
