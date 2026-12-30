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
        }
    }

    override fun onCreate() {
        super.onCreate()
        ready.start()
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
                        unlocked = try {
                            (application as NeroApp).ready.await()
                            true
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            false
                        }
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
                val p = active?.takeIf(app::serves)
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

    fun signOut(p: Profile) =
        viewModelScope.launch(Dispatchers.IO) {
            try {
                // Invalidate the session first so a delayed response cannot
                // resurrect credentials or mark the next session's work as sent.
                store.update(p) {
                    it.copy(active = false, secret = null, halted = true, session = freshId())
                }
                SyncWork.pause(app, p.id)
                Vault.forget(p.id)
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

    fun connect(username: String, password: String) {
        if (login.value.busy) return
        login.value = LoginState(true, true)
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val address =
                    app.serverOrigin
                        ?: throw ApiProblem(Action.HALT, "В этой сборке не настроено подключение.")
                val api =
                    try {
                        service(address, username, password)
                    } catch (_: IllegalArgumentException) {
                        throw ApiProblem(
                            Action.CORRECT,
                            "Проверьте логин. Он не должен содержать двоеточие.",
                        )
                    }
                val diary = api.connect()
                val id = profileKey(address, username, diary.pet.id)
                val secret =
                    try {
                        Vault.seal(id, password)
                    } catch (_: java.security.GeneralSecurityException) {
                        Vault.forget(id)
                        Vault.seal(id, password)
                    }
                val profile = Profile.from(address, username, secret, diary)
                dao.active()?.let { SyncWork.pause(app, it.id) }
                store.activate(profile, diary)
                SyncWork.enqueue(app, profile.id)
                state.first { it.profile?.session == profile.session }
                stay()
            } catch (error: Exception) {
                login.value = LoginState(show = true, error = failure(error).message)
            }
        }
    }
}
