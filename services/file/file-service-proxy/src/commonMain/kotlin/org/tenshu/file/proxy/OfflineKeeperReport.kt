package org.tenshu.file.proxy

import kotlin.concurrent.Volatile

/** The folder beside the files with this app's notes about them. None of it is a file of the user's. */
const val COPY_CHECKS_FOLDER = ".copy-checks"

/**
 * What the offline keeper's passes came to, for whoever shows a backup's date. One per runtime.
 *
 * ⚠⚠ The operation itself succeeds whatever could be fetched: it is best-effort, and nothing left to do and nothing
 * possible look the same from outside.
 *
 * ⚠ Passes wait for each other and are started by several parts of the app, so a caller asks for a complete pass that
 * started after it looked, never for "one more than before".
 */
class OfflineKeeperReport {
    /** The number of the pass that started last. */
    @Volatile
    var started: Int = 0
        private set

    /**
     * The number of the last pass after which this device held everything it keeps offline, in the version its rows name.
     * ⚠ Not one that could not reach the relay. Content the relay does not have either does not count against a pass, as
     * its device has yet to send it.
     */
    @Volatile
    var complete: Int = 0
        private set

    /** ⚠ One pass at a time: the keeper holds its lock around both. */
    internal fun begin(): Int = ++started

    internal fun finish(pass: Int) {
        complete = pass
    }
}
