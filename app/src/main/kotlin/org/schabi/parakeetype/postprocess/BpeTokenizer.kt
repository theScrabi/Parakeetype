package org.schabi.parakeetype.postprocess

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.Normalizer

/**
 * Byte-level BPE tokenizer read from a model's Hugging Face `tokenizer.json` (NFC
 * normaliser, GPT-2 byte map). The pre-tokenizer regex is the one of the Qwen 2.5 / Qwen 3
 * family (Llama 3 uses the same); a model with a different split needs it configurable.
 *
 * Special tokens (`<|im_start|>`, `<|im_end|>`, `<think>`, …) are recognised verbatim in
 * [encode] input, so a ChatML prompt can be encoded as one string.
 */
class BpeTokenizer private constructor(
    private val vocab: Map<String, Int>,
    private val idToToken: Array<String?>,
    private val mergeRanks: Map<String, Int>,
    private val special: Map<String, Int>,
) {
    private val specialPattern: Regex? = special.keys
        .sortedByDescending { it.length }
        .takeIf { it.isNotEmpty() }
        ?.joinToString("|") { Regex.escape(it) }
        ?.let { Regex(it) }

    private val bpeCache = HashMap<String, IntArray>()

    fun tokenId(token: String): Int =
        special[token] ?: vocab[token] ?: error("Unknown token $token")

    fun encode(text: String): IntArray {
        val out = ArrayList<Int>()
        var pos = 0
        specialPattern?.findAll(text)?.forEach { m ->
            encodeOrdinary(text.substring(pos, m.range.first), out)
            out += special.getValue(m.value)
            pos = m.range.last + 1
        }
        encodeOrdinary(text.substring(pos), out)
        return out.toIntArray()
    }

    /** Decodes [ids] to text; special tokens are dropped unless [keepSpecial]. */
    fun decode(ids: IntArray, keepSpecial: Boolean = false): String {
        val bytes = java.io.ByteArrayOutputStream()
        val sb = StringBuilder()
        fun flush() {
            if (bytes.size() > 0) {
                sb.append(bytes.toByteArray().toString(Charsets.UTF_8)); bytes.reset()
            }
        }
        for (id in ids) {
            val tok = idToToken.getOrNull(id) ?: continue
            if (tok in special) {
                flush()
                if (keepSpecial) sb.append(tok)
                continue
            }
            for (ch in tok) bytes.write(UNICODE_TO_BYTE[ch] ?: continue)
        }
        flush()
        return sb.toString()
    }

    private fun encodeOrdinary(text: String, out: MutableList<Int>) {
        if (text.isEmpty()) return
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFC)
        for (m in PRETOKENIZE.findAll(normalized)) {
            val word = m.value
            val ids = bpeCache.getOrPut(word) { bpe(byteLevel(word)) }
            for (id in ids) out += id
        }
    }

    private fun byteLevel(word: String): String {
        val sb = StringBuilder()
        for (b in word.toByteArray(Charsets.UTF_8)) sb.append(BYTE_TO_UNICODE[b.toInt() and 0xFF])
        return sb.toString()
    }

    private fun bpe(word: String): IntArray {
        vocab[word]?.let { return intArrayOf(it) }
        val parts = word.map { it.toString() }.toMutableList()
        while (parts.size > 1) {
            var bestRank = Int.MAX_VALUE
            var bestIdx = -1
            for (i in 0 until parts.size - 1) {
                val r = mergeRanks[parts[i] + " " + parts[i + 1]] ?: continue
                if (r < bestRank) {
                    bestRank = r; bestIdx = i
                }
            }
            if (bestIdx < 0) break
            // Merge every occurrence of the best pair, left to right.
            val a = parts[bestIdx]
            val b = parts[bestIdx + 1]
            var i = 0
            while (i < parts.size - 1) {
                if (parts[i] == a && parts[i + 1] == b) {
                    parts[i] = a + b; parts.removeAt(i + 1)
                }
                i++
            }
        }
        return IntArray(parts.size) { vocab[parts[it]] ?: error("BPE piece not in vocab: ${parts[it]}") }
    }

    companion object {
        // Qwen2 pre-tokenizer pattern from tokenizer.json (Java regex dialect).
        private val PRETOKENIZE = Regex(
            "(?i:'s|'t|'re|'ve|'m|'ll|'d)|[^\\r\\n\\p{L}\\p{N}]?\\p{L}+|\\p{N}| ?[^\\s\\p{L}\\p{N}]+[\\r\\n]*|\\s*[\\r\\n]+|\\s+(?!\\S)|\\s+"
        )

        /** GPT-2 `bytes_to_unicode`: printable stand-ins for all 256 byte values. */
        private val BYTE_TO_UNICODE: CharArray = CharArray(256).also { map ->
            val direct = (0x21..0x7E) + (0xA1..0xAC) + (0xAE..0xFF)
            var extra = 0
            for (b in 0 until 256) {
                map[b] = if (b in direct) b.toChar() else (256 + extra++).toChar()
            }
        }
        private val UNICODE_TO_BYTE: Map<Char, Int> =
            BYTE_TO_UNICODE.withIndex().associate { (i, c) -> c to i }

        fun load(tokenizerJson: File): BpeTokenizer {
            val root = JSONObject(tokenizerJson.readText())
            val model = root.getJSONObject("model")
            val vocabJson = model.getJSONObject("vocab")
            val vocab = HashMap<String, Int>(vocabJson.length() * 2)
            vocabJson.keys().forEach { vocab[it] = vocabJson.getInt(it) }

            val merges = model.getJSONArray("merges")
            val ranks = HashMap<String, Int>(merges.length() * 2)
            for (i in 0 until merges.length()) {
                val m = merges.get(i)
                val key = if (m is JSONArray) m.getString(0) + " " + m.getString(1) else m as String
                ranks[key] = i
            }

            val special = HashMap<String, Int>()
            val added = root.getJSONArray("added_tokens")
            for (i in 0 until added.length()) {
                val t = added.getJSONObject(i)
                special[t.getString("content")] = t.getInt("id")
            }

            val maxId = maxOf(vocab.values.max(), special.values.maxOrNull() ?: 0)
            val idToToken = arrayOfNulls<String>(maxId + 1)
            vocab.forEach { (t, id) -> idToToken[id] = t }
            special.forEach { (t, id) -> idToToken[id] = t }
            return BpeTokenizer(vocab, idToToken, ranks, special)
        }
    }
}
