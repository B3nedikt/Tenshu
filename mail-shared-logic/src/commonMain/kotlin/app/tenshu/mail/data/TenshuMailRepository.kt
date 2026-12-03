package app.tenshu.mail.data

import app.tenshu.error.ErrorCopyKey
import app.tenshu.error.errorCopyKey
import app.tenshu.mail.model.MailAttachmentInfo
import app.tenshu.mail.model.MailContactOption
import app.tenshu.mail.model.MailMessageDetail
import app.tenshu.mail.model.MailMessageSummary
import app.tenshu.mail.model.MailPerson
import app.tenshu.mail.model.MailResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onStart
import kotlin.random.Random
import org.tenshu.contact.Person
import org.tenshu.contact.TenshuIdentity
import org.tenshu.contact.client.contactService
import org.tenshu.contact.displayName
import org.tenshu.contact.fingerprint
import org.tenshu.contact.personId
import org.tenshu.core.Data
import org.tenshu.core.InvalidParameter
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.fields
import org.tenshu.core.collection.list.flow
import org.tenshu.core.collection.list.getAll
import org.tenshu.core.collection.list.select
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.entity.Entity
import org.tenshu.core.toTByteArray
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailOutboxEntry
import org.tenshu.mail.MailParty
import org.tenshu.mail.addMailAttachment
import org.tenshu.mail.attachmentCount
import org.tenshu.mail.attachmentId
import org.tenshu.mail.body
import org.tenshu.mail.client.mailService
import org.tenshu.mail.contentId
import org.tenshu.mail.deleteMailMessage
import org.tenshu.mail.editedAtEpochMs
import org.tenshu.mail.fileName
import org.tenshu.mail.folder
import org.tenshu.mail.getMailAttachmentData
import org.tenshu.mail.messageId
import org.tenshu.mail.mimeType
import org.tenshu.mail.moveMailMessage
import org.tenshu.mail.origin
import org.tenshu.mail.partiesEncoded
import org.tenshu.mail.position
import org.tenshu.mail.preview
import org.tenshu.mail.read
import org.tenshu.mail.receivedAtEpochMs
import org.tenshu.mail.recipientFingerprint
import org.tenshu.mail.removeMailAttachment
import org.tenshu.mail.saveMailDraft
import org.tenshu.mail.sendMailMessage
import org.tenshu.mail.sentAtEpochMs
import org.tenshu.mail.setMailMessageRead
import org.tenshu.mail.sizeBytes
import org.tenshu.mail.state
import org.tenshu.mail.subject
import org.tenshu.mail.syncMail
import org.tenshu.mail.threadId
import org.tenshu.mail.unavailable

/**
 * [MailRepository] over the real `:mail-service`, through Control.
 *
 * ## How a read works
 *
 * The messages relation is read whole and narrowed in memory. ⚠ There is no index over folder or
 * thread to push the narrowing into, and a mailbox row without its body is small; the listing
 * therefore never projects `body`, which is the one large field. The thread view does project it,
 * for every message, and keeps one thread: correct at the size a mailbox is today, and the first
 * thing to replace when it is not (a thread index, §3.9 *Owed*).
 *
 * ⚠ A read of the messages that fails, or that Control never answers, emits **nothing**: the
 * screen keeps what it showed and the shell's reachability banner explains why
 * (`mailControlReachability`). Names, attachments and delivery state fall back to empty.
 */
