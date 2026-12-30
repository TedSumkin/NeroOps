package ru.neroops.feature

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.json.*
import ru.neroops.data.local.*
import ru.neroops.data.remote.Entry

private val russian = Locale.forLanguageTag("ru-RU")
val dayFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMMM yyyy", russian)
val shortDay: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM", russian)
val clockFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", russian)
val weekday: DateTimeFormatter = DateTimeFormatter.ofPattern("EEEE, d MMMM", russian)

fun Profile.local(millis: Long): ZonedDateTime =
    Instant.ofEpochMilli(millis).atZone(ZoneId.of(zone))

fun Entry.local(profile: Profile): ZonedDateTime = instant.atZone(ZoneId.of(profile.zone))

fun Entry.title(): String {
    fun value(key: String): String? =
        (payload[key] as? JsonPrimitive)?.contentOrNull?.ifBlank { null }
    val units = kinds[type]?.fields?.find { it.key == "unit" }?.options
    fun quantity(key: String) =
        listOfNotNull(
                value(key)?.removeSuffix(".0")?.replace('.', ','),
                value("unit")?.let { units?.get(it) },
            )
            .joinToString(" ")
    return when (type) {
        "note" -> value("title") ?: note
        "feeding" ->
            listOfNotNull(value("food"), quantity("amount").ifBlank { null }).joinToString(" · ")
        "medication" -> listOfNotNull(value("name"), quantity("dose")).joinToString(" · ")
        "weight" -> "${quantity("weight_kg")} кг"
        "walk",
        "training" -> "${kinds[type]?.label} · ${value("duration_minutes")} мин"
        "symptom" -> categories[value("category")]?.let { "$it · ${value("count") ?: 1} эп." }
        "vet_visit" -> value("reason")
        "wellbeing" -> "Самочувствие · настроение ${value("mood")}/5"
        else -> note
    }?.takeIf { it.isNotBlank() } ?: kinds[type]?.label ?: type
}

fun Operation.status(): String =
    when (phase) {
        Phase.PENDING -> "В очереди"
        Phase.SENDING -> "Отправляется"
        Phase.RETRY -> "Ждёт повтора"
        Phase.MANUAL -> "Нужен повтор"
        Phase.INVALID -> "Нужно исправить"
        Phase.CONFLICT -> "Нужно сверить"
    }

@Composable
fun TypeMark(type: String, diameter: Dp = 44.dp) {
    val (paper, ink) =
        when (type) {
            "feeding" -> Color(0xFFFFE7BA) to Color(0xFF82491F)
            "walk" -> Color(0xFFDCECDF) to Color(0xFF266047)
            "symptom" -> Color(0xFFFFE0D8) to Color(0xFFA34131)
            "medication" -> Color(0xFFE4E1F6) to Color(0xFF5D4786)
            "wellbeing" -> Color(0xFFD4EEEE) to Color(0xFF285F61)
            "training" -> Color(0xFFEAE2CE) to Color(0xFF755420)
            "weight" -> Color(0xFFDCE7F4) to Color(0xFF3B5677)
            "vet_visit" -> Color(0xFFFFE2ED) to Color(0xFF913952)
            else -> Color(0xFFE6ECE5) to Pine
        }
    Box(
        Modifier.size(diameter).background(paper, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize(0.56f)) {
            val stroke = Stroke(1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            fun line(x: Int, y: Int, a: Int, b: Int) =
                drawLine(
                    ink,
                    Offset(x.toFloat(), y.toFloat()),
                    Offset(a.toFloat(), b.toFloat()),
                    1.8f,
                    StrokeCap.Round,
                )
            fun rect(x: Float, y: Float, w: Float, h: Float, radius: Float = 3f) =
                drawRoundRect(ink, Offset(x, y), Size(w, h), CornerRadius(radius), style = stroke)
            scale(size.minDimension / 24f, pivot = Offset.Zero) {
                when (type) {
                    "feeding" -> {
                        drawPath(
                            Path().apply {
                                moveTo(3f, 10f)
                                lineTo(21f, 10f)
                                lineTo(18f, 19f)
                                lineTo(6f, 19f)
                                close()
                            },
                            ink,
                            style = stroke,
                        )
                        drawArc(
                            ink,
                            180f,
                            180f,
                            false,
                            Offset(5f, 5f),
                            Size(8f, 10f),
                            style = stroke,
                        )
                        drawArc(
                            ink,
                            194f,
                            166f,
                            false,
                            Offset(12f, 6f),
                            Size(7f, 8f),
                            style = stroke,
                        )
                        line(10, 14, 14, 14)
                    }
                    "medication" ->
                        rotate(-45f, Offset(12f, 12f)) {
                            rect(2f, 7f, 20f, 10f, 5f)
                            line(12, 7, 12, 17)
                        }
                    "walk" -> {
                        listOf(Offset(4f, 10f), Offset(9f, 6f), Offset(15f, 6f), Offset(20f, 10f))
                            .forEach {
                                drawOval(ink, it - Offset(1.9f, 2.5f), Size(3.8f, 5f))
                            }
                        drawPath(
                            Path().apply {
                                moveTo(12f, 11f)
                                cubicTo(8f, 11f, 3f, 20f, 8f, 20f)
                                cubicTo(10f, 20f, 11f, 18f, 15f, 20f)
                                cubicTo(22f, 22f, 17f, 11f, 12f, 11f)
                            },
                            ink,
                        )
                    }
                    "symptom" -> {
                        line(2, 13, 6, 13)
                        line(6, 13, 10, 4)
                        line(10, 4, 14, 20)
                        line(14, 20, 17, 10)
                        line(17, 10, 19, 13)
                        line(19, 13, 22, 13)
                    }
                    "wellbeing" ->
                        drawPath(
                            Path().apply {
                                moveTo(12f, 20f)
                                cubicTo(-6f, 8f, 7f, 0f, 12f, 8f)
                                cubicTo(17f, 0f, 30f, 8f, 12f, 20f)
                                close()
                            },
                            ink,
                            style = stroke,
                        )
                    "vet_visit" -> {
                        rect(3f, 7f, 18f, 13f)
                        rect(9f, 3f, 6f, 4f, 1f)
                        line(12, 11, 12, 16)
                        line(9, 14, 15, 14)
                    }
                    "weight" -> {
                        rect(4f, 4f, 16f, 16f)
                        drawArc(
                            ink,
                            210f,
                            120f,
                            false,
                            Offset(7f, 7f),
                            Size(10f, 9f),
                            style = stroke,
                        )
                        line(12, 13, 14, 10)
                    }
                    "training" -> {
                        drawCircle(ink, 8f, Offset(11f, 13f), style = stroke)
                        drawCircle(ink, 4f, Offset(11f, 13f), style = stroke)
                        line(11, 13, 20, 4)
                        line(17, 3, 17, 7)
                        line(17, 7, 21, 7)
                    }
                    else -> {
                        rect(5f, 3f, 14f, 18f)
                        line(9, 8, 15, 8)
                        line(9, 12, 15, 12)
                        line(9, 16, 12, 16)
                    }
                }
            }
        }
    }
}

@Composable
fun ScreenTitle(title: String, back: (() -> Unit)? = null, trailing: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (back != null)
            IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") }
        Text(
            title,
            Modifier.weight(1f).semantics { heading() },
            style =
                if (back == null) MaterialTheme.typography.headlineLarge
                else MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
        )
        trailing()
    }
}

