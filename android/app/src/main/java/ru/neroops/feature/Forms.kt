package ru.neroops.feature

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import kotlinx.serialization.json.*
import ru.neroops.data.remote.Entry
import ru.neroops.data.remote.eventInstant

enum class Input {
    TEXT,
    LONG,
    INTEGER,
    DECIMAL,
    SCORE,
    CHOICE,
    DATE,
    COMMANDS,
}

data class Field(
    val key: String,
    val label: String,
    val input: Input = Input.TEXT,
    val required: Boolean = false,
    val maxLength: Int = 200,
    val limit: Int = Int.MAX_VALUE,
    val options: Map<String, String> = emptyMap(),
    val initial: String = "",
)

data class Kind(val label: String, val fields: List<Field>)

val categories =
    linkedMapOf(
        "digestion" to "Пищеварение",
        "stool" to "Стул",
        "vomiting" to "Рвота",
        "reflux" to "Рефлюкс",
        "gas" to "Газы",
        "pain" to "Боль",
        "limping" to "Хромота",
        "skin" to "Кожа",
        "breathing" to "Дыхание",
        "ears" to "Уши",
        "other" to "Другое",
    )

val scoreLabels =
    mapOf(
        "appetite" to "Аппетит",
        "energy" to "Энергия",
        "mood" to "Настроение",
        "quality" to "Качество",
        "severity" to "Тяжесть",
        "pain" to "Боль",
        "sleep" to "Сон",
        "engagement" to "Вовлечённость",
    )

private fun score(key: String, required: Boolean = false) =
    Field(key, scoreLabels.getValue(key), Input.SCORE, required, limit = 5)

private val duration =
    Field("duration_minutes", "Длительность, мин", Input.INTEGER, true, limit = 1440)

val kinds =
    linkedMapOf(
        "feeding" to
            Kind(
                "Кормление",
                listOf(
                    Field("food", "Что ел", required = true),
                    Field("amount", "Количество", Input.DECIMAL),
                    Field(
                        "unit",
                        "Единица",
                        Input.CHOICE,
                        options =
                            linkedMapOf(
                                "g" to "г",
                                "kg" to "кг",
                                "ml" to "мл",
                                "portion" to "порция",
                                "piece" to "шт.",
                            ),
                    ),
                    score("appetite"),
                    Field("reaction", "Реакция", Input.LONG, maxLength = 500),
                ),
            ),
        "walk" to
            Kind(
                "Прогулка",
                listOf(
                    duration,
                    Field("distance_km", "Расстояние, км", Input.DECIMAL),
                    score("energy"),
                    score("quality"),
                ),
            ),
        "medication" to
            Kind(
                "Лекарство",
                listOf(
                    Field("name", "Название препарата", required = true),
                    Field("dose", "Доза", Input.DECIMAL, true),
                    Field(
                        "unit",
                        "Единица",
                        Input.CHOICE,
                        true,
                        options =
                            linkedMapOf(
                                "mg" to "мг",
                                "ml" to "мл",
                                "tablet" to "таблетка",
                                "capsule" to "капсула",
                                "drop" to "капля",
                                "dose" to "доза",
                            ),
                    ),
                ),
            ),
        "symptom" to
            Kind(
                "Симптом",
                listOf(
                    Field("category", "Категория", Input.CHOICE, true, options = categories),
                    score("severity", true),
                    Field("count", "Сколько эпизодов", Input.INTEGER, limit = 100, initial = "1"),
                    Field("body_area", "Область тела", maxLength = 100),
                    Field("description", "Описание", Input.LONG, maxLength = 1000),
                ),
            ),
        "wellbeing" to
            Kind(
                "Самочувствие",
                listOf(
                    score("appetite", true),
                    score("energy", true),
                    score("mood", true),
                    score("sleep"),
                    score("pain"),
                ),
            ),
        "weight" to
            Kind(
                "Вес",
                listOf(Field("weight_kg", "Вес, кг", Input.DECIMAL, true, limit = 200)),
            ),
        "training" to
            Kind(
                "Дрессировка",
                listOf(
                    duration,
                    Field("commands", "Команды, по одной в строке", Input.COMMANDS),
                    score("engagement"),
                    Field("result", "Результат", Input.LONG, maxLength = 500),
                ),
            ),
        "vet_visit" to
            Kind(
                "Ветеринар",
                listOf(
                    Field("reason", "Причина визита", Input.LONG, true, maxLength = 1000),
                    Field("diagnosis", "Диагноз", Input.LONG, maxLength = 2000),
                    Field("recommendations", "Рекомендации", Input.LONG, maxLength = 4000),
                    Field("follow_up_date", "Следующий приём", Input.DATE),
                ),
            ),
        "note" to Kind("Заметка", listOf(Field("title", "Заголовок"))),
    )

fun formValues(type: String, payload: JsonObject): Map<String, String> =
    kinds.getValue(type).fields.associate { field ->
        val value = payload[field.key]
        val string =
            when {
                value == null || value == JsonNull -> field.initial
                field.input == Input.COMMANDS ->
                    value.jsonArray.joinToString("\n") { it.jsonPrimitive.content }
                else -> value.jsonPrimitive.content
            }
        field.key to string
    }

class FieldError(val key: String, message: String) : IllegalArgumentException(message)

