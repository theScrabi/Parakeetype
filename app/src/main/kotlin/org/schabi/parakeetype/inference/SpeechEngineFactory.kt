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
    fun create(modelId: ModelId): SpeechEngine = when (modelId) {
        ModelId.PARAKEET_ULTRA -> ParakeetEngine()
        ModelId.PARAKEET_LITHUANIAN -> ParakeetEngine()
        ModelId.VOXTRAL_MINI -> VoxtralEngine()
        ModelId.QWEN3_1_7B, ModelId.QWEN2_5_0_5B ->
            throw IllegalArgumentException("$modelId is a post-processing model, not a speech model")
    }
}

