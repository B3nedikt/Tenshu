package org.tenshu.sync.common

import org.tenshu.core.common.util.sha256
import org.tenshu.core.common.util.toHexLower

/**
 * Domain tag of [derivedSharedFileId]. ⚠⚠ Changing it gives every new row a different id on devices that disagree on
 * the version, so two of them adding the same file write two rows.
 */
const val SHARED_FILE_ID_DOMAIN = "tenshu/share/file-id/v1"

/**
 * The `fileId` of a new `SharedFile` row (`shared-realm-lifecycle.md` §3.4): a hash of where the row sits and what it
 * holds, so every writer that adds the same file at the same place addresses one row. That covers two owner devices
 * adding it, and one device running the same share again. [contentId] is null for a folder.
 *
 * A counter joins the hash while [isTaken] refuses the id (a file moved away, an identical one added in its place).
 * Hex, so the id is a single path segment.
 */
fun derivedSharedFileId(
    realmId: String,
    parentFileId: String,
    name: String,
    contentId: String?,
    isTaken: (String) -> Boolean,
): String {
    var counter = 0
    while (true) {
        val fields = mutableListOf(
            realmId.encodeToByteArray(), parentFileId.encodeToByteArray(), name.encodeToByteArray(),
            (contentId ?: "folder").encodeToByteArray(),
        )
        if (counter > 0) fields += counter.toString().encodeToByteArray()
        val id = sha256(lengthPrefixedSignedMessage(SHARED_FILE_ID_DOMAIN, *fields.toTypedArray())).toHexLower()
        if (!isTaken(id)) return id
        counter++
    }
}

/** [derivedSharedFileId] where the ids in use are already known as a set. */
fun derivedSharedFileId(
    realmId: String,
    parentFileId: String,
    name: String,
    contentId: String?,
    taken: Set<String> = emptySet(),
): String = derivedSharedFileId(realmId, parentFileId, name, contentId) { it in taken }
