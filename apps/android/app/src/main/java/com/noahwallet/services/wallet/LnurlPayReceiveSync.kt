package com.noahwallet.services.wallet

import com.noahwallet.api.generated.models.LnurlPayReceiveMetadata
import com.noahwallet.history.LnurlPayReceive
import io.github.niteshbalusu11.bark.Movement
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Moves the payer data the server matched to Ark receives into Bark's movements (docs/lnurl_pay.md): lists ready
 * records, finds the successful Arkoor receive with exactly each record's output VTXOs, writes `noah.lnurl_pay` where
 * it's missing, and makes sure a backup follows. The server keeps each record for seven days and lists it until then,
 * so a record whose movement hasn't synced yet, whose write didn't stick, or whose target this version doesn't know is
 * simply tried again by a later pass. Never matched by amount or time. One pass at a time; a pass already running
 * makes another return.
 */
class LnurlPayReceiveSync(
    private val list: suspend (cursor: String?) -> Page,
    private val movements: suspend () -> List<Movement>,
    private val write: suspend (movementId: UInt, patchJson: String) -> Unit,
    private val backup: suspend () -> Unit,
) {
    data class Page(
        val items: List<LnurlPayReceiveMetadata>,
        val nextCursor: String? = null,
    )

    private val running = Mutex()
    private var resumeCursor: String? = null

    /** The movements this pass wrote payer data to. */
    suspend fun run(): List<UInt> {
        if (!running.tryLock()) return emptyList()
        val written = mutableListOf<UInt>()
        try {
            var cursor = resumeCursor
            val seenCursors = mutableSetOf<String>().apply { cursor?.let(::add) }
            var history: List<Movement>? = null
            var pages = 0
            while (pages < MAX_PAGES) {
                pages++
                val page = list(cursor)
                if (page.items.isNotEmpty()) {
                    val movements = history ?: movements().also { history = it }
                    applyPage(page.items, movements, written)
                }
                val next = page.nextCursor?.takeIf { it.isNotEmpty() }
                if (next == null || !seenCursors.add(next)) {
                    resumeCursor = null
                    break
                }
                cursor = next
                resumeCursor = next
            }
            return written
        } finally {
            try {
                if (written.isNotEmpty() && kotlinx.coroutines.currentCoroutineContext().isActive) backup()
            } finally {
                running.unlock()
            }
        }
    }

    private suspend fun applyPage(items: List<LnurlPayReceiveMetadata>, history: List<Movement>, written: MutableList<UInt>) {
        for (record in items) {
            val movement = receive(record, history)
                ?.takeIf { it.id !in written && LnurlPayReceive.parse(it.metadataJson) == null } ?: continue
            write(movement.id, LnurlPayReceive.of(record.payerData?.name, record.payerData?.identifier, record.comment).patch())
            written += movement.id
        }
    }

    /** Another foreground pass may have stored the exact movement while this trigger yielded its slot. */
    suspend fun isStored(movement: Movement): Boolean = movements().any {
        it.id == movement.id && it.outputVtxoIds.toSet() == movement.outputVtxoIds.toSet() && LnurlPayReceive.parse(it.metadataJson) != null
    }

    companion object {
        private const val MAX_PAGES = 50

        fun needsMetadata(movement: Movement): Boolean = movement.isArkoorReceive() &&
            movement.outputVtxoIds.isNotEmpty() && LnurlPayReceive.parse(movement.metadataJson) == null

        /** Empty/busy passes retry too; no foreground slot is held during a delay. */
        suspend fun retryReceive(sleep: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) }, attempt: suspend () -> Boolean) {
            for (wait in listOf(0L, 2_000L, 5_000L)) {
                sleep(wait)
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (attempt()) return
            }
        }

        /** The record's `ark_output_vtxos` target; null for a target this version doesn't handle. */
        fun arkOutputs(record: LnurlPayReceiveMetadata): Set<String>? {
            val target = record.target as? JsonObject ?: return null
            if ((target["type"]?.jsonPrimitive?.contentOrNull) != "ark_output_vtxos") return null
            val ids = (target["vtxo_ids"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }
            return ids?.toSet()?.takeIf { it.isNotEmpty() }
        }

        /** The successful Arkoor receive with exactly the record's output VTXOs. */
        private fun receive(record: LnurlPayReceiveMetadata, history: List<Movement>): Movement? {
            val outputs = arkOutputs(record) ?: return null
            return history.singleOrNull { it.isArkoorReceive() && it.outputVtxoIds.toSet() == outputs }
        }

        private fun Movement.isArkoorReceive() = subsystemName.equals("bark.arkoor", ignoreCase = true) &&
            subsystemKind.equals("receive", ignoreCase = true) && status == "successful"
    }
}
