package org.schabi.parakeetype.postprocess

import java.io.File

/** Candidate models of the post-processing benchmark, by directory name. */
val PP_MODELS = listOf("qwen25-05b", "qwen25-15b", "qwen3-17b")

/**
 * Directory holding one sub-directory per model (see devtools/fetch-postprocess-models.sh):
 * `-Ppp.model.dir=…`, `PP_MODEL_DIR`, or `~/.cache/parakeetype-test-model/qwen`.
 */
fun ppModelRoot(): File {
    System.getProperty("pp.model.dir")?.takeIf { it.isNotEmpty() }?.let { return File(it) }
    System.getenv("PP_MODEL_DIR")?.takeIf { it.isNotEmpty() }?.let { return File(it) }
    return File(System.getProperty("user.home"), ".cache/parakeetype-test-model/qwen")
}

fun ppModelDir(name: String): File? =
    File(ppModelRoot(), name).takeIf { File(it, "model.onnx").isFile && File(it, "tokenizer.json").isFile }

data class CorpusCase(val lang: String, val category: String, val raw: String, val reference: String)

fun loadCorpus(): List<CorpusCase> {
    val text = object {}.javaClass.classLoader!!.getResource("postprocess/corpus.tsv")!!.readText()
    return text.lines()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .map { line ->
            val f = line.split('\t')
            require(f.size == 4) { "Bad corpus line: $line" }
            CorpusCase(f[0], f[1], f[2], f[3].replace("\\n", "\n"))
        }
}

/** Levenshtein distance over code points. */
fun editDistance(a: List<String>, b: List<String>): Int {
    val prev = IntArray(b.size + 1) { it }
    val cur = IntArray(b.size + 1)
    for (i in 1..a.size) {
        cur[0] = i
        for (j in 1..b.size) {
            cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
        }
        System.arraycopy(cur, 0, prev, 0, cur.size)
    }
    return prev[b.size]
}

private fun norm(s: String) = s.trim().replace(Regex("[ \\t]+"), " ").replace(Regex(" *\\n *"), "\n")

/** Character error rate of [hyp] against [ref] (case and punctuation sensitive). */
fun cer(hyp: String, ref: String): Double {
    val h = norm(hyp).map { it.toString() }
    val r = norm(ref).map { it.toString() }
    return editDistance(h, r).toDouble() / r.size.coerceAtLeast(1)
}

fun contentWords(s: String): Set<String> =
    Regex("[\\p{L}\\p{N}]+").findAll(s.lowercase()).map { it.value }.filter { it.length >= 3 }.toSet()

/** Content words in [out] that are in neither [raw] nor [ref]: invented or wrongly changed words. */
fun damagedWords(out: String, raw: String, ref: String): Set<String> =
    contentWords(out) - contentWords(raw) - contentWords(ref)

fun vmKb(field: String): Long =
    File("/proc/self/status").readLines().firstOrNull { it.startsWith("$field:") }
        ?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull() ?: -1
