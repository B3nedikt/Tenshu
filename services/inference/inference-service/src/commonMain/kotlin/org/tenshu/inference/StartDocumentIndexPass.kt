package org.tenshu.inference

import org.tenshu.core.Data
import org.tenshu.core.Operation
import org.tenshu.core.TResult
import org.tenshu.core.asTaskInteractor
import org.tenshu.core.core.findOperation
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

/**
 * **Index my documents now** — the user-initiated document pass (`drive-content-search.md` §17),
 * [StartMediaIndexPass]'s twin for the text index.
 *
 * ⚠⚠ **It returns as soon as the pass has STARTED, not when it ends**, for [StartMediaIndexPass]'s
 * reason. Progress is read by Control's Models screen in-process, from the pass's own holder.
 *
 * ⚠⚠ **Distinct from [DocumentIndexPass], which stays `HeadlessSafe` and scheduler-only.** Both
 * run through one runner: a press while the scheduled pass works REPLACES it (the scheduled one
 * would stop the moment the device is in use), and a second press joins the first. Both take the
 * pass slot the image pass holds, so a press while a photo pass runs waits for it.
 *
 * ⚠ Held to the manual bar — battery not low — not to idle and charging: the person is holding
 * the device. What it still respects is the user's pause, the one both passes read.
 *
 * Fails with [IndexPassRefused] — [IndexPassRefused.Reasons.NO_INDEX], `PAUSED`, `NO_CONSENT` or
 * `NOT_READY` — rather than succeeding silently.
 */
suspend fun InferenceService.startDocumentIndexPass(): TResult<Data?> =
    findOperation<StartDocumentIndexPass>(StartDocumentIndexPass.ID)
        .startDocumentIndexPass()
        .asTaskInteractor<Data?>()
        .execute()

interface StartDocumentIndexPass : Operation {

    override val schema: OperationSchema get() = Schema

    fun startDocumentIndexPass(): RequestObject

    companion object {
        const val ID = "${InferenceService.ID}/startDocumentIndexPass"

        val Schema = operation(
            id = ID,
            receiver = InferenceService.Schema.toType(),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }
}
