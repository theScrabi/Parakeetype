package org.schabi.parakeetype.recognition

import android.content.AttributionSource
import android.content.ContextParams
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.speech.ModelDownloadListener
import android.speech.RecognitionPart
import android.speech.RecognitionService
import android.speech.RecognitionSupport
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.schabi.parakeetype.R
import org.schabi.parakeetype.audio.ClientAudioReader
import org.schabi.parakeetype.audio.PIPELINE_SAMPLE_RATE
import org.schabi.parakeetype.audio.PcmFormat
import org.schabi.parakeetype.audio.PermissionHelper
import org.schabi.parakeetype.audio.VadFilter
import org.schabi.parakeetype.inference.WordTiming
import org.schabi.parakeetype.settings.model.ModelStorageManager

private const val TAG = "ParakeetypeRecognition"

/**
 * Languages of the Parakeet TDT 0.6B v3 model (BCP-47), reported by
 * [ParakeetypeRecognitionService.onCheckRecognitionSupport].
 */
internal val PARAKEET_LANGUAGES = listOf(
    "bg", "cs", "da", "de", "el", "en", "es", "et", "fi", "fr", "hr", "hu", "it",
    "lt", "lv", "mt", "nl", "pl", "pt", "ro", "ru", "sk", "sl", "sv", "uk",
)

/**
 * On-device [RecognitionService]: lets other apps use Parakeetype through
 * [SpeechRecognizer] (and lets the user pick it as the system's voice-input service).
 *
 * The service binds [org.schabi.parakeetype.inference.InferenceService] for as long as a client
 * is bound, so the model starts loading as soon as a client creates its `SpeechRecognizer` and
 * is shared with the keyboard. Each `startListening` runs one [RecognitionSession]; the
 * platform allows one session at a time (the default [getMaxConcurrentSessionsCount]).
 *
 * The platform already checked that the caller holds `RECORD_AUDIO`. Audio is recorded on an
 * attribution context built from the caller's [Callback.getCallingAttributionSource], so the
 * microphone use is attributed to (and shown for) the calling app as well.
 *
 * Instead of the microphone, a client can supply the audio itself through
 * [RecognizerIntent.EXTRA_AUDIO_SOURCE] (a file or pipe of raw PCM, described by the
 * `EXTRA_AUDIO_SOURCE_*` extras); Parakeetype then needs no microphone permission of its own.
 *
 * The service has no UI, so it tells the user directly when a recognition has to wait for the
 * model to load or fails because no model is installed or another app has the microphone — with a toast, as a service in the
 * background may not start an activity. Android suppresses those toasts while Parakeetype's
 * notifications are disabled; that is accepted.
 */
class ParakeetypeRecognitionService : RecognitionService() {

    private val scope = MainScope()
    private lateinit var inference: InferenceConnection

    private var session: RecognitionSession? = null

    override fun onCreate() {
        super.onCreate()
        inference = InferenceConnection(this).also { it.bind() }
    }

    override fun onDestroy() {
        session?.cancel()
        session = null
        scope.cancel()
        inference.unbind()
        super.onDestroy()
    }

    override fun onStartListening(recognizerIntent: Intent, listener: Callback) {
        if (session != null) {
            listener.send { error(SpeechRecognizer.ERROR_RECOGNIZER_BUSY) }
            return
        }
        val clientAudio = if (recognizerIntent.hasExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE)) {
            clientAudio(recognizerIntent) ?: run {
                listener.send { error(SpeechRecognizer.ERROR_CLIENT) }
                return
            }
        } else null
        if (clientAudio == null && !PermissionHelper.hasRecordPermission(this)) {
            // Parakeetype itself also needs the permission; it is granted in the app.
            Log.w(TAG, "RECORD_AUDIO not granted to Parakeetype")
            listener.send { error(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) }
            return
        }

