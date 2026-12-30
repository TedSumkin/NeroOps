package ru.neroops.feature

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.*
import ru.neroops.NeroApp
import ru.neroops.data.local.Profile
import ru.neroops.data.remote.wire
import ru.neroops.reminders.*

@kotlinx.serialization.Serializable
data class Dose(
    val session: String,
    val id: String,
    @kotlinx.serialization.Transient val initialName: String = "",
    val day: String,
) {
    companion object {
        fun restore(session: String, saved: String) =
            wire.decodeFromString<Dose>(saved).takeIf { it.session == session }
    }

    fun handle(rows: List<Reminder>, name: String, clock: Clock = Clock.systemDefaultZone()) =
        rows.map { row ->
            if (row.id == id && row.name == name && row.at(clock.instant(), clock.zone).due == day)
                row.copy(handled = day)
            else row
        }
}

@Composable
private fun ReminderForm(item: Reminder, close: () -> Unit, save: suspend (Reminder) -> Boolean) {
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    val initial = LocalDateTime.parse(item.start)
    var title by remember { mutableStateOf(if (item.id.isEmpty()) "" else item.name) }
    var start by remember { mutableStateOf(initial) }
    var daily by remember { mutableStateOf(item.daily) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = { if (!saving) close() },
        title = { Text(if (item.id.isEmpty()) "Новое напоминание" else "Изменить напоминание") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    title,
                    { title = it },
                    singleLine = true,
                    label = { Text("Название препарата") },
                )
                Hint("По местному времени устройства")
                TimeField(
                    "Дата",
                    start.toLocalDate(),
                    { start = start.with(it) },
                    start.toLocalTime(),
                    { start = start.with(it) },
                )
                FilterChip(daily, { daily = !daily }, { Text("Ежедневно") })
                error?.let { FailureText(it) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !saving,
                onClick = submit@{
                    // A second click can arrive before Compose disables this button.
                    if (saving) return@submit
                    val updated = try {
                        item.edited(title, start.toString(), daily)
                    } catch (invalid: IllegalArgumentException) {
                        error = invalid.message
                        return@submit
                    }
                    saving = true
                    scope.launch {
                        if (save(updated)) close()
                        else {
                            saving = false
                            error = "Не удалось сохранить напоминание. Попробуйте ещё раз."
                        }
                    }
                },
            ) {
                Text("Сохранить напоминание")
            }
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = close) { Text("Отмена") }
        },
    )
}

@Composable
fun MedicationReminders(p: Profile, record: (Dose) -> Unit) {
    val context = LocalContext.current
    val scheduler = (context.applicationContext as NeroApp).reminders
    var open by rememberSaveable { mutableStateOf(false) }
    var draft by remember { mutableStateOf<Reminder?>(null) }
    var deleting by remember { mutableStateOf<Reminder?>(null) }
    var rows by remember { mutableStateOf(emptyList<Reminder>()) }
    var now by remember { mutableStateOf(Instant.now()) }
    var error by remember { mutableStateOf(false) }
    var granted by remember { mutableStateOf(scheduler.allowed()) }
    var asked by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    suspend fun sync(change: ((List<Reminder>) -> List<Reminder>)? = null) {
        try {
            rows = scheduler.update(p, change)
            granted = scheduler.allowed()
            now = Instant.now()
            error = false
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            error = true
        }
    }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            asked = true
            scope.launch { sync() }
        }
    LaunchedEffect(p.session) {
        while (true) {
            sync()
            delay(15000)
        }
    }
    val zone = ZoneId.systemDefault()
    val times =
        rows
            .map { it to it.at(now, zone) }
            .sortedWith(compareBy({ it.second.due == null }, { it.second.next ?: Instant.MAX }))
    val count = times.count { it.second.due != null }
    val format = DateTimeFormatter.ofPattern("dd.MM.yyyy · HH:mm")
    Column(Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = { open = !open }, modifier = Modifier.fillMaxWidth()) {
            Text("Напоминания о лекарствах")
        }
        if (error) FailureText("Не удалось обновить напоминания. Проверьте хранилище.")
        if (count > 0) Text("Пора проверить приём · $count")
        else
            times.firstOrNull()?.second?.next?.let {
                Hint("Ближайшее · " + it.atZone(zone).format(format))
            }
        if (open)
            SheetCard {
                Hint("Только на этом устройстве · $zone. Система может задержать уведомление.")
                if (!granted) {
                    Hint("Уведомления отключены. Напоминания видны в дневнике.")
                    val ask = Build.VERSION.SDK_INT >= 33 && !asked
                    OutlinedButton(
                        onClick = {
                            if (ask) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                            else
                                context.startActivity(
                                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                )
                        }
                    ) {
                        Text(if (ask) "Разрешить уведомления" else "Настройки уведомлений")
                    }
                }
                Button(
                    onClick = {
                        val start = LocalDateTime.now().plusHours(1).truncatedTo(ChronoUnit.MINUTES)
                        draft = Reminder("", "Новое", start.toString(), false)
                    }
                ) {
                    Text("Новое напоминание")
                }
                for ((item, state) in times) {
                    HorizontalDivider()
                    Text(item.name, style = MaterialTheme.typography.titleMedium)
                    Hint(
                        (if (item.daily) "Ежедневно" else "Однократно") +
                            " · " +
                            item.start.takeLast(5)
                    )
                    state.due?.let {
                        val dose = Dose(p.session, item.id, item.name, it)
                        Text("Напоминание за " + LocalDate.parse(it).format(dayFormat))
                        Button(onClick = { record(dose) }) { Text("Записать приём") }
                        TextButton(
                            onClick = { scope.launch { sync { dose.handle(it, item.name) } } }
                        ) {
                            Text("Скрыть без записи")
                        }
                    }
                    when {
                        !item.enabled -> Hint("Отключено")
                        state.next != null ->
                            Hint("Следующее · " + state.next.atZone(zone).format(format))
                        state.due == null -> Hint("Завершено")
                    }
                    TextButton(onClick = { draft = item }) { Text("Изменить напоминание") }
                    TextButton(
                        onClick = {
                            scope.launch {
                                sync { values ->
                                    values.map {
                                        if (it.id == item.id) it.copy(enabled = !item.enabled)
                                        else it
                                    }
                                }
                            }
                        }
                    ) {
                        Text(if (item.enabled) "Отключить" else "Включить")
                    }
                    TextButton(onClick = { deleting = item }) { Text("Удалить напоминание") }
                }
            }
    }
    draft?.let { original ->
        ReminderForm(original, { draft = null }) { saved ->
            sync { list ->
                // Keep a delivery that may have happened while the editor was open.
                if (original.id.isEmpty()) list + saved
                else list.map { row ->
                    when {
                        row.id != original.id -> row
                        row.id == saved.id -> row.copy(name = saved.name)
                        else -> saved.copy(enabled = row.enabled)
                    }
                }
            }
            !error
        }
    }
    deleting?.let { remove ->
        ConfirmDialog(
            "Удалить напоминание?",
            "Записи о приёмах останутся.",
            "Удалить",
            { deleting = null },
        ) {
            deleting = null
            scope.launch { sync { list -> list.filter { it.id != remove.id } } }
        }
    }
}
