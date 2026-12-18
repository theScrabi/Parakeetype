package org.schabi.parakeetype.inference

import android.os.Build

/**
 * The app's native library (`app/src/main/cpp`): transcribe.cpp for the Cohere Transcribe speech
 * model, on the ggml of the llama.cpp submodule. Built for arm64-v8a and x86_64 only; see
 * [isSupported].
 */
object NativeRuntime {

    /** The device runs an ABI the native library is built for. */
    val isSupported: Boolean get() = Build.SUPPORTED_ABIS?.firstOrNull() in setOf("arm64-v8a", "x86_64")

    private var initialized = false

    /**
     * Loads the library and ggml's best CPU backend from [nativeLibraryDir] (the app's
     * `applicationInfo.nativeLibraryDir`); idempotent.
     */
    @Synchronized
    fun ensureInitialized(nativeLibraryDir: String) {
        if (initialized) return
        System.loadLibrary("parakeetype_native")
        loadBackends(nativeLibraryDir)
        initialized = true
    }

    private external fun loadBackends(dir: String)
}
