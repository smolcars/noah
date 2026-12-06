package com.noahwallet.services.wallet

import com.noahwallet.fixtures.SharedFixtures
import io.github.niteshbalusu11.bark.RoundFlowKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Shared pending-round renewal fixture (`apps/fixtures/pending-round-renewal.json`) and delegated maintenance dedup. */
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
            when (val op = input.getValue("operation").jsonPrimitive.content) {
                "queued" -> {
                    val rounds = input.getValue("rounds").jsonArray.map { roundFlowKind(it.jsonPrimitive.content) }
                    val movements = input.getValue("movements").jsonArray.map { element ->
                        val obj = element.jsonObject
                        PendingRoundRenewal.MovementInput(
                            subsystemName = obj.getValue("subsystemName").jsonPrimitive.content,
                            status = obj.getValue("status").jsonPrimitive.content,
                            inputVtxoIds = obj.getValue("inputVtxoIds").jsonArray.map { it.jsonPrimitive.content },
                        )
                    }
                    assertEquals(case.name, expected, PendingRoundRenewal.queuedVtxoIDs(rounds, movements).sorted())
                }
                "maintenance" -> {
                    val due = input.getValue("due").jsonArray.map { element ->
                        val obj = element.jsonObject
                        PendingRoundRenewal.RefreshCandidate(
                            id = obj.getValue("id").jsonPrimitive.content,
                            exitDepth = obj.getValue("exitDepth").jsonPrimitive.int.toUInt(),
                        )
                    }
                    val queued = input.getValue("queued").jsonArray.map { it.jsonPrimitive.content }.toSet()
                    val expiring = input.getValue("expiring").jsonArray.map { it.jsonPrimitive.content }.toSet()
                    val maxDepth = input["maxExitDepth"]?.jsonPrimitive?.intOrNull?.toUShort()
                    assertEquals(case.name, expected, PendingRoundRenewal.uncoveredRefreshIDs(due, queued, expiring, maxDepth).sorted())
                }
                else -> error("Unknown operation $op in ${case.name}")
            }
        }
    }

    private class FakeWallet(
        var rounds: List<RoundFlowKind> = emptyList(),
        var movements: List<PendingRoundRenewal.MovementInput> = emptyList(),
        var due: List<PendingRoundRenewal.RefreshCandidate> = emptyList(),
        var expiring: Set<String> = emptySet(),
        var maxExitDepth: UShort? = 5u,
    ) : PendingRoundRenewal.MaintenanceAccess {
        var onSync: FakeWallet.() -> Unit = {}
        var progressError: Exception? = null
        val calls = mutableListOf<String>()
        override suspend fun pendingRoundStates() = rounds
        override suspend fun history() = movements
        override suspend fun sync() {
            calls += "sync"
            onSync()
        }
        override suspend fun progressPendingRounds() {
            calls += "progress"
            progressError?.let { throw it }
        }
        override suspend fun vtxosToRefresh() = due
        override suspend fun expiringVtxoIDs() = expiring
        override suspend fun maxExitDepth() = maxExitDepth
        override suspend fun refreshVtxosDelegated(ids: List<String>) {
            calls += "refresh:${ids.sorted().joinToString(",")}"
        }
        override suspend fun maintenanceDelegated() {
            calls += "maintenanceDelegated"
        }
    }

    @Test fun noActivePendingRoundRunsFullBarkMaintenanceDirectly() = runBlocking {
        val wallet = FakeWallet()
        PendingRoundRenewal.runDelegatedMaintenance(wallet)
        assertEquals(listOf("maintenanceDelegated"), wallet.calls)
    }

    @Test fun alreadyQueuedVtxosAreNotResubmittedOnReentry() = runBlocking {
        val wallet = FakeWallet(
            rounds = listOf(RoundFlowKind.DELEGATED_PENDING),
            movements = listOf(PendingRoundRenewal.MovementInput("bark.round", "pending", listOf("a"))),
            due = listOf(PendingRoundRenewal.RefreshCandidate("a", 1u), PendingRoundRenewal.RefreshCandidate("b", 1u)),
            expiring = setOf("a"),
        )
        PendingRoundRenewal.runDelegatedMaintenance(wallet)
        assertEquals(listOf("sync", "progress"), wallet.calls)
    }

    @Test fun newlyExpiringVtxoRefreshesWithoutTouchingAlreadyQueuedInput() = runBlocking {
        val wallet = FakeWallet(
            rounds = listOf(RoundFlowKind.DELEGATED_PENDING),
            movements = listOf(PendingRoundRenewal.MovementInput("bark.round", "pending", listOf("a"))),
            due = listOf(
                PendingRoundRenewal.RefreshCandidate("a", 1u),
                PendingRoundRenewal.RefreshCandidate("b", 1u),
                PendingRoundRenewal.RefreshCandidate("c", 1u),
            ),
            expiring = setOf("a", "c"),
        )
        PendingRoundRenewal.runDelegatedMaintenance(wallet)
        assertEquals(listOf("sync", "progress", "refresh:b,c"), wallet.calls)
    }

    @Test fun failedPendingRoundClearedBySyncFallsBackToFullMaintenance() = runBlocking {
        val wallet = FakeWallet(
            rounds = listOf(RoundFlowKind.DELEGATED_PENDING),
            movements = listOf(PendingRoundRenewal.MovementInput("bark.round", "pending", listOf("a"))),
            due = listOf(PendingRoundRenewal.RefreshCandidate("a", 1u)),
            expiring = setOf("a"),
        ).apply {
            onSync = {
                rounds = emptyList()
                movements = listOf(PendingRoundRenewal.MovementInput("bark.round", "failed", listOf("a")))
            }
        }
        PendingRoundRenewal.runDelegatedMaintenance(wallet)
        assertEquals(listOf("sync", "progress", "maintenanceDelegated"), wallet.calls)
    }

    @Test fun confirmedPendingRoundClearedBySyncWithNothingDueSkipsSecondMaintenance() = runBlocking {
        val wallet = FakeWallet(
            rounds = listOf(RoundFlowKind.DELEGATED_PENDING),
            movements = listOf(PendingRoundRenewal.MovementInput("bark.round", "pending", listOf("a"))),
            due = listOf(PendingRoundRenewal.RefreshCandidate("a", 1u)),
            expiring = setOf("a"),
        ).apply {
            onSync = {
                rounds = emptyList()
                movements = listOf(PendingRoundRenewal.MovementInput("bark.round", "successful", listOf("a")))
                due = emptyList()
                expiring = emptySet()
            }
        }
        PendingRoundRenewal.runDelegatedMaintenance(wallet)
        assertEquals(listOf("sync", "progress"), wallet.calls)
    }

    @Test fun progressErrorStillAttemptsUncoveredRefreshAndRethrows() = runBlocking {
        class Boom : RuntimeException("boom")
        val wallet = FakeWallet(
            rounds = listOf(RoundFlowKind.DELEGATED_PENDING),
            movements = listOf(PendingRoundRenewal.MovementInput("bark.round", "pending", listOf("a"))),
            due = listOf(PendingRoundRenewal.RefreshCandidate("a", 1u), PendingRoundRenewal.RefreshCandidate("c", 1u)),
            expiring = setOf("a", "c"),
        ).apply {
            progressError = Boom()
        }
        val failure = runCatching { PendingRoundRenewal.runDelegatedMaintenance(wallet) }.exceptionOrNull()
        assertTrue(failure is Boom)
        assertEquals(listOf("sync", "progress", "refresh:c"), wallet.calls)
    }

    @Test fun progressCancellationPropagatesImmediately() = runBlocking {
        val wallet = FakeWallet(
            rounds = listOf(RoundFlowKind.DELEGATED_PENDING),
            movements = listOf(PendingRoundRenewal.MovementInput("bark.round", "pending", listOf("a"))),
            due = listOf(PendingRoundRenewal.RefreshCandidate("c", 1u)),
            expiring = setOf("c"),
        ).apply {
            progressError = CancellationException("cancelled")
        }
        val failure = runCatching { PendingRoundRenewal.runDelegatedMaintenance(wallet) }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(listOf("sync", "progress"), wallet.calls)
    }
}
