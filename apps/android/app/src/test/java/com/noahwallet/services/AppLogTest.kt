package com.noahwallet.services

import com.noahwallet.fixtures.SharedFixtures
import com.noahwallet.services.logging.AppLog
import com.noahwallet.services.logging.LogFile
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.ArrayDeque
import java.util.Date
import java.util.concurrent.Executor

class AppLogTest {
    @Test fun callerOnlyEnqueuesAndEverySinkWaitsForRedaction() = withFile { directory, _ ->
        val tasks = ArrayDeque<Runnable>()
        val sinks = mutableListOf<String>()
        val file = LogFile(directory, capacity = 100, executor = Executor { tasks.addLast(it) },
            systemSink = { _, tag, message -> sinks += "[$tag] $message" })
        val phrase = "abandon ".repeat(11) + "about"
        AppLog(phrase, file).e(phrase)
        assertTrue(sinks.isEmpty())
        assertFalse(directory.resolve("noah.log").exists())
        while (tasks.isNotEmpty()) tasks.removeFirst().run()
        assertEquals(1, sinks.size)
        assertEquals("[[redacted]] [redacted]", sinks.last())
        assertFalse(directory.resolve("noah.log").readText().contains(phrase))
    }

    @Test fun boundedWriterKeepsOverflowAndAwaitableFlushInOrder() = withFile { directory, _ ->
        val tasks = ArrayDeque<Runnable>()
        val file = LogFile(directory, capacity = 2, executor = Executor { tasks.addLast(it) })
        repeat(5) { file.append(AppLog.Level.info, "test", "record $it") }
        assertFalse(directory.resolve("noah.log").exists())
        runBlocking {
            var flushed = false
            val flush = async(start = CoroutineStart.UNDISPATCHED) { file.flushAsync(); flushed = true }
            assertFalse(flushed)
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
            flush.await()
            assertTrue(flushed)
        }
        val lines = directory.resolve("noah.log").readLines()
        assertEquals(3, lines.size)
        assertTrue(lines[0].endsWith("record 0"))
        assertTrue(lines[1].endsWith("record 1"))
        assertTrue(lines[2].endsWith("[dropped 3 log records]"))
    }

    @Test fun tokenScanPreservesBoundaryAndTrailingPunctuationBehavior() {
        com.noahwallet.services.logging.EndpointLogPrivacy.register("https://token-scan.example/api")
        for ((input, expected) in listOf(
            "foo@b.co." to "[redacted].", "foo@b.co-" to "[redacted]-",
            "-key=fake" to "-[redacted]", "foo.key=fake" to "foo.[redacted]",
            "x-amz-foo.bar: ordinary" to "x-amz-foo.bar: ordinary",
            "seed phrase: fake" to "[redacted]", "private keyStore: fake" to "[redacted]",
            "http://http://ordinary" to "[custom-esplora]",
            "ExpoPushToken[unfinished" to "[redacted]",
        )) assertEquals(input, expected, LogFile.redact(input))
    }

    private fun withFile(test: (java.io.File, LogFile) -> Unit) {
        val directory = Files.createTempDirectory("log-test").toFile()
        val file = LogFile(directory, capacity = 5000)
        try { test(directory, file) } finally { file.flush(); directory.deleteRecursively() }
    }
    private fun redactBaseline(message: String): String = LogFile.redactForTelemetry(message) {
        com.noahwallet.services.logging.EndpointLogPrivacy.sanitize(it, emptySet())
    } ?: "[redacted]"

    @Test fun sharedSecretRedactionVectors() = withFile { _, file ->
        for (case in SharedFixtures.load("log-redaction").filterNot { it.name.startsWith("address-") }) {
            val input = case.input.jsonPrimitive.content
            val expected = case.expected.jsonPrimitive.content
            assertEquals(case.name, expected, redactBaseline(input))
            assertEquals("idempotent ${case.name}", expected, redactBaseline(expected))
            file.append(AppLog.Level.info, "fixture", input)
            assertTrue("persistence ${case.name}", file.lines().last().endsWith(LogFile.redact(input)))
        }
    }

    @Test fun sharedAddressRedactionVectors() = withFile { _, file ->
        for (case in SharedFixtures.load("log-redaction").filter { it.name.startsWith("address-") }) {
            val expected = case.expected.jsonPrimitive.content
            val input = case.input.jsonPrimitive.content
            assertEquals(case.name, expected, redactBaseline(input))
            file.append(AppLog.Level.info, "fixture", input)
            assertTrue("persistence ${case.name}", file.lines().last().endsWith(LogFile.redact(input)))
        }
    }
    @Test fun oversizedMessagesAreOmitted() {
        assertEquals("[oversized log message omitted]", LogFile.redact("x".repeat(16385)))
    }
    @Test fun writesReactNativeLineFormat() = withFile { _, file ->
        file.append(AppLog.Level.warn, "sync", "  first\nsecond  ", Date(0)); file.flush()
        assertEquals(2, file.lines().size)
        assertTrue(file.lines()[0].endsWith(" W [sync] first"))
        assertEquals("  second", file.lines()[1])
    }
    @Test fun rotatesAtMostFourOldFiles() = withFile { directory, file ->
        // Five full files: the next record rotates the oldest out.
        val names = listOf("noah.log", "noah.log.1", "noah.log.2", "noah.log.3", "noah.log.4")
        val full = "x".repeat(LogFile.maxFileSizeBytes)
        names.forEachIndexed { index, name -> directory.resolve(name).writeText("file $index\n$full") }
        file.append(AppLog.Level.info, "t", "newest"); file.flush()
        assertEquals(names, directory.list()!!.sorted())
        assertTrue(directory.resolve("noah.log").readText().endsWith("] newest\n"))
        assertEquals(listOf("file 0", "file 1", "file 2", "file 3"), names.drop(1).map { name -> directory.resolve(name).useLines { it.first() } })
    }
    @Test fun exportsNewestLines() = withFile { _, file ->
        repeat(LogFile.maxLines + 100) { file.append(AppLog.Level.info, "t", "line $it") }
        assertEquals(LogFile.maxLines, file.lines().size)
        assertTrue(file.lines().first().endsWith("line 100"))
        assertTrue(file.lines().last().endsWith("line ${LogFile.maxLines + 99}"))
    }
    @Test fun redactsMnemonicShapeBeforePersisting() = withFile { directory, file ->
        val phrase = "abandon ".repeat(11) + "about"
        assertEquals("[redacted]", LogFile.redact("seed: $phrase!"))
        val normal = "wallet loaded in 3 seconds after sync"
        assertEquals(normal, LogFile.redact(normal))
        file.append(AppLog.Level.info, "test", "seed: $phrase!")
        file.flush()
        assertFalse(directory.resolve("noah.log").readText().contains(phrase))
        assertTrue(file.lines().single().endsWith("[redacted]"))
    }
}
