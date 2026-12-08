package org.tenshu.file.impl

import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.File
import org.tenshu.core.file.GetStoredText
import org.tenshu.core.file.system.hasDotSegment
import org.tenshu.core.schema.propertyRef
import org.tenshu.file.proxy.FileBytesPropertyWriter

/**
 * Reads a stored extracted-text blob ([GetStoredText]): local bytes only, null when this device holds
 * none. ⚠ An unknown kind, or a content id with a dot segment, is null rather than a path built from
 * it, so neither a caller nor a peer that wrote the row can address a key outside `/.text/`.
 */
internal class GetStoredTextImplementation(
    private val fileDatabase: FileDatabase,
) : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val file = caller as? Composite
            ?: (params?.get(GetStoredText.Params.FILE) as? Composite)
            ?: error("Parameter ${GetStoredText.Params.FILE} is required")
        val kind = (params?.get(GetStoredText.Params.KIND) as? TString)?.get()
            ?.takeIf { it in FileBytesPropertyWriter.TEXT_KINDS }
            ?: return null as T
        val contentId = (sessionContext.resolveProperty(file, propertyRef(File.ContentId.id)) as? TString)
            ?.get()?.takeIf { it.isNotEmpty() } ?: return null as T
        // ⚠ The content id comes from a synced row any realm device can write: a `..` in it would
        // otherwise address a key outside `/.text/`.
        val path = FileBytesPropertyWriter.textPath(contentId, kind)
        if (hasDotSegment(path)) return null as T
        return fileDatabase.readBytes(path) as T
    }
}
