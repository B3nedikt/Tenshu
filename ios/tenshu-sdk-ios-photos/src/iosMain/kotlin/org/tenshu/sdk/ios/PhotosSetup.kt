package org.tenshu.sdk.ios

import app.tenshu.photos.ui.setup.SetupProgress
import app.tenshu.photos.ui.setup.SetupSheet
import app.tenshu.photos.ui.setup.SetupSheetState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import org.tenshu.inference.FeatureSetupState.Phases
import org.tenshu.inference.InferenceCapability

/**
 * One row of the setup sheet or of Settings → On-device recognition, as SwiftUI draws it (`photos-feature-onboarding.md`
 * §4, OB-3b). ⚠ Keys, not Kotlin enums: Swift switches on [feature] (`search`, `words`, `people`, `pets`)
 * and [status] (`off`, `onElsewhere`, `alreadyDownloaded`, `ready`), and words them itself.
 */
class PhotosSetupRow(
    val feature: String,
    val status: String,
    /** What this device still lacks for the row, in whole megabytes; 0 when nothing is to fetch. */
    val megabytes: Long,
    /** Its models are all on this device ([SetupSheet.Row.downloaded]). */
    val downloaded: Boolean,
    /** Every capability of the row is on for this device. */
    val onHere: Boolean,
    /** The capability whose Models page is the row's "more" (`ModelCapability` topic). */
    val capabilityId: String,
)

/**
 * One line of the strip above the feed. [phase] is the proxy's (`queued`, `downloading`, …), and so is
 * [reason]: why an `indexing` line has no count yet (`noBackend`, `notReady`), empty otherwise.
 */
class PhotosSetupLine(
    val feature: String,
    val capabilityId: String,
    val phase: String,
    val reason: String,
    val downloadedMegabytes: Long,
    val totalMegabytes: Long,
    val indexedFiles: Long,
    val totalFiles: Long,
)

/**
 * The sheet's *Places* page as SwiftUI draws it (§21, iOS): Apple Maps and *Find places by name online*.
 * [appleMapsFirst] is the row's starting answer ([SetupSheet.firstChoice]): chosen unless already on.
 */
class PhotosSetupPlaces(
    val appleMapsOn: Boolean,
    val searchOnlineOn: Boolean,
    val appleMapsFirst: Boolean,
)

/**
 * The Swift face of [SetupSheetState] (OB-3b): the same holder Android and desktop draw, over the
 * route-1 runtime's client. `null` until a runtime with on-device AI is installed, and again after a
 * teardown: a build or phone with no AI shows no sheet and no feature rows.
 */
@OptIn(ExperimentalCoroutinesApi::class)
object PhotosSetup {

    private val installed = MutableStateFlow<SetupSheetState?>(null)

    internal fun install(state: SetupSheetState?) {
        installed.value = state
        // A graph rebuild replaces the holder while the screens are already up, so no onAppear
        // reads for the new one: it reads now, or the sheet, strip and Features stay empty.
        state?.refresh()
    }

    /** Whether a holder is installed: Settings draws its feature rows only then. */
    val available: StateFlow<SetupSheetState?> get() = installed

    /** The sheet's rows while it is to be shown, else `null`. */
    fun sheet(): Flow<List<PhotosSetupRow>?> =
        installed.flatMapLatest { state -> state?.sheet?.map { it?.rows?.map(::row) } ?: flowOf(null) }

    /** The sheet's *Places* page while the sheet is to be shown and has one, else `null`. */
    fun places(): Flow<PhotosSetupPlaces?> =
        installed.flatMapLatest { state ->
            state?.sheet?.map { sheet ->
                val places = sheet?.places ?: return@map null
                PhotosSetupPlaces(
                    appleMapsOn = places.appleMaps == true,
                    searchOnlineOn = places.searchOnline == true,
                    appleMapsFirst = SetupSheet.firstChoice(sheet).appleMaps,
                )
            } ?: flowOf(null)
        }

    /** Settings → On-device recognition: the rows whatever was answered; empty while unknown or with no holder. */
    fun rows(): Flow<List<PhotosSetupRow>> =
        installed.flatMapLatest { state -> state?.rows?.map { rows -> rows.orEmpty().map(::row) } ?: flowOf(emptyList()) }

