package org.tenshu.mia.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.file.File
import org.tenshu.core.file.system.createFolder
import org.tenshu.core.file.system.uploadFile
import org.tenshu.core.get
import org.tenshu.core.getOrNull
import org.tenshu.core.toTBoolean
import org.tenshu.file.proxy.liveContentIdsAt
import org.tenshu.inference.ContentSearchUnavailable
import org.tenshu.inference.FileTextMatch
import org.tenshu.inference.FilesContaining
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.proxy.ContentSearchComponents
import org.tenshu.inference.proxy.ExtractorStamp
import org.tenshu.inference.proxy.InMemoryTextIndex
import org.tenshu.inference.proxy.LiveDocuments
import org.tenshu.mia.MiaAnswer
import org.tenshu.mia.MiaHit
import org.tenshu.mia.MiaSource
import org.tenshu.mia.askMia
import org.tenshu.mia.proxy.impl.AskMiaImplementation
import org.tenshu.mia.proxy.impl.contentSearchUnavailableText
import org.tenshu.preference.DeviceSetting
import org.tenshu.preference.Preference
import org.tenshu.preference.RealmSetting
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * CS-D9 — *"find the document that mentions the marmalade order"*: the utterance reaches CS-1's
 * `filesContaining` op over a real (in-memory) text index, and the answer comes back as citations
 * with the passage as their subline.
 *
 * ⚠⚠ Most of these are about the op **refusing**. `filesContaining` throws rather than returning an
 * empty list so that "switched off" cannot arrive looking like "no document says that"; each reason
 * must reach the user as its own sentence, never as an `ANSWERED` with nothing (§14.1).
 */
class AskMiaDocumentTextTest {

    private val nowMs = 1_700_000_000_000L
    private val extractor = ExtractorStamp("test-plain", 1)

    private fun <T> TestProxy.write(preference: Preference<T>, value: T, deviceId: String? = null) {
        sessionContext.saveData(
            if (deviceId == null) {
                RealmSetting.create(tContext, preference.id, preference.adapter.toData(value, tContext))
            } else {
                DeviceSetting.create(tContext, deviceId, preference.id, preference.adapter.toData(value, tContext))
            },
        )
    }

    private fun TestProxy.grant(source: MiaSource, granted: Boolean) {
        sessionContext.saveData(RealmSetting.create(tContext, source.preference.id, granted.toTBoolean(tContext)))
    }

    /** CS-D7's two switches — Control's "Search inside documents", which is not Mia's grant. */
    private fun TestProxy.consentToDocumentText() {
        write(InferenceCapability.TEXT_IN_DOCUMENTS.realmConsent, true)
        write(InferenceCapability.TEXT_IN_DOCUMENTS.deviceConsent, true, deviceId = MIA_TEST_DEVICE)
    }

    /**
     * Paths the index's liveness read vouches for although the file plane holds no such file — a
     * stand-in for a liveness source that is wrong, so that Mia's OWN existence check is what has
     * to drop the row (P0g).
     */
    private val ghosts = mutableMapOf<String, String>()

    private val index = InMemoryTextIndex()

    private val components = ContentSearchComponents(
        index,
        LiveDocuments { context, paths -> context.liveContentIdsAt(paths) + ghosts.filterKeys { it in paths } },
    )

    private fun proxy(scope: kotlinx.coroutines.CoroutineScope) = createMiaProxy(scope, contentSearch = components)

    /** Uploads each document and indexes its text under the content id the file plane gave it. */
    private suspend fun TestProxy.indexDocuments(vararg documents: Pair<String, String>) {
        fileService().defaultFileSystem.createFolder("/docs")
        val generation = index.generation()
        documents.forEach { (name, text) ->
            assertTrue(
                fileService().defaultFileSystem.uploadFile("/docs", name, text.encodeToByteArray()) is TResult.Success,
                "seeding /docs/$name should succeed",
            )
            val path = "/docs/$name"
            val contentId = sessionContext.liveContentIdsAt(listOf(path))[path] ?: error("no content id for $path")
            index.put(generation, contentId, extractor, text, FileTextMatch.Sources.TEXT_LAYER, truncated = false)
            index.link(generation, path, contentId)
        }
    }

    private suspend fun indexGhost(path: String, text: String) {
        val generation = index.generation()
        val contentId = "ghost-$path"
        ghosts[path] = contentId
        index.put(generation, contentId, extractor, text, FileTextMatch.Sources.TEXT_LAYER, truncated = false)
        index.link(generation, path, contentId)
    }

