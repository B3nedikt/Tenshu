package app.tenshu.drive.ui.common.search

import app.tenshu.liststate.ListLoadPhase
import app.tenshu.drive.ui.model.FileUiModel

data class FileSearchBarUiState(
    val files: List<FileUiModel> = emptyList(),
    /**
     * Which of loading / loaded / failed [files] is in. ⚠ A failed search used to arrive as an
     * empty result set, i.e. as "nothing matches" — the one answer a search must be able to give
     * truthfully. Starts LOADED because an untouched search bar has genuinely searched for
     * nothing.
     */
    val filesLoad: ListLoadPhase = ListLoadPhase.LOADED,
    val query: String = "",
    val isActive: Boolean = false,
    /** Pictures that look like [query], best first, as the picture source answered them. */
    val pictures: List<FileUiModel> = emptyList(),
    /** Where the picture search for [query] stands. See [PictureSearchPhase]. */
    val pictureSearch: PictureSearchPhase = PictureSearchPhase.Idle,
    /** Documents whose text contains [query], best first; each row's subline is the passage. */
    val documents: List<FileUiModel> = emptyList(),
    /** Where the document search for [query] stands. The same six states as [pictureSearch]. */
    val documentSearch: PictureSearchPhase = PictureSearchPhase.Idle,
) {
    /**
     * [pictures] without the ones [files] already shows.
     *
     * ⚠ A picture found both by its name and by what it shows is **one** row, in the name
     * section: a list that repeats a file once per source reads as a broken search, and the name
     * match is the claim a user can check at a glance.
     */
    val pictureHits: List<FileUiModel>
        get() {
            if (pictures.isEmpty()) return pictures
            val named = files.mapTo(HashSet()) { it.path }
            return pictures.filter { it.path !in named }
        }

    /**
     * [documents] without the ones a section above already shows. ⚠ Names first, then pictures:
     * one row per file, in the section whose claim is easiest to check.
     */
    val documentHits: List<FileUiModel>
        get() {
            if (documents.isEmpty()) return documents
            val shown = HashSet<String>().apply {
                files.mapTo(this) { it.path }
                pictureHits.mapTo(this) { it.path }
            }
            return documents.filter { it.path !in shown }
        }
}

/**
 * Where the search for pictures that *look like* the query stands
 * (`drive-content-search.md` CS-D10).
 *
 * ⚠⚠ [Unavailable] and [Failed] are not [Found] with nothing in it. A switched-off feature must
 * not look like a working one with no results, or nobody is ever told it can be switched on.
 */
sealed interface PictureSearchPhase {

    /** No query, so nothing was asked. */
    data object Idle : PictureSearchPhase

    /** Asked, not answered yet. */
    data object Searching : PictureSearchPhase

    /** Answered; the hits (possibly none) are in `pictures`. */
    data object Found : PictureSearchPhase

    /** The proxy declined. [reason] is a `SemanticSearchUnavailable.Reasons` token. */
    data class Unavailable(val reason: String) : PictureSearchPhase

    /** Could not look, for a reason nobody named. */
    data object Failed : PictureSearchPhase

    /** This shell has no picture search. The screen says nothing at all. */
    data object NotBuiltHere : PictureSearchPhase
}
