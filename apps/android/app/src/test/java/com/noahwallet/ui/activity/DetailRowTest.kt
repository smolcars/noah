package com.noahwallet.ui.activity

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.noahwallet.ui.home.HomeToasts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A payment's note shows in full under Activity's detail, however long; other values keep to one line. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DetailRowTest {
    @get:Rule val rule = createComposeRule()

    private val note = "from Noah to Noah, as Arkoor, does the note make it all the way to the other side?"

    /** The value's text as laid out in a phone-wide row. */
    private fun value(wraps: Boolean): TextLayoutResult {
        rule.setContent { Box(Modifier.width(360.dp)) { DetailRow("Note", note, toasts = HomeToasts(), wraps = wraps) } }
        val layouts = mutableListOf<TextLayoutResult>()
        rule.onNodeWithText(note).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }

    @Test fun aWrappingValueShowsInFull() {
        val text = value(wraps = true)
        assertTrue("lines: ${text.lineCount}", text.lineCount > 1)
        assertFalse("nothing cut off", text.hasVisualOverflow)
    }

    @Test fun anyOtherValueKeepsToOneLine() {
        val text = value(wraps = false)
        assertEquals(1, text.lineCount)
        assertTrue("ellipsized", text.hasVisualOverflow)
    }
}
