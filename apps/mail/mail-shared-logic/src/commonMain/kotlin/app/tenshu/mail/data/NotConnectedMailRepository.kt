package app.tenshu.mail.data

import app.tenshu.mail.model.AccountAnswer
import app.tenshu.mail.model.MailAccountInfo
import app.tenshu.mail.model.MailAccountSetup
import app.tenshu.mail.model.MailSendingSetup
import app.tenshu.error.ErrorCopyKey
import app.tenshu.mail.model.AddressAnswer
import app.tenshu.mail.model.AddressRegistration
import app.tenshu.mail.model.MailContactOption
import app.tenshu.mail.model.MailLabelInfo
import app.tenshu.mail.model.MailMessageDetail
import app.tenshu.mail.model.MailMessageSummary
import app.tenshu.mail.model.MailResult
import app.tenshu.mail.model.MailSearchEntry
import androidx.paging.PagingData
import app.tenshu.mail.model.MailConversation
import app.tenshu.mail.model.MailIndexState
import app.tenshu.mail.model.MailViewTotal
import kotlinx.coroutines.flow.Flow
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.flow.flowOf

/**
 * The **honest empty** mailbox a shell binds when no live client is behind it: on iOS, a device
 * Control has not provisioned (`mail-private-email-service.md` §3.9 *The iOS app*).
 *
 * Reads answer empty, and empty is an answer: the view models leave `loading` and show an empty
 * folder, which the shell explains with its not-connected screen. Every write fails with
 * [ErrorCopyKey.CONTROL_NOT_RUNNING], so a composer never closes on a send that did not happen.
 *
 * ⚠⚠ Never a mock with mail in it: a mailbox that shows messages the user does not have would be
 * read, answered and trusted.
 */
class NotConnectedMailRepository : MailRepository {

    override fun messages(): Flow<List<MailMessageSummary>> = flowOf(emptyList())

    override fun conversationsPaged(folder: String, label: String?, readContext: CoroutineContext): Flow<PagingData<MailConversation>> =
        flowOf(PagingData.empty())

    override fun viewTotals(): Flow<List<MailViewTotal>> = flowOf(emptyList())

    /**
     * Built: empty is this mailbox's answer, which the not-connected screen explains. A build
     * "under way" here would be a Control that is not there, said as if it were.
     */
    override fun threadIndexState(): Flow<MailIndexState?> = flowOf(MailIndexState(generation = 1L, leaseUntilEpochMs = 0L))

    override suspend fun threadMessages(threadId: String): List<MailMessageSummary>? = null

    override suspend fun unreadInView(folder: String, label: String?): List<String>? = null

    override fun watchMessage(messageId: String): Flow<MailMessageSummary?> = flowOf(null)

    override fun labels(): Flow<List<MailLabelInfo>> = flowOf(emptyList())

    override fun thread(threadId: String): Flow<List<MailMessageDetail>> = flowOf(emptyList())

    override fun searchable(): Flow<List<MailSearchEntry>> = flowOf(emptyList())

    override fun imagesAlwaysFrom(): Flow<Set<String>> = flowOf(emptySet())

    override suspend fun setImagesAlwaysFrom(fingerprint: String, always: Boolean): Boolean = false

    override fun ownAddresses(): Flow<Set<String>> = flowOf(emptySet())

    /** `null`, not empty: an import must never run on a list it could not read. */
    override suspend fun readOwnAddresses(): Set<String>? = null

    override suspend fun setOwnAddress(address: String, own: Boolean): Boolean = false

    override fun receivingAddresses(): Flow<Set<String>> = flowOf(emptySet())

    override suspend fun registerAddress(address: String): AddressAnswer = AddressAnswer(AddressRegistration.NOT_SIGNED_IN)

    override suspend fun releaseAddress(address: String): AddressRegistration = AddressRegistration.NOT_SIGNED_IN

    override suspend fun rotateInboxKey(): AddressRegistration = AddressRegistration.NOT_SIGNED_IN

    override fun accounts(): Flow<List<MailAccountInfo>> = flowOf(emptyList())

    override suspend fun addAccount(setup: MailAccountSetup, password: String): AccountAnswer = AccountAnswer.FAILED

    override suspend fun setAccountSending(accountId: String, sending: MailSendingSetup): AccountAnswer = AccountAnswer.FAILED

    override suspend fun removeAccount(accountId: String): MailResult<Unit> = MailResult.Failure(ErrorCopyKey.UNEXPECTED)

    override suspend fun mirrorAccounts(): MailResult<Unit> = MailResult.Failure(ErrorCopyKey.UNEXPECTED)

    override suspend fun publishDraft(messageId: String) = Unit

    override fun contacts(): Flow<List<MailContactOption>> = flowOf(emptyList())

    override suspend fun message(messageId: String): MailMessageDetail? = null

    override fun newDraftId(): String = "m-not-connected"

    override suspend fun saveDraft(
        messageId: String,
        recipients: List<String>,
        subject: String,
        body: String,
        threadId: String?,
        fromAccountId: String?,
        replyToMessageId: String?,
    ): MailResult<Unit> = REFUSED

    override suspend fun send(messageId: String): MailResult<Unit> = REFUSED

    override suspend fun move(messageIds: List<String>, folder: String): MailResult<Unit> = REFUSED

    override suspend fun setRead(messageIds: List<String>, read: Boolean): MailResult<Unit> = REFUSED

    override fun newLabelId(): String = "l-not-connected"

    override suspend fun createLabel(labelId: String, kind: String, name: String, color: String, parentId: String?): MailResult<Unit> = REFUSED

    override suspend fun updateLabel(labelId: String, name: String, color: String, notify: Boolean): MailResult<Unit> = REFUSED

    override suspend fun deleteLabel(labelId: String): MailResult<Unit> = REFUSED

    override suspend fun reorderLabel(labelId: String, beforeLabelId: String?): MailResult<Unit> = REFUSED

    override suspend fun applyLabel(messageIds: List<String>, labelId: String): MailResult<Unit> = REFUSED

    override suspend fun removeLabel(messageIds: List<String>, labelId: String): MailResult<Unit> = REFUSED

    override suspend fun delete(messageIds: List<String>): MailResult<Unit> = REFUSED

    override suspend fun addAttachment(messageId: String, fileName: String, mimeType: String, bytes: ByteArray): MailResult<Unit> = REFUSED

    override suspend fun importMessage(
        bytes: ByteArray,
        ownAddresses: Set<String>,
        gmailLabels: Boolean,
        thunderbirdFlags: Int?,
    ): MailResult<Boolean> = REFUSED

    override suspend fun removeAttachment(messageId: String, attachmentId: String): MailResult<Unit> = REFUSED

    override suspend fun attachmentData(attachmentId: String): MailResult<ByteArray?> = REFUSED

    override suspend fun sync(): MailResult<MailSyncSummary> = REFUSED

    private companion object {
        val REFUSED = MailResult.Failure(ErrorCopyKey.CONTROL_NOT_RUNNING)
    }
}
