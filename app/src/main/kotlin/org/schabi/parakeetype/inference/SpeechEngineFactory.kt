package org.schabi.parakeetype.inference

import org.schabi.parakeetype.settings.model.ModelId

/**
 * Creates the appropriate [SpeechEngine] implementation for the given [ModelId].
 *
 * Adding support for a new model requires:
 *  1. A new [ModelId] enum value
 *  2. A new [SpeechEngine] implementation class
 *  3. A branch here
 */
object SpeechEngineFactory {
    /** [nativeLibraryDir]: the app's `applicationInfo.nativeLibraryDir` (for the GGUF engines). */
    fun create(modelId: ModelId, nativeLibraryDir: String): SpeechEngine = when (modelId) {
        ModelId.COHERE_NANO -> CohereEngine(nativeLibraryDir)
        ModelId.PARAKEET_ULTRA -> ParakeetEngine()
        ModelId.PARAKEET_LITHUANIAN -> ParakeetEngine()
        ModelId.VOXTRAL_MINI -> VoxtralEngine()
    }
}

