package ru.neroops

import java.time.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import ru.neroops.data.local.Profile
import ru.neroops.data.remote.wire
import ru.neroops.feature.Dose
import ru.neroops.reminders.*

class ReminderAlarmTest {
    private val p = Profile("id", "host", "test", "pet", "", "", "UTC", true, "test")
    private val active = MutableStateFlow<Profile?>(p)
    private val whenDue = Instant.parse("2030-05-05T12:00:00Z")
    private var now = whenDue.minusSeconds(60)
    private val row = Reminder("one", "А", "2030-05-05T12:00", true)
    private var entries = listOf(row)
    private var wakeup: Instant? = null
    private var visible = false
    private var allowed = true
    private var sent = 0

    private fun scheduler() =
        ReminderAlarm(
            { active.value },
            active,
            object : ReminderStorage {
                override fun read(id: String): List<Reminder> {
                    assertEquals(p.id, id)
                    return entries
                }

                override fun write(id: String, entries: List<Reminder>) {
                    assertEquals(p.id, id)
                    this@ReminderAlarmTest.entries = entries
                }
            },
            object : ReminderDevice {
                override fun schedule(next: Instant?) { wakeup = next }
                override fun cancelNotice() { visible = false }
                override fun allowed() = allowed
                override fun show(): Boolean {
                    if (!allowed) return false
                    visible = true
                    sent++
                    return true
                }
            },
            { Clock.fixed(now, ZoneOffset.UTC) },
        )

    @Test
    fun scheduledAfterRestartNotifiesOnceAndCancelsOnDisable() = runBlocking {
        scheduler().refresh()
        assertEquals(whenDue, wakeup)
        assertEquals(0, sent)
        wakeup = null
        scheduler().refresh()
        assertEquals(whenDue, wakeup)
        now = whenDue
        allowed = false
        scheduler().refresh()
        assertEquals(0, sent)
        assertNull(entries.single().notified)
        allowed = true
        scheduler().refresh()
        scheduler().refresh()
        assertEquals(1, sent)
        assertTrue(visible)
        assertEquals(whenDue.plusSeconds(86400), wakeup)
        scheduler().update(p) { listOf(it.single().copy(enabled = false)) }
        assertNull(wakeup)
        assertFalse(visible)
    }

    @Test
    fun signOutAndUnauthorizedWithUnchangedSessionBothCancelDelivery() = runBlocking {
        now = whenDue
        for (revoked in listOf(null, p.copy(secret = null))) {
            active.value = p
            entries = listOf(row)
            val job = scheduler().monitor(this)
            try {
                withTimeout(3000) { while (!visible) delay(10) }
                assertNotNull(wakeup)
                active.value = revoked
                withTimeout(3000) { while (visible || wakeup != null) delay(10) }
                scheduler().refresh()
                assertFalse(visible)
                assertNull(wakeup)
            } finally { job.cancelAndJoin() }
        }
    }

    @Test
    fun expiryPreventsDeliveryEvenWhenTheActivityIsClosed() = runBlocking {
        active.value = p.copy(secret = "mail:${whenDue.epochSecond}:test")
        scheduler().refresh()
        now = whenDue
        scheduler().refresh()
        assertNull(wakeup)
        assertEquals(0, sent)
        assertNull(entries.single().notified)
    }

    @Test
    fun renamingStartedDailySchedulePreservesDisabledAndDeliveryState() {
        val paused = row.copy(enabled = false, notified = "2030-05-05", handled = "2030-05-05")
        val later = Clock.fixed(whenDue.plusSeconds(600), ZoneOffset.UTC)
        assertEquals(paused.copy(name = "Б"), paused.edited("Б", row.start, true, later))
        val moved = paused.edited("Б", "2030-05-06T12:00", true, later)
        assertFalse(moved.enabled)
        assertNull(moved.notified)
        assertNull(moved.handled)
        assertThrows(IllegalArgumentException::class.java) {
            row.copy(id = "").edited("А", row.start, true, later)
        }
    }

    @Test
    fun restoredDoseBelongsToOneSessionAndDay() {
        val saved = wire.encodeToString(Dose(p.session, row.id, row.name, "2030-05-05"))
        assertFalse(saved.contains(row.name))
        val restored = requireNotNull(Dose.restore(p.session, saved))
        assertNull(Dose.restore("unrelated", saved))
        val today = Clock.fixed(whenDue, ZoneOffset.UTC)
        assertEquals("2030-05-05", restored.handle(entries, row.name, today).single().handled)
        assertEquals(entries, restored.handle(entries, "Б", today))
        assertEquals(
            entries,
            restored.handle(entries, row.name, Clock.offset(today, Duration.ofDays(1))),
        )
    }
}
