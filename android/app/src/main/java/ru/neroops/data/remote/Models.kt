package ru.neroops.data.remote

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

val wire = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

// On API 26 Instant.parse accepts "Z" but rejects an equivalent "+00:00".
// The API, PWA, CSV export and weight series can use either representation.
fun eventInstant(raw: String): Instant = OffsetDateTime.parse(raw).toInstant()

@Serializable
data class Pet(
    val id: String,
    val name: String,
    val species: String = "dog",
    val breed: String? = null,
    val birth_date: String? = null,
    val version: Long = 0,
) {
    fun changes() = PetChanges(name, species, breed, birth_date)
}

@Serializable
data class PetChanges(
    val name: String,
    val species: String,
    val breed: String?,
    val birth_date: String?,
)

@Serializable
data class Attachment(
    val id: String,
    val filename: String,
    val mime_type: String,
    val size_bytes: Long,
    val sha256: String,
)

@Serializable
data class Entry(
    val id: String,
    val pet_id: String,
    val type: String,
    val occurred_at: String,
    val note: String? = null,
    val payload: JsonObject = JsonObject(emptyMap()),
    val version: Long = 0,
    val attachments: List<Attachment> = emptyList(),
) {
    val instant: Instant
        get() = eventInstant(occurred_at)

    fun creation() = EntryCreate(id, pet_id, type, occurred_at, note, payload)

    fun changes() = EntryChanges(occurred_at, note, payload)

    fun checked(petId: String): Entry = apply {
        require(pet_id == petId && type.isNotBlank())
        requireUuid(id)
        instant.toEpochMilli()
        require(attachments.map { it.id }.distinct().size == attachments.size)
        attachments.forEach {
            requireUuid(it.id)
            require(it.sha256.matches(Regex("[a-fA-F0-9]{64}")) && it.size_bytes >= 0)
        }
    }
}

@Serializable
data class EntryCreate(
    val id: String,
    val pet_id: String,
    val type: String,
    val occurred_at: String,
    val note: String?,
    val payload: JsonObject,
)

@Serializable
data class EntryChanges(
    val occurred_at: String,
    val note: String?,
    val payload: JsonObject,
)

@Serializable
data class Capabilities(
    val safe_retries: Boolean = false,
    val require_if_match: Boolean = false,
)

@Serializable data class CatalogItem(val value: String, val label: String)

@Serializable data class Health(val status: String)

@Serializable
data class Bootstrap(
    val pet: Pet,
    val entry_types: List<CatalogItem>,
    val recent_entries: List<Entry>,
    val timezone: String = "Europe/Moscow",
    val revision: Long? = null,
    val capabilities: Capabilities? = null,
) {
    val writable: Boolean
        get() =
            capabilities?.safe_retries == true &&
                capabilities.require_if_match &&
                revision != null &&
                pet.version > 0

    fun checked(): Bootstrap = apply {
        requireUuid(pet.id)
        ZoneId.of(timezone)
        recent_entries.forEach { it.checked(pet.id) }
        require(recent_entries.distinctBy { it.id }.size == recent_entries.size)
    }
}

@Serializable
data class Page(
    val items: List<Entry>,
    val total: Int,
    val limit: Int,
    val offset: Int,
    val revision: Long? = null,
)

fun requireUuid(value: String): String {
    require(UUID.fromString(value).toString() == value)
    return value
}

@Serializable data class DailyCount(val date: String, val count: Int)

@Serializable data class Weight(val occurred_at: String, val weight_kg: Double)

@Serializable
data class Summary(
    val from_date: String,
    val to_date: String,
    val total_entries: Int,
    val counts_by_type: Map<String, Int>,
    val symptom_counts: Map<String, Int>,
    val average_scores: Map<String, Double>,
    val weight_series: List<Weight>,
    val daily_counts: List<DailyCount>,
)

@Serializable
data class Metrics(
    val from_date: String,
    val to_date: String,
    val period_days: Int,
    val symptom_free_days: Int,
    val symptom_days: Int,
    val total_symptom_episodes: Int,
    val symptom_counts: Map<String, Int>,
    val average_scores: Map<String, Double>,
)

@Serializable
data class Delta(
    val current: Double,
    val previous: Double,
    val absolute: Double,
    val relative: Double?,
)

@Serializable
data class Comparison(
    val current: Metrics,
    val previous: Metrics,
    val symptom_free_day_share: Delta,
    val symptom_episodes_per_7_days: Delta,
    val average_scores: Map<String, Delta>,
)

@Serializable
data class Association(
    val food: String,
    val feeding_count: Int,
    val feedings_followed_by_symptom: Int,
    val association_rate: Double,
    val symptom_counts: Map<String, Int>,
    val median_latency_hours: Double? = null,
)

@Serializable
data class RecordedDays(val current: Int, val previous: Int) {
    val canCompare: Boolean
        get() = current > 0 && previous > 0
}

@Serializable
data class Report(
    val comparison: Comparison,
    val food_associations: List<Association>,
    val recorded_days: RecordedDays? = null,
)
