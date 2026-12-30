package ru.neroops.reminders

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.os.Build
import android.util.AtomicFile
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import java.time.Clock
import java.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.neroops.MainActivity
import ru.neroops.NeroApp
import ru.neroops.R
import ru.neroops.data.local.Profile
import ru.neroops.data.local.Vault
import ru.neroops.data.local.emailExpiry
import ru.neroops.data.local.expired
import ru.neroops.data.remote.wire

interface ReminderStorage {
    fun read(id: String): List<Reminder>
    fun write(id: String, entries: List<Reminder>)
}

class ReminderStore(private val context: Context) : ReminderStorage {
    fun file(id: String) = context.noBackupFilesDir.resolve("reminders-$id")

    override fun read(id: String): List<Reminder> {
        val target = file(id)
        if (!target.exists()) return emptyList()
        val sealed = AtomicFile(target).readFully().decodeToString()
        return wire.decodeFromString(Vault.open("reminders.$id", sealed))
    }

    override fun write(id: String, entries: List<Reminder>) {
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
        val app = context.applicationContext as NeroApp
        val result = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            dispatchReminder(
                refresh = { if (app.awaitStorage()) app.reminders.refresh() },
                enqueue = {
                    WorkManager.getInstance(app)
                        .enqueueUniqueWork(
                            "neroops.reminder.refresh",
                            ExistingWorkPolicy.APPEND_OR_REPLACE,
                            OneTimeWorkRequestBuilder<ReminderRefreshWorker>().build(),
                        )
                        .await()
                },
                finish = result::finish,
            )
        }
    }
}

/** No network constraint or diary data. Resolve the active profile after migration. */
class ReminderRefreshWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as NeroApp
        if (!app.awaitStorage()) return Result.failure()
        app.reminders.refresh()
        return Result.success()
    }
}

interface ReminderDevice {
    fun schedule(next: Instant?)
    fun cancelNotice()
    fun allowed(): Boolean
    fun show(): Boolean
}

private class AndroidReminders(private val app: NeroApp) : ReminderDevice {
    private val announcements = app.getSystemService(NotificationManager::class.java)
    private val alarms = app.getSystemService(AlarmManager::class.java)
    private val alarm =
        PendingIntent.getBroadcast(
            app,
            NOTICE,
            Intent(app, ReminderReceiver::class.java).setAction(ReminderReceiver.ALARM),
            FLAGS,
        )

    override fun schedule(next: Instant?) {
        if (next == null) alarms.cancel(alarm)
        else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.toEpochMilli(), alarm)
    }

    override fun cancelNotice() = announcements.cancel(NOTICE)

    override fun allowed(): Boolean =
        announcements.areNotificationsEnabled() &&
            announcements.getNotificationChannel(CHANNEL)?.importance !=
                NotificationManager.IMPORTANCE_NONE

    override fun show(): Boolean {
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
}

class ReminderAlarm(
    private val current: suspend () -> Profile?,
    private val profiles: Flow<Profile?>,
    private val storage: ReminderStorage,
    private val device: ReminderDevice,
    private val clock: () -> Clock = { Clock.systemDefaultZone() },
) {
    constructor(app: NeroApp) : this(
        { app.store.dao.active()?.takeIf(app::serves) },
        app.store.dao.watchActive().map { it?.takeIf(app::serves) },
        ReminderStore(app),
        AndroidReminders(app),
    )

    private val mutex = Mutex()
    // Only access under mutex. Room may emit a session after its screen already refreshed.
    private var noticeSession: String? = null

    fun allowed() = device.allowed()

    private fun Profile.eligible() =
        takeIf { it.active && it.secret != null && !it.expired(clock().instant().epochSecond) }

    fun monitor(scope: CoroutineScope) = scope.launch {
        profiles
            // A 401 can erase the credential without changing the session identifier.
            .map { it?.eligible()?.session }
            .distinctUntilChanged()
            .collect { refresh() }
    }

    suspend fun refresh() {
        try {
            update(null)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            // No names or times in logs. An I/O failure is surfaced by the diary on open.
        }
    }

    /** Only one wakeup for the active profile. Never put the drug or identity in an intent. */
    suspend fun update(
        expected: Profile?,
        change: ((List<Reminder>) -> List<Reminder>)? = null,
    ): List<Reminder> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val active = current()?.eligible()
                if (active == null) {
                    device.schedule(null)
                    device.cancelNotice()
                    noticeSession = null
                    check(expected == null)
                    return@withLock emptyList()
                }
                if (expected != null) check(active.session == expected.session)
                if (noticeSession != null && noticeSession != active.session) device.cancelNotice()
                noticeSession = active.session
                val existing = storage.read(active.id)
                val entries = change?.invoke(existing) ?: existing
                val local = clock()
                val now = local.instant()
                val states = entries.map { it.at(now, local.zone) }
                val next = states.mapNotNull { it.next }.minOrNull()
                check(current()?.eligible()?.session == active.session)
                if (change != null) storage.write(active.id, entries)
                val due = states.any { it.due != null }
                val expiry = active.emailExpiry()?.let { Instant.ofEpochSecond(it) }
                // Clear a visible notification at session expiry, even for a one-off dose.
                device.schedule(
                    if (due && expiry != null && (next == null || expiry < next)) expiry else next
                )
                if (!due) device.cancelNotice()
                if (states.any { it.notify } && device.show()) {
                    val sent = entries.mapIndexed { i, entry ->
                        if (states[i].notify) entry.copy(notified = states[i].due) else entry
                    }
                    storage.write(active.id, sent)
                    sent
                } else entries
            }
        }
}
