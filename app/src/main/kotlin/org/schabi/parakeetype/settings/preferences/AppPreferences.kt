package org.schabi.parakeetype.settings.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import org.schabi.parakeetype.inference.TextReplacement
import org.schabi.parakeetype.inference.TextReplacements
import org.schabi.parakeetype.settings.model.ModelId
import org.schabi.parakeetype.settings.model.ModelRegistry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONException
import org.json.JSONObject

// Single DataStore instance per process - the delegate ensures this.
private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "parakeetype_prefs")

/**
 * Thin wrapper around [DataStore<Preferences>] that exposes typed [Flow]s and suspend setters
 * for every user-configurable preference.
 *
 * Instantiate with application context to avoid memory leaks.
 */
class AppPreferences(private val context: Context) {

    private val keyTriggerMode = stringPreferencesKey("trigger_mode")

    /** `"HOLD"` or `"TAP_TOGGLE"`. Defaults to `"HOLD"`. */
    val triggerMode: Flow<String> = context.dataStore.data.map { prefs ->
        prefs[keyTriggerMode] ?: "HOLD"
    }

    suspend fun setTriggerMode(mode: String) {
        context.dataStore.edit { prefs -> prefs[keyTriggerMode] = mode }
    }

    private val keyInstantMode = booleanPreferencesKey("instant_mode")

