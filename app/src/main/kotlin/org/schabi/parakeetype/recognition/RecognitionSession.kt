package org.schabi.parakeetype.recognition

import android.content.Context
import android.content.Intent
import android.os.Build
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.schabi.parakeetype.audio.AudioCaptureManager
import org.schabi.parakeetype.audio.AudioChunk
import org.schabi.parakeetype.audio.ClientAudioReader
import org.schabi.parakeetype.audio.MicrophoneBusyException
import org.schabi.parakeetype.audio.SpeechEndpointer
import org.schabi.parakeetype.audio.toPcm16Bytes
import org.schabi.parakeetype.inference.TextReplacements
import org.schabi.parakeetype.inference.TranscriptResult
import org.schabi.parakeetype.inference.WordTiming
import org.schabi.parakeetype.settings.preferences.AppPreferences
import kotlin.math.log10

private const val TAG = "RecognitionSession"

/** Without any speech for this long the session ends with [SpeechRecognizer.ERROR_SPEECH_TIMEOUT]. */
private const val NO_SPEECH_TIMEOUT_MS = 8_000L

/** Silence after speech that ends the session when the client asks for no length. */
private const val DEFAULT_COMPLETE_SILENCE_MS = 1_000L

/** Report the microphone level every 3rd 32 ms chunk (~10 updates per second). */
private const val LEVEL_REPORT_INTERVAL_CHUNKS = 3

/**
 * Client audio is read as fast as it arrives, so its queue is bounded (~4 s): a long file
 * waits in the client's file instead of in memory while the model loads or decodes.
 */
private const val CLIENT_AUDIO_QUEUE_CHUNKS = 128

/** Longest wait for the post-processing model before the unchanged result is delivered. */
private const val POST_PROCESS_TIMEOUT_MS = 30_000L

/** The [RecognizerIntent] extras a [RecognitionSession] honours. */
data class RecognitionOptions(
    /** [RecognizerIntent.EXTRA_PARTIAL_RESULTS]: report partial results while listening. */
    val partialResults: Boolean = false,
    /**
     * [RecognizerIntent.EXTRA_SEGMENTED_SESSION]: deliver every utterance as a segment and
     * keep listening until stopped, instead of ending after the first utterance.
     */
    val segmented: Boolean = false,
    /** [RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS]; 0 = VAD default. */
    val completeSilenceMs: Long = 0,
    /** [RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS]; 0 = no minimum. */
    val minimumLengthMs: Long = 0,
    /**
     * [RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION] (or a language switch, which needs
     * it): report the spoken language.
     */
    val languageDetection: Boolean = false,
    /** [RecognizerIntent.EXTRA_ENABLE_LANGUAGE_SWITCH]: report switches of the spoken language. */
    val languageSwitch: Boolean = false,
    /**
     * [RecognizerIntent.EXTRA_LANGUAGE_DETECTION_ALLOWED_LANGUAGES] (else
     * [RecognizerIntent.EXTRA_LANGUAGE_SWITCH_ALLOWED_LANGUAGES]); empty = any.
     */
    val detectionLanguages: List<String> = emptyList(),
    /** [RecognizerIntent.EXTRA_REQUEST_WORD_TIMING]: report when each word of a result starts. */
    val wordTiming: Boolean = false,
    /** [RecognizerIntent.EXTRA_REQUEST_WORD_CONFIDENCE]: report the confidence of each word of a result. */
    val wordConfidence: Boolean = false,
) {
    /** Whether results carry their words (`RECOGNITION_PARTS`). */
    val words: Boolean get() = wordTiming || wordConfidence

    companion object {
        fun from(intent: Intent): RecognitionOptions {
            // The language detection callback exists since API 34.
            val languageCallback = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
            val languageSwitch = languageCallback && intent.getStringExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_SWITCH) != null
            return RecognitionOptions(
                partialResults = intent.getBooleanExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false),
                // The segment callbacks exist since API 33.
                segmented = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        intent.hasExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION),
                completeSilenceMs = intent.millisExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS),
                minimumLengthMs = intent.millisExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS),
                languageDetection = languageSwitch || languageCallback &&
                        intent.getBooleanExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, false),
                languageSwitch = languageSwitch,
                detectionLanguages = intent.getStringArrayListExtra(RecognizerIntent.EXTRA_LANGUAGE_DETECTION_ALLOWED_LANGUAGES)
                    ?: intent.getStringArrayListExtra(RecognizerIntent.EXTRA_LANGUAGE_SWITCH_ALLOWED_LANGUAGES)
                    ?: emptyList(),
                // RecognitionPart exists since API 34.
                wordTiming = languageCallback && intent.getBooleanExtra(RecognizerIntent.EXTRA_REQUEST_WORD_TIMING, false),
                wordConfidence = languageCallback &&
                        intent.getBooleanExtra(RecognizerIntent.EXTRA_REQUEST_WORD_CONFIDENCE, false),
            )
        }

        // Documented as long, but clients commonly put an Int.
        @Suppress("DEPRECATION")
        private fun Intent.millisExtra(key: String): Long =
            ((extras?.get(key) as? Number)?.toLong() ?: 0L).coerceAtLeast(0L)
    }
}

