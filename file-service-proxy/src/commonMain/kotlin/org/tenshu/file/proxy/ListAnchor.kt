package org.tenshu.file.proxy

/**
 * Where a walk over a folder's `FILES` list resumes in its next slice: the raw position of the last
 * member it stepped past, and that member's hash.
 *
 * ⚠⚠ Positional and checked, never a bare hash lookup. Resuming at `indexOf(hash)` finds the FIRST
 * copy of a member listed twice (a list `RelationMaintainer` repairs only on that member's next save),
 * so the walk re-enters behind itself for ever and ingest spins on one tombstone. A bare position
 * skips a member when one above it is removed between slices. So the position is trusted while its
 * hash still matches, and otherwise the nearest copy at or before it is taken, since members only
 * move left. A member gone altogether restarts the list, which costs only a rescan, and
 * [resumeIndex] says so through [restarted].
 */
internal class ListAnchor {
    private var index = -1
    private var hash = 0L

    /** Whether the last [resumeIndex] had to start the list again from the top. */
    var restarted = false
        private set

    fun at(index: Int, hash: Long) {
        this.index = index
        this.hash = hash
    }

    fun resumeIndex(hashes: List<Long>): Int {
        restarted = false
        if (index < 0) return 0
        for (i in minOf(index, hashes.size - 1) downTo 0) {
            if (hashes[i] == hash) return i + 1
        }
        index = -1
        restarted = true
        return 0
    }
}
