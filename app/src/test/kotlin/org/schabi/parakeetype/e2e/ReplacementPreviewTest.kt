package org.schabi.parakeetype.e2e

import android.text.InputType
import android.view.inputmethod.EditorInfo
import kotlinx.coroutines.test.runTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import org.schabi.parakeetype.ime.FakeInputConnection
import org.schabi.parakeetype.ime.TextInjector
import org.schabi.parakeetype.inference.AUTO_LANGUAGE
import org.schabi.parakeetype.inference.FakeSpeechEngine
import org.schabi.parakeetype.inference.InferenceRepository
import org.schabi.parakeetype.inference.TextReplacement
import org.schabi.parakeetype.inference.TextReplacements
import org.schabi.parakeetype.inference.TranscriptResult
import org.schabi.parakeetype.inference.cleanForDisplay
import org.schabi.parakeetype.inference.silentAudioFlow

/**
 * Word replacements and fillers on the offline (sliding-window) path that Cohere uses,
 * driven through [InferenceRepository] and [TextInjector] the way the keyboard wires them:
 * the repository gets no replacements, the injector's display cleaning ([cleanForDisplay])
 * applies them.
 *
 * Regression: the repository used to apply the replacements to finals only. A final whose
 * replaced phrase was already frozen in the field (unreplaced, from the preview) no longer
 * aligned with it, and the injector's fallback wrote the whole sentence a second time.
 */
class ReplacementPreviewTest {

    private val replacements = TextReplacements(listOf(TextReplacement("parakeet type", "Parakeetype")))

