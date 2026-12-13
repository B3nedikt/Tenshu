package org.tenshu.mail.proxy.impl

import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.util.sha256
import org.tenshu.core.common.util.toHexLower
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailLabelValues

/*
 * The labels the user made in Gmail, for an imported message
 * (`docs/proposals/mail-private-email-service.md` §3.9 *Importing mail*).
 */

/**
 * The label for each of [paths] (`GmailUserLabels.of`), each made, with any label above it, where
 * there is none. Called before the message is written, so a failure here leaves no message
 * without its labels: importing the same bytes again writes nothing.
 *
 * - A label the user already has, by the same name under the same parent (without case, as Gmail
 *   compares), is used, not made again: an import must not duplicate the user's own `Work`.
 * - A new one takes an id derived from its parent's id and its name ([importedLabelId]), so two
 *   devices importing one export make the same label, and goes last among its siblings.
 * - A label an import made and the user renamed is still found, by its id, and keeps its new name.
 */
internal fun SessionContext.importedLabels(paths: List<List<String>>, nowEpochMs: Long): List<String> {
    if (paths.isEmpty()) return emptyList()
    // Read once per message; the labels made here are added as they are made.
    val labels = mailLabelRows().filter { it.kind.get() == MailLabel.Kind.LABEL }.toMutableList()
    return paths.mapNotNull { path -> ensureImportedLabel(path, labels, nowEpochMs) }
}

/** The label at [path], made with its parents where missing; `null` if one cannot be made. */
private fun SessionContext.ensureImportedLabel(path: List<String>, labels: MutableList<MailLabel>, nowEpochMs: Long): String? {
    var parentId = ""
    for (name in path) {
        val siblings = labels.filter { it.parentId.get() == parentId }
        val existing = siblings.firstOrNull { it.name.get().lowercase() == name.lowercase() }
        if (existing != null) {
            parentId = existing.labelId.get()
            continue
        }
        val labelId = importedLabelId(parentId, name)
        val made = mailLabelById(labelId)
        if (made != null) {
            // Made by an import, then renamed by the user: still this label. A row of another
            // kind by that id is not.
            if (made.kind.get() != MailLabel.Kind.LABEL) return null
            parentId = labelId
            continue
        }
        val label = MailLabel.create(
            context,
            MailLabelValues(
                labelId = labelId,
                kind = MailLabel.Kind.LABEL,
                parentId = parentId,
                name = name,
                color = "",
                notify = false,
                editedAtEpochMs = nowEpochMs,
                order = (siblings.maxOfOrNull { it.order.get() } ?: 0L) + MailLabel.ORDER_STEP,
                orderChangedAtEpochMs = nowEpochMs,
            ),
        )
        saveData(label)
        labels += label
        parentId = labelId
    }
    return parentId.ifEmpty { null }
}

/**
 * The id of the label an import makes named [name] under [parentId] (`""` at the top): a hash of
 * the two, the name without case, in a domain of its own. `g-` and hex, so it is never shaped
 * like a system name (`MailLabel.isValidId`).
 */
internal fun importedLabelId(parentId: String, name: String): String =
    "g-" + sha256("$IMPORTED_LABEL_DOMAIN\n$parentId\n${name.lowercase()}".encodeToByteArray()).toHexLower().take(32)

private const val IMPORTED_LABEL_DOMAIN = "tenshu-mail-gmail-label-v1"
