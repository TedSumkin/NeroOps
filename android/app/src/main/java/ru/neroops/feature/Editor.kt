package ru.neroops.feature

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.time.*
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.*
import ru.neroops.DiaryViewModel
import ru.neroops.data.local.*
import ru.neroops.data.remote.*

fun uiError(error: Exception): String =
    when (error) {
        is CancellationException -> throw error
        is IllegalArgumentException -> error.message ?: "Проверьте поля формы"
        is ApiProblem -> error.message ?: BAD_DATA
        else -> failure(error).message ?: "Ошибка сохранения"
    }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FieldBox(field: Field, value: String, invalid: Boolean, update: (String) -> Unit) {
    val label = field.label + if (field.required) " *" else ""
    when (field.input) {
        Input.CHOICE,
        Input.SCORE -> {
            val options =
                if (field.input == Input.CHOICE) field.options
                else (1..5).associate { it.toString() to it.toString() }
            Column {
                Text(
                    label,
                    style = MaterialTheme.typography.titleMedium,
                    color =
                        if (invalid) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurface,
                )
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    for ((key, text) in options) {
                        FilterChip(
                            value == key,
                            { update(if (!field.required && value == key) "" else key) },
                            { Text(text) },
                            shape = MaterialTheme.shapes.small,
                        )
                    }
                }
            }
        }
        Input.DATE -> {
            Column {
                Hint(label)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        if (value.isEmpty()) {
                            val context = androidx.compose.ui.platform.LocalContext.current
                            OutlinedButton(
                                onClick = {
                                    val now = LocalDate.now()
                                    android.app
                                        .DatePickerDialog(
                                            context,
                                            { _, y, m, d ->
                                                update(LocalDate.of(y, m + 1, d).toString())
                                            },
                                            now.year,
                                            now.monthValue - 1,
                                            now.dayOfMonth,
                                        )
                                        .show()
                                },
                                Modifier.fillMaxWidth(),
                            ) {
                                Text("Выбрать дату")
                            }
                        } else TimeField(label, LocalDate.parse(value), { update(it.toString()) })
                    }
                    if (value.isNotEmpty())
                        IconButton(onClick = { update("") }) {
                            Icon(Icons.Default.Close, "Очистить дату")
                        }
                }
            }
        }
        else -> {
            val multiline = field.input in setOf(Input.LONG, Input.COMMANDS)
            OutlinedTextField(
                value,
                update,
                Modifier.fillMaxWidth(),
                label = { Text(label) },
                isError = invalid,
                singleLine = !multiline,
                minLines = if (multiline) 2 else 1,
                maxLines = if (multiline) 8 else 1,
                shape = MaterialTheme.shapes.medium,
                keyboardOptions =
                    KeyboardOptions(
                        keyboardType =
                            when (field.input) {
                                Input.DECIMAL -> KeyboardType.Decimal
                                Input.INTEGER -> KeyboardType.Number
                                else -> KeyboardType.Text
                            }
                    ),
            )
        }
    }
}

@Composable
fun FilePicker(
    current: Int,
    busy: Boolean,
    onPicked: (List<Uri>) -> Unit,
) {
    val select =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), onPicked)
    OutlinedButton(
        onClick = { select.launch(acceptedTypes.toTypedArray()) },
        enabled = !busy && current < 5,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
    ) {
        Text("Фото или PDF  ·  $current из 5")
    }
    Hint("JPEG, PNG, WebP, HEIC или PDF. До 12 МиБ каждый.")
}

