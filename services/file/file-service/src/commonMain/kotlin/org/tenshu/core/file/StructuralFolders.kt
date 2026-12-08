package org.tenshu.core.file

import org.tenshu.core.entity.DataId

/** The root folder's path, which is also its row's key. Seeded on every device, never synced in. */
const val ROOT_PATH: String = "/"

/**
 * Whether [path] names a **structural** folder: one the tree hangs from, which is never deleted,
 * moved, renamed, replaced or tombstoned. Today that is the root alone, in any spelling that holds
 * no name: `/`, the empty string, `//`.
 *
 * ⚠⚠ The one predicate for every path that could remove or re-key a folder: the file ops, the orphan
 * sweep, sync's tombstone ingest and every reader of a deletion point ([isStructuralFolderId]). Sync's container gate refuses a file block older than a tombstone
 * on any ancestor, and the root is an ancestor of every file, so a single tombstone for it would empty
 * the library on every device and keep a joining one from ever receiving it.
 *
 * ⚠ A path is a row's key exactly as written. `""` and `//` are other keys than `/`, and no row may
 * be stored under them either: a path with no name in it can only mean the root.
 *
 * ⚠ Not a dot-segment spelling (`/.`): a row stored under such a key must stay removable, and its key
 * is not the root's (see [org.tenshu.core.file.system.hasDotSegment]).
 *
 * ⚠ Not [TRASH_ROOT], which is created on demand and is deleted like any other folder. Not a shared
 * folder's mount either: that is an ordinary folder a `Placement` points at, and it moves and is
 * deleted like one.
 */
fun isStructuralFolderPath(path: String): Boolean = path.all { it == '/' }

/**
 * Whether [dataId] is the key of a structural folder's row ([isStructuralFolderPath]).
 *
 * ⚠⚠ What every reader of a folder's deletion point asks first, so that the root is never a deleted
 * container: sync's container gate and the subtree reaper. A tombstone for the root can be in a
 * device's store without having come through ingest (recorded by other code, or at emit), and a
 * reader that honoured it would refuse or reap the whole library.
 */
fun isStructuralFolderId(dataId: DataId): Boolean =
    dataId is DataId.StringDataId && dataId.type.get() == File.ID && isStructuralFolderPath(dataId.keyValue.get())
