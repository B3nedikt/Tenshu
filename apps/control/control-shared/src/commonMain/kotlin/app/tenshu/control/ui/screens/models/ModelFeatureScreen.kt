package app.tenshu.control.ui.screens.models

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tenshu.control.ui.screens.offlinemaps.SectionHeader
import app.tenshu.ui.chrome.AppListItem
import app.tenshu.ui.chrome.AppTopAppBar
import app.tenshu.ui.layout.appContentWidth
import org.tenshu.inference.InferenceCapability

/**
 * Control → Settings → Models → **one feature** (`inference-service.md` §38): what it does, and
 * which of the user's devices do the work.
 *
 * ⚠⚠ IN-D3's two answers are still two rows in the store (§9.2). This screen shows them as one list
 * of devices: a device's switch is its own answer, and the realm answer is written with the first
 * device switched on and withdrawn by *Turn off everywhere*.
 */
@Composable
fun ModelFeatureScreen(
    viewModel: ModelsViewModel,
    capability: InferenceCapability,
    onOpenFeature: (InferenceCapability) -> Unit,
    onBack: () -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    ModelFeatureScreenContent(
        state = state,
        capability = capability,
        onSetRealmConsent = viewModel::setRealmConsent,
        onTurnOn = viewModel::turnOn,
        onSetDeviceConsent = viewModel::setDeviceConsent,
        onTurnOffOtherDevice = viewModel::turnOffOtherDevice,
        onTurnOffEverywhere = viewModel::turnOffEverywhere,
        onMessageShown = viewModel::consumeMessage,
        onOpenFeature = onOpenFeature,
        onBack = onBack,
    )
}

