package org.schabi.parakeetype.inference

/**
 * JNI binding to transcribe.cpp (`app/src/main/cpp/stt_jni.cpp`), which runs the Cohere
 * Transcribe speech models (GGUF). Call [NativeRuntime.ensureInitialized] first. A handle is
 * used by one thread at a time.
 */
internal object TranscribeNative {

    /** Returns a session handle, or 0 when the model could not be loaded. */
    external fun open(path: String, threads: Int): Long

    external fun close(handle: Long)

    /**
     * Transcribes 16 kHz mono [pcm] in [-1, 1]. [language] is a language code, or `null` to let
     * the model detect it. Returns the text as UTF-8, or `null` on a failure; `confidence[0]`
     * receives the geometric mean of the token probabilities (NaN when there are none).
     */
    external fun transcribe(handle: Long, pcm: FloatArray, language: String?, confidence: FloatArray): ByteArray?
}