        // Must be created before returning: the platform only skips its own data-delivery
        // bookkeeping when the attribution context exists by then.
        val audioContext = createContext(
            ContextParams.Builder()
                .setNextAttributionSource(listener.callingAttributionSource)
                .build()
        )
        val options = RecognitionOptions.from(recognizerIntent)
        session = RecognitionSession(
            audioContext = audioContext,
            inference = inference,
            options = options,
            listener = CallbackListener(listener, options),
            scope = scope,
            clientAudio = clientAudio,
            languageDetector = TextClassifierLanguageDetector(this),
            clientPackage = listener.callingAttributionSource.packageName,
        ).also { it.start() }
    }

    /**
     * The reader for the client's [RecognizerIntent.EXTRA_AUDIO_SOURCE], or `null` (after
     * closing the descriptor) when the extra is no file descriptor or the audio format is not
     * supported.
     */
    private fun clientAudio(intent: Intent): ClientAudioReader? {
        val descriptor = IntentCompat.getParcelableExtra(
            intent, RecognizerIntent.EXTRA_AUDIO_SOURCE, ParcelFileDescriptor::class.java,
        ) ?: run {
            Log.w(TAG, "EXTRA_AUDIO_SOURCE is not a ParcelFileDescriptor")
            return null
        }
        val format = PcmFormat(
            encoding = intent.getIntExtra(
                RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT,
            ),
            channelCount = intent.getIntExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1),
            sampleRate = intent.getIntExtra(
                RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, PIPELINE_SAMPLE_RATE,
            ),
        )
        if (!format.isSupported) {
            Log.w(TAG, "Unsupported client audio format: $format")
            descriptor.close()
            return null
        }
        Log.d(TAG, "Reading client audio: $format")
        return ClientAudioReader(
            input = ParcelFileDescriptor.AutoCloseInputStream(descriptor),
            format = format,
            loadVad = { VadFilter.load(this) },
        )
    }

    override fun onStopListening(listener: Callback) {
        session?.stop()
    }

    override fun onCancel(listener: Callback) {
        session?.cancel()
        session = null
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun onCheckRecognitionSupport(recognizerIntent: Intent, supportCallback: SupportCallback) {
        val support = RecognitionSupport.Builder().apply {
            if (ModelStorageManager.isModelReady(this@ParakeetypeRecognitionService)) {
                setInstalledOnDeviceLanguages(PARAKEET_LANGUAGES)
            } else {
                // Installed by importing the model archive in the app; there is no download.
                setSupportedOnDeviceLanguages(PARAKEET_LANGUAGES)
            }
        }.build()
        supportCallback.onSupportResult(support)
    }

    /**
     * Parakeetype cannot download a model (it has no network access): the model archive is
     * imported in the app. Without one, the user is told so.
     */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun onTriggerModelDownload(recognizerIntent: Intent) {
        if (!ModelStorageManager.isModelReady(this)) showToast(R.string.voice_input_error_no_model, Toast.LENGTH_LONG)
    }

    /** Like [onTriggerModelDownload], and tells [listener] whether the model is there. */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    override fun onTriggerModelDownload(
        recognizerIntent: Intent,
        attributionSource: AttributionSource,
        listener: ModelDownloadListener,
    ) {
        val installed = ModelStorageManager.isModelReady(this)
        if (!installed) showToast(R.string.voice_input_error_no_model, Toast.LENGTH_LONG)
        reportModelDownload(installed, listener)
    }

    private fun showToast(@StringRes text: Int, duration: Int) {
        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) {
            Log.w(TAG, "Notifications are disabled - Android suppresses this toast: ${getString(text)}")
        }
        Toast.makeText(this, text, duration).show()
    }

    /** Forwards the session events to the client; a terminal event ends the session. */
    private inner class CallbackListener(
        private val callback: Callback,
        private val options: RecognitionOptions,
    ) : RecognitionSession.Listener {
        override fun onModelLoading(loading: Boolean) {
            if (loading) showToast(R.string.status_engine_loading, Toast.LENGTH_SHORT)
        }

        override fun onReadyForSpeech() = callback.send { readyForSpeech(Bundle()) }
        override fun onBeginningOfSpeech() = callback.send { beginningOfSpeech() }
        override fun onRmsChanged(rmsdB: Float) = callback.send { rmsChanged(rmsdB) }
        override fun onBufferReceived(buffer: ByteArray) = callback.send { bufferReceived(buffer) }

        // Only requested on API 34+ (see RecognitionOptions.languageDetection).
        override fun onLanguageDetection(detection: LanguageDetection) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
            callback.send { languageDetection(detection.toBundle()) }
        }

        override fun onPartialResult(text: String) = callback.send { partialResults(resultsBundle(text, null)) }
        // Segmented sessions only exist on API 33+ (see RecognitionOptions.segmented).
        override fun onSegmentResult(text: String, confidence: Float, words: List<WordTiming>) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
            callback.send { segmentResults(resultsBundle(text, confidence).withParts(words)) }
        }

        override fun onEndOfSpeech() = callback.send { endOfSpeech() }

        override fun onResult(text: String, confidence: Float, words: List<WordTiming>) {
            endSession()
            callback.send { results(resultsBundle(text, confidence).withParts(words)) }
        }

        override fun onEndOfSegmentedSession() {
            endSession()
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
            callback.send { endOfSegmentedSession() }
        }

        override fun onError(error: Int, microphoneBusy: Boolean) {
            endSession()
            // Only reported when no model is installed (see InferenceConnection).
            if (error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE) {
                showToast(R.string.voice_input_error_no_model, Toast.LENGTH_LONG)
            }
            if (microphoneBusy) showToast(R.string.status_error_mic_busy, Toast.LENGTH_LONG)
            callback.send { error(error) }
        }

        private fun endSession() {
            session = null
        }

        /** Adds [words] as `RECOGNITION_PARTS` (only requested on API 34+, see [RecognitionOptions.words]). */
        private fun Bundle.withParts(words: List<WordTiming>) = apply {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || words.isEmpty()) return@apply
            val parts = wordParts(words, options.wordTiming, options.wordConfidence).map { it.toRecognitionPart() }
            putParcelableArrayList(SpeechRecognizer.RECOGNITION_PARTS, ArrayList(parts))
        }
    }
}