/** What a confirmation on this screen is about to do. */
private sealed interface PendingOff {
    data object ThisDevice : PendingOff
    data class OtherDevice(val device: OtherDeviceConsent) : PendingOff
    data object Everywhere : PendingOff
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelFeatureScreenContent(
    state: ModelsUiState,
    capability: InferenceCapability,
    onSetRealmConsent: (InferenceCapability, Boolean) -> Unit = { _, _ -> },
    onTurnOn: (InferenceCapability) -> Unit = {},
    onSetDeviceConsent: (InferenceCapability, Boolean) -> Unit = { _, _ -> },
    onTurnOffOtherDevice: (InferenceCapability, String) -> Unit = { _, _ -> },
    onTurnOffEverywhere: (InferenceCapability) -> Unit = {},
    onMessageShown: () -> Unit = {},
    onOpenFeature: (InferenceCapability) -> Unit = {},
    onBack: () -> Unit,
) {
    val readsHere = state.capabilities.readsTextInImagesHere
    val consent = state.consents.firstOrNull { it.capability == capability } ?: CapabilityConsent(capability)
    // ⚠ Where the roster is not this platform's to read, no other device is listed and nothing
    // is offered for one: this device's switch is the whole screen.
    val others = if (state.capabilities.otherDevices) state.otherDevices[capability].orEmpty() else emptyList()

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(state.message) {
        // ⚠ Only this screen's two; the rest are the Models screen's to say.
        val text = when (state.message) {
            ModelsMessage.ConsentNotSaved ->
                "Couldn't save that on this device yet. Try again once it has finished setting up."
            ModelsMessage.OtherDeviceConsentNotSaved -> OTHER_DEVICE_NOT_SAVED
            else -> null
        }
        if (text != null) {
            snackbarHostState.showSnackbar(text)
            onMessageShown()
        }
    }

    var pending by remember { mutableStateOf<PendingOff?>(null) }
    val turnOff: (PendingOff) -> Unit = { what ->
        when (what) {
            PendingOff.ThisDevice -> onSetDeviceConsent(capability, false)
            is PendingOff.OtherDevice -> onTurnOffOtherDevice(capability, what.device.deviceId)
            PendingOff.Everywhere -> onTurnOffEverywhere(capability)
        }
    }
    pending?.let { what ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(turnOffTitle(capability, what.deviceName())) },
            text = { Text(turnOffText(capability, everywhere = what is PendingOff.Everywhere, readsHere)) },
            confirmButton = {
                TextButton(onClick = { pending = null; turnOff(what) }) { Text("Turn off") }
            },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("Keep on") } },
        )
    }
    // ⚠⚠ A switch that also turns on its prerequisite here asks first, naming it and its cost
    // (`drive-content-search.md` §26.6): the yes writes both.
    var askingOn by remember { mutableStateOf<InferenceCapability?>(null) }
    askingOn?.let { prerequisite ->
        AlertDialog(
            onDismissRequest = { askingOn = null },
            title = { Text("Turn on \"${consentHeadline(capability)}\"?") },
            text = { Text(alsoTurnsOnText(prerequisite, readsHere)) },
            confirmButton = { TextButton(onClick = { askingOn = null; onTurnOn(capability) }) { Text("Turn on") } },
            dismissButton = { TextButton(onClick = { askingOn = null }) { Text("Cancel") } },
        )
    }
    // ⚠ A feature with a prerequisite is always switched on through [onTurnOn], which orders the
    // writes and ignores a second press while the first is written.
    val turnOn = {
        val prerequisite = state.alsoTurnsOn(capability)
        when {
            prerequisite != null -> askingOn = prerequisite
            featurePrerequisite(capability) != null -> onTurnOn(capability)
            else -> onSetRealmConsent(capability, true)
        }
    }
    // ⚠⚠ Asked first wherever switching off deletes (§38.2), and always for every device at once.
    val askOrTurnOff: (PendingOff) -> Unit = { what ->
        if (what is PendingOff.Everywhere || turnOffDeletes(capability)) pending = what else turnOff(what)
    }

    Scaffold(
        topBar = { AppTopAppBar(title = consentHeadline(capability), onBack = onBack) },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            LazyColumn(Modifier.appContentWidth().fillMaxHeight()) {
                item(key = FeatureScreenItem.Description) {
                    Text(
                        featureDescription(capability, readsHere),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
                item(key = FeatureScreenItem.DevicesHeader) { SectionHeader("Devices") }
                item(key = FeatureScreenItem.ThisDevice) {
                    // ⚠ `device`, not `realm && device`: a yes still stored under a realm no shows
                    // as on, so it can be seen and switched off (`thisDeviceSupportingText`).
                    val toggle = {
                        // ⚠ Nothing acts on the seed before the answers were read.
                        if (!state.consentsRead) Unit
                        else if (consent.device) askOrTurnOff(PendingOff.ThisDevice) else turnOn()
                    }
                    AppListItem(
                        headline = "This device",
                        supportingText = thisDeviceSupportingText(consent, readsHere, documentsHere(state)),
                        leadingContent = { Icon(Icons.Default.PhoneAndroid, contentDescription = null) },
                        // ⚠ Not pressable before the answers were read: the seed is no answer.
                        trailingContent = { Switch(checked = consent.device, onCheckedChange = { toggle() }, enabled = state.consentsRead) },
                        onClick = toggle,
                    )
                }
                items(others, key = { it.deviceId }) { other ->
                    AppListItem(
                        headline = other.name.ifBlank { "Unnamed device" },
                        supportingText = otherDeviceSupportingText(consent.realm, other),
                        leadingContent = { Icon(Icons.Default.Devices, contentDescription = null) },
                        trailingContent = {
                            // ⚠⚠ Off only from here, so an off switch is disabled rather than a
                            // switch that springs back (§38.2).
                            // ⚠⚠ And not over a roster that is not known now: nothing is written
                            // after a read that failed.
                            Switch(
                                checked = other.allowed,
                                enabled = state.consentsRead && other.allowed && state.otherDevicesKnown,
                                onCheckedChange = { askOrTurnOff(PendingOff.OtherDevice(other)) },
                            )
                        },
                        onClick = if (other.allowed && state.otherDevicesKnown) {
                            { askOrTurnOff(PendingOff.OtherDevice(other)) }
                        } else {
                            null
                        },
                    )
                }
                if (state.capabilities.otherDevices && canTurnOffEverywhere(consent, others)) {
                    item(key = FeatureScreenItem.Divider) { HorizontalDivider() }
                    item(key = FeatureScreenItem.Everywhere) {
                        Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)) {
                            TextButton(
                                onClick = { askOrTurnOff(PendingOff.Everywhere) },
                                // ⚠⚠ Not before the device list has loaded: it would reach none of them.
                                enabled = state.consentsRead && state.otherDevicesKnown,
                                colors = ButtonDefaults.textButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error,
                                ),
                            ) {
                                Text(turnOffEverywhereLabel(capability))
                            }
                        }
                    }
                }
                // CS5-D22: *Read text in scans and images* is part of searching inside documents (it
                // reads into the same index), so it is opened from here, not listed beside it.
                // ⚠⚠ Shown while either feature holds any yes: a live consent stays reachable.
                val nested = nestedFeature(capability, state)
                if (nested != null) {
                    item(key = FeatureScreenItem.NestedHeader) { SectionHeader("Scans and images") }
                    item(key = FeatureScreenItem.Nested) {
                        AppListItem(
                            headline = consentHeadline(nested.capability),
                            supportingText = featureSummary(nested, others(state, nested.capability)),
                            leadingContent = { Icon(consentIcon(nested.capability), contentDescription = null) },
                            trailingContent = {
                                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
                            },
                            onClick = { onOpenFeature(nested.capability) },
                        )
                    }
                }
            }
        }
    }
}

/** ⚠ An enum, for `ModelsScreenItem`'s reason: device rows are keyed by ids this screen does not control. */
private enum class FeatureScreenItem { Description, DevicesHeader, ThisDevice, Divider, Everywhere, NestedHeader, Nested }

/** Whether this device indexes documents: the scans it may read or find go into that index. */
private fun documentsHere(state: ModelsUiState): Boolean =
    state.consents.any { it.capability == InferenceCapability.TEXT_IN_DOCUMENTS && it.realm && it.device }

