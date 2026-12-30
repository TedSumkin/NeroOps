package ru.neroops

import java.time.*
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import ru.neroops.data.local.Profile
import ru.neroops.reminders.*

class ReminderSessionTest {
    @Test
    fun delayedProfileObservationCannotDismissTheNewSessionsNotice() = runBlocking {
        val first = Profile("a", "host", "test", "pet", "", "", "UTC", true, "test")
        val second = first.copy(id = "b", session = "second")
        var active = first
        val due = Reminder("one", "A", "2030-05-05T12:00", false)
        val rows = mutableMapOf(first.id to listOf(due), second.id to listOf(due))
        var visible = false
        var sent = 0
        var cancellations = 0
        lateinit var scheduler: ReminderAlarm
        val profiles = flow {
            emit(first)
            assertTrue(visible)
            active = second
            // The new Today screen refreshes before Room emits the change.
            scheduler.update(second)
            assertTrue(visible)
            assertEquals("2030-05-05", rows.getValue(second.id).single().notified)
            emit(second)
        }
        scheduler = ReminderAlarm(
            { active },
            profiles,
            object : ReminderStorage {
                override fun read(id: String) = rows.getValue(id)
                override fun write(id: String, entries: List<Reminder>) { rows[id] = entries }
            },
            object : ReminderDevice {
                override fun schedule(next: Instant?) {}
                override fun cancelNotice() {
                    if (visible) cancellations++
                    visible = false
                }
                override fun allowed() = true
                override fun show(): Boolean {
                    sent++
                    visible = true
                    return true
                }
            },
            { Clock.fixed(Instant.parse("2030-05-05T12:01:00Z"), ZoneOffset.UTC) },
        )
        scheduler.monitor(this).join()
        assertTrue(visible)
        assertEquals(1, cancellations)
        assertEquals(2, sent)
    }
}
