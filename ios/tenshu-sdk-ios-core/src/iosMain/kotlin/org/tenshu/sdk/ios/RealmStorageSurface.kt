package org.tenshu.sdk.ios

import app.tenshu.reachability.SuiteSyncProblem
import app.tenshu.reachability.UnreachableReason
import app.tenshu.reachability.UpdateTarget
import app.tenshu.reachability.evaluateSuiteSyncProblem
import app.tenshu.reachability.withOfflineDelay
import kotlinx.coroutines.flow.combine
import org.tenshu.sync.client.syncConnectivity
import org.tenshu.sync.client.syncService
import org.tenshu.storage.common.RealmStorageState
import org.tenshu.storage.common.evaluateRealmStorage
import org.tenshu.storage.common.formatStorageBytes
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import org.tenshu.core.common.TenshuClient
import org.tenshu.storage.client.status
import org.tenshu.storage.client.storageService
import platform.Foundation.NSURL
import platform.Foundation.NSUserDefaults
import platform.UIKit.UIApplication

/**
 * The realm-storage banner for **first-party iOS apps** (`drive-synced-folders.md` §8b.5c) — and,
 * since SS-1b (`suite-sync-status.md`), the whole sync strip: this device's sync health (locked, not
 * recognised by the relay, needs attention, offline) as well as storage, in the one order every
 * Compose app uses ([evaluateSuiteSyncProblem]), and a service of this app that waits for an update
 * (`core-schema-fence-relaxation.md` §4.16). Control's own reachability stays each Swift root's
 * banner. The name stays: ten Swift roots mount this banner, and a rename would buy nothing.
 *
 * ## Why iOS needs its own surface at all
 *
 * The Android/desktop banner is Compose, and **no iOS app links a Compose UI module** — iOS is
 * SwiftUI end to end. So `RealmStorageBanner` and `rememberControlLauncher()` cannot be
 * reached here, and this is new rendering rather than adoption.
 *
 * ⚠⚠ **iOS is where the gap is worst, not least.** `StorageSyncGate` holds the personal realm's
 * push until a plan is bound, so a realm created on iOS sits at **0 blocks** on the relay even with
 * two devices correctly paired (`ios-services-status-and-purchase.md` §3.5). Without this surface
 * nothing says so, and the rescue needs a *second, non-iOS device*: an iOS-only user has no in-app
 * path out at all.
 *
 * ## Kotlin decides, Swift renders
 *
 * The **rule** stays [evaluateRealmStorage] — the same pure function the Compose banner uses, with
 * its own tests — so Android and iOS cannot drift about when a realm counts as full. What crosses
 * to Swift is the decision as plain data (a stable key, the figures and an English fallback,
 * [SyncStripCopy]) rather than the state type; `PhotoBackupSurface.observeStatus` does the same.
 *
 * ⚠ That choice is deliberate: an umbrella `export(...)` can silently rename an exported type, and
 * a sealed hierarchy crossing into Swift is precisely the shape that goes wrong quietly. A `String?`
 * cannot be renamed into ambiguity.
 */
@OptIn(ExperimentalCoroutinesApi::class)
object RealmStorageSurface {

    /**
     * The client whose realm these figures describe, as a FLOW.
     *
     * ⚠⚠ A flow, not a field, and [PhotoBackupSurface] documents why: reading an installed
     * dependency at *call* time pins the first subscriber to whatever was there — for the process's
     * lifetime. A banner that renders as soon as the app shell appears is far more likely to lose
     * that race than a Settings screen, and losing it means permanent silence, which is exactly the
     * failure this whole feature exists to remove.
     */
    private val clientFlow = MutableStateFlow<TenshuClient?>(null)

    /**
     * Install the runtime's client. Called once per app from `FirstPartyLocalRuntime.assembleBase`,
     * so every route-1 app gets this for free rather than each remembering to wire it:
     * registration is the load-bearing half, so it lives at the one shared seam instead of six.
     */
    fun install(
        client: TenshuClient,
        ownConnectivity: Flow<String?>? = null,
        ownHold: Flow<List<String>>? = null,
        ownFence: Flow<List<String>>? = null,
    ) {
        connectivityFlow.value = ownConnectivity
        holdFlow.value = ownHold
        fenceFlow.value = ownFence
        clientFlow.value = client
    }

