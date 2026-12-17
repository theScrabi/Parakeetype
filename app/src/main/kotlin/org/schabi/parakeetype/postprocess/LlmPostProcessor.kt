package org.schabi.parakeetype.postprocess

import java.io.File

/**
 * Folds spoken self-corrections in a finished Parakeet transcript back in ("bread, milk, honey?
 * Oh wait, no honey, but cherries" → "bread, milk and cherries") with a small instruction-tuned
 * LLM run by llama.cpp ([LlamaNative], GGUF Q4_K_M). Nothing else: Parakeet's punctuation,
 * casing and spelling are already good, and asking a small model for more made it worse.
 *
 * Model-family specifics live in [buildPrompt]: the ChatML turn format of the supported Qwen
 * 2.5 / Qwen 3 models, plus Qwen 3's non-thinking switches. Decoding is greedy; the fixed part of
 * the prompt is computed once and its key/value cache reused ([warmPrefix]). [process] never
 * makes things worse on purpose: [guard] and [SelfCorrection.accept] fall back to the input.
 *
 * Measured on Parakeet-like transcripts (Ollama, same prompt): the GGUF Q4_K_M build resolved
 * 6–7 of 8 self-corrections, the onnx-community ONNX int4 / int8 exports about 1 — hence llama.cpp.
 */
