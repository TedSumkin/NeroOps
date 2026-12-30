package ru.neroops

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.runner.RunWith
import ru.neroops.data.local.*
import ru.neroops.data.remote.*
import ru.neroops.data.sync.SyncWork
import ru.neroops.reminders.*

@RunWith(AndroidJUnit4::class)
class MedicationReminderTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun twoSaveClicksBeforeRecompositionCreateOneReminder() {
        Assume.assumeTrue(BuildConfig.SERVER_ADDRESS == STAND_ORIGIN)
        val app = compose.activity.application as NeroApp
        val login = freshId()
        val id = profileKey(STAND_ORIGIN, login, petId)
        val profile = Profile.from(STAND_ORIGIN, login, Vault.seal(id, "synthetic"), diary())
            .copy(halted = true)
        try {
            runBlocking {
                app.ready.await()
                app.store.activate(profile, diary())
            }
            compose.waitUntil(20000) {
                compose.onAllNodesWithText("История").fetchSemanticsNodes().isNotEmpty()
            }
            val list = compose.onNode(hasScrollToIndexAction())
            for (label in listOf("Напоминания о лекарствах", "Новое напоминание")) {
                list.performScrollToNode(hasText(label))
                compose.onNodeWithText(label).performClick()
            }
            compose.onNodeWithText("Название препарата").performTextInput("Пример")
            compose.onNodeWithText("Сохранить напоминание")
                .performSemanticsAction(SemanticsActions.OnClick) { click ->
                    click()
                    click()
                }
            compose.waitUntil(20000) {
                compose.onAllNodesWithText("Сохранить напоминание").fetchSemanticsNodes().isEmpty()
            }
            val saved = runBlocking { app.reminders.update(profile) }
            Assert.assertEquals("Пример", saved.single().name)
        } finally {
            runBlocking {
                app.store.dao.pauseAll()
                app.reminders.refresh()
                ReminderStore(app).file(id).delete()
                Vault.forget("reminders.$id")
                Vault.forget(id)
            }
        }
    }

    @Test
    fun dueReminderIsPrivateAndOnlyOpensAForm() {
        Assume.assumeTrue(BuildConfig.SERVER_ADDRESS == STAND_ORIGIN)
        val app = compose.activity.application as NeroApp
        val login = freshId()
        val id = profileKey(STAND_ORIGIN, login, petId)
        val p = Profile.from(STAND_ORIGIN, login, Vault.seal(id, "synthetic"), diary())
        val entry = Reminder(freshId(), "Синтетика", "2020-05-01T01:30", false)
        val storage = ReminderStore(app)
        try {
            runBlocking {
                app.ready.await()
                storage.write(id, listOf(entry))
                Assert.assertEquals(listOf(entry), ReminderStore(app).read(id))
                Assert.assertTrue(storage.read(freshId()).isEmpty())
                Assert.assertFalse(storage.file(id).readText().contains(entry.name))
                app.store.activate(p.copy(halted = true), diary())
            }
            compose.waitUntil(20000) {
                compose.onAllNodesWithText("История").fetchSemanticsNodes().isNotEmpty()
            }
            val list = compose.onNode(hasScrollToIndexAction())
            fun tap(label: String) {
                list.performScrollToNode(hasText(label))
                compose.onNodeWithText(label).performClick()
            }
            tap("Напоминания о лекарствах")
            compose.waitUntil(20000) {
                compose.onAllNodesWithText("Записать приём").fetchSemanticsNodes().isNotEmpty()
            }
            tap("Записать приём")
            compose.onNodeWithText("Название препарата *").assertTextContains(entry.name)
            runBlocking {
                Assert.assertTrue(app.store.dao.entries(id).isEmpty())
                Assert.assertNull(storage.read(id).single().handled)
            }
            compose.onNodeWithText("Доза *").performTextInput("1")
            compose.onNodeWithText("мг").performScrollTo().performClick()
            compose.activityRule.scenario.recreate()
            compose.waitUntil(20000) {
                compose.onAllNodesWithText("Сохранить запись").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Название препарата *").assertTextContains(entry.name)
            compose.onNodeWithText("Сохранить запись").performScrollTo().performClick()
            compose.waitUntil(20000) {
                compose.onAllNodesWithText("История").fetchSemanticsNodes().isNotEmpty()
            }
            runBlocking {
                Assert.assertEquals("medication", app.store.dao.entries(id).single().entry().type)
                Assert.assertEquals("2020-05-01", storage.read(id).single().handled)
            }
            compose.onNode(hasScrollToIndexAction())
                .performScrollToNode(hasText("Напоминания о лекарствах"))
            compose.waitUntil(20000) {
                compose.onAllNodesWithText("Завершено").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Записать приём").assertDoesNotExist()
        } finally {
            runBlocking {
                SyncWork.pause(app, id)
                app.store.dao.pauseAll()
                for (row in app.store.dao.entries(id)) {
                    app.store.dao.removeGroup(id, row.id)
                    app.store.dao.removeEntry(id, row.id)
                }
                Vault.forget(id)
                storage.file(id).delete()
                Vault.forget("reminders.$id")
            }
        }
    }
}
