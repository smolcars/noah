package com.noahwallet.services

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.noahwallet.services.backup.*
import com.noahwallet.services.storage.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class BackupIntegrationTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private class MemorySeed : SecretItem {
        var value: String? = null
        override suspend fun read() = value?.let { SecretResult.Found(it) } ?: SecretResult.NotFound
        override suspend fun save(value: String) { this.value = value }
    }

    @Test fun atomicArchivePublicationRefusesExistingTargets() {
        val root = File(context.cacheDir, "publication-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val source = File(root, "complete-🔒").apply { writeText("complete archive") }
            val target = File(root, "export-🔒")
            AtomicBackupMove.publish(source, target)
            assertFalse(source.exists()); assertEquals("complete archive", target.readText())
            source.writeText("different archive")
            val failure = runCatching { AtomicBackupMove.publish(source, target) }.exceptionOrNull()
            assertTrue(failure is android.system.ErrnoException)
            assertEquals(android.system.OsConstants.EEXIST, (failure as android.system.ErrnoException).errno)
            assertEquals("complete archive", target.readText()); assertEquals("different archive", source.readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun realFilesystemCrashRecoveryAndSeedDurability() = runBlocking<Unit> {
        val root = File(context.noBackupFilesDir, "tx-it-${UUID.randomUUID()}").apply { mkdirs() }
        val location = WalletDataLocation(root, "regtest")
        val seedFile = AtomicSecretFile(File(root, "seed"))
        try {
            seedFile.writeAtomically(byteArrayOf(1, 2, 3)); assertArrayEquals(byteArrayOf(1, 2, 3), seedFile.read())
            for (committed in listOf(false, true)) {
                location.directory.mkdirs(); location.database.writeText("old")
                val tx = RestoreTransaction(location); tx.prepare(); tx.staged.mkdir(); File(tx.staged, "db.sqlite").writeText("new")
                tx.begin("fixture seed"); tx.markCommitting()
                val seed = MemorySeed().apply { value = if (committed) "fixture seed" else "old seed" }
                assertEquals(if (committed) RestoreTransaction.Recovery.completed else RestoreTransaction.Recovery.rolledBack, tx.recover(seed))
                assertEquals(if (committed) "new" else "old", location.database.readText()); assertFalse(tx.isPending)
            }
        } finally { root.deleteRecursively() }
    }
}
