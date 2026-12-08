package org.tenshu.mia.proxy.impl

import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.LocalTaskExecutor
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.util.runCatchingCancellable
import org.tenshu.core.core.dataFactory
import org.tenshu.core.entity.Entity
import org.tenshu.core.entity.get
import org.tenshu.core.file.File
import org.tenshu.core.file.GetStoredThumbnail
import org.tenshu.core.file.Preview
import org.tenshu.core.get
import org.tenshu.core.number.TInteger
import org.tenshu.core.toTByteArray
import org.tenshu.mia.MiaSource
import org.tenshu.mia.PreviewMiaHit
import org.tenshu.mia.proxy.MiaActionRegistry
import org.tenshu.mia.proxy.QueryPlanLowering
import org.tenshu.mia.proxy.readMiaGrants

/**
 * [PreviewMiaHit]: the thumbnail of a photo an answer cited (`mia-query-layer.md` §27).
 *
 * ⚠⚠ Three checks, in this order, each answered with empty bytes (the row keeps its glyph):
 *  1. the target is a `File`, the only type a thumbnail exists for;
 *  2. [actions] says an answer cited that path: the op cannot draw a file Mia never showed;
 *  3. the `FILES` grant is on **now**: switching it off stops thumbnails already on screen from
 *     loading, the same moment it stops new answers.
 *
 * Then Drive's two reads: the preview, and on a miss a pull of the LIST rung and the preview again
 * (`TenshuFilesRepository.getPreview`). ⚠⚠ The size is clamped to [MAX_EDGE_PX] first.
 */
internal class PreviewMiaHitImplementation(
    private val actions: MiaActionRegistry,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val typeId = (params?.get(PreviewMiaHit.Params.TYPE_ID) as? TString)?.get().orEmpty()
        val path = (params?.get(PreviewMiaHit.Params.KEY) as? TString)?.get().orEmpty()
        // ⚠⚠ Clamped to the LIST rung, whatever the caller asks. Above it `GetPreview` decodes the
        // ORIGINAL on a device holding the bytes and returns it at up to its own size (or renders
        // a PDF's page), so an uncapped request turned "a thumbnail of a cited row" into the photo
        // itself. At or below it the resolver serves the stored thumbnail without reading the file.
        val width = minOf((params?.get(PreviewMiaHit.Params.WIDTH) as? TInteger)?.get() ?: 0L, MAX_EDGE_PX.toLong()).toInt()
        val height = minOf((params?.get(PreviewMiaHit.Params.HEIGHT) as? TInteger)?.get() ?: 0L, MAX_EDGE_PX.toLong()).toInt()
        val none = ByteArray(0).toTByteArray(sessionContext.context)

        if (typeId != File.ID || path.isEmpty() || width <= 0 || height <= 0) return none as T
        if (!actions.wasCited(path)) return none as T
        if (MiaSource.FILES !in sessionContext.readMiaGrants()) return none as T

        val lowering = QueryPlanLowering(sessionContext.context)
        val bytes = read(sessionContext, lowering.lowerFilePreview(path, width, height))
            ?: run {
                runCatchingCancellable { run(sessionContext, lowering.lowerThumbnailPull(path)) }
                read(sessionContext, lowering.lowerFilePreview(path, width, height))
            }
        return (bytes?.toTByteArray(sessionContext.context) ?: none) as T
    }

    /** The preview bytes of the one row [callstack] reads, or `null` when there are none. */
    private suspend fun read(sessionContext: SessionContext, callstack: List<Data>): ByteArray? {
        val result = runCatchingCancellable { run(sessionContext, callstack) }.getOrNull()
        // `Get` on the searched `Maybe`: the one row, or null when the path is gone.
        @Suppress("UNCHECKED_CAST")
        val row = (result as? TResult.Success<*>)?.value as? Entity<File> ?: return null
        return row.get(File.Preview)?.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    private suspend fun run(sessionContext: SessionContext, callstack: List<Data>): TResult<*> =
        LocalTaskExecutor(sessionContext).executeAsync(
            sessionContext.context.dataFactory().createList<Data>(callstack),
        )

    internal companion object {
        /** The LIST thumbnail rung's edge: the most this op ever asks the file plane for. */
        const val MAX_EDGE_PX = GetStoredThumbnail.LIST_PX
    }
}
