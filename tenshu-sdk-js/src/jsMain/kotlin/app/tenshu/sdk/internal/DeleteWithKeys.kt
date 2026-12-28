package app.tenshu.sdk.internal

import org.tenshu.core.Data
import org.tenshu.core.GenericError
import org.tenshu.core.TResult
import org.tenshu.core.file.system.deleteFile
import org.tenshu.file.client.fileService

/**
 * Deletes [path] once this browser can also tell the user's other devices.
 *
 * ⚠⚠ The op removes the row and its bytes first and names the tombstone after, which takes the
 * realm's keys ([awaitRealmKeys]): a delete made before they are in would be gone here and stay
 * everywhere else, with nothing to retry it. Refuses, with the file untouched, when they do not
 * arrive. A browser in no realm owes no tombstone.
 */
internal suspend fun deleteWithKeys(path: String, waitMillis: Long = KEY_WAIT_MILLIS): TResult<*> {
    if (!awaitRealmKeys(waitMillis)) {
        return TResult.Failure.create<Data?>(
            JsRuntime.tContext,
            GenericError.create(JsRuntime.tContext, "The realm's keys are not loaded, so the delete would not reach other devices"),
        )
    }
    return JsRuntime.tenshuClient.fileService.defaultFileSystem.deleteFile(path)
}
