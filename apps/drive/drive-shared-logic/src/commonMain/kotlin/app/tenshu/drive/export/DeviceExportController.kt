package app.tenshu.drive.export

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface DeviceExportState {
    data class Running(val progress: ExportProgress) : DeviceExportState
    data class Finished(val outcome: ExportOutcome) : DeviceExportState
}

/**
 * App-scoped owner of a running export. ⚠ Not a ViewModel: the sheet that starts an export closes
 * at once, and a folder takes as long as its download does, so progress and the result have to
 * outlive the surface that asked.
 *
 * ⚠ One export at a time. A second [start] while one runs is refused, never queued.
 */
class DeviceExportController(
    private val export: ExportToDevice,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val _state = MutableStateFlow<DeviceExportState?>(null)
    val state: StateFlow<DeviceExportState?> = _state.asStateFlow()

    private var job: Job? = null

    /** Whether a shell should offer *Save to device* at all. */
    val available: Boolean get() = export.available

    private val _refused = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** A [start] that was refused because an export is running. The shell says so once. */
    val refused: SharedFlow<Unit> = _refused.asSharedFlow()

    /** `false`: nothing started, because one is already running or there is nowhere to save. */
    fun start(items: List<ExportItem>): Boolean {
        if (!available || items.isEmpty()) return false
        if (_state.value is DeviceExportState.Running) {
            _refused.tryEmit(Unit)
            return false
        }
        _state.value = DeviceExportState.Running(ExportProgress(0, 0, ""))
        job = scope.launch {
            var ended: DeviceExportState? = null
            try {
                val outcome = export.export(items) { _state.value = DeviceExportState.Running(it) }
                // ⚠ A declined picker says nothing: the user closed it, they know.
                ended = if (outcome.declined) null else DeviceExportState.Finished(outcome)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // ⚠ This scope has no handler: an escaped exception would end the process, and
                // the user would never learn that files already saved are there.
                ended = DeviceExportState.Finished(ExportOutcome(saved = 0, failed = items.size))
            } finally {
                _state.value = ended
            }
        }
        return true
    }

    fun start(path: String, isFolder: Boolean): Boolean = start(listOf(ExportItem(path, isFolder)))

    /** Stop the running export. Files already saved stay; the one in flight is removed. */
    fun cancel() {
        job?.cancel()
    }

    /** The result was shown. */
    fun dismiss() {
        if (_state.value is DeviceExportState.Finished) _state.value = null
    }
}
