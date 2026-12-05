package com.noahwallet.widgets

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.view.View
import android.widget.TextView
import com.noahwallet.R
import com.noahwallet.formatting.BitcoinAmount
import com.noahwallet.formatting.BitcoinAmountUnit
import com.noahwallet.formatting.FiatCurrency
import com.noahwallet.localization.L10n
import com.noahwallet.services.storage.LegacyLocale
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
// Layouts are chosen by measured text: real fonts throughout.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NoahWidgetProviderTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private fun language(code: String) { context.getSharedPreferences("gt_store", 0).edit().putString(LegacyLocale.key, code).commit() }
    private val now = 1_761_577_200_000L
    private val hour = 3_600_000L
    private val month = WidgetSnapshot(balance = 252_742, arriving = 100_000,
        daily = listOf(222600, 230600, 228100, 228100, 232942, 232942, 228742, 228742, 243742, 233742, 233742, 230542, 251542, 251542,
            245542, 240542, 240542, 250042, 251542, 251542, 243742, 243242, 243242, 255242, 261242, 261242, 257242, 247242, 250642, 252742, 252742),
        writtenAt = now, fiatCurrency = "USD", fiatPrice = 112_000.0)

    @Before fun reset() {
        context.getSharedPreferences("gt_store", 0).edit().clear().commit()
        context.getSharedPreferences("com.noahwallet.regtest", 0).edit().clear().commit()
    }

    @Test fun contentFollowsHomeInEveryLanguage() {
        for (code in LegacyLocale.supported) {
            language(code)
            val locale = Locale.forLanguageTag(LegacyLocale.resolved(context))
            val content = WidgetContent.of(context, month.copy(renewDue = now + 18 * hour + 600_000), "regtest", now)
            assertEquals(BitcoinAmount.format(252_742, BitcoinAmountUnit.bip177, locale), content.balance)
            assertEquals(FiatCurrency.format(283.07, "USD", locale), content.fiat)
            assertEquals("+" + BitcoinAmount.format(30_142, BitcoinAmountUnit.bip177, locale), content.change)
            assertEquals(" · " + L10n.plural(context, "{n} days", 30), content.days)
            assertEquals(L10n.text(context, "Regtest"), content.chip)
            assertEquals(WidgetContent.Status.Renew(L10n.text(context, "Renew"), L10n.plural(context, "Expires in {n} hours", 18)), content.status)
            assertEquals(listOf(L10n.text(context, "Receive"), L10n.text(context, "Scan"), L10n.text(context, "Send")),
                listOf(content.receive, content.scan, content.send))
        }
        language("sv")
        val sv = WidgetContent.of(context, month.copy(amountUnit = "sats"), "signet", now)
        assertEquals("252 742 sats", sv.balance); assertTrue(sv.satsSuffix)
        assertEquals("Signet", sv.chip)
        assertEquals(WidgetContent.Status.Arriving("+100 000 sats på väg"), sv.status)
        language("en")
        val en = WidgetContent.of(context, month, "mainnet", now)
        assertEquals("₿ 252,742", en.balance); assertNull(en.chip)
        assertEquals("+₿ 30,142 · 30 days", en.change + en.days)
        assertEquals("₿ 252,742, \$283.07, +₿ 30,142 · 30 days, +₿ 100,000 arriving", en.description)
    }

    @Test fun hiddenDrawsNoWaveAndDotsEverywhere() {
        language("en")
        val hidden = WidgetContent.of(context, month.copy(hidden = true), "regtest", now)
        assertNull(hidden.wave); assertNull(hidden.change); assertNull(hidden.days)
        assertEquals("₿ ••••••", hidden.balance)
        assertEquals("\$ ••••", hidden.fiat)
        // As Home words it.
        assertEquals(WidgetContent.Status.Arriving("•••• arriving"), hidden.status)
        assertFalse("TalkBack reads no amount", hidden.description.any { it.isDigit() })
        val sats = WidgetContent.of(context, month.copy(hidden = true, amountUnit = "sats"), "regtest", now)
        assertEquals("•••••• sats", sats.balance)
        assertEquals(WidgetContent.Status.Arriving("•••• arriving"), sats.status)
        // The sea is drawn as calm water: a flat line with a ripple at 72% of the band.
        val frame = WidgetViews.frame(WidgetLayout.small, hidden, 180f, 180f)!!
        val line = WidgetSea.line(hidden.wave, frame)
        assertEquals((frame.band * .72f).toInt().toFloat(), line.today, 1f)
    }

    @Test fun calmWaterAndNoLabelForANewWalletOrOldKeys() {
        language("en")
        val fresh = WidgetContent.of(context, WidgetSnapshot(balance = 0, daily = List(31) { 0L }, writtenAt = now), "mainnet", now)
        assertNull(fresh.wave); assertNull(fresh.change); assertEquals("₿ 0", fresh.balance); assertNull(fresh.status)
        val legacy = WidgetContent.of(context, WidgetSnapshot(balance = 1_234_567), "regtest", now)
        assertNull(legacy.wave); assertNull(legacy.fiat); assertEquals("₿ 1,234,567", legacy.balance); assertNull(legacy.status)
    }

    @Test fun renewCountsDownWithoutTheAppAndWinsOverArriving() {
        language("en")
        fun status(due: Long) = WidgetContent.of(context, month.copy(renewDue = due), "regtest", now).status
        assertEquals(WidgetContent.Status.Renew("Renew", "Expires in 2 hours"), status(now + 2 * hour + 59 * 60_000))
        assertEquals(WidgetContent.Status.Renew("Renew", "Expires in 1 hour"), status(now + hour))
        assertEquals(WidgetContent.Status.Renew("Renew", "Expires in under an hour"), status(now + 59 * 60_000))
        // After the due time the line goes; arriving shows again.
        assertEquals(WidgetContent.Status.Arriving("+₿ 100,000 arriving"), status(now))
    }

    @Test fun aLaterDayMovesTheWaveOn() {
        val tomorrow = WidgetContent.of(context, month, "regtest", now + 24 * hour)
        assertEquals(month.daily!!.drop(1) + 252_742L, tomorrow.wave)
    }

    private val foldSlots = listOf(android.util.SizeF(360f, 600f), android.util.SizeF(660f, 280f), android.util.SizeF(740f, 560f),
        android.util.SizeF(620f, 680f))
    /** The launcher's limit on a Pixel Fold that booted closed: 6 × its 1080 × 2092 cover. */
    private val closedBootCap = 6L * 1080 * 2092
    private fun bytes(built: WidgetViews.Built) = built.bitmaps.distinctBy { System.identityHashCode(it) }.sumOf { it.allocationByteCount.toLong() }

    /**
     * A Fold reports up to four slots and their bitmaps travel in one update, which the launcher refuses above 6 × the
     * pixels of the display it booted on. Unfolded, only the inner display is listed, though it may have booted closed
     * (Sol review: an 18,052,100-byte No-wallet plan against a 13,556,160-byte cap).
     */
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun foldSlotsStayInsideTheLaunchersBitmapBudget() {
        language("en")
        val unfolded = WidgetViews.budget(listOf(2208L * 1840))
        assertTrue("never more than a closed boot allows", unfolded <= closedBootCap)
        assertEquals("a phone's own display still decides", WidgetViews.budget(listOf(720L * 1280)), 6L * 720 * 1280 * 4 / 5)
        val fullSlots = foldSlots.sumOf { Math.round(it.width * 2.75f).toLong() * Math.round(it.height * 2.75f) * 4 }
        assertTrue("the old full-slot seas didn't fit", fullSlots > closedBootCap)
        for (content in listOf(null, WidgetContent.of(context, month, "regtest", now), WidgetContent.of(context, month.copy(hidden = true), "regtest", now))) {
            val built = WidgetViews.buildAll(context, "regtest", content, foldSlots, 2.75f, unfolded)
            assertTrue("${bytes(built)} bytes", bytes(built) <= unfolded)
            assertEquals(foldSlots.toSet(), built.views.keys)
        }
        // Where it fits, full resolution: one slot draws at 2.75 px per dp.
        val one = WidgetViews.buildAll(context, "regtest", null, foldSlots.take(1), 2.75f, unfolded)
        assertEquals(Math.round(360 * 2.75f), one.bitmaps.single().width)
    }

    /**
     * The Fold's two-column 4×4 reports five sizes, its own (380.57 × 468.95) the fifth: keeping four left none that
     * fitted, and Android drew the smallest, the 2×2 design. Every size stays, within the bitmap budget.
     */
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun everyReportedSizeIsKept() {
        language("en")
        val slot = android.util.SizeF(380.57144f, 468.9524f)
        val reported = listOf(android.util.SizeF(368f, 477.7143f), android.util.SizeF(368f, 477.7143f), android.util.SizeF(319.2381f, 541.3333f),
            android.util.SizeF(319.2381f, 541.3333f), android.util.SizeF(595.8095f, 353.5238f), android.util.SizeF(595.8095f, 353.5238f),
            android.util.SizeF(380.57144f, 470.09525f), slot)
        fun options(sizes: List<android.util.SizeF>) =
            android.os.Bundle().apply { putParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES, ArrayList(sizes)) }
        val sizes = NoahWidgetProvider.sizes(options(reported))
        assertEquals(reported.distinct(), sizes)
        assertEquals(WidgetLayout.medium, WidgetLayout.of(slot.width, slot.height))
        for (content in listOf(null, WidgetContent.of(context, month, "regtest", now))) {
            val built = WidgetViews.buildAll(context, "regtest", content, sizes, 2.625f, WidgetViews.budget(listOf(2208L * 1840)))
            assertTrue(slot in built.views.keys)
            assertTrue("${bytes(built)} bytes", bytes(built) <= WidgetViews.budget(listOf(2208L * 1840)))
        }
        // A size map takes 16 at most.
        assertEquals(16, NoahWidgetProvider.sizes(options(List(20) { android.util.SizeF(200f + it, 200f) })).size)
    }

    /** A launcher that still refuses the update (a lower limit than we took) gets it again with a quarter of the bytes. */
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aRefusedUpdateIsRetriedWithSmallerBitmaps() {
        language("en")
        // As if the budget came from the inner display alone, with no bound: the cover's limit refuses it.
        val tooMuch = 6L * 2208 * 1840
        val budgets = mutableListOf<Long>(); var built: WidgetViews.Built? = null; var shown: WidgetViews.Built? = null
        NoahWidgetProvider.publish(tooMuch, { budget -> budgets += budget
            WidgetViews.buildAll(context, "regtest", null, foldSlots, 2.75f, budget).also { built = it }.views.values.first() }) {
            require(bytes(built!!) <= closedBootCap) { "RemoteViews for widget update exceeds maximum bitmap memory usage" }
            shown = built
        }
        assertEquals(listOf(tooMuch, tooMuch / 4), budgets)
        assertNotNull("No wallet replaces the deleted balance", shown)
        // A second refusal isn't retried again: the provider logs it.
        var attempts = 0
        assertThrows(IllegalArgumentException::class.java) {
            NoahWidgetProvider.publish(1_000, { WidgetViews.buildAll(context, "regtest", null, foldSlots.take(1), 1f, it).views.values.first() }) {
                attempts++; throw IllegalArgumentException("refused")
            }
        }
        assertEquals(2, attempts)
    }

    private fun View.text(id: Int) = findViewById<TextView>(id).text.toString()
    private fun View.shown(id: Int) = findViewById<View>(id)?.visibility == View.VISIBLE
    /** The balance is drawn (Space Grotesk, see WidgetType); its view carries the text. */
    private fun View.balance() = findViewById<android.widget.ImageView>(R.id.widget_balance).let {
        assertNotNull(it.drawable); it.contentDescription.toString()
    }

    /** The placed widget renders through the provider, from the old keys before the app runs, then the full snapshot. */
    @Test fun placedWidgetRendersOldKeysThenTheSnapshot() {
        language("en")
        val manager = AppWidgetManager.getInstance(context)
        shadowOf(manager).bindAppWidgetId(1, ComponentName(context, NoahWidgetRegtestProvider::class.java))
        fun render(): View {
            NoahWidgetProvider::class.java.getDeclaredMethod("updateWidget", Context::class.java, AppWidgetManager::class.java, Int::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(NoahWidgetRegtestProvider(), context, manager, 1)
            return shadowOf(manager).getViewFor(1)
        }
        assertNull("No snapshot: No wallet", render().findViewById<View>(R.id.widget_balance))
        context.getSharedPreferences("com.noahwallet.regtest", 0).edit().putLong("totalBalance", 1_234_567).putLong("onchainBalance", 1)
            .putLong("offchainBalance", 2).putLong("pendingBalance", 12_345).putLong("closestExpiryBlocks", 24).putLong("expiryThreshold", 24).commit()
        val old = render()
        assertEquals("₿ 1,234,567", old.balance())
        assertFalse("old keys never show arriving", old.shown(R.id.widget_status))
        assertEquals("", old.text(R.id.widget_change))
        context.getSharedPreferences("com.noahwallet.regtest", 0).edit().clear()
            .putString(WidgetSnapshot.KEY, month.copy(writtenAt = System.currentTimeMillis()).encode()).commit()
        assertEquals("+₿ 30,142", render().text(R.id.widget_change))
    }

    /** The picker's descriptions are resources the launcher resolves itself. */
    @Test fun pickerDescriptionsMatchTheCatalogsInEveryLocale() {
        val resources = mapOf(R.string.widget_mainnet_description to "View your Bitcoin balance",
            R.string.widget_signet_description to "View your Bitcoin balance on signet",
            R.string.widget_regtest_description to "View your Bitcoin balance on regtest")
        for (locale in LegacyLocale.supported) {
            language(locale)
            for ((id, source) in resources) assertEquals("$locale: $source", L10n.text(context, source), L10n.context(context).getString(id))
        }
    }
}
