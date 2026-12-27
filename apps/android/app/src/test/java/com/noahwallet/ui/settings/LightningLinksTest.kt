package com.noahwallet.ui.settings

import android.content.Intent
import com.noahwallet.ui.PaymentLinks
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class LightningLinksTest {
    private val own = "com.noahwallet.mainnet"
    private fun handler(resolved: String?, vararg handlers: String) = LightningLinks.handler(resolved, handlers.toSet() + own, own) { "Label $it" }

    @Test fun readsWhoOpensLightningLinks() {
        assertEquals(LightningLinks.Handler.Noah, handler(own))
        // Android's chooser resolves to the platform's ResolverActivity, which handles nothing itself.
        assertEquals(LightningLinks.Handler.Ask, handler("android", "other.wallet"))
        assertEquals(LightningLinks.Handler.Ask, handler(null))
        assertEquals(LightningLinks.Handler.Other("other.wallet", "Label other.wallet"), handler("other.wallet", "other.wallet"))
    }

    @Test fun theProbeIsABrowserLinkThatNeverPays() {
        val probe = LightningLinks.probe()
        assertEquals(Intent.ACTION_VIEW, probe.action)
        assertTrue(probe.hasCategory(Intent.CATEGORY_BROWSABLE))
        assertEquals("lightning", probe.data?.scheme)
        assertNull(PaymentLinks.destination(PaymentLinks.defaultCheck))
        assertNull(PaymentLinks.destination(PaymentLinks.defaultCheck.uppercase()))
        val links = PaymentLinks().apply { receive(probe) }
        assertNull(links.pending)
    }
}