/**
 * One speech-recognition session: captures the microphone, runs the audio through the shared
 * [org.schabi.parakeetype.inference.InferenceRepository] and reports the
 * [android.speech.RecognitionListener]-style events to [listener].
 *
 * Used by both speech-recognizer entry points — [ParakeetypeRecognitionService]
 * (`SpeechRecognizer`) and [VoiceInputActivity] (`RecognizerIntent.ACTION_RECOGNIZE_SPEECH`).
 *
 * Capture starts immediately and is buffered while the model is still loading, so nothing
 * said right after [start] is lost. The session ends on its own once the VAD detects the end
 * of the utterance (unless [RecognitionOptions.segmented]), on [stop], or with an error.
 *
 * With [clientAudio] the session transcribes the audio the client supplies
 * ([RecognizerIntent.EXTRA_AUDIO_SOURCE]) instead of the microphone, with the same
 * end-of-speech detection; the end of that input ends the session like [stop].
 *
 * @param audioContext Context the [android.media.AudioRecord] is built on — for the
 *   recognition service an attribution context carrying the calling app's identity.
 * @param clientAudio The client's audio, or `null` to record the microphone.
 * @param languageDetector Guesses the spoken language from the transcript for
 *   [RecognitionOptions.languageDetection].
 * @param clientPackage The app the result is for; with LLM post-processing enabled for it, a
 *   non-segmented session's result is polished by the post-processing model.
 * @param scope Scope on the main dispatcher; every [listener] callback runs on it.
 */
