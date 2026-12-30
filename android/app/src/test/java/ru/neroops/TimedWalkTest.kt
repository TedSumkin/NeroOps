package ru.neroops

import java.time.Instant
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import ru.neroops.data.local.*
import ru.neroops.feature.*

class TimedWalkTest {
    private val start = Instant.parse("2026-04-15T23:58:52.450Z")
    private val active = WalkDraft("profile", freshId(), start.toEpochMilli())

    @Test
    fun usesActualInstantsAndKeepsEndWhenDurationIsEdited() {
        val stopped = active.stop(start.plusSeconds(195).toEpochMilli())
        assertEquals(3, stopped.suggestedMinutes())
        val entry = stopped.entry("pet", 5)
        assertEquals(start, entry.instant)
        assertEquals(
            "2026-04-16T00:02:07.450Z",
            entry.payload.getValue("ended_at").jsonPrimitive.content,
        )
        assertEquals(5, entry.payload.getValue("duration_minutes").jsonPrimitive.int)
        val edited = editedPayload("walk", mapOf("duration_minutes" to "10"), entry, start)
        assertEquals(entry.payload["ended_at"], edited["ended_at"])
        assertEquals(10, edited.getValue("duration_minutes").jsonPrimitive.int)
        assertThrows(IllegalArgumentException::class.java) {
            editedPayload("walk", mapOf("duration_minutes" to "10"), entry, start.plusSeconds(196))
        }
    }

    @Test
    fun syncRecognizesTheServersMicrosecondFormattingButNotDifferentInstants() {
        val entry = active.stop(start.plusSeconds(195).toEpochMilli()).entry("pet", 5)
        fun response(end: String) =
            entry.copy(payload = JsonObject(entry.payload + ("ended_at" to JsonPrimitive(end))))
        assertTrue(sameContent(entry, response("2026-04-16T00:02:07.450000Z")))
        assertFalse(sameContent(entry, response("2026-04-16T00:02:07.450001Z")))
    }

    @Test
    fun historySearchUsesTheSameLocalEndAfterMidnightAsTheDetailCard() {
        val began = Instant.parse("2026-04-15T20:58:00Z").toEpochMilli()
        val draft = WalkDraft("profile", freshId(), began)
        val entry = draft.stop(began + 247000).entry("pet", 4)
        val zone = "Europe/Moscow"
        val end = entry.details(zone).single { it.first == "Окончание прогулки" }.second
        assertEquals("16.04 · 00:02:07", end)
        assertTrue(entry.matchesHistory(end, zone))
        assertFalse(entry.matchesHistory("15.04 · 21:02:07", zone))
        assertTrue(entry.matchesHistory("15.04 · 21:02:07", "UTC"))
    }

    @Test
    fun boundsAndClockChangesDoNotCreateInvalidEntries() {
        val stopped = active.stop(active.started)
        assertEquals(1, stopped.suggestedMinutes())
        assertEquals(1440, active.stop(active.started + 90_000_000L).suggestedMinutes())
        assertThrows(IllegalArgumentException::class.java) { active.stop(active.started - 1) }
        assertThrows(IllegalArgumentException::class.java) { active.entry("pet", 10) }
        assertThrows(IllegalArgumentException::class.java) { stopped.stop(active.started + 5) }
        for (minutes in listOf(-1, 0, 1441)) {
            assertThrows(IllegalArgumentException::class.java) { stopped.entry("pet", minutes) }
        }
    }
}
