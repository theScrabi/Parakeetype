package org.schabi.parakeetype

import android.os.Debug
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.schabi.parakeetype.inference.ParakeetEngine
import org.schabi.parakeetype.postprocess.LlmPostProcessor
import org.schabi.parakeetype.settings.model.ModelId
import org.schabi.parakeetype.settings.model.ModelRegistry
import org.schabi.parakeetype.settings.model.ModelStorageManager
import java.io.File

private const val TAG = "PostProcessBench"

/**
 * On-device post-processing benchmark (llama.cpp, GGUF): memory (PSS) of Parakeet + the
 * model loaded together, the answers on the corpus' self-correction cases and the latency.
 * Models (`<model>/model.gguf`) and corpus.tsv are pushed with devtools/push_postprocess_model.sh
 * into files/pp-models/. Run with `am instrument`
 * (connectedAndroidTest uninstalls the app and loses the pushed models):
 *
 *   adb shell am instrument -w -e class org.schabi.parakeetype.PostProcessDeviceBenchmark \
 *       -e pp.model qwen3-17b [-e pp.threads 4] [-e pp.limit 30] [-e pp.category selfcorr2,noop2] \
 *       org.schabi.parakeetype.test/androidx.test.runner.AndroidJUnitRunner
 *
 * Results go to logcat (tag PostProcessBench) and files/pp-models/<model>-device.md.
 */
@RunWith(AndroidJUnit4::class)
class PostProcessDeviceBenchmark {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val args = InstrumentationRegistry.getArguments()

    private fun pssMb(): Long {
        val mi = Debug.MemoryInfo()
        Debug.getMemoryInfo(mi)
        return mi.totalPss / 1024L
    }

    @Test
    fun benchmark() {
        val model = args.getString("pp.model") ?: "qwen3-17b"
        val threads = args.getString("pp.threads")?.toInt() ?: 4
        val limit = args.getString("pp.limit")?.toInt() ?: 30
        val categories = (args.getString("pp.category") ?: "selfcorr2,noop2").split(',')
        val root = File(context.filesDir, "pp-models")
        val dir = File(root, model)
        assumeTrue("$model not pushed", File(dir, LlmPostProcessor.MODEL_FILE).isFile)

        val report = StringBuilder()
        fun log(s: String) {
            Log.i(TAG, s); report.appendLine(s)
        }

        log("# $model on ${android.os.Build.MODEL} (${android.os.Build.SUPPORTED_ABIS.first()}), threads $threads")
        log("- PSS baseline: ${pssMb()} MB")

        val parakeetInfo = ModelRegistry[ModelId.PARAKEET_ULTRA]
        val parakeet = if (ModelStorageManager.isModelReady(context, parakeetInfo)) {
            ParakeetEngine().also {
                val t = System.currentTimeMillis()
                it.load(ModelStorageManager.getModelDir(context, ModelId.PARAKEET_ULTRA))
                log("- Parakeet loaded in ${System.currentTimeMillis() - t} ms, PSS: ${pssMb()} MB")
            }
        } else {
            log("- Parakeet not installed, measuring the LLM alone"); null
        }

        val t = System.currentTimeMillis()
        val pp = LlmPostProcessor(dir, context.applicationInfo.nativeLibraryDir, threads)
        pp.load()
        log("- $model loaded in ${System.currentTimeMillis() - t} ms, PSS: ${pssMb()} MB")

        val corpus = File(root, "corpus.tsv").readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { it.split('\t') }
            .filter { it[1] in categories }
            .groupBy { it[0] }.values.flatMap { it.take(limit) }

        pp.process("This is a warm up sentence.")
        var resolved = 0; var kept = 0; var rejected = 0
        var peak = 0L
        var prefillTok = 0L; var prefillMs = 0L; var decodeTok = 0L; var decodeMs = 0L
        val totals = ArrayList<Long>()
        for ((lang, cat, raw, reference) in corpus) {
            val o = pp.process(raw)
            val g = o.generation
            prefillTok += g.promptTokens; prefillMs += g.prefillMs
            decodeTok += g.newTokens; decodeMs += g.decodeMs
            totals += g.prefillMs + g.decodeMs
            peak = maxOf(peak, pssMb())
            if (o.fellBack) rejected++ else if (o.text == raw) kept++
            if (o.text.trim() == reference.trim() && o.text != raw) resolved++
            log("- $lang/$cat ${g.prefillMs}+${g.decodeMs} ms: ${o.text}" + if (o.fellBack) "  [rejected: ${g.text.trim()}]" else "")
        }
        val long = "so I talked to the team this morning and we agreed that the release has to move by a week because the tests are still failing"
        val g = pp.process(long).generation
        totals.sort()
        log("- resolved exactly as the reference: $resolved, unchanged: $kept, rejected by the guard: $rejected (of ${corpus.size})")
        log("- peak PSS during run: $peak MB")
        log("- prefill ${prefillTok * 1000 / prefillMs.coerceAtLeast(1)} tok/s, decode ${"%.1f".format(decodeTok * 1000.0 / decodeMs.coerceAtLeast(1))} tok/s")
        log("- ${corpus.size} cases: p50 ${totals[totals.size / 2]} ms, p90 ${totals[totals.size * 9 / 10]} ms")
        log("- ~26-word utterance: ${g.prefillMs + g.decodeMs} ms (prefill ${g.prefillMs} ms / ${g.promptTokens} tok, decode ${g.decodeMs} ms / ${g.newTokens} tok)")

        pp.close()
        parakeet?.close()
        File(root, "$model-device.md").writeText(report.toString())
    }
}
