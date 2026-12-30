package ru.neroops.feature

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.neroops.BuildConfig
import ru.neroops.R
import ru.neroops.data.local.Profile

@Composable
fun LoginScreen(
    profile: Profile?,
    pending: Int,
    busy: Boolean,
    error: String?,
    onCancel: (() -> Unit)? = null,
    connect: (String, String, String) -> Unit,
) {
    var address by rememberSaveable(profile?.id) {
        mutableStateOf(profile?.address ?: BuildConfig.DEFAULT_SERVER_ADDRESS)
    }
    var login by rememberSaveable(profile?.id) { mutableStateOf(profile?.login.orEmpty()) }
    // Password text must not enter saved state or the IME's learning dictionary.
    var password by remember { mutableStateOf("") }
    BackHandler(enabled = busy || onCancel != null) { if (!busy) onCancel?.invoke() }
    Column(
        Modifier.fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            Modifier.widthIn(max = 460.dp).fillMaxWidth().padding(vertical = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Image(
                    painterResource(R.drawable.neroops),
                    null,
                    Modifier.size(51.dp).clip(MaterialTheme.shapes.medium),
                )
                Spacer(Modifier.width(13.dp))
                Column {
                    Text(
                        "NeroOps",
                        fontWeight = FontWeight.Bold,
                        fontSize = 23.sp,
                        letterSpacing = (-0.5).sp,
                    )
                    Hint("Дневник питомца")
                }
            }
            Spacer(Modifier.height(9.dp))
            Text(
                if (profile == null) "Добро пожаловать" else "Вход в дневник",
                style = MaterialTheme.typography.headlineLarge,
            )
            Hint(
                if (pending == 0) "Укажите адрес NeroOps и данные для входа в дневник."
                else "В очереди на телефоне — $pending. Для отправки вернитесь в тот же профиль."
            )
            OutlinedTextField(
                address,
                { address = it },
                Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                singleLine = true,
                label = { Text("Адрес сервера") },
                placeholder = { Text("https://адрес:8443") },
                keyboardOptions =
                    KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
            )
            OutlinedTextField(
                login,
                { login = it },
                Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                singleLine = true,
                label = { Text("Логин") },
                keyboardOptions =
                    KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
            )
            OutlinedTextField(
                password,
                { password = it },
                Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                singleLine = true,
                label = { Text("Пароль") },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions =
                    KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Done,
                    ),
            )
            if (error != null) FailureText(error)
            ActionButton(
                if (busy) "Подключаемся…" else "Подключить дневник",
                !busy && address.isNotBlank() && login.isNotBlank() && password.isNotEmpty(),
            ) {
                connect(address.trim(), login.trim(), password)
            }
            Hint("Подключение по HTTPS. Пароль хранится на этом устройстве в зашифрованном виде.")
            if (onCancel != null)
                TextButton(onClick = onCancel, enabled = !busy) { Text("Вернуться к дневнику") }
        }
    }
}