    private fun editorInfo() = EditorInfo().apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_NORMAL
    }

    /** Dictates [responses] (one per stride) and returns the field, logging every step. */
    private suspend fun dictate(responses: List<String>, language: String = "de"): String {
        val ic = FakeInputConnection()
        val injector = TextInjector(
            ic,
            editorInfo(),
            displayCleanFn = { text, isSentenceStart ->
                text.cleanForDisplay(isSentenceStart, language, replacements = replacements)
            },
            splitsPhrase = replacements::splitsPhrase,
        )
        InferenceRepository(FakeSpeechEngine(responses.map { TranscriptResult.Partial(it) }))
            .transcribe(silentAudioFlow(responses.size + 2))
            .collect { result ->
                when (result) {
                    is TranscriptResult.Partial -> {
                        injector.setPartial(result.text)
                        // The preview already shows the replacement and no fillers.
                        assertThat(ic.fieldText).doesNotContain("parakeet type").doesNotContain("äh")
                    }
                    is TranscriptResult.Final -> injector.commitFinal(result.text)
                    is TranscriptResult.WindowTrimmed -> injector.resetAfterTrim(result.stableWords)
                    else -> {}
                }
                println("${result::class.simpleName}: ${ic.fieldText}")
            }
        return ic.fieldText.trim()
    }

    private val secondSentence = listOf("Das geht", "Das geht gut.", "Das geht gut.", "Das geht gut.")

    @Test
    fun `replaced phrase frozen before the sentence final is written once`() = runTest {
        val field = dictate(
            listOf(
                "Mit parakeet type",
                "Mit parakeet type schreibe ich heute",
                "Mit parakeet type schreibe ich heute alle meine Nachrichten.",
                "Mit parakeet type schreibe ich heute alle meine Nachrichten.",
                "Mit parakeet type schreibe ich heute alle meine Nachrichten.",
            ) + secondSentence
        )
        assertThat(field).isEqualTo("Mit Parakeetype schreibe ich heute alle meine Nachrichten. Das geht gut.")
    }

    @Test
    fun `replaced phrase frozen before a window trim is replaced`() = runTest {
        val field = dictate(
            listOf(
                "Ich tippe mit",
                "Ich tippe mit parakeet type",
                "Ich tippe mit parakeet type jeden Tag meine",
                "Ich tippe mit parakeet type jeden Tag meine langen Nachrichten an",
                "Ich tippe mit parakeet type jeden Tag meine langen Nachrichten an meine Freunde.",
                "Ich tippe mit parakeet type jeden Tag meine langen Nachrichten an meine Freunde.",
                "Ich tippe mit parakeet type jeden Tag meine langen Nachrichten an meine Freunde.",
            ) + secondSentence
        )
        assertThat(field).isEqualTo(
            "Ich tippe mit Parakeetype jeden Tag meine langen Nachrichten an meine Freunde. Das geht gut."
        )
    }

    @Test
    fun `replaced phrase in the composing tail is written once`() = runTest {
        val field = dictate(
            listOf(
                "Heute schreibe ich",
                "Heute schreibe ich meine Nachrichten",
                "Heute schreibe ich meine Nachrichten wieder mit",
                "Heute schreibe ich meine Nachrichten wieder mit parakeet type.",
                "Heute schreibe ich meine Nachrichten wieder mit parakeet type.",
                "Heute schreibe ich meine Nachrichten wieder mit parakeet type.",
            ) + secondSentence
        )
        assertThat(field).isEqualTo("Heute schreibe ich meine Nachrichten wieder mit Parakeetype. Das geht gut.")
    }

    /**
     * A window trim right after the replaced phrase: the field ends "… Parakeetype schreibe",
     * the post-trim partials start inside the phrase ("type schreibe heute …"). Re-anchored on
     * the field's words, no partial aligned (the preview froze) and the final was appended
     * again ("Ich Parakeetype schreibe Type schreibe heute …").
     */
    @Test
    fun `trim after a replaced phrase keeps aligning on the model's words`() {
        val ic = FakeInputConnection()
        val injector = TextInjector(
            ic,
            editorInfo(),
            displayCleanFn = { text, isSentenceStart ->
                text.cleanForDisplay(isSentenceStart, "de", replacements = replacements)
            },
            splitsPhrase = replacements::splitsPhrase,
        )
        injector.setPartial("Ich parakeet")
        injector.setPartial("Ich parakeet type schreibe")
        injector.setPartial("Ich parakeet type schreibe heute wirklich")
        injector.resetAfterTrim()
        assertThat(ic.fieldText).isEqualTo("Ich Parakeetype schreibe ")
        injector.setPartial("Type schreibe heute wirklich alle meine")
        // The preview keeps following the speech after the trim.
        assertThat(ic.fieldText).isEqualTo("Ich Parakeetype schreibe heute wirklich alle meine")
        injector.setPartial("Type schreibe heute wirklich alle meine langen Nachrichten")
        injector.commitFinal("Type schreibe heute wirklich alle meine langen Nachrichten.")
        assertThat(ic.fieldText.trim())
            .isEqualTo("Ich Parakeetype schreibe heute wirklich alle meine langen Nachrichten.")
    }

    /** From the emulator run: the 6-word freeze fell between "parakeet" and "type". */
    @Test
    fun `freeze does not cut a replaced phrase`() = runTest {
        val field = dictate(
            listOf(
                "Um, I write all of my long messages with par-",
                "Um, I write all of my long messages with parakeet type F.",
                "Um, I write all of my long messages with parakeet type every single day.",
                "Um, I write all of my long messages with parakeet type every single day. Uh, it",
                "Um, I write all of my long messages with Parakeet Type every single day. Uh, it works really well.",
                "Um, I write all of my long messages with Parakeet Type every single day. Uh, it works really well.",
                "Um, I write all of my long messages with Parakeet Type every single day. Uh, it works really well.",
            ),
            language = "en",
        )
        assertThat(field).isEqualTo("I write all of my long messages with Parakeetype every single day. It works really well.")
    }

    @Test
    fun `German fillers are removed without a known language, um stays`() = runTest {
        val field = dictate(
            listOf(
                "Äh, ich komme",
                "Äh, ich komme ähm um acht",
                "Äh, ich komme ähm um acht Uhr nach Hause.",
                "Äh, ich komme ähm um acht Uhr nach Hause.",
                "Äh, ich komme ähm um acht Uhr nach Hause.",
            ),
            language = AUTO_LANGUAGE,
        )
        assertThat(field).isEqualTo("Ich komme um acht Uhr nach Hause.")
    }
}
