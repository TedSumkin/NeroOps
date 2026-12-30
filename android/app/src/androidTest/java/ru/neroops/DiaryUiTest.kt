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
        compose.waitUntil(20_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun logsInAndCreatesAnEntryThroughNativeScreens() {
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
                val rows = api.page().checkedBody().items.filter { it.payload["title"].toString() == "\"$title\"" }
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
