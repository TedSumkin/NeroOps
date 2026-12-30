package ru.neroops

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.runner.RunWith
import ru.neroops.data.local.*
import ru.neroops.data.remote.*
import ru.neroops.data.sync.SyncWork

@RunWith(AndroidJUnit4::class)
class DiaryUiTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun waitFor(text: String) {
        compose.waitUntil(20_000) {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun signOutErasesAccessButKeepsTheOfflineQueue() {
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
            waitFor("Адрес сервера")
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
    fun logsInAndCreatesAnEntryThroughNativeScreens() {
        val password = standPassword()
        val app = compose.activity.application as NeroApp
        val api = service(STAND_ORIGIN, "tester", password)
        val title = "Прогулка у реки " + freshId().take(4)
        try {
            waitFor("Адрес сервера")
            compose.onNodeWithText("Адрес сервера").performTextInput(STAND_ORIGIN)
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
