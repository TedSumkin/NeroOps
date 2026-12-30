package ru.neroops.reminders

import java.time.*
import kotlinx.serialization.Serializable

data class Occurrence(
    val due: String? = null,
    val next: Instant? = null,
    val notify: Boolean = false,
)

@Serializable
data class Reminder(
    val id: String,
    val name: String,
    val start: String,
    val daily: Boolean,
    val enabled: Boolean = true,
    val handled: String? = null,
    val notified: String? = null,
) {
    init {
        require(name.isNotBlank() && name.length <= 200)
        require(runCatching { LocalDateTime.parse(start) }.isSuccess)
    }

    fun edited(
        title: String,
        first: String,
        repeatDaily: Boolean,
        clock: Clock = Clock.systemDefaultZone(),
    ): Reminder {
        require(title.trim().length in 1..200) { "Введите название до 200 знаков." }
        if (id.isNotEmpty() && first == start && repeatDaily == daily)
            return copy(name = title.trim())
        require(LocalDateTime.parse(first).atZone(clock.zone).toInstant() > clock.instant()) {
            "Выберите время в будущем."
        }
        return Reminder(java.util.UUID.randomUUID().toString(), title.trim(), first, repeatDaily, enabled)
    }

    /** Follow local wall time. A gap moves forward and a fold uses the earlier offset. */
    fun at(now: Instant, zone: ZoneId): Occurrence {
        if (!enabled) return Occurrence()
        val first = LocalDateTime.parse(start)
        val initial = first.atZone(zone).toInstant()
        if (now < initial) return Occurrence(next = initial)
        val today = now.atZone(zone).toLocalDate()
        val time = first.toLocalTime()
        val day =
            when {
                !daily -> first.toLocalDate()
                now < today.atTime(time).atZone(zone).toInstant() -> today.minusDays(1)
                else -> today
            }
        val next = if (daily) day.plusDays(1).atTime(time).atZone(zone).toInstant() else null
        val date = day.toString()
        if (handled != null && handled >= date) return Occurrence(next = next)
        return Occurrence(date, next, notified == null || notified < date)
    }
}
