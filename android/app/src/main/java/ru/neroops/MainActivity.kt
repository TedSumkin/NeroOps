package ru.neroops

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import ru.neroops.data.local.*
import ru.neroops.data.remote.*
import ru.neroops.data.sync.SyncWork
import ru.neroops.feature.*

class NeroApp : Application() {
    val serverOrigin by lazy { runCatching { origin(BuildConfig.SERVER_ADDRESS) }.getOrNull() }

    fun serves(profile: Profile): Boolean = serverOrigin == profile.address

    val reminders by lazy { ru.neroops.reminders.ReminderAlarm(this) }
    private val keys by lazy { StorageKeys.load(this) }
    val store by lazy { Store(DiaryDb.open(this, keys)) }
    val files by lazy { PrivateFiles(filesDir.resolve("pending"), keys.fileKey) }
    private val startup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val ready by lazy {
        startup.async {
            check(cacheDir.resolve("exports").deleteRecursively())
            check(cacheDir.resolve("open").deleteRecursively())
            val pending = store.dao.files()
            if (keys.migrating) files.migrate(pending)
            files.cleanup(pending)
            keys.finish()
            true // Preserve the Deferred<Boolean> contract of the signed upgrade driver.
        }
    }

    suspend fun awaitStorage(): Boolean =
        try {
            ready.await()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }

    override fun onCreate() {
        super.onCreate()
        ready.start()
        // Constructing the reminder monitor accesses Room, including after an APK upgrade.
        startup.launch {
            if (awaitStorage()) reminders.monitor(startup)
        }
    }
}

class MainActivity : ComponentActivity() {
    private val model by viewModels<DiaryViewModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            NeroTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    // Do not instantiate the view model until both migrations have completed.
                    var unlocked by remember { mutableStateOf<Boolean?>(null) }
                    LaunchedEffect(Unit) {
                        unlocked = (application as NeroApp).awaitStorage()
                    }
                    if (unlocked != true) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            if (unlocked == null) CircularProgressIndicator()
                            else Text("Не удалось открыть локальный дневник. Синхронизация остановлена. " +
                                "Проверьте свободное место и доступ к ключу. Не удаляйте данные приложения.")
                        }
                        return@Surface
                    }
                    LifecycleEventEffect(Lifecycle.Event.ON_START) { model.refresh() }
                    val screen by model.state.collectAsStateWithLifecycle()
                    val auth by model.login.collectAsStateWithLifecycle()
                    val profile = screen.profile
                    LaunchedEffect(profile?.session) {
                        profile?.emailExpiry()?.let { deadline ->
                            delay((deadline * 1000 - System.currentTimeMillis()).coerceAtLeast(0))
                            model.signOut(profile, revoked = true)
                        }
                    }
                    when {
                        screen.loading ->
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator()
                            }
                        profile == null || auth.show ->
                            LoginScreen(
                                profile,
                                screen.pending + screen.others,
                                auth.busy,
                                auth.error,
                                model.serverConfigured,
                                if (profile == null) null else model::stay,
                                model::connect,
                                model::emailStep,
                            )
                        else -> key(profile.session) { DiaryScreen(profile, screen, model) }
                    }
                }
            }
        }
    }
}

data class LoginState(
    val show: Boolean = false,
    val busy: Boolean = false,
    val error: String? = null,
)

data class DiaryState(
    val loading: Boolean = false,
    val profile: Profile? = null,
    val entries: List<Entry> = emptyList(),
    val operations: List<Operation> = emptyList(),
    val files: List<PendingFile> = emptyList(),
    val others: Int = 0,
    val walk: WalkDraft? = null,
) {
    val pending: Int
        get() = operations.distinctBy { it.target }.size
}

@OptIn(ExperimentalCoroutinesApi::class)
class DiaryViewModel(application: Application) : DiaryActions(application) {
    val login = MutableStateFlow(LoginState())
    val serverConfigured: Boolean
        get() = app.serverOrigin != null

