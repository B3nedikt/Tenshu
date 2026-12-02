package app.tenshu.mia.data

import app.tenshu.mia.ui.screens.chat.ChatViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * iOS dictation's Kotlin half (`inference-service.md` §8.6): a platform [SpeechEngine] becomes the
 * same [VoiceInput] Android's recogniser is, through the real [ChatViewModel].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EngineVoiceInputTest {

    @BeforeTest
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private class FakeEngine : SpeechEngine {
        var sink: SpeechSink? = null
        var begins = 0
        var ends = 0
        override fun begin(sink: SpeechSink) {
            begins++
            this.sink = sink
        }
        override fun end() {
            ends++
        }
    }

    private class Repo : ConversationRepository {
        val sent = mutableListOf<String>()
        override fun messages() = kotlinx.coroutines.flow.MutableStateFlow(emptyList<app.tenshu.mia.model.MiaMessage>())
        override fun replying() = kotlinx.coroutines.flow.MutableStateFlow(false)
        override fun history() = kotlinx.coroutines.flow.MutableStateFlow(emptyList<app.tenshu.mia.model.Conversation>())
        override suspend fun send(text: String) { sent += text }
    }

    @Test
    fun partialsFillTheComposer_andTheTranscriptIsPutThereNotSent() = runTest {
        val engine = FakeEngine()
        val repo = Repo()
        val vm = ChatViewModel(repo, voice = EngineVoiceInput(engine))
        assertTrue(vm.canListen)

        vm.toggleListening()
        assertEquals(1, engine.begins)
        assertTrue(vm.uiState.first().listening)

        engine.sink!!.onPartial("photos from")
        assertEquals("photos from", vm.uiState.first().input)

        engine.sink!!.onFinal("photos from last summer")
        val state = vm.uiState.first()
        assertEquals("photos from last summer", state.input)
        assertFalse(state.listening)
        // ⚠⚠ Never sent: a misheard search would answer the wrong question unnoticed.
        assertTrue(repo.sent.isEmpty())
    }

    @Test
    fun tappingAgainEndsTheUtterance_andARefusalJustStops() = runTest {
        val engine = FakeEngine()
        val vm = ChatViewModel(Repo(), voice = EngineVoiceInput(engine))

        vm.toggleListening()
        vm.toggleListening()
        assertEquals(1, engine.ends, "the second tap ends listening, delivering what was heard")

        engine.sink!!.onEnded()
        assertFalse(vm.uiState.first().listening)

        // A refused permission reports onEnded straight from begin: the mic simply goes quiet.
        vm.toggleListening()
        engine.sink!!.onEnded()
        assertFalse(vm.uiState.first().listening)
        assertEquals("", vm.uiState.first().input)
    }

    /**
     * ⚠⚠ Review of §8.6: a send ends the dictation, and the recogniser then delivers what it heard.
     * That late transcript refilled the composer with the question just sent.
     */
    @Test
    fun aTranscriptArrivingAfterSendIsDropped() = runTest {
        val engine = FakeEngine()
        val repo = Repo()
        val vm = ChatViewModel(repo, voice = EngineVoiceInput(engine))

        vm.toggleListening()
        engine.sink!!.onPartial("photos from")
        vm.send()
        assertEquals(listOf("photos from"), repo.sent)
        assertFalse(vm.uiState.first().listening, "sending stops listening at once")

        engine.sink!!.onPartial("photos from last")
        engine.sink!!.onFinal("photos from last summer")
        assertEquals("", vm.uiState.first().input, "nothing heard after the send comes back")

        // The next dictation is not affected.
        vm.toggleListening()
        engine.sink!!.onFinal("where was I")
        assertEquals("where was I", vm.uiState.first().input)
    }
}
