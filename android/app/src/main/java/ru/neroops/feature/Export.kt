package ru.neroops.feature

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.*
import ru.neroops.DiaryViewModel
import ru.neroops.data.local.Profile
import ru.neroops.data.local.TemporaryFiles
import ru.neroops.data.local.downloadArchive

private suspend fun writeArchive(context: Context, file: File, uri: Uri) =
    withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        try {
            val saved =
                checkNotNull(resolver.openOutputStream(uri, "wt")).use { out ->
                    TemporaryFiles.input(file).use { source -> source.copyTo(out, 128 * 1024) }
                }
            check(saved == TemporaryFiles.channel(file).use { it.size() })
        } catch (e: Exception) {
            val deleted = runCatching {
                DocumentsContract.deleteDocument(resolver, uri)
            }.getOrDefault(false)
            if (e is CancellationException) throw e
            throw IllegalArgumentException(
                if (deleted) "Запись не завершилась. Неполный файл удалён."
                else "Запись не завершилась. Удалите неполный ZIP в выбранной папке."
            )
        } finally {
            file.delete()
        }
    }

@Composable
fun ExportCard(p: Profile, pending: Int, model: DiaryViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var temporary by rememberSaveable { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var warning by remember { mutableStateOf(false) }
    val create =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/zip")
        ) { uri ->
            val file = temporary?.let { File(context.cacheDir.resolve("exports"), it) }
            temporary = null
            if (file == null || !file.isFile) {
                result = "Временный архив недоступен. Повторите экспорт."
            } else if (uri == null) {
                file.delete()
                result = "Экспорт отменён"
            } else {
                busy = true
                scope.launch {
                    try {
                        writeArchive(context, file, uri)
                        result = "Архив сохранён"
                    } catch (e: Exception) {
                        result = uiError(e)
                    } finally {
                        busy = false
                    }
                }
            }
        }
    fun download() {
        busy = true
        result = null
        scope.launch {
            var ready: File? = null
            try {
                withContext(Dispatchers.IO) {
                    ready =
                        downloadArchive(
                            context.cacheDir.resolve("exports"),
                            model.session(p),
                            p.petId,
                        )
                }
                temporary = checkNotNull(ready).name
                create.launch("NeroOps-${LocalDate.now()}.zip")
                ready = null
            } catch (e: Exception) {
                temporary = null
                result = uiError(e)
            } finally {
                ready?.delete()
                busy = false
            }
        }
    }
    if (warning)
        ConfirmDialog(
            "В очереди — $pending",
            "В ZIP попадут только подтверждённые сервером данные.",
            "Скачать",
            { warning = false },
        ) {
            warning = false
            download()
        }
    SheetCard {
        Text("Экспорт", style = MaterialTheme.typography.titleMedium)
        Hint("Записи в JSON и CSV, профиль и все вложения с сервера. Архив не зашифрован.")
        if (result != null) Text(result!!)
        if (busy) LinearProgressIndicator()
        ActionButton(
            if (busy) "Проверяем архив…" else "Сохранить ZIP",
            !busy && temporary == null,
        ) {
            if (pending > 0) warning = true else download()
        }
    }
}