    val state =
        dao.watchActive()
            .flatMapLatest { active ->
                val p = active?.takeIf { app.serves(it) && !it.expired() }
                if (p == null) dao.watchOtherPending("").map { count -> DiaryState(others = count) }
                else
                    combine(
                        dao.watchEntries(p.id),
                        dao.watchOps(p.id),
                        dao.watchFiles(p.id),
                        dao.watchOtherPending(p.id),
                        dao.watchWalk(p.id),
                    ) { rows, ops, files, others, walk ->
                        DiaryState(false, p, rows.map { it.entry() }, ops, files, others, walk)
                    }
            }
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.Eagerly, DiaryState(loading = true))

    fun stay() {
        login.value = LoginState()
    }

    suspend fun emailStep(action: String, fields: Map<String, String>) {
        val server = app.serverOrigin ?: throw ApiProblem(Action.HALT, BAD_DATA)
        accountService(server).email(action, fields).checkStatus()
    }

    suspend fun manage(p: Profile, action: String, fields: Map<String, String>) {
        store.current(p)
        require(app.serves(p) && p.emailExpiry() != null)
        interactiveService(p).account(action, fields).checkStatus()
        signOut(p, revoked = true)
    }

    fun signOut(p: Profile, revoked: Boolean = false) =
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val api =
                    if (!revoked && p.emailExpiry() != null && app.serves(p))
                        runCatching { p.openService() }.getOrNull()
                    else null
                // Invalidate the session first so a delayed response cannot
                // resurrect credentials or mark the next session's work as sent.
                store.update(p) {
                    it.copy(active = false, secret = null, halted = true, session = freshId())
                }
                SyncWork.pause(app, p.id)
                Vault.forget(p.id)
                if (
                    api != null &&
                        runCatching { api.account("logout", emptyMap()).checkStatus() }.isFailure
                ) {
                    login.value =
                        LoginState(
                            show = true,
                            error =
                                "Вы вышли на телефоне. Для отзыва всех сессий войдите при наличии сети.",
                        )
                }
            } catch (_: StaleSession) {
                return@launch
            } catch (_: Exception) {
                login.value =
                    LoginState(
                        show = true,
                        error = "Выход не завершён. Проверьте хранилище устройства.",
                    )
            }
        }

    fun refresh() =
        viewModelScope.launch(Dispatchers.IO) {
            app.ready.await()
            dao.active()
                ?.takeIf { !it.halted && app.serves(it) }
                ?.let { SyncWork.enqueue(app, it.id) }
        }

    fun connect(username: String, password: String, email: Boolean) {
        if (login.value.busy) return
        login.value = LoginState(true, true)
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val address =
                    app.serverOrigin
                        ?: throw ApiProblem(Action.HALT, "В этой сборке не настроено подключение.")
                val account =
                    if (email)
                        accountService(address)
                            .login(mapOf("email" to username, "password" to password))
                            .checkedBody()
                    else null
                val user = account?.email ?: username
                val credential = account?.token ?: password
                val api =
                    try {
                        service(address, user, credential, bearer = email)
                    } catch (_: IllegalArgumentException) {
                        throw ApiProblem(
                            Action.CORRECT,
                            "Проверьте логин. Он не должен содержать двоеточие.",
                        )
                    }
                val diary = api.connect()
                val id = profileKey(address, user, diary.pet.id)
                val secret =
                    try {
                        Vault.seal(id, credential)
                    } catch (_: java.security.GeneralSecurityException) {
                        Vault.forget(id)
                        Vault.seal(id, credential)
                    }
                val sealed = if (account != null) "mail:${account.expires}:$secret" else secret
                val profile = Profile.from(address, user, sealed, diary)
                require(!profile.expired())
                dao.active()?.let { SyncWork.pause(app, it.id) }
                store.activate(profile, diary)
                SyncWork.enqueue(app, profile.id)
                state.first { it.profile?.session == profile.session }
                stay()
            } catch (error: Exception) {
                val issue = failure(error)
                val message =
                    if (email && issue.code == 401) "Проверьте почту и пароль." else issue.message
                login.value = LoginState(show = true, error = message)
            }
        }
    }
}
