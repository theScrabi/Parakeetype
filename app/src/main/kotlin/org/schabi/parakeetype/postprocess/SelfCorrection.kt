package org.schabi.parakeetype.postprocess

/**
 * Rules around folding spoken self-corrections back in ("bread, milk, honey? Oh wait, no honey,
 * but cherries" → "bread, milk and cherries"), the only job the post-processing model does.
 *
 * [hasCue] decides whether a transcript is worth the model at all; [accept] checks the model's
 * answer. The benchmark showed that a small model resolves most corrections but sometimes keeps
 * the wrong alternative ("green. Wait, no, blue" → "green"), keeps both ("two, no, three" →
 * "two, three") or drops an unrelated tail. Every such answer breaks the shape of a real
 * correction, so [accept] only lets that shape through and the transcript stays as it is otherwise.
 */
object SelfCorrection {

    /** Words a speaker corrects themselves with, EN / DE / FR / ES / IT (lower case, as tokens). */
    private val CUES: List<List<String>> = listOf(
        "no", "wait", "i mean", "sorry", "actually", "rather",
        "nein", "nee", "warte", "ich meine", "äh", "sondern",
        "non", "pardon", "je veux dire", "enfin", "plutôt",
        "perdón", "quiero decir", "mejor dicho", "bueno",
        "anzi", "scusa", "cioè", "volevo dire",
    ).map { it.split(' ') }

    /** Interjections around a correction ("oh wait"): neither the earlier nor the later version. */
    private val INTERJECTIONS = setOf("oh", "ah", "ach", "uh", "um", "hm", "eh", "ehm", "ähm", "euh", "okay", "ok")

    /** Words the model may add where it removed the earlier version ("milk and cherries"). */
    private val JOINERS = setOf("and", "und", "et", "y", "e")

    /** Kept words that may change places ("Milch, Honig kaufen … Kirschen" → "Milch und Kirschen kaufen"). */
    private const val MAX_MOVED_WORDS = 2

    /** Lower-case words without punctuation. */
    fun words(text: String): List<String> =
        text.lowercase().split(Regex("\\s+")).map { w -> w.filter { it.isLetterOrDigit() || it == '\'' }.trim('\'') }
            .filter { it.isNotEmpty() }

    /** The transcript contains a correction word, so it may hold a self-correction. */
    fun hasCue(text: String): Boolean = cuePositions(words(text)).isNotEmpty()

    /** Indices of [words] that belong to a correction word or phrase. */
    private fun cuePositions(words: List<String>): Set<Int> {
        val hits = HashSet<Int>()
        for (i in words.indices) for (cue in CUES) {
            if (i + cue.size <= words.size && cue.indices.all { words[i + it] == cue[it] }) hits += i until i + cue.size
        }
        return hits
    }

    /**
     * The model's [output] is a self-correction of [input]: it only removes words (and may add a
     * joiner), and what it removes contains a correction word plus at least one word spoken
     * before it (the earlier version), while at least one non-cue word after the last removed
     * correction word stays (the later version). Kept words stay in order, apart from
     * [MAX_MOVED_WORDS]. Case and punctuation are ignored.
     */
    fun accept(input: String, output: String): Boolean {
        val inWords = words(input)
        val outWords = words(output).filter { it !in JOINERS || it in inWords }
        if (outWords.size >= inWords.size) return false
        // Align the output with the input; aligned input words are kept, the rest is removed.
        val kept = BooleanArray(inWords.size)
        val moved = ArrayList<String>()
        alignment(inWords, outWords, kept, moved)
        if (moved.size > MAX_MOVED_WORDS) return false
        // A moved word keeps its latest unaligned occurrence (the later version).
        for (w in moved) {
            val i = inWords.indices.lastOrNull { !kept[it] && inWords[it] == w } ?: return false // never said
            kept[i] = true
        }
        val cues = cuePositions(inWords)
        fun content(i: Int) = i !in cues && inWords[i] !in INTERJECTIONS
        val removedCues = cues.filter { !kept[it] }
        if (removedCues.isEmpty()) return false
        val earlierVersionRemoved = (0 until removedCues.min()).any { !kept[it] && content(it) }
        val laterVersionKept = (removedCues.max() + 1 until inWords.size).any { kept[it] && content(it) }
        return earlierVersionRemoved && laterVersionKept
    }

    /** Longest common subsequence of [a] and [b]: marks the aligned words of [a] in [kept], collects [b]'s unaligned ones in [moved]. */
    private fun alignment(a: List<String>, b: List<String>, kept: BooleanArray, moved: MutableList<String>) {
        val dp = Array(a.size + 1) { IntArray(b.size + 1) }
        for (i in a.indices.reversed()) for (j in b.indices.reversed()) {
            dp[i][j] = if (a[i] == b[j]) dp[i + 1][j + 1] + 1 else maxOf(dp[i + 1][j], dp[i][j + 1])
        }
        var i = 0
        var j = 0
        while (i < a.size && j < b.size) {
            when {
                a[i] == b[j] -> { kept[i] = true; i++; j++ }
                dp[i + 1][j] >= dp[i][j + 1] -> i++
                else -> moved += b[j++]
            }
        }
        while (j < b.size) moved += b[j++]
    }
}
