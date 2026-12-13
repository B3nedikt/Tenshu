package org.tenshu.sdk.ios

import androidx.lifecycle.viewModelScope
import app.tenshu.control.ui.screens.models.ModelsMessage
import app.tenshu.control.ui.screens.models.ModelsUiState
import app.tenshu.control.ui.screens.models.ModelsViewModel
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import org.tenshu.inference.InferenceCapability

/**
 * Drive's *Search inside documents* screen on iOS (`drive-content-search.md` §22), for SwiftUI: the
 * switch, this device's own answer, what the index holds, and *Index now*.
 *
 * ⚠⚠ The switches go through the Models screen's own [ModelsViewModel], which keeps their write
 * order (realm first on, this device first off). This class only renames its state for Swift.
 */
class DriveDocumentSearchBinding internal constructor(internal val viewModel: ModelsViewModel) {

    /**
     * [DriveSettingsSurface.documentSearchInstalls] as it was when this was built. A screen whose
     * binding is of an earlier install holds a stopped graph's client, and builds another.
     */
    var install: Int = -1
        internal set

    val state: StateFlow<DocumentSearchSettings> = viewModel.uiState
        .map(::documentSearchSettings)
        .stateIn(viewModel.viewModelScope, SharingStarted.Eagerly, documentSearchSettings(viewModel.uiState.value))

    /**
     * What the view model holds NOW. ⚠ For right after a press: the view model's own change is
     * synchronous and [state] delivers it a turn later, so a switch read from [state] would flick
     * back for that turn.
     */
    fun current(): DocumentSearchSettings = documentSearchSettings(viewModel.uiState.value)

    /** The realm switch. ⚠ Moves this device's answer with it, in both directions. */
    fun setOn(on: Boolean) = viewModel.setRealmConsent(InferenceCapability.TEXT_IN_DOCUMENTS, on)

    /** This device's own answer. */
    fun setOnHere(on: Boolean) = viewModel.setDeviceConsent(InferenceCapability.TEXT_IN_DOCUMENTS, on)

    /**
     * *Read text in scans and images* for the realm (§23). ⚠ Moves this device's answer with it, as
     * [setOn] does; the view model keeps the order.
     *
     * ⚠⚠ On goes through [ModelsViewModel.turnOn], which turns *Search inside documents* on here
     * first where it is off ([DocumentSearchSettings.imagesNeedDocumentsHere]): scans are read into
     * the document index, so alone they read nothing (`drive-content-search.md` §26.6). The screen
     * asks before it presses.
     */
    fun setImagesOn(on: Boolean) =
        if (on) viewModel.turnOn(InferenceCapability.TEXT_IN_IMAGES) else viewModel.setRealmConsent(InferenceCapability.TEXT_IN_IMAGES, false)

    /** This device's own answer for scans and images. ⚠ On is [setImagesOn]'s, for its reason. */
    fun setImagesOnHere(on: Boolean) =
        if (on) viewModel.turnOn(InferenceCapability.TEXT_IN_IMAGES) else viewModel.setDeviceConsent(InferenceCapability.TEXT_IN_IMAGES, false)

    fun indexNow() = viewModel.indexDocumentsNow()

    /** ⚠ The device's one pause: it stops Photos' pass too. */
    fun resume() = viewModel.setIndexingPaused(false)

    /** The [DocumentSearchSettings.note] was shown. */
    fun noteShown() = viewModel.consumeMessage()

    /** ⚠⚠ Owed by the screen when it goes: nothing on iOS clears a view model. */
    fun close() = viewModel.viewModelScope.cancel()
}

