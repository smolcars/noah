package com.noahwallet.history

import com.noahwallet.api.generated.models.LnurlPayReceiveMetadata
import com.noahwallet.api.generated.models.LnurlPayReceiveMetadataPayerData
import com.noahwallet.fixtures.SharedFixtures
import com.noahwallet.services.wallet.LnurlPayReceiveSync
import com.noahwallet.ui.home.HomeRow
import io.github.niteshbalusu11.bark.Movement
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** LNURL-pay payer data on received payments: the shared fixtures, the pass that stores it, and History's rows. */
class LnurlPayReceiveTest {
    @Test fun fixture() {
        for (case in SharedFixtures.load("lnurl-pay-receive-metadata")) {
            val input = case.input.jsonObject
            fun JsonObject.text(key: String) = get(key)?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull
            when (input.getValue("kind").jsonPrimitive.content) {
                "patch" -> {
                    val payer = input["payer_data"]?.takeUnless { it is JsonNull }?.jsonObject
                    val metadata = LnurlPayReceive.of(payer?.text("name"), payer?.text("identifier"), input.text("comment"))
                    assertEquals(case.name, case.expected, Json.parseToJsonElement(metadata.patch()))
                }
                else -> {
                    val parsed = LnurlPayReceive.parse(input.getValue("metadata").jsonPrimitive.content)
                    if (case.expected is JsonNull) assertNull(case.name, parsed)
                    else {
                        val expected = case.expected.jsonObject
                        assertEquals(case.name, LnurlPayReceive(expected.text("name"), expected.text("identifier"), expected.text("comment")),
                            parsed)
                        assertEquals(case.name, expected.text("label"), parsed?.payerLabel)
                    }
                }
            }
        }
    }

    private val outputs = listOf("aa:0", "bb:1")

    private fun movement(id: UInt, outputs: List<String>, metadata: String = "{}", status: String = "successful",
        subsystem: String = "bark.arkoor") = Movement(id, status, subsystem, "receive", metadata, 9_880, 9_880, 0uL, emptyList(),
        emptyList(), emptyList(), outputs, emptyList(), "2026-11-27T09:12:00Z", "2026-11-27T09:12:00Z", null, null, null, null)

