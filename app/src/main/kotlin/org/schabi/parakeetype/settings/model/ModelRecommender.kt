package org.schabi.parakeetype.settings.model

/**
 * A model suggested for the user's languages.
 *
 * @param unsupported The user's languages (main language first) that the model does not
 *   recognise; empty when it covers all of them.
 * @param coveredElsewhere The [unsupported] languages that a later suggestion recognises.
 */
data class ModelSuggestion(
    val model: ModelInfo,
    val supportsPrimary: Boolean,
    val unsupported: List<String>,
    val coveredElsewhere: List<String> = emptyList(),
)

/**
 * Suggests speech models for a main language and further languages (ISO 639-1 codes) - the
 * model screen's selection helper.
 *
 * - Models that recognise the main language come first. Among them a model made for the main
 *   language alone (Parakeet Lithuanian for Lithuanian) leads, then the more accurate models
 *   in [preference] order: Cohere before Parakeet, even when Cohere misses one of the further
 *   languages (the suggestion then lists what it misses).
 * - A model that does not recognise the main language is suggested only when it recognises a
 *   further language that no model above it does.
 * - When no model recognises the main language, the models are ranked by how many of the
 *   further languages they recognise.
 *
 * Pure Kotlin, so it is unit-tested directly.
 */
object ModelRecommender {

    /** More accurate models first. */
    private val preference = listOf(ModelId.COHERE_NANO, ModelId.PARAKEET_ULTRA, ModelId.PARAKEET_LITHUANIAN)

    private fun rank(model: ModelInfo): Int = preference.indexOf(model.id).let { if (it < 0) preference.size else it }

    fun suggest(primary: String, additional: Collection<String>, models: List<ModelInfo>): List<ModelSuggestion> {
        val wanted = (listOf(primary) + additional).distinct()
        val speechModels = models.filter { it.languages.isNotEmpty() }
        val forPrimary = speechModels.filter { primary in it.languages }
            .sortedWith(compareBy<ModelInfo> { it.languages != setOf(primary) }.thenBy { rank(it) })

        val picked = mutableListOf<ModelInfo>()
        if (forPrimary.isNotEmpty()) {
            picked += forPrimary
            // Models without the main language, when they fill a gap of the models above.
            val covered = forPrimary.flatMap { it.languages }.toMutableSet()
            for (model in speechModels.filter { it !in forPrimary }.sortedBy { rank(it) }) {
                if (wanted.any { it !in covered && it in model.languages }) {
                    picked += model
                    covered += model.languages
                }
            }
        } else {
            picked += speechModels
                .filter { model -> wanted.any { it in model.languages } }
                .sortedWith(compareByDescending<ModelInfo> { m -> wanted.count { it in m.languages } }.thenBy { rank(it) })
        }

        return picked.mapIndexed { index, model ->
            val unsupported = wanted.filter { it !in model.languages }
            val later = picked.drop(index + 1).flatMap { it.languages }.toSet()
            ModelSuggestion(
                model = model,
                supportsPrimary = primary in model.languages,
                unsupported = unsupported,
                coveredElsewhere = unsupported.filter { it in later },
            )
        }
    }

    /** Every language some model in [models] recognises. */
    fun languages(models: List<ModelInfo>): Set<String> = models.flatMap { it.languages }.toSet()
}
