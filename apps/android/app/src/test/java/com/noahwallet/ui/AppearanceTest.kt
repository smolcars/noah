package com.noahwallet.ui

import android.app.Application
import android.content.ContextWrapper
import com.noahwallet.services.storage.SettingsStorage
import com.noahwallet.services.wallet.EsploraSettings
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AppearanceTest {
    /** Delete wallet clears the settings store; Appearance is the phone's, so it stays (with log protection). */
    @Test fun aSettingsResetKeepsTheChoice() = withStorage { open ->
        val settings = open()
        settings.set("dark", Appearance.key)
        settings.set("""{"state":{"bitcoinAmountUnit":"sats"},"version":0}""", "profile-storage")
        settings.removeAll()
        assertEquals("dark", settings.string(Appearance.key))
        assertNull(settings.string("profile-storage"))
        assertEquals("dark", open().string(Appearance.key))
        assertEquals(setOf(Appearance.key), settings.nativeFile.load().values.keys - setOf(EsploraSettings.key, EsploraSettings.historyUnavailableKey))
    }

    @Test fun aResetDoesntInventAChoice() = withStorage { open ->
        val settings = open()
        settings.removeAll()
        assertNull(settings.string(Appearance.key))
        assertEquals(Appearance.automatic, Appearance.parse(settings.string(Appearance.key)))
    }

    private fun withStorage(test: (open: () -> SettingsStorage) -> Unit) {
        val root = Files.createTempDirectory("appearance").toFile()
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(root, "no-backup").apply { mkdirs() }
        }
        try { test { SettingsStorage(context, sync = {}) } } finally { root.deleteRecursively() }
    }
}
