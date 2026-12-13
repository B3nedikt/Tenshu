package org.tenshu.mail.proxy

import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.relation.installRelationMaintainer
import org.tenshu.mail.proxy.impl.installRemovedMailBytesRecorder

/**
 * Installs the mail service's proxy-side observers.
 *
 * `MailService.messages`, `outbox` and `attachments` are declared `maintained = true`, so the generic
 * `RelationMaintainer` files every locally-known row. ⚠ Without it a row arriving **via sync**
 * would land in the store but stay invisible — and an outbox entry another device queued would
 * never be delivered from this one.
 *
 * ⚠⚠ A host that runs this service must also register [MailMessageMerger] with its sync merger
 * registry. This function cannot: the registry belongs to the sync engine, not to the
 * `SessionContext`.
 *
 * @param attachmentFiles the file store mail pieces' bytes live in, the one `MailAttachmentStore`
 *   holds; `null` on a host with none (the web), which then installs no observer for it. Every piece row removed on this device, by another device's
 *   tombstone too, notes its file there, and `SyncMail` deletes the ones no row names any more.
 *   ⚠ A supplier, read at each removal: the web runtime's file store hydrates after init.
 */
fun SessionContext.initMailService(attachmentFiles: (() -> FileDatabase?)?) {
    installRelationMaintainer()
    attachmentFiles?.let { installRemovedMailBytesRecorder(it) }
}
