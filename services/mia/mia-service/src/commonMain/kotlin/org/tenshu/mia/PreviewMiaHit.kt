package org.tenshu.mia

import org.tenshu.core.Operation
import org.tenshu.core.TByteArray
import org.tenshu.core.TResult
import org.tenshu.core.asTaskInteractor
import org.tenshu.core.core.findOperation
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.int
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.string
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

/**
 * The thumbnail of a photo Mia has **already cited** (`mia-query-layer.md` §27).
 *
 * ⚠⚠ **The one place Mia's "metadata yes, content bytes no" rule (MQ-D10) bends, and only this
 * far.** The proxy answers with bytes only when all of these hold, and with empty bytes otherwise:
 *  - [typeId] is a `File` and [key] (its path) was a hit of an answer this proxy gave recently;
 *  - the `FILES` grant is on **now**, not only when the answer was made;
 *  - a thumbnail exists or can be pulled.
 *
 * ⚠ Its own op rather than a file-service read from Mia's client: Mia invokes only Mia's ops
 * (MQ-D2), so the boundary the manifest declares stays the boundary there is, and a client cannot
 * ask for the preview of a file it was never shown.
 *
 * Empty bytes mean "draw the glyph": a refusal and a missing thumbnail look the same on purpose,
 * since the row is cited either way and the user has nothing to act on.
 */
suspend fun MiaService.previewMiaHit(
    typeId: String,
    key: String,
    width: Int,
    height: Int,
): TResult<TByteArray> =
    findOperation<PreviewMiaHit>(PreviewMiaHit.ID)
        .previewMiaHit(typeId, key, width, height)
        .asTaskInteractor<TByteArray>()
        .execute()

interface PreviewMiaHit : Operation {

    override val schema: OperationSchema
        get() = Schema

    fun previewMiaHit(typeId: String, key: String, width: Int, height: Int): RequestObject

    companion object {
        const val ID = "tenshu/mia/service/previewMiaHit"

        val Schema = operation(
            id = ID,
            receiver = MiaService.Schema.toType(),
            params = {
                string(id = Params.TYPE_ID)
                string(id = Params.KEY)
                int(id = Params.WIDTH)
                int(id = Params.HEIGHT)
            },
            returnType = TByteArray.Schema.toType(),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val TYPE_ID = "$ID/typeId"
        const val KEY = "$ID/key"
        const val WIDTH = "$ID/width"
        const val HEIGHT = "$ID/height"
    }
}
