package org.schabi.parakeetype.inference

import android.util.Log
import org.schabi.parakeetype.audio.AudioChunk
import java.io.File
import java.io.RandomAccessFile
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

private const val TAG = "CohereEngine"

/**
 * Cohere Transcribe 2 Nano, run by transcribe.cpp on the shared ggml runtime ([NativeRuntime]).
 *
 * An offline encoder-decoder model: every [transcribe] call decodes the whole chunk, so
 * [InferenceRepository] drives it through its sliding-window path (not the chunked-TDT
 * streaming path, which needs Parakeet's transducer state).
 *
 * The model recognises [LANGUAGES] and detects the spoken one itself. With a language set
 * ([setLanguage]) that it supports it is told the language instead, which is more accurate.
 *
 * @param nativeLibraryDir The app's `applicationInfo.nativeLibraryDir`, where ggml's CPU
 *   backend libraries are.
 */
class CohereEngine(
    private val nativeLibraryDir: String,
    private val threads: Int = defaultThreads(),
) : SpeechEngine {

    private val lock = Any()
    private var handle = 0L

    /**
     * A read-only mapping of the model file for [warmUp]. transcribe.cpp maps the same file,
     * so both share its pages in the page cache: pages loaded through this mapping are what
     * transcribe.cpp then reads. File-backed and clean, Android can still reclaim them.
     */
    @Volatile
    private var warmUpMapping: MappedByteBuffer? = null

    @Volatile
    override var isLoaded: Boolean = false
        private set

    @Volatile
    private var language: String? = null

    override val currentLanguage: String get() = language ?: AUTO_LANGUAGE

    /** Its output is not limited to Latin, Cyrillic and Greek: it also writes CJK and Arabic. */
    override val restrictsScripts: Boolean get() = false

    override fun setLanguage(tag: String) {
        val code = tag.substringBefore('-').lowercase()
        language = code.takeIf { tag != "auto" && it in LANGUAGES }
        Log.d(TAG, "Language: ${language ?: "detect"}")
    }

    override fun load(modelDir: File) {
        synchronized(lock) {
            check(!isLoaded) { "Already loaded; call close() before reloading" }
            val start = System.currentTimeMillis()
            NativeRuntime.ensureInitialized(nativeLibraryDir)
            val model = File(modelDir, MODEL_FILE)
            handle = TranscribeNative.open(model.absolutePath, threads)
            check(handle != 0L) { "transcribe.cpp could not load $model" }
            warmUpMapping = RandomAccessFile(model, "r").use {
                it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length())
            }
            isLoaded = true
            Log.i(TAG, "Loaded ${model.name} (${model.length() / (1024 * 1024)} MB, $threads threads) in ${System.currentTimeMillis() - start} ms")
        }
    }

    override fun transcribe(chunk: AudioChunk): TranscriptResult = synchronized(lock) {
        if (!isLoaded) return TranscriptResult.Failure(IllegalStateException("Engine not loaded"))
        if (chunk.samples.isEmpty()) return TranscriptResult.Partial("")
        val pcm = FloatArray(chunk.samples.size) { chunk.samples[it] / 32768f }
        val confidence = FloatArray(1)
        val start = System.currentTimeMillis()
        val bytes = TranscribeNative.transcribe(handle, pcm, language, confidence)
            ?: return TranscriptResult.Failure(IllegalStateException("transcribe.cpp failed to transcribe"))
        val text = String(bytes, Charsets.UTF_8).trim()
        val elapsed = System.currentTimeMillis() - start
        Log.d(TAG, "Transcribed ${pcm.size * 1000L / chunk.sampleRate} ms of audio in $elapsed ms (${text.length} chars)")
        val conf = confidence[0].takeUnless { it.isNaN() } ?: 1f
        TranscriptResult.Partial(text, confidence = conf)
    }

    /**
     * transcribe.cpp memory-maps the weights (its default): they live in file-backed pages
     * Android reclaims under memory pressure without unloading the engine or killing the
     * process, which keeps Parakeetype from crowding out memory-hungry apps. The price is a
     * slow first transcription after a reclaim, which reads the weights back page by page.
     * This reads them back in one go while the user is still about to speak: almost free when
     * the pages are still there ([MappedByteBuffer.isLoaded] asks the kernel, `mincore`).
     */
    override fun warmUp() {
        val mapping = warmUpMapping ?: return
        if (mapping.isLoaded) return
        val start = System.currentTimeMillis()
        mapping.load()
        // isLoaded is only a hint: a few missing pages make it false, then load() takes ~1 ms.
        Log.i(TAG, "Warm-up: model pages loaded in ${System.currentTimeMillis() - start} ms")
    }

    override fun close() {
        synchronized(lock) {
            if (handle != 0L) TranscribeNative.close(handle)
            handle = 0L
            warmUpMapping = null
            isLoaded = false
        }
    }

    companion object {
        /** The model file inside the model directory (and the archive). */
        const val MODEL_FILE = "model.gguf"

        /** The languages Cohere Transcribe 2 Nano recognises (ISO 639-1). */
        val LANGUAGES: Set<String> = setOf(
            "en", "fr", "de", "it", "es", "pt", "el", "nl", "pl", "zh", "ja", "ko", "vi", "ar",
        )

        private fun defaultThreads(): Int = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
    }
}
