package com.noahwallet.ui

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import com.noahwallet.PaymentActivity
import com.noahwallet.send.*
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PaymentSheetTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private fun send() = controller(FakeSendWallet(), TestJournal(), scope)
    private fun link(value: String = "bitcoin:bcrt1qrequest?amount=0.00001") = Intent(Intent.ACTION_VIEW, Uri.parse(value))
    @After fun cleanUp() { scope.cancel(); PaymentReviews.count.intValue = 0 }

    @Test fun genericSchemesResolveOnlyToTheSheet() {
        val context = RuntimeEnvironment.getApplication()
        for (scheme in listOf("bitcoin", "BITCOIN", "lightning", "LIGHTNING", "lnurlp", "LNURLP")) {
            val intent = link("$scheme:request").addCategory(Intent.CATEGORY_BROWSABLE).setPackage(context.packageName)
            val handlers = context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            assertEquals(scheme, listOf(PaymentActivity::class.java.name), handlers.map { it.activityInfo.name })
            val info = handlers.single().activityInfo
            assertTrue(info.exported)
            assertTrue(info.taskAffinity.isNullOrEmpty())
            assertTrue(info.flags and android.content.pm.ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS != 0)
            context.setTheme(info.theme)
            val attributes = context.obtainStyledAttributes(intArrayOf(android.R.attr.windowIsTranslucent))
            try { assertTrue(attributes.getBoolean(0, false)) } finally { attributes.recycle() }
        }
    }

    @Test fun onlyOneRequestIsAcceptedEvenBeforeTheUserFinishesEnteringAnAmount() {
        val links = PaymentLinks(); val request = PaymentSheetRequest(); val send = send()
        links.receive(link()); request.deliver(links, send)
        assertTrue(request.accepted)
        val original = request.destination
        links.receive(link("lightning:other")); request.deliver(links, send)
        assertTrue(links.blocked); assertNull(links.pending); assertEquals(original, request.destination)
    }

    @Test fun aReviewInTheOtherWindowRejectsTheRequest() {
        val links = PaymentLinks(); val request = PaymentSheetRequest()
        PaymentReviews.count.intValue = 1
        links.receive(link()); request.deliver(links, send())
        assertFalse(request.accepted); assertNull(request.destination); assertTrue(links.blocked)
        // Once that review closes, the next link is taken, and the refusal no longer covers it as "Payment in progress".
        PaymentReviews.count.intValue = 0
        links.receive(link()); request.deliver(links, send())
        assertTrue(request.accepted); assertFalse(links.blocked)
    }

    @Test fun journalLoadingWaitsAndAnUnresolvedPaymentRejectsTheRequest() = runBlocking {
        val links = PaymentLinks(); val request = PaymentSheetRequest(); val send = send()
        send.invalidateForWalletChange()
        links.receive(link()); request.deliver(links, send)
        assertNotNull(links.pending); assertFalse(request.accepted)
        send.reloadForWalletChange()
        val wallet = FakeSendWallet().apply { payBlock = { throw IllegalStateException("unknown") } }
        val unresolved = controller(wallet, TestJournal(), scope)
        unresolved.submit(arkPayment, FakeSendWallet.quote)!!.await()
        request.deliver(links, unresolved)
        assertFalse(request.accepted); assertTrue(links.blocked); assertTrue(unresolved.locked)
    }

    class Host : ComponentActivity() {
        val links: PaymentLinks by viewModels()
        internal val request: PaymentSheetRequest by viewModels()
        override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); links.receive(intent, savedInstanceState) }
    }

    @Test fun rotationRetainsOwnershipAndProcessRestorationDoesNotReplayTheIntent() {
        val host = Robolectric.buildActivity(Host::class.java, link()).setup()
        host.get().request.deliver(host.get().links, send())
        val request = host.get().request
        host.recreate()
        assertSame(request, host.get().request); assertTrue(host.get().request.accepted)
        val state = Bundle()
        host.pause().saveInstanceState(state).stop().destroy()
        val restored = Robolectric.buildActivity(Host::class.java, link()).create(state).start().resume()
        assertFalse(restored.get().request.accepted); assertNull(restored.get().links.pending)
        restored.pause().stop().destroy()
    }
}
