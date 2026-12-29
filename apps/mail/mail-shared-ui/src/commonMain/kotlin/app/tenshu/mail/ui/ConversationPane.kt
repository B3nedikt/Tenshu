package app.tenshu.mail.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.MarkEmailUnread
import androidx.compose.material.icons.filled.Report
import androidx.compose.material.icons.filled.Unarchive
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.automirrored.filled.Label
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.LocalContentColor
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import app.tenshu.mail.model.MailLabelInfo
import app.tenshu.mail.model.MailThreads
import org.tenshu.mail.MailLabel
import app.tenshu.mail.model.MailAttachmentInfo
import app.tenshu.mail.model.MailMessageDetail
import app.tenshu.mail.model.SenderCheck
import app.tenshu.mail.model.senderCheckLine
import app.tenshu.mail.shared.resources.*
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailOutboxEntry
import org.tenshu.mail.MailRun

/** One open conversation: its messages, and what can be done with it from this folder. */
@Composable
fun ConversationPane(
    viewModel: ConversationViewModel,
    onClose: () -> Unit,
    onReply: (MailReply) -> Unit,
    onEditDraft: (messageId: String) -> Unit,
    /**
     * The pane is narrow (a phone, or beside the list on a tablet): the actions get a row of their
     * own under the subject, which scrolls sideways, instead of squeezing the subject to nothing.
     */
    compact: Boolean = false,
    files: MailFiles = koinInject(),
    images: MailImages = koinInject(),
) {
    val state by viewModel.uiState.collectAsState()
    val scope = rememberCoroutineScope()
    var confirmDelete by remember { mutableStateOf(false) }
    var labelling by remember { mutableStateOf(false) }
    var moving by remember { mutableStateOf(false) }
    // Held for the conversation, not the card, so a card scrolled away and back does not fetch
    // its images again: the sender would see a second open.
    val remoteImages = remember { RemoteImages() }

    LaunchedEffect(state.gone) { if (state.gone) onClose() }

    Column(Modifier.fillMaxSize()) {
        val subjectAndPeople: @Composable (Modifier) -> Unit = { modifier ->
            Column(modifier) {
                Text(
                    state.subject.ifBlank { stringResource(Res.string.mail_no_subject) },
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                // Who the conversation is with, never the user; "You" for a note to self.
                if (state.messages.isNotEmpty()) {
                    Text(
                        peopleNames(state.people).ifEmpty { stringResource(Res.string.mail_you) },
                        Modifier.testTag("conversation-people"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        val actions: @Composable () -> Unit = {
            // A label view is not a folder: only the actions that do not depend on one.
            val folder = if (state.label == null) state.folder else null
            val inTrash = folder == MailFolder.TRASH
            val isDrafts = folder == MailFolder.DRAFTS
            if (!isDrafts) viewModel.reply()?.let { reply -> Action(Icons.AutoMirrored.Filled.Reply, Res.string.mail_action_reply) { onReply(reply) } }
            IconButton(onClick = viewModel::toggleStar, modifier = Modifier.testTag("conversation-star")) {
                Icon(
                    if (state.starred) Icons.Default.Star else Icons.Default.StarBorder,
                    contentDescription = stringResource(if (state.starred) Res.string.mail_action_unstar else Res.string.mail_action_star),
                    tint = if (state.starred) Color(0xFFF9A825) else LocalContentColor.current,
                )
            }
            IconButton(onClick = { labelling = true }, modifier = Modifier.testTag("conversation-label-as")) {
                Icon(Icons.AutoMirrored.Filled.Label, contentDescription = stringResource(Res.string.mail_action_label_as))
            }
            if (!isDrafts) {
                IconButton(onClick = { moving = true }, modifier = Modifier.testTag("conversation-move-to")) {
                    Icon(Icons.AutoMirrored.Filled.DriveFileMove, contentDescription = stringResource(Res.string.mail_action_move_to))
                }
            }
            if (folder == MailFolder.INBOX) Action(Icons.Default.MarkEmailUnread, Res.string.mail_action_mark_unread, viewModel::markUnread)
            // Archive takes anything that is not an unsent draft; a draft's only other home is Trash.
            if (folder == MailFolder.INBOX || folder == MailFolder.SENT) {
                Action(Icons.Default.Archive, Res.string.mail_action_archive, viewModel::archive)
            }
            if (folder == MailFolder.INBOX && state.messages.any { !it.summary.own && it.summary.folder == MailFolder.INBOX }) {
                Action(Icons.Default.Report, Res.string.mail_action_report_spam, viewModel::reportSpam)
            }
            // Out of Spam, "Move back" is the user saying the edge was wrong.
            if (folder == MailFolder.SPAM) Action(Icons.Default.Unarchive, Res.string.mail_action_not_spam, viewModel::restore)
            if (inTrash || folder == MailFolder.ARCHIVE) Action(Icons.Default.Unarchive, Res.string.mail_action_restore, viewModel::restore)
            if (inTrash) {
                Action(Icons.Default.DeleteForever, Res.string.mail_action_delete_forever) { confirmDelete = true }
            } else {
                Action(Icons.Default.Delete, Res.string.mail_action_trash, viewModel::trash)
            }
        }
        if (compact) {
            Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                subjectAndPeople(Modifier.fillMaxWidth().padding(horizontal = 16.dp))
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp)
                        .testTag("conversation-actions"),
                    verticalAlignment = Alignment.CenterVertically,
                ) { actions() }
            }
        } else {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                subjectAndPeople(Modifier.weight(1f))
                actions()
            }
        }
        state.problem?.let { ProblemLine(it.text(), viewModel::dismissProblem) }
        HorizontalDivider()
        if (state.loading) {
            Centered(stringResource(Res.string.mail_loading))
        } else {
            val now = remember(state.messages) { Clock.System.now().toEpochMilliseconds() }
            LazyColumn(Modifier.fillMaxSize()) {
                items(state.messages, key = { it.summary.messageId }) { message ->
                    MessageCard(
                        message = message,
                        labels = state.labels,
                        now = now,
                        images = images,
                        remoteImages = remoteImages,
                        imagesAlwaysFrom = state.imagesAlwaysFrom,
                        onImagesAlwaysFrom = viewModel::setImagesAlwaysFrom,
                        onEditDraft = { onEditDraft(message.summary.messageId) },
                        inlineData = viewModel::inlineImageData,
                        onSaveAttachment = { attachment ->
                            scope.launch {
                                val bytes = viewModel.attachmentData(attachment.attachmentId) ?: return@launch
                                try {
                                    files.save(attachment.fileName, bytes)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    viewModel.onAttachmentSaveFailed()
                                }
                            }
                        },
                    )
                    HorizontalDivider()
                }
            }
        }
    }

    if (labelling) {
        val labels = MailThreads.tree(state.labels.filter { it.kind == MailLabel.Kind.LABEL })
        LabelAsDialog(
            labels = labels,
            initial = viewModel.labelsOnAll(),
            // Archiving from Archive, Trash or Drafts is no step at all.
            offerArchive = state.label != null || state.folder == MailFolder.INBOX || state.folder == MailFolder.SENT ||
                (state.folder !in MailFolder.ALL),
            onApply = { add, remove, alsoArchive ->
                labelling = false
                viewModel.labelAs(add, remove, alsoArchive)
            },
            onDismiss = { labelling = false },
        )
    }

    if (moving) {
        MoveToDialog(
            targets = viewModel.moveTargets(),
            userFolders = MailThreads.tree(state.labels.filter { it.kind == MailLabel.Kind.FOLDER }),
            onMove = {
                moving = false
                viewModel.moveTo(it)
            },
            onDismiss = { moving = false },
        )
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(Res.string.mail_delete_confirm_title)) },
            text = { Text(stringResource(Res.string.mail_delete_confirm_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    viewModel.deleteForever()
                }) { Text(stringResource(Res.string.mail_action_delete_forever)) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(Res.string.mail_cancel)) } },
        )
    }
}