    /**
     * The services of this app that THIS runtime holds, already narrowed to the ones the app's
     * strip speaks for. Read in-process for the reason [connectivityFlow] gives: the store's
     * `SchemaHoldStatus` row is one row on the shared replica, written by whichever runtime wrote
     * last. With none installed the strip never mentions a hold.
     */
    private val holdFlow = MutableStateFlow<Flow<List<String>>?>(null)

    /**
     * The services THIS runtime is fenced on: its pull has stopped for the whole realm
     * (`core-schema-skew-surface.md`). In-process for the reason [holdFlow] gives. With none
     * installed the strip never mentions a fence.
     */
    private val fenceFlow = MutableStateFlow<Flow<List<String>>?>(null)

    /**
     * This runtime's own connectivity, read in-process from its `SyncHealthHolder`, when the installer
     * has one (`suite-sync-status.md` SS-1b).
     *
     * ⚠⚠ Not the store's `SyncHealthStatus` row: that is ONE row on the shared App Group replica,
     * written by whichever runtime wrote last — Control or a sibling app. Read from the store, Photos
     * said "Offline" or "locked" because a sibling was, while its own sync was fine, and the false
     * strip hid its real "Syncing…". The row is the fallback only when no stream is installed.
     */
    private val connectivityFlow = MutableStateFlow<Flow<String?>?>(null)

    /**
     * How many collectors the banner flows have right now, for a debug harness: one mounted banner
     * holds three (text, tone and button label) and one sync capsule holds one, so this is how a
     * harness sees a collector that outlived its view (`ios-sync-activity-indicator.md` §11).
     */
    fun debugCollectors(): Int = clientFlow.subscriptionCount.value

    /**
     * The banner's text, or `null` when there is nothing to say.
     *
     * ⚠ `null` rather than an empty string: "no banner" and "a banner with no words" are different
     * instructions to the view, and the second one renders an empty coloured strip.
     */
    fun observeBannerText(): Flow<String?> = observeProblem().map(::stripText)

    /**
     * The strip as data, for the Swift banner to word in the app's own language: [stripText] and
     * [stripActionLabel] are English, and Kotlin/Native has no access to the app's string catalog.
     *
     * ⚠ The *decision* (which problem, if any) is still made here, once; Swift only translates the
     * [SyncStripCopy.key], and falls back to [SyncStripCopy.text] for a key it does not know.
     */
    fun observeStrip(): Flow<SyncStripCopy?> = observeProblem().map { stripCopy(it) }

    /**
     * [observeStrip] for a banner that knows whether Control is installed ([canOpenControl], read by
     * the view on the main thread). With no Control, *no plan* is the standalone phone of
     * `ios-standalone-first-launch.md` §4.5: its words say the data is on this iPhone only and the
     * way to sync is to get Control, not a storage plan that only Control can set up.
     */
    fun observeStrip(controlInstalled: Boolean): Flow<SyncStripCopy?> =
        combine(observeProblem(), standaloneNoticeClosed) { problem, closed ->
            stripCopy(problem, controlInstalled, standaloneNoticeClosed = closed)
        }

    /**
     * Whether the owner closed the standalone phone's notice in this app
     * (`ios-standalone-first-launch.md` §9.14). In the app's own `UserDefaults`, so each app says it
     * once and deleting the app forgets the answer.
     *
     * ⚠⚠ It silences [THIS_IPHONE_ONLY] alone. Every other strip is a problem with sync, and none of
     * them can be closed.
     */
    private val standaloneNoticeClosed =
        MutableStateFlow(NSUserDefaults.standardUserDefaults.boolForKey(STANDALONE_NOTICE_CLOSED_KEY))

    /** The strip's close button, offered when [SyncStripCopy.dismissible]. */
    fun dismissStandaloneNotice() {
        NSUserDefaults.standardUserDefaults.setBool(true, forKey = STANDALONE_NOTICE_CLOSED_KEY)
        standaloneNoticeClosed.value = true
    }

    private const val STANDALONE_NOTICE_CLOSED_KEY = "tenshu_standalone_notice_closed"

