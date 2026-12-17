package org.schabi.parakeetype.postprocess

import org.assertj.core.api.Assertions.assertThat
import org.json.JSONObject
import org.junit.Assume
import org.junit.Test

/**
 * Compares [BpeTokenizer] against ids produced by the Hugging Face `tokenizers` library
 * (`postprocess/tokenizer-reference.json`). Needs the models' tokenizer.json files.
 */
class BpeTokenizerTest {

    private val reference = JSONObject(
        javaClass.classLoader!!.getResource("postprocess/tokenizer-reference.json")!!.readText()
    )

    private fun check(model: String) {
        val dir = ppModelDir(model)
        Assume.assumeTrue("$model not downloaded", dir != null)
        val tok = BpeTokenizer.load(java.io.File(dir, "tokenizer.json"))
        val samples = reference.getJSONArray("samples")
        val ids = reference.getJSONObject("ids").getJSONArray(model)
        for (i in 0 until samples.length()) {
            val text = samples.getString(i)
            val expected = ids.getJSONArray(i).let { a -> IntArray(a.length()) { a.getInt(it) } }
            val actual = tok.encode(text)
            assertThat(actual).describedAs("encode #$i: %s", text).containsExactly(*expected)
            assertThat(tok.decode(actual, keepSpecial = true)).isEqualTo(text)
        }
    }

    @Test
    fun `qwen 2_5 matches reference ids`() = check("qwen25-05b")

    @Test
    fun `qwen 3 matches reference ids`() = check("qwen3-17b")
}
