package org.schabi.parakeetype.inference

/**
 * Decides whether [InferenceService] drops the loaded model to give memory back to the system.
 *
 * Both engines keep their weights in the app's own memory (Parakeet through ONNX Runtime, Cohere
 * with transcribe.cpp's `no_mmap`), which Android cannot reclaim without killing the process.
 * Since API 34 apps no longer receive the memory-pressure trim levels (`TRIM_MEMORY_RUNNING_*`,
 * `MODERATE`, `COMPLETE`) nor `onLowMemory`, so the service polls
 * `ActivityManager.MemoryInfo.lowMemory` (Android's own "about to kill cached apps" point) and
 * asks this guard.
 *
 * Pure — safe to unit-test on the JVM.
 */
object MemoryGuard {

    enum class Decision { Keep, Shed }

    /**
     * @param lowMemory `ActivityManager.MemoryInfo.lowMemory`.
     * @param engineLoaded Whether a model is loaded at all.
     * @param sessionActive A transcription is running ([InferenceRepository.isBusy]).
     * @param keyboardVisible The keyboard is shown: the user is about to speak.
     */
    fun decide(
        lowMemory: Boolean,
        engineLoaded: Boolean,
        sessionActive: Boolean,
        keyboardVisible: Boolean,
    ): Decision = if (lowMemory && engineLoaded && !sessionActive && !keyboardVisible) {
        Decision.Shed
    } else {
        Decision.Keep
    }
}
