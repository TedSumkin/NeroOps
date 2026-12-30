package ru.neroops.feature

import java.math.RoundingMode
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.json.*
import ru.neroops.data.remote.*

fun missingDayCount(periodDays: Int, recorded: Int?): Int? =
    recorded?.takeIf { periodDays > 0 && it in 0..periodDays }?.let { periodDays - it }

// A write between the summary and analysis requests can change the covered dates.
fun Summary.matchesCoverage(days: RecordedDays?): Boolean =
    days == null ||
        (days.current == daily_counts.size && (total_entries == 0) == (days.current == 0))

// Never mix a server summary with a count from a potentially partial local diary.
fun displayFreeDays(summary: Summary, free: Long, report: Report?, local: Boolean): Long? =
    when {
        summary.total_entries == 0 || report?.recorded_days?.current == 0 -> null
        report != null -> report.comparison.current.symptom_free_days.toLong()
        local -> free
        else -> null
    }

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
            val value = (values[field] as? JsonPrimitive)?.intOrNull ?: continue
            val metric =
                when {
                    entry.type == "walk" && field == "energy" -> "walk_energy"
                    entry.type == "walk" && field == "quality" -> "walk_quality"
                    field == "quality" || (field == "energy" && entry.type != "wellbeing") ->
                        continue
                    else -> field
                }
            scores.getOrPut(metric) { mutableListOf() }.add(value)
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
