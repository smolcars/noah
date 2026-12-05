package com.noahwallet.services

import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.noahwallet.ui.RecoveryWordEditText
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RestoreUIDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation get() = instrumentation.uiAutomation

    private fun waitFor(message: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 30_000
        while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(100)
        assertTrue(message, condition())
    }
    private fun find(node: AccessibilityNodeInfo?, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (node == null) return null
        if (predicate(node)) return node
        for (i in 0 until node.childCount) find(node.getChild(i), predicate)?.let { return it }
        return null
    }
    private fun wordField() = find(automation.rootInActiveWindow) { it.isEditable && it.hintText?.toString()?.startsWith("Word ") == true }

    @Test fun platformWordFieldsAreVisibleAndKeepTheKeyboardPrivate() {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var field: RecoveryWordEditText
            scenario.onActivity { activity ->
                field = RecoveryWordEditText(activity, 0)
                activity.setContentView(field)
                field.requestFocus()
            }
            instrumentation.waitForIdleSync()
            waitFor("Word field is attached") { wordField() != null }
            val node = checkNotNull(wordField())
            // Visible words are a deliberate usability decision, as on iOS and RN; FLAG_SECURE covers screenshots.
            assertFalse("Words are not masked", node.isPassword)
            assertTrue("Word position remains accessible", node.hintText?.contains("Word 1") == true)
            assertTrue("Editing remains available", node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT })
            instrumentation.runOnMainSync {
                val info = android.view.inputmethod.EditorInfo()
                field.onCreateInputConnection(info)
                assertTrue(info.imeOptions and android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
                assertTrue(info.inputType and android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0)
                assertTrue(info.inputType and android.text.InputType.TYPE_MASK_VARIATION == android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
                assertFalse(
                    "No password masking transformation",
                    field.transformationMethod is android.text.method.PasswordTransformationMethod,
                )
                assertFalse(field.isSaveEnabled)
                if (android.os.Build.VERSION.SDK_INT >= 26)
                    assertEquals(android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS, field.importantForAutofill)
                field.setText("")
            }
        }
    }
}
