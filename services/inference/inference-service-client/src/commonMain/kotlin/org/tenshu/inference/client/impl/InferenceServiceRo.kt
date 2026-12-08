package org.tenshu.inference.client.impl

import org.tenshu.core.core.TComponent
import org.tenshu.core.collection.list.TList
import org.tenshu.core.common.impl.ServiceRo
import org.tenshu.core.core.TContext
import org.tenshu.core.request.RequestChain
import org.tenshu.inference.AmountMention
import org.tenshu.inference.DocumentFacts
import org.tenshu.inference.ExtractedTextMark
import org.tenshu.inference.InferenceService
import org.tenshu.inference.MediaLabel

internal class InferenceServiceRo(
    override val requestChain: RequestChain,
    context: TContext,
) : InferenceService, ServiceRo(requestChain, context) {

    override val components: Map<String, TComponent>
        get() = context.components

    override val labels: TList<MediaLabel>
        get() = serviceRelation(InferenceService.Relations.LABELS, MediaLabel.Schema)

    override val amountMentions: TList<AmountMention>
        get() = serviceRelation(InferenceService.Relations.AMOUNT_MENTIONS, AmountMention.Schema)

    override val documentFacts: TList<DocumentFacts>
        get() = serviceRelation(InferenceService.Relations.DOCUMENT_FACTS, DocumentFacts.Schema)

    override val extractedTextMarks: TList<ExtractedTextMark>
        get() = serviceRelation(InferenceService.Relations.EXTRACTED_TEXT_MARKS, ExtractedTextMark.Schema)
}
