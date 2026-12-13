package app.tenshu.sdk.internal

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.tenshu.inference.AvailableModels
import org.tenshu.inference.ClassifyIntent
import org.tenshu.inference.DownloadModel
import org.tenshu.inference.FaceGroups
import org.tenshu.inference.FilesContaining
import org.tenshu.inference.IndexProgress
import org.tenshu.inference.PhotosLike
import org.tenshu.inference.proxy.DocumentText
import org.tenshu.inference.proxy.ExtractorStamp
import org.tenshu.inference.proxy.IndexableDocument
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The shape of searching inside documents in a browser (`drive-content-search.md` §27, CS-6a).
 *
 * ⚠⚠ The tab maps `filesContaining` and nothing else of the inference service: no model, no index
 * pass, no media op. Mapping one more would turn on in a browser what the web never built.
 */
class DocumentSearchPluginTest {

    @Test
    fun thePluginMapsFilesContaining_andNoOtherInferenceOp() {
        val factory = assertNotNull(DocumentSearchPlugin.operationFactory(JsRuntime))
        assertNotNull(factory(FilesContaining.ID), "the search is mapped")
        for (id in listOf(ClassifyIntent.ID, PhotosLike.ID, IndexProgress.ID, AvailableModels.ID, DownloadModel.ID, FaceGroups.ID)) {
            assertNull(factory(id), "$id stays unmapped in a tab")
        }
        assertTrue(DocumentSearchPlugin.schemaConfigs.isEmpty(), "the schema is the synced plugin's")
        assertTrue(DocumentSearchPlugin.mergers.isEmpty())
        assertTrue(DocumentSearchPlugin in JsRuntimeBuilder.orderedPlugins)
    }

    @Test
    fun theFetchesAreBounded_andEveryPlannedOneRuns() = runTest {
        val documents = (1..23).map { document("c$it") }
        var inFlight = 0
        var most = 0
        val fetched = mutableListOf<String>()
        prefetchBounded(documents, concurrency = 4) { document ->
            // Every third has nothing to fetch (indexed already, or no mark).
            if (document.contentId!!.removePrefix("c").toInt() % 3 == 0) {
                null
            } else {
                suspend {
                    inFlight++
                    most = maxOf(most, inFlight)
                    delay(10)
                    fetched += document.contentId!!
                    inFlight--
                }
            }
        }
        assertEquals(4, most, "four fetches in flight at once, never more")
        assertEquals(documents.size - documents.size / 3, fetched.size, "every planned fetch ran")
        assertTrue(fetched.none { it.removePrefix("c").toInt() % 3 == 0 }, "nothing unplanned was fetched")
    }

    @Test
    fun snippetsLoseTheirMarkers_andLineBreaks() {
        assertEquals("the marmalade order, twelve jars", app.tenshu.sdk.displayableSnippet("the \u0002marmalade\u0003 order,\n\n twelve jars "))
    }

    private fun document(contentId: String) =
        IndexableDocument(filePath = "/$contentId.pdf", contentId = contentId, extractor = ExtractorStamp("noReader", 1), text = { DocumentText.NoReader })
}
