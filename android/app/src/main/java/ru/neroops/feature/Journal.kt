package ru.neroops.feature

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import java.time.*
import java.time.format.DateTimeFormatter
import ru.neroops.DiaryState
import ru.neroops.DiaryViewModel
import ru.neroops.R
import ru.neroops.data.local.*
import ru.neroops.data.remote.*

@Composable
fun SyncNotice(p: Profile, state: DiaryState, sync: () -> Unit, signIn: () -> Unit) {
    val time = p.lastFull?.let { p.local(it).format(DateTimeFormatter.ofPattern("dd.MM · HH:mm")) }
    val text =
        when {
            p.message != null -> p.message
            state.pending > 0 -> "В очереди на телефоне — ${state.pending}"
            time == null -> "История загружена частично"
            else -> "Сверено $time"
        }
    val needsLogin = p.secret == null
    Row(
        Modifier.fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(
                if (p.message != null) MaterialTheme.colorScheme.secondaryContainer
                else Color.Transparent
            )
            .clickable(onClick = if (needsLogin) signIn else sync)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(8.dp)
                .background(
                    if (p.message != null || state.pending > 0 || time == null) Color(0xFFC68530)
                    else Color(0xFF44876B),
                    CircleShape,
                )
        )
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(text, style = MaterialTheme.typography.bodySmall)
            if (p.blockedUntil > System.currentTimeMillis()) {
                val whenReady =
                    p.local(p.blockedUntil).format(DateTimeFormatter.ofPattern("dd.MM · HH:mm:ss"))
                Hint("Следующая попытка не раньше $whenReady")
            }
            if (p.lastFull == null && (p.message != null || state.pending > 0))
                Hint("Неполная история")
        }
        if (p.halted)
            TextButton(onClick = if (needsLogin) signIn else sync) {
                Text(if (needsLogin) "Войти" else "Повторить")
            }
        else
            IconButton(onClick = sync, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Default.Refresh, "Сверить дневник", Modifier.size(19.dp))
            }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DayCard(p: Profile, day: LocalDate, entries: List<Entry>) {
    Surface(
        color = Pine,
        contentColor = Cream,
        shape = MaterialTheme.shapes.extraLarge,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        day.format(weekday).replaceFirstChar { it.uppercase() },
                        color = Sun,
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Text(
                        p.pet().name,
                        style = MaterialTheme.typography.headlineLarge,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        fontSize = 32.sp,
                        lineHeight = 38.sp,
                    )
                }
                Image(
                    painterResource(R.drawable.neroops),
                    null,
                    Modifier.size(60.dp)
                        .border(1.dp, Color.White.copy(alpha = 0.2f), CircleShape)
                        .clip(CircleShape),
                )
            }
            Spacer(Modifier.height(12.dp))
            HorizontalDivider(color = Cream.copy(alpha = 0.15f))
            Spacer(Modifier.height(12.dp))
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val stacked = maxWidth < 248.dp * LocalDensity.current.fontScale
                val recent = listOf("feeding" to "Еда", "walk" to "Прогулка", "medication" to "Лекарства")
                FlowRow(
                    maxItemsInEachRow = if (stacked) 1 else 3,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    recent.forEach { (kind, label) ->
                        val entry = entries.firstOrNull { it.type == kind }
                        FlowRow(
                            Modifier.weight(1f),
                            maxItemsInEachRow = if (stacked) 2 else 1,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                label,
                                style = MaterialTheme.typography.bodySmall,
                                color = Cream.copy(alpha = 0.88f),
                            )
                            Text(
                                entry?.local(p)?.format(clockFormat) ?: "—",
                                style = MaterialTheme.typography.titleMedium,
                                fontSize = 19.sp,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AddTile(type: String, modifier: Modifier = Modifier, click: (String) -> Unit) {
    Column(
        modifier
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surface)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.medium)
            .clickable(role = Role.Button) { click(type) }
            .padding(vertical = 10.dp, horizontal = 3.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        TypeMark(type, 38.dp)
        Text(
            kinds.getValue(type).label,
            style = MaterialTheme.typography.labelMedium,
            textAlign = TextAlign.Center,
        )
    }
}

private val quickEntryTypes =
    listOf("feeding", "walk", "medication", "symptom", "wellbeing", "training")

@Composable
private fun EntryTypeGrid(types: Iterable<String>, select: (String) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = (maxWidth / (103.dp * LocalDensity.current.fontScale)).toInt().coerceIn(1, 3)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            types.chunked(columns).forEach { row ->
                Row(
                    Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    row.forEach { AddTile(it, Modifier.weight(1f).fillMaxHeight(), select) }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
fun PickKind(cancel: () -> Unit, select: (String) -> Unit) {
    Dialog(onDismissRequest = cancel) {
        Surface(shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(15.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Новая запись",
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f).padding(start = 8.dp),
                    )
                    IconButton(onClick = cancel) { Icon(Icons.Default.Close, "Закрыть") }
                }
                Spacer(Modifier.height(8.dp))
                EntryTypeGrid(kinds.keys, select)
            }
        }
    }
}

private fun LazyListScope.timeline(
    entries: List<Entry>,
    p: Profile,
    groups: Map<String, Operation>,
    history: Boolean,
    open: (Entry) -> Unit,
) {
    if (entries.isEmpty()) {
        item {
            SheetCard {
                Text(
                    if (history) "Нет записей" else "Сегодня записей пока нет",
                    style = MaterialTheme.typography.titleMedium,
                )
                Hint(
                    if (history) "Измените фильтры или добавьте событие."
                    else "Выберите действие выше или нажмите плюс, чтобы добавить событие."
                )
            }
        }
    }
    itemsIndexed(entries, key = { _, item -> item.id }) { index, entry ->
        val date = entry.local(p).toLocalDate()
        if (history && entries.getOrNull(index - 1)?.local(p)?.toLocalDate() != date) {
            Text(
                date.format(dayFormat),
                Modifier.padding(vertical = 10.dp),
                style = MaterialTheme.typography.titleMedium,
            )
        }
        EntryCard(entry, p, groups[entry.id]) { open(entry) }
    }
    item { Spacer(Modifier.height(10.dp)) }
}

internal fun Entry.matchesHistory(query: String, zone: String): Boolean =
    query.isBlank() ||
        listOf(title(), note.orEmpty(), details(zone).joinToString { it.second })
            .any { it.contains(query.trim(), ignoreCase = true) }

@Composable
fun Journal(
    state: DiaryState,
    model: DiaryViewModel,
    p: Profile,
    history: Boolean,
    day: LocalDate,
    add: (String) -> Unit,
    chooseType: () -> Unit,
    open: (Entry) -> Unit,
    sync: () -> Unit,
    signIn: () -> Unit,
    recordDose: (Dose) -> Unit,
) {
    var type by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var from by rememberSaveable { mutableStateOf<String?>(null) }
    var until by rememberSaveable { mutableStateOf<String?>(null) }
    fun setDates(enabled: Boolean) {
        from = if (enabled) day.minusDays(6).toString() else null
        until = if (enabled) day.toString() else null
    }
    val invalidRange =
        from != null && until != null && LocalDate.parse(from) > LocalDate.parse(until)
    val visible =
        remember(state.entries, day, p.zone, history, type, query, from, until) {
            state.entries.filter { entry ->
                val event = entry.local(p).toLocalDate()
                if (!history) event == day
                else
                    (type == null || type == entry.type) &&
                        (from == null || event >= LocalDate.parse(from)) &&
                        (until == null || event <= LocalDate.parse(until)) &&
                        entry.matchesHistory(query, p.zone)
            }
        }
    val ops =
        remember(state.operations) {
            state.operations.filter { it.afterId == null }.associateBy { it.target }
        }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 17.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        if (history) {
            item {
                ScreenTitle("История") {
                    IconToggleButton(checked = from != null, onCheckedChange = ::setDates) {
                        Icon(Icons.Default.DateRange, "Фильтр по датам")
                    }
                }
                OutlinedTextField(
                    query,
                    { query = it },
                    Modifier.fillMaxWidth(),
                    placeholder = { Text("Найти по тексту") },
                    singleLine = true,
                    shape = MaterialTheme.shapes.large,
                    leadingIcon = { Icon(Icons.Default.Search, "Поиск") },
                    trailingIcon = {
                        if (query.isNotEmpty())
                            IconButton(onClick = { query = "" }) {
                                Icon(Icons.Default.Close, "Очистить поиск")
                            }
                    },
                )
                if (from != null || until != null) {
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("С", Modifier.width(34.dp))
                        TimeField(
                            "Начало",
                            from?.let(LocalDate::parse) ?: day.minusDays(6),
                            { from = it.toString() },
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("По", Modifier.width(34.dp))
                        TimeField(
                            "Конец",
                            until?.let(LocalDate::parse) ?: day,
                            { until = it.toString() },
                        )
                    }
                    if (invalidRange)
                        FailureText("Дата начала должна быть не позднее даты окончания.")
                    TextButton(onClick = { setDates(false) }) { Text("Сбросить даты") }
                }
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(type == null, { type = null }, { Text("Все") })
                    for ((key, kind) in kinds) {
                        FilterChip(
                            type == key,
                            { type = if (type == key) null else key },
                            { Text(kind.label) },
                        )
                    }
                }
            }
        } else {
            item { DayCard(p, day, visible) }
        }
        item { SyncNotice(p, state, sync, signIn) }
        if (!history) {
            if (p.writable) {
                item { WalkTimer(p, state.walk, model) }
                item { MedicationReminders(p, recordDose) }
                item {
                    Column(
                        Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("Записать", style = MaterialTheme.typography.titleLarge)
                        EntryTypeGrid(quickEntryTypes, add)
                        OutlinedButton(onClick = chooseType, modifier = Modifier.fillMaxWidth()) {
                            Text("Все типы записей")
                        }
                    }
                }
            }
            item {
                Row(
                    Modifier.padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "События дня",
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Hint("${visible.size}")
                }
            }
        }
        if (!invalidRange) timeline(visible, p, ops, history, open)
    }
}
