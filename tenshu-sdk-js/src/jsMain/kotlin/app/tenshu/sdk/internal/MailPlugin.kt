package app.tenshu.sdk.internal

import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.mail.client.mailServiceClientModule
import org.tenshu.mail.common.mailServiceCommonModule
import org.tenshu.mail.proxy.MailLabelEntryMerger
import org.tenshu.mail.proxy.MailLabelMerger
import org.tenshu.mail.proxy.MailMessageMerger
import org.tenshu.mail.proxy.MailProxyComponents
import org.tenshu.mail.proxy.initMailService
import org.tenshu.mail.proxy.mailServiceProxyImplementationFactory
import kotlin.js.Date

/**
 * Mail-service plugin (`docs/proposals/mail-private-email-service.md` §3.6, *Wired into Control*).
 *
 * The browser is a sync peer, so it must hold the mail schema and **[MailMessageMerger]**: without
 * the schema sync drops mail rows at ingest, and without the merger a browser tab would resolve two
 * devices' copies of a message last-writer-wins and sync an archived message back into the inbox.
 *
 * What it does here:
 *  - **schema and merger**, as above;
 *  - **the local operations** (drafts, move, read, delete, send): each is a store write. A message
 *    sent from the browser is queued in the outbox, which syncs, and one of the user's other
 *    devices delivers it;
 *  - **`initMailService`**: `installRelationMaintainer()`, a data observer that starts no job.
 *    ⚠ Without the thread index (`threadIndex = false`): its maintainer builds the index at start,
 *    which is background work a tab does not run (`NoBackgroundWorkInATabTest`). The index is
 *    local and never synced, so `MailService.views` and `viewTotals` are empty in a tab.
 *
 * ⚠⚠ **No transport and no attachments, by construction.** The components carry no mail server
 * and no file store, so in the browser `SyncMail` reports `not-configured`, attaching a file is
 * refused, and nothing here opens a connection: the mail server is a host the apex page's
 * `connect-src` does not name, and the browser has no share-plane client. A tab also runs no
 * sync-cycle hook for mail. Giving the browser a transport is a change of its own, with a CSP
 * change in it, and it takes away what the Mail entry in `WebVersionCaps` rests on.
 *
 * `MailPluginTest` holds the plugin to that.
 */
internal object MailPlugin : JsRuntimePlugin {
    override val id: String = "mail"

    override val schemaConfigs =
        listOf(mailServiceCommonModule, mailServiceClientModule)

    override val mergers = listOf(MailMessageMerger(), MailLabelEntryMerger(), MailLabelMerger())

    override fun operationFactory(ctx: RuntimeContext) =
        OperationImplementationFactory { id ->
            mailServiceProxyImplementationFactory(id) {
                MailProxyComponents(
                    // ⚠ The wall clock: the merger orders two devices' changes by these stamps.
                    nowEpochMs = { Date.now().toLong() },
                    // Read per dispatch. Without it a delete never leaves this tab.
                    tombstoneEmitter = ctx.tombstoneEmitterHolder.emitter,
                    transport = null,
                    attachments = null,
                )
            }
        }

    override fun initialize(sessionContext: SessionContext, runtime: RuntimeContext) {
        // No file store for mail on the web (`attachments = null`), so nothing to note or sweep.
        // No thread index either: see the class KDoc.
        sessionContext.initMailService(attachmentFiles = null, threadIndex = false)
    }
}
