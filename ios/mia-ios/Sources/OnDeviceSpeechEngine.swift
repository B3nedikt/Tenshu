import AVFoundation
import Speech
import TenshuSdk

/// Speaking to Mia on iOS (AV-1, inference-service.md §8.6): Apple's recogniser, on-device only.
///
/// ⚠⚠ **On-device or absent** (IN-D11). `make()` returns nil unless the recogniser for the user's
/// language can run on the device, and every request sets `requiresOnDeviceRecognition`, so audio
/// never leaves the phone. Nil is what switches the mic off; Chat and Settings say why.
///
/// ⚠ Permissions are asked on the **first tap of the mic**, never at launch: Mia is fully usable by
/// typing, and a microphone prompt on a cold start teaches people to deny by reflex. A refusal just
/// ends listening: the user tapped a mic, they did not ask to be told off.
final class OnDeviceSpeechEngine: NSObject, SpeechEngine {

    static func make() -> OnDeviceSpeechEngine? {
        guard let recognizer = SFSpeechRecognizer(locale: Locale.current) ?? SFSpeechRecognizer(),
              recognizer.supportsOnDeviceRecognition
        else { return nil }
        return OnDeviceSpeechEngine(recognizer: recognizer)
    }

    private let recognizer: SFSpeechRecognizer
    private let audio = AVAudioEngine()
    private var request: SFSpeechAudioBufferRecognitionRequest?
    private var task: SFSpeechRecognitionTask?
    private var sink: SpeechSink?
    /// Bumped by every begin: a callback from an earlier session finds a different number and is ignored.
    private var session = 0
    /// The user stopped before listening started (the permission answer was still out).
    private var stopRequested = false
    /// A tap is on the input bus. ⚠ `audio.inputNode` is touched only then or after the session is
    /// set to record: reading it earlier binds the input to the idle session's format (0 Hz on a
    /// device with no route yet), and every later listen then refuses that format.
    private var tapped = false

    private init(recognizer: SFSpeechRecognizer) {
        self.recognizer = recognizer
        super.init()
        // ⚠ A call, Siri or another app taking the audio session stops the engine under us. End the
        // utterance there, delivering what was heard, rather than leaving the mic shown as on.
        NotificationCenter.default.addObserver(
            forName: AVAudioSession.interruptionNotification, object: nil, queue: .main
        ) { [weak self] note in
            let began = (note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt)
                .flatMap(AVAudioSession.InterruptionType.init(rawValue:)) == .began
            if began { self?.end() }
        }
    }

    func begin(sink: SpeechSink) {
        // A fresh session supersedes anything still winding down, without telling the new sink.
        teardown()
        session += 1
        let mine = session
        self.sink = sink
        stopRequested = false
        authorize { [weak self] granted in
            guard let self, self.session == mine else { return }
            guard granted, !self.stopRequested else { self.finish(nil); return }
            do { try self.listen(session: mine) } catch { self.finish(nil) }
        }
    }

    func end() {
        // Not listening yet: the permission answer is still out. Make it end there.
        guard request != nil else { stopRequested = true; return }
        // ⚠ endAudio, not cancel: the recogniser then delivers what was said as a final result.
        if audio.isRunning { audio.stop() }
        removeTap()
        request?.endAudio()
    }

    private func listen(session mine: Int) throws {
        let audioSession = AVAudioSession.sharedInstance()
        try audioSession.setCategory(.record, mode: .measurement, options: .duckOthers)
        try audioSession.setActive(true, options: .notifyOthersOnDeactivation)

        let input = audio.inputNode
        let format = input.outputFormat(forBus: 0)
        // ⚠ No input route reports a 0-channel / 0 Hz format, and installing a tap with it raises
        // an Objective-C exception Swift cannot catch. Treat it as unavailable instead.
        guard format.channelCount > 0, format.sampleRate > 0 else { throw SpeechUnavailable() }

        let request = SFSpeechAudioBufferRecognitionRequest()
        request.shouldReportPartialResults = true
        // ⚠⚠ The guarantee, not a preference: the recogniser refuses rather than going online.
        request.requiresOnDeviceRecognition = true
        self.request = request

        // ⚠ Never two taps on one bus (an uncatchable exception): `teardown` removes it on every path.
        removeTap()
        input.installTap(onBus: 0, bufferSize: 1024, format: format) { buffer, _ in
            request.append(buffer)
        }
        tapped = true
        audio.prepare()
        try audio.start()

        task = recognizer.recognitionTask(with: request) { [weak self] result, error in
            guard let self, self.session == mine else { return }
            if let result {
                let text = result.bestTranscription.formattedString
                if result.isFinal { self.finish(text); return }
                self.sink?.onPartial(text: text)
            }
            // ⚠ Quiet about errors in the UI: the common ones are "no speech", a user who changed
            // their mind, not a fault to report.
            if error != nil { self.finish(nil) }
        }
    }

    /// Ends listening once, delivering [text] when there is one.
    private func finish(_ text: String?) {
        guard let sink else { teardown(); return }
        self.sink = nil
        teardown()
        if let text, !text.isEmpty { sink.onFinal(text: text) } else { sink.onEnded() }
    }

    /// Releases the microphone on every path: engine stopped, tap removed, session deactivated.
    private func teardown() {
        if audio.isRunning { audio.stop() }
        removeTap()
        task?.cancel()
        task = nil
        request = nil
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }

    private func removeTap() {
        guard tapped else { return }
        audio.inputNode.removeTap(onBus: 0)
        tapped = false
    }

    private func authorize(_ done: @escaping (Bool) -> Void) {
        SFSpeechRecognizer.requestAuthorization { status in
            guard status == .authorized else { DispatchQueue.main.async { done(false) }; return }
            let microphone: (Bool) -> Void = { granted in DispatchQueue.main.async { done(granted) } }
            if #available(iOS 17.0, *) {
                AVAudioApplication.requestRecordPermission(completionHandler: microphone)
            } else {
                AVAudioSession.sharedInstance().requestRecordPermission(microphone)
            }
        }
    }
}

private struct SpeechUnavailable: Error {}
