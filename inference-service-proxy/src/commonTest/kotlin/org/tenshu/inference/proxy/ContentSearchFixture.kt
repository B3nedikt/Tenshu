package org.tenshu.inference.proxy

import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.entity.Entity
import org.tenshu.inference.FileTextMatch
import org.tenshu.inference.InferenceCapability
import org.tenshu.preference.DeviceSetting
import org.tenshu.preference.Preference
import org.tenshu.preference.RealmSetting

/** What the content-search tests share: one device, its consent rows, and a library that is a map. */
internal const val CONTENT_SEARCH_DEVICE = "device-a"

internal val PLAIN_TEXT = ExtractorStamp("plainText", 1)

internal fun <T> TestProxy.write(preference: Preference<T>, value: T, deviceId: String? = null) {
    executionContext.saveData(
        if (deviceId == null) {
            Entity.create<RealmSetting>(
                context = tContext,
                composite = RealmSetting.create(
                    context = tContext,
                    preferenceId = preference.id,
                    value = preference.adapter.toData(value, tContext),
                ),
            )
        } else {
            Entity.create<DeviceSetting>(
                context = tContext,
                composite = DeviceSetting.create(
                    context = tContext,
                    deviceId = deviceId,
                    preferenceId = preference.id,
                    value = preference.adapter.toData(value, tContext),
                ),
            )
        },
    )
}

internal fun TestProxy.consentToDocumentText() {
    write(InferenceCapability.TEXT_IN_DOCUMENTS.realmConsent, true)
    write(InferenceCapability.TEXT_IN_DOCUMENTS.deviceConsent, true, deviceId = CONTENT_SEARCH_DEVICE)
}

/**
 * A library held in a map — `path → contentId` — standing for the realm's `File` rows: what a walk
 * returns and what the liveness read answers come from the same place, as they do in production.
 */
internal class FakeLibrary {
    val files = LinkedHashMap<String, String?>()
    val texts = HashMap<String, DocumentText>()

    /** How many times each path's bytes were asked for. ⚠ The lazy-read tests count this. */
    val reads = HashMap<String, Int>()

    /** Run inside a read, before it answers — for a test that changes the world mid-pass. */
    var onRead: (suspend (String) -> Unit)? = null

    val totalReads: Int get() = reads.values.sum()

    fun put(path: String, contentId: String?, text: String) {
        files[path] = contentId
        texts[path] = DocumentText.Extracted(text, FileTextMatch.Sources.TEXT_LAYER)
    }

    fun put(path: String, contentId: String?, outcome: DocumentText) {
        files[path] = contentId
        texts[path] = outcome
    }

    fun documents(extractor: ExtractorStamp = PLAIN_TEXT): List<IndexableDocument> = files.map { (path, contentId) ->
        IndexableDocument(path, contentId, extractor) {
            reads[path] = (reads[path] ?: 0) + 1
            onRead?.invoke(path)
            texts.getValue(path)
        }
    }

    val live = LiveDocuments { _: ExecutionContext, paths: List<String> ->
        paths.mapNotNull { path -> files[path]?.let { path to it } }.toMap()
    }

    fun completeWalk(extractor: ExtractorStamp = PLAIN_TEXT): DocumentWalk = DocumentWalk.complete(documents(extractor), live)

    fun partialWalk(): DocumentWalk = DocumentWalk.partial(documents())
}
