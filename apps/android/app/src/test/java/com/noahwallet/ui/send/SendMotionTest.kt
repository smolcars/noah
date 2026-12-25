package com.noahwallet.ui.send

import com.noahwallet.fixtures.SharedFixtures
import com.noahwallet.send.*
import com.noahwallet.send.FakeSendWallet
import com.noahwallet.send.TestJournal
import com.noahwallet.send.controller
import io.github.niteshbalusu11.bark.Movement
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

/** The motion follows the wallet: no phase before its milestone, and endings only on the real outcome. */
class SendMotionTest {
    private fun phases(motion: SendMotion, at: Long = 60_000, reduceMotion: Boolean = false) =
        SendTimeline.started(motion, at, reduceMotion).map { it.phase }

    private fun lightning(state: SendController.State = SendController.State.failed, before: Set<UInt> = setOf(1u, 2u)) =
        SendAttempt(payment = SendPayment("lnbcrt1invoice", "lightning", 1_000), paymentHash = "hash", failed = state == SendController.State.failed,
            snapshot = SendSnapshot(before, invoicePaid = false))
    @Suppress("LongParameterList") // Fixture builder: each parameter is a named, defaulted field of the model it builds.
    private fun movement(status: String = "failed", outputs: List<String> = listOf("refund:0"), exited: List<String> = emptyList(),
        hash: String? = "hash", subsystem: String = "bark.lightning_send", id: UInt = 7u) =
        Movement(id, status, subsystem, "send", "{}", -1_000, 0, 0u, emptyList(), emptyList(), listOf("htlc:0"), outputs, exited,
            "now", "now", null, hash, null, null)

    @Test fun backInYourWalletNeedsARecordedRefund() {
        val failed = SendController.State.failed
        assertEquals(SendRefund.recorded, SendProgressRules.refund(failed, lightning(), listOf(movement())))
        // Failed before leaving the wallet: no revocation outputs.
        assertEquals(SendRefund.none, SendProgressRules.refund(failed, lightning(), listOf(movement(outputs = emptyList()))))
        // Revocation failed and the coins went to unilateral exit.
        assertEquals(SendRefund.none, SendProgressRules.refund(failed, lightning(), listOf(movement(outputs = emptyList(), exited = listOf("htlc:0")))))
        // Another payment's record, a pending one, or no record at all.
        assertEquals(SendRefund.none, SendProgressRules.refund(failed, lightning(), listOf(movement(hash = "other"))))
        assertEquals(SendRefund.none, SendProgressRules.refund(failed, lightning(), listOf(movement(status = "pending"))))
        assertEquals(SendRefund.none, SendProgressRules.refund(failed, lightning(), emptyList()))
        // Not a failure, or not Lightning.
        assertEquals(SendRefund.none, SendProgressRules.refund(SendController.State.uncertain, lightning(), listOf(movement())))
        assertEquals(SendRefund.none, SendProgressRules.refund(failed,
            SendAttempt(payment = SendPayment("tark1x", "ark", 1_000), paymentHash = "hash", failed = true), listOf(movement())))
        // The ending: "Payment failed … back in your wallet" only with the evidence.
        assertEquals(SendEnding.refunded, SendEnding.of(failed, lightning(), SendRefund.recorded, false))
        assertEquals(SendEnding.notSent, SendEnding.of(failed, lightning(), SendRefund.none, false))
        assertEquals(SendEnding.notSent, SendEnding.of(failed, lightning(), null, false))
    }

    @Test fun aRetriedInvoicesFailureIsNeverBackInYourWallet() {
        val failed = SendController.State.failed
        // bark reused the hash's movement from the failed first attempt: its outputs hold that attempt's refund, not this one's.
        val reused = movement(id = 2u, outputs = listOf("change:0", "refund:0"))
        assertEquals(SendRefund.untied, SendProgressRules.refund(failed, lightning(), listOf(reused)))
        assertEquals(SendRefund.untied, SendProgressRules.refund(failed, lightning(), listOf(reused.copy(outputVtxoIds = emptyList()))))
        // The first attempt's own movement wasn't in its snapshot: its refund is recorded.
        assertEquals(SendRefund.recorded, SendProgressRules.refund(failed, lightning(before = setOf(1u)), listOf(reused)))
        // "Payment failed · That payment didn’t go through", and the motion stops without the way back.
        assertEquals(SendEnding.failed, SendEnding.of(failed, lightning(), SendRefund.untied, false))
        assertEquals(SendMilestone.stopped, SendProgressRules.milestone(failed, lightning(), true, SendRefund.untied))
        assertNull(SendProgressRules.milestone(failed, lightning(), false, SendRefund.untied))
        assertEquals(mapOf(SendMilestone.submitted to 0L, SendMilestone.stopped to 0L), staticMilestones(SendEnding.failed))
        // Off Lightning it's today's "Payment not sent".
        assertEquals(SendEnding.notSent,
            SendEnding.of(failed, SendAttempt(payment = SendPayment("tark1x", "ark", 1_000), failed = true), SendRefund.untied, false))
    }

