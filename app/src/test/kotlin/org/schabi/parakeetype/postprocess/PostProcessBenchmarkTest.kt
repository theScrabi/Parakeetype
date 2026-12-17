package org.schabi.parakeetype.postprocess

import org.junit.Assume
import org.junit.Test
import java.io.File
import java.util.Locale

/**
 * Benchmark of the Qwen post-processing candidates on `postprocess/corpus.tsv`.
 * Skipped without models (devtools/fetch-postprocess-models.sh).
 *
 *   ./gradlew test --tests '*PostProcessBenchmark*' -Ppp.model=qwen25-05b [-Ppp.threads=4] [-Ppp.prompt=v1|v2|v3|v4] [-Ppp.limit=10]
 *
 * Writes `app/build/reports/postprocess/<model>-<prompt>.md` (summary) and `.tsv` (every case).
 */
class PostProcessBenchmarkTest {

    private data class Row(
        val case: CorpusCase,
        val raw: String,
        val out: String,
        val fellBack: Boolean,
        val gen: LlmPostProcessor.Generation,
    ) {
        val cerRaw = cer(case.raw, case.reference)
        val cerOut = cer(out, case.reference)
        val exact = out.trim() == case.reference.trim()
        val damage = damagedWords(out, case.raw, case.reference)
        val changed = out.trim() != case.raw.trim()
    }

    @Test
    fun benchmark() {
        val models = (System.getProperty("pp.model") ?: PP_MODELS.joinToString(",")).split(',').map { it.trim() }
        val available = models.filter { ppModelDir(it) != null }
        Assume.assumeTrue("No post-processing model in ${ppModelRoot()}", available.isNotEmpty())
        val threads = System.getProperty("pp.threads")?.toInt() ?: 4
        val style = LlmPostProcessor.PromptStyle.valueOf((System.getProperty("pp.prompt") ?: "v4").uppercase())
        val limit = System.getProperty("pp.limit")?.toInt()
        val langs = System.getProperty("pp.lang")?.split(',')?.map { it.trim() }
        val corpus = loadCorpus().filter { langs == null || it.lang in langs }.let { c ->
            if (limit == null) c else c.groupBy { it.lang }.values.flatMap { it.take(limit) }
        }
        val suffix = langs?.joinToString("-", "-") ?: ""
        for (model in available) run(model, ppModelDir(model)!!, corpus, threads, style, suffix)
    }

    private fun run(model: String, dir: File, corpus: List<CorpusCase>, threads: Int, style: LlmPostProcessor.PromptStyle, suffix: String) {
        val rssBefore = vmKb("VmRSS")
        val tLoad = System.nanoTime()
        val pp = LlmPostProcessor(dir, threads)
        pp.load()
        val loadMs = (System.nanoTime() - tLoad) / 1_000_000
        val rssLoaded = vmKb("VmRSS")
        pp.process("This is a warm up sentence.", "en", style)

        val rows = ArrayList<Row>()
        pp.use {
            for ((i, c) in corpus.withIndex()) {
                val o = pp.process(c.raw, c.lang, style)
                rows += Row(c, c.raw, o.text, o.fellBack, o.generation)
                println("[$model ${i + 1}/${corpus.size}] ${c.lang}/${c.category} ${o.generation.prefillMs + o.generation.decodeMs} ms: ${o.text.replace("\n", "⏎")}")
            }
            // Latency for typical utterance lengths (≈20 and ≈60 words).
            val long20 = "so I talked to the team this morning and we agreed that the release has to move by a week because the tests are still failing"
            val long60 = (long20 + " and then marketing said they need the new screenshots before friday otherwise the store listing cannot be updated in time which means we should probably ask the designers today whether they can deliver them by thursday afternoon and also check with legal about the new privacy text")
            latency = listOf(long20, long60).map { s ->
                val g = pp.process(s, "en", style).generation
                Triple(s.split(" ").size, g, g.prefillMs + g.decodeMs)
            }
        }
        val hwm = vmKb("VmHWM")
        writeReport("$model-${style.name.lowercase()}$suffix", dir, rows, threads, loadMs, rssLoaded - rssBefore, hwm - rssBefore)
    }

