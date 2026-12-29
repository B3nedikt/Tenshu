package org.tenshu.inference.proxy

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.tenshu.core.TenshuException
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.util.runCatchingCancellable
import org.tenshu.inference.FeatureSetupState.Phases
import org.tenshu.inference.FeatureSetupState.Reasons
import org.tenshu.inference.IndexPassRefused
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.ModelUnavailable
import org.tenshu.inference.StartDocumentIndexPass
import org.tenshu.inference.StartMediaIndexPass
import org.tenshu.inference.prerequisite
import org.tenshu.inference.proxy.catalog.ModelCatalogSource
import org.tenshu.inference.proxy.catalog.ModelDownloadCancelledException
import org.tenshu.inference.proxy.catalog.ModelDownloadProgressHolder
import org.tenshu.inference.proxy.catalog.ModelDownloader
import org.tenshu.inference.proxy.catalog.ModelStorageInsufficientException
import org.tenshu.inference.proxy.catalog.ModelStore
import org.tenshu.preference.BooleanAdapter
import org.tenshu.preference.DeviceSetting
import org.tenshu.preference.RealmSetting

/** One feature's setup, as [FeatureSetup] tracks it; the wire row is [org.tenshu.inference.FeatureSetupState]. */
data class FeatureSetupRow(
    val capability: InferenceCapability,
    val phase: String,
    val reason: String = "",
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val indexedFiles: Long = 0L,
    val totalFiles: Long = 0L,
    /** The model fetching now, whose ticks are added to [downloadedBytes]. Not on the wire. */
    val fetching: String? = null,
)

/**
 * Told when an app turned features on (OB-D6): the host says so where the user will see it, with a way
 * to turn them off. ⚠ A notice, never a question: the yes was the user's press in that app.
 */
fun interface FeatureSetupNotifier {
    fun turnedOn(callerId: String, capabilities: List<InferenceCapability>)

    companion object {
        val NONE = FeatureSetupNotifier { _, _ -> }
    }
}

/**
 * Whether the attested caller is the app in front: `false` refuses a setup, `null` is a platform that
 * cannot tell (OB-D6, as T-C-22 (c)). ⚠ Unlike a topic, unknown does not refuse here: Android, Windows
 * and Linux cannot tell, and a press there is still the user's.
 */
fun interface CallerInFront {
    fun isInFront(callerId: String): Boolean?

    companion object {
        val UNKNOWN = CallerInFront { null }
    }
}

/**
 * **The user's yes, done by the proxy** (`photos-feature-onboarding.md` §5, OB-D1). One instance per
 * proxy graph: it holds every setup this process started, so a screen that opens later can follow it.
 *
 * For each feature, in the order asked:
 * 1. ⚠⚠ **It guards itself** (OB-D6): a feature not [InferenceCapability.offerableInOnboarding], one
 *    with nothing to set up here, a caller the transport did not attest ([isAttested]), or one known not to be in
 *    front ([CallerInFront]) is refused, and nothing is written for it.
 * 2. **Consent, in the safe order:** the [prerequisite]'s two rows first, then the feature's; in each
 *    pair the realm's before this device's (IN-D3), the order Control's switches use.
 * 3. **Its models**, each one this device does not hold, on the durable downloader with the user's
 *    mobile-data choice (OB-1). One at a time per feature; a model two features share is fetched once.
 * 4. **One first pass**, once the last of them is installed: the same *Index now* the Models page
 *    presses, through its own operation, so its every refusal (paused, not ready, no consent) applies.
 *    The row says *done* only once a pass of that kind went through the whole library. Afterwards the scheduled passes
 *    take over (IN-D6a, IN-D6).
 *
 * ⚠ Held in memory: after a restart the downloads go on (OB-1's journal) but the rows are gone, and
 * the first pass waits for the scheduled one.
 */