class TenshuMailRepository(
    private val client: TenshuClient,
    /** Mints the id of a new draft ([newDraftId]). A seam so a test gets ids it can name. */
    private val newMessageId: () -> String = { "m-" + Random.nextBytes(16).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') } },
) : MailRepository {

    private val mail get() = client.mailService

    override fun messages(): Flow<List<MailMessageSummary>> =
        combine(summaryRows(), names()) { rows, names -> rows.map { it.toSummary(names) } }

    override fun thread(threadId: String): Flow<List<MailMessageDetail>> =
        combine(detailRows(), attachmentRows(), outboxRows(), names()) { rows, attachments, outbox, names ->
            rows.filter { it.threadId.get() == threadId }
                .map { it.toDetail(names, attachments, outbox) }
                .sortedWith(compareBy<MailMessageDetail> { it.summary.atEpochMs }.thenBy { it.summary.messageId })
        }

    override fun contacts(): Flow<List<MailContactOption>> = names().map { names ->
        names.map { (fingerprint, name) -> MailContactOption(fingerprint, name) }
            .sortedWith(compareBy<MailContactOption> { it.name.lowercase() }.thenBy { it.fingerprint })
    }

    override suspend fun message(messageId: String): MailMessageDetail? = try {
        val rows = mail.messages.select { fields(*DETAIL_FIELDS) }.getAll().rowsOrNull()
        val row = rows?.firstOrNull { it.messageId.get() == messageId }
        // ⚠ A failed read of the attachments is a failed read of the message: a composer shown
        // a draft without them would let the user send it without them.
        val attachments = if (row == null) null else mail.attachments.select { fields(*ATTACHMENT_FIELDS) }.getAll().rowsOrNull()
        if (row == null || attachments == null) null else row.toDetail(currentNames(), attachments, emptyList())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // A dead dispatch may throw rather than fold.
        null
    }

    // ── writes ───────────────────────────────────────────────────────────────

    override fun newDraftId(): String = newMessageId()

    override suspend fun saveDraft(
        messageId: String,
        recipientFingerprints: List<String>,
        subject: String,
        body: String,
        threadId: String?,
    ): MailResult<Unit> {
        val recipients = recipientFingerprints.distinct().map { MailParty(role = MailParty.Role.TO, fingerprint = it) }
        return write { mail.saveMailDraft(messageId, recipients, subject, body, threadId) }
    }

    override suspend fun send(messageId: String): MailResult<Unit> = write { mail.sendMailMessage(messageId) }

    override suspend fun move(messageIds: List<String>, folder: String): MailResult<Unit> =
        each(messageIds) { mail.moveMailMessage(it, folder) }

    override suspend fun setRead(messageIds: List<String>, read: Boolean): MailResult<Unit> =
        each(messageIds) { mail.setMailMessageRead(it, read) }

    override suspend fun delete(messageIds: List<String>): MailResult<Unit> =
        each(messageIds) { mail.deleteMailMessage(it) }

    override suspend fun addAttachment(messageId: String, fileName: String, mimeType: String, bytes: ByteArray): MailResult<Unit> =
        write { mail.addMailAttachment(messageId, fileName, mimeType, bytes.toTByteArray(client.environment.tContext)) }

    override suspend fun removeAttachment(messageId: String, attachmentId: String): MailResult<Unit> =
        write { mail.removeMailAttachment(messageId, attachmentId) }

    override suspend fun attachmentData(attachmentId: String): MailResult<ByteArray?> =
        result { mail.getMailAttachmentData(attachmentId) }.map { it?.get() }

    override suspend fun sync(): MailResult<MailSyncSummary> = result { mail.syncMail() }.map { result ->
        MailSyncSummary(
            received = result?.received?.get()?.toInt() ?: 0,
            delivered = result?.delivered?.get()?.toInt() ?: 0,
            failed = result?.failed?.get()?.toInt() ?: 0,
            pending = result?.pending?.get()?.toInt() ?: 0,
            sendOutcome = result?.sendOutcome?.get().orEmpty(),
            collectOutcome = result?.collectOutcome?.get().orEmpty(),
        )
    }

    /** Runs [op] for each id and stops at the first failure, which is the result. */
    private suspend fun each(ids: List<String>, op: suspend (String) -> TResult<Data?>): MailResult<Unit> {
        for (id in ids) {
            val result = write { op(id) }
            if (result is MailResult.Failure) return result
        }
        return MailResult.Success(Unit)
    }

    private suspend fun write(op: suspend () -> TResult<Data?>): MailResult<Unit> = result(op).map { }

    /**
     * ⚠ The one place a failure becomes a [MailResult.Failure]: a typed error as its key, a
     * refused parameter with the service's reason code, and anything thrown (a dead dispatch may
     * throw rather than fold) as the generic key. Never an error's own message.
     */
    private suspend fun <T : Data?> result(op: suspend () -> TResult<T>): MailResult<T?> = try {
        when (val result = op()) {
            is TResult.Failure<*> -> {
                val error = result.error
                MailResult.Failure(error.errorCopyKey(), (error as? InvalidParameter)?.reason?.get())
            }
            else -> @Suppress("UNCHECKED_CAST") MailResult.Success((result as TResult.Success<T>).value)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        MailResult.Failure(ErrorCopyKey.UNEXPECTED)
    }

    // ── reads ────────────────────────────────────────────────────────────────

    private fun summaryRows(): Flow<List<Entity<MailMessage>>> =
        mail.messages.select { fields(*SUMMARY_FIELDS) }.flow().mapNotNull { it.rowsOrNull() }.answered()

    private fun detailRows(): Flow<List<Entity<MailMessage>>> =
        mail.messages.select { fields(*DETAIL_FIELDS) }.flow().mapNotNull { it.rowsOrNull() }.answered()

    private fun attachmentRows(): Flow<List<Entity<MailAttachment>>> =
        mail.attachments.select { fields(*ATTACHMENT_FIELDS) }.flow().map { it.rows() }.quiet()

    private fun outboxRows(): Flow<List<Entity<MailOutboxEntry>>> =
        mail.outbox.select {
            fields(MailOutboxEntry.Field.MESSAGE_ID, MailOutboxEntry.Field.RECIPIENT_FINGERPRINT, MailOutboxEntry.Field.STATE)
        }.flow().map { it.rows() }.quiet()

    /** Contact fingerprint to the name to show. ⚠ Every contact is in it, named or not. */
    private fun names(): Flow<Map<String, String>> = combine(
        client.contactService.tenshuIdentities.select { fields(*IDENTITY_FIELDS) }.flow().map { it.rows() }.quiet(),
        client.contactService.persons.select { fields(Person.Field.PERSON_ID, Person.Field.DISPLAY_NAME) }.flow().map { it.rows() }.quiet(),
    ) { identities, persons -> namesOf(identities, persons) }

    private suspend fun currentNames(): Map<String, String> = namesOf(
        client.contactService.tenshuIdentities.select { fields(*IDENTITY_FIELDS) }.getAll().rows(),
        client.contactService.persons.select { fields(Person.Field.PERSON_ID, Person.Field.DISPLAY_NAME) }.getAll().rows(),
    )

    private fun namesOf(identities: List<Entity<TenshuIdentity>>, persons: List<Entity<Person>>): Map<String, String> {
        val personNames = persons.associate { it.personId.get() to it.displayName.get() }
        return identities.associate { identity ->
            // The name the user gave the person wins over the one the contact claimed.
            val claimed = identity.getFieldValue<TString>(TenshuIdentity.Field.SELF_ASSERTED_NAME).get()
            identity.fingerprint.get() to personNames[identity.personId.get()].orEmpty().ifBlank { claimed }
        }
    }

    private fun Entity<MailMessage>.toSummary(names: Map<String, String>): MailMessageSummary {
        val parties = MailParty.decode(partiesEncoded.get())
        val own = origin.get() == MailOrigin.OWN
        val sent = sentAtEpochMs.get()
        return MailMessageSummary(
            messageId = messageId.get(),
            threadId = threadId.get(),
            own = own,
            sender = parties.firstOrNull { it.role == MailParty.Role.FROM }?.toPerson(names),
            recipients = parties.filter { it.role == MailParty.Role.TO || it.role == MailParty.Role.CC }.map { it.toPerson(names) },
            subject = subject.get(),
            preview = preview.get(),
            atEpochMs = when {
                !own -> receivedAtEpochMs.get().takeIf { it > 0L } ?: sent
                sent > 0L -> sent
                else -> editedAtEpochMs.get()
            },
            folder = folder.get(),
            read = read.get(),
            draft = own && sent <= 0L,
            attachmentCount = attachmentCount.get().toInt(),
        )
    }

    private fun Entity<MailMessage>.toDetail(
        names: Map<String, String>,
        attachments: List<Entity<MailAttachment>>,
        outbox: List<Entity<MailOutboxEntry>>,
    ): MailMessageDetail {
        val id = messageId.get()
        val content = contentId.get()
        return MailMessageDetail(
            summary = toSummary(names),
            body = body.get(),
            // ⚠⚠ Both keys: a message's attachments are the rows of its *current* contentId, never
            // every row naming the message (`MailAttachment`).
            attachments = attachments
                .filter { it.messageId.get() == id && it.contentId.get() == content }
                .sortedBy { it.position.get() }
                .map {
                    MailAttachmentInfo(
                        attachmentId = it.attachmentId.get(),
                        fileName = it.fileName.get(),
                        mimeType = it.mimeType.get(),
                        sizeBytes = it.sizeBytes.get(),
                        unavailable = it.unavailable.get(),
                    )
                },
            outbox = outbox.filter { it.messageId.get() == id }.associate { it.recipientFingerprint.get() to it.state.get() },
        )
    }

    private fun MailParty.toPerson(names: Map<String, String>): MailPerson =
        MailPerson(fingerprint = fingerprint, address = address, name = names[fingerprint].orEmpty().ifBlank { displayName })

    private companion object {
        val SUMMARY_FIELDS = arrayOf(
            MailMessage.Field.MESSAGE_ID, MailMessage.Field.THREAD_ID, MailMessage.Field.ORIGIN, MailMessage.Field.PARTIES,
            MailMessage.Field.SUBJECT, MailMessage.Field.PREVIEW, MailMessage.Field.ATTACHMENT_COUNT,
            MailMessage.Field.EDITED_AT_EPOCH_MS, MailMessage.Field.SENT_AT_EPOCH_MS, MailMessage.Field.RECEIVED_AT_EPOCH_MS,
            MailMessage.Field.FOLDER, MailMessage.Field.READ,
        )
        val DETAIL_FIELDS = SUMMARY_FIELDS + arrayOf(MailMessage.Field.BODY, MailMessage.Field.CONTENT_ID)
        val ATTACHMENT_FIELDS = arrayOf(
            MailAttachment.Field.ATTACHMENT_ID, MailAttachment.Field.MESSAGE_ID, MailAttachment.Field.CONTENT_ID,
            MailAttachment.Field.POSITION, MailAttachment.Field.FILE_NAME, MailAttachment.Field.MIME_TYPE,
            MailAttachment.Field.SIZE_BYTES, MailAttachment.Field.UNAVAILABLE,
        )
        val IDENTITY_FIELDS = arrayOf(
            TenshuIdentity.Field.FINGERPRINT, TenshuIdentity.Field.PERSON_ID, TenshuIdentity.Field.SELF_ASSERTED_NAME,
        )
    }
}

private fun <T : Data> TResult<TList<T>>.rows(): List<T> = (this as? TResult.Success)?.value?.toList().orEmpty()

private fun <T : Data> TResult<TList<T>>.rowsOrNull(): List<T>? = (this as? TResult.Success)?.value?.toList()

/**
 * For what a screen is *about* (the messages): only an **answer** is emitted. Nothing before
 * Control replies, so a screen can tell loading from empty; and nothing for a read that failed,
 * so a mailbox does not go blank, and an open conversation does not close, because one read did.
 */
private fun <T> Flow<List<T>>.answered(): Flow<List<T>> = catch { }

/**
 * For what only decorates the messages (names, attachments, delivery state): empty at once, so the
 * messages never wait for it.
 */
private fun <T> Flow<List<T>>.quiet(): Flow<List<T>> = onStart { emit(emptyList()) }.catch { emit(emptyList()) }

private inline fun <T, R> MailResult<T>.map(transform: (T) -> R): MailResult<R> = when (this) {
    is MailResult.Success -> MailResult.Success(transform(value))
    is MailResult.Failure -> this
}