    /**
     * Whether the banner should read as an error rather than information.
     *
     * ⚠ Full is an error tone; **no plan is not**. The app works, the data is safe, and it simply
     * is not leaving the device — shouting that on every screen of an unfunded realm is the loudest
     * possible way to say "you have not paid".
     */
    fun observeIsError(): Flow<Boolean> = observeProblem().map(::stripIsError)

    /**
     * Whether this realm has a storage plan: `true`, `false`, or `null` while the figures are unknown
     * (no client yet, or not derived). For a control that cannot work without sync: shown, and
     * disabled with a line saying why on a phone that has none (`ios-standalone-first-launch.md` §9.11).
     *
     * ⚠ Not [observeStrip]'s key: the strip shows one problem at a time, so *offline* would hide
     * *no plan* and turn such a control back on. And unlike the strip, unknown is not "fine" here: a
     * caller that enables only on `true` never offers it to someone without a plan.
     */
    fun observeHasPlan(): Flow<Boolean?> =
        clientFlow.flatMapLatest { client ->
            client?.storageService?.status()?.map { it?.hasStorage?.get() } ?: flowOf(null)
        }

    /**
     * The strip's button label, or `null` for none. The view opens Control with it when [canOpenControl],
     * and otherwise offers Control's App Store page, when one is configured.
     * Storage problems say *Manage storage*; a device Control must re-admit, or unlock, says *Open
     * Control*; offline offers nothing, because it recovers by itself.
     */
    fun observeActionLabel(): Flow<String?> = observeProblem().map(::stripActionLabel)

    /**
     * Whether Control can be reached from here, so the view knows whether to offer the action.
     *
     * ⚠⚠ A button that does nothing is worse than no button. Control may not be installed — Drive
     * on iOS runs its own in-process runtime and works perfectly without it — so this is a real
     * state, not a failure.
     *
     * ⚠ Answers `false` unless `tenshu-control` is in this app's `LSApplicationQueriesSchemes`;
     * iOS reports an installed app as absent without it. That entry belongs in `ios/drive-ios/project.yml`,
     * since `Info.plist` is generated and gitignored.
     */
    fun canOpenControl(): Boolean {
        val url = NSURL.URLWithString(CONTROL_SERVICES_URL) ?: return false
        return UIApplication.sharedApplication.canOpenURL(url)
    }

    /**
     * Open Control on its Services screen — the destination §8b.5a settled on: the one surface that
     * shows the plan beside the real fill level, never an inline purchase.
     *
     * ⚠ `control-cross-app-open.md` rules out launching a sibling app by **bundle id**. A
     * registered URL scheme is a different mechanism, and Control-iOS registers
     * `tenshu-control` (`ios/control-ios/project.yml` → `CFBundleURLSchemes`).
     */
    fun openControlServices() {
        val url = NSURL.URLWithString(CONTROL_SERVICES_URL) ?: return
        // ⚠⚠ The three-argument form: iOS 18 makes the deprecated one-argument `openURL(_:)` a
        // no-op that returns false, so this button would do nothing there.
        UIApplication.sharedApplication.openURL(url, options = emptyMap<Any?, Any>(), completionHandler = null)
    }

    /**
     * Storage and this runtime's sync health, decided by the rule every Compose app uses.
     *
     * ⚠ The runtime's own health: under route 1 each iOS app runs its own scheduler, so it is this
     * app's sync that is broken or not — which is what the strip in this app should say, and why the
     * in-process stream ([install]'s `ownConnectivity`) is read in preference to the shared row. No
     * Control verdict is passed: each Swift root draws Control's banner itself.
     */
    private fun observeProblem(): Flow<SuiteSyncProblem> =
        clientFlow.flatMapLatest { client ->
            if (client == null) {
                flowOf(SuiteSyncProblem.None)
            } else {
                combine(
                    (connectivityFlow.value ?: client.syncService.syncConnectivity()).withOfflineDelay(),
                    observeState(),
                    holdFlow.value ?: flowOf(emptyList()),
                    fenceFlow.value ?: flowOf(emptyList()),
                ) { connectivity, storage, held, fenced ->
                    evaluateSuiteSyncProblem(behindReason(fenced, held), connectivity, storage)
                }
            }
        }