class RecognitionSession(
    private val audioContext: Context,
    private val inference: InferenceConnection,
    private val options: RecognitionOptions,
    private val listener: Listener,
    private val scope: CoroutineScope,
    private val clientAudio: ClientAudioReader? = null,
    private val languageDetector: LanguageDetector? = null,
    private val clientPackage: String? = null,
) {

    /**
     * Mirrors [android.speech.RecognitionListener], plus [onModelLoading]. Called on the main
     * thread.
     */
    interface Listener {
        /**
         * The installed model is not loaded yet ([loading] = `true`) or has finished loading
         * (`false`, only after a `true`). Audio is captured and buffered meanwhile.
         */
        fun onModelLoading(loading: Boolean)

        fun onReadyForSpeech()
        fun onBeginningOfSpeech()
        fun onRmsChanged(rmsdB: Float)

        /**
         * The microphone audio as it is recorded: 16-bit little-endian mono PCM at 16 kHz.
         * Not called for client-supplied audio, which the client has already.
         */
        fun onBufferReceived(buffer: ByteArray)

        /** The spoken language (only with [RecognitionOptions.languageDetection]). */
        fun onLanguageDetection(detection: LanguageDetection)

        /** The session text so far (only with [RecognitionOptions.partialResults]). */
        fun onPartialResult(text: String)

        /**
         * One finished utterance of a [RecognitionOptions.segmented] session. [words] times
         * each word of [text] (only with [RecognitionOptions.words], otherwise empty).
         */
        fun onSegmentResult(text: String, confidence: Float, words: List<WordTiming>)
        fun onEndOfSpeech()

        /**
         * Terminal: the recognised text of a non-segmented session. [words] times each word
         * of [text] (only with [RecognitionOptions.words], otherwise empty).
         */
        fun onResult(text: String, confidence: Float, words: List<WordTiming>)

        /** Terminal: a segmented session ended. */
        fun onEndOfSegmentedSession()

        /**
         * Terminal: [error] is a `SpeechRecognizer.ERROR_*` code. [microphoneBusy] marks an
         * [SpeechRecognizer.ERROR_AUDIO] because another app (e.g. a phone call) has the
         * microphone.
         */
        fun onError(error: Int, microphoneBusy: Boolean = false)
    }

    private val capture = AudioCaptureManager(audioContext)

    private var job: Job? = null
    private var speechStarted = false

    /** Read on the capture thread (see [onLevel]). */
    @Volatile
    private var stopRequested = false

    /** `true` once a terminal callback was delivered or the session was cancelled. */
    private var finished = false

    private val languageTracker = if (options.languageDetection && languageDetector != null) {
        LanguageTracker(options.detectionLanguages, options.languageSwitch)
    } else null

    /** The transcript part whose language was detected last. */
    private var languageText = ""

    fun start() {
        check(job == null) { "session already started" }
        Log.d(TAG, "Starting session: $options")
        job = scope.launch {
            try {
                run()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Recognition failed", e)
                fail(SpeechRecognizer.ERROR_SERVER)
            }
        }
    }

    /** Stops listening. The audio captured so far is still transcribed and delivered. */
    fun stop() {
        if (stopRequested || finished) return
        stopRequested = true
        stopInput()
        if (speechStarted) listener.onEndOfSpeech()
    }

    /** Aborts the session. No further [listener] callbacks are made. */
    fun cancel() {
        finished = true
        job?.cancel()
        // A read blocked on the client's pipe does not react to cancellation.
        clientAudio?.stop()
    }

    private fun stopInput() {
        if (clientAudio != null) clientAudio.stop() else capture.stopCapture()
    }

    private suspend fun run() = coroutineScope {
        val prefs = AppPreferences(audioContext.applicationContext)
        val rawSource = prefs.rawMicCapture.first()
        val postprocessing = prefs.postprocessingEnabled.first()
        val numbersAsDigits = prefs.formatNumbersAsDigits.first()
        val replacements = TextReplacements(prefs.textReplacements.first())

        // Capture → channel → repository. The unlimited channel buffers the audio while
        // awaitRepository() is still waiting for the model to load.
        val audio = Channel<AudioChunk>(if (clientAudio != null) CLIENT_AUDIO_QUEUE_CHUNKS else Channel.UNLIMITED)
        var levelChunks = 0
        // Client audio is ready as soon as the session starts: clients (e.g. Duolingo) write
        // to the pipe only after onReadyForSpeech, so waiting for the first frame deadlocks.
        // The microphone is ready once the AudioRecord delivers its first frame.
        var readyReported = clientAudio != null
        if (readyReported) listener.onReadyForSpeech()
        val endpointer = endpointer()
        val onSpeechProbability = { probability: Float ->
            val event = endpointer?.onFrame(probability)
            // Client audio is read faster than real time: end it at this very frame, not
            // once the main thread handles the event.
            if (event == SpeechEndpointer.Event.EndOfSpeech) clientAudio?.stop()
            if (event != null) launch { onEndpointerEvent(event) }
        }
        val onLevel = { level: Float ->
            // A stop() that raced the start of capture was lost: startCapture resets
            // the manager's stop flag when the AudioRecord starts.
            if (stopRequested) stopInput()
            if (levelChunks++ % LEVEL_REPORT_INTERVAL_CHUNKS == 0) launch {
                if (finished) return@launch
                if (!readyReported) {
                    readyReported = true
                    listener.onReadyForSpeech()
                }
                listener.onRmsChanged(rmsToDb(level))
            }
        }
        launch {
            try {
                // VAD is always on: its speech probability drives the end-of-speech detection.
                val input = clientAudio?.read(onLevel, onSpeechProbability)
                    ?: capture.startCapture(
                        vadEnabled = true,
                        rawSource = rawSource,
                        onSpeechProbability = onSpeechProbability,
                        onLevel = onLevel,
                        onAudio = { samples ->
                            val buffer = samples.toPcm16Bytes()
                            launch { if (!finished) listener.onBufferReceived(buffer) }
                        },
                    )
                input.collect { chunk -> audio.send(chunk) }
                // The client's audio ended on its own: report it like a stop(). Queued behind
                // the endpointer events still pending on the main thread.
                if (clientAudio != null) launch {
                    if (speechStarted && !stopRequested && !finished) listener.onEndOfSpeech()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: MicrophoneBusyException) {
                Log.w(TAG, "Microphone in use by another app", e)
                fail(SpeechRecognizer.ERROR_AUDIO, microphoneBusy = true)
            } catch (e: SecurityException) {
                Log.e(TAG, "Microphone permission missing", e)
                fail(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
            } catch (e: Exception) {
                Log.e(TAG, "Audio capture failed", e)
                fail(SpeechRecognizer.ERROR_AUDIO)
            } finally {
                audio.close()
            }
        }

        var modelLoading = false
        val result = inference.awaitRepository(onLoading = {
            if (!finished) {
                modelLoading = true
                listener.onModelLoading(true)
            }
        })
        val repository = when (result) {
            is InferenceConnection.Result.Ready -> {
                if (modelLoading && !finished) listener.onModelLoading(false)
                // Load the post-processing model while the user speaks (if enabled for the client).
                if (!options.segmented && !options.words) inference.postProcessor()?.warmUp(clientPackage)
                result.repository
            }
            is InferenceConnection.Result.Unavailable -> {
                Log.w(TAG, "Engine unavailable: ${result.reason}")
                fail(result.error)
                return@coroutineScope
            }
        }

        val transcript = TranscriptAccumulator()
        // The words of every final so far: on the streaming path the session text is the
        // finals joined, so these time the words of the result.
        val words = mutableListOf<WordTiming>()
        // With LLM post-processing for this client, the word replacements run as the very last
        // step on the result (see the keyboard's postProcessRecording); applied in the
        // repository too, a rule whose output contains its own phrase would apply twice.
        val deferReplacements = !options.segmented && !options.words &&
                inference.postProcessor()?.appliesTo(clientPackage) == true
        repository.transcribe(
            audio = audio.consumeAsFlow(),
            postprocessingEnabled = postprocessing,
            formatNumbersAsDigits = numbersAsDigits,
            replacements = if (deferReplacements) TextReplacements.NONE else replacements,
            wordTimings = options.words,
        ).collect { result ->
            if (finished) return@collect
            when (result) {
                is TranscriptResult.Partial -> {
                    transcript.onPartial(result.text)
                    if (options.partialResults) {
                        listener.onPartialResult(if (options.segmented) result.text else transcript.text)
                    }
                    detectLanguage(transcript.text)
                }

                is TranscriptResult.Final -> {
                    transcript.onFinal(result.text, result.confidence)
                    words += result.words
                    if (options.segmented) {
                        if (result.text.isNotBlank()) listener.onSegmentResult(result.text, result.confidence, result.words)
                    } else if (options.partialResults) {
                        listener.onPartialResult(transcript.text)
                    }
                    detectLanguage(transcript.text)
                }

                is TranscriptResult.WindowTrimmed -> transcript.onWindowTrimmed()
                // Low confidence / hallucination guard: nothing is added to the transcript.
                is TranscriptResult.Failure -> Log.w(TAG, "Utterance rejected: ${result.cause.message}")
                TranscriptResult.NoSpeech -> Log.d(TAG, "Utterance not understood")
            }
        }

        // The transcription flow ends once capture has ended and the final flush is done.
        if (finished) return@coroutineScope
        finished = true
        if (options.segmented) {
            listener.onEndOfSegmentedSession()
        } else {
            val text = transcript.text
            if (text.isBlank()) listener.onError(SpeechRecognizer.ERROR_NO_MATCH)
            else listener.onResult(
                if (deferReplacements) replacements.apply(postProcess(text) ?: text) else text,
                transcript.confidence, words,
            )
        }
    }

    /**
     * [text] polished by the post-processing model when it is enabled for [clientPackage], else
     * `null`. Not with word timings: they time the words of the unchanged text.
     */
    private suspend fun postProcess(text: String): String? {
        if (options.words) return null
        val host = inference.postProcessor() ?: return null
        if (!host.appliesTo(clientPackage)) return null
        return withTimeoutOrNull(POST_PROCESS_TIMEOUT_MS) { host.process(text) }
    }

    /**
     * The end-of-speech detection for [options], or `null` when the session only ends on
     * [stop]: a segmented session runs until stopped unless the client asked for a silence /
     * length limit.
     */
    private fun endpointer(): SpeechEndpointer? {
        if (options.segmented && options.completeSilenceMs <= 0 && options.minimumLengthMs <= 0) return null
        return SpeechEndpointer(
            silenceMs = options.completeSilenceMs.takeIf { it > 0 } ?: DEFAULT_COMPLETE_SILENCE_MS,
            noSpeechTimeoutMs = NO_SPEECH_TIMEOUT_MS.takeUnless { options.segmented },
            minimumLengthMs = options.minimumLengthMs,
        )
    }

    /**
     * Reports the language of [transcript]'s latest clauses when it changed. Detected from the
     * text before the result is delivered, so the report reaches the client first.
     */
    private suspend fun detectLanguage(transcript: String) {
        val tracker = languageTracker ?: return
        val text = languageDetectionText(transcript)
        if (text.isEmpty() || text == languageText) return
        languageText = text
        val hypotheses = withContext(Dispatchers.IO) { languageDetector!!.detect(text) }
        Log.d(TAG, "Language of \"$text\": $hypotheses")
        val detection = (if (hypotheses == null) tracker.onDetectionFailed() else tracker.onHypotheses(hypotheses))
            ?: return
        if (!finished) listener.onLanguageDetection(detection)
    }

    /** Runs on the main thread. */
    private fun onEndpointerEvent(event: SpeechEndpointer.Event) {
        if (finished || stopRequested) return
        when (event) {
            SpeechEndpointer.Event.SpeechStart -> {
                speechStarted = true
                listener.onBeginningOfSpeech()
            }

            SpeechEndpointer.Event.EndOfSpeech -> {
                Log.d(TAG, "End of speech detected")
                stop()
            }

            SpeechEndpointer.Event.NoSpeech -> {
                Log.d(TAG, "No speech within ${NO_SPEECH_TIMEOUT_MS}ms")
                fail(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
            }
        }
    }

    private fun fail(error: Int, microphoneBusy: Boolean = false) {
        if (finished) return
        finished = true
        listener.onError(error, microphoneBusy)
        job?.cancel()
        clientAudio?.stop()
    }

    internal companion object {
        /**
         * Maps a normalised RMS level in [0.0, 1.0] to the `rmsdB` scale recognizer clients
         * expect: roughly -2 (silence) to 10 (loud speech), as Google's recognizer reports.
         */
        fun rmsToDb(level: Float): Float {
            val dbfs = 20f * log10(level.coerceAtLeast(1e-5f))
            return ((dbfs + 50f) / 4f).coerceIn(-2f, 10f)
        }
    }
}