    @Test fun milestonesComeOnlyFromTheControllersState() {
        val payment = SendPayment("tark1x", "ark", 500)
        val journaled = SendAttempt(payment = payment)
        val marker = SendAttempt(payment = SendPayment("lnbcrt1x", "lightning", 500), inspectionPending = true)
        assertNull(SendProgressRules.milestone(SendController.State.ready, null, true, null))
        assertEquals(SendMilestone.submitted, SendProgressRules.milestone(SendController.State.submitting, null, false, null))
        assertEquals(SendMilestone.submitted, SendProgressRules.milestone(SendController.State.submitting, marker, false, null))
        assertEquals(SendMilestone.paying, SendProgressRules.milestone(SendController.State.submitting, journaled, false, null))
        assertEquals(SendMilestone.sent, SendProgressRules.milestone(SendController.State.succeeded, journaled, true, null))
        // Between a failed call and its reconciliation the state is uncertain: not an ending yet.
        assertEquals(SendMilestone.paying, SendProgressRules.milestone(SendController.State.uncertain, journaled, false, null))
        assertEquals(SendMilestone.stopped, SendProgressRules.milestone(SendController.State.uncertain, journaled, true, null))
        val existing = SendAttempt(payment = SendPayment("lnbcrt1x", "lightning", 500), existingLightning = SendLightningProgress(500, 3))
        assertEquals(SendMilestone.pending, SendProgressRules.milestone(SendController.State.uncertain, existing, true, null))
        // A failure waits for the refund evidence before it can end the motion.
        assertNull(SendProgressRules.milestone(SendController.State.failed, lightning(), true, null))
        assertEquals(SendMilestone.refunded, SendProgressRules.milestone(SendController.State.failed, lightning(), true, SendRefund.recorded))
        assertEquals(SendMilestone.stopped, SendProgressRules.milestone(SendController.State.failed, lightning(), true, SendRefund.none))
        // An on-chain success needs its transaction for the block row.
        val chain = SendAttempt(payment = SendPayment("bcrt1q", "onchain", 5_000, SendSource.onchain), receipt = SendReceipt(5_000, txid = "ab"))
        assertEquals(SendMilestone.sent, SendProgressRules.milestone(SendController.State.succeeded, chain, true, null))
        assertEquals(SendMilestone.stopped, SendProgressRules.milestone(SendController.State.succeeded, chain.copy(receipt = SendReceipt(5_000)), true, null))
        // A failed broadcast (today's retry) isn't on the network yet: no network motion until the broadcast succeeds.
        val retrying = chain.copy(receipt = SendReceipt(5_000, txid = "ab", broadcastRetryPending = true))
        assertEquals(SendMilestone.stopped, SendProgressRules.milestone(SendController.State.succeeded, retrying, true, null))
        val stopped = SendMotion(SendRoute.chainWallet, 0).reach(SendMilestone.stopped, 1_000)
        assertTrue(phases(stopped).none { it == SendPhase.drop || it == SendPhase.waiting })
        assertTrue(SendTimeline.resultShown(stopped, 60_000))
        val broadcast = stopped.reach(SendProgressRules.milestone(SendController.State.succeeded, chain, true, null)!!, 30_000)
        assertEquals(SendPhase.waiting, phases(broadcast).last())
        assertEquals(mapOf(SendMilestone.submitted to 0L, SendMilestone.stopped to 0L), staticMilestones(SendEnding.chainSent, broadcastPending = true))
        assertEquals(SendMilestone.stopped, SendProgressRules.milestone(SendController.State.storageBlocked, journaled, true, null))
    }

    @Test fun phaseLinesAndBlockRow() {
        val chain = SendMotion(SendRoute.chainArk, 0).reach(SendMilestone.sent, 100)
        val waiting = SendPhaseLines.of(chain, 60_000, false, "₿ 5,000", 921_345, null, 2) { it.toString() }
        assertEquals(PhaseLine("Waiting for block {height}", "921346"), waiting)
        val confirmed = SendPhaseLines.of(chain, 60_000, false, "₿ 5,000", 921_346, 921_346, 2) { it.toString() }
        assertEquals(PhaseLine("Confirmed in block {height}", "921346", true, 1L to 2L), confirmed)
        val done = SendPhaseLines.of(chain, 60_000, false, "₿ 5,000", 921_347, 921_346, 2) { it.toString() }
        assertNull(done!!.suffix)
        assertEquals(0L, BlockRow.confirmations(10, null)); assertEquals(3L, BlockRow.confirmations(12, 10))
        assertEquals(PhaseLine("Locking {amount}", "₿ 500"),
            SendPhaseLines.of(SendMotion(SendRoute.lightning, 0).reach(SendMilestone.paying, 0), 1_200, false, "₿ 500", null, null, 1) { it.toString() })
    }

