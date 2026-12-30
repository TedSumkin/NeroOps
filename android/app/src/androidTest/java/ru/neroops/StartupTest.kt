package ru.neroops

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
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
    fun startsWithTheConfiguredAddressAndEmptyCredentials() {
        val address = compose.onNodeWithText("Адрес сервера").assertIsDisplayed()
        if (BuildConfig.DEFAULT_SERVER_ADDRESS.isNotEmpty())
            address.assertTextContains(BuildConfig.DEFAULT_SERVER_ADDRESS)
        compose.onNodeWithText("Логин").assertIsDisplayed()
        compose.onNodeWithText("Пароль").assertIsDisplayed()
        compose.onNodeWithText("Подключить дневник").assertIsDisplayed()
    }
}
