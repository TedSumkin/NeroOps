package ru.neroops

import android.content.Intent
import org.junit.Assert.*
import org.junit.Test
import ru.neroops.reminders.ReminderReceiver

class ReminderReceiverTest {
    @Test
    fun dispatchOnlyExplicitAlarmOrExpectedSystemEvents() {
        assertFalse(ReminderReceiver.accepts(null))
        assertFalse(ReminderReceiver.accepts("android.intent.action.SEND"))
        assertTrue(ReminderReceiver.accepts(ReminderReceiver.ALARM))
        assertTrue(ReminderReceiver.accepts(Intent.ACTION_BOOT_COMPLETED))
        assertTrue(ReminderReceiver.accepts(Intent.ACTION_TIME_CHANGED))
        assertTrue(ReminderReceiver.accepts(Intent.ACTION_TIMEZONE_CHANGED))
        assertTrue(ReminderReceiver.accepts(Intent.ACTION_MY_PACKAGE_REPLACED))
    }
}
