package org.schabi.parakeetype.inference

/**
 * Hesitation fillers per language (ISO 639-1), lower case. Only sounds that are no word of
 * the language itself; content words used as fillers ("also", "este", "ovaj", "tota", "ну",
 * "like") stay, they cannot be told apart from their real use.
 *
 * Chinese, Japanese, Korean and Arabic have none here: their fillers (嗯, えーと, 음, …) are
 * not separated by spaces, so a word-boundary match would cut into real words.
 */
private val FILLERS: Map<String, List<String>> = mapOf(
    "en" to listOf("uh", "uhh", "uhhh", "um", "umm", "uhm", "er", "erm", "ah", "hm", "hmm", "mmm", "mm", "mh", "eh", "ehh"),
    "de" to listOf("äh", "ähm", "öh", "öhm", "ehm", "hm", "hmm", "mh", "mmm"),
    "fr" to listOf("euh", "euhm", "heu", "hum", "hm", "hmm", "mmm"),
    "es" to listOf("eh", "ehm", "em", "eeh", "hm", "hmm", "mmm"),
    "it" to listOf("eh", "ehm", "ehh", "uhm", "hm", "hmm", "mmm"),
    "pt" to listOf("hum", "ahn", "hã", "ãh", "uhm", "ehh", "hm", "hmm", "mmm"),
    "nl" to listOf("eh", "ehm", "euh", "uh", "uhm", "hm", "hmm", "mmm"),
    "pl" to listOf("yy", "yyy", "eee", "eem", "hm", "hmm", "mmm"),
    "cs" to listOf("ehm", "eee", "ééé", "hm", "hmm", "mmm"),
    "sk" to listOf("ehm", "eee", "hm", "hmm", "mmm"),
    "sl" to listOf("ehm", "eee", "hm", "hmm", "mmm"),
    "hr" to listOf("ehm", "eee", "hm", "hmm", "mmm"),
    "ru" to listOf("э", "ээ", "эээ", "эм", "хм", "ммм"),
    "uk" to listOf("е", "ее", "еее", "ем", "хм", "ммм"),
    "bg" to listOf("ъ", "ъъ", "ъъъ", "ъм", "хм", "ммм"),
    "el" to listOf("εε", "εεε", "εμ", "χμ", "μμμ"),
    "sv" to listOf("eh", "ehm", "öh", "öhm", "äh", "hm", "hmm", "mmm"),
    "da" to listOf("øh", "øhm", "æh", "hm", "hmm", "mmm"),
    "fi" to listOf("öö", "ööh", "öh", "äh", "hm", "hmm", "mmm"),
    "et" to listOf("ee", "eee", "öö", "hm", "hmm", "mmm"),
    "lv" to listOf("ē", "ēē", "ee", "eee", "hm", "hmm", "mmm"),
    "lt" to listOf("ee", "eee", "ėė", "hm", "hmm", "mmm"),
    "hu" to listOf("ö", "öö", "ööö", "hm", "hmm", "mmm"),
    "ro" to listOf("ă", "ăă", "ăăă", "ăm", "îî", "hm", "hmm", "mmm"),
    "mt" to listOf("ee", "eee", "hm", "hmm", "mmm"),
    "vi" to listOf("ừm", "ờm", "hm", "hmm", "mmm"),
)

/**
 * Fillers of [FILLERS] that are a word (or a common letter) in another language — German "er"
 * (he) and "um" (around), Portuguese "um" (one) and "em" (in), English "hum", Russian "ем" (I
 * eat) and "ее" (her), the unit "mm", interjections such as French "ah" or Italian "eh".
 * Removed only when the language is known to be one that lists them.
 */
private val AMBIGUOUS_FILLERS = setOf("um", "er", "ah", "eh", "mm", "em", "hum", "е", "ее", "ем", "ē", "ö", "ă", "ъ", "э")

/** Fillers that are no word in any of the languages: removed whatever the language. */
private val UNIVERSAL_FILLERS: List<String> = FILLERS.values.flatten().distinct().filter { it !in AMBIGUOUS_FILLERS }

/**
 * The ambiguous fillers removed without a known language, at a clause start followed by a
 * comma. Not "er": German starts a clause with "Er," ("Er, der nie zu spät kommt, …").
 */
private val CLAUSE_FILLERS: List<String> = AMBIGUOUS_FILLERS.filter { it != "er" }

/** A letter or digit of the Latin (incl. Vietnamese), Greek or Cyrillic script. */
private const val WORD_CHAR = "[a-zA-Z0-9\u00C0-\u024F\u1E00-\u1EFF\u0370-\u03FF\u1F00-\u1FFF\u0400-\u04FF]"

private fun fillerRegex(fillers: Collection<String>): Regex = Regex(
    // Longest first, so "ähm" is tried before "äh" and no dangling suffix is left.
    "(?<!$WORD_CHAR)(?:${fillers.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }})(?!$WORD_CHAR)[,.]?",
    RegexOption.IGNORE_CASE,
)

private val universalRegex = fillerRegex(UNIVERSAL_FILLERS)

private val languageRegexes: Map<String, Regex> =
    FILLERS.mapValues { (_, fillers) -> fillerRegex((fillers + UNIVERSAL_FILLERS).distinct()) }

/**
 * At a clause start (text start or after . ! ? , ; :) and followed by a comma: "Um, I think",
 * "I was, um, going". Where "um" is a German word it is followed by its object ("Um acht",
 * "um zu"), and as a verb particle it comes after the verb ("fiel um, weil").
 */
private val clauseFillerRegex = Regex(
    "(?:^|(?<=[.!?,;:] ))(?:${CLAUSE_FILLERS.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }}),",
    RegexOption.IGNORE_CASE,
)

/** The primary language subtag of [tag] ("de-AT" → "de"), lower case. */
internal fun primaryLanguage(tag: String): String = tag.substringBefore('-').substringBefore('_').lowercase()

/**
 * Removes hesitation fillers ("äh", "uh", "euh", "ээ", …), with any comma or period attached.
 *
 * Fillers that are no word in any language always go. Those that are a word somewhere
 * ("um": German "around", English filler) go when [language] is one that lists them, and
 * without a known language ([AUTO_LANGUAGE], or one without a list) only at a clause start
 * followed by a comma, where they cannot be the word ("Um, I think", "I was, um, going").
 * Cohere writes a filler with a comma after it; an "um" without one is the word.
 */
internal fun String.removeFillerWords(language: String = "en"): String {
    val regex = languageRegexes[primaryLanguage(language)]
    var text = replace(regex ?: universalRegex, "")
    if (regex == null) text = text.replace(clauseFillerRegex, "")
    return text.replace(Regex(" {2,}"), " ").trim()
}
