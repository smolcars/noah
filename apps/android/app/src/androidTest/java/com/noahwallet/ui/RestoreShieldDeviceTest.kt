package com.noahwallet.ui

import android.app.Activity
import android.app.Application
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** With App lock off, the restore shield alone keeps FLAG_SECURE on through Restoring until Home replaces onboarding. */
class RestoreShieldDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun waitFor(message: String, timeout: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeout
        while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(100)
        assertTrue(message, condition())
    }
    private fun secure(activity: Activity): Boolean {
        var on = false
        instrumentation.runOnMainSync { on = activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0 }
        return on
    }

    /** Leaving onboarding for Home (or a launch gate) is what ends the shield; Restoring keeps it. */
    @Test fun shieldLastsThroughRestoringUntilHomeReplacesOnboarding() {
        val app = context.applicationContext as Application
        val home = mutableStateOf(false)
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var activity: ComponentActivity
            lateinit var model: AppModel
            scenario.onActivity {
                activity = it
                model = AppModel(app)
                model.step = "storedSeed"
                // As LaunchGateView does when the route moves from onboarding to the app.
                it.setContent { NoahTheme { if (home.value) Text("Home") else Onboarding(model) } }
            }
            assumeTrue("App lock must be off", !model.walletLock.enabled)
            // The tree animates continuously, so wait on time rather than Compose idleness.
            Thread.sleep(1_500)
            assertTrue("Recovery phrase found is secure", secure(activity))
            SecureWindowSampler(instrumentation).use { sampler ->
                // Stored phrase into Restoring, then the typed path (Restore into Restoring), each past its exit animation.
                for (step in listOf("restoring", "restore", "restoring")) {
                    instrumentation.runOnMainSync { model.step = step }
                    Thread.sleep(2_000)
                }
                assertEquals("Restoring stays secure", 0, sampler.gaps.get())
                assertTrue("Sampled throughout: ${sampler.samples.get()}", sampler.samples.get() > 50)
                instrumentation.sendStatus(0, android.os.Bundle().apply { putString("shieldSamples", "${sampler.samples.get()}") })
            }
            instrumentation.runOnMainSync { home.value = true }
            waitFor("Home is not shielded with App lock off", 5_000) { !secure(activity) }
        }
    }
}
