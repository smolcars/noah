package com.noahwallet.ui

import com.noahwallet.history.HistoryFilter
import com.noahwallet.send.SendPayment
import com.noahwallet.send.SendQuote
import com.noahwallet.send.SendSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date

class DemoModeTest {
    @Test
    fun `shared demo fixture decodes into valid balance and history`() {
        val data = loadFixture()

        assertEquals("noah@noahwallet.io", data.address)
        assertEquals("noahwallet.io", data.ownDomain)
        assertTrue("satoshi@noahwallet.io" in data.suggestions)
        assertTrue(data.avatars["noah@noahwallet.io"]?.isNotEmpty() == true)
        assertTrue(data.avatars["satoshi@noahwallet.io"]?.isNotEmpty() == true)
        assertEquals(data.arkSpendableSats.toULong(), data.balance.ark.spendable)
        assertEquals(data.onchainConfirmedSats.toULong(), data.balance.onchain.confirmed)
        assertTrue(data.balance.totalSats > 0uL)

        val rows = data.history(now = Date(1_750_000_000_000L), currency = "USD")
        assertEquals(data.transactions.size, rows.size)
        assertTrue(rows.any { HistoryFilter.Lightning.includes(it) })
        assertTrue(rows.any { HistoryFilter.Ark.includes(it) })
        assertTrue(rows.any { HistoryFilter.Onchain.includes(it) })
        assertEquals("Bitrefill", rows.first { it.id == "demo-7" }.description)
        assertEquals("Dinner split", rows.first { it.id == "demo-5" }.description)
        assertTrue(rows.all { it.btcPrice != null && it.sortTimestamp != null })
    }

    @Test
    fun `onchain demo send debits ledger once across receipt refreshes`() {
        val data = loadFixture()
        val ledger = DemoLedger(data, "USD")
        val initialRows = ledger.rows.size
        val payment = SendPayment(
            method = "onchain",
            destination = data.onchainAddress,
            amount = 1_000L,
            source = SendSource.onchain,
        )
        val quote = SendQuote(amount = 1_000L, fee = 420L, total = 1_420L)
        val firstReceipt = demoReceipt(payment, quote, 901u)

        ledger.recordSent(payment, firstReceipt, "USD")
        ledger.recordSent(payment, firstReceipt, "USD")

        assertEquals((data.onchainConfirmedSats - 1_420L).toULong(), ledger.balance.onchain.confirmed)
        assertEquals(initialRows + 1, ledger.rows.size)

        val secondReceipt = demoReceipt(payment, quote, 902u)
        assertNotEquals(firstReceipt.txid, secondReceipt.txid)
        ledger.recordSent(payment, secondReceipt, "USD")
        assertEquals((data.onchainConfirmedSats - 2_840L).toULong(), ledger.balance.onchain.confirmed)
        assertEquals(initialRows + 2, ledger.rows.size)
    }

    @Test
    fun `own domain recipient supports Ark with comment`() = runBlocking {
        val data = loadFixture()
        val route = demoResolveRecipient("satoshi@noahwallet.io", data)
        assertTrue(route.arkReports(1_000L))
        assertNotNull(route.arkRail(1_000L, "Have some sats!", emptyMap()))

        val external = demoResolveRecipient("alex@getalby.com", data)
        assertNull(external.arkRail(1_000L, "", emptyMap()))
    }

    private fun loadFixture(): DemoModeData {
        val raw = checkNotNull(javaClass.classLoader?.getResource("demo-mode.json")) {
            "Missing demo-mode.json test resource"
        }.readText()
        return DemoModeData.decode(raw)
    }
}
