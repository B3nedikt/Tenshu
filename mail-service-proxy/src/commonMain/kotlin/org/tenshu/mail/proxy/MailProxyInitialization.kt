package org.tenshu.mail.proxy

import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.relation.installRelationMaintainer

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
 * `ExecutionContext`.
 */
fun ExecutionContext.initMailService() {
    installRelationMaintainer()
}
