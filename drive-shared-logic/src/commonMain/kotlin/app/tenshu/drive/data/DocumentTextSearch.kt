package app.tenshu.drive.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TenshuClient
import org.tenshu.inference.ContentSearchUnavailable
import org.tenshu.inference.client.inferenceService
import org.tenshu.inference.filesContaining

/** One document whose text contains the query, with the passage that does. */
data class DocumentTextHit(val file: FileModel, val snippet: String)

/**
 * What asking for documents that CONTAIN a query came back with (`drive-content-search.md` §15).
 * [PictureSearchResult]'s four answers, for the same reason: "nothing contains that" and "this
 * device cannot search inside documents" are different sentences.
 */
sealed interface DocumentTextResult {
    /** Ran. Best first; may be empty — a real "no document says that". */
    data class Found(val hits: List<DocumentTextHit>) : DocumentTextResult

    /** The proxy declined. [reason] is a `ContentSearchUnavailable.Reasons` token. */
    data class Unavailable(val reason: String) : DocumentTextResult

    /** Something else went wrong. */
    data object Failed : DocumentTextResult

    /** This shell has no document search. Nothing was asked, and nothing is shown. */
    data object NotBuiltHere : DocumentTextResult
}

/**
 * Where the search bar asks for documents by their text. A seam for [PictureSearchSource]'s reason:
 * the shell that cannot reach the inference service must be handed [NotBuiltHere] explicitly.
 */
fun interface DocumentTextSource {

    /** ⚠ Never throws (cancellation aside): every failure is a [DocumentTextResult]. */
    suspend fun search(query: String, limit: Int): DocumentTextResult

    companion object {
        val NotBuiltHere: DocumentTextSource = DocumentTextSource { _, _ -> DocumentTextResult.NotBuiltHere }
    }
}

/**
 * Whether [query] is worth asking the index about: at least one word as long as the index matches
 * on its own. ⚠ The proxy refuses the rest anyway (`QUERY_TOO_SHORT`); not asking keeps a one- or
 * two-letter keystroke from producing a refusal line under the results.
 */
fun searchableInsideDocuments(query: String): Boolean =
    query.trim().split(Regex("\\s+")).any { word -> word.codePointCount() >= ContentSearchUnavailable.Reasons.MIN_TERM_CHARS }

private fun String.codePointCount(): Int {
    var count = 0
    var i = 0
    while (i < length) {
        if (this[i].isHighSurrogate() && i + 1 < length && this[i + 1].isLowSurrogate()) i++
        count++
        i++
    }
    return count
}

/** `filesContaining` over this device's text index, with the rows from the file plane. */
class TenshuDocumentTextSearch(
    private val client: TenshuClient,
    private val filesRepository: FilesRepository,
    /**
     * Where the search runs. ⚠⚠ Off the caller's thread: the caller is the search bar's
     * `viewModelScope`, which is the main thread on iOS, and an in-process client (iOS route 1)
     * switches no dispatcher, so the op and every `filesAt` read would otherwise run there.
     */
    private val work: CoroutineContext = Dispatchers.Default,
) : DocumentTextSource {

    override suspend fun search(query: String, limit: Int): DocumentTextResult = withContext(work) { searchHere(query, limit) }

    private suspend fun searchHere(query: String, limit: Int): DocumentTextResult {
        val text = query.trim()
        if (text.isEmpty()) return DocumentTextResult.Found(emptyList())
        return try {
            when (val result = client.inferenceService.filesContaining(text, limit)) {
                is TResult.Success -> {
                    val matches = result.value?.toList().orEmpty()
                    if (matches.isEmpty()) return DocumentTextResult.Found(emptyList())
                    // ⚠ One row per path: the proxy pages its results and a pass writing between two
                    // pages can return a file twice, which a keyed list would refuse to draw.
                    val ranked = matches.map { it.filePath.get() to displayable(it.snippet.get()) }.distinctBy { it.first }
                    val rows = filesRepository.filesAt(ranked.map { it.first }) ?: return DocumentTextResult.Failed
                    val byPath = rows.associateBy { it.path }
                    DocumentTextResult.Found(
                        ranked.mapNotNull { (path, snippet) ->
                            (byPath[path] as? FileModel.File)?.let { DocumentTextHit(it, snippet) }
                        },
                    )
                }

                else -> {
                    val error = (result as? TResult.Failure<*>)?.error
                    (error as? ContentSearchUnavailable)
                        ?.let { DocumentTextResult.Unavailable(it.reason.get()) }
                        ?: DocumentTextResult.Failed
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            DocumentTextResult.Failed
        }
    }
}

/**
 * A snippet as a row can show it: the index's match markers (STX / ETX around each match) are
 * removed, and line breaks become spaces.
 */
internal fun displayable(snippet: String): String =
    snippet.replace("\u0002", "").replace("\u0003", "").replace(Regex("\\s+"), " ").trim()
