package org.stuvvion.stuvgraph.experiments.domain

import java.time.Instant
import java.util.UUID
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt
import org.stuvvion.stuvgraph.content.domain.LocalizedData
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException

enum class ExperimentStatus { DRAFT, RUNNING, STOPPED }

/** PATH: el visitante llega a una página. EVENT: el sitio avisa con `stuvgraph.conversion(…)`. */
enum class GoalType { PATH, EVENT }
data class Goal(val type: GoalType, val value: String)

/** Lo que cambia respecto a la entrada publicada: solo los campos distintos, por idioma. */
data class Variant(val key: String, val name: String, val weight: Int, val values: LocalizedData = emptyMap())

data class Experiment(
    val id: UUID, val projectId: UUID, val entryId: UUID, val name: String, val status: ExperimentStatus, val variants: List<Variant>, val goal: Goal,
    val winner: String?, val createdAt: Instant, val startedAt: Instant?, val stoppedAt: Instant?,
) {
    fun variant(key: String) = variants.firstOrNull { it.key == key }
}

/** Definición editable de una prueba. La primera variante es el original y no cambia nada. */
data class ExperimentDraft(val name: String, val variants: List<Variant>, val goal: Goal) {
    fun validated(): ExperimentDraft {
        val errors = linkedMapOf<String, String>()
        if (name.isBlank() || name.length > 120) errors["name"] = "1-120 characters"
        if (variants.size !in 2..MAX_VARIANTS) errors["variants"] = "between 2 and $MAX_VARIANTS, original included"
        if (variants.map { it.key }.toSet().size != variants.size) errors["variants"] = "keys must be unique"
        if (variants.firstOrNull()?.values?.values?.any { it.isNotEmpty() } == true) errors["variants.0.values"] = "the first variant is the original and cannot change anything"
        variants.forEachIndexed { i, v ->
            if (!KEY.matches(v.key)) errors["variants.$i.key"] = "lowercase words separated by -"
            if (v.name.isBlank() || v.name.length > 60) errors["variants.$i.name"] = "1-60 characters"
            if (v.weight !in 1..100) errors["variants.$i.weight"] = "1-100"
        }
        val target = goal.value.trim()
        when (goal.type) {
            GoalType.PATH -> if (!target.startsWith("/") || target.length > 500 || '?' in target || '#' in target) errors["goal.value"] = "a path such as /thanks, without query"
            GoalType.EVENT -> if (!EVENT.matches(target)) errors["goal.value"] = "letters, numbers, - and _, up to 60"
        }
        if (errors.isNotEmpty()) throw InvalidInputException("invalid experiment", errors)
        return copy(name = name.trim(), goal = goal.copy(value = target))
    }

    companion object {
        const val MAX_VARIANTS = 5
        private val KEY = Regex("^[a-z0-9]+(?:-[a-z0-9]+)*$")
        private val EVENT = Regex("^[A-Za-z0-9_-]{1,60}$")
    }
}

/** Lo que avisa el navegador, como mucho una vez por visitante, prueba y tipo. */
data class VariantEvent(val projectId: UUID, val experimentId: UUID, val variant: String, val conversion: Boolean)

data class VariantCount(val exposures: Long, val conversions: Long)

data class VariantResult(
    val key: String, val exposures: Long, val conversions: Long, val rate: Double,
    /** Mejora relativa frente al original (0,12 = +12 %). null en el original o sin conversiones con las que comparar. */
    val uplift: Double?,
    /** Confianza (0-1) en que la diferencia con el original no es azar. */
    val confidence: Double?,
)

object ExperimentStats {
    /** Por debajo de esto una diferencia no dice nada, por grande que parezca. */
    const val MIN_EXPOSURES = 100L
    const val MIN_CONFIDENCE = 0.95

    fun results(variants: List<Variant>, counts: Map<String, VariantCount>): List<VariantResult> {
        fun of(key: String) = counts[key] ?: VariantCount(0, 0)
        val base = of(variants.first().key)
        return variants.mapIndexed { i, v ->
            val c = of(v.key)
            val compare = i > 0 && base.exposures > 0 && c.exposures > 0
            VariantResult(v.key, c.exposures, c.conversions, rate(c), if (compare && base.conversions > 0) rate(c) / rate(base) - 1 else null, if (compare) confidence(base, c) else null)
        }
    }

    /** La variante con mejor resultado, si la diferencia es fiable; el original si las demás son peores de forma fiable. */
    fun leader(results: List<VariantResult>): String? {
        if (results.any { it.exposures < MIN_EXPOSURES }) return null
        val best = results.maxBy { it.rate }
        val rivals = if (best.key == results.first().key) results.drop(1) else listOf(best)
        return best.key.takeIf { rivals.all { (it.confidence ?: 0.0) >= MIN_CONFIDENCE } }
    }

    private fun rate(c: VariantCount) = if (c.exposures == 0L) 0.0 else c.conversions.toDouble() / c.exposures

    /** Prueba z de dos proporciones, a dos colas. */
    private fun confidence(a: VariantCount, b: VariantCount): Double {
        val pooled = (a.conversions + b.conversions).toDouble() / (a.exposures + b.exposures)
        val error = sqrt(pooled * (1 - pooled) * (1.0 / a.exposures + 1.0 / b.exposures))
        return if (error == 0.0) 0.0 else erf(abs(rate(a) - rate(b)) / error / sqrt(2.0))
    }

    /** Aproximación de Abramowitz y Stegun 7.1.26 (error menor que 1,5e-7). */
    private fun erf(x: Double): Double {
        val t = 1 / (1 + 0.3275911 * x)
        return 1 - ((((1.061405429 * t - 1.453152027) * t + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t * exp(-x * x)
    }
}
