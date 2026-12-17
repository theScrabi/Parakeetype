package org.schabi.parakeetype.postprocess

import org.schabi.parakeetype.settings.model.ModelId
import org.schabi.parakeetype.settings.model.ModelInfo
import org.schabi.parakeetype.settings.model.ModelRegistry

/**
 * Which post-processing models a device is offered, and which installed one is used.
 *
 * The 1.7B model needs ~3.5 GB of RAM while loaded (≈4.6 GB together with Parakeet, measured
 * on the emulator), so it is only offered on phones with 8 GB of RAM or more; smaller phones
 * get the 0.5B model (~1.9 GB). An "8 GB" phone reports a little less than 8·10⁹ bytes as
 * total memory (the kernel and firmware keep some), hence the 7·10⁹ threshold.
 */
object PostProcessModels {

    const val LARGE_MODEL_MIN_RAM_BYTES = 7_000_000_000L

    /** The models shown to the user on a device with [totalRamBytes] of RAM, best first. */
    fun offered(totalRamBytes: Long): List<ModelInfo> =
        if (totalRamBytes >= LARGE_MODEL_MIN_RAM_BYTES) ModelRegistry.postProcessing
        else ModelRegistry.postProcessing.filter { it.id == ModelId.QWEN2_5_0_5B }

    /** The model recommended for a device with [totalRamBytes] of RAM. */
    fun recommended(totalRamBytes: Long): ModelId = offered(totalRamBytes).first().id

    /**
     * The model to run: the user's [selected] one when it is installed, otherwise the best
     * installed model offered on this device, otherwise any installed one; `null` without any.
     */
    fun resolve(selected: String?, installed: Set<ModelId>, totalRamBytes: Long): ModelId? {
        val picked = selected?.let { name -> ModelRegistry.postProcessing.firstOrNull { it.id.name == name }?.id }
        if (picked != null && picked in installed) return picked
        return offered(totalRamBytes).firstOrNull { it.id in installed }?.id
            ?: ModelRegistry.postProcessing.firstOrNull { it.id in installed }?.id
    }
}

/** When a finished transcript is post-processed. */
object PostProcessPolicy {

    /**
     * Languages the prompt has few-shot examples for and the benchmark covered. Other languages
     * are left alone: a small model tends to translate them into one of these.
     */
    val SUPPORTED_LANGUAGES = setOf("en", "de", "fr", "es", "it")

    /**
     * Longer recordings are left alone: the rewrite takes roughly as long as reading the text
     * aloud on a phone, and the user waits for it.
     */
    const val MAX_WORDS = 150

    /** Post-processing is on and [packageName] (the target app) is whitelisted. */
    fun appliesTo(enabled: Boolean, apps: Set<String>, packageName: String?): Boolean =
        enabled && packageName != null && packageName in apps

    /**
     * The language to prompt in: the user's forced language if set, else the detected one, else
     * the device language — `null` (no post-processing) when the first known one is unsupported.
     */
    fun language(forced: String?, detected: String?, deviceLanguage: String?): String? {
        val tag = forced ?: detected ?: deviceLanguage ?: return null
        return tag.substringBefore('-').substringBefore('_').lowercase().takeIf { it in SUPPORTED_LANGUAGES }
    }

    /**
     * Picks the prompt language from the language classifier's ranked [hypotheses] (tag, score)
     * for a transcript. Short lower-case transcripts are often ranked wrongly (German as Dutch),
     * so a supported runner-up with a fair score wins over an unsupported top guess, and an
     * unsure classifier falls back to [deviceLanguage]. Only a confident unsupported guess
     * skips post-processing (`null`): prompting with another language's examples makes a small
     * model translate.
     */
    fun detectedLanguage(hypotheses: List<Pair<String, Float>>, deviceLanguage: String?): String? {
        fun base(tag: String) = tag.substringBefore('-').substringBefore('_').lowercase()
        val top = hypotheses.firstOrNull()
        if (top != null && base(top.first) in SUPPORTED_LANGUAGES) return base(top.first)
        hypotheses.firstOrNull { base(it.first) in SUPPORTED_LANGUAGES && it.second >= RUNNER_UP_MIN_SCORE }
            ?.let { return base(it.first) }
        if (top != null && top.second >= CONFIDENT_SCORE) return null
        return deviceLanguage?.let(::base)?.takeIf { it in SUPPORTED_LANGUAGES }
    }

    private const val RUNNER_UP_MIN_SCORE = 0.3f
    private const val CONFIDENT_SCORE = 0.5f

    fun wordCount(text: String): Int = text.split(Regex("\\s+")).count { it.isNotBlank() }
}
