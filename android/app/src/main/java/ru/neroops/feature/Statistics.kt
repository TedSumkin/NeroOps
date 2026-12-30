package ru.neroops.feature

import java.math.RoundingMode
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.json.*
import ru.neroops.data.remote.*

fun localSummary(entries: List<Entry>, from: LocalDate, to: LocalDate, zone: ZoneId): Summary {
    val counts = mutableMapOf<String, Int>()
    val symptoms = mutableMapOf<String, Int>()
    val scores = mutableMapOf<String, MutableList<Int>>()
    val daily = sortedMapOf<LocalDate, Int>()
    val weights = mutableListOf<Weight>()
    val first = from.atStartOfDay(zone).toInstant()
    val after = to.plusDays(1).atStartOfDay(zone).toInstant()
    for (entry in entries) {
        val time = entry.instant
        if (time < first || time >= after) continue
        val day = time.atZone(zone).toLocalDate()
        daily[day] = daily.getOrDefault(day, 0) + 1
        counts[entry.type] = counts.getOrDefault(entry.type, 0) + 1
        val values = entry.payload
        if (entry.type == "symptom") {
            val key = values["category"]?.jsonPrimitive?.contentOrNull ?: "other"
            symptoms[key] =
                symptoms.getOrDefault(key, 0) + (values["count"]?.jsonPrimitive?.intOrNull ?: 1)
        }
        if (entry.type == "weight")
            values["weight_kg"]?.jsonPrimitive?.doubleOrNull?.let {
                weights += Weight(time.toString(), it)
            }
        for (field in scoreLabels.keys - "severity") {
            (values[field] as? JsonPrimitive)?.intOrNull?.let {
                scores.getOrPut(field) { mutableListOf() }.add(it)
            }
        }
    }
    val averages = scores.mapValues { (_, points) ->
        points
            .sum()
            .toBigDecimal()
            .divide(points.size.toBigDecimal(), 2, RoundingMode.HALF_EVEN)
            .toDouble()
    }
    return Summary(
        from.toString(),
        to.toString(),
        counts.values.sum(),
        counts,
        symptoms,
        averages,
        weights.sortedBy { eventInstant(it.occurred_at) },
        daily.map { DailyCount(it.key.toString(), it.value) },
    )
}

fun periodKey(profile: String, from: LocalDate, to: LocalDate, zone: ZoneId) =
    "$profile|$from|$to|$zone"

class ReportRequests {
    private var sequence = 0L
    private var active: Pair<String, Long>? = null

    fun start(period: String) = (period to ++sequence).also { active = it }

    fun accepts(token: Pair<String, Long>) = token == active
}