    private var latency: List<Triple<Int, LlmPostProcessor.Generation, Long>> = emptyList()

    private fun writeReport(
        name: String, dir: File, rows: List<Row>, threads: Int, loadMs: Long, rssLoadKb: Long, peakKb: Long,
    ) {
        val out = File("build/reports/postprocess").apply { mkdirs() }
        fun pct(x: Double) = String.format(Locale.ROOT, "%.0f%%", x * 100)
        fun f2(x: Double) = String.format(Locale.ROOT, "%.3f", x)
        fun summary(group: List<Row>): String {
            val n = group.size
            val cerRaw = group.sumOf { it.cerRaw } / n
            val cerOut = group.sumOf { it.cerOut } / n
            val better = group.count { it.cerOut < it.cerRaw - 1e-9 }
            val worse = group.count { it.cerOut > it.cerRaw + 1e-9 }
            val ms = group.map { it.gen.prefillMs + it.gen.decodeMs }.sorted()
            return "| $n | ${pct(group.count { it.exact }.toDouble() / n)} | ${f2(cerRaw)} → ${f2(cerOut)} | $better / $worse | " +
                "${pct(group.count { it.damage.isNotEmpty() }.toDouble() / n)} | ${group.count { it.fellBack }} | " +
                "${ms[n / 2]} | ${ms[(n * 9) / 10]} |"
        }
        val cols = listOf("n", "exact", "CER raw → out", "better / worse", "damaged", "fallback", "p50 ms", "p90 ms")
        fun header(first: String? = null): String {
            val c = listOfNotNull(first) + cols
            return c.joinToString(" | ", "| ", " |") + "\n" + c.joinToString("|", "|", "|") { "---" }
        }
        val md = buildString {
            appendLine("# $name")
            appendLine()
            val decodeTps = rows.sumOf { it.gen.newTokens }.toDouble() / rows.sumOf { it.gen.decodeMs }.coerceAtLeast(1) * 1000
            val prefillTps = rows.sumOf { it.gen.promptTokens }.toDouble() / rows.sumOf { it.gen.prefillMs }.coerceAtLeast(1) * 1000
            appendLine("- model file: ${File(dir, "model.onnx").length() / 1_000_000} MB, threads: $threads, load: $loadMs ms")
            appendLine("- RSS after load: +${rssLoadKb / 1024} MB, peak during run: +${peakKb / 1024} MB")
            appendLine("- prefill: ${String.format(Locale.ROOT, "%.0f", prefillTps)} tok/s, decode: ${String.format(Locale.ROOT, "%.1f", decodeTps)} tok/s")
            for ((words, g, ms) in latency) {
                appendLine("- ~$words-word utterance: $ms ms total (prefill ${g.prefillMs} ms for ${g.promptTokens} tok, decode ${g.decodeMs} ms for ${g.newTokens} tok)")
            }
            appendLine()
            appendLine("## Overall"); appendLine(header()); appendLine(summary(rows)); appendLine()
            appendLine("## By language"); appendLine(header("lang"))
            for ((lang, g) in rows.groupBy { it.case.lang }) appendLine("| $lang ${summary(g)}")
            appendLine()
            appendLine("## By category"); appendLine(header("category"))
            for ((cat, g) in rows.groupBy { it.case.category }) appendLine("| $cat ${summary(g)}")
        }
        File(out, "$name.md").writeText(md)
        File(out, "$name.tsv").writeText(buildString {
            appendLine("lang\tcategory\tcer_raw\tcer_out\texact\tfallback\tms\tdamage\traw\tout\treference")
            for (r in rows) appendLine(
                listOf(
                    r.case.lang, r.case.category, f2(r.cerRaw), f2(r.cerOut), r.exact, r.fellBack,
                    r.gen.prefillMs + r.gen.decodeMs, r.damage.joinToString(","),
                    r.raw, r.out.replace("\n", "\\n"), r.case.reference.replace("\n", "\\n"),
                ).joinToString("\t")
            )
        })
        println(md)
    }
}
