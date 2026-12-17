package org.schabi.parakeetype.postprocess

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.schabi.parakeetype.recognition.TextClassifierLanguageDetector
import org.schabi.parakeetype.recognition.languageDetectionText
import org.schabi.parakeetype.settings.model.ModelId
import org.schabi.parakeetype.settings.model.ModelRegistry
import org.schabi.parakeetype.settings.model.ModelStorageManager
import org.schabi.parakeetype.settings.preferences.AppPreferences
import java.util.Locale

private const val TAG = "PostProcessorHost"

/** Unload delay after the last use when the model is not kept loaded. */
private const val IDLE_UNLOAD_MS = 60_000L

/**
 * Owns the post-processing language model inside
 * [org.schabi.parakeetype.inference.InferenceService], shared by the keyboard and the speech
 * recognizer like the speech engine.
 *
 * The model is loaded on first use (or ahead of it by [warmUp]) and, with
 * [AppPreferences.keepLlmPostprocessLoaded] (default), kept until [unload] (memory pressure)
 * or [close]; otherwise it is unloaded [IDLE_UNLOAD_MS] after its last use. Every model access
 * is serialised by [mutex]. A load that fails closes the half-built processor.
 */
class PostProcessorHost(context: Context, private val scope: CoroutineScope) {

    private val app = context.applicationContext
    private val prefs = AppPreferences(app)
    private val mutex = Mutex()
    private val languageDetector = TextClassifierLanguageDetector(app)
    private val totalRam: Long = ActivityManager.MemoryInfo()
        .also { app.getSystemService(ActivityManager::class.java)?.getMemoryInfo(it) }.totalMem

    private var processor: LlmPostProcessor? = null
    private var loadedId: ModelId? = null
    private var idleUnload: Job? = null

    @Volatile
    private var closed = false

    /** Post-processing is on, [packageName] is whitelisted and a model is installed. */
    suspend fun appliesTo(packageName: String?): Boolean =
        PostProcessPolicy.appliesTo(prefs.llmPostprocessEnabled.first(), prefs.llmPostprocessApps.first(), packageName) &&
                resolveModel() != null

    /**
     * Rewrites [text] and returns the result, or `null` to keep [text]: unsupported language,
     * too long, no model, the model output failed its guard, or the caller was cancelled (the
     * generation stops at the next token).
     */
    suspend fun process(text: String): String? = withContext(Dispatchers.Default) {
        if (PostProcessPolicy.wordCount(text) > PostProcessPolicy.MAX_WORDS) {
            Log.i(TAG, "Kept: longer than ${PostProcessPolicy.MAX_WORDS} words")
            return@withContext null
        }
        val lang = language(text) ?: run {
            Log.i(TAG, "Kept: language not supported (forced=${prefs.forcedLanguage.first()}, device=${Locale.getDefault().language}, text=\"${languageDetectionText(text)}\")")
            return@withContext null
        }
        val job = coroutineContext.job
        mutex.withLock {
            idleUnload?.cancel()
            try {
                val pp = ensureLoaded() ?: return@withLock null
                val start = System.currentTimeMillis()
                val outcome = pp.process(text, lang, cancelled = { !job.isActive || closed })
                val g = outcome.generation
                Log.i(
                    TAG, "Post-processed in ${System.currentTimeMillis() - start} ms: prompt ${g.promptTokens} tokens " +
                            "(${g.cachedTokens} cached, prefill ${g.prefillMs} ms), ${g.newTokens} new tokens " +
                            "(${g.decodeMs} ms), fallback=${outcome.fellBack}"
                )
                if (outcome.fellBack) Log.i(TAG, "Kept: the model output failed the guard: \"${g.text}\"")
                else if (outcome.text == text) Log.i(TAG, "Kept: the model found nothing to change")
                outcome.text.takeUnless { outcome.fellBack || it == text }
            } catch (e: Exception) {
                Log.e(TAG, "Post-processing failed", e)
                null
            } finally {
                afterUse()
            }
        }
    }

