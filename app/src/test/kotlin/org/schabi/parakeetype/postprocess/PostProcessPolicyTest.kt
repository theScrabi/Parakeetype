package org.schabi.parakeetype.postprocess

import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import org.schabi.parakeetype.settings.model.ModelId

class PostProcessPolicyTest {

    private val gb6 = 5_600_000_000L // what a 6 GB phone reports
    private val gb8 = 7_400_000_000L // what an 8 GB phone reports

    @Test
    fun `phones below 8 GB are only offered the small model`() {
        assertThat(PostProcessModels.offered(gb6).map { it.id }).containsExactly(ModelId.QWEN2_5_0_5B)
        assertThat(PostProcessModels.recommended(gb6)).isEqualTo(ModelId.QWEN2_5_0_5B)
    }

    @Test
    fun `phones with 8 GB get both models with Qwen3 recommended`() {
        assertThat(PostProcessModels.offered(gb8).map { it.id })
            .containsExactly(ModelId.QWEN3_1_7B, ModelId.QWEN2_5_0_5B)
        assertThat(PostProcessModels.recommended(gb8)).isEqualTo(ModelId.QWEN3_1_7B)
    }

    @Test
    fun `resolve prefers the installed selection, then the best installed model`() {
        val both = setOf(ModelId.QWEN3_1_7B, ModelId.QWEN2_5_0_5B)
        assertThat(PostProcessModels.resolve("QWEN2_5_0_5B", both, gb8)).isEqualTo(ModelId.QWEN2_5_0_5B)
        assertThat(PostProcessModels.resolve(null, both, gb8)).isEqualTo(ModelId.QWEN3_1_7B)
        assertThat(PostProcessModels.resolve("QWEN3_1_7B", setOf(ModelId.QWEN2_5_0_5B), gb8))
            .isEqualTo(ModelId.QWEN2_5_0_5B)
        assertThat(PostProcessModels.resolve("bogus", both, gb6)).isEqualTo(ModelId.QWEN2_5_0_5B)
        // A large model restored from a backup still runs on a small phone if it is all there is.
        assertThat(PostProcessModels.resolve(null, setOf(ModelId.QWEN3_1_7B), gb6)).isEqualTo(ModelId.QWEN3_1_7B)
        assertThat(PostProcessModels.resolve("QWEN3_1_7B", emptySet(), gb8)).isNull()
    }

    @Test
    fun `only whitelisted apps are post-processed and only when enabled`() {
        val apps = setOf("org.example.mail")
        assertThat(PostProcessPolicy.appliesTo(true, apps, "org.example.mail")).isTrue()
        assertThat(PostProcessPolicy.appliesTo(false, apps, "org.example.mail")).isFalse()
        assertThat(PostProcessPolicy.appliesTo(true, apps, "org.example.chat")).isFalse()
        assertThat(PostProcessPolicy.appliesTo(true, apps, null)).isFalse()
    }

    @Test
    fun `language uses the first known source and skips unsupported ones`() {
        assertThat(PostProcessPolicy.language("de", "en", "fr")).isEqualTo("de")
        assertThat(PostProcessPolicy.language(null, "fr-CA", "en")).isEqualTo("fr")
        assertThat(PostProcessPolicy.language(null, null, "it_IT")).isEqualTo("it")
        assertThat(PostProcessPolicy.language(null, "pl", "en")).isNull()
        assertThat(PostProcessPolicy.language(null, null, null)).isNull()
    }

    @Test
    fun `detected language tolerates a wrong top guess but not a confident unsupported one`() {
        val p = PostProcessPolicy
        assertThat(p.detectedLanguage(listOf("de-DE" to 0.9f), "en")).isEqualTo("de")
        // Short German ranked as Dutch, German close behind.
        assertThat(p.detectedLanguage(listOf("nl" to 0.45f, "de" to 0.4f), "en")).isEqualTo("de")
        // Unsure and nothing supported: the device language.
        assertThat(p.detectedLanguage(listOf("af" to 0.3f, "nl" to 0.2f), "de")).isEqualTo("de")
        assertThat(p.detectedLanguage(emptyList(), "it")).isEqualTo("it")
        // Confidently Polish: skip rather than translate.
        assertThat(p.detectedLanguage(listOf("pl" to 0.95f, "de" to 0.02f), "de")).isNull()
        assertThat(p.detectedLanguage(listOf("af" to 0.3f), "pl")).isNull()
    }

    private fun gen(text: String, hitLimit: Boolean = false) =
        LlmPostProcessor.Generation(text, 0, 0, hitLimit, 0, 0)

    @Test
    fun `guard accepts a plausible correction and strips wrappers`() {
        val input = "ich habe morgen um drei uhr einen termin beim arzt"
        assertThat(LlmPostProcessor.guard(input, gen("Ich habe morgen um 3 Uhr einen Termin beim Arzt.")))
            .isEqualTo("Ich habe morgen um 3 Uhr einen Termin beim Arzt.")
        assertThat(LlmPostProcessor.guard("hello there", gen("<transcript>\nHello there.\n</transcript>")))
            .isEqualTo("Hello there.")
        assertThat(LlmPostProcessor.guard("hello there", gen("\"Hello there.\""))).isEqualTo("Hello there.")
    }

    @Test
    fun `guard rejects empty, truncated, chatty and length-changing output`() {
        val input = "can you send me the report until friday please and thanks"
        assertThat(LlmPostProcessor.guard(input, gen(""))).isNull()
        assertThat(LlmPostProcessor.guard(input, gen("Can you send me the report", hitLimit = true))).isNull()
        assertThat(LlmPostProcessor.guard(input, gen("Sure, I will send you the report by Friday."))).isNull()
        assertThat(LlmPostProcessor.guard(input, gen("Report."))).isNull()
        assertThat(LlmPostProcessor.guard("ok", gen("Okay, here is a long answer to your short question indeed."))).isNull()
    }
}
