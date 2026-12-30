package ru.neroops.feature

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.time.*
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import ru.neroops.*
import ru.neroops.data.local.*
import ru.neroops.data.remote.*

internal enum class Tab(val title: String, val icon: ImageVector) {
    TODAY("Сегодня", Icons.Default.Home),
    HISTORY("История", Icons.Default.DateRange),
    REPORTS("Отчёты", Icons.AutoMirrored.Filled.List),
    PROFILE("Профиль", Icons.Default.Person),
}

@Composable
internal fun DiaryBar(active: Tab, select: (Tab) -> Unit, add: (() -> Unit)?) {
    val addButton: @Composable () -> Unit = {
        if (add != null) {
            FilledIconButton(
                onClick = add,
                modifier = Modifier.size(48.dp),
                shape = MaterialTheme.shapes.medium,
            ) {
                Icon(Icons.Default.Add, "Добавить запись", Modifier.size(30.dp))
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Reserve the middle action before checking the space for scaled Cyrillic labels.
        val space = maxWidth - (if (add != null) 48.dp else 0.dp)
        if (space < 264.dp * LocalDensity.current.fontScale) {
            Surface(color = MaterialTheme.colorScheme.surface) {
                Row(
                    Modifier.fillMaxWidth().windowInsetsPadding(NavigationBarDefaults.windowInsets),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    for ((index, pair) in Tab.entries.chunked(2).withIndex()) {
                        if (index == 1) addButton()
                        Column(Modifier.weight(1f)) {
                            for (item in pair) {
                                Surface(
                                    selected = active == item,
                                    onClick = { select(item) },
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                    shape = MaterialTheme.shapes.medium,
                                    color = if (item == active) MaterialTheme.colorScheme.primaryContainer
                                        else MaterialTheme.colorScheme.surface,
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(item.title, textAlign = TextAlign.Center,
                                            style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } else {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                for (item in Tab.entries) {
                    if (item == Tab.REPORTS) addButton()
                    NavigationBarItem(
                        selected = active == item,
                        onClick = { select(item) },
                        label = { Text(item.title) },
                        icon = { Icon(item.icon, null) },
                        colors = NavigationBarItemDefaults.colors(
                            indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                            selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
fun DiaryScreen(p: Profile, state: DiaryState, model: DiaryViewModel) {
    var tab by rememberSaveable { mutableStateOf(Tab.TODAY) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var choosing by rememberSaveable { mutableStateOf(false) }
    var dose by rememberSaveable(
        p.session,
        saver = Saver<MutableState<Dose?>, String>(
            save = { state -> state.value?.let { wire.encodeToString(it) } },
            restore = { mutableStateOf(Dose.restore(p.session, it)) },
        ),
    ) { mutableStateOf<Dose?>(null) }
    var editType by rememberSaveable { mutableStateOf<String?>(null) }
    var original by rememberSaveable { mutableStateOf<String?>(null) }
    var petSnapshot by rememberSaveable { mutableStateOf<String?>(null) }
    var correction by rememberSaveable { mutableStateOf<String?>(null) }
    val tabStates = rememberSaveableStateHolder()
    val op = state.operations.find { it.id == correction }
    val entry = state.entries.find { it.id == selected }
    val scope = rememberCoroutineScope()
    val messages = remember { SnackbarHostState() }
    val day by
        produceState(LocalDate.now(ZoneId.of(p.zone)), p.zone) {
            while (true) {
                value = LocalDate.now(ZoneId.of(p.zone))
                delay(30_000)
            }
        }
    val login = { model.login.value = LoginState(show = true) }
    val sync: () -> Unit = {
        scope.launch {
            try {
                model.retry(p)
            } catch (e: Exception) {
                messages.showSnackbar(uiError(e))
            }
        }
    }
    fun start(type: String) {
        choosing = false
        dose = null
        original = null
        correction = null
        editType = type
    }
    fun revert() {
        if (petSnapshot != null) petSnapshot = null
        else if (selected != null) selected = null else tab = Tab.TODAY
    }
    BackHandler(enabled = selected != null || tab != Tab.TODAY || petSnapshot != null) { revert() }
    if (choosing) PickKind({ choosing = false }, ::start)
    val root = editType == null && entry == null && petSnapshot == null
    Scaffold(
        snackbarHost = { SnackbarHost(messages) },
        contentWindowInsets = WindowInsets.safeDrawing,
        bottomBar = {
            if (root) {
                DiaryBar(
                    active = tab,
                    select = { selected = null; tab = it },
                    add = if (p.writable) ({ choosing = true }) else null,
                )
            }
        },
    ) { insets ->
        Box(
            Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets),
            contentAlignment = Alignment.TopCenter,
        ) {
            Box(Modifier.widthIn(max = 690.dp).fillMaxSize()) {
                when {
                    editType != null ->
                        EditEntry(
                            p,
                            model,
                            checkNotNull(editType),
                            original?.let { wire.decodeFromString<Entry>(it) },
                            dose = dose,
                            dismiss = { editType = null; dose = null },
                            saved = {
                                editType = null
                                dose = null
                                correction = null
                            },
                            correcting = op,
                        )
                    petSnapshot != null ->
                        EditPet(
                            p,
                            model,
                            wire.decodeFromString(checkNotNull(petSnapshot)),
                            p.pet(),
                            op,
                        ) {
                            petSnapshot = null
                            correction = null
                        }
                    entry != null ->
                        Detail(
                            p,
                            state,
                            entry,
                            model,
                            { selected = null },
                            { request ->
                                correction = request?.id
                                original = wire.encodeToString(entry)
                                editType = entry.type
                            },
                            login,
                        )
                    tab == Tab.PROFILE ->
                        ProfileScreen(
                            p,
                            state,
                            model,
                            sync,
                            login,
                            edit = { request ->
                                correction = request?.id
                                petSnapshot = if (request == null) p.petJson else request.remote
                            },
                            open = { selected = it },
                        )
                    tab == Tab.REPORTS -> ReportsScreen(p, state, day, model)
                    else ->
                        tabStates.SaveableStateProvider(tab.name) {
                            Journal(
                                state,
                                model,
                                p,
                                tab == Tab.HISTORY,
                                day,
                                ::start,
                                { choosing = true },
                                { selected = it.id },
                                sync,
                                login,
                                { selectedDose ->
                                    start("medication")
                                    dose = selectedDose
                                },
                            )
                        }
                }
            }
        }
    }
}

@Composable
private fun ProfileScreen(
    p: Profile,
    state: DiaryState,
    model: DiaryViewModel,
    sync: () -> Unit,
    login: () -> Unit,
    edit: (Operation?) -> Unit,
    open: (String) -> Unit,
) {
    val petOp = state.operations.firstOrNull { it.target == PET_TARGET }
    val scope = rememberCoroutineScope()
    var accept by remember { mutableStateOf(false) }
    var signingOut by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    if (signingOut)
        ConfirmDialog(
            "Выйти из дневника?",
            "Данные входа будут удалены с телефона. Записи и очередь останутся. Для отправки войдите в тот же дневник.",
            "Выйти",
            { signingOut = false },
        ) {
            signingOut = false
            model.signOut(p)
        }
    Column(
        Modifier.fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 17.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ScreenTitle("Профиль")
        ExerciseButton(p, model)
        SheetCard {
            PetFields(p.pet())
            if (petOp == null && p.writable) {
                OutlinedButton(onClick = { edit(null) }) { Text("Изменить профиль") }
            } else if (petOp != null) {
                Text(petOp.status(), style = MaterialTheme.typography.labelLarge)
                if (petOp.message != null) FailureText(petOp.message)
                if (petOp.phase in setOf(Phase.CONFLICT, Phase.INVALID)) {
                    if (petOp.remote != null) {
                        HorizontalDivider()
                        Hint("На сервере")
                        PetFields(wire.decodeFromString(petOp.remote))
                    }
                    Row {
                        if (petOp.remote != null) {
                            TextButton(onClick = { edit(petOp) }) { Text("Сверить поля") }
                        } else {
                            TextButton(onClick = sync) { Text("Загрузить версию сервера") }
                        }
                        TextButton(onClick = { accept = true }) { Text("Принять с сервера") }
                    }
                    if (error != null) FailureText(error!!)
                    if (accept)
                        ConfirmDialog(
                            "Принять профиль с сервера?",
                            "Изменения на телефоне будут отменены.",
                            "Принять",
                            { accept = false },
                        ) {
                            accept = false
                            scope.launch {
                                try {
                                    model.acceptPet(p, petOp)
                                } catch (e: Exception) {
                                    error = uiError(e)
                                }
                            }
                        }
                }
            }
        }
        SheetCard {
            Text("Синхронизация", style = MaterialTheme.typography.titleMedium)
            Hint("${p.login} · ${p.zone}")
            SyncNotice(p, state, sync, login)
            p.lastFull?.let {
                Hint(
                    "Последняя сверка · ${p.local(it).format(DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm"))}"
                )
            }
            if (state.pending > 0) {
                Text("Ожидают отправки · ${state.pending}", fontWeight = FontWeight.SemiBold)
                for (op in
                    state.operations.filter { it.afterId == null && it.target != PET_TARGET }) {
                    val item = state.entries.find { it.id == op.target } ?: continue
                    TextButton(onClick = { open(op.target) }) {
                        Text("${item.title()} · ${op.status()}", maxLines = 2)
                    }
                }
            }
            if (state.others > 0)
                Hint("В других профилях осталось неотправленных событий — ${state.others}")
            OutlinedButton(onClick = login) { Text("Войти или сменить профиль") }
            TextButton(onClick = { signingOut = true }) { Text("Выйти на этом устройстве") }
        }
        if (p.emailExpiry() != null) EmailSettings(p, model)
        ExportCard(p, state.pending, model)
        Hint("NeroOps ${BuildConfig.VERSION_NAME} · ${BuildConfig.VERSION_CODE}")
        Spacer(Modifier.height(14.dp))
    }
}