    /**
     * The strip. ⚠ Text in images is folded into its row's line when the documents half has one too,
     * as on Android: they are one row of the sheet.
     */
    fun strip(): Flow<List<PhotosSetupLine>> =
        installed.flatMapLatest { state ->
            state?.strip?.map { lines ->
                val documents = lines.any { it.capability == InferenceCapability.TEXT_IN_DOCUMENTS }
                lines.filterNot { documents && it.capability == InferenceCapability.TEXT_IN_IMAGES }.mapNotNull(::line)
            } ?: flowOf(emptyList())
        }

    /** Features the proxy could not set up: each line opens that feature's Models page. */
    fun fallback(): Flow<List<PhotosSetupRow>> =
        installed.flatMapLatest { state ->
            state?.fallback?.map { features ->
                features.map { PhotosSetupRow(key(it), "off", 0, downloaded = false, onHere = false, it.primary.id) }
            } ?: flowOf(emptyList())
        }

    fun paused(): Flow<Boolean> = installed.flatMapLatest { it?.paused ?: flowOf(false) }

    /** Reads again: when the Library shows and whenever Photos comes back to the front. */
    fun refresh() {
        installed.value?.refresh()
    }

    fun skip() {
        installed.value?.skip()
    }

    /**
     * *Continue* (or *Done*) with the ticked rows' [features] keys and the *Places* page's two rows; with
     * nothing on it is *Not now* (§4).
     */
    fun accept(features: List<String>, allowsCellular: Boolean, appleMaps: Boolean, searchOnline: Boolean) {
        val state = installed.value ?: return
        val ticked = features.mapNotNull(::featureOf).toSet()
        state.accept(
            SetupSheet.Choice(features = ticked, allowsCellular = allowsCellular, appleMaps = appleMaps, searchOnline = searchOnline),
        )
    }

    /** The total under the rows, a model two rows share counted once; 0 when nothing is to fetch. */
    fun downloadMegabytes(features: List<String>): Long {
        val rows = installed.value?.sheet?.value?.rows ?: return 0
        val bytes = SetupSheet.downloadBytes(rows, features.mapNotNull(::featureOf).toSet())
        return if (bytes <= 0) 0 else SetupSheet.megabytes(bytes)
    }

    fun setPaused(paused: Boolean) {
        installed.value?.setPaused(paused)
    }

    fun dismiss(capabilityId: String) {
        val capability = InferenceCapability.entries.firstOrNull { it.id == capabilityId } ?: return
        installed.value?.dismiss(capability)
    }

    private fun key(feature: SetupSheet.Feature): String = feature.name.lowercase()

    private fun featureOf(key: String): SetupSheet.Feature? = SetupSheet.Feature.entries.firstOrNull { key(it) == key }

    private fun row(row: SetupSheet.Row) = PhotosSetupRow(
        feature = key(row.feature),
        status = when (row.status) {
            SetupSheet.Status.OFF -> "off"
            SetupSheet.Status.ON_ELSEWHERE -> "onElsewhere"
            SetupSheet.Status.ALREADY_DOWNLOADED -> "alreadyDownloaded"
            SetupSheet.Status.READY -> "ready"
        },
        megabytes = if (row.bytes <= 0) 0 else SetupSheet.megabytes(row.bytes),
        downloaded = row.downloaded,
        onHere = row.onHere,
        capabilityId = row.feature.primary.id,
    )

    private fun line(line: SetupProgress): PhotosSetupLine? {
        val feature = SetupSheet.Feature.entries.firstOrNull { line.capability in it.capabilities } ?: return null
        return PhotosSetupLine(
            feature = key(feature),
            capabilityId = line.capability.id,
            phase = line.phase.ifEmpty { Phases.QUEUED },
            reason = line.reason,
            downloadedMegabytes = line.downloadedBytes / 1_000_000L,
            totalMegabytes = if (line.totalBytes <= 0) 0 else SetupSheet.megabytes(line.totalBytes),
            indexedFiles = line.indexedFiles,
            totalFiles = line.totalFiles,
        )
    }
}
