package ru.neroops

import java.time.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import ru.neroops.data.remote.*
import ru.neroops.feature.*

class FormsTest {
    private val diary = wire.decodeFromString<Bootstrap>(sampleJson())
    private val minimum =
        mapOf(
            "feeding" to mapOf("food" to "Корм"),
            "walk" to mapOf("duration_minutes" to "1"),
            "symptom" to mapOf("severity" to "1", "category" to "ears"),
            "wellbeing" to mapOf("mood" to "2", "appetite" to "3", "energy" to "4"),
            "training" to mapOf("duration_minutes" to "1440"),
            "medication" to mapOf("name" to "Тест", "dose" to "0,01", "unit" to "drop"),
            "weight" to mapOf("weight_kg" to "200"),
            "vet_visit" to mapOf("reason" to "Осмотр"),
            "note" to emptyMap(),
        )

    @Test
    fun allFormsEncodeMinimalAndPopulatedApiBodies() {
        assertEquals(minimum.keys, kinds.keys)
        for (entry in diary.recent_entries) {
            val type = entry.type
            val minimal = buildPayload(type, minimum.getValue(type))
            assertEquals(minimal, buildPayload(type, formValues(type, minimal)))
            val restored = buildPayload(type, formValues(type, entry.payload))
            assertTrue(type, sameContent(entry, entry.copy(payload = restored)))
            for (field in kinds.getValue(type).fields.filter { it.required }) {
                assertThrows(IllegalArgumentException::class.java) {
                    buildPayload(type, minimum.getValue(type) - field.key)
                }
            }
            val creation = wire.encodeToJsonElement(entry.creation()).jsonObject
            assertEquals(
                setOf("id", "pet_id", "type", "occurred_at", "note", "payload"),
                creation.keys,
            )
            assertEquals(
                setOf("note", "occurred_at", "payload"),
                wire.encodeToJsonElement(entry.changes()).jsonObject.keys,
            )
        }
        assertFalse(kinds.containsKey("new_server_type"))
    }

    @Test
    fun acceptsCommaDecimalsAndRespectsInclusiveBoundsAndDates() {
        fun field(kind: String, key: String, value: String) =
            buildPayload(
                    kind,
                    minimum.getValue(kind) + (key to value),
                )
                .getValue(key)
        assertEquals(12.25, field("weight", "weight_kg", "12,25").jsonPrimitive.double, 0.0001)
        assertEquals(0.0, field("walk", "distance_km", "0").jsonPrimitive.double, 0.0)
        assertEquals(100, field("symptom", "count", "100").jsonPrimitive.int)
        assertEquals("drop", field("medication", "unit", "drop").jsonPrimitive.content)
        assertEquals("ml", field("medication", "unit", "ml").jsonPrimitive.content)
        assertEquals(
            "2028-02-29",
            field("vet_visit", "follow_up_date", "2028-02-29").jsonPrimitive.content,
        )
        assertEquals(2, field("training", "commands", "   Рядом  \n  \n Сидеть ").jsonArray.size)
        val bad =
            listOf(
                Triple("feeding", "food", " "),
                Triple("feeding", "amount", "0"),
                Triple("walk", "duration_minutes", "1441"),
                Triple("walk", "distance_km", "-0.01"),
                Triple("symptom", "count", "101"),
                Triple("symptom", "severity", "0"),
                Triple("symptom", "category", "future"),
                Triple("wellbeing", "pain", "6"),
                Triple("training", "commands", "go\n".repeat(31)),
                Triple("training", "duration_minutes", "2.2"),
                Triple("weight", "weight_kg", "200,001"),
                Triple("medication", "dose", "0"),
                Triple("medication", "dose", "NaN"),
                Triple("medication", "dose", "1e999"),
                Triple("vet_visit", "follow_up_date", "2026-02-29"),
                Triple("note", "title", "а".repeat(201)),
            )
        for ((type, key, value) in bad) {
            assertThrows("$type / $key", IllegalArgumentException::class.java) {
                field(type, key, value)
            }
        }
    }

    @Test
    fun equalityNormalizesUtcNullsAndDefaultsButChecksAllCreationFields() {
        val entry = diary.recent_entries.last()
        assertTrue(
            sameContent(
                entry,
                entry.copy(
                    payload = JsonObject(emptyMap()),
                    occurred_at = "2040-01-10T00:38:10+03:00",
                    version = 7,
                ),
            )
        )
        assertFalse(sameContent(entry, entry.copy(note = "edited")))
        assertFalse(sameContent(entry, entry.copy(id = "other")))
        assertFalse(sameContent(entry, entry.copy(type = "unknown")))
        assertFalse(sameContent(entry, entry.copy(pet_id = "other")))
        assertFalse(sameContent(entry, entry.copy(occurred_at = "2040-01-10T00:38:11+03:00")))
        val symptom = diary.recent_entries[2]
        assertFalse(
            sameContent(
                symptom,
                symptom.copy(payload = buildPayload("symptom", minimum.getValue("symptom"))),
            )
        )
        assertEquals(
            LocalDate.of(2040, 1, 10),
            entry.instant.atZone(ZoneId.of(diary.timezone)).toLocalDate(),
        )
    }
}
