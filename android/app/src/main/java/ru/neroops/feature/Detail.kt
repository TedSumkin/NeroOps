package ru.neroops.feature

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import ru.neroops.DiaryState
import ru.neroops.DiaryViewModel
import ru.neroops.data.local.*
import ru.neroops.data.remote.*

private data class DetailDecision(val action: String, val entry: Entry, val operation: Operation?)

@Composable
private fun EntryBody(entry: Entry, p: Profile, title: String) {
    SheetCard {
        Text(title, style = MaterialTheme.typography.titleMedium)
        val time = entry.local(p)
        Hint("${time.format(dayFormat)} · ${time.format(clockFormat)} · ${p.zone}")
        for ((label, value) in entry.details(p.zone)) {
            Column {
                Hint(label)
                Text(value)
            }
        }
        if (!entry.note.isNullOrBlank()) Text(entry.note)
        if (entry.type !in kinds) Hint("Неизвестный тип события. Доступен только просмотр.")
        if (entry.attachments.isNotEmpty()) Hint(entry.attachments.joinToString { it.filename })
    }
}

@Composable
fun Detail(
    p: Profile,
    state: DiaryState,
    entry: Entry,
    model: DiaryViewModel,
    back: () -> Unit,
    edit: (Operation?) -> Unit,
    signIn: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val op = state.operations.firstOrNull { it.target == entry.id && it.afterId == null }
    val waiting = state.files.filter { it.parent == entry.id }
    val canChange = p.writable && op == null && entry.type in kinds
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var decision by remember(entry.id) { mutableStateOf<DetailDecision?>(null) }

    fun confirm(action: String) {
        decision = DetailDecision(action, entry, op)
    }

    fun act(block: suspend () -> Unit) {
        if (busy) return
        error = null
        busy = true
        scope.launch {
            try {
                block()
            } catch (e: Exception) {
                error = uiError(e)
            } finally {
                busy = false
            }
        }
    }

    decision?.let { choice ->
        val (title, description, label) =
            when (choice.action) {
                "delete" ->
                    Triple(
                        "Удалить событие?",
                        "После отправки запись и её вложения исчезнут из дневника на всех устройствах.",
                        "Удалить",
                    )
                "accept" ->
                    Triple(
                        "Принять версию сервера?",
                        "Локальные изменения и неотправленные вложения этой записи будут удалены.",
                        "Принять",
                    )
                "copy" ->
                    Triple(
                        "Создать отдельную запись?",
                        "Текст и ожидающие отправки файлы попадут в копию. Уже загруженные вложения останутся у исходной записи.",
                        "Создать копию",
                    )
                else ->
                    Triple(
                        "Удалить файл?",
                        "После синхронизации файл будет удалён из дневника.",
                        "Удалить",
                    )
            }
        ConfirmDialog(title, description, label, { decision = null }) {
            decision = null
            act {
                when (choice.action) {
                    "delete" -> {
                        model.remove(p, choice.entry)
                        back()
                    }
                    "accept",
                    "copy" -> {
                        model.decide(p, checkNotNull(choice.operation), choice.action == "copy")
                        back()
                    }
                    else -> model.remove(p, choice.entry, choice.action)
                }
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        ScreenTitle(kinds[entry.type]?.label ?: entry.type, back) {
            if (canChange)
                IconButton(onClick = { edit(null) }) { Icon(Icons.Default.Edit, "Редактировать") }
        }
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 17.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (p.halted || !p.writable) SyncNotice(p, state, { act { model.retry(p) } }, signIn)
            EntryBody(entry, p, if (op != null) "На телефоне" else "Сохранено")
            if (op != null)
                SheetCard {
                    Text(op.status(), style = MaterialTheme.typography.titleMedium)
                    if (op.message != null) FailureText(op.message)
                    when (op.kind) {
                        Change.DELETE -> Hint("Ожидает удаления из дневника")
                        Change.DELETE_FILE -> Hint("Ожидает удаления вложения")
                        Change.UPLOAD -> {
                            val sent = entry.attachments.size
                            Hint(
                                "Запись сохранена. Файлов на сервере — $sent из ${sent + waiting.size}"
                            )
                        }
                        else -> Unit
                    }
                    waiting.forEach { Hint("${it.name} · ${it.size / 1024} КиБ") }
                    if (
                        op.phase == Phase.RETRY ||
                            op.phase == Phase.MANUAL ||
                            op.phase == Phase.PENDING
                    ) {
                        OutlinedButton(
                            onClick = { act { model.retry(p, entry.id) } },
                            enabled = !busy,
                        ) {
                            Text("Повторить отправку")
                        }
                    }
                    if (op.phase == Phase.INVALID && op.kind in setOf(Change.CREATE, Change.EDIT)) {
                        ActionButton("Исправить запись", !busy) { edit(op) }
                    }
                    if (op.phase == Phase.INVALID && op.kind == Change.UPLOAD) {
                        Hint("Выберите один файл для замены.")
                        FilePicker(0, busy) { uris ->
                            if (uris.isNotEmpty()) act { model.attach(p, entry, uris, op) }
                        }
                    }
                }
            if (op != null && op.phase in setOf(Phase.CONFLICT, Phase.INVALID)) {
                val remote = op.remote?.let { wire.decodeFromString<Entry>(it) }
                if (remote != null) EntryBody(remote, p, "На сервере")
                else if (op.phase == Phase.CONFLICT)
                    Hint("Серверный вариант удалён или пока недоступен.")
                if (op.phase == Phase.CONFLICT && p.writable && entry.type in kinds)
                    ActionButton("Сохранить отдельной записью", !busy) { confirm("copy") }
                OutlinedButton(
                    onClick = { confirm("accept") },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        if (op.phase == Phase.INVALID) "Отменить локальные изменения"
                        else "Принять версию сервера"
                    )
                }
            }
            if (error != null) FailureText(error!!)
            if (entry.attachments.isNotEmpty())
                SheetCard {
                    Text("Вложения", style = MaterialTheme.typography.titleMedium)
                    entry.attachments.forEach { file ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(
                                modifier = Modifier.weight(1f),
                                enabled = !busy,
                                onClick = {
                                    act { context.startActivity(model.viewFile(p, file)) }
                                },
                            ) {
                                Text(file.filename)
                            }
                            if (canChange)
                                IconButton(onClick = { confirm(file.id) }, enabled = !busy) {
                                    Icon(Icons.Default.Delete, "Удалить файл ${file.filename}")
                                }
                        }
                    }
                }
            if (canChange) {
                FilePicker(entry.attachments.size, busy) { uris ->
                    if (uris.isNotEmpty()) act { model.attach(p, entry, uris) }
                }
                TextButton(onClick = { confirm("delete") }, enabled = !busy) {
                    Text(
                        "Удалить запись",
                        color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
            Spacer(Modifier.height(15.dp))
        }
    }
}
