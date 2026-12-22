package org.schabi.parakeetype.inference

import org.schabi.parakeetype.audio.AudioChunk
import java.io.File

/**
 * Abstraction over any on-device speech recognition engine.
 *
 * Implementing this interface allows [InferenceService] and [InferenceRepository] to
 * remain model-agnostic - swapping to Moonshine, Canary, etc. requires only
 * a new class that implements this contract, with zero changes to the service layer.
 */
interface SpeechEngine {

    /** `true` once [load] has completed successfully and before [close] is called. */
    val isLoaded: Boolean

    /**
     * Initialises all inference sessions from [modelDir].
     * Must be called on a background thread - loading takes 1-3 s on first run.
     *
     * @throws IllegalStateException if called while already loaded.
     * @throws Exception if any required model file is missing or corrupt.
     */
    fun load(modelDir: File)

    /**
     * Runs inference on [chunk] and returns the recognised text.
     * Must be called only after [load] has returned without error.
     */
    fun transcribe(chunk: AudioChunk): TranscriptResult

    /**
     * The active BCP-47 language tag used by post-processing (filler removal, number
     * normalisation, script-hallucination detection).  Returns [AUTO_LANGUAGE] when the engine is
     * running in auto-detect mode or does not support language selection.
     *
     * Engines that support [setLanguage] should override this to return the stored tag.
     */
    val currentLanguage: String get() = AUTO_LANGUAGE

    /**
     * Sets the active language for inference.
     *
     * [tag] is a BCP-47 language tag (e.g. `"en"`, `"de"`, `"nl"`) or `"auto"` to let the
     * engine detect the language automatically.  Engines that do not support language selection
     * (Parakeet, Voxtral) may leave this as a no-op.
     *
     * Thread-safe; may be called at any time, including between [transcribe] calls.
     */
    fun setLanguage(tag: String) { /* no-op by default */
    }

    /**
     * `true` when the engine only writes Latin, Cyrillic and Greek script, so other scripts in
     * its output are hallucinations that [InferenceRepository] strips. Engines that recognise
     * e.g. Chinese or Arabic return `false`.
     */
    val restrictsScripts: Boolean get() = true

    /**
     * Releases all native ONNX sessions and frees memory.
     * Safe to call even if [load] was never invoked.
     */
    fun close()
}

