package org.schabi.parakeetype.settings.model

import org.assertj.core.api.Assertions.assertThat
import org.junit.Test

/** Tests for [ModelRecommender] with the registered speech models. */
class ModelRecommenderTest {

    private val models = ModelRegistry.all

    private fun suggest(primary: String, vararg additional: String) =
        ModelRecommender.suggest(primary, additional.toList(), models)

    private fun ids(suggestions: List<ModelSuggestion>) = suggestions.map { it.model.id }

    @Test
    fun `Cohere is recommended when it recognises every language`() {
        val s = suggest("de", "en", "fr")
        assertThat(ids(s)).containsExactly(ModelId.COHERE_NANO, ModelId.PARAKEET_ULTRA)
        assertThat(s[0].unsupported).isEmpty()
    }

    @Test
    fun `Parakeet is recommended for a main language only Parakeet recognises`() {
        val s = suggest("ru")
        assertThat(ids(s)).containsExactly(ModelId.PARAKEET_ULTRA)
    }

    @Test
    fun `Lithuanian prefers the Lithuanian model`() {
        val s = suggest("lt")
        assertThat(ids(s)).containsExactly(ModelId.PARAKEET_LITHUANIAN, ModelId.PARAKEET_ULTRA)
        assertThat(s[0].unsupported).isEmpty()
    }

    @Test
    fun `Cohere stays first when it misses a further language, Parakeet follows for it`() {
        val s = suggest("de", "ru")
        assertThat(ids(s)).containsExactly(ModelId.COHERE_NANO, ModelId.PARAKEET_ULTRA)
        assertThat(s[0].unsupported).containsExactly("ru")
        assertThat(s[0].coveredElsewhere).containsExactly("ru")
        assertThat(s[1].unsupported).isEmpty()
    }

    @Test
    fun `Parakeet first with Cohere as the alternative for a language only Cohere recognises`() {
        val s = suggest("ru", "ja")
        assertThat(ids(s)).containsExactly(ModelId.PARAKEET_ULTRA, ModelId.COHERE_NANO)
        assertThat(s[0].unsupported).containsExactly("ja")
        assertThat(s[0].coveredElsewhere).containsExactly("ja")
        assertThat(s[1].supportsPrimary).isFalse()
    }

    @Test
    fun `Lithuanian with a further language lists the models that recognise it`() {
        val s = suggest("lt", "de", "ja")
        assertThat(ids(s)).containsExactly(ModelId.PARAKEET_LITHUANIAN, ModelId.PARAKEET_ULTRA, ModelId.COHERE_NANO)
        assertThat(s[0].unsupported).containsExactly("de", "ja")
        assertThat(s[0].coveredElsewhere).containsExactly("de", "ja")
    }

    @Test
    fun `a main language only Cohere recognises suggests only Cohere`() {
        assertThat(ids(suggest("ja"))).containsExactly(ModelId.COHERE_NANO)
    }

    @Test
    fun `an unknown main language ranks the models by the further languages they recognise`() {
        val s = suggest("tr", "ru", "uk", "en")
        assertThat(ids(s)).containsExactly(ModelId.PARAKEET_ULTRA, ModelId.COHERE_NANO)
        assertThat(s.none { it.supportsPrimary }).isTrue()
    }
}