@Composable
fun EditEntry(
    p: Profile,
    model: DiaryViewModel,
    type: String,
    original: Entry?,
    dismiss: () -> Unit,
    saved: () -> Unit,
    correcting: Operation? = null,
    dose: Dose? = null,
) {
    val reminders = (androidx.compose.ui.platform.LocalContext.current.applicationContext as ru.neroops.NeroApp).reminders
    val scope = rememberCoroutineScope()
    val zone = ZoneId.of(p.zone)
    val id = rememberSaveable { original?.id ?: freshId() }
    var dateTime by rememberSaveable {
        mutableStateOf(
            (original?.instant ?: Instant.now().truncatedTo(ChronoUnit.MINUTES)).toString()
        )
    }
    val local = eventInstant(dateTime).atZone(zone)
    var note by rememberSaveable { mutableStateOf(original?.note.orEmpty()) }
    var values by rememberSaveable {
        mutableStateOf(
            formValues(type, original?.payload ?: kotlinx.serialization.json.JsonObject(emptyMap())).let {
                if (dose != null) it + ("name" to dose.initialName) else it
            }
        )
    }
    var pendingJson by rememberSaveable { mutableStateOf("[]") }
    val staged = remember(pendingJson) { wire.decodeFromString<List<PendingFile>>(pendingJson) }
    var closing by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var invalid by remember { mutableStateOf<String?>(null) }
    var doseRecorded by rememberSaveable(p.session) { mutableStateOf(false) }
    if (doseRecorded && !busy) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Запись уже сохранена") },
            text = {
                Text(
                    "Напоминание могло остаться активным. Проверьте «Историю». " +
                        "Если напоминание осталось, выберите «Скрыть без записи». " +
                        "Не записывайте этот приём повторно."
                )
            },
            confirmButton = { TextButton(onClick = saved) { Text("Понятно") } },
        )
        return
    }
    val abandon = {
        if (!busy) {
            if (
                staged.isNotEmpty() ||
                    note != original?.note.orEmpty() ||
                    values !=
                        formValues(
                            type,
                            original?.payload ?: kotlinx.serialization.json.JsonObject(emptyMap()),
                        )
            ) {
                closing = true
            } else dismiss()
        }
    }
    BackHandler { abandon() }
    if (closing)
        ConfirmDialog(
            "Закрыть форму?",
            "Несохранённые изменения и выбранные в форме файлы будут удалены.",
            "Закрыть",
            { closing = false },
        ) {
            model.discardDraft(staged)
            dismiss()
        }
    Column(Modifier.fillMaxSize().imePadding()) {
        ScreenTitle(kinds.getValue(type).label, abandon) {
            Box(Modifier.padding(end = 18.dp)) { TypeMark(type, 38.dp) }
        }
        Column(
            Modifier.verticalScroll(rememberScrollState())
                .padding(horizontal = 19.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(13.dp),
        ) {
            Hint("Дата и время · ${p.zone}")
            TimeField(
                "Дата события",
                local.toLocalDate(),
                {
                    dateTime = local.with(it).toInstant().toString()
                },
                local.toLocalTime(),
                { dateTime = local.with(it).toInstant().toString() },
            )
            if (kinds.getValue(type).fields.any { it.required }) Hint("* Обязательные поля")
            if (type == "training") {
                ExerciseButton(p, model) { name ->
                    values = values + ("commands" to appendExercise(values["commands"].orEmpty(), name))
                }
            }
            for (field in kinds.getValue(type).fields) {
                FieldBox(field, values[field.key].orEmpty(), invalid == field.key) {
                    values = values + (field.key to it)
                    if (invalid == field.key) {
                        error = null
                        invalid = null
                    }
                }
            }
            FieldBox(
                Field("note", "Заметка", Input.LONG, maxLength = 4000),
                note,
                invalid == "note",
            ) {
                note = it
            }
            val count = (original?.attachments?.size ?: 0) + staged.size
            if (correcting == null)
                FilePicker(count, busy) { uris ->
                    if (uris.isNotEmpty()) {
                        busy = true
                        scope.launch {
                            try {
                                val added = model.pick(p, id, uris, count)
                                pendingJson = wire.encodeToString(staged + added)
                                error = null
                            } catch (e: Exception) {
                                error = uiError(e)
                            } finally {
                                busy = false
                            }
                        }
                    }
                }
            for (file in staged) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(file.name, Modifier.weight(1f))
                    IconButton(
                        enabled = !busy,
                        onClick = {
                            model.discardDraft(listOf(file))
                            pendingJson = wire.encodeToString(staged - file)
                        },
                    ) {
                        Icon(Icons.Default.Close, "Убрать ${file.name}")
                    }
                }
            }
            if (error != null) FailureText(error!!)
            ActionButton(if (busy) "Сохраняем…" else "Сохранить запись", !busy) {
                if (busy || doseRecorded) return@ActionButton
                busy = true
                error = null
                scope.launch {
                    try {
                        requireLength("note", "Заметка", note, 4000)
                        val fields = editedPayload(type, values, original, eventInstant(dateTime))
                        val entry =
                            Entry(
                                id,
                                p.petId,
                                type,
                                dateTime,
                                note.ifBlank { null },
                                fields,
                                original?.version ?: 0,
                                original?.attachments.orEmpty(),
                            )
                        val name = values["name"].orEmpty().trim()
                        model.save(p, entry, staged, correcting)
                        finishSavedEntry(
                            linked = dose?.session == p.session,
                            markRecorded = { doseRecorded = true },
                            close = saved,
                        ) {
                            if (dose != null) reminders.update(p) { dose.handle(it, name) }
                        }
                    } catch (e: Exception) {
                        invalid = (e as? FieldError)?.key
                        error = uiError(e)
                    } finally {
                        busy = false
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
fun EditPet(
    p: Profile,
    model: DiaryViewModel,
    base: Pet,
    draft: Pet = base,
    conflict: Operation? = null,
    dismiss: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(draft.name) }
    var species by rememberSaveable { mutableStateOf(draft.species) }
    var breed by rememberSaveable { mutableStateOf(draft.breed.orEmpty()) }
    var birth by rememberSaveable { mutableStateOf(draft.birth_date.orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Column(
        Modifier.imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 17.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ScreenTitle("Профиль питомца", dismiss)
        if (conflict != null) {
            SheetCard {
                Text("На сервере", style = MaterialTheme.typography.titleMedium)
                PetFields(base)
                TextButton(
                    onClick = {
                        name = base.name
                        breed = base.breed.orEmpty()
                        species = base.species
                        birth = base.birth_date.orEmpty()
                    }
                ) {
                    Text("Заполнить с сервера")
                }
            }
            Hint("Сверьте данные и сохраните согласованный вариант.")
        }
        FieldBox(Field("name", "Имя", required = true), name, false) { name = it }
        FieldBox(Field("species", "Вид", required = true), species, false) { species = it }
        FieldBox(Field("breed", "Порода"), breed, false) { breed = it }
        FieldBox(Field("birth_date", "Дата рождения", Input.DATE), birth, false) { birth = it }
        if (error != null) FailureText(error!!)
        ActionButton("Сохранить профиль", !busy) {
            busy = true
            scope.launch {
                try {
                    require(name.isNotBlank() && species.isNotBlank()) {
                        "Укажите имя и вид питомца"
                    }
                    requireLength("name", "Имя", name.trim(), 100)
                    requireLength("species", "Вид", species.trim(), 50)
                    requireLength("breed", "Порода", breed.trim(), 100)
                    val pet =
                        base.copy(
                            name = name.trim(),
                            species = species.trim(),
                            breed = breed.trim().ifBlank { null },
                            birth_date = birth.ifBlank { null },
                        )
                    model.savePet(p, pet, conflict)
                    dismiss()
                } catch (e: Exception) {
                    error = uiError(e)
                } finally {
                    busy = false
                }
            }
        }
    }
}

@Composable
fun PetFields(pet: Pet) {
    Text(pet.name, style = MaterialTheme.typography.titleLarge)
    Hint(
        listOfNotNull(
                if (pet.species == "dog") "Собака" else pet.species,
                pet.breed,
                pet.birth_date?.let { LocalDate.parse(it).format(dayFormat) },
            )
            .joinToString(" · ")
    )
}
