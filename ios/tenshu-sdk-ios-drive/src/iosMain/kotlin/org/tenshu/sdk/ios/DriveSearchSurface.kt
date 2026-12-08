package org.tenshu.sdk.ios

import app.tenshu.drive.data.FilesRepository
import app.tenshu.drive.data.DocumentTextSource
import app.tenshu.drive.data.PictureSearchSource
import app.tenshu.drive.ui.common.search.FilesSearchBarViewModel
import app.tenshu.drive.ui.common.search.PictureSearchPhase
import org.tenshu.inference.ContentSearchUnavailable

/**
 * Wires Drive's **file search** view model for the SwiftUI client (`ios-drive-parity.md` §24).
 *
 * Android and desktop search through a real proxy-side `Contains` operation; this surface brings
 * the same to iOS with no new op, schema or wire change: [FilesSearchBarViewModel] and its
 * [FilesRepository.searchFiles] source are `commonMain` and already compiled for iOS.
 *
 * The VM owns the debounced (250 ms) search-as-you-type pipeline, so Swift binds `onQueryChanged`
 * per keystroke and does no debouncing of its own. Result taps and per-row actions are deliberately
 * *not* on the VM — they are navigation/host concerns the platform hoists (Android does the same
 * from `FilesScreen`), so SwiftUI routes them through its own `FilesRouter`.
 *
 * Follows the sibling surfaces ([DriveShareSurface], [DriveDetailSurface]): the parameterless entry
 * point binds whatever [DriveReadSurface] has installed — fakes by default so previews and
 * no-runtime bring-up work, the live route-1 repo once `installLocalRuntime()` has run — and the
 * explicit-dependency overload exists for tests that install their own configured fake.
 */
object DriveSearchSurface {

    /**
     * The search bar over the installed repository and document source: documents whose text
     * contains the query once the route-1 runtime is installed (`drive-content-search.md` §22),
     * [DocumentTextSource.NotBuiltHere] before.
     *
     * ⚠⚠ The document source is looked up at each search, not when the bar is built: the bar lives
     * as long as Files, and a graph the shared store's host rebuilds in the meantime installs a new
     * source over a new client. One read here would keep asking the stopped graph.
     */
    fun search(): FilesSearchBarViewModel =
        search(
            DriveReadSurface.installedRepository(),
            DocumentTextSource { query, limit -> DriveReadSurface.installedDocumentSearch().search(query, limit) },
        )

    /**
     * ⚠⚠ [PictureSearchSource.NotBuiltHere], in so many words: on iOS the picture vectors are Photos'
     * (`ios-on-device-inference.md` §3.1), and Drive's graph holds none to search.
     */
    fun search(
        repository: FilesRepository,
        documents: DocumentTextSource = DocumentTextSource.NotBuiltHere,
    ): FilesSearchBarViewModel = FilesSearchBarViewModel(repository, PictureSearchSource.NotBuiltHere, documents)

    /**
     * The line under the results when the document search did not run, as the shared bar decides
     * it (`FileSearchBar.documentSearchNote`); `null` for none. Swift words each one.
     *
     * ⚠ `noIndex` and `queryTooShort` say nothing: the first is a graph with no index, the second a
     * query the view model does not send. An unknown reason gets [DocumentSearchLine.UNAVAILABLE],
     * never silence.
     */
    fun documentLine(phase: PictureSearchPhase): DocumentSearchLine? = when (phase) {
        PictureSearchPhase.Idle,
        PictureSearchPhase.Searching,
        PictureSearchPhase.Found,
        PictureSearchPhase.NotBuiltHere -> null
        PictureSearchPhase.Failed -> DocumentSearchLine.FAILED
        is PictureSearchPhase.Unavailable -> when (phase.reason) {
            ContentSearchUnavailable.Reasons.NO_CONSENT -> DocumentSearchLine.OFF
            ContentSearchUnavailable.Reasons.NOT_INDEXED -> DocumentSearchLine.NOT_INDEXED
            ContentSearchUnavailable.Reasons.NO_INDEX,
            ContentSearchUnavailable.Reasons.QUERY_TOO_SHORT -> null
            else -> DocumentSearchLine.UNAVAILABLE
        }
    }
}

/** Why the search did not look inside documents; [DriveSearchSurface.documentLine]. */
enum class DocumentSearchLine {
    /** Switched off for the realm or for this device. Settings has the switch. */
    OFF,

    /** On, and nothing has been through the index yet. */
    NOT_INDEXED,

    /** Refused for a reason with no sentence of its own. */
    UNAVAILABLE,

    /** Could not look. */
    FAILED,
}