    private suspend fun TestProxy.ask(utterance: String): MiaAnswer =
        miaService().askMia(utterance, nowMs, "UTC").getOrNull() ?: error("askMia failed for \"$utterance\"")

    private fun MiaAnswer.hitList(): List<MiaHit> = hits.toList().filterIsInstance<MiaHit>()

    private fun MiaAnswer.text(): String = explanation.get()

    @Test
    fun theDocumentThatMentionsThePhraseIsCitedWithItsPassage() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            indexDocuments(
                "aunt.txt" to "Dear aunt, thank you for the socks.",
                "orders.txt" to "Please confirm the marmalade order for Friday, twelve jars.",
            )
        }

        val answer = proxy.ask("find the document that mentions the marmalade order")

        assertEquals(MiaAnswer.VERDICT_ANSWERED, answer.verdict.get(), answer.text())
        val hit = answer.hitList().single()
        assertEquals("/docs/orders.txt", hit.targetKey)
        assertEquals(File.ID, hit.targetType)
        assertEquals("orders.txt", hit.title.get())
        assertTrue("marmalade order" in hit.subtitle.get(), "the passage is the subline: ${hit.subtitle.get()}")
        assertTrue("inside your documents" in answer.text(), answer.text())
    }

    @Test
    fun aPhraseNoDocumentHoldsIsAnHonestEmptyAnswer() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            indexDocuments("orders.txt" to "marmalade")
        }

        // ⚠ The one case where ANSWERED with nothing is true: the index looked and found nothing.
        val answer = proxy.ask("which file says xylophone")

        assertEquals(MiaAnswer.VERDICT_ANSWERED, answer.verdict.get())
        assertEquals(0, answer.hitList().size)
    }

    /** ⚠⚠ P0g: a row the index returns for a file the file plane does not hold is never cited. */
    @Test
    fun aHitWhoseFileIsGoneIsNotCited() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            indexDocuments("orders.txt" to "the marmalade order, again")
        }
        indexGhost("/docs/deleted.txt", "marmalade order marmalade order marmalade order")

        val answer = proxy.ask("which file mentions the marmalade order")

        assertEquals(MiaAnswer.VERDICT_ANSWERED, answer.verdict.get(), answer.text())
        assertEquals(listOf("/docs/orders.txt"), answer.hitList().map { it.targetKey })
    }

    @Test
    fun revokingDocumentTextRefusesByName_andLeavesNameSearchWorking() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            indexDocuments("marmalade.txt" to "the marmalade order")
            grant(MiaSource.DOCUMENT_TEXT, granted = false)
        }

        val refused = proxy.ask("which file mentions the marmalade order")
        assertEquals(MiaAnswer.VERDICT_NO_MATCH, refused.verdict.get())
        assertTrue("documents' contents" in refused.text(), refused.text())
        assertEquals(0, refused.hitList().size)

        // ⚠⚠ The reason this is its own grant: the name search is FILES, and still answers.
        val byName = proxy.ask("find the marmalade file")
        assertEquals(MiaAnswer.VERDICT_ANSWERED, byName.verdict.get(), byName.text())
        assertEquals(listOf("/docs/marmalade.txt"), byName.hitList().map { it.targetKey })
    }

    @Test
    fun revokingFilesDoesNotRevokeDocumentText() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            indexDocuments("orders.txt" to "the marmalade order")
            grant(MiaSource.FILES, granted = false)
        }

        val answer = proxy.ask("which file mentions the marmalade order")

        // ⚠ The live-file check runs under its fixed existence policy, never under FILES, so a user
        // who hid file names from Mia can still be quoted a document they allowed.
        assertEquals(MiaAnswer.VERDICT_ANSWERED, answer.verdict.get(), answer.text())
        assertEquals(listOf("/docs/orders.txt"), answer.hitList().map { it.targetKey })
    }

    // ---- every refusal is a sentence, never ANSWERED with nothing -------------------------

    @Test
    fun withoutControlsSwitchTheAnswerNamesIt_notMiasOwnSettings() = runTest {
        val proxy = proxy(backgroundScope).apply { indexDocuments("orders.txt" to "the marmalade order") }

        val answer = proxy.ask("which file mentions the marmalade order")

        assertEquals(MiaAnswer.VERDICT_UNAVAILABLE, answer.verdict.get())
        assertEquals(0, answer.hitList().size)
        assertTrue("Search inside documents" in answer.text(), answer.text())
        assertTrue("Settings → Models" in answer.text(), answer.text())
        assertTrue("separate permission" in answer.text(), answer.text())
        assertTrue("Mia's settings" !in answer.text(), "must not point at Mia's grant, which is on: ${answer.text()}")
    }

    @Test
    fun anEmptyIndexSaysNothingHasBeenIndexedYet() = runTest {
        val proxy = proxy(backgroundScope).apply { consentToDocumentText() }

        val answer = proxy.ask("which file mentions the marmalade order")

        assertEquals(MiaAnswer.VERDICT_UNAVAILABLE, answer.verdict.get())
        assertEquals(0, answer.hitList().size)
        assertTrue("Nothing has been indexed on this device yet" in answer.text(), answer.text())
    }

    @Test
    fun aTooShortPhraseAsksForALongerOne() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            indexDocuments("ox.txt" to "an ox")
        }

        val answer = proxy.ask("which file says ox")

        assertEquals(MiaAnswer.VERDICT_UNAVAILABLE, answer.verdict.get())
        assertEquals(0, answer.hitList().size)
        assertTrue("longer word or phrase" in answer.text(), answer.text())
    }

    @Test
    fun aPlatformWithNoIndexSaysThisDeviceCannot() = runTest {
        // ⚠ The iOS posture: the graph registers the op with no index behind it.
        val proxy = createMiaProxy(backgroundScope, contentSearch = null).apply { consentToDocumentText() }

        val answer = proxy.ask("which file mentions the marmalade order")

        assertEquals(MiaAnswer.VERDICT_UNAVAILABLE, answer.verdict.get())
        assertEquals(0, answer.hitList().size)
        assertEquals("This device can't search inside documents.", answer.text())
    }

    /** Every reason the op names has its own line, and none of them is the generic one or the token. */
    @Test
    fun everyKnownReasonHasItsOwnSentence_andAnUnknownOneIsGeneric() {
        val reasons = listOf(
            ContentSearchUnavailable.Reasons.NO_CONSENT,
            ContentSearchUnavailable.Reasons.NOT_INDEXED,
            ContentSearchUnavailable.Reasons.INDEX_OUT_OF_STEP,
            ContentSearchUnavailable.Reasons.NO_INDEX,
            ContentSearchUnavailable.Reasons.QUERY_TOO_SHORT,
        )
        val lines = reasons.map { contentSearchUnavailableText(it) }
        assertEquals(reasons.size, lines.toSet().size, "each reason needs its own line: $lines")
        lines.zip(reasons).forEach { (line, reason) ->
            assertTrue(line != AskMiaImplementation.UNAVAILABLE_TEXT, "$reason fell through to the generic line")
            assertTrue(reason !in line, "$reason leaks its token: $line")
        }
        assertEquals(AskMiaImplementation.UNAVAILABLE_TEXT, contentSearchUnavailableText("somethingNew"))
    }

    /**
     * §27.6: a browser has no Control, so its switched-off sentence names Drive's Settings; every
     * other reason reads the same wherever the switch lives.
     */
    @Test
    fun aBrowsersSwitchedOffSentenceNamesDrive_notControl() {
        val web = contentSearchUnavailableText(ContentSearchUnavailable.Reasons.NO_CONSENT, MiaDocumentSearchHome.DRIVE_ON_THE_WEB)
        assertTrue("in Drive, under Settings" in web, web)
        assertTrue("Control" !in web, web)
        assertTrue("this browser" in web, web)
        val native = contentSearchUnavailableText(ContentSearchUnavailable.Reasons.NO_CONSENT)
        assertTrue("in Control, under Settings → Models" in native, native)
        assertEquals(
            contentSearchUnavailableText(ContentSearchUnavailable.Reasons.NOT_INDEXED),
            contentSearchUnavailableText(ContentSearchUnavailable.Reasons.NOT_INDEXED, MiaDocumentSearchHome.DRIVE_ON_THE_WEB),
        )
    }

    /** ⚠⚠ The op is narrowed per grant: the service check alone cannot tell the three inference sources apart. */
    @Test
    fun theValidatorDropsFilesContainingWithTheGrant() {
        val all = MiaSource.entries.toSet()
        assertTrue(FilesContaining.ID in QueryPlanLowering.policyFor(all).allowedOperationIds)
        assertTrue(FilesContaining.ID !in QueryPlanLowering.policyFor(all - MiaSource.DOCUMENT_TEXT).allowedOperationIds)
        // Revoking a sibling on the same service does not take this one with it.
        assertTrue(FilesContaining.ID in QueryPlanLowering.policyFor(all - MiaSource.VISUAL_SEARCH - MiaSource.LABELS).allowedOperationIds)
    }
}