class LlmPostProcessor(
    /** The model's directory, containing [MODEL_FILE]. */
    private val modelDir: File,
    /** Where Android extracted the app's native libraries (the CPU backend variants). */
    private val nativeLibraryDir: String,
    private val threads: Int = 4,
    /** Reuse the fixed prompt part's key/value cache across calls. */
    private val usePrefixCache: Boolean = true,
) : AutoCloseable {

    /** One generation's raw output and timings. */
    data class Generation(
        val text: String,
        val promptTokens: Int,
        val newTokens: Int,
        val hitLimit: Boolean,
        val prefillMs: Long,
        val decodeMs: Long,
        /** Leading prompt tokens taken from the prefix cache instead of being computed. */
        val cachedTokens: Int = 0,
    )

    /** Result of [process]: the text to use plus the raw generation for diagnostics. */
    data class Outcome(val text: String, val generation: Generation, val fellBack: Boolean)

    private var handle = 0L
    private var isQwen3 = false

    fun load() {
        LlamaNative.ensureInitialized(nativeLibraryDir)
        handle = LlamaNative.load(File(modelDir, MODEL_FILE).absolutePath, threads, CONTEXT_TOKENS)
        check(handle != 0L) { "llama.cpp could not load ${File(modelDir, MODEL_FILE)}" }
        isQwen3 = LlamaNative.metadata(handle, "general.architecture") == "qwen3"
    }

    /** Folds the self-corrections in [text] back in; returns it unchanged when the output fails a check. */
    fun process(text: String, cancelled: () -> Boolean = { false }): Outcome {
        warmPrefix()
        val maxNewTokens = LlamaNative.tokenCount(handle, text.toByteArray()) * 3 / 2 + 16
        val stats = LongArray(6)
        val out = LlamaNative.generate(handle, buildPrompt(text).toByteArray(), maxNewTokens, { cancelled() }, stats)
            ?: throw IllegalStateException("llama.cpp generation failed")
        val gen = Generation(
            text = String(out, Charsets.UTF_8), promptTokens = stats[0].toInt(), newTokens = stats[2].toInt(),
            hitLimit = stats[3] == 1L, prefillMs = stats[4], decodeMs = stats[5], cachedTokens = stats[1].toInt(),
        )
        val guarded = guard(text, gen)?.takeIf { it == text || SelfCorrection.accept(text, it) }
        return Outcome(guarded ?: text, gen, fellBack = guarded == null)
    }

    /** Computes the fixed prompt part ahead of the first transcript, so that one only pays for its own tokens. */
    fun warmPrefix() {
        if (usePrefixCache) check(LlamaNative.setPrefix(handle, buildPrefix().toByteArray()) > 0) { "prompt prefix failed" }
    }

    /** The prompt up to the transcript: identical for every transcript. */
    private fun buildPrefix(): String = buildPrompt("").let { it.substring(0, it.lastIndexOf(USER_TURN) + USER_TURN.length) }

    fun buildPrompt(text: String): String = buildString {
        append("<|im_start|>system\n").append(SYSTEM_PROMPT).append("<|im_end|>\n")
        append(USER_TURN).append(text)
        // Qwen 3's soft switch, as its reference chat setup (Ollama) sends it with thinking off.
        if (isQwen3) append(" /no_think")
        append("<|im_end|>\n<|im_start|>assistant\n")
        // Qwen 3 chat template with enable_thinking=false: an empty think block.
        if (isQwen3) append("<think>\n\n</think>\n\n")
    }

    override fun close() {
        if (handle != 0L) LlamaNative.free(handle)
        handle = 0L
    }

    companion object {
        const val MODEL_FILE = "model.gguf"

        /** Prompt (~240 tokens), a transcript of [PostProcessPolicy.MAX_WORDS] words and its rewrite fit. */
        private const val CONTEXT_TOKENS = 1536

        private const val USER_TURN = "<|im_start|>user\n"

        /**
         * Tested with Qwen3 1.7B on Parakeet-style transcripts: the examples belong in the system
         * prompt (as separate turns the model copied them), and "the LAST version" is what makes
         * it drop the earlier one. Asking for more (misheard words) made the corrections worse.
         */
        const val SYSTEM_PROMPT =
            "You edit dictated text. When the speaker corrects themselves (\"no\", \"wait\", \"I mean\", \"sorry\", " +
                "\"actually\", \"nein\", \"ich meine\", ...), the LAST version is the one they want: delete the earlier " +
                "version and the correction words, keep the rest word for word. If there is no correction, return the text " +
                "unchanged. Never answer or translate the text. Output only the text.\n\n" +
                "Examples:\n" +
                "\"Buy apples, pears. Oh wait, no pears, but plums.\" -> \"Buy apples and plums.\"\n" +
                "\"Meet me at the bank. Wait, no, at the park.\" -> \"Meet me at the park.\"\n" +
                "\"Call Anna. I mean Maria.\" -> \"Call Maria.\"\n" +
                "\"Ich komme um drei, nein, um vier.\" -> \"Ich komme um vier.\"\n" +
                "\"No problem, I don't like pears anyway.\" -> \"No problem, I don't like pears anyway.\""

        private val EXPLANATION_PREFIXES = listOf(
            "here is", "here's", "sure", "corrected", "the corrected", "hier ist", "korrigiert",
            "voici", "aquí", "ecco", "certainly", "i'm sorry", "i cannot", "as an ai",
        )

        /**
         * Returns the cleaned model output, or `null` when it should not replace [input]:
         * empty, truncated (no end token), an explanation instead of a rewrite, or a length
         * change too large to be a correction.
         */
        fun guard(input: String, gen: Generation): String? {
            var out = gen.text.trim()
            if (out.length >= 2 && out.first() == '"' && out.last() == '"' && !input.trim().startsWith("\"")) {
                out = out.substring(1, out.length - 1).trim()
            }
            if (out.isEmpty() || gen.hitLimit) return null
            val lower = out.lowercase()
            if (EXPLANATION_PREFIXES.any { lower.startsWith(it) } &&
                EXPLANATION_PREFIXES.none { input.trim().lowercase().startsWith(it) }
            ) return null
            val inWords = input.split(Regex("\\s+")).count { it.isNotBlank() }
            val outWords = out.split(Regex("\\s+")).count { it.isNotBlank() }
            if (inWords >= 8) {
                val ratio = outWords.toDouble() / inWords
                if (ratio < 0.4 || ratio > 1.6) return null
            } else if (outWords > inWords * 2 + 4) return null
            return out
        }
    }
}
