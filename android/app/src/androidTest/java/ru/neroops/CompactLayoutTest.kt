package ru.neroops

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.LocalTime
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import ru.neroops.feature.DiaryBar
import ru.neroops.feature.Tab
import ru.neroops.feature.NeroTheme
import ru.neroops.feature.TimeField

class CompactLayoutTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun longDateAndTimeUseSeparateFullWidthTargetsAtLargeText() {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.6f)) {
                NeroTheme {
                    Box(Modifier.width(284.dp)) {
                        TimeField("Дата события", LocalDate.of(2026, 9, 29), {}, LocalTime.NOON)
                    }
                }
            }
        }
        val date = compose.onNodeWithContentDescription("Дата события")
        val time = compose.onNodeWithText("12:00")
        date.assertHasClickAction().assertHeightIsAtLeast(48.dp)
        time.assertHasClickAction().assertHeightIsAtLeast(48.dp)
        assertTrue(date.fetchSemanticsNode().boundsInRoot.bottom <= time.fetchSemanticsNode().boundsInRoot.top)
    }

    @Test
    fun enlargedNavigationKeepsAllFourTabsAndTheAddActionReachable() {
        var selected: Tab? = null
        var added = false
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.6f)) {
                NeroTheme {
                    Box(Modifier.width(320.dp)) {
                        DiaryBar(Tab.TODAY, { selected = it }, { added = true })
                    }
                }
            }
        }
        compose.onNodeWithText("Сегодня").assertIsSelected()
        for (tab in Tab.entries) {
            compose.onNodeWithText(tab.title).assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
            compose.runOnIdle { assertTrue(selected == tab) }
        }
        compose.onNodeWithContentDescription("Добавить запись").assertIsDisplayed().performClick()
        compose.runOnIdle { assertTrue(added) }
    }
}
