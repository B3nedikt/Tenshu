package org.tenshu.sdk.ios

import app.tenshu.drive.data.ExportStamp
import app.tenshu.drive.export.DeviceExportController
import app.tenshu.drive.export.DeviceExportState
import app.tenshu.drive.export.ExportOutcome
import app.tenshu.drive.export.ExportProgress
import app.tenshu.drive.export.ExportSource
import app.tenshu.drive.export.ExportToDevice
import app.tenshu.drive.export.IosDeviceExports
import app.tenshu.drive.export.asExportSource
import kotlinx.coroutines.flow.StateFlow
import org.tenshu.sync.StreamingContentHandle

/**
 * *Save to device* for the SwiftUI client (`drive-save-to-device.md`): one app-scoped
 * [DeviceExportController] over the staging exporter, which hands its files to the picker the
 * shell installs with [installPresenter].
 *
 * ⚠ The source asks [DriveReadSurface.installedRepository] on every call, never once: the
 * repository is replaced when the real runtime installs, and an export bound to the first one
 * would read the placeholder.
 */
object DriveExportSurface {

    private val exports = IosDeviceExports()

    private val source = object : ExportSource {
        private fun now() = DriveReadSurface.installedRepository().asExportSource()
        override suspend fun filesUnder(folderPath: String): List<String>? = now().filesUnder(folderPath)
        override suspend fun open(path: String): StreamingContentHandle? = now().open(path)
        override suspend fun readWhole(path: String): ByteArray? = now().readWhole(path)
        override suspend fun stamp(path: String): ExportStamp? = now().stamp(path)
    }

    private val controller = DeviceExportController(ExportToDevice(source, exports))

    val state: StateFlow<DeviceExportState?> get() = controller.state

    /** Whether the shell should offer the entry at all. */
    val available: Boolean get() = controller.available

    /**
     * [present] shows the system's export picker for the staged paths and calls `done` once:
     * `true` exported, `false` failed, `null` closed by the user.
     */
    fun installPresenter(present: (paths: List<String>, done: (Boolean?) -> Unit) -> Unit) {
        exports.sweepLeftovers()
        exports.presenter = present
    }

    /** `false`: nothing started, because an export is already running. */
    fun start(path: String, isFolder: Boolean): Boolean = controller.start(path, isFolder)

    fun cancel() = controller.cancel()

    fun dismiss() = controller.dismiss()

    /** The progress of a running export, else `null`. */
    fun running(state: DeviceExportState?): ExportProgress? = (state as? DeviceExportState.Running)?.progress

    /** How an ended export went, else `null`. */
    fun finished(state: DeviceExportState?): ExportOutcome? = (state as? DeviceExportState.Finished)?.outcome
}
