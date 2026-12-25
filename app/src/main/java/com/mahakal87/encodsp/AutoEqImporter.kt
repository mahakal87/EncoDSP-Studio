package com.mahakal87.encodsp

import kotlin.math.ln

internal data class PeqBandValue(
    val frequencyHz: Float,
    val gainDb: Float,
    val q: Float,
)

internal object AutoEqImporter {
    private val number = Regex("""[-+]?(?:\d+(?:\.\d*)?|\.\d+)""")
    private val filterFrequency = Regex(
        """\bFc\s*[:=]?\s*([-+]?(?:\d+(?:\.\d*)?|\.\d+))""",
        RegexOption.IGNORE_CASE,
    )
    private val filterGain = Regex(
        """\bGain\s*[:=]?\s*([-+]?(?:\d+(?:\.\d*)?|\.\d+))""",
        RegexOption.IGNORE_CASE,
    )
    private val filterQ = Regex(
        """\bQ\s*[:=]?\s*([-+]?(?:\d+(?:\.\d*)?|\.\d+))""",
        RegexOption.IGNORE_CASE,
    )

    fun parse(source: String, defaults: List<PeqBandValue>): List<PeqBandValue> {
        require(defaults.size == 16) { "The EQ requires exactly 16 bands." }
        val filters = mutableListOf<PeqBandValue>()
        val points = mutableListOf<Pair<Float, Float>>()

        source.lineSequence()
            .map(String::trim)
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }
            .forEach { line ->
                val frequency = filterFrequency.find(line)?.groupValues?.get(1)?.toFloatOrNull()
                val gain = filterGain.find(line)?.groupValues?.get(1)?.toFloatOrNull()
                val q = filterQ.find(line)?.groupValues?.get(1)?.toFloatOrNull()
                if (frequency != null && gain != null) {
                    filters += PeqBandValue(
                        frequency.coerceIn(20f, 20000f),
                        gain.coerceIn(-12f, 12f),
                        (q ?: 0.707f).coerceIn(0.1f, 10f),
                    )
                } else if (line.startsWith("GraphicEQ", ignoreCase = true)) {
                    line.substringAfter(':', "")
                        .split(';')
                        .forEach { pair ->
                            val values = number.findAll(pair)
                                .mapNotNull { it.value.toFloatOrNull() }
                                .toList()
                            if (values.size >= 2) {
                                points += values[0].coerceIn(20f, 20000f) to
                                    values[1].coerceIn(-12f, 12f)
                            }
                        }
                } else {
                    val values = line.split(',', ';', ' ', '\t')
                        .mapNotNull(String::toFloatOrNull)
                    if (values.size >= 2) {
                        points += values[0].coerceIn(20f, 20000f) to
                            values[1].coerceIn(-12f, 12f)
                    }
                }
            }

        if (filters.isNotEmpty()) {
            val result = defaults.toMutableList()
            filters.take(16).forEachIndexed { index, band -> result[index] = band }
            return result
        }
        require(points.isNotEmpty()) {
            "No AutoEq filters or frequency/gain curve points were found."
        }

        val sortedPoints = points.sortedBy { it.first }
        return defaults.map { band ->
            band.copy(gainDb = interpolateGain(sortedPoints, band.frequencyHz))
        }
    }

    private fun interpolateGain(points: List<Pair<Float, Float>>, frequency: Float): Float {
        if (frequency <= points.first().first) return points.first().second
        if (frequency >= points.last().first) return points.last().second
        val upperIndex = points.indexOfFirst { it.first >= frequency }
        val lower = points[upperIndex - 1]
        val upper = points[upperIndex]
        if (upper.first == lower.first) return upper.second
        val position = (
            (ln(frequency.toDouble()) - ln(lower.first.toDouble())) /
                (ln(upper.first.toDouble()) - ln(lower.first.toDouble()))
            ).toFloat()
        return (lower.second + (upper.second - lower.second) * position).coerceIn(-12f, 12f)
    }
}