@Composable
fun SheetCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            Modifier.padding(17.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content,
        )
    }
}

@Composable
fun TimeField(
    label: String,
    time: LocalDate,
    onDay: (LocalDate) -> Unit,
    clock: LocalTime? = null,
    onTime: (LocalTime) -> Unit = {},
) {
    val context = LocalContext.current
    val dateButton: @Composable (Modifier) -> Unit = { modifier ->
        OutlinedButton(
            onClick = {
                DatePickerDialog(
                    context,
                    { _, year, month, day -> onDay(LocalDate.of(year, month + 1, day)) },
                    time.year,
                    time.monthValue - 1,
                    time.dayOfMonth,
                ).show()
            },
            modifier.heightIn(min = 52.dp).semantics { contentDescription = label },
            shape = MaterialTheme.shapes.medium,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Icon(Icons.Default.DateRange, null, Modifier.size(18.dp))
            Spacer(Modifier.width(7.dp))
            Text(time.format(dayFormat))
        }
    }
    if (clock == null) {
        dateButton(Modifier.fillMaxWidth())
        return
    }
    val timeButton: @Composable (Modifier) -> Unit = { modifier ->
        OutlinedButton(
            onClick = {
                TimePickerDialog(
                    context,
                    { _, h, m -> onTime(LocalTime.of(h, m)) },
                    clock.hour,
                    clock.minute,
                    true,
                ).show()
            },
            shape = MaterialTheme.shapes.medium,
            modifier = modifier.heightIn(min = 52.dp),
        ) {
            Text(clock.format(clockFormat))
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth < 296.dp * LocalDensity.current.fontScale) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                dateButton(Modifier.fillMaxWidth())
                timeButton(Modifier.fillMaxWidth())
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                dateButton(Modifier.weight(1f))
                timeButton(Modifier)
            }
        }
    }
}

@Composable
fun ConfirmDialog(
    title: String,
    description: String,
    action: String,
    cancel: () -> Unit,
    confirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = cancel,
        title = { Text(title) },
        text = { Text(description) },
        confirmButton = {
            TextButton(onClick = confirm) { Text(action, color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = cancel) { Text("Отмена") } },
    )
}

@Composable
fun EntryCard(entry: Entry, p: Profile, op: Operation?, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surface)
            .clickable(onClick = onClick)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TypeMark(entry.type)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                entry.title(),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleMedium,
            )
            val label = kinds[entry.type]?.label ?: entry.type
            val subtitle =
                listOfNotNull(
                        label.takeUnless { entry.title().startsWith(label) },
                        entry.note?.takeIf { it != entry.title() && it.isNotBlank() },
                        if (entry.attachments.isNotEmpty()) "Файлов ${entry.attachments.size}"
                        else null,
                    )
                    .joinToString(" · ")
            if (subtitle.isNotBlank())
                Text(
                    subtitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            if (op != null)
                Text(
                    op.status(),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.secondary,
                )
        }
        Hint(entry.local(p).format(clockFormat))
    }
}
