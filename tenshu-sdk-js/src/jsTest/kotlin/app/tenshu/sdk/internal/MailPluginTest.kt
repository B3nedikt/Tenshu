package app.tenshu.sdk.internal

import org.tenshu.mail.AddMailAttachment
import org.tenshu.mail.ApplyMailLabel
import org.tenshu.mail.CreateMailLabel
import org.tenshu.mail.DeleteMailLabel
import org.tenshu.mail.RemoveMailLabel
import org.tenshu.mail.ReorderMailLabel
import org.tenshu.mail.UpdateMailLabel
import org.tenshu.mail.DeleteMailMessage
import org.tenshu.mail.GetMailAttachmentData
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailLabelEntry
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MoveMailMessage
import org.tenshu.mail.ImportMailMessage
import org.tenshu.mail.PublishMailDraft
import org.tenshu.mail.RemoveMailAttachment
import org.tenshu.mail.SaveMailDraft
import org.tenshu.mail.SendMailMessage
import org.tenshu.mail.SetMailMessageRead
import org.tenshu.mail.SyncMail
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Holds `MailPlugin` to its KDoc: the browser is a sync peer of mail (schema, the merger, the local
 * operations) and nothing that opens a connection.
 */
class MailPluginTest {

    private val mailOps = listOf(
        SaveMailDraft.ID, MoveMailMessage.ID, SetMailMessageRead.ID, DeleteMailMessage.ID,
        SendMailMessage.ID, SyncMail.ID,
        AddMailAttachment.ID, RemoveMailAttachment.ID, PublishMailDraft.ID, ImportMailMessage.ID, GetMailAttachmentData.ID,
        CreateMailLabel.ID,
        UpdateMailLabel.ID,
        DeleteMailLabel.ID,
        ReorderMailLabel.ID,
        ApplyMailLabel.ID,
        RemoveMailLabel.ID,
    )

    @Test
    fun mailIsRegisteredOnce_beforeSync() {
        val ids = JsRuntimeBuilder.orderedPlugins.map { it.id }
        assertEquals(1, ids.count { it == "mail" })
        assertTrue(ids.indexOf("mail") < ids.indexOf("sync"), "got $ids")
    }

    /**
     * ⚠⚠ Without the merger a tab resolves two devices' copies of a message last-writer-wins, and
     * syncs a message the user archived back into the inbox.
     */
    @Test
    fun itContributesTheMessageAndLabelMergers() {
        assertEquals(listOf(MailMessage.ID, MailLabelEntry.ID, MailLabel.ID), MailPlugin.mergers.map { it.typeId })
    }

    @Test
    fun itsFactoryAnswersExactlyTheMailOps() {
        val factory = assertNotNull(MailPlugin.operationFactory(JsRuntime))
        for (id in mailOps) assertNotNull(factory(id), "$id must dispatch on web")
        assertNull(factory("tenshu/file/system/uploadFiles"))
        assertNull(factory("tenshu/mail/servicex/saveMailDraft"))
    }
}