    /**
     * When `true`, the keyboard starts listening as soon as the user switches to it (e.g. with
     * another keyboard's microphone key), and switches back to the previous keyboard once the
     * user stops speaking and the text is typed. Opt-in; defaults to `false`.
     */
    val instantMode: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[keyInstantMode] ?: false
    }

    suspend fun setInstantMode(enabled: Boolean) {
        context.dataStore.edit { prefs -> prefs[keyInstantMode] = enabled }
    }

    private val keyDeleteButtonMode = stringPreferencesKey("delete_button_mode")

    /**
     * What the keyboard's delete (trash) button does:
     *   `"DELETE_ALL"` (default) — clears the entire editor field.
     *   `"DELETE_LAST_SENTENCE"` — removes only the last sentence before the cursor,
     *   so a long document is never wiped by a single tap.
     */
    val deleteButtonMode: Flow<String> = context.dataStore.data.map { prefs ->
        prefs[keyDeleteButtonMode] ?: "DELETE_ALL"
    }

    suspend fun setDeleteButtonMode(mode: String) {
        context.dataStore.edit { prefs -> prefs[keyDeleteButtonMode] = mode }
    }

    private val keyKeyboardPositionPortrait = stringPreferencesKey("keyboard_position_portrait")

    /**
     * Horizontal position of the keyboard UI in portrait: `"CENTER"` (default, full width),
     * `"LEFT"` or `"RIGHT"` (docked to that edge at a phone-like width — for tablets and
     * one-handed use).
     */
    val keyboardPositionPortrait: Flow<String> = context.dataStore.data.map { prefs ->
        prefs[keyKeyboardPositionPortrait] ?: "CENTER"
    }

    suspend fun setKeyboardPositionPortrait(position: String) {
        context.dataStore.edit { prefs -> prefs[keyKeyboardPositionPortrait] = position }
    }

    private val keyKeyboardPositionLandscape = stringPreferencesKey("keyboard_position_landscape")

    /**
     * Edge the keyboard UI is docked to in landscape: `"RIGHT"` (default) or `"LEFT"`
     * (left-handed use). In landscape the UI is always docked so it stays within thumb reach.
     */
    val keyboardPositionLandscape: Flow<String> = context.dataStore.data.map { prefs ->
        prefs[keyKeyboardPositionLandscape] ?: "RIGHT"
    }

    suspend fun setKeyboardPositionLandscape(position: String) {
        context.dataStore.edit { prefs -> prefs[keyKeyboardPositionLandscape] = position }
    }

    private val keyLeftHandedMode = booleanPreferencesKey("left_handed_mode")

    /**
     * When `true`, the keyboard's button row is mirrored for left-handed use: Enter sits on
     * the left edge and the talk button locks with a drag to the right. Opt-in; defaults to
     * `false`.
     */
    val leftHandedMode: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[keyLeftHandedMode] ?: false
    }

    suspend fun setLeftHandedMode(enabled: Boolean) {
        context.dataStore.edit { prefs -> prefs[keyLeftHandedMode] = enabled }
    }

    private val keyRawMicCapture = booleanPreferencesKey("raw_mic_capture")

    /**
     * When `true`, [org.schabi.parakeetype.audio.AudioCaptureManager] captures from
     * [android.media.MediaRecorder.AudioSource.UNPROCESSED] instead of
     * [android.media.MediaRecorder.AudioSource.DEFAULT], bypassing the platform's
     * voice processing (AEC / NS / AGC).
     *
     * Required for the speakerphone use case: with the default (voice-processed)
     * source, audio played from the device's own speaker is cancelled out of the
     * mic stream by AEC, so e.g. a voicemail playing on speaker transcribes as
     * silence. Off by default to keep the standard capture behaviour.
     */
    val rawMicCapture: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[keyRawMicCapture] ?: false
    }

    suspend fun setRawMicCapture(enabled: Boolean) {
        context.dataStore.edit { prefs -> prefs[keyRawMicCapture] = enabled }
    }

    private val keyVadEnabled = booleanPreferencesKey("vad_enabled")

    /** Whether VAD (voice activity detection) is active. Defaults to `true`. */
    val vadSensitivity: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[keyVadEnabled] ?: true
    }

    suspend fun setVadSensitivity(enabled: Boolean) {
        context.dataStore.edit { prefs -> prefs[keyVadEnabled] = enabled }
    }

    private val keySelectedModelId = stringPreferencesKey("selected_model_id")

    /**
     * The [ModelId] of the model that [InferenceService] should load.
     * Defaults to [ModelId.DEFAULT] when no preference has been saved.
     */
    val selectedModelId: Flow<ModelId> = context.dataStore.data.map { prefs ->
        val stored = prefs[keySelectedModelId]
        // A post-processing model is never the speech model (e.g. from an edited settings file).
        stored?.let { runCatching { ModelId.valueOf(it) }.getOrNull() }
            ?.takeIf { id -> ModelRegistry.postProcessing.none { it.id == id } }
            ?: ModelId.DEFAULT
    }

    suspend fun setSelectedModelId(modelId: ModelId) {
        context.dataStore.edit { prefs -> prefs[keySelectedModelId] = modelId.name }
    }

    private val keyPostprocessingEnabled = booleanPreferencesKey("postprocessing_enabled")

    /**
     * When `true` (default) the transcript post-processing pipeline is active:
     * filler words are removed, stutters collapsed, repeated phrases deduplicated,
     * and sentence capitalisation enforced.
     *
     * Set to `false` to receive the raw model output unchanged - useful for debugging
     * whether cleaning is responsible for dropped or altered words.
     */
    val postprocessingEnabled: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[keyPostprocessingEnabled] ?: true
    }

    suspend fun setPostprocessingEnabled(enabled: Boolean) {
        context.dataStore.edit { prefs -> prefs[keyPostprocessingEnabled] = enabled }
    }

    private val keyShowPipelineDiagnostics = booleanPreferencesKey("show_pipeline_diagnostics")

    /**
     * When `true`, the keyboard UI displays a live [PipelineDiagnostics] summary badge.
     * Defaults to `false` - hidden by default to keep the UI clean.
     */
    val showPipelineDiagnostics: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[keyShowPipelineDiagnostics] ?: false
    }

    suspend fun setShowPipelineDiagnostics(enabled: Boolean) {
        context.dataStore.edit { prefs -> prefs[keyShowPipelineDiagnostics] = enabled }
    }

    private val keyForcedLanguage = stringPreferencesKey("forced_language")

    /**
     * BCP-47 language tag to force on the active speech engine, or `null` for automatic detection.
     *
     * Supported values for Parakeet TDT 0.6B-v3:
     *   `null` (auto), `"en"`, `"de"`, `"fr"`, `"es"`, `"it"`, `"pt"`, `"nl"`, `"pl"`,
     *   `"zh"`, `"ja"`, `"ko"`.
     *
     * When non-null, `InferenceService` passes this tag to `SpeechEngine.setLanguage()` after
     * loading the engine.  The language is also used by the post-processing pipeline
     * (filler-word removal, number normalisation) to select the correct locale rules.
     *
     * Defaults to `null` (auto-detect) so existing installs are unaffected.
     */
    val forcedLanguage: Flow<String?> = context.dataStore.data.map { prefs ->
        prefs[keyForcedLanguage]   // null when key absent → auto-detect
    }

    suspend fun setForcedLanguage(tag: String?) {
        context.dataStore.edit { prefs ->
            if (tag == null) prefs.remove(keyForcedLanguage)
            else prefs[keyForcedLanguage] = tag
        }
    }

    private val keyFormatNumbersAsDigits = booleanPreferencesKey("format_numbers_as_digits")

    /**
     * When `true` (default), the post-processing pipeline converts number-word sequences
     * such as "twelve", "two thousand and twenty five", or "zwölf" into their digit
     * equivalents ("12", "2025", "12").
     *
     * Set to `false` to keep number words as spoken — useful when the user dictates
     * text where the written form of numbers is preferred (e.g. legal or literary writing).
     */
    val formatNumbersAsDigits: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[keyFormatNumbersAsDigits] ?: true
    }

    suspend fun setFormatNumbersAsDigits(enabled: Boolean) {
        context.dataStore.edit { prefs -> prefs[keyFormatNumbersAsDigits] = enabled }
    }

    private val keyKeepModelLoaded = booleanPreferencesKey("keep_model_loaded")

    /**
     * When `true`, [org.schabi.parakeetype.inference.InferenceService] runs as a *started*
     * foreground service (persistent notification) so the ~700 MB speech model stays in
     * RAM while the user switches to another keyboard. Without it the service is only
     * bound by the IME and is destroyed — model unloaded — as soon as another IME is
     * picked. Opt-out; defaults to `true`.
     */
    val keepModelLoaded: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[keyKeepModelLoaded] ?: true
    }

    suspend fun setKeepModelLoaded(enabled: Boolean) {
        context.dataStore.edit { prefs -> prefs[keyKeepModelLoaded] = enabled }
    }

    private val keyLoadModelOnStartup = booleanPreferencesKey("load_model_on_startup")

    /**
     * When `true` (and [keepModelLoaded] is on), [org.schabi.parakeetype.inference.ModelAutostartReceiver]
     * starts the keep-loaded service — and so loads the model — after the device booted, after
     * an app update and after a backup / restore killed the process, instead of waiting for
     * the keyboard or the app to be opened. Opt-out; defaults to `true`.
     */
    val loadModelOnStartup: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[keyLoadModelOnStartup] ?: true
    }

    suspend fun setLoadModelOnStartup(enabled: Boolean) {
        context.dataStore.edit { prefs -> prefs[keyLoadModelOnStartup] = enabled }
    }

    private val keyLlmPostprocessEnabled = booleanPreferencesKey("llm_postprocess_enabled")

    /**
     * When `true`, a small language model ([ModelRegistry.postProcessing]) rewrites finished
     * transcripts for the apps in [llmPostprocessApps]: punctuation, capitalisation, grammar
     * and numbers. Unrelated to the rule-based [postprocessingEnabled]. Opt-in; defaults to `false`.
     */
    val llmPostprocessEnabled: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[keyLlmPostprocessEnabled] ?: false
    }

    suspend fun setLlmPostprocessEnabled(enabled: Boolean) {
        context.dataStore.edit { prefs -> prefs[keyLlmPostprocessEnabled] = enabled }
    }

    private val keyLlmPostprocessModel = stringPreferencesKey("llm_postprocess_model")

    /**
     * The [ModelId] name of the post-processing model the user picked, or `null` for the
     * automatic choice (the best installed model that suits the device's RAM, see
     * [org.schabi.parakeetype.postprocess.PostProcessModels.resolve]).
     */
    val llmPostprocessModel: Flow<String?> = context.dataStore.data.map { prefs ->
        prefs[keyLlmPostprocessModel]
    }

    suspend fun setLlmPostprocessModel(modelId: ModelId) {
        context.dataStore.edit { prefs -> prefs[keyLlmPostprocessModel] = modelId.name }
    }

    private val keyLlmPostprocessApps = stringPreferencesKey("llm_postprocess_apps")

    /**
     * Package names of the apps whose dictation is post-processed (the focused editor's app for
     * the keyboard, the calling app for the speech recognizer). Empty by default: post-processing
     * applies to no app until the user picks some.
     */
    val llmPostprocessApps: Flow<Set<String>> = context.dataStore.data.map { prefs ->
        prefs[keyLlmPostprocessApps]?.split('\n')?.filter { it.isNotBlank() }?.toSet() ?: emptySet()
    }

    /** Adds ([enabled]) or removes [packageName] from [llmPostprocessApps], in one atomic edit. */
    suspend fun setLlmPostprocessApp(packageName: String, enabled: Boolean) {
        context.dataStore.edit { prefs ->
            val current = prefs[keyLlmPostprocessApps]?.split('\n')?.filter { it.isNotBlank() }?.toSet() ?: emptySet()
            val apps = if (enabled) current + packageName else current - packageName
            if (apps.isEmpty()) prefs.remove(keyLlmPostprocessApps)
            else prefs[keyLlmPostprocessApps] = apps.sorted().joinToString("\n")
        }
    }

    private val keyKeepLlmPostprocessLoaded = booleanPreferencesKey("keep_llm_postprocess_loaded")

    /**
     * When `true`, the post-processing model stays in RAM between dictations (unloaded only on
     * critical memory pressure), like [keepModelLoaded] for the speech model. When `false` it is
     * unloaded about a minute after its last use. Opt-out; defaults to `true`.
     */
    val keepLlmPostprocessLoaded: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[keyKeepLlmPostprocessLoaded] ?: true
    }

    suspend fun setKeepLlmPostprocessLoaded(enabled: Boolean) {
        context.dataStore.edit { prefs -> prefs[keyKeepLlmPostprocessLoaded] = enabled }
    }

    private val keyPreferredMicId = intPreferencesKey("preferred_mic_id")

    /**
     * The [android.media.AudioDeviceInfo.id] the microphone calibration selected as the
     * highest-fidelity input, or `0` when no calibration has been run (use the system
     * default). [org.schabi.parakeetype.audio.AudioCaptureManager] applies it via
     * `AudioRecord.setPreferredDevice`.
     */
    val preferredMicId: Flow<Int> = context.dataStore.data.map { prefs ->
        prefs[keyPreferredMicId] ?: 0
    }

    suspend fun setPreferredMicId(id: Int) {
        context.dataStore.edit { prefs -> prefs[keyPreferredMicId] = id }
    }

    private val keyTextReplacements = stringPreferencesKey("text_replacements")

    /**
     * The user's lookup table of word / phrase replacements, in the order they were added
     * (stored with [TextReplacements.encode]). Applied by the post-processing pipeline;
     * empty by default. Part of the DataStore, so it is backed up with the other settings.
     */
    val textReplacements: Flow<List<TextReplacement>> = context.dataStore.data.map { prefs ->
        prefs[keyTextReplacements]?.let { TextReplacements.decode(it) } ?: emptyList()
    }

    /** Replaces the stored table with [transform] applied to it, in one atomic edit. */
    suspend fun updateTextReplacements(transform: (List<TextReplacement>) -> List<TextReplacement>) {
        context.dataStore.edit { prefs ->
            val current = prefs[keyTextReplacements]?.let { TextReplacements.decode(it) } ?: emptyList()
            val rules = transform(current)
            if (rules.isEmpty()) prefs.remove(keyTextReplacements)
            else prefs[keyTextReplacements] = TextReplacements.encode(rules)
        }
    }

    /**
     * All settings in [exportedBooleans] and [exportedStrings] as a JSON object for the
     * settings export: `{"parakeetype_settings": 1, "settings": {"key": value, ...}}`.
     * Settings left at their default aren't stored and so aren't written.
     */
    suspend fun exportSettings(): String {
        val prefs = context.dataStore.data.first()
        val settings = JSONObject()
        for (key in exportedBooleans + exportedStrings) {
            prefs[key]?.let { settings.put(key.name, it) }
        }
        return JSONObject()
            .put(SETTINGS_MARKER, SETTINGS_VERSION)
            .put(SETTINGS_KEY, settings)
            .toString(2)
    }

    /**
     * Restores a JSON text written by [exportSettings]: every exported setting takes the
     * file's value, or its default when the file doesn't contain it or has a value of the
     * wrong type. Returns `false` (and changes nothing) when [text] is not a settings export.
     */
    suspend fun importSettings(text: String): Boolean {
        val settings = try {
            val root = JSONObject(text)
            if (!root.has(SETTINGS_MARKER)) return false
            root.getJSONObject(SETTINGS_KEY)
        } catch (e: JSONException) {
            return false
        }
        context.dataStore.edit { prefs ->
            for (key in exportedBooleans) {
                val value = settings.opt(key.name) as? Boolean
                if (value == null) prefs.remove(key) else prefs[key] = value
            }
            for (key in exportedStrings) {
                val value = settings.opt(key.name) as? String
                if (value == null) prefs.remove(key) else prefs[key] = value
            }
        }
        return true
    }

    /**
     * The settings [exportSettings] writes: all but [preferredMicId], which names a
     * microphone of this device. Add new settings here.
     */
    private val exportedBooleans = listOf(
        keyInstantMode, keyLeftHandedMode, keyRawMicCapture, keyVadEnabled,
        keyPostprocessingEnabled, keyShowPipelineDiagnostics, keyFormatNumbersAsDigits,
        keyKeepModelLoaded, keyLlmPostprocessEnabled, keyKeepLlmPostprocessLoaded,
    )
    private val exportedStrings = listOf(
        keyTriggerMode, keyDeleteButtonMode, keyKeyboardPositionPortrait,
        keyKeyboardPositionLandscape, keySelectedModelId, keyForcedLanguage,
        keyTextReplacements, keyLlmPostprocessModel, keyLlmPostprocessApps,
    )

    private companion object {
        const val SETTINGS_MARKER = "parakeetype_settings"
        const val SETTINGS_VERSION = 1
        const val SETTINGS_KEY = "settings"
    }

}