@Composable
private fun Action(icon: ImageVector, label: org.jetbrains.compose.resources.StringResource, onClick: () -> Unit) {
    IconButton(onClick = onClick) { Icon(icon, contentDescription = stringResource(label)) }
}

/**
 * What the mail edge found about a received message's sender, and its results. ⚠⚠ Verified only
 * on an aligned DMARC pass: otherwise the `From` shown above is the sender's claim (§3.10).
 */
@Composable
private fun SenderCheckLine(message: MailMessageDetail) {
    val line = message.senderCheckLine()
    val (text, color) = when (line.check) {
        SenderCheck.NONE -> return
        SenderCheck.VERIFIED -> stringResource(Res.string.mail_sender_verified, line.names) to MaterialTheme.colorScheme.primary
        SenderCheck.NOT_VERIFIED -> stringResource(Res.string.mail_sender_not_verified) to MaterialTheme.colorScheme.onSurfaceVariant
        SenderCheck.FAILED -> stringResource(Res.string.mail_sender_failed, line.names) to MaterialTheme.colorScheme.error
    }
    val results = message.senderResults
    val detail = stringResource(
        Res.string.mail_sender_results,
        results["spf"].orEmpty(),
        results["dkim"].orEmpty(),
        results["dmarc"].orEmpty(),
    )
    Text(text, Modifier.testTag("mail-sender-check"), style = MaterialTheme.typography.bodySmall, color = color)
    Text(
        detail,
        Modifier.testTag("mail-sender-results"),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun MessageCard(
    message: MailMessageDetail,
    labels: List<MailLabelInfo>,
    now: Long,
    images: MailImages,
    remoteImages: RemoteImages,
    imagesAlwaysFrom: Set<String>,
    onImagesAlwaysFrom: (fingerprint: String, always: Boolean) -> Unit,
    onEditDraft: () -> Unit,
    onSaveAttachment: (MailAttachmentInfo) -> Unit,
    inlineData: suspend (attachmentId: String) -> ByteArray?,
) {
    val summary = message.summary
    val document = message.document
    // The parts this message's body names (`cid:`), by key; the first part with an id answers it.
    val namedParts = remember(document, message.attachments) {
        val named = document?.blocks.orEmpty().flatMap { block -> block.runs.mapNotNull { it.imageCid?.lowercase() } }.toSet()
        message.attachments.filter { it.inlineCid.lowercase() in named }
            .distinctBy { it.inlineCid.lowercase() }
            .associateBy { cidKey(summary.messageId, it.inlineCid) }
    }
    // ⚠ A part of the message is drawn without asking: its bytes are already the user's, so
    // drawing it fetches nothing and tells the sender nothing. Decoded as remote images are, and
    // counted against the same pixel budget. ⚠⚠ Keyed by message: a reply in the thread naming
    // the same id is answered by its own parts, never by another message's.
    LaunchedEffect(namedParts) {
        for ((key, part) in namedParts.entries.take(MAX_LOADED_IMAGES)) {
            if (key in remoteImages.tried) continue
            val bytes = inlineData(part.attachmentId) ?: continue
            if (remoteImages.add(key, images.decode(bytes))) remoteImages.drawnParts += part.attachmentId
        }
    }
    val imageOf = { run: MailRun ->
        run.imageSource?.let(remoteImages.loaded::get) ?: run.imageCid?.let { remoteImages.loaded[cidKey(summary.messageId, it)] }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    if (summary.own) stringResource(Res.string.mail_you) else summary.sender?.label().orEmpty(),
                    fontWeight = FontWeight.SemiBold,
                )
                if (!summary.own) SenderCheckLine(message)
                val to = summary.recipients.map { it.label() }.joinToString(", ")
                if (summary.own && to.isNotEmpty()) {
                    Text(
                        stringResource(Res.string.mail_to_prefix, to),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (summary.draft) {
                Text(stringResource(Res.string.mail_draft_label), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelMedium)
                Spacer(Modifier.width(8.dp))
            }
            Text(mailTimeLabel(summary.atEpochMs, now), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        // What is still owed for this message, worst first: a delivery given up on outranks one waiting.
        val delivery = when {
            message.outbox.values.any { it == MailOutboxEntry.State.FAILED } -> Res.string.mail_delivery_failed
            message.outbox.isNotEmpty() -> Res.string.mail_delivery_pending
            else -> null
        }
        delivery?.let {
            Text(stringResource(it), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
        }
        val chips = labels.filter { it.labelId in summary.labels }
        if (chips.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) { chips.forEach { LabelChip(it) } }
        }
        // ⚠ A body is a contact's input: plain text as it is, and HTML only as its sanitised
        // document, which loads nothing and opens a link only once the user has seen its target.
        if (document != null && document.blocks.isNotEmpty()) {
            var linkToOpen by remember { mutableStateOf<String?>(null) }
            // ⚠⚠ Remote images load only once the user asks, for this message alone: a fetch tells
            // the sender the message was opened, and from which address.
            val sources = remember(document) {
                document.blocks.flatMap { block -> block.runs.mapNotNull { it.imageSource } }.distinct().take(MAX_LOADED_IMAGES)
            }
            // ⚠⚠ Only a contact can be trusted: their fingerprint is who sealed the message, where
            // an internet sender's address is whatever the message claims.
            val sender = summary.sender
            val trustable = sender?.fingerprint?.takeIf { !summary.own && it.isNotBlank() }
            val alwaysFromSender = trustable != null && trustable in imagesAlwaysFrom
            // ⚠ A platform that cannot fetch (Android: no network of its own) never starts one.
            val loadImages = images.loadsRemote && (summary.messageId in remoteImages.allowed || alwaysFromSender)
            if (loadImages) {
                LaunchedEffect(sources) {
                    for (batch in sources.filter { it !in remoteImages.tried }.chunked(IMAGE_LOADS_AT_ONCE)) {
                        coroutineScope { batch.map { source -> async { remoteImages.add(source, images.load(source)) } }.awaitAll() }
                    }
                    remoteImages.done += summary.messageId
                }
            }
            MailDocumentView(document, imageOf, onLink = { linkToOpen = it })
            linkToOpen?.let { LinkConfirmation(it, onDismiss = { linkToOpen = null }) }
            // The line about images is for the ones not drawn from the message's own parts.
            if (document.blocks.any { block -> block.runs.any { it.image && (it.imageCid == null || imageOf(it) == null) } }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val status = when {
                        !images.loadsRemote -> Res.string.mail_images_not_on_this_device
                        !loadImages -> Res.string.mail_images_not_loaded
                        sources.any { it in remoteImages.loaded } -> Res.string.mail_images_loaded
                        summary.messageId in remoteImages.done -> Res.string.mail_images_failed
                        else -> Res.string.mail_images_loading
                    }
                    Text(
                        stringResource(status),
                        Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (images.loadsRemote && !loadImages && sources.isNotEmpty()) {
                        Spacer(Modifier.width(8.dp))
                        TextButton(onClick = { remoteImages.allowed += summary.messageId }) { Text(stringResource(Res.string.mail_load_images)) }
                        if (trustable != null) {
                            TextButton(onClick = { onImagesAlwaysFrom(trustable, true) }) {
                                Text(stringResource(Res.string.mail_images_always_from, sender?.label().orEmpty()))
                            }
                        }
                    }
                }
                if (alwaysFromSender && images.loadsRemote) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(Res.string.mail_images_always_on, sender?.label().orEmpty()),
                            Modifier.weight(1f, fill = false),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(8.dp))
                        TextButton(onClick = { onImagesAlwaysFrom(trustable, false) }) { Text(stringResource(Res.string.mail_images_ask_each_time)) }
                    }
                }
            }
        } else {
            SelectionContainer { Text(message.body) }
        }
        if (!message.wholeBody) {
            Text(
                stringResource(Res.string.mail_body_partial),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // A part drawn in the body is not listed again; one that could not be drawn still is.
        message.attachments.filter { it.attachmentId !in remoteImages.drawnParts }.forEach { attachment ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.AttachFile, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(attachment.fileName, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.width(8.dp))
                Text(mailSizeLabel(attachment.sizeBytes), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(8.dp))
                // ⚠ `unavailable` says only that a device *without* the bytes cannot get them; this
                // one may have them, so saving stays offered and the view model reports which it is.
                TextButton(onClick = { onSaveAttachment(attachment) }) { Text(stringResource(Res.string.mail_save_attachment)) }
            }
        }
        // ⚠ Only where it can still be sent: a draft in Trash is moved back first.
        if (summary.draft && summary.folder == MailFolder.DRAFTS) {
            OutlinedButton(onClick = onEditDraft) { Text(stringResource(Res.string.mail_action_edit_draft)) }
        }
    }
}

/**
 * The images of one open conversation, remote and the messages' own parts (`cid:`): whose remote
 * images the user allowed, what was tried, and the images kept. ⚠ At most [MAX_KEPT_PIXELS] pixels are kept in all; past that an image stays a
 * placeholder, so a body of many large images cannot fill the memory.
 */
internal class RemoteImages {
    val allowed = mutableStateSetOf<String>()
    val done = mutableStateSetOf<String>()
    val tried = HashSet<String>()
    val loaded = mutableStateMapOf<String, ImageBitmap>()
    /** The attachment ids of the messages' parts drawn in their bodies. */
    val drawnParts = mutableStateSetOf<String>()
    private var keptPixels = 0L

    /** Keeps [image] under [key] if it fits the budget; whether it was kept. */
    fun add(key: String, image: ImageBitmap?): Boolean {
        tried += key
        if (image == null) return false
        val pixels = image.width.toLong() * image.height
        if (keptPixels + pixels > MAX_KEPT_PIXELS) return false
        keptPixels += pixels
        loaded[key] = image
        return true
    }
}

/**
 * The key a part of message [messageId] with `Content-ID` [cid] is kept under: no `https` source
 * starts so, and ids match in any case.
 */
private fun cidKey(messageId: String, cid: String): String = "cid:$messageId\n" + cid.lowercase()

/** The most images of one message that are fetched; the rest stay placeholders. */
private const val MAX_LOADED_IMAGES = 50

/** The most pixels of remote images one conversation keeps: 160 MB at four bytes each. */
private const val MAX_KEPT_PIXELS = 40_000_000L

/** How many images of one message are fetched at the same time. */
private const val IMAGE_LOADS_AT_ONCE = 4
