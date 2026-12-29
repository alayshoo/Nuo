package com.alayshoo.nuo.ui.chat

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.ui.theme.NuoTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class MarkdownListTest {
    @get:Rule
    val compose = createComposeRule()

    private fun numbers(text: String, vararg marks: String) {
        compose.setContent { NuoTheme { Markdown(text) } }
        marks.forEach { compose.onAllNodesWithText(it).assertCountEquals(1) }
    }

    /** Models often leave a blank line between the items: it's still one count. */
    @Test
    fun itemsWithBlankLinesBetweenCountOn() = numbers("1. Rent\n\n2. Food\n\n3. Travel", "1.", "2.", "3.")

    @Test
    fun itemsWithBulletsUnderThemCountOn() = numbers("1. Rent\n   - up 3%\n2. Food\n   - down 5%", "1.", "2.")

    @Test
    fun aListWrittenWithOnesStillCounts() {
        numbers("1. Rent\n1. Food", "1.", "2.")
        compose.onNodeWithText("Food").assertExists()
    }
}