/**
 * Answers `SpeechRecognizer.triggerModelDownload` with a listener: there is nothing to
 * download, so the listener hears right away that the model is installed, or that the
 * language is unavailable until the user imports a model in the app.
 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
internal fun reportModelDownload(modelInstalled: Boolean, listener: ModelDownloadListener) {
    if (modelInstalled) listener.onSuccess() else listener.onError(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
}

/** Builds the `results` / `partialResults` bundle: one hypothesis, optionally scored. */
private fun resultsBundle(text: String, confidence: Float?) = Bundle().apply {
    putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text))
    if (confidence != null) putFloatArray(SpeechRecognizer.CONFIDENCE_SCORES, floatArrayOf(confidence))
}

@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
private fun WordPart.toRecognitionPart(): RecognitionPart = RecognitionPart.Builder(text)
    .setTimestampMillis(timestampMillis)
    .setConfidenceLevel(confidenceLevel)
    .build()

/** Builds the `languageDetection` bundle. */
private fun LanguageDetection.toBundle() = Bundle().apply {
    putString(SpeechRecognizer.DETECTED_LANGUAGE, language)
    putInt(SpeechRecognizer.LANGUAGE_DETECTION_CONFIDENCE_LEVEL, confidenceLevel)
    putStringArrayList(SpeechRecognizer.TOP_LOCALE_ALTERNATIVES, ArrayList(alternatives))
    if (switchResult != null) putInt(SpeechRecognizer.LANGUAGE_SWITCH_RESULT, switchResult)
}

/** Client callbacks are binder calls; a client that died is simply no longer notified. */
private inline fun RecognitionService.Callback.send(block: RecognitionService.Callback.() -> Unit) {
    try {
        block()
    } catch (e: RemoteException) {
        Log.w(TAG, "Recognition client is gone", e)
    }
}