fun parseDate(raw: String, key: String, label: String): LocalDate {
    val date =
        try {
            LocalDate.parse(raw)
        } catch (_: DateTimeParseException) {
            null
        }
    if (date == null || date.year !in 1..9999) throw FieldError(key, "Проверьте поле «$label»")
    return date
}

fun requireLength(key: String, label: String, value: String, maximum: Int) {
    if (value.codePointCount(0, value.length) > maximum)
        throw FieldError(key, "«$label» — не более $maximum символов")
}

private fun Field.convert(raw: String): JsonElement {
    val value = raw.trim().ifEmpty { initial }
    if (input == Input.COMMANDS) {
        val commands = value.lines().map { it.trim() }.filter { it.isNotBlank() }
        if (commands.size > 30) throw FieldError(key, "Допустимо до 30 команд")
        return JsonArray(commands.map { JsonPrimitive(it) })
    }
    if (value.isEmpty()) {
        if (required) throw FieldError(key, "Заполните поле «$label»")
        return JsonNull
    }
    return when (input) {
        Input.SCORE,
        Input.INTEGER -> {
            val n = value.toIntOrNull()
            if (n == null || n !in 1..limit)
                throw FieldError(key, "«$label» — целое число от 1 до $limit")
            JsonPrimitive(n)
        }
        Input.DECIMAL -> {
            val n = value.replace(',', '.').toDoubleOrNull()
            val zeroAllowed = key == "distance_km"
            val bounded = limit != Int.MAX_VALUE
            if (
                n == null ||
                    !n.isFinite() ||
                    n < 0 ||
                    (!zeroAllowed && n == 0.0) ||
                    (bounded && n > limit)
            ) {
                val range = if (zeroAllowed) "ноль или больше" else "больше нуля"
                throw FieldError(key, "«$label» — $range" + if (bounded) ", до $limit" else "")
            }
            JsonPrimitive(n)
        }
        Input.CHOICE -> {
            if (value !in options) throw FieldError(key, "Выберите значение «$label»")
            JsonPrimitive(value)
        }
        Input.DATE -> JsonPrimitive(parseDate(value, key, label).toString())
        else -> {
            requireLength(key, label, value, maxLength)
            JsonPrimitive(value)
        }
    }
}

fun buildPayload(type: String, values: Map<String, String>): JsonObject {
    val definition = kinds[type] ?: throw FieldError("type", "Этот тип доступен только для чтения")
    return JsonObject(
        definition.fields.associate { it.key to it.convert(values[it.key].orEmpty()) }
    )
}

fun editedPayload(
    type: String,
    values: Map<String, String>,
    original: Entry?,
    occurredAt: Instant,
): JsonObject {
    val fields = buildPayload(type, values)
    if (type != "walk") return fields
    val end = original?.payload?.get("ended_at")?.jsonPrimitive?.contentOrNull ?: return fields
    require(occurredAt <= eventInstant(end)) { "Начало прогулки позже её окончания" }
    return JsonObject(fields + ("ended_at" to JsonPrimitive(end)))
}

// Only normalize server defaults and numeric representations. A different text
// or a field the client does not understand is never silently acknowledged.
private fun Entry.canonical(): JsonObject = buildJsonObject {
    for ((key, value) in payload) {
        if (type == "walk" && key == "ended_at" && value is JsonPrimitive && value.isString) {
            // FastAPI may render the same millisecond with six fractional digits.
            put(
                key,
                runCatching { eventInstant(value.content).toString() }.getOrDefault(value.content),
            )
        } else if (value != JsonNull)
            put(
                key,
                if (value is JsonPrimitive && !value.isString && value.doubleOrNull != null)
                    JsonPrimitive(value.double)
                else value,
            )
    }
    if (type == "symptom" && (payload["count"] ?: JsonNull) == JsonNull) put("count", 1.0)
    if (type == "training" && (payload["commands"] ?: JsonNull) == JsonNull)
        put("commands", JsonArray(emptyList()))
}

fun sameContent(left: Entry, right: Entry): Boolean =
    left.id == right.id &&
        left.pet_id == right.pet_id &&
        left.type == right.type &&
        left.instant == right.instant &&
        left.note == right.note &&
        left.canonical() == right.canonical()

fun Entry.details(zone: String = "UTC"): List<Pair<String, String>> {
    val fields = kinds[type]?.fields?.associateBy { it.key }.orEmpty()
    return payload.mapNotNull { (key, element) ->
        val field = fields[key]
        val raw =
            when (element) {
                JsonNull -> return@mapNotNull null
                is JsonArray ->
                    element.joinToString(", ") { (it as? JsonPrimitive)?.content ?: it.toString() }
                is JsonPrimitive -> element.content
                else -> element.toString()
            }
        if (raw.isBlank()) return@mapNotNull null
        if (type == "walk" && key == "ended_at") {
            val end = runCatching { eventInstant(raw).atZone(ZoneId.of(zone)).format(walkTime) }
            return@mapNotNull "Окончание прогулки" to end.getOrDefault(raw)
        }
        val text =
            field?.options?.get(raw)
                ?: when (field?.input) {
                    Input.SCORE -> "$raw из 5"
                    Input.DECIMAL -> raw.removeSuffix(".0").replace('.', ',')
                    else -> raw
                }
        (field?.label ?: key) to text
    }
}