class FeatureSetup(
    private val catalogSource: ModelCatalogSource,
    private val store: ModelStore,
    private val downloader: ModelDownloader,
    private val downloadProgress: ModelDownloadProgressHolder,
    /** This device's id, read at call time: a `DeviceSetting` written under a guess is no answer. */
    private val deviceId: () -> String,
    /** Where downloads and first passes run: the proxy graph's, not the caller's session. */
    private val scope: CoroutineScope,
    /**
     * ⚠⚠ Whether the transport vouched for [callerId]'s identity. A desktop socket admits a peer it
     * could not check under an `unattested-…` id, which is not blank; only this tells the two apart.
     * `false` for anything unknown: a host that cannot attest refuses, and the app uses the topic route.
     */
    private val isAttested: (callerId: String) -> Boolean,
    /** Whether [capability] already runs here with no download (a platform's own OCR, say). */
    private val runsWithoutModel: (InferenceCapability) -> Boolean = { false },
    /**
     * Whether the feature's own backend serves it now. ⚠⚠ *Index now* starts once ANY model is there, so a
     * first pass asked for before this one's would run without it and count as its setup done.
     */
    private val servedHere: (InferenceCapability) -> Boolean = { true },
    /** Whether the device allows a pass a person asked for now: what *Index now* asks before it starts. */
    private val deviceAllows: () -> Boolean = { true },
    /** Whether the started image pass is still to run, or to run on, as a job of the system's ([ManualIndexQueue]). */
    private val mediaPassQueued: ManualIndexQueue = ManualIndexQueue { false },
    /** The image pass's progress; a pass that went through the library ends a media setup. */
    private val mediaProgress: IndexProgressHolder? = null,
    /** The document pass's progress, the same for the two text features. */
    private val documentProgress: IndexProgressHolder? = null,
    private val notifier: FeatureSetupNotifier = FeatureSetupNotifier.NONE,
    private val callerInFront: CallerInFront = CallerInFront.UNKNOWN,
    /** Where a consent row goes. ⚠ The store in production; a seam so a test can see the order. */
    private val save: (SessionContext, org.tenshu.core.Data) -> Unit = { session, row -> session.saveData(row) },
    /**
     * Whether first run may ask for [InferenceCapability]. The capability's own flag in production; a seam
     * because every capability is offerable today, and the guard must still refuse a future one that is not.
     */
    private val offerable: (InferenceCapability) -> Boolean = { it.offerableInOnboarding },
    /**
     * How long a first pass refused for `noBackend` is asked again before the setup fails. A model that
     * has just landed is not a backend yet everywhere: on iOS it is compiled for CoreML and passes its
     * preflight first, so the pass asked for in the same breath is refused for a backend that seconds
     * later exists (`photos-feature-onboarding.md` §21.5).
     */
    private val backendSettleMs: Long = BACKEND_SETTLE_MS,
) {
    private val lock = SynchronizedObject()
    private val rows = LinkedHashMap<InferenceCapability, FeatureSetupRow>()

    /** Every setup still followed, in the order it was asked for, with live download and index figures. */
    fun snapshot(): List<FeatureSetupRow> {
        val held = synchronized(lock) { rows.values.toList() }
        val ticks = downloadProgress.progress.value
        return held.map { row ->
            when (row.phase) {
                Phases.DOWNLOADING -> row.copy(downloadedBytes = row.downloadedBytes + (row.fetching?.let { ticks[it]?.writtenBytes } ?: 0L))
                Phases.INDEXING -> progressFor(row.capability)?.progress?.value
                    ?.let { row.copy(indexedFiles = it.done.toLong(), totalFiles = it.total.toLong()) }
                    ?: row
                else -> row
            }
        }
    }

    /**
     * Sets [capabilities] up for the press [callerId] made, and answers once each is *asked for*.
     *
     * ⚠ A feature already being set up is answered with its row as it stands and is not started twice;
     * the second press's mobile-data choice does not change a download under way.
     *
     * @param callerId the caller ([SessionContext.clientId]); refused unless [isAttested].
     */
    suspend fun setUp(
        sessionContext: SessionContext,
        callerId: String?,
        capabilities: List<InferenceCapability>,
        allowsCellular: Boolean,
    ): List<FeatureSetupRow> {
        val asked = capabilities.distinct()
        if (callerId.isNullOrBlank() || !isAttested(callerId)) {
            return asked.map { FeatureSetupRow(it, Phases.REFUSED, Reasons.UNKNOWN_CALLER) }
        }
        if (callerInFront.isInFront(callerId) == false) return asked.map { FeatureSetupRow(it, Phases.REFUSED, Reasons.NOT_IN_FRONT) }
        val catalog = runCatching { catalogSource.load() }.getOrNull()
        val installed = runCatching { store.installed().map { it.modelId }.toSet() }.getOrNull()
        val answers = asked.map { capability ->
            if (!offerable(capability)) return@map FeatureSetupRow(capability, Phases.REFUSED, Reasons.NOT_OFFERABLE)
            synchronized(lock) { rows[capability]?.takeIf { it.phase in UNDER_WAY } }?.let { return@map it }
            val models = catalog?.models?.filter { capability in it.capabilities }.orEmpty()
            when {
                models.isEmpty() && needsNoModel(sessionContext, capability) -> Unit
                models.isEmpty() && catalog == null ->
                    return@map FeatureSetupRow(capability, Phases.FAILED, ModelUnavailable.Reasons.NO_CATALOG)
                models.isEmpty() -> return@map FeatureSetupRow(capability, Phases.REFUSED, Reasons.NOTHING_HERE)
                installed == null ->
                    return@map FeatureSetupRow(capability, Phases.FAILED, ModelUnavailable.Reasons.TRANSPORT_FAILED)
            }
            if (!consent(sessionContext, capability)) {
                return@map FeatureSetupRow(capability, Phases.REFUSED, Reasons.CONSENT_NOT_SAVED)
            }
            val missing = models.filter { it.modelId !in installed.orEmpty() }
            val row = FeatureSetupRow(
                capability = capability,
                phase = if (missing.isEmpty()) Phases.INDEXING else Phases.QUEUED,
                totalBytes = missing.sumOf { it.byteSize },
            )
            synchronized(lock) { rows[capability] = row }
            follow(sessionContext, capability, missing.map { it.modelId }, allowsCellular)
            row
        }
        val turnedOn = answers.filter { it.phase != Phases.REFUSED && it.phase != Phases.FAILED }.map { it.capability }
        if (turnedOn.isNotEmpty()) runCatching { notifier.turnedOn(callerId, turnedOn) }
        return answers
    }

    /**
     * No model to fetch, and something here still does the work: *Search inside documents* needs only
     * the document index, so it counts wherever its *Index now* is served; anything else needs a
     * backend that runs without a download ([runsWithoutModel]).
     */
    private fun needsNoModel(sessionContext: SessionContext, capability: InferenceCapability): Boolean =
        if (capability == InferenceCapability.TEXT_IN_DOCUMENTS) {
            sessionContext.implementationFactory(StartDocumentIndexPass.ID) != null
        } else {
            runsWithoutModel(capability)
        }

    /** The prerequisite's two rows, then [capability]'s; realm before device in each. `false` once one fails. */
    private fun consent(sessionContext: SessionContext, capability: InferenceCapability): Boolean {
        val device = deviceId().takeIf { it.isNotBlank() } ?: return false
        val order = listOfNotNull(capability.prerequisite, capability)
        return order.all { feature ->
            runCatching {
                save(
                    sessionContext,
                    RealmSetting.create(sessionContext.context, feature.realmConsent.id, BooleanAdapter.toData(true, sessionContext.context)),
                )
                save(
                    sessionContext,
                    DeviceSetting.create(sessionContext.context, device, feature.deviceConsent.id, BooleanAdapter.toData(true, sessionContext.context)),
                )
            }.isSuccess
        }
    }

    private fun follow(sessionContext: SessionContext, capability: InferenceCapability, missing: List<String>, allowsCellular: Boolean) {
        // ⚠⚠ The proxy's own long-lived context: the caller's session may be gone by the time the
        // models land, and the first pass must still start.
        val proxyContext = sessionContext.proxy.caller
        scope.launch {
            var fetched = 0L
            for (modelId in missing) {
                update(capability) { it.copy(phase = Phases.DOWNLOADING, downloadedBytes = fetched, fetching = modelId) }
                val failure = try {
                    val model = downloader.download(modelId, allowsCellular)
                    fetched += model.byteSize
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (stopped: ModelDownloadCancelledException) {
                    ModelUnavailable.Reasons.CANCELLED
                } catch (full: ModelStorageInsufficientException) {
                    ModelUnavailable.Reasons.NOT_ENOUGH_SPACE
                } catch (other: Exception) {
                    ModelUnavailable.Reasons.TRANSPORT_FAILED
                }
                if (failure != null) {
                    update(capability) { it.copy(phase = Phases.FAILED, reason = failure, fetching = null) }
                    return@launch
                }
            }
            update(capability) { it.copy(phase = Phases.INDEXING, downloadedBytes = fetched, fetching = null) }
            val progress = progressFor(capability)
            var refusal: String?
            var waitedForBackend = 0L
            // ⚠ A pass running already may have begun without this feature's model or its switch.
            var mayMeetAnOlderPass = true
            // ⚠⚠ *Done* is a pass that went through the whole library since the feature's model served. A
            // pass that merely ended may have been stopped, or been a batch of new arrivals.
            var completedBefore = progress?.completedPasses?.value ?: 0L
            while (true) {
                val served = runCatching { servedHere(capability) }.getOrDefault(false)
                if (served && mayMeetAnOlderPass) {
                    mayMeetAnOlderPass = false
                    val ended = progress?.finishedPasses?.value
                    if (ended != null && progress.progress.value != null) {
                        update(capability) { it.copy(reason = "") }
                        progress.finishedPasses.first { it > ended }
                        // ⚠ The count moves before the pass has quite unwound, and a start would join it.
                        delay(BACKEND_RETRY_MS)
                    }
                    completedBefore = progress?.completedPasses?.value ?: 0L
                }
                // ⚠ Read BEFORE the try: a pass may end before this coroutine looks again.
                val endedBefore = progress?.finishedPasses?.value ?: 0L
                refusal = if (served) firstPass(proxyContext, capability) else IndexPassRefused.Reasons.NO_BACKEND
                if (refusal == IndexPassRefused.Reasons.NO_BACKEND && waitedForBackend < backendSettleMs) {
                    update(capability) { it.copy(reason = IndexPassRefused.Reasons.NO_BACKEND) }
                    delay(BACKEND_RETRY_MS)
                    waitedForBackend += BACKEND_RETRY_MS
                    // ⚠ A pass that completed meanwhile ran without this feature's model.
                    completedBefore = progress?.completedPasses?.value ?: 0L
                } else if (refusal == IndexPassRefused.Reasons.NOT_READY) {
                    // ⚠⚠ Too warm, or too little power, now: asked again until the device allows it, for
                    // nothing else starts this pass.
                    update(capability) { it.copy(reason = IndexPassRefused.Reasons.NOT_READY) }
                    if (progress.completesWithin(DEVICE_RETRY_MS, completedBefore)) {
                        refusal = null
                        break
                    }
                } else if (refusal == null && progress != null) {
                    // Started. ⚠ The op only starts it (on Android it is a queued job).
                    update(capability) { it.copy(reason = "") }
                    if (!progress.stoppedByTheDevice(completedBefore, endedBefore)) {
                        // ⚠ Paused half-way is *paused*, not done: the strip's Resume hangs on it.
                        val wentThrough = progress.completedPasses.value > completedBefore
                        if (!wentThrough && proxyContext.isIndexingPaused(deviceId())) refusal = IndexPassRefused.Reasons.PAUSED
                        break
                    }
                } else {
                    break
                }
            }
            when (refusal) {
                null -> update(capability) { it.copy(phase = Phases.DONE, reason = "") }
                IndexPassRefused.Reasons.PAUSED -> update(capability) { it.copy(phase = Phases.PAUSED, reason = refusal) }
                else -> update(capability) { it.copy(phase = Phases.FAILED, reason = refusal) }
            }
        }
    }

    /**
     * Follows a started pass to its end: `false` once one went through the whole library, `true` when it
     * ended short because the device does not allow indexing now (heat, power, the app not in front), so it
     * is to be asked for again.
     *
     * ⚠⚠ Ended short with the device allowing it is `false` too: the user stopped it, or iOS was low on
     * memory, and nothing but a press starts that again ([ForegroundIndexing]). ⚠ Not while its job is still
     * queued: Android stops a job for its own reasons (a time limit, heat, quota) and runs it again later.
     */
    private suspend fun IndexProgressHolder.stoppedByTheDevice(completedBefore: Long, endedBefore: Long): Boolean {
        var seen = endedBefore
        while (true) {
            combine(completedPasses, finishedPasses) { completed, ended -> completed > completedBefore || ended > seen }.first { it }
            // ⚠ At once: by the time the pass has unwound the app may be in front again.
            val allowed = runCatching { deviceAllows() }.getOrDefault(true)
            if (completesWithin(BACKEND_RETRY_MS, completedBefore)) return false
            // ⚠ What ended may be an automatic pass this start replaced: this one runs on.
            val ended = finishedPasses.value
            if (progress.value == null) {
                if (!allowed || !isQueued()) return !allowed
                // ⚠ Asked again, not only waited on: a queued job that is cancelled never reports.
                while (progress.value == null && finishedPasses.value == ended) {
                    if (completesWithin(DEVICE_RETRY_MS, completedBefore)) return false
                    if (progress.value == null && finishedPasses.value == ended && !isQueued()) return !allowed
                }
            }
            seen = ended
        }
    }

    private suspend fun IndexProgressHolder.isQueued(): Boolean =
        this === mediaProgress && runCatchingCancellable { mediaPassQueued.isQueued() }.getOrDefault(false)

    /** Whether a pass goes through the whole library within [ms]. ⚠ Without a holder it only waits. */
    private suspend fun IndexProgressHolder?.completesWithin(ms: Long, completedBefore: Long): Boolean =
        withTimeoutOrNull(ms) {
            if (this@completesWithin == null) awaitCancellation()
            completedPasses.first { it > completedBefore }
        } != null

    private fun progressFor(capability: InferenceCapability): IndexProgressHolder? = when (capability) {
        InferenceCapability.TEXT_IN_DOCUMENTS, InferenceCapability.TEXT_IN_IMAGES -> documentProgress
        else -> mediaProgress
    }

    /**
     * Starts one pass for [capability] through its own *Index now* operation, so every guard it has
     * applies. Answers the refusal's reason, or `null` when it started (or there is no such pass here).
     */
    private suspend fun firstPass(context: SessionContext, capability: InferenceCapability): String? {
        val opId = when (capability) {
            InferenceCapability.TEXT_IN_DOCUMENTS, InferenceCapability.TEXT_IN_IMAGES -> StartDocumentIndexPass.ID
            else -> StartMediaIndexPass.ID
        }
        val start = context.implementationFactory(opId) as? AsyncOperationImplementation ?: return null
        return try {
            start.execute<org.tenshu.core.Data?>(context, null, context.implementationFactory, null, emptyMap())
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (refused: TenshuException) {
            (refused.error as? IndexPassRefused)?.reason?.get() ?: ModelUnavailable.Reasons.TRANSPORT_FAILED
        } catch (other: Exception) {
            ModelUnavailable.Reasons.TRANSPORT_FAILED
        }
    }

    private fun update(capability: InferenceCapability, change: (FeatureSetupRow) -> FeatureSetupRow) =
        synchronized(lock) { rows[capability]?.let { rows[capability] = change(it) } }

    internal companion object {
        /** A setup in one of these is followed already; a second press joins it. */
        private val UNDER_WAY = setOf(Phases.QUEUED, Phases.DOWNLOADING, Phases.INDEXING)

        /** [backendSettleMs]'s default: well past a CoreML compile and preflight on a phone, which take minutes for the search model. */
        const val BACKEND_SETTLE_MS = 600_000L

        /** How often a `noBackend` first pass is asked again while [backendSettleMs] lasts. */
        const val BACKEND_RETRY_MS = 3_000L

        /** How often a first pass the device does not allow now is asked again. */
        const val DEVICE_RETRY_MS = 15_000L
    }
}
