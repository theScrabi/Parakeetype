package org.schabi.parakeetype.postprocess

import org.assertj.core.api.Assertions.assertThat
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * The prompt-prefix cache must not change the output, only skip work. Compares greedy outputs
 * with and without the cache on corpus cases (skipped without the model, see
 * `devtools/fetch-postprocess-models.sh`; `-Dpp.model=…`, default qwen25-05b).
 */
class PrefixCacheTest {

    @Test
    fun `cached prefix gives the same output with a much shorter prefill`() {
        val name = System.getProperty("pp.model") ?: "qwen25-05b"
        val dir = ppModelDir(name)
        assumeTrue("model $name not found", dir != null)
        val cases = loadCorpus().groupBy { it.lang }.values.flatMap { it.take(3) }
        val threads = System.getProperty("pp.threads")?.toInt() ?: 4

        // One model at a time: two loaded copies of the 1.7B need ~8 GB.
        val plainRuns = LlmPostProcessor(dir!!, threads, usePrefixCache = false).run {
            load()
            try { cases.map { process(it.raw, it.lang) } } finally { close() }
        }
        val cachedRuns = LlmPostProcessor(dir, threads, usePrefixCache = true).run {
            load()
            try {
                // Warm the cache for every language first, like the app does when the keyboard opens.
                cases.map { it.lang }.distinct().forEach { warmPrefix(it) }
                cases.map { process(it.raw, it.lang) }
            } finally { close() }
        }
        var same = 0
        for ((i, c) in cases.withIndex()) {
            val a = plainRuns[i]
            val b = cachedRuns[i]
            assertThat(b.generation.cachedTokens).isGreaterThan(0)
            if (a.text == b.text) same++
            else println("DIFF [${c.lang}] ${c.raw}\n  plain:  ${a.text}\n  cached: ${b.text}")
            println(
                "[${c.lang}] prompt ${a.generation.promptTokens} tok: prefill ${a.generation.prefillMs} -> " +
                    "${b.generation.prefillMs} ms (${b.generation.cachedTokens} cached), decode ${b.generation.decodeMs} ms"
            )
        }
        val plainPrefill = plainRuns.sumOf { it.generation.prefillMs }
        val cachedPrefill = cachedRuns.sumOf { it.generation.prefillMs }
        println("$name: ${cases.size} cases, identical $same, prefill total $plainPrefill -> $cachedPrefill ms")
        // Chunked vs one-shot attention can differ in the last float bits; allow a rare flip.
        assertThat(same).isGreaterThanOrEqualTo(cases.size - 1)
        assertThat(cachedPrefill).isLessThan(plainPrefill / 2)
    }
}
