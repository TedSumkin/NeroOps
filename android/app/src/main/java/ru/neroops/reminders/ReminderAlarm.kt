package ru.neroops.reminders

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.os.Build
import android.util.AtomicFile
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.neroops.MainActivity
import ru.neroops.NeroApp
import ru.neroops.R
import ru.neroops.data.local.Profile
import ru.neroops.data.local.Vault
import ru.neroops.data.remote.wire

class ReminderStore(private val context: Context) {
    fun file(id: String) = context.noBackupFilesDir.resolve("reminders-$id")

    fun read(id: String): List<Reminder> {
        val target = file(id)
        if (!target.exists()) return emptyList()
        val sealed = AtomicFile(target).readFully().decodeToString()
        return wire.decodeFromString(Vault.open("reminders.$id", sealed))
    }

    fun write(id: String, entries: List<Reminder>) {
        val encrypted = Vault.seal("reminders.$id", wire.encodeToString(entries))
        val file = AtomicFile(file(id))
        val stream = file.startWrite()
        try {
            stream.write(encrypted.toByteArray())
            file.finishWrite(stream)
        } catch (failure: Exception) {
            file.failWrite(stream)
            throw failure
        }
    }
}

private const val CHANNEL = "neroops-medication"
private const val NOTICE = 1318
private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

class ReminderReceiver : BroadcastReceiver() {
    companion object {
        const val ALARM = "ru.neroops.REMINDER_ALARM"

        fun accepts(action: String?) =
            when (action) {
                ALARM,
                Intent.ACTION_BOOT_COMPLETED,
                Intent.ACTION_TIME_CHANGED,
                Intent.ACTION_TIMEZONE_CHANGED,
                Intent.ACTION_MY_PACKAGE_REPLACED -> true
                else -> false
            }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (!accepts(intent.action)) return
        val result = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                (context.applicationContext as NeroApp).reminders.refresh()
            } finally {
                result.finish()
            }
        }
    }
}

class ReminderAlarm(private val app: NeroApp) {
    private val mutex = Mutex()
    private val storage = ReminderStore(app)
    private val announcements = app.getSystemService(NotificationManager::class.java)
    private val alarms = app.getSystemService(AlarmManager::class.java)
    private val alarm =
        PendingIntent.getBroadcast(
            app,
            NOTICE,
            Intent(app, ReminderReceiver::class.java).setAction(ReminderReceiver.ALARM),
            FLAGS,
        )

    fun monitor(scope: CoroutineScope) = scope.launch {
        var initial = true
        app.store.dao
            .watchActive()
            .map { it?.session }
            .distinctUntilChanged()
            .collect {
                if (!initial) announcements.cancel(NOTICE)
                initial = false
                refresh()
            }
    }

    suspend fun refresh() {
        try {
            update(null)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            // No names or times in logs. An I/O failure is surfaced by the diary on open.
        }
    }

    fun allowed(): Boolean =
        announcements.areNotificationsEnabled() &&
            announcements.getNotificationChannel(CHANNEL)?.importance !=
                NotificationManager.IMPORTANCE_NONE

    private fun show(): Boolean {
        if (
            !allowed() ||
                (Build.VERSION.SDK_INT >= 33 &&
                    app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                        PackageManager.PERMISSION_GRANTED)
        )
            return false
        announcements.createNotificationChannel(
            NotificationChannel(CHANNEL, "Напоминания", NotificationManager.IMPORTANCE_DEFAULT)
        )
        val open =
            PendingIntent.getActivity(
                app,
                NOTICE,
                Intent(app, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                FLAGS,
            )
        val notice =
            Notification.Builder(app, CHANNEL)
                .setSmallIcon(R.drawable.ic_reminder)
                .setContentTitle("NeroOps")
                .setContentText("Откройте дневник и проверьте напоминание.")
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setAutoCancel(true)
                .setContentIntent(open)
                .build()
        announcements.notify(NOTICE, notice)
        return true
    }

    /** Only one wakeup for the active profile. Never put the drug or identity in an intent. */
    suspend fun update(
        expected: Profile?,
        change: ((List<Reminder>) -> List<Reminder>)? = null,
    ): List<Reminder> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val active = app.store.dao.active()?.takeIf { it.secret != null && app.serves(it) }
                if (expected != null) check(active?.session == expected.session)
                if (active == null) {
                    alarms.cancel(alarm)
                    announcements.cancel(NOTICE)
                    return@withLock emptyList()
                }
                val existing = storage.read(active.id)
                val entries = change?.invoke(existing) ?: existing
                val now = Instant.now()
                val zone = ZoneId.systemDefault()
                val states = entries.map { it.at(now, zone) }
                val next = states.mapNotNull { it.next }.minOrNull()
                check(app.store.dao.active()?.session == active.session)
                if (change != null) storage.write(active.id, entries)
                if (next == null) alarms.cancel(alarm)
                else
                    alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.toEpochMilli(), alarm)
                if (states.none { it.due != null }) announcements.cancel(NOTICE)
                if (states.any { it.notify } && show()) {
                    val sent = entries.mapIndexed { i, entry ->
                        if (states[i].notify) entry.copy(notified = states[i].due) else entry
                    }
                    storage.write(active.id, sent)
                    sent
                } else entries
            }
        }
}