    private fun observeState(): Flow<RealmStorageState> =
        clientFlow.flatMapLatest { client ->
            // No client yet ⇒ figures unknown ⇒ Ok ⇒ silence, and the flow switches the moment one
            // is installed. The pre-install window is a real state on iOS, not a millisecond.
            client?.storageService?.status()?.map { status ->
                evaluateRealmStorage(
                    hasStorage = status?.hasStorage?.get(),
                    usedBytes = status?.usedBytes?.get() ?: 0L,
                    limitBytes = status?.limitBytes?.get() ?: 0L,
                )
            } ?: flowOf(RealmStorageState.Ok)
        }

    private const val CONTROL_SERVICES_URL = "tenshu-control://services"
}

/**
 * The strip's words for [problem], or `null` for none (`suite-sync-status.md` SS-1b). English, word for
 * word `:ui-core`'s `realm_storage_*` and `suite_sync_*` strings: the Compose apps' copy of the same strip.
 */
internal fun stripText(problem: SuiteSyncProblem): String? = when (problem) {
    SuiteSyncProblem.None -> null
    // Control's banner is each Swift root's own. A hold or a fence is no Control problem: on
    // route 1 the runtime that is behind is this app's.
    is SuiteSyncProblem.Control -> when (problem.reason) {
        is UnreachableReason.Held ->
            "Update this app to get everything. Some new changes from your other devices will " +
                "appear after the update, and that data can't be changed on this device until " +
                "then. Everything already here is safe."
        is UnreachableReason.Fenced ->
            "Update this app to keep syncing. Your other devices use a newer version of Tenshu, " +
                "so their latest changes aren't arriving on this device. Everything already here " +
                "is safe."
        else -> null
    }
    is SuiteSyncProblem.StorageFull -> problem.state?.let {
        "Storage full: ${formatStorageBytes(it.usedBytes)} of ${formatStorageBytes(it.limitBytes)} " +
            "used. Your data stays on this device and nothing is deleted, but it can't sync until " +
            "you free up space or get more."
    } ?: ("Storage full. Your data stays on this device and nothing is deleted, but it can't sync " +
        "until you free up space or get more.")
    SuiteSyncProblem.NoPlan ->
        "Not syncing. This device has no storage plan, so your data stays on this device. " +
            "Set up storage to sync across your devices."
    SuiteSyncProblem.Locked -> "Tenshu is locked. Unlock Control to sync with your other devices."
    SuiteSyncProblem.DeviceUnrecognized ->
        "This device isn't connected to your account any more, so nothing syncs here. Your data on " +
            "it is safe. Open Control and add this device again from one of your other devices. " +
            "Don't use Forget this device first, or anything still waiting to upload would be lost."
    SuiteSyncProblem.NeedsAttention ->
        "Storage needs attention on this device. Your changes are saved here but can't sync yet. " +
            "Open Control to sync on this device."
    SuiteSyncProblem.Offline ->
        "Offline. Your changes are saved on this device and will sync when you reconnect."
}

/**
 * One strip's words as data (see [RealmStorageSurface.observeStrip]).
 *
 * [key] is stable and names the sentence: `locked`, `device_unrecognized`, `waiting_for_update`
 * (a service of this app is held), `needs_update` (the whole realm is fenced), `no_plan`, `this_iphone_only` (no plan, and no Control
 * installed), `storage_full`, `needs_attention` or `offline`. [used] and [limit] are a full realm's formatted
 * figures, both or neither. [text] and [actionLabel] are the English copy, for a key the renderer
 * does not know. [dismissible] strips have a close button, which calls
 * [RealmStorageSurface.dismissStandaloneNotice]: only `this_iphone_only`, which is a notice about a
 * phone that works, not a problem.
 */
class SyncStripCopy(
    val key: String,
    val used: String?,
    val limit: String?,
    val text: String,
    val actionLabel: String?,
    val dismissible: Boolean = false,
)

/** [SyncStripCopy.key] of a standalone phone's *no plan* (`ios-standalone-first-launch.md` §4.5). */
internal const val THIS_IPHONE_ONLY = "this_iphone_only"

/** [SyncStripCopy.key] of a held service (`core-schema-fence-relaxation.md` §4.16). */
internal const val WAITING_FOR_UPDATE = "waiting_for_update"

