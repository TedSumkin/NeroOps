package ru.neroops.feature

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.*
import ru.neroops.DiaryViewModel
import ru.neroops.data.local.Profile
import ru.neroops.data.local.Vault
import ru.neroops.data.remote.*

fun appendExercise(commands: String, name: String): String {
    if (commands.lines().any { it.trim() == name }) return commands
    return if (commands.isBlank()) name else commands.trimEnd() + "\n" + name
}

private class ExerciseCache(context: Context, val profile: Profile) {
    private val prefs = context.getSharedPreferences("exercise-cache", Context.MODE_PRIVATE)
    private val key = "exercises." + profile.id

    suspend fun read(): List<Exercise>? =
        withContext(Dispatchers.IO) {
            runCatching {
                val sealed = prefs.getString(profile.id, null) ?: return@withContext null
                wire.decodeFromString<List<Exercise>>(Vault.open(key, sealed)).onEach {
                    it.checkedFor(profile.petId)
                }
            }
                .getOrNull()
        }

    suspend fun write(items: List<Exercise>) =
        withContext(Dispatchers.IO) {
            runCatching {
                val encrypted = Vault.seal(key, wire.encodeToString(items))
                prefs.edit().putString(profile.id, encrypted).apply()
            }
                .isSuccess
        }
}

@Composable
fun ExerciseButton(p: Profile, model: DiaryViewModel, select: ((String) -> Unit)? = null) {
    var show by rememberSaveable(p.id) { mutableStateOf(false) }
    OutlinedButton(onClick = { show = true }) { Text("Упражнения") }
    if (show) {
        key(p.id, p.session) {
            ExerciseList(p, model, select, dismiss = { show = false })
        }
    }
}

@Composable
private fun ExerciseList(
    p: Profile,
    model: DiaryViewModel,
    select: ((String) -> Unit)?,
    dismiss: () -> Unit,
) {
    val context = LocalContext.current
    val browser = LocalUriHandler.current
    val cache = remember { ExerciseCache(context.applicationContext, p) }
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf<List<Exercise>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var online by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var draft by rememberSaveable { mutableStateOf<String?>(null) }
    var name by rememberSaveable { mutableStateOf("") }
    var links by rememberSaveable { mutableStateOf("") }
    var remove by remember { mutableStateOf<Exercise?>(null) }
    fun edit(row: Exercise?) {
        draft = row?.let { wire.encodeToString(it) } ?: ""
        name = row?.name.orEmpty()
        links = row?.videos?.joinToString("\n").orEmpty()
        error = null
    }
    fun back() {
        if (busy) return
        if (draft != null) {
            draft = null
            refresh++
        } else dismiss()
    }
    LaunchedEffect(refresh) {
        online = false
        error = null
        busy = true
        try {
            val api = model.session(p)
            val items = api.exercises().checkedBody().onEach { it.checkedFor(p.petId) }
            rows = items
            online = true
            if (!cache.write(items)) error = "Не удалось обновить сохранённую копию."
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            rows = cache.read()
            error =
                if (rows == null) "Справочник недоступен. " + uiError(e)
                else "Сохранённая копия. Для изменений нужна связь с сервером."
        } finally {
            busy = false
        }
    }
    fun save(deleting: Exercise? = null) {
        if (busy || !online || !p.writable) return
        busy = true
        error = null
        scope.launch {
            try {
                val body = if (deleting == null) exerciseDraft(p.petId, name, links) else null
                val current =
                    deleting
                        ?: draft
                            ?.takeIf { it.isNotEmpty() }
                            ?.let { wire.decodeFromString<Exercise>(it) }
                val api = model.session(p)
                val saved =
                    when {
                        deleting != null -> {
                            api.removeExercise(deleting.id, "\"${deleting.version}\"").checkStatus()
                            null
                        }
                        current == null -> api.addExercise(requireNotNull(body)).checkedBody()
                        else ->
                            api.updateExercise(
                                    current.id,
                                    "\"${current.version}\"",
                                    requireNotNull(body),
                                )
                                .checkedBody()
                    }?.checkedFor(p.petId)
                val next = rows.orEmpty().filterNot { it.id == current?.id } + listOfNotNull(saved)
                rows = next
                draft = null
                if (!cache.write(next)) error = "Не удалось обновить сохранённую копию."
            } catch (e: Exception) {
                error =
                    when ((e as? ApiProblem)?.code) {
                        409 -> "Упражнение с таким названием уже есть."
                        404,
                        412 ->
                            "Данные изменились. Скопируйте свои правки и заново откройте упражнение."
                        else -> uiError(e)
                    }
            } finally {
                busy = false
            }
        }
    }
    Dialog(
        onDismissRequest = ::back,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(Modifier.fillMaxSize()) {
            Column(
                Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(horizontal = 16.dp)
            ) {
                ScreenTitle("Упражнения", ::back)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                Column(
                    Modifier.verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    error?.let { FailureText(it) }
                    if (!online && !busy) {
                        OutlinedButton(onClick = { refresh++ }) { Text("Обновить") }
                    }
                    if (draft != null) {
                        OutlinedTextField(
                            name,
                            { name = it },
                            Modifier.fillMaxWidth(),
                            enabled = !busy,
                            singleLine = true,
                            label = { Text("Название упражнения") },
                        )
                        OutlinedTextField(
                            links,
                            { links = it },
                            Modifier.fillMaxWidth(),
                            enabled = !busy,
                            minLines = 3,
                            label = { Text("Ссылки на видео") },
                        )
                        Hint("До 10 ссылок HTTPS, каждая с новой строки")
                        Button(onClick = { save() }, enabled = online && !busy && p.writable) {
                            Text("Сохранить упражнение")
                        }
                        TextButton(onClick = ::back, enabled = !busy) { Text("Отмена") }
                    } else {
                        if (rows?.isEmpty() == true) Hint("Упражнений пока нет")
                        if (select != null)
                            Hint("Выберите команду для тренировки. Справочник доступен в профиле.")
                        if (select == null && p.writable) {
                            Button(onClick = { edit(null) }, enabled = online && !busy) {
                                Text("Добавить упражнение")
                            }
                        }
                        for (item in rows.orEmpty()) {
                            SheetCard {
                                if (select == null)
                                    Text(item.name, style = MaterialTheme.typography.titleMedium)
                                else
                                    OutlinedButton(
                                        onClick = {
                                            select(item.name)
                                            dismiss()
                                        }
                                    ) {
                                        Text(item.name)
                                    }
                                item.videos.forEachIndexed { index, video ->
                                    val host = videoHost(video) ?: return@forEachIndexed
                                    TextButton(
                                        onClick = {
                                            try {
                                                browser.openUri(video)
                                            } catch (_: IllegalArgumentException) {
                                                error = "Не удалось открыть видео."
                                            }
                                        }
                                    ) {
                                        Text("Видео ${index + 1} · $host ↗")
                                    }
                                }
                                if (select == null && p.writable) {
                                    Row {
                                        TextButton(
                                            onClick = { edit(item) },
                                            enabled = online && !busy,
                                        ) {
                                            Text("Изменить")
                                        }
                                        TextButton(
                                            onClick = { remove = item },
                                            enabled = online && !busy,
                                        ) {
                                            Text("Удалить")
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
    }
    remove?.let { item ->
        ConfirmDialog(
            "Удалить упражнение?",
            "«${item.name}» исчезнет из справочника. Сохранённые тренировки останутся без изменений.",
            "Удалить",
            { remove = null },
        ) {
            remove = null
            save(item)
        }
    }
}
