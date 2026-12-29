package org.tenshu.sdk.ios

import app.tenshu.mia.data.ConversationRepository
import app.tenshu.mia.data.EngineVoiceInput
import app.tenshu.mia.data.SpeechEngine
import app.tenshu.mia.data.VoiceInput
import app.tenshu.mia.data.NotConnectedConversationRepository
import app.tenshu.mia.model.Hit
import app.tenshu.mia.ui.screens.chat.CITATION_THUMBNAIL_PX
import app.tenshu.mia.ui.screens.chat.ChatViewModel
import app.tenshu.mia.ui.screens.history.MiaHistoryViewModel
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArrayOf
import kotlinx.cinterop.memScoped
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tenshu.core.common.util.runCatchingCancellable
import platform.Foundation.NSData
import platform.Foundation.create

/**
 * Wires Mia's view-model layer (`:mia-shared-logic`) to iOS so the SwiftUI `mia-ios` app
 * resolves each screen's view model and observes its `StateFlow` through SKIE — the Mia
 * twin of [CalendarSurface] / [ContactsSurface] (home-and-mia-apps.md §8, M4).
 *
 * The runtime default is the honest **not-connected** repository
 * ([NotConnectedConversationRepository], in `commonMain` so it is unit-tested rather than
 * iOS-only). [MiaLocalRuntime] swaps in the real one — `TenshuConversationRepository` over the
 * in-process route-1 client — once Control has provisioned this app.
 *
 * ⚠⚠ **No mock is reachable from here.** This object bound `MockConversationRepository` until
 * 2026-10-02, on the reasoning that Mia had no backend on any platform; it has had one since
 * MQ-1, and the mock invents photos, places and a device acknowledgement that read as the
 * user's own. That is the shape `NotConnectedTimelineRepository` was written to undo. Mia has no
 * `DEV_HARNESS` scheme and no render probe, so nothing needs a mock installer — add one beside
 * the probe that wants it, not ahead of it.
 *
 * ⚠ View models are built **after** [installRepository]: each factory reads the repository at
 * call time, so a view model made earlier keeps the not-connected one for its whole life. The
 * shipping root guarantees the order by not building the shell until provisioning is known
 * (`ControlSetUpGate`, ADR 0022 §Decision 6).
 *
 * One repository instance backs both view models, so the Chat thread and History observe the
 * same conversation — mirroring the single Koin binding on the other platforms.
 */
object MiaSurface {

    private var installed: ConversationRepository = NotConnectedConversationRepository()

    /**
     * Install the repository subsequently-built view models bind. Called by the tier that owns a
     * live client — today only [MiaLocalRuntime] (route 1).
     */
    fun installRepository(repository: ConversationRepository) {
        installed = repository
    }

    /** Restore the honest **not-connected** surface — the teardown / fallback target. */
    fun installNotConnected() {
        installed = NotConnectedConversationRepository()
    }

    /** AV-1 on iOS (`inference-service.md` §8.6): set once at launch, before any chat view model. */
    private var voice: VoiceInput? = null

    /**
     * Binds the app's speech recogniser, or `null` where this device cannot recognise speech
     * **on-device** (IN-D11). ⚠⚠ The Swift caller decides that (`supportsOnDeviceRecognition`);
     * `null` is what switches the mic off; Chat and Settings say why.
     */
    fun installSpeech(engine: SpeechEngine?) {
        voice = engine?.let { EngineVoiceInput(it) }
    }

    /** Whether a mic is offered: what the Settings line reads. */
    val canDictate: Boolean get() = voice != null

    /**
     * The chat screen's view model.
     *
     * ⚠ No `TargetOpener`: citation taps are out of scope, so a citation stays inert rather than
     * failing on use. The `VoiceInput` is whatever [installSpeech] bound, so the mic shows only
     * where recognition stays on the device.
     */
    fun chatViewModel(): ChatViewModel = ChatViewModel(installed, voice = voice)

    fun historyViewModel(): MiaHistoryViewModel = MiaHistoryViewModel(installed)

    /**
     * A cited photo's thumbnail for the SwiftUI citations cell, or `nil` to keep the glyph
     * (`mia-query-layer.md` §27). Through the installed repository, so it is `previewMiaHit` on
     * the in-process proxy, scoped to what an answer cited; the not-connected repository draws
     * nothing.
     */
    @OptIn(ExperimentalForeignApi::class)
    suspend fun citationThumbnail(hit: Hit): NSData? = withContext(Dispatchers.Default) {
        val bytes = runCatchingCancellable { installed.preview(hit, CITATION_THUMBNAIL_PX) }.getOrNull()
        if (bytes == null || bytes.isEmpty()) null
        else memScoped { NSData.create(bytes = allocArrayOf(bytes), length = bytes.size.toULong()) }
    }
}