/** What the screen draws. Every count is the index's or the last pass's; nothing is estimated. */
data class DocumentSearchSettings(
    /** The stored answers have been read. ⚠ Until then no switch may be pressed: it would write over a guess. */
    val read: Boolean,
    /** *May this realm be searched inside its documents at all* — synced. */
    val on: Boolean,
    /** *May this device do the work.* */
    val onHere: Boolean,
    /** ⚠ `false` while the device has no id: its own answer cannot be written yet. */
    val deviceKnown: Boolean,
    /**
     * *Read text in scans and images* is offered: this phone has a document index (CS5-D22). ⚠ Drawn
     * only while [on]: it reads into the document index, so it does nothing without it.
     */
    val imagesOffered: Boolean,
    /**
     * This phone reads scans and images itself (§23). ⚠ `false` where it can only find the text
     * another device read: the same switches, other words (CS5-D22).
     */
    val imagesReadHere: Boolean,
    /** Scans and images may be read in this realm — synced. */
    val imagesOn: Boolean,
    /** This device may read them. */
    val imagesOnHere: Boolean,
    /**
     * Switching scans on here also turns on *Search inside documents* here, which is off: the
     * screen asks first, naming it and its cost.
     */
    val imagesNeedDocumentsHere: Boolean,
    /** `null` where this graph has no index: no status and no *Index now*. */
    val line: DocumentIndexLine?,
    val done: Int,
    val total: Int,
    /** ⚠ Meaningful only for [DocumentIndexLine.SEARCHABLE]. */
    val searchable: Int,
    val notOnDevice: Int,
    val unreadable: Int,
    /** A pass is running: *Index now* has nothing to start. */
    val indexing: Boolean,
    /** *Index now* was pressed and has not answered. */
    val starting: Boolean,
    val paused: Boolean,
    val note: DocumentSearchNote?,
)

/** The status line, in the Models screen's order (`documentIndexingText`). */
enum class DocumentIndexLine { PAUSED, LOOKING, PROGRESS, UNREADABLE, NOT_INDEXED, SEARCHABLE }

/** What a press came back with, said once. */
enum class DocumentSearchNote { STARTED, NO_CONSENT, PAUSED, NOT_READY, FAILED, NOT_SAVED }

/**
 * [ModelsUiState] as the documents screen reads it.
 *
 * ⚠⚠ The status is drawn only while the feature is on here, or a pass still runs: an index
 * count under a switch that is off would describe an index the withdrawal is deleting.
 */
internal fun documentSearchSettings(state: ModelsUiState): DocumentSearchSettings {
    val consent = state.consents.firstOrNull { it.capability == InferenceCapability.TEXT_IN_DOCUMENTS }
    val images = state.consents.firstOrNull { it.capability == InferenceCapability.TEXT_IN_IMAGES }
    val on = consent?.realm == true
    val onHere = consent?.device == true
    val documents = state.documentIndexing?.takeIf { (on && onHere) || it.indexing }
    val line = documents?.let {
        when {
            state.indexingPaused -> DocumentIndexLine.PAUSED
            it.indexing && it.total <= 0 -> DocumentIndexLine.LOOKING
            it.indexing -> DocumentIndexLine.PROGRESS
            it.searchable == null -> DocumentIndexLine.UNREADABLE
            !it.passCompleted -> DocumentIndexLine.NOT_INDEXED
            else -> DocumentIndexLine.SEARCHABLE
        }
    }
    return DocumentSearchSettings(
        read = state.consentsRead,
        on = on,
        onHere = onHere,
        deviceKnown = state.thisDeviceKnown != false,
        imagesOffered = InferenceCapability.TEXT_IN_IMAGES in state.capabilities.features,
        imagesReadHere = state.capabilities.readsTextInImagesHere,
        imagesOn = images?.realm == true,
        imagesOnHere = images?.device == true,
        imagesNeedDocumentsHere = state.alsoTurnsOn(InferenceCapability.TEXT_IN_IMAGES) != null,
        line = line,
        done = documents?.done ?: 0,
        total = documents?.total ?: 0,
        searchable = documents?.searchable ?: 0,
        notOnDevice = documents?.lastPass?.notOnDevice ?: 0,
        unreadable = documents?.lastPass?.unreadable ?: 0,
        indexing = documents?.indexing == true,
        starting = state.startingDocumentIndex,
        paused = state.indexingPaused,
        note = when (state.message) {
            ModelsMessage.DocumentIndexingStarted -> DocumentSearchNote.STARTED
            ModelsMessage.DocumentIndexNoConsent -> DocumentSearchNote.NO_CONSENT
            ModelsMessage.IndexPaused -> DocumentSearchNote.PAUSED
            ModelsMessage.DocumentIndexNotReady -> DocumentSearchNote.NOT_READY
            ModelsMessage.DocumentIndexFailed -> DocumentSearchNote.FAILED
            ModelsMessage.ConsentNotSaved -> DocumentSearchNote.NOT_SAVED
            else -> null
        },
    )
}
