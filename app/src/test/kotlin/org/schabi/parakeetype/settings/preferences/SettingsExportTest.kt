package org.schabi.parakeetype.settings.preferences

import android.app.Application
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.schabi.parakeetype.inference.TextReplacement

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsExportTest {

    private val prefs = AppPreferences(RuntimeEnvironment.getApplication())

    @Test
    fun `import restores the exported settings and resets the others`() = runBlocking<Unit> {
        val rules = listOf(TextReplacement("parakeet type", "Parakeetype"), TextReplacement("Komma", ","))
        prefs.setInstantMode(true)
        prefs.setTriggerMode("TAP_TOGGLE")
        prefs.updateTextReplacements { rules }
        prefs.setPreferredMicId(7)
        val exported = prefs.exportSettings()
        val settings = JSONObject(exported).getJSONObject("settings")
        assertThat(settings.getBoolean("instant_mode")).isTrue()
        assertThat(settings.getJSONObject("text_replacements").getString("Komma")).isEqualTo(",")

        prefs.setInstantMode(false)
        prefs.setTriggerMode("HOLD")
        prefs.setVadSensitivity(false)
        prefs.updateTextReplacements { emptyList() }
        prefs.setPreferredMicId(9)

        assertThat(prefs.importSettings(exported)).isTrue()
        assertThat(prefs.instantMode.first()).isTrue()
        assertThat(prefs.triggerMode.first()).isEqualTo("TAP_TOGGLE")
        assertThat(prefs.textReplacements.first()).isEqualTo(rules)
        // Not in the file: back to its default.
        assertThat(prefs.vadSensitivity.first()).isTrue()
        // Device-specific: neither exported nor overwritten.
        assertThat(exported).doesNotContain("preferred_mic_id")
        assertThat(prefs.preferredMicId.first()).isEqualTo(9)
    }

    @Test
    fun `a file that is not a settings export changes nothing`() = runBlocking<Unit> {
        prefs.setInstantMode(true)

        assertThat(prefs.importSettings("instant_mode=false\n")).isFalse()
        assertThat(prefs.importSettings("""{"settings": {"instant_mode": false}}""")).isFalse()
        assertThat(prefs.instantMode.first()).isTrue()
    }

    @Test
    fun `a value of the wrong type resets the setting to its default`() = runBlocking<Unit> {
        prefs.setInstantMode(true)

        assertThat(prefs.importSettings("""{"parakeetype_settings": 1, "settings": {"instant_mode": "yes"}}""")).isTrue()
        assertThat(prefs.instantMode.first()).isFalse()
    }
}
