package ru.neroops

import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test
import ru.neroops.data.remote.*
import ru.neroops.feature.*

class ReportsTest {
    private val diary = wire.decodeFromString<Bootstrap>(sampleJson())
    private val day = LocalDate.parse("2040-01-10")
    private val moscow = ZoneId.of(diary.timezone)

    @Test
    fun localCalendarCountsEpisodesAndOnlyScoresDefinedByTheApi() {
        val summary = localSummary(diary.recent_entries, day, day, moscow)
        assertEquals(9, summary.total_entries)
        assertEquals(1, summary.counts_by_type["symptom"])
        assertEquals(mapOf("ears" to 3), summary.symptom_counts)
        assertEquals(3.0, summary.average_scores["energy"]!!, 0.001)
        assertEquals(5.0, summary.average_scores["walk_energy"]!!, 0.001)
        assertEquals(3.0, summary.average_scores["walk_quality"]!!, 0.001)
        assertNull(summary.average_scores["quality"])
        assertNull(summary.average_scores["severity"])
        assertEquals(28.4, summary.weight_series.single().weight_kg, 0.001)
        assertEquals(listOf(DailyCount("2040-01-10", 9)), summary.daily_counts)
        assertEquals(
            0,
            localSummary(diary.recent_entries, day, day, ZoneId.of("America/Chicago")).total_entries,
        )
        assertEquals(0, localSummary(emptyList(), day, day, moscow).total_entries)
    }

    @Test
    fun emptyPeriodsDoNotImplyConfirmedSymptomFreeDaysOrAChange() {
        val empty = localSummary(emptyList(), day, day, moscow)
        assertNull(displayFreeDays(empty, 1, null, local = true))
        val partial = localSummary(diary.recent_entries, day, day, moscow)
        assertNull(displayFreeDays(partial, 1, null, local = false))
        assertEquals(1L, displayFreeDays(partial, 1, null, local = true))
        assertFalse(RecordedDays(0, 1).canCompare)
        assertFalse(RecordedDays(1, 0).canCompare)
        assertTrue(RecordedDays(1, 1).canCompare)
    }

    @Test
    fun missingDaysUseCalendarCoverageAndKeepAnUnknownPeriodDistinctFromZero() {
        val summary = localSummary(diary.recent_entries, day, day.plusDays(6), moscow)
        assertEquals(6, missingDayCount(7, summary.daily_counts.size))
        assertEquals(7, missingDayCount(7, 0))
        assertEquals(0, missingDayCount(7, 7))
        assertEquals(0, missingDayCount(1, 1))
        assertNull(missingDayCount(7, null))
        assertNull(missingDayCount(7, 8))
        assertNull(missingDayCount(7, -1))
    }

    @Test
    fun rejectDifferentCoverageBeforeShowingOrCachingServerAnalysis() {
        val empty = localSummary(emptyList(), day, day, moscow)
        val filled = localSummary(diary.recent_entries, day, day, moscow)
        assertTrue(empty.matchesCoverage(RecordedDays(0, 1)))
        assertTrue(filled.matchesCoverage(RecordedDays(1, 0)))
        assertFalse(empty.matchesCoverage(RecordedDays(1, 1)))
        assertFalse(filled.matchesCoverage(RecordedDays(0, 1)))
        assertFalse(filled.matchesCoverage(RecordedDays(2, 1)))
        assertFalse(filled.copy(daily_counts = emptyList()).matchesCoverage(RecordedDays(0, 1)))
        assertTrue(filled.matchesCoverage(null)) // Legacy server
    }

    @Test
    fun lateReportCannotReplaceAnotherDayOrAnotherProfile() {
        val first = periodKey("profile", day, day, moscow)
        val previous = periodKey("profile", day.minusDays(1), day, moscow)
        val other = periodKey("other", day, day, moscow)
        assertNotEquals(first, previous)
        assertNotEquals(first, other)
        assertNotEquals(first, periodKey("profile", day, day, ZoneId.of("UTC")))
        val results = ReportRequests()
        val old = results.start(first)
        val current = results.start(previous)
        assertFalse(results.accepts(old))
        assertTrue(results.accepts(current))
        results.start(previous)
        assertFalse(results.accepts(current))
    }
}