    private fun record(outputs: List<String>, name: String? = "Alice", comment: String? = "Thanks") = LnurlPayReceiveMetadata(
        amountSat = 9_880, comment = comment, payerData = LnurlPayReceiveMetadataPayerData(identifier = null, name = name),
        target = buildJsonObject {
            put("type", "ark_output_vtxos")
            putJsonArray("vtxo_ids") { outputs.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } }
        })

    /** A wallet whose movements take the patches written, and the backups the pass made. */
    private class Wallet(var movements: List<Movement>) {
        val writes = mutableListOf<Pair<UInt, String>>()
        var backups = 0
        var lists = 0
        var readyAfter = 0
        fun sync(records: List<LnurlPayReceiveMetadata>) = LnurlPayReceiveSync(
            list = { lists++; LnurlPayReceiveSync.Page(if (lists > readyAfter) records else emptyList()) },
            movements = { movements },
            write = { id, patch ->
                writes += id to patch
                movements = movements.map { if (it.id == id) it.copy(metadataJson = patch) else it }
            },
            backup = { backups++ },
        )
    }

    @Test fun storesEachRecordOnTheReceiveWithExactlyItsOutputsThenBacksUp() = runBlocking {
        val wallet = Wallet(listOf(movement(1u, listOf("aa:0")), movement(2u, outputs.reversed()), movement(3u, outputs, status = "pending")))
        val stored = wallet.sync(listOf(record(outputs))).run()

        assertEquals(listOf(2u), stored)
        assertEquals(listOf(2u), wallet.writes.map { it.first })
        assertEquals(LnurlPayReceive("Alice", null, "Thanks"), LnurlPayReceive.parse(wallet.movements[1].metadataJson))
        assertEquals(1, wallet.backups)
    }

    @Test fun aRecordWhoseReceiveHasNotSyncedWaits() = runBlocking {
        val wallet = Wallet(listOf(movement(1u, listOf("aa:0"))))
        // A partial match is not the payment either.
        assertTrue(wallet.sync(listOf(record(outputs))).run().isEmpty())
        assertTrue(wallet.writes.isEmpty())
        assertEquals(0, wallet.backups)

        val unknown = record(outputs).copy(target = buildJsonObject { put("type", "lightning_payment_hash"); put("payment_hash", "00") })
        assertNull(LnurlPayReceiveSync.arkOutputs(unknown))
    }

    /** The server lists a record until it expires: once stored, later passes leave it alone, even where it differs. */
    @Test fun anAlreadyStoredRecordIsLeftAlone() = runBlocking {
        for (name in listOf("Alice", "Bob")) {
            val metadata = LnurlPayReceive.of(name, null, "Thanks").patch()
            val wallet = Wallet(listOf(movement(2u, outputs, metadata)))
            assertTrue(wallet.sync(listOf(record(outputs))).run().isEmpty())
            assertTrue(wallet.writes.isEmpty())
            assertEquals(0, wallet.backups)
        }
    }

    @Test fun followsCursorsAcrossPagesResumesAfterFailureAndStopsOnRepeatedCursor() = runBlocking {
        val older = listOf("cc:0")
        val wallet = Wallet(listOf(movement(1u, outputs), movement(2u, older)))
        val cursors = mutableListOf<String?>()
        val sync = LnurlPayReceiveSync(
            list = { cursor ->
                cursors += cursor
                if (cursor == "p2" && cursors.size == 2) error("rate limited")
                when (cursor) {
                    null -> LnurlPayReceiveSync.Page(listOf(record(outputs)), nextCursor = "p2")
                    else -> LnurlPayReceiveSync.Page(listOf(record(older)), nextCursor = "p2")
                }
            },
            movements = { wallet.movements },
            write = { id, patch ->
                wallet.writes += id to patch
                wallet.movements = wallet.movements.map { if (it.id == id) it.copy(metadataJson = patch) else it }
            },
            backup = { wallet.backups++ },
        )
        // Page 1 persists and schedules backup even when page 2 fails; the next pass resumes at p2.
        assertTrue(runCatching { sync.run() }.isFailure)
        assertEquals(listOf(1u), wallet.writes.map { it.first })
        assertEquals(1, wallet.backups)

        assertEquals(listOf(2u), sync.run())
        assertEquals(listOf(null, "p2", "p2"), cursors)
        assertEquals(2, wallet.backups)
    }

    @Test fun aWriteThatDidNotStickIsWrittenAgainByTheNextPass() = runBlocking {
        val wallet = Wallet(listOf(movement(2u, outputs)))
        var writes = 0
        val sync = LnurlPayReceiveSync({ LnurlPayReceiveSync.Page(listOf(record(outputs))) }, { wallet.movements }, { _, _ -> writes++ }, { wallet.backups++ })
        assertEquals(listOf(2u), sync.run())
        assertEquals(listOf(2u), sync.run())
        assertEquals(2, writes)
    }

    @Test fun walletReceiveRetriesUntilServerRecordIsReadyWithoutAPush() = runBlocking {
        val movement = movement(2u, outputs)
        val wallet = Wallet(listOf(movement)).also { it.readyAfter = 1 }
        val sync = wallet.sync(listOf(record(outputs)))
        val waits = mutableListOf<Long>()
        LnurlPayReceiveSync.retryReceive(sleep = { waits += it }) {
            sync.run()
            sync.isStored(movement)
        }
        assertEquals(listOf(0L, 2_000L), waits)
        assertEquals(listOf(2u), wallet.writes.map { it.first })
        assertTrue(sync.isStored(movement))
        assertFalse(sync.isStored(movement.copy(outputVtxoIds = listOf("other:0"))))
    }

    @Test fun aBusyPassDoesNotConsumeTheReceiveRetries() = runBlocking {
        val movement = movement(2u, outputs)
        val wallet = Wallet(listOf(movement))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val sync = LnurlPayReceiveSync(
            list = { entered.complete(Unit); release.await(); LnurlPayReceiveSync.Page(listOf(record(outputs))) },
            movements = { wallet.movements },
            write = { id, patch ->
                wallet.writes += id to patch
                wallet.movements = wallet.movements.map { if (it.id == id) it.copy(metadataJson = patch) else it }
            }, backup = {},
        )
        val running = async { sync.run() }
        entered.await()
        val waits = mutableListOf<Long>()
        LnurlPayReceiveSync.retryReceive(sleep = { wait ->
            waits += wait
            if (wait != 0L) { release.complete(Unit); running.await() }
        }) { sync.run(); sync.isStored(movement) }
        assertEquals(listOf(0L, 2_000L), waits)
        assertEquals(listOf(2u), wallet.writes.map { it.first })
        assertTrue(sync.isStored(movement))
    }

    @Test fun unmatchedReceiveStopsAfterTheShortRetries() = runBlocking {
        val wallet = Wallet(listOf(movement(2u, outputs)))
        val sync = wallet.sync(emptyList())
        val waits = mutableListOf<Long>()
        LnurlPayReceiveSync.retryReceive(sleep = { waits += it }) { sync.run(); false }
        assertEquals(listOf(0L, 2_000L, 5_000L), waits)
        assertEquals(3, wallet.lists)
        assertTrue(wallet.writes.isEmpty())
    }

    @Test fun cancellationStopsReceiveRetries() = runBlocking {
        var attempts = 0
        try {
            LnurlPayReceiveSync.retryReceive(sleep = { throw kotlinx.coroutines.CancellationException() }) { attempts++; false }
        } catch (_: kotlinx.coroutines.CancellationException) { /* The foreground observer ended. */ }
        assertEquals(0, attempts)
    }

    @Test fun onlySuccessfulUnlabelledArkoorReceivesTrigger() {
        val movement = movement(2u, outputs)
        assertTrue(LnurlPayReceiveSync.needsMetadata(movement))
        assertFalse(LnurlPayReceiveSync.needsMetadata(movement.copy(status = "pending")))
        assertFalse(LnurlPayReceiveSync.needsMetadata(movement.copy(outputVtxoIds = emptyList())))
        assertFalse(LnurlPayReceiveSync.needsMetadata(movement.copy(metadataJson = LnurlPayReceive.of(null, null, null).patch())))
        assertFalse(LnurlPayReceiveSync.needsMetadata(movement.copy(subsystemKind = "send")))
        assertFalse(LnurlPayReceiveSync.needsMetadata(movement.copy(subsystemName = "bark.lightning_receive")))
    }

    @Test fun historyNamesThePayerOnIncomingRows() {
        val metadata = LnurlPayReceive.of("Alice Payer", "alice@example.com", "Thanks").patch()
        val row = HistoryMapping.transaction(movement(2u, outputs, metadata))
        assertEquals(LnurlPayReceive("Alice Payer", "alice@example.com", "Thanks"), row.lnurlPay)
        val home = HomeRow.of(row, "noahwallet.io")
        assertEquals("Alice Payer", home.title)
        // It arrived over Ark: the row and Details' "Via" agree.
        assertEquals("Ark", home.kind)
        assertEquals(com.noahwallet.ui.activity.ActivityRules.Rail.ark, com.noahwallet.ui.activity.ActivityRules.rail(row))
        assertEquals(row.lnurlPay, com.noahwallet.ui.activity.ActivityRules.payer(row))
        assertNull(com.noahwallet.ui.activity.ActivityRules.payer(row.copy(direction = "outgoing")))
        // Nothing stored: an ordinary Ark receive.
        assertNull(HistoryMapping.transaction(movement(2u, outputs)).lnurlPay)
    }
}
