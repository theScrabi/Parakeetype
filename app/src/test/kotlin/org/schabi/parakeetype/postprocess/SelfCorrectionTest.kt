package org.schabi.parakeetype.postprocess

import org.assertj.core.api.Assertions.assertThat
import org.junit.Test

/** Fixtures are real Qwen3 1.7B / 4B answers to Parakeet-style transcripts (Ollama runs). */
class SelfCorrectionTest {

    @Test
    fun `cue detection matches whole words and phrases only`() {
        for (t in listOf(
            "Let's meet on Tuesday, no wait, Wednesday.",
            "Send it to John, I mean Peter.",
            "Wir treffen uns am Montag, nein, am Dienstag.",
            "Ci servono due, anzi, tre sedie.",
            "Je viens à trois heures, je veux dire quatre.",
        )) assertThat(SelfCorrection.hasCue(t)).describedAs(t).isTrue()
        for (t in listOf(
            "We drove to the Nordsee and played piano.",
            "I meant what I said.",
            "Knowledge is power.",
            "Wir fahren morgen nach Hamburg.",
        )) assertThat(SelfCorrection.hasCue(t)).describedAs(t).isFalse()
    }

    @Test
    fun `resolved self-corrections are accepted`() {
        for ((input, output) in listOf(
            "Can you please buy bread, milk, honey? Oh wait, no honey, but also cherries." to "Can you please buy bread, milk, and cherries.",
            "Can you please buy bread, milk, honey? Oh wait, no honey, but also cherries." to "Can you please buy bread, milk, cherries?",
            "Kannst du bitte Brot, Milch, Honig kaufen? Oh warte, nein, kein Honig, aber Kirschen." to "Kannst du bitte Brot, Milch und Kirschen kaufen?",
            "Kannst du bitte Brot, Milch, Honig kaufen? Oh warte, nein, kein Honig, aber Kirschen." to "Kannst du bitte Brot, Milch, Kirschen kaufen?",
            "Let's meet on Tuesday, no wait, Wednesday at noon." to "Let's meet on Wednesday at noon.",
            "We need two, no, three more chairs in the kitchen." to "We need three more chairs in the kitchen.",
            "Wir treffen uns am Montag, nein, am Dienstag um zehn." to "Wir treffen uns am Dienstag um zehn.",
            "Send it to John. I mean Peter before the call." to "Send it to Peter before the call.",
            "The flight leaves at 7. Actually, make that 9 in the morning." to "The flight leaves at 9 in the morning.",
            "Ci servono due, no, tre sedie in più." to "Ci servono tre sedie in più.",
            "We should paint the kitchen green. Wait, no, blue." to "We should paint the kitchen blue.",
        )) assertThat(SelfCorrection.accept(input, output)).describedAs("$input → $output").isTrue()
    }

    @Test
    fun `wrong or damaging answers are rejected`() {
        for ((input, output) in listOf(
            // Kept the earlier version.
            "We should paint the kitchen green. Wait, no, blue." to "We should paint the kitchen green.",
            "Send it to John. I mean Peter before the call." to "Send it to John before the call.",
            "Ci servono due, no, tre sedie in più." to "Ci servono due sedie in più.",
            // Kept both versions.
            "We need two, no, three more chairs in the kitchen." to "We need two, three more chairs in the kitchen.",
            "Ci servono due, no, tre sedie in più." to "Ci servono due, tre sedie in più.",
            // Removed the later version instead of the earlier one.
            "Kannst du bitte Brot, Milch, Honig kaufen. Oh warte, nein, kein Honig, aber Kirschen." to "Kannst du bitte Brot, Milch, Honig kaufen. Aber Kirschen.",
            // No correction at all: a leading "No" or an unrelated tail dropped.
            "No, I can't come tomorrow because I have to work." to "I can't come tomorrow because I have to work.",
            "Wait for me at the entrance, I'm almost there." to "Wait for me at the entrance.",
            // Words the speaker never said, or nothing removed.
            "Let's meet on Tuesday, no wait, Wednesday at noon." to "Let's meet on Thursday at noon.",
            "Let's meet on Tuesday, no wait, Wednesday at noon." to "Let's meet on Tuesday, no wait, Wednesday at noon.",
        )) assertThat(SelfCorrection.accept(input, output)).describedAs("$input → $output").isFalse()
    }
}
