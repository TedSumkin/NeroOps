package ru.neroops

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test
import ru.neroops.reminders.*

class ReminderTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private val first = Reminder("a", "Пример", "2026-03-28T02:30", true)

    @Test
    fun nextDailyUsesLocalTimeAcrossDstAndMarksOnlyTheLatestOccurrence() {
        val gap = Instant.parse("2026-03-29T01:30:00Z")
        val before = first.at(gap.minusSeconds(1), zone)
        assertEquals("2026-03-28", before.due)
        assertEquals(gap, before.next)
        val current = first.at(gap, zone)
        assertEquals("2026-03-29", current.due)
        assertEquals(Instant.parse("2026-03-30T00:30:00Z"), current.next)
        assertTrue(current.notify)
        val sent = first.copy(notified = current.due)
        assertFalse(sent.at(gap, zone).notify)
        assertNull(sent.copy(handled = current.due).at(gap, zone).due)
        assertTrue(sent.at(current.next!!, zone).notify)
    }

    @Test
    fun oneOffNeverCreatesAnotherOccurrenceOrNotifiesBeforeDue() {
        val item = first.copy(daily = false)
        val whenDue = Instant.parse("2026-03-28T01:30:00Z")
        val before = item.at(whenDue.minusSeconds(1), zone)
        assertFalse(before.notify)
        assertNull(before.due)
        assertEquals(whenDue, before.next)
        val later = whenDue.plusSeconds(900000)
        assertEquals("2026-03-28", item.at(later, zone).due)
        assertNull(item.at(later, zone).next)
        assertNull(item.copy(handled = "2026-03-28").at(later, zone).due)
        assertNull(first.copy(enabled = false).at(later, zone).next)
        assertNull(first.copy(enabled = false).at(later, zone).due)
    }

    @Test
    fun repeatedHourOnlyOnceAndNoDeliveryAfterClockRollback() {
        val firstHour = Instant.parse("2026-10-25T00:30:00Z")
        val again = firstHour.plusSeconds(3600)
        assertTrue(first.at(firstHour, zone).notify)
        val sent = first.copy(notified = "2026-10-25")
        assertFalse(sent.at(again, zone).notify)
        assertFalse(sent.at(firstHour.minusSeconds(6000), zone).notify)
        assertEquals(Instant.parse("2026-10-26T01:30:00Z"), sent.at(again, zone).next)
    }

    @Test
    fun emptyNameAndInvalidDatesRejected() {
        for (bad in listOf("", " ", "a".repeat(201))) {
            assertThrows(IllegalArgumentException::class.java) { first.copy(name = bad) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            first.copy(start = "2026-02-30T12:00")
        }
    }
}
