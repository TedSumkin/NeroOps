package ru.neroops.feature

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlinx.coroutines.*
import ru.neroops.DiaryState
import ru.neroops.DiaryViewModel
import ru.neroops.data.local.CachedReport
import ru.neroops.data.local.Profile
import ru.neroops.data.remote.*

private fun number(value: Double): String =
    String.format(Locale.forLanguageTag("ru"), "%.2f", value).trimEnd('0').trimEnd(',')

private fun delta(value: Delta, multiplier: Double = 1.0) =
    (if (value.absolute > 0) "+" else "") + number(value.absolute * multiplier)

@Composable
private fun RowValue(label: String, value: String) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth < 266.dp * LocalDensity.current.fontScale) {
            Column {
                Hint(label)
                Text(value, fontWeight = FontWeight.SemiBold)
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(label, Modifier.weight(1f))
                Text(value, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

private val metricLabels =
    scoreLabels +
        mapOf(
            "energy" to "Общая бодрость",
            "walk_energy" to "Бодрость на прогулке",
            "walk_quality" to "Качество прогулки",
        )

private fun missingDayLabel(days: Int, recorded: Int?): String =
    missingDayCount(days, recorded)?.let { "$it из $days" } ?: "Нет данных"

@Composable
private fun MissingDays(summary: Summary, days: Int, report: Report?) {
    val current = report?.recorded_days?.current ?: summary.daily_counts.size
    val previousDays = report?.comparison?.previous?.period_days ?: days
    SheetCard {
        Text("Дни без записей", style = MaterialTheme.typography.titleMedium)
        RowValue("Выбранный период", missingDayLabel(days, current))
        RowValue("Прошлый период", missingDayLabel(previousDays, report?.recorded_days?.previous))
    }
}

@Composable
private fun SummaryCards(
    summary: Summary,
    totalDays: Long,
    free: Long?,
    report: Report?,
    local: Boolean,
) {
    val scores = report?.comparison?.current?.average_scores ?: summary.average_scores
    val mixedEnergy = report == null && !local && "walk" in summary.counts_by_type
    SheetCard {
        Text("За период", style = MaterialTheme.typography.titleLarge)
        RowValue("Всего записей", summary.total_entries.toString())
        if (summary.total_entries == 0) {
            Hint("За выбранный период записей нет. По пропускам нельзя судить о самочувствии.")
        } else {
            val recorded = report?.recorded_days?.current ?: summary.daily_counts.size
            RowValue("Дней с записями", "$recorded из $totalDays")
            RowValue("Записано эпизодов симптомов", summary.symptom_counts.values.sum().toString())
            if (free != null) RowValue("Дней без записанных симптомов", "$free из $totalDays")
            if (recorded < totalDays) Hint("По пропускам нельзя судить о самочувствии.")
        }
        if (summary.counts_by_type.isNotEmpty()) HorizontalDivider()
        for ((key, count) in summary.counts_by_type) {
            RowValue(kinds[key]?.label ?: key, count.toString())
            LinearProgressIndicator(
                progress = { count.toFloat() / summary.total_entries.coerceAtLeast(1) },
                modifier = Modifier.fillMaxWidth().height(5.dp),
            )
        }
    }
    MissingDays(summary, totalDays.toInt(), report)
    if (summary.symptom_counts.isNotEmpty())
        SheetCard {
            Text("Эпизоды по категориям", style = MaterialTheme.typography.titleMedium)
            for ((key, value) in summary.symptom_counts) RowValue(categories[key] ?: key, "$value")
        }
    if (scores.isNotEmpty())
        SheetCard {
            Text("Средние оценки", style = MaterialTheme.typography.titleMedium)
            for ((key, value) in scores) RowValue(
                if (key == "energy" && mixedEnergy) "Бодрость с учётом прогулок"
                else metricLabels[key] ?: key,
                "${number(value)} из 5",
            )
        }
}

@Composable
private fun HealthCards(report: Report, summary: Summary) {
    val data = report.comparison
    val recorded = report.recorded_days
    if (summary.total_entries == 0 || recorded?.current == 0) return
    if (recorded == null) {
        Hint("В этом отчёте нет данных о заполнении прошлого периода. Сравнение недоступно.")
    } else if (!recorded.canCompare) {
        Hint("За прошлый период записей нет. Сравнение недоступно.")
    } else
        SheetCard {
            Text("Изменения", style = MaterialTheme.typography.titleLarge)
            val previous = data.previous
            Hint(
                "Сравнение с периодом ${LocalDate.parse(previous.from_date).format(shortDay)} – ${LocalDate.parse(previous.to_date).format(shortDay)}"
            )
            RowValue("Дней с записями", "${recorded.current} · было ${recorded.previous}")
            Hint("Расчёт включает все календарные дни. По пропускам нельзя судить о самочувствии.")
            RowValue(
                "Дней без записанных симптомов",
                "${data.current.symptom_free_days} · было ${previous.symptom_free_days}",
            )
            RowValue(
                "Доля дней без записанных симптомов",
                "${delta(data.symptom_free_day_share, 100.0)} п. п.",
            )
            RowValue(
                "Эпизодов за неделю",
                "${number(data.symptom_episodes_per_7_days.current)} (${delta(data.symptom_episodes_per_7_days)})",
            )
            for ((key, change) in data.average_scores) {
                RowValue(metricLabels[key] ?: key, "${number(change.current)} (${delta(change)})")
            }
        }
    SheetCard {
        Text("Еда и симптомы", style = MaterialTheme.typography.titleMedium)
        if (report.food_associations.isEmpty())
            Hint("Для расчёта нужно хотя бы три кормления одним видом еды за период.")
        for (food in report.food_associations) {
            RowValue(food.food, "${number(100 * food.association_rate)} %")
            Hint(
                "Симптомы после ${food.feedings_followed_by_symptom} из ${food.feeding_count} кормлений"
            )
            if (food.median_latency_hours != null)
                Hint("Медиана интервала · ${number(food.median_latency_hours)} ч")
            for ((key, count) in food.symptom_counts) RowValue(categories[key] ?: key, "$count")
        }
        Hint("Совпадение по времени не доказывает, что симптомы вызвал корм.")
    }
}

@Composable
fun ReportsScreen(p: Profile, state: DiaryState, today: LocalDate, model: DiaryViewModel) {
    var start by rememberSaveable { mutableStateOf(today.minusDays(6).toString()) }
    var end by rememberSaveable { mutableStateOf(today.toString()) }
    var refresh by remember { mutableIntStateOf(0) }
    val from = LocalDate.parse(start)
    val to = LocalDate.parse(end)
    val days = ChronoUnit.DAYS.between(from, to) + 1
    val zone = ZoneId.of(p.zone)
    val key = periodKey(p.id, from, to, zone)
    val requests = remember { ReportRequests() }
    val local = remember(key, state.entries) { localSummary(state.entries, from, to, zone) }
    val free =
        remember(key, state.entries) {
            days -
                state.entries
                    .asSequence()
                    .filter { it.type == "symptom" }
                    .map { it.local(p).toLocalDate() }
                    .filter { it in from..to }
                    .distinct()
                    .count()
        }
    var server by remember(key) { mutableStateOf<Summary?>(null) }
    var health by remember(key) { mutableStateOf<Report?>(null) }
    var loaded by remember(key) { mutableStateOf<Long?>(null) }
    var cached by remember(key) { mutableStateOf<CachedReport?>(null) }
    var problem by remember(key) { mutableStateOf<String?>(null) }
    var loading by remember(key) { mutableStateOf(false) }
    LaunchedEffect(key, refresh, state.pending, p.revision) {
        val token = requests.start(key)
        server = null
        health = null
        loaded = null
        problem = null
        loading = false
        if (days !in 1..3661 || state.pending > 0) return@LaunchedEffect
        loading = true
        try {
            cached = model.cachedReport(p, key)
            if (!requests.accepts(token)) return@LaunchedEffect
            val api = model.session(p)
            val basic = api.summary(start, end).checkedBody()
            require(basic.from_date == start && basic.to_date == end)
            if (!requests.accepts(token)) return@LaunchedEffect
            server = basic
            val updated = System.currentTimeMillis()
            loaded = updated
            val row = CachedReport(p.id, key, updated, wire.encodeToString(basic), null)
            model.cacheReport(p, row)
            val details = api.report(start, end).checkedBody()
            require(
                details.comparison.current.from_date == start &&
                    details.comparison.current.to_date == end
            )
            if (requests.accepts(token)) {
                if (!basic.matchesCoverage(details.recorded_days)) {
                    problem = "Данные изменились. Обновите отчёт для сравнения."
                    return@LaunchedEffect
                }
                health = details
                model.cacheReport(p, row.copy(analysis = wire.encodeToString(details)))
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (requests.accepts(token))
                problem =
                    if (server == null) "Сервер недоступен. Показана сводка на телефоне."
                    else "Расширенный отчёт временно недоступен."
        } finally {
            if (requests.accepts(token)) loading = false
        }
    }
    val remote = server?.takeIf { state.pending == 0 }
    val report = health?.takeIf { state.pending == 0 && remote != null }
    val summary = remote ?: local
    Column(
        Modifier.fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 17.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ScreenTitle("Отчёты") {
            IconButton(onClick = { refresh++ }) { Icon(Icons.Default.Refresh, "Обновить отчёт") }
        }
        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            for (period in listOf(1L, 7L, 30L, 90L)) {
                FilterChip(
                    days == period && to == today,
                    {
                        start = today.minusDays(period - 1).toString()
                        end = today.toString()
                    },
                    { Text(if (period == 1L) "Сегодня" else "$period дней") },
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("С", Modifier.width(32.dp))
            TimeField("С", from, { start = it.toString() })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("По", Modifier.width(32.dp))
            TimeField("По", to, { end = it.toString() })
        }
        Hint("${p.zone} · В очереди — ${state.pending}")
        Hint(
            p.lastFull?.let {
                "Сверено ${p.local(it).format(DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm"))}"
            } ?: "История загружена частично"
        )
        if (days !in 1..3661) FailureText("Проверьте даты. Максимум — 3661 день.")
        else {
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (problem != null) Hint(problem!!)
            if (remote == null) Hint("По записям на телефоне")
            else
                loaded?.let {
                    Hint(
                        "С сервера · ${p.local(it).format(DateTimeFormatter.ofPattern("dd.MM HH:mm"))}"
                    )
                }
            SummaryCards(
                summary,
                days,
                displayFreeDays(summary, free, report, local = remote == null),
                report,
                local = remote == null,
            )
            if (report != null) HealthCards(report, summary)
            if (state.pending == 0 && remote == null && !loading)
                cached?.let { data ->
                    val label =
                        p.local(data.loadedAt)
                            .format(DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm"))
                    Hint("Последний серверный отчёт · $label")
                    val archived = wire.decodeFromString<Summary>(data.summary)
                    RowValue("Записей на момент загрузки", archived.total_entries.toString())
                    data.analysis?.let {
                        val saved = wire.decodeFromString<Report>(it)
                        if (archived.matchesCoverage(saved.recorded_days)) {
                            MissingDays(archived, days.toInt(), saved)
                            HealthCards(saved, archived)
                        } else Hint("Данные изменились. Обновите отчёт для сравнения.")
                    }
                }
            if (summary.weight_series.isNotEmpty())
                SheetCard {
                    Text("Вес", style = MaterialTheme.typography.titleLarge)
                    for (weight in summary.weight_series.asReversed()) {
                        val date = eventInstant(weight.occurred_at).atZone(zone)
                        RowValue(
                            "${date.format(shortDay)} · ${date.format(clockFormat)}",
                            "${number(weight.weight_kg)} кг",
                        )
                    }
                }
        }
        Spacer(Modifier.height(13.dp))
    }
}
