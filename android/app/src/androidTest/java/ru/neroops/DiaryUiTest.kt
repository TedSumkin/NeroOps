package ru.neroops

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.runner.RunWith
import ru.neroops.data.local.*
import ru.neroops.data.remote.*
import ru.neroops.data.sync.SyncWork
import ru.neroops.data.sync.SyncWorker

@RunWith(AndroidJUnit4::class)
class DiaryUiTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun waitFor(text: String) {
        compose.waitUntil(20_000) {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun picksAnExerciseFromTheEncryptedOfflineCopy() {
        Assume.assumeTrue(BuildConfig.SERVER_ADDRESS == STAND_ORIGIN)
        val app = compose.activity.application as NeroApp
        val store = app.store
        val login = freshId()
        val id = profileKey(STAND_ORIGIN, login, petId)
        val profile = Profile.from(STAND_ORIGIN, login, Vault.seal(id, "synthetic"), diary())
            .copy(halted = true, blockedUntil = System.currentTimeMillis() + 120_000)
        val prefs = app.getSharedPreferences("exercise-cache", android.content.Context.MODE_PRIVATE)
        val name = "Рядом, шаг"
        val exercise = Exercise(freshId(), petId, name, listOf("https://example.org/watch"), 1)
        val key = "exercises.$id"
        try {
            runBlocking {
                app.ready.await()
                store.activate(profile, diary())
                store.dao.saveProfile(profile)
            }
            val encrypted = Vault.seal(key, wire.encodeToString(listOf(exercise)))
            prefs.edit().putString(id, encrypted).apply()
            waitFor("История")
            val training = hasText("Дрессировка")
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(training)
            compose.onNode(training).performClick()
            compose.onNodeWithText("Длительность, мин *").performTextInput("8")
            compose.onNodeWithText("Упражнения").performScrollTo().performClick()
            waitFor(name)
            compose.onNodeWithText(name).performScrollTo().performClick()
            compose.onNodeWithText("Сохранить запись").performScrollTo().performClick()
            waitFor("История")
            runBlocking {
                val entry = store.dao.entries(id).single().entry()
                Assert.assertEquals("""["Рядом, шаг"]""", entry.payload["commands"].toString())
            }
        } finally {
            runBlocking {
                SyncWork.pause(app, id)
                store.dao.pauseAll()
                for (row in store.dao.entries(id)) {
                    store.dao.removeGroup(id, row.id)
                    store.dao.removeEntry(id, row.id)
                }
                Vault.forget(id)
                Vault.forget(key)
                prefs.edit().remove(id).apply()
            }
        }
    }

    @Test
    fun timesWalkAndQueuesCorrectedDurationOffline() {
        Assume.assumeTrue(BuildConfig.SERVER_ADDRESS == STAND_ORIGIN)
        val app = compose.activity.application as NeroApp
        val store = app.store
        val login = freshId()
        val id = profileKey(STAND_ORIGIN, login, petId)
        val profile =
            Profile.from(STAND_ORIGIN, login, Vault.seal(id, "synthetic"), diary())
                .copy(halted = true)
        try {
            runBlocking {
                app.ready.await()
                store.activate(profile, diary())
            }
            waitFor("История")
            val list = compose.onNode(hasScrollToIndexAction())
            fun tap(label: String) {
                list.performScrollToNode(hasText(label))
                compose.onNodeWithText(label).performClick()
            }
            tap("Начать прогулку")
            waitFor("Завершить прогулку")
            tap("Завершить прогулку")
            waitFor("Длительность, мин")
            compose.onNodeWithText("Длительность, мин").performTextReplacement("17")
            tap("Сохранить прогулку")
            waitFor("Начать прогулку")
            runBlocking {
                val entry = store.dao.entries(id).single().entry()
                Assert.assertEquals("walk", entry.type)
                Assert.assertEquals("17", entry.payload["duration_minutes"].toString())
                Assert.assertTrue(entry.payload.containsKey("ended_at"))
                Assert.assertEquals(Change.CREATE, store.dao.operations(id).single().kind)
            }
        } finally {
            runBlocking {
                SyncWork.pause(app, id)
                store.dao.pauseAll()
                for (row in store.dao.entries(id)) {
                    store.dao.removeGroup(id, row.id)
                    store.dao.removeEntry(id, row.id)
                }
                Vault.forget(id)
            }
        }
    }

    @Test
    fun todayOffersEveryEntryTypeAndSavesTrainingOffline() {
        Assume.assumeTrue(BuildConfig.SERVER_ADDRESS == STAND_ORIGIN)
        val app = compose.activity.application as NeroApp
        val store = app.store
        val login = freshId()
        val id = profileKey(STAND_ORIGIN, login, petId)
        val profile =
            Profile.from(STAND_ORIGIN, login, Vault.seal(id, "synthetic"), diary())
                .copy(halted = true)
        try {
            runBlocking {
                app.ready.await()
                store.activate(profile, diary())
            }
            waitFor("История")
            val list = compose.onNode(hasScrollToIndexAction())
            val allTypes = hasText("Все типы записей")
            list.performScrollToNode(allTypes)
            compose.onNode(allTypes).performClick()
            for (label in
                listOf(
                    "Кормление",
                    "Прогулка",
                    "Лекарство",
                    "Симптом",
                    "Самочувствие",
                    "Вес",
                    "Дрессировка",
                    "Ветеринар",
                    "Заметка",
                )) {
                compose.onNode(hasText(label) and hasAnyAncestor(isDialog())).assertHasClickAction()
            }
            compose.onNodeWithContentDescription("Закрыть").performClick()
            val training = hasText("Дрессировка")
            list.performScrollToNode(training)
            compose.onNode(training).performClick()
            compose.onNodeWithText("Длительность, мин *").performTextInput("12")
            compose.onNodeWithText("Команды, по одной в строке").performTextInput("Рядом\nСидеть")
            compose.onNodeWithText("Сохранить запись").performScrollTo().performClick()
            waitFor("История")
            runBlocking {
                val entry = store.dao.entries(id).single().entry()
                Assert.assertEquals("training", entry.type)
                Assert.assertEquals("12", entry.payload["duration_minutes"].toString())
                Assert.assertEquals("[\"Рядом\",\"Сидеть\"]", entry.payload["commands"].toString())
                Assert.assertEquals(Change.CREATE, store.dao.operations(id).single().kind)
            }
        } finally {
            runBlocking {
                SyncWork.pause(app, id)
                store.dao.pauseAll()
                for (row in store.dao.entries(id)) {
                    store.dao.removeGroup(id, row.id)
                    store.dao.removeEntry(id, row.id)
                }
                Vault.forget(id)
            }
        }
    }

    @Test
    fun deleteConfirmationCannotDeleteANewerVersion() {
        Assume.assumeTrue(BuildConfig.SERVER_ADDRESS == STAND_ORIGIN)
        val app = compose.activity.application as NeroApp
        val store = app.store
        val login = freshId()
        val id = profileKey(STAND_ORIGIN, login, petId)
        val profile =
            Profile.from(STAND_ORIGIN, login, Vault.seal(id, "synthetic"), diary())
                .copy(halted = true)
        val original =
            note("До открытия подтверждения")
                .copy(
                    version = 1,
                    occurred_at = Instant.now().toString(),
                )
        val updated = original.copy(version = 2, note = "Правка в браузере")
        try {
            runBlocking {
                app.ready.await()
                store.activate(profile, diary())
                store.dao.saveEntry(original.row(id))
            }
            waitFor("История")
            compose.onNodeWithText("История").performClick()
            waitFor(checkNotNull(original.note))
            compose.onNodeWithText(checkNotNull(original.note)).performClick()
            compose.onNodeWithText("Удалить запись").performScrollTo().performClick()
            runBlocking { store.dao.saveEntry(updated.row(id)) }
            waitFor(checkNotNull(updated.note))
            compose.onNode(hasText("Удалить") and hasAnyAncestor(isDialog())).performClick()
            compose.waitUntil(10_000) { runBlocking { store.dao.operations(id).isNotEmpty() } }
            runBlocking {
                val deletion = store.dao.operations(id).single()
                Assert.assertEquals(Change.DELETE, deletion.kind)
                Assert.assertEquals(Phase.CONFLICT, deletion.phase)
                Assert.assertEquals(original.version, deletion.baseVersion)
                Assert.assertEquals(updated, wire.decodeFromString<Entry>(deletion.remote!!))
            }
        } finally {
            runBlocking {
                SyncWork.pause(app, id)
                store.dao.pauseAll()
                store.dao.removeGroup(id, original.id)
                store.dao.removeEntry(id, original.id)
                Vault.forget(id)
            }
        }
    }

    @Test
    fun signOutErasesAccessButKeepsTheOfflineQueue() {
        Assume.assumeTrue(BuildConfig.SERVER_ADDRESS == STAND_ORIGIN)
        val app = compose.activity.application as NeroApp
        val store = app.store
        val item = note()
        val login = freshId()
        val id = profileKey(STAND_ORIGIN, login, petId)
        val cipher = Vault.seal(id, "synthetic")
        val profile = Profile.from(STAND_ORIGIN, login, cipher, diary()).copy(halted = true)
        try {
            runBlocking {
                app.ready.await()
                store.activate(profile, diary())
                store.create(id, item)
            }
            waitFor("Профиль")
            compose.onNodeWithText("Профиль").performClick()
            compose.onNodeWithText("Выйти на этом устройстве").performScrollTo().performClick()
            compose.onNode(hasText("Выйти") and hasAnyAncestor(isDialog())).performClick()
            waitFor("Пароль")
            compose.onNodeWithText("В очереди на телефоне", substring = true).assertExists()
            runBlocking {
                Assert.assertNull(store.dao.active())
                Assert.assertNull(store.dao.profile(id)?.secret)
                Assert.assertEquals(item.id, store.dao.operations(id).single().target)
                Assert.assertEquals(item, store.dao.row(id, item.id)?.entry())
            }
            Assert.assertTrue(runCatching { Vault.open(id, cipher) }.isFailure)
        } finally {
            runBlocking {
                store.dao.pauseAll()
                store.dao.removeGroup(id, item.id)
                store.dao.removeEntry(id, item.id)
                Vault.forget(id)
            }
        }
    }

    @Test
    fun keepsOldServerQueueWithoutOpeningThatDiary() {
        val app = compose.activity.application as NeroApp
        val store = app.store
        val address = "https://127.0.0.1:18444"
        val login = freshId()
        val id = profileKey(address, login, petId)
        val profile = Profile.from(address, login, Vault.seal(id, "synthetic"), diary())
        val item = note("Очередь старого сервера")
        try {
            runBlocking {
                app.ready.await()
                store.activate(profile, diary())
                store.create(id, item)
            }
            compose.waitUntil(20_000) {
                compose
                    .onAllNodesWithText("В очереди на телефоне", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithText("Подключить дневник").assertExists()
            compose.onNodeWithText("История").assertDoesNotExist()
            compose.onNodeWithText(address).assertDoesNotExist()
            runBlocking {
                val stored = store.current(profile)
                val worker =
                    TestListenableWorkerBuilder<SyncWorker>(app)
                        .setInputData(workDataOf("profile" to id))
                        .build()
                worker.doWork()
                Assert.assertEquals(stored, store.current(profile))
                Assert.assertEquals(item, store.dao.row(id, item.id)?.entry())
                Assert.assertEquals(item.id, store.dao.operations(id).single().target)
            }
        } finally {
            runBlocking {
                SyncWork.pause(app, id)
                store.dao.pauseAll()
                store.dao.removeGroup(id, item.id)
                store.dao.removeEntry(id, item.id)
                Vault.forget(id)
            }
        }
    }

    @Test
    fun logsInAndCreatesAnEntryThroughNativeScreens() {
        val app = compose.activity.application as NeroApp
        Assume.assumeTrue(app.serverOrigin == STAND_ORIGIN)
        val password = standPassword()
        val api = service(STAND_ORIGIN, "tester", password)
        val title = "Прогулка у реки " + freshId().take(4)
        try {
            waitFor("Пароль")
            compose.onNodeWithText("Адрес сервера").assertDoesNotExist()
            compose.onNodeWithText("Логин").performTextInput("tester")
            compose.onNodeWithText("Пароль").performTextInput(password)
            compose.onNodeWithText("Подключить дневник").performScrollTo().performClick()
            waitFor("История")
            compose.onNodeWithContentDescription("Добавить запись").performClick()
            compose.onNode(hasText("Заметка") and hasAnyAncestor(isDialog())).performClick()
            compose.onNodeWithText("Заголовок").performTextInput(title)
            compose.onNodeWithText("Сохранить запись").performScrollTo().performClick()
            waitFor("История")
            compose.onNodeWithText("История").performClick()
            waitFor(title)
            compose.onNode(hasSetTextAction()).performTextInput(title)
            compose.onNode(hasText(title) and !hasSetTextAction()).performClick()
            waitFor("Сохранено")
            compose.onNodeWithContentDescription("Назад").performClick()
            waitFor("История")
            compose.onNode(hasSetTextAction()).assertTextContains(title)
            runBlocking {
                val rows =
                    api.page().checkedBody().items.filter {
                        it.payload["title"].toString() == "\"$title\""
                    }
                Assert.assertEquals(1, rows.size)
                val remote = rows.single()
                api.remove(remote.id, "\"${remote.version}\"").checkStatus()
            }
        } finally {
            runBlocking {
                app.store.dao.active()?.let {
                    SyncWork.pause(app, it.id)
                    app.store.dao.pauseAll()
                    Vault.forget(it.id)
                }
            }
        }
    }
}
