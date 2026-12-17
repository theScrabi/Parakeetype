package org.schabi.parakeetype.postprocess

import android.os.Build

/**
 * JNI binding to llama.cpp (`app/src/main/cpp/llm_jni.cpp`), which runs the post-processing
 * models (GGUF). Built for arm64-v8a and x86_64 only; see [isSupported]. Text crosses the
 * boundary as UTF-8 bytes. A handle is used by one thread at a time ([PostProcessorHost]'s mutex).
 */
internal object LlamaNative {

    fun interface Cancel {
        fun cancelled(): Boolean
    }

    /** The device runs the ABI the native library is built for. */
    val isSupported: Boolean get() = Build.SUPPORTED_ABIS.firstOrNull() in setOf("arm64-v8a", "x86_64")

    private var initialized = false

    /** Loads the library and the best CPU backend from [nativeLibraryDir]; idempotent. */
    @Synchronized
    fun ensureInitialized(nativeLibraryDir: String) {
        if (initialized) return
        System.loadLibrary("parakeetype_llm")
        init(nativeLibraryDir)
        initialized = true
    }

    private external fun init(backendDir: String)

    /** Returns a handle, or 0 when the model or its context could not be created. */
    external fun load(path: String, threads: Int, contextTokens: Int): Long

    external fun free(handle: Long)

    /** A GGUF metadata value, e.g. `general.architecture`; `null` if absent. */
    external fun metadata(handle: Long, key: String): String?

    external fun tokenCount(handle: Long, text: ByteArray): Int

    /** Precomputes the key/value cache of [prefix]; returns its token count, or -1. */
    external fun setPrefix(handle: Long, prefix: ByteArray): Int

    /**
     * Greedy generation after [prompt], reusing the prefix cache when the prompt starts with it.
     * Returns the output, or `null` on a failure. [stats]: prompt tokens, cached tokens, new
     * tokens, hit limit (1/0), prefill ms, decode ms.
     */
    external fun generate(handle: Long, prompt: ByteArray, maxNewTokens: Int, cancel: Cancel, stats: LongArray): ByteArray?
}