/**
 * The strip's reason for [held], the services of this app this runtime holds; `null` for none.
 * ⚠ On route 1 the runtime that is behind is the app's own, so the app is what to update.
 */
internal fun heldReason(held: List<String>): UnreachableReason? =
    if (held.isEmpty()) null else UnreachableReason.Held(UpdateTarget.THIS_APP, held)

/** [SyncStripCopy.key] of a fenced realm (`core-schema-skew-surface.md`). */
internal const val NEEDS_UPDATE = "needs_update"

/**
 * The strip's reason for a runtime that is behind: [fenced], the services its whole-realm fence
 * names, before [held]. A fenced realm pulls nothing, so "some new changes" would understate it.
 */
internal fun behindReason(fenced: List<String>, held: List<String>): UnreachableReason? =
    if (fenced.isNotEmpty()) UnreachableReason.Fenced(UpdateTarget.THIS_APP, fenced) else heldReason(held)

internal fun stripKey(problem: SuiteSyncProblem): String? = when (problem) {
    SuiteSyncProblem.None -> null
    is SuiteSyncProblem.Control -> when (problem.reason) {
        is UnreachableReason.Held -> WAITING_FOR_UPDATE
        is UnreachableReason.Fenced -> NEEDS_UPDATE
        else -> null
    }
    is SuiteSyncProblem.StorageFull -> "storage_full"
    SuiteSyncProblem.NoPlan -> "no_plan"
    SuiteSyncProblem.Locked -> "locked"
    SuiteSyncProblem.DeviceUnrecognized -> "device_unrecognized"
    SuiteSyncProblem.NeedsAttention -> "needs_attention"
    SuiteSyncProblem.Offline -> "offline"
}

/**
 * ⚠⚠ [controlInstalled] false is read as "not installed" only because every route-1 app declares
 * `tenshu-control` in `LSApplicationQueriesSchemes` (each `project.yml`): without that entry
 * `canOpenURL` says false for an installed Control too, and this strip would tell its owner to
 * install an app they have (ADR 0025's tri-state presence).
 */
internal fun stripCopy(
    problem: SuiteSyncProblem,
    controlInstalled: Boolean = true,
    standaloneNoticeClosed: Boolean = false,
): SyncStripCopy? {
    if (problem == SuiteSyncProblem.NoPlan && !controlInstalled) {
        // ⚠ Closed means silence, not *no plan*: that strip's button opens a Control that is not there.
        if (standaloneNoticeClosed) return null
        return SyncStripCopy(
            dismissible = true,
            key = THIS_IPHONE_ONLY,
            used = null,
            limit = null,
            text = "Saved on this iPhone only. Deleting the Tenshu apps deletes it. " +
                "Get Tenshu Control to sync and back it up.",
            actionLabel = "Get Tenshu Control",
        )
    }
    val key = stripKey(problem) ?: return null
    val text = stripText(problem) ?: return null
    val full = (problem as? SuiteSyncProblem.StorageFull)?.state
    return SyncStripCopy(
        key = key,
        used = full?.let { formatStorageBytes(it.usedBytes) },
        limit = full?.let { formatStorageBytes(it.limitBytes) },
        text = text,
        actionLabel = stripActionLabel(problem),
    )
}

/**
 * Error tone where nothing syncs and waiting will not fix it. ⚠ No plan, locked and offline are not
 * errors: the app works and the data is safe.
 */
internal fun stripIsError(problem: SuiteSyncProblem): Boolean = when (problem) {
    is SuiteSyncProblem.StorageFull, SuiteSyncProblem.DeviceUnrecognized, SuiteSyncProblem.NeedsAttention -> true
    else -> false
}

internal fun stripActionLabel(problem: SuiteSyncProblem): String? = when (problem) {
    // ⚠ The button says what the sentence says: there is nothing to manage on a realm with no plan.
    SuiteSyncProblem.NoPlan -> "Set up storage"
    is SuiteSyncProblem.StorageFull -> "Manage storage"
    SuiteSyncProblem.Locked, SuiteSyncProblem.DeviceUnrecognized, SuiteSyncProblem.NeedsAttention -> "Open Control"
    SuiteSyncProblem.Offline, SuiteSyncProblem.None, is SuiteSyncProblem.Control -> null
}
