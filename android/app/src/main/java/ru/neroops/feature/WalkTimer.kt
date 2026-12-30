package ru.neroops.feature

import androidx.compose.foundation.layout.*
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import ru.neroops.DiaryViewModel
import ru.neroops.data.local.Profile
import ru.neroops.data.local.WalkDraft

val walkTime: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM · HH:mm:ss")

@Composable
fun WalkTimer(profile: Profile, draft: WalkDraft?, model: DiaryViewModel) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var cancelling by remember(draft) { mutableStateOf(false) }
    fun act(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                action()
            } catch (e: Exception) {
                error = uiError(e)
            } finally {
                busy = false
            }
        }
    }

    if (draft == null) {
        Button(
            enabled = !busy,
            onClick = { act { model.startWalk(profile) } },
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            shape = MaterialTheme.shapes.medium,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ),
        ) {
            TypeMark("walk", 32.dp)
            Spacer(Modifier.width(8.dp))
            Text("Начать прогулку")
        }
        error?.let { FailureText(it) }
        return
    }
    SheetCard {
        val start = profile.local(draft.started).format(walkTime)
        if (draft.ended == null) {
            var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
            LaunchedEffect(draft.id) {
                while (true) {
                    now = System.currentTimeMillis()
                    delay(1000)
                }
            }
            val seconds = ((now - draft.started) / 1000).coerceAtLeast(0)
            Text(
                "Гуляем · ${seconds / 60} мин ${seconds % 60} с",
                style = MaterialTheme.typography.titleMedium,
            )
            Hint("Начало · $start")
            ActionButton("Завершить прогулку", !busy) { act { model.stopWalk(profile, draft) } }
        } else {
            var minutes by
                rememberSaveable(draft.id) { mutableStateOf(draft.suggestedMinutes().toString()) }
            Text("Прогулка завершена", style = MaterialTheme.typography.titleMedium)
            Hint("$start — ${profile.local(draft.ended).format(walkTime)}")
            if (draft.ended - draft.started > 86_400_000L)
                Hint("Прошло больше суток. Уточните длительность.")
            OutlinedTextField(
                value = minutes,
                onValueChange = {
                    minutes = it
                    error = null
                },
                enabled = !busy,
                singleLine = true,
                label = { Text("Длительность, мин") },
                modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
            ActionButton("Сохранить прогулку", !busy) {
                act { model.saveWalk(profile, draft, minutes.toIntOrNull() ?: 0) }
            }
        }
        error?.let { FailureText(it) }
        TextButton(enabled = !busy, onClick = { cancelling = true }) { Text("Отменить прогулку") }
    }
    if (cancelling) {
        ConfirmDialog(
            "Отменить прогулку?",
            "Время прогулки удалится без записи в дневник.",
            "Удалить",
            { cancelling = false },
        ) {
            cancelling = false
            act { model.discardWalk(profile, draft) }
        }
    }
}