/** The other devices' answers [featureSummary] counts: none where this platform cannot list them. */
private fun others(state: ModelsUiState, capability: InferenceCapability): List<OtherDeviceConsent> =
    if (state.capabilities.otherDevices) state.otherDevices[capability].orEmpty() else emptyList()

/**
 * The feature drawn inside [capability]'s screen, or `null` (`drive-content-search.md` CS5-D22):
 * `TEXT_IN_IMAGES` inside `TEXT_IN_DOCUMENTS`, where this build offers it.
 *
 * ⚠⚠ While either holds any yes, here or on another device. Under a documents switch that is off
 * everywhere it would do nothing, but a scans yes that is still stored must stay reachable, or it
 * could never be withdrawn.
 */
internal fun nestedFeature(capability: InferenceCapability, state: ModelsUiState): CapabilityConsent? {
    if (capability != InferenceCapability.TEXT_IN_DOCUMENTS) return null
    val images = InferenceCapability.TEXT_IN_IMAGES
    if (images !in state.capabilities.features) return null
    val documents = state.consents.firstOrNull { it.capability == capability } ?: CapabilityConsent(capability)
    val scans = state.consents.firstOrNull { it.capability == images } ?: CapabilityConsent(images)
    val anyYes = { consent: CapabilityConsent ->
        consent.realm || consent.device || others(state, consent.capability).any { it.allowed }
    }
    return scans.takeIf { anyYes(documents) || anyYes(scans) }
}

private fun PendingOff.deviceName(): String? = when (this) {
    PendingOff.ThisDevice -> "this device"
    is PendingOff.OtherDevice -> device.name.ifBlank { "that device" }
    PendingOff.Everywhere -> null
}

/**
 * Whether there is anything for *Turn off everywhere* to turn off. ⚠ Any stored yes counts, including
 * one under a realm no — clearing those is the only way to stop them resuming.
 */
internal fun canTurnOffEverywhere(consent: CapabilityConsent, others: List<OtherDeviceConsent>): Boolean =
    consent.realm || consent.device || others.any { it.allowed }

/**
 * ⚠⚠ Faces and pets: an explicit no deletes that device's face — or pet — data, and that cannot be
 * taken back. Each deletes only its own (`photos-pets.md` §4).
 */
internal fun turnOffDeletes(capability: InferenceCapability): Boolean =
    capability == InferenceCapability.FACE_CLUSTERING || capability == InferenceCapability.PET_RECOGNITION

/** What a deleting switch-off deletes, in the user's words. */
private fun deletedData(capability: InferenceCapability): String =
    if (capability == InferenceCapability.PET_RECOGNITION) "pet data" else "face data"

internal fun turnOffEverywhereLabel(capability: InferenceCapability): String =
    if (turnOffDeletes(capability)) "Turn off everywhere and delete ${deletedData(capability)}" else "Turn off everywhere"

/** [deviceName] is `null` for every device at once. */
internal fun turnOffTitle(capability: InferenceCapability, deviceName: String?): String =
    "Turn off \"${consentHeadline(capability)}\" " + (deviceName?.let { "on $it?" } ?: "everywhere?")

/**
 * What the confirmation says is lost.
 *
 * ⚠⚠ Search promises no deletion: withdrawing it stops the pass and the query, and the vectors
 * already made stay on the device (§32.8).
 */
internal fun turnOffText(capability: InferenceCapability, everywhere: Boolean, readsTextInImagesHere: Boolean = true): String = when {
    turnOffDeletes(capability) && everywhere ->
        "${deletedData(capability).replaceFirstChar { it.uppercase() }} is deleted on every device. The names you typed are kept."
    turnOffDeletes(capability) ->
        "Its ${deletedData(capability)} is deleted. The names you typed are kept, and other devices are not changed."
    // ⚠ Documents' index goes at the next search or scheduled pass, which the wording allows.
    capability == InferenceCapability.TEXT_IN_DOCUMENTS && everywhere ->
        "Every device stops indexing and deletes its index and the amounts found in documents, and searching inside documents stops working."
    capability == InferenceCapability.TEXT_IN_DOCUMENTS ->
        "It stops indexing and deletes its index. Other devices are not changed."
    // ⚠ CS5-D6: the text read from scans goes, and its amounts only when it is off everywhere.
    capability == InferenceCapability.TEXT_IN_IMAGES && everywhere ->
        "Every device stops reading scans and images and deletes the text it read from them, and the amounts found in them."
    // CS5-D22: a device that reads no pixels deletes the text it was given, and reads nothing.
    capability == InferenceCapability.TEXT_IN_IMAGES && !readsTextInImagesHere ->
        "It stops finding scans and images by their text and deletes that text from its index. Other devices are not changed."
    capability == InferenceCapability.TEXT_IN_IMAGES ->
        "It stops reading scans and images and deletes the text it read from them. Other devices are not changed."
    everywhere -> "Every device stops indexing, and searching by description stops working."
    else -> "It stops indexing. Other devices are not changed."
}