    @Test fun backToRecipientAsksForTheRailAgain() = kotlinx.coroutines.runBlocking {
        val m = SendModel(controller(FakeSendWallet(), TestJournal(), this), "regtest", { error("unused") }, { FakeSendWallet.quote }, {}, this)
        m.arkBalance = 10_000; m.amount = "500"; m.continueStage()
        m.setRecipient("bitcoin:bcrt1q5mq29kaq9kq660m3eepqy8pkv7jhefd69klc22?ark=tark1pj8a9t8ezqqpfdvjfqfst3xzwxnhq7r5lyzg8hp2g7gqdun2vevz5jaaqd7ry7xezqy" +
            "p6e3ghflqezh7k5hkwav8m4fahfaaqtnuqhykjjf5tsvwyt309xkctc2n22")
        m.continueStage()
        assertEquals(SendStage.method, m.stage)
        m.progress = m.progress.copy(selectedRail = SendRail.ark, railConfirmed = true); m.continueStage()
        assertEquals(SendStage.review, m.stage)
        m.back(); assertEquals(SendStage.method, m.stage); assertFalse(m.showReview)
        m.back(); assertEquals(SendStage.recipient, m.stage); assertFalse(m.progress.railConfirmed)
        m.continueStage(); assertEquals("continuing from To offers the rails again", SendStage.method, m.stage)
        m.back(); m.back(); assertEquals(SendStage.amount, m.stage); assertEquals("500", m.amount)
    }

    @Test fun lnurlLabelsDistinguishPayLinksFromAddresses() {
        for (case in SharedFixtures.load("send-lnurl-labels")) {
            val destination = SendDestination.imported(case.input.jsonPrimitive.content)
            val type = SendDestination.parse(destination, "regtest").destinationType
            val expected = case.expected.jsonPrimitive.content
            assertEquals(case.name, expected, SendWhoRules.kind(type, destination, "localhost.com"))
            if (expected == "LNURL-pay") {
                val who = SendWhoRules.of(destination, type, "localhost.com")
                assertEquals(case.name, SendWho.Glyph.lightning, who.glyph)
                assertNull(case.name, who.initial)
                val review = SendWhoRules.recipient(destination, type, "localhost.com")
                assertEquals(case.name, SendDestination.cleaned(destination), review.full)
            }
        }
    }

    @Test fun recentsComeFromSuccessfulOutgoingHistoryOnly() {
        fun row(id: String, destination: String, direction: String = "outgoing", status: String = "successful") =
            com.noahwallet.history.HistoryTransaction(id, "Lnurl", 1, "2026-10-22T10:00:00Z", direction, destination = destination, movementStatus = status)
        val rows = listOf(row("1", "maya@localhost.com"), row("2", "MAYA@localhost.com"), row("3", "bob@localhost.com", status = "failed"),
            row("4", "lucas@localhost.com", direction = "incoming"), row("5", "not a destination"))
        assertEquals(listOf("maya@localhost.com"), SendWhoRules.recents(rows, "regtest"))
        assertEquals(SendWho("maya", "m"), SendWhoRules.of("maya@localhost.com", "lnurl", "localhost.com"))
        assertEquals(SendWho("maya@getalby.com", "m"), SendWhoRules.of("maya@getalby.com", "lnurl", "localhost.com"))
        assertEquals("Noah user", SendWhoRules.kind("lnurl", "maya@localhost.com", "localhost.com"))
        assertEquals("Bitcoin address", SendWhoRules.kind("onchain", "bcrt1q", "localhost.com"))
        // A payment request's review shows only the picked method's target, as iOS does.
        val request = "bitcoin:bcrt1qaddr?lightning=lnbcrt1invoice"
        assertEquals(SendWhoRules.Recipient("Payment request", null, null), SendWhoRules.recipient(request, "bip321", null))
        assertEquals(SendWhoRules.Recipient("Payment request", null, "bcrt1qaddr"),
            SendWhoRules.recipient(request, "bip321", null, com.noahwallet.send.SendPayment("bcrt1qaddr", "onchain", 1000)))
    }
}
