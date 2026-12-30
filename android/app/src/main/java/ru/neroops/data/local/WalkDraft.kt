package ru.neroops.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey
import java.time.Instant
import kotlinx.serialization.json.*
import ru.neroops.data.remote.Entry

/** A draft is local to the profile. Only a confirmed, stopped walk becomes a diary entry. */
@Entity(tableName = "walk_drafts")
data class WalkDraft(
    @PrimaryKey val profile: String,
    val id: String,
    val started: Long,
    val ended: Long? = null,
) {
    fun stop(now: Long): WalkDraft {
        require(ended == null) { "Прогулка уже завершена" }
        require(now >= started) { "Время окончания раньше начала. Проверьте часы." }
        return copy(ended = now)
    }

    fun suggestedMinutes(): Int =
        ((requireNotNull(ended) - started + 30_000) / 60_000).coerceIn(1, 1440).toInt()

    fun entry(pet: String, minutes: Int): Entry {
        val end = requireNotNull(ended)
        require(end >= started)
        require(minutes in 1..1440) { "Укажите от 1 до 1440 минут" }
        return Entry(
            id,
            pet,
            "walk",
            Instant.ofEpochMilli(started).toString(),
            payload =
                buildJsonObject {
                    put("duration_minutes", minutes)
                    put("ended_at", Instant.ofEpochMilli(end).toString())
                },
        )
    }
}
