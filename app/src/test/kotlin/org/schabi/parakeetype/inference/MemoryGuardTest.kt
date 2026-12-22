package org.schabi.parakeetype.inference

import org.junit.Assert.assertEquals
import org.junit.Test
import org.schabi.parakeetype.inference.MemoryGuard.Decision

class MemoryGuardTest {

    private fun decide(
        lowMemory: Boolean = true,
        engineLoaded: Boolean = true,
        sessionActive: Boolean = false,
        keyboardVisible: Boolean = false,
    ) = MemoryGuard.decide(lowMemory, engineLoaded, sessionActive, keyboardVisible)

    @Test
    fun `sheds a loaded idle model when the system is low on memory`() {
        assertEquals(Decision.Shed, decide())
    }

    @Test
    fun `keeps the model while memory is fine`() {
        assertEquals(Decision.Keep, decide(lowMemory = false))
    }

    @Test
    fun `never sheds during a transcription`() {
        assertEquals(Decision.Keep, decide(sessionActive = true))
    }

    @Test
    fun `never sheds while the keyboard is visible`() {
        assertEquals(Decision.Keep, decide(keyboardVisible = true))
    }

    @Test
    fun `nothing to shed without a loaded model`() {
        assertEquals(Decision.Keep, decide(engineLoaded = false))
    }
}
