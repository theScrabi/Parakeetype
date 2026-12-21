package org.schabi.parakeetype

import android.text.InputType
import android.util.Log
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.schabi.parakeetype.audio.AudioChunk
import org.schabi.parakeetype.ime.TextInjector
import org.schabi.parakeetype.inference.AUTO_LANGUAGE
import org.schabi.parakeetype.inference.CohereEngine
import org.schabi.parakeetype.inference.InferenceRepository
import org.schabi.parakeetype.inference.TextReplacement
import org.schabi.parakeetype.inference.TextReplacements
import org.schabi.parakeetype.inference.TranscriptResult
import org.schabi.parakeetype.inference.cleanForDisplay
import org.schabi.parakeetype.settings.model.ModelId
import org.schabi.parakeetype.settings.model.ModelRegistry
import org.schabi.parakeetype.settings.model.ModelStorageManager
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val TAG = "CohereKeyboardDeviceTest"

/** 32 ms of 16 kHz audio, the size of the chunks the microphone capture delivers. */
private const val CHUNK_SAMPLES = 512

/**
 * Manual on-device check of Cohere through the keyboard's text path: every clip in
 * `<filesDir>/testaudio/` (raw 16 kHz mono 16-bit little-endian PCM, pushed with `run-as`)
 * runs through [InferenceRepository] into a [TextInjector] wired like the keyboard's (no
 * replacements in the repository, [cleanForDisplay] with the replacements and no known
 * language, freezes that keep replaced phrases whole). Logs every preview and the final field under [TAG]. Skipped when the model
 * or the clips are not installed.
 */
@RunWith(AndroidJUnit4::class)
class CohereKeyboardDeviceTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private val replacements = TextReplacements(listOf(TextReplacement("parakeet type", "Parakeetype")))

    @Test
    fun cohereKeyboard() {
        val info = ModelRegistry[ModelId.COHERE_NANO]
        assumeTrue("Cohere not installed", ModelStorageManager.isModelReady(context, info))
        val clips = File(context.filesDir, "testaudio").listFiles { f -> f.extension == "pcm" }?.sorted().orEmpty()
        assumeTrue("no clips in testaudio/", clips.isNotEmpty())

        val engine = CohereEngine(context.applicationInfo.nativeLibraryDir)
        engine.load(ModelStorageManager.getModelDir(context, ModelId.COHERE_NANO))
        try {
            for (clip in clips) {
                val samples = readPcm(clip)
                val connection = BaseInputConnection(View(context), true)
                val editorInfo = EditorInfo().apply {
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                }
                val injector = TextInjector(
                    connection,
                    editorInfo,
                    displayCleanFn = { text, isSentenceStart ->
                        text.cleanForDisplay(isSentenceStart, AUTO_LANGUAGE, replacements = replacements)
                    },
                    splitsPhrase = replacements::splitsPhrase,
                )
                val audio = flow {
                    var start = 0
                    while (start < samples.size) {
                        val end = minOf(start + CHUNK_SAMPLES, samples.size)
                        emit(AudioChunk(samples.copyOfRange(start, end), timestampMs = start / 16L))
                        start = end
                    }
                }
                Log.i(TAG, "── ${clip.nameWithoutExtension} (${samples.size / 16} ms audio)")
                runBlocking {
                    InferenceRepository(engine).transcribe(audio).collect { result ->
                        when (result) {
                            is TranscriptResult.Partial -> injector.setPartial(result.text)
                            is TranscriptResult.Final -> injector.commitFinal(result.text)
                            is TranscriptResult.WindowTrimmed -> injector.resetAfterTrim(result.stableWords)
                            else -> {}
                        }
                        val label = when (result) {
                            is TranscriptResult.Partial -> "partial \"${result.text}\""
                            is TranscriptResult.Final -> "final   \"${result.text}\""
                            else -> result::class.simpleName
                        }
                        Log.i(TAG, "  $label")
                        Log.i(TAG, "    field: ${connection.editable}")
                    }
                }
                Log.i(TAG, "  RESULT: ${connection.editable}")
            }
        } finally {
            engine.close()
        }
    }

    private fun readPcm(file: File): ShortArray {
        val bytes = file.readBytes()
        val samples = ShortArray(bytes.size / 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
        return samples
    }
}
