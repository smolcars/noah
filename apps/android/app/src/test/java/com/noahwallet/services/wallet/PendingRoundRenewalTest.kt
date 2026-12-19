package com.noahwallet.services.wallet

import com.noahwallet.fixtures.SharedFixtures
import io.github.niteshbalusu11.bark.RoundFlowKind
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Shared pending-round renewal fixture (`apps/fixtures/pending-round-renewal.json`). */
internal class PendingRoundRenewalTest {
    private fun roundFlowKind(tag: String): RoundFlowKind = when (tag) {
        "delegated-pending" -> RoundFlowKind.DELEGATED_PENDING
        "pending" -> RoundFlowKind.PENDING
        "ongoing" -> RoundFlowKind.ONGOING
        "awaiting-confirmations" -> RoundFlowKind.AWAITING_CONFIRMATIONS
        "failed" -> RoundFlowKind.FAILED
        "canceled" -> RoundFlowKind.CANCELED
        else -> error("Unknown round flow kind: $tag")
    }

    @Test fun sharedPendingRoundRenewalFixture() {
        val cases = SharedFixtures.load("pending-round-renewal")
        assertTrue(cases.isNotEmpty())
        cases.forEach { case ->
            val input = case.input.jsonObject
            val expected = case.expected.jsonArray.map { it.jsonPrimitive.content }
            val rounds = input.getValue("rounds").jsonArray.map { element ->
                val obj = element.jsonObject
                PendingRoundRenewal.RoundInput(
                    state = roundFlowKind(obj.getValue("state").jsonPrimitive.content),
                    inputVtxoIds = obj.getValue("inputVtxoIds").jsonArray.map { it.jsonPrimitive.content },
                    scheduledHeight = obj["scheduledHeight"]?.jsonPrimitive?.intOrNull?.toUInt(),
                )
            }
            val tip = input.getValue("tip").jsonPrimitive.intOrNull?.toUInt()
            val freeze = input.getValue("freeze").jsonPrimitive.int.toUInt()
            assertEquals(case.name, expected, PendingRoundRenewal.queuedVtxoIDs(rounds, tip, freeze).sorted())
        }
    }
}
