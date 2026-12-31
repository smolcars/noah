package com.noahwallet.ui

import com.noahwallet.history.HistoryFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date

class DemoModeTest {
    @Test
    fun `shared demo fixture decodes into valid balance and history`() {
        val raw = checkNotNull(javaClass.classLoader?.getResource("demo-mode.json")) {
            "Missing demo-mode.json test resource"
        }.readText()
        val data = DemoModeData.decode(raw)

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
}
