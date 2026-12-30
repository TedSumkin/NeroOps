package ru.neroops

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StartupTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun loginOnlyAsksForCredentials() {
        compose.onNodeWithText("Логин").assertIsDisplayed()
        compose.onNodeWithText("Пароль").assertIsDisplayed()
        compose.onNodeWithText("Подключить дневник").assertIsDisplayed()
        compose.onNodeWithText("Адрес сервера").assertDoesNotExist()
        if (BuildConfig.SERVER_ADDRESS.isNotEmpty())
            compose.onNodeWithText(BuildConfig.SERVER_ADDRESS).assertDoesNotExist()
    }
}
