package org.tenshu.sdk.ios

import app.tenshu.control.data.CachingEntitlementTokenProvider
import kotlinx.coroutines.CoroutineScope
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.module
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.file.proxy.ios.IosUploadSourceReader
import org.tenshu.storage.proxy.EntitlementRecordCredentialProvider
import org.tenshu.sync.common.ContentBlobStore
import org.tenshu.sync.common.SyncManager
import org.tenshu.sync.proxy.RestContentBlobStore

/** The staging directory of Drive's background uploads, in the shared container. */
const val DRIVE_UPLOAD_STAGING = "upload-staging"

/** The staging directory of Photos' background uploads, in the shared container. */
const val PHOTOS_UPLOAD_STAGING = "photos-upload-staging"

/** A staging directory's journal file. */
fun uploadJournalPath(stagingDir: String): String = "$stagingDir/journal"

/**
 * What an app's graph binds to back up the photo library: the PhotoKit-capable source reader and
 * the content-plane **write** through a background `URLSession`, so an upload survives the app's
 * suspension (`ios-drive-parity.md` P3b). `getChunk` stays foreground.
 *
 * ⚠⚠ [stagingDir] is the app's **own**: the journal in it is one process's file. Two apps over
 * one directory would each rewrite the other's journal.
 *
 * ⚠ Last-wins overrides of the base's bindings, so this goes in the app's overrides.
 */
fun photoBackupUploadModule(
    stagingDir: () -> String,
    bridge: () -> BackgroundUploadBridge?,
    scope: CoroutineScope,
    nowMillis: () -> Long,
): Module = module {
    // The base binds the `file://`-only reader; a backup's sources are `phasset://`.
    single<IosUploadSourceReader> { IosPhotoUploadSource }
    single<BackgroundUploadJournal> { BackgroundUploadJournal(filePath = uploadJournalPath(stagingDir())) }
    single<ContentBlobStore>(named(FOREGROUND_CONTENT_BLOB_STORE)) {
        val syncManager: SyncManager = get()
        val cryptoManager: SyncCryptoManager = get()
        RestContentBlobStore(
            baseUrl = get(named("syncRelayUrl")),
            httpClient = get(),
            context = get(),
            authTokenProvider = org.tenshu.sync.proxy.deviceJwtTokenProvider(
                syncManager = syncManager,
                cryptoManager = cryptoManager,
                nowEpochSec = { nowMillis() / 1000 },
            ),
            entitlementTokenProvider = { get<CachingEntitlementTokenProvider>().token() },
            entitlementProofProvider = { get<EntitlementRecordCredentialProvider>().proofHeader(nowMillis()) },
        )
    }
    single<BackgroundUploadManager> {
        val syncManager: SyncManager = get()
        val cryptoManager: SyncCryptoManager = get()
        BackgroundUploadManager(
            stagingDir = stagingDir(),
            journal = get(),
            baseUrl = get(named("syncRelayUrl")),
            foreground = get(named(FOREGROUND_CONTENT_BLOB_STORE)),
            authTokenProvider = org.tenshu.sync.proxy.deviceJwtTokenProvider(
                syncManager = syncManager,
                cryptoManager = cryptoManager,
                nowEpochSec = { nowMillis() / 1000 },
            ),
            entitlementTokenProvider = { get<CachingEntitlementTokenProvider>().token() },
            entitlementProofProvider = { get<EntitlementRecordCredentialProvider>().proofHeader(nowMillis()) },
            bridgeProvider = bridge,
            scope = scope,
            context = get(),
        )
    }
    single<ContentBlobStore> {
        BackgroundUrlSessionContentBlobStore(
            foreground = get(named(FOREGROUND_CONTENT_BLOB_STORE)),
            manager = get(),
        )
    }
}

private const val FOREGROUND_CONTENT_BLOB_STORE = "p3bForegroundContentBlobStore"

/**
 * Takes over the uploads another app staged in [fromDir] and never finished: each staged chunk is
 * moved into [intoDir] and entered in [journal], so this app's next resume sends it
 * (`photos-ios-standalone-library.md` §6.4, Q8). Returns how many were taken.
 *
 * ⚠⚠ **Only while the other app is not installed.** Its journal is its process's file, and its
 * background session's transfers were cancelled with it; a running owner would have both rewritten
 * under it. The caller decides that, at the same moment it decides who may drain.
 *
 * ⚠ A blob is opaque ciphertext, and the upload is authorised by the device's key, which every
 * first-party app on the phone holds: one the relay already has is sent again and stored once.
 * Every step can be repeated: a blob is moved and entered before the other journal is removed,
 * and ⚠⚠ that journal is removed **only when nothing was left behind**. A blob that could not be
 * moved (a full disk) keeps its entry there for the next call; removing the journal would leave
 * it on the phone with no entry anywhere, and its row with no bytes on the relay.
 *
 * @param move test seam for a move that fails.
 */
@OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
suspend fun adoptStagedUploads(
    fromDir: String,
    intoDir: String,
    journal: BackgroundUploadJournal,
    move: (from: String, into: String) -> Boolean = { from, into ->
        platform.Foundation.NSFileManager.defaultManager.moveItemAtPath(from, toPath = into, error = null)
    },
): Int {
    val theirs = uploadJournalPath(fromDir)
    val refs = readBytesFromFile(theirs)
        ?.decodeToString()
        ?.split("\n")
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() && '/' !in it && it != "journal" }
        ?: return 0
    ensureDirectory(intoDir)
    var taken = 0
    var leftBehind = false
    for (ref in refs) {
        val from = "$fromDir/$ref"
        val into = "$intoDir/$ref"
        val files = platform.Foundation.NSFileManager.defaultManager
        if (files.fileExistsAtPath(from)) {
            // ⚠ This app staged the same ref itself: its own is kept. A chunk's ref is its
            // content, so the two are the same bytes; a manifest's ref is derived from the
            // contentId, so the two can differ, and this app's is the later one and names the
            // chunks this app sends.
            if (files.fileExistsAtPath(into)) {
                deleteFileAt(from)
            } else if (!move(from, into)) {
                leftBehind = true
                continue
            }
        } else if (!files.fileExistsAtPath(into)) {
            continue
        }
        journal.record(ref)
        taken++
    }
    if (!leftBehind) deleteFileAt(theirs)
    return taken
}
