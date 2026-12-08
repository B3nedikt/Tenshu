package org.tenshu.mail.proxy

import org.tenshu.core.Data
import org.tenshu.core.TByteArray
import org.tenshu.core.common.content.contentEdgeOf
import org.tenshu.core.common.proxy.ExternalPropertyWriter
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.SchemaRegistry
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.entity.DataId
import org.tenshu.mail.Bytes
import org.tenshu.mail.MailAttachment

/**
 * Where the content plane puts a mail content piece's bytes on this device
 * (`docs/proposals/mail-private-email-service.md` §3.8): the file store, under
 * [MailAttachment.localPathOf] of the row's `blobId`. The twin of `WorkoutStreamsPropertyWriter`.
 *
 * ⚠⚠ Registered in every host's `DelegatingExternalPropertyWriter` (the three
 * `PlatformProxyModule`s, `JsRuntime`, `SystemTestPlatformModule`); a host without it refuses the
 * bytes. `OnDemandWriterCompletenessTest` holds the list to the schema.
 *
 * Answers nothing for a row this device does not hold yet: the on-demand resolve is retried once
 * the row lands.
 */
class MailAttachmentBytesPropertyWriter(
    private val fileDatabase: FileDatabase,
) : ExternalPropertyWriter {

    override fun supports(propertyId: String): Boolean = propertyId == MailAttachment.Bytes.id

    override fun write(sessionContext: SessionContext, targetEntityId: DataId, propertyId: String, value: Data) {
        val bytes = value as? TByteArray ?: return
        val path = resolveExternalPath(sessionContext, targetEntityId, propertyId) ?: return
        fileDatabase.writeByteArray(filePath = path, bytes = bytes)
    }

    override fun resolveExternalPath(sessionContext: SessionContext, targetEntityId: DataId, propertyId: String): String? {
        if (!supports(propertyId)) return null
        val row = sessionContext.database.getData(targetEntityId) as? MailAttachment ?: return null
        return MailAttachment.localPathOf(row.blobId.get())
    }

    /**
     * The piece's content identity: its `MailAttachment.ContentRef` slot, through the schema's
     * declaration, else the row's `blobId`, which the slot always equals.
     */
    override fun resolveContentId(sessionContext: SessionContext, targetEntityId: DataId, propertyId: String): String? {
        if (!supports(propertyId)) return null
        val registry = sessionContext.schemaProvider as? SchemaRegistry
        val entity = sessionContext.database.getData(targetEntityId, asEntity = true) ?: return null
        registry?.let { contentEdgeOf(it, entity, propertyId) }?.contentId?.takeIf { it.isNotBlank() }?.let { return it }
        val row = sessionContext.database.getData(targetEntityId) as? MailAttachment ?: return null
        return row.blobId.get().takeIf { it.isNotBlank() }
    }
}
