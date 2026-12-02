package app.tenshu.mia.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A platform speech recogniser seen from Kotlin (`inference-service.md` §8.6): iOS implements it in
 * Swift over `SFSpeechRecognizer`, where the audio session, the permission prompts and the
 * recogniser are natural to drive, and [EngineVoiceInput] turns its callbacks into [VoiceInput].
 *
 * ⚠⚠ **On-device or not at all, decided by whoever constructs it** (IN-D11): an engine exists only
 * where recognition runs on the device, so its absence is what hides the mic.
 */
interface SpeechEngine {
    /**
     * Starts listening and reports into [sink]. Permission prompts happen here, on the first tap;
     * a refusal calls [SpeechSink.onEnded] and nothing else.
     */
    fun begin(sink: SpeechSink)

    /** The user finished speaking: stop the audio and deliver what was heard as a final result. */
    fun end()
}

/** What a [SpeechEngine] reports. Any thread. */
interface SpeechSink {
    fun onPartial(text: String)

    /** A completed utterance. Listening has stopped. */
    fun onFinal(text: String)

    /** Listening stopped with nothing (more) to deliver: no speech, a refusal or an error. */
    fun onEnded()
}

/**
 * [VoiceInput] over a [SpeechEngine], with Android's semantics (`AndroidVoiceInput`): partials as
 * they arrive, one transcript per utterance, and the transcript **put in the composer by the view
 * model, never sent**.
 */
class EngineVoiceInput(private val engine: SpeechEngine) : VoiceInput {

    private val _listening = MutableStateFlow(false)
    override val listening: StateFlow<Boolean> = _listening.asStateFlow()

    private val _partial = MutableStateFlow("")
    override val partial: StateFlow<String> = _partial.asStateFlow()

    private val _transcripts = MutableSharedFlow<String>(extraBufferCapacity = 4)
    override val transcripts: Flow<String> = _transcripts.asSharedFlow()

    private val sink = object : SpeechSink {
        override fun onPartial(text: String) {
            if (_listening.value && text.isNotEmpty()) _partial.value = text
        }

        override fun onFinal(text: String) {
            _partial.value = ""
            // ⚠ The transcript before `listening` drops, so whatever follows the mic going quiet
            // already sees what was said.
            text.takeIf { it.isNotBlank() }?.let { _transcripts.tryEmit(it) }
            _listening.value = false
        }

        override fun onEnded() {
            _partial.value = ""
            _listening.value = false
        }
    }

    override fun start() {
        if (_listening.value) return
        _partial.value = ""
        _listening.value = true
        engine.begin(sink)
    }

    override fun stop() {
        if (!_listening.value) return
        // ⚠ Not listening from this moment, as Android's `stop()` (review): the mic goes quiet at
        // once, a send's next state cannot read as still dictating, and a stop that lands before
        // the permission answer is not lost. `end` still delivers what was heard as a final result.
        _listening.value = false
        _partial.value = ""
        engine.end()
    }
}
