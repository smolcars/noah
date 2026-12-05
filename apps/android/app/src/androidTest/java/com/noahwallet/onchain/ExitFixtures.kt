package com.noahwallet.onchain

import androidx.compose.runtime.*
import com.noahwallet.formatting.BitcoinAmount
import com.noahwallet.formatting.BitcoinAmountUnit
import com.noahwallet.ui.home.HomeToasts
import com.noahwallet.ui.onboarding.OnboardingFrame
import com.noahwallet.ui.settings.LocalSettingsToasts
import java.util.Locale

internal object ExitFixtures {
    const val tip = 921_345L
    val money: (Long) -> String = { BitcoinAmount.format(it, BitcoinAmountUnit.bip177, Locale.US) }
    /** A signed claim transaction, as bark's drain PSBT holds it. */
    const val signedClaim =
        "020000000001013e16e76ee2b6a9dc798b81be3a4903286e4e454dc019c48062d5396b4e21fdca0000000000fdffffff01d09b0000000000002251208751b9234a38be714a8011a0" +
            "2bad9f346f7b80e4a76b13fcacda7b0e2890c5e601408982addc732de240dd1dfb0bd4a66e0ab807073c73d92b26256827a2643735827b1eb0cb92812c4969544c107489479dc54e" +
            "c9bc27409a15bef8486972bf03297f030000"
    private fun txid(n: String) = n.padEnd(64, 'a').take(64)
    private val ids = listOf("root", "branch2", "branch1", "leaf").map(::txid)
    private val packages = ids.mapIndexed { i, id ->
        ExitPackage(id, if (i == 3) 1_288 else 1_620 - 608, if (i == 3) 2 else 5, listOf(2L, 2, 1, 0)[i], null, 608, null)
    }

    private fun vtxo(id: String, amount: Long, state: String = "Spendable", expiry: Long = tip + 4_176) =
        VtxoModel(id.padEnd(64, '0') + ":0", amount, expiry, state, "round", 4, 1_620, true, "server", 144, "anchor:0", "point:0", false, tip)
    val vtxos = listOf(vtxo("c01", 31_000))

    private fun tx(i: Int, kind: String, child: String? = null, block: Long? = null, origin: String? = "wallet") =
        ExitDetails.Transaction(ids[i], ExitDetails.Status(kind, child, block?.let { ExitDetails.Block(it) }, origin.takeIf { child != null }))
    private fun processing(at: Long, vararg txs: ExitDetails.Transaction) = ExitDetails(kind = "processing", tip_height = at, transactions = txs.toList())
    val nofunds = ExitModel(
        vtxos[0].id, 31_000, "Processing",
        processing(tip + 1, tx(0, "confirmed", "fee1", tip + 1), tx(1, "awaiting-cpfp-broadcast"), tx(2, "verify-inputs"), tx(3, "verify-inputs")),
        listOf("processing"),
        listOf(processing(tip, tx(0, "awaiting-confirmation", "fee1"), tx(1, "verify-inputs"), tx(2, "verify-inputs"), tx(3, "verify-inputs"))),
        packages.mapIndexed { i, p -> if (i == 0) p.copy(childTxid = "fee1", childOrigin = "wallet") else p },
        mapOf("fee1" to 1_215), 1_216,
    )
}

/** What Settings gives an exit page: the pose, the theme's palette and the toasts. */
@Composable
internal fun ExitPreviewHost(content: @Composable () -> Unit) {
    OnboardingFrame(null, splitAtWindowCentre = true) {
        CompositionLocalProvider(LocalSettingsToasts provides remember { HomeToasts() }) { content() }
    }
}
