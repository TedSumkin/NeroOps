package ru.neroops.data.remote

import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CancellationException
import javax.net.ssl.SSLException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import retrofit2.Response

enum class Action {
    RETRY,
    HALT,
    CORRECT,
    CONFLICT,
}

class ApiProblem(
    val action: Action,
    message: String,
    val code: Int? = null,
    val retryAfter: String? = null,
    val remote: String? = null,
) : Exception(message)

const val UPDATE_REQUIRED = "Нужно обновить сервер. Дневник доступен только для чтения."
const val RATE_LIMITED = "Сервер просит подождать. Отправка отложена."
const val LOGIN_REQUIRED = "Войдите снова. Неотправленные записи остались на телефоне."
const val BAD_DATA = "Сервер вернул неожиданные данные. Проверьте адрес и версию NeroOps."

private fun validationMessage(body: String): String {
    // FastAPI can include the submitted value in its validation details.
    // Only surface recognized field names, never the server's raw body.
    val field = runCatching {
        wire
            .parseToJsonElement(body)
            .jsonObject
            .getValue("detail")
            .jsonArray
            .first()
            .jsonObject
            .getValue("loc")
            .jsonArray
            .last()
            .jsonPrimitive
            .content
    }
        .getOrNull()
    val title =
        when (field) {
            "dose" -> "дозу"
            "weight_kg" -> "вес"
            "amount" -> "количество"
            "duration_minutes" -> "длительность"
            "name" -> "название"
            "occurred_at" -> "дату и время"
            "note" -> "заметку"
            else -> "поля записи"
        }
    return "Проверьте $title и повторите отправку."
}

fun Response<*>.checkStatus() {
    if (isSuccessful) return
    val code = code()
    val body =
        errorBody()
            ?.use { error ->
                if (code == 422) error.charStream().readText().take(8192) else ""
            }
            .orEmpty()
    val (action, text) =
        when (code) {
            401 -> Action.HALT to LOGIN_REQUIRED
            403 -> Action.HALT to "Доступ запрещён. Проверьте адрес и права входа."
            404,
            410 -> Action.CONFLICT to "Запись или файл удалены на сервере."
            409 -> Action.CONFLICT to "Этот идентификатор уже использован. Сверьте оба варианта."
            412 ->
                Action.CONFLICT to "Данные изменились на другом устройстве. Сверьте оба варианта."
            428 -> Action.CONFLICT to "Сервер требует версию. Обновите историю и сверьте изменения."
            400,
            422 -> Action.CORRECT to validationMessage(body)
            413 -> Action.CORRECT to "Файл слишком большой. Выберите другой файл до 12 МиБ."
            429 -> Action.RETRY to RATE_LIMITED
            in 300..399 ->
                Action.HALT to "Переадресация запрещена. Укажите точный HTTPS-адрес дневника."
            408,
            in 500..599 ->
                Action.RETRY to "Сервер временно недоступен. Данные остались на телефоне."
            else -> Action.HALT to "Сервер отклонил запрос (HTTP $code). Проверьте подключение."
        }
    throw ApiProblem(action, text, code, headers()["Retry-After"])
}

fun <T> Response<T>.checkedBody(): T {
    checkStatus()
    return body() ?: throw ApiProblem(Action.HALT, BAD_DATA)
}

fun failure(error: Throwable): ApiProblem =
    when (error) {
        is CancellationException -> throw error
        is ApiProblem -> error
        is SSLException ->
            ApiProblem(
                Action.HALT,
                "Проверка TLS не пройдена. Проверьте сертификат, адрес и дату на телефоне.",
            )
        is IOException ->
            ApiProblem(Action.RETRY, "Нет связи с сервером. Данные остались на телефоне.")
        is SerializationException,
        is IllegalArgumentException -> ApiProblem(Action.HALT, BAD_DATA)
        else ->
            ApiProblem(
                Action.HALT,
                "Не удалось завершить действие. Проверьте доступ и свободное место.",
            )
    }

fun retryDelay(attempt: Int, retryAfter: String?, now: Long): Long? {
    if (attempt >= 5) return null
    val backoff = 30_000L shl (attempt - 1).coerceIn(0, 3)
    val seconds = retryAfter?.trim()?.toLongOrNull()
    val requested =
        when {
            seconds != null -> seconds.coerceIn(0L, (Long.MAX_VALUE - now) / 1000L) * 1000L
            retryAfter != null ->
                runCatching {
                        ZonedDateTime.parse(retryAfter, DateTimeFormatter.RFC_1123_DATE_TIME)
                            .toInstant()
                            .toEpochMilli() - now
                    }
                    .getOrDefault(0L)
            else -> 0L
        }
    return maxOf(backoff, requested)
}

suspend fun DiaryApi.connect(): Bootstrap {
    if (health().checkedBody().status != "ok") throw ApiProblem(Action.HALT, BAD_DATA)
    return bootstrap().checkedBody().checked()
}