    /**
     * Loads the model ahead of use when post-processing is enabled for [packageName] (for any
     * app when `null`), so the first dictation doesn't wait for the load.
     */
    fun warmUp(packageName: String? = null) {
        scope.launch(Dispatchers.Default) {
            val apps = prefs.llmPostprocessApps.first()
            if (!prefs.llmPostprocessEnabled.first() || apps.isEmpty()) return@launch
            if (packageName != null && packageName !in apps) return@launch
            mutex.withLock {
                idleUnload?.cancel()
                try {
                    val pp = ensureLoaded()
                    // Precompute the fixed prompt part for the likely language, so the first
                    // dictation only pays for its own words.
                    val lang = PostProcessPolicy.language(prefs.forcedLanguage.first(), null, Locale.getDefault().language)
                    if (pp != null && lang != null) {
                        val start = System.currentTimeMillis()
                        pp.warmPrefix(lang)
                        Log.i(TAG, "Prompt prefix for $lang ready in ${System.currentTimeMillis() - start} ms")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Loading the post-processing model failed", e)
                } finally {
                    afterUse()
                }
            }
        }
    }

    /**
     * The model files or settings changed: drop a loaded model whose files are gone or that no
     * longer applies, and load the one that applies when the model is kept loaded.
     */
    fun onModelsChanged() {
        scope.launch(Dispatchers.Default) {
            mutex.withLock {
                val id = loadedId
                if (id != null && (!ModelStorageManager.isModelReady(app, id) || resolveModel() != id)) unloadLocked()
            }
            if (prefs.keepLlmPostprocessLoaded.first()) warmUp()
        }
    }

    /** Frees the model's RAM (memory pressure); the next [process] loads it again. */
    fun unload() {
        scope.launch(Dispatchers.Default) { mutex.withLock { unloadLocked() } }
    }

    /**
     * Releases the model for good (service destroyed). A running generation notices [closed]
     * at its next token and releases the model itself when it ends.
     */
    fun close() {
        closed = true
        idleUnload?.cancel()
        if (mutex.tryLock()) {
            try {
                unloadLocked()
            } finally {
                mutex.unlock()
            }
        }
    }

    private suspend fun resolveModel(): ModelId? {
        val installed = ModelRegistry.postProcessing.filter { ModelStorageManager.isModelReady(app, it) }.map { it.id }.toSet()
        return PostProcessModels.resolve(prefs.llmPostprocessModel.first(), installed, totalRam)
    }

    /** Under [mutex]. Returns the processor for the model that applies, loading it if needed. */
    private suspend fun ensureLoaded(): LlmPostProcessor? {
        if (closed) return null
        val id = resolveModel() ?: return null
        processor?.let { if (loadedId == id) return it }
        unloadLocked()
        val start = System.currentTimeMillis()
        val pp = LlmPostProcessor(ModelStorageManager.getModelDir(app, id), threads = inferenceThreads())
        try {
            pp.load()
        } catch (e: Throwable) {
            pp.close()
            throw e
        }
        processor = pp
        loadedId = id
        Log.i(TAG, "Loaded $id in ${System.currentTimeMillis() - start} ms")
        return pp
    }

    /** Under [mutex]: release now when closed, otherwise schedule the idle unload unless kept loaded. */
    private suspend fun afterUse() {
        if (closed) {
            unloadLocked()
            return
        }
        if (prefs.keepLlmPostprocessLoaded.first()) return
        idleUnload = scope.launch(Dispatchers.Default) {
            delay(IDLE_UNLOAD_MS)
            mutex.withLock { unloadLocked() }
        }
    }

    private fun unloadLocked() {
        processor?.let {
            it.close()
            Log.i(TAG, "Unloaded $loadedId")
        }
        processor = null
        loadedId = null
    }

    private suspend fun language(text: String): String? {
        val forced = prefs.forcedLanguage.first()
        if (forced != null) return PostProcessPolicy.language(forced, null, null)
        val hypotheses = languageDetector.detect(languageDetectionText(text)).orEmpty().map { it.languageTag to it.score }
        Log.d(TAG, "Language hypotheses: $hypotheses")
        return PostProcessPolicy.detectedLanguage(hypotheses, Locale.getDefault().language)
    }

    /** Half the cores, 2–4: Parakeet keeps running on its own 2 threads meanwhile. */
    private fun inferenceThreads(): Int = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
}
