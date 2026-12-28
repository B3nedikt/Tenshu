package app.tenshu.control.ui.screens.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/**
 * Whether Control's home shows the passive "waiting for a Control update" row
 * (`core-schema-fence-relaxation.md` §4.6): some service is held, and the device is not fenced.
 *
 * ⚠ A whole fence outranks a hold: the fence banner already says nothing is arriving, and a
 * second row saying part of it is waiting would contradict it. `null` (not yet evaluated) on
 * either side shows nothing.
 */
class SchemaHoldRowViewModel(
    schemaHold: Flow<List<String>?>,
    schemaFence: Flow<List<String>?>,
) : ViewModel() {

    val visible: StateFlow<Boolean> = combine(schemaHold, schemaFence) { held, fenced ->
        !held.isNullOrEmpty() && fenced.isNullOrEmpty()
    }.stateIn(scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = false)
}
