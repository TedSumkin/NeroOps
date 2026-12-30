package ru.neroops.feature

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import kotlinx.coroutines.launch
import ru.neroops.DiaryViewModel
import ru.neroops.data.local.Profile
import ru.neroops.data.remote.failure

private fun emailError(error: Exception): String {
    val issue = failure(error)
    return when (issue.code) {
        400 -> "Проверьте код или текущий пароль."
        404,
        401 -> "Вход по почте недоступен. Проверьте настройки аккаунта."
        422 -> "Проверьте адрес и длину пароля."
        429 -> "Много попыток. Повторите через 15 минут."
        else -> issue.message ?: "Повторите попытку."
    }
}

@Composable
private fun Input(
    label: String,
    value: String,
    enabled: Boolean,
    email: Boolean = false,
    update: (String) -> Unit,
) {
    OutlinedTextField(
        value,
        update,
        Modifier.fillMaxWidth(),
        enabled = enabled,
        label = { Text(label) },
        singleLine = true,
        shape = MaterialTheme.shapes.medium,
        visualTransformation =
            if (email) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions =
            KeyboardOptions(
                autoCorrectEnabled = false,
                keyboardType = if (email) KeyboardType.Email else KeyboardType.Password,
            ),
    )
}

@Composable
fun EmailAccess(
    initial: String,
    connecting: Boolean,
    error: String?,
    configured: Boolean,
    request: suspend (String, Map<String, String>) -> Unit,
    connect: (String, String) -> Unit,
    back: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var mode by remember { mutableStateOf("login") }
    var email by remember { mutableStateOf(initial) }
    var code by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val enabled = configured && !busy && !connecting
    val proof = mode == "verify" || mode == "reset"
    fun navigate(next: String, text: String = "") {
        mode = next
        message = text
        code = ""
        password = ""
    }
    fun send(action: String) {
        if (!enabled) return
        if (action == "login") {
            message = ""
            connect(email.trim(), password)
            return
        }
        busy = true
        scope.launch {
            try {
                val fields = mutableMapOf("email" to email.trim())
                val redeem = action == "verify" || action == "reset"
                if (redeem) {
                    fields["code"] = code.trim()
                    fields["password"] = password
                }
                request(action, fields)
                if (redeem) navigate("login", "Пароль сохранён. Войдите в дневник.")
                else
                    navigate(
                        if (action == "forgot") "reset" else "verify",
                        "Если адрес подходит, придёт письмо с кодом. Введите его в течение 15 минут.",
                    )
            } catch (e: Exception) {
                message = emailError(e)
            } finally {
                busy = false
            }
        }
    }
    Input("Электронная почта", email, enabled && !proof, true) { email = it }
    if (proof) Input("Код из письма", code, enabled) { code = it }
    if (proof || mode == "login")
        Input(if (proof) "Новый пароль" else "Пароль", password, enabled) { password = it }
    if (proof) Hint("От 15 до 128 символов")
    if (message.isNotEmpty()) Hint(message)
    else if (mode == "login" && error != null) FailureText(error)
    val title =
        when (mode) {
            "login" -> "Войти"
            "verify" -> "Подтвердить почту"
            "reset" -> "Сохранить пароль"
            else -> "Получить код"
        }
    ActionButton(
        title,
        enabled &&
            email.isNotBlank() &&
            when {
                proof -> code.isNotBlank() && password.length in 15..128
                mode == "login" -> password.isNotEmpty()
                else -> true
            },
    ) {
        send(mode)
    }
    if (proof)
        TextButton(
            onClick = { send(if (mode == "reset") "forgot" else "resend") },
            enabled = enabled,
        ) {
            Text("Отправить код ещё раз")
        }
    if (mode == "login") {
        OutlinedButton(onClick = { navigate("register") }, enabled = enabled) {
            Text("Создать аккаунт")
        }
        TextButton(onClick = { navigate("forgot") }, enabled = enabled) { Text("Забыли пароль?") }
        TextButton(onClick = back, enabled = !busy && !connecting) { Text("Войти по логину") }
    } else TextButton(onClick = { navigate("login") }, enabled = enabled) { Text("Ко входу") }
}

@Composable
fun EmailSettings(p: Profile, model: DiaryViewModel) {
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf(false) }
    var current by remember { mutableStateOf("") }
    var next by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    fun submit(action: String) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val values =
                    if (action == "change-password") mapOf("current" to current, "password" to next)
                    else emptyMap()
                model.manage(p, action, values)
            } catch (e: Exception) {
                error = emailError(e)
            } finally {
                busy = false
            }
        }
    }
    SheetCard {
        Text("Безопасность", style = MaterialTheme.typography.titleMedium)
        if (editing) {
            Hint("Новый пароль от 15 до 128 символов завершит все сеансы.")
            Input("Текущий пароль", current, !busy) { current = it }
            Input("Новый пароль", next, !busy) { next = it }
            ActionButton(
                "Сохранить пароль",
                !busy && current.isNotEmpty() && next.length in 15..128,
            ) {
                submit("change-password")
            }
        }
        TextButton(
            onClick = {
                editing = !editing
                current = ""
                next = ""
                error = ""
            },
            enabled = !busy,
        ) {
            Text(if (editing) "Отмена" else "Сменить пароль")
        }
        OutlinedButton(onClick = { submit("revoke-all") }, enabled = !busy) {
            Text("Выйти на всех устройствах")
        }
        if (error.isNotEmpty()) FailureText(error)
    }
}
