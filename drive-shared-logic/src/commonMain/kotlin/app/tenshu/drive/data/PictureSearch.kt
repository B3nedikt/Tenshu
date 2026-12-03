package app.tenshu.drive.data

import kotlinx.coroutines.CancellationException
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.file.isTrashedPath
import org.tenshu.inference.SemanticSearchUnavailable
import org.tenshu.inference.client.inferenceService
import org.tenshu.inference.photosLike

/**
 * What asking for pictures that *look like* a query came back with
 * (`drive-content-search.md` CS-0, CS-D10).
 *
 * ⚠⚠ Four answers, and the search bar must render them apart. "No picture matches" and "this
 * device cannot search pictures" are different sentences, and only the second is something the
 * user can act on — `photosLike` throws rather than answering empty for exactly that reason
 * (`inference-service.md` §16.2).
 */
sealed interface PictureSearchResult {

    /** Ran. [files] is best first and may be empty — a real "nothing looks like that". */
    data class Found(val files: List<FileModel>) : PictureSearchResult

    /**
     * The proxy declined. [reason] is a `SemanticSearchUnavailable.Reasons` token, kept raw so the
     * screen owns the sentence.
     */
    data class Unavailable(val reason: String) : PictureSearchResult

    /** Something else went wrong. ⚠ Not folded into [Unavailable]: that one names a cause. */
    data object Failed : PictureSearchResult

    /** This shell has no picture search to ask. Nothing was asked, and nothing is shown. */
    data object NotBuiltHere : PictureSearchResult
}

/**
 * Where the search bar asks for picture hits.
 *
 * ⚠⚠ A seam rather than a method on [FilesRepository], because not every shell that shares the
 * search view model may reach the inference service: `getService` throws on a schema the client
 * never registered, so a shell without it must be handed [NotBuiltHere] explicitly instead of
 * inheriting a call that crashes. There is deliberately no default at the view model.
 */
fun interface PictureSearchSource {

    /** ⚠ Never throws (cancellation aside): every failure is a [PictureSearchResult]. */
    suspend fun search(query: String, limit: Int): PictureSearchResult

    companion object {
        /** For a shell with no picture search — iOS Drive today. */
        val NotBuiltHere: PictureSearchSource =
            PictureSearchSource { _, _ -> PictureSearchResult.NotBuiltHere }
    }
}

/**
 * Picture hits from the index Photos already built: `photosLike` ranks, and the file plane says
 * which of those paths still name a file and supplies each row.
 *
 * ⚠ No new indexing. The image walk starts at `/`, so every image in Drive is already in the
 * vector store this reads.
 */
class TenshuPictureSearch(
    private val client: TenshuClient,
    private val filesRepository: FilesRepository,
) : PictureSearchSource {

    override suspend fun search(query: String, limit: Int): PictureSearchResult {
        val text = query.trim()
        // ⚠ An empty query asked for nothing; that is not a refusal.
        if (text.isEmpty()) return PictureSearchResult.Found(emptyList())
        return try {
            // ⚠ A `when` with `else`, not `fold`: `TResult` is not a sealed hierarchy, and anything
            // that is not a success is a failure to a caller (`TenshuPhotosRepository.searchSemantic`).
            when (val result = client.inferenceService.photosLike(text, limit)) {
                is TResult.Success -> {
                    val ranked = result.value?.toList()?.map { it.filePath.get() }.orEmpty()
                    if (ranked.isEmpty()) return PictureSearchResult.Found(emptyList())
                    // ⚠ `null` is "could not read the rows" — a failure, never "none of them exist".
                    val rows = filesRepository.filesAt(ranked) ?: return PictureSearchResult.Failed
                    PictureSearchResult.Found(inRankOrder(ranked, rows))
                }

                else -> {
                    val error = (result as? TResult.Failure<*>)?.error
                    (error as? SemanticSearchUnavailable)
                        ?.let { PictureSearchResult.Unavailable(it.reason.get()) }
                        ?: PictureSearchResult.Failed
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            PictureSearchResult.Failed
        }
    }
}

/**
 * [rows] in the order [ranked] names them.
 *
 * ⚠ A ranked path with no row is dropped: the file moved or was deleted since the index last saw
 * it, and a row that opens nothing is worse than one fewer hit. A trashed file is dropped for the
 * same reason a deleted one is, and so is a path that names a folder now.
 */
internal fun inRankOrder(ranked: List<String>, rows: List<FileModel>): List<FileModel> {
    val byPath = rows.associateBy { it.path }
    return ranked.mapNotNull { path ->
        byPath[path]?.takeIf { it is FileModel.File && !isTrashedPath(it.path) }
    }
}
