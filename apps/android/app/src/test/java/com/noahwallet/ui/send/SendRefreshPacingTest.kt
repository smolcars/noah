package com.noahwallet.ui.send

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** Send's automatic refresh: entering Send and the visible-screen loop share one pace of at most every 30 s. */
class SendRefreshPacingTest {
    @Test fun automaticRefreshesRunAtMostEveryThirtySeconds() = runBlocking {
        var now = 1_000L
        var runs = 0
        val pacing = SendRefresh(clock = { now })
        assertEquals(0L, pacing.wait())
        pacing.ifDue { runs++ }
        assertEquals("entering Send refreshes", 1, runs)
        now += 5_000
        pacing.ifDue { runs++ }
        assertEquals("leaving and returning 5 s later doesn't", 1, runs)
        assertEquals("the loop sleeps the rest of the 30 s", 25_000L, pacing.wait())
        now += 25_000
        pacing.ifDue { runs++ }
        assertEquals(2, runs)
        assertEquals(30_000L, pacing.wait())
        now += 31_000
        assertEquals(0L, pacing.wait())
    }

    @Test fun aSkippedCheckRunsOnceItIsDueUnlessAnotherRefreshLandedFirst() = runBlocking {
        var now = 1_000L
        var runs = 0
        val slept = mutableListOf<Long>()
        val pacing = SendRefresh(every = 30_000, clock = { now }, sleep = { ms -> slept += ms; now += ms })

        pacing.ifDue { runs++ }
        now += 5_000
        pacing.whenDue { runs++ }
        assertEquals("deferred check slept the remainder of the window", listOf(25_000L), slept)
        assertEquals("deferred check ran once due", 2, runs)

        // If another refresh completes while whenDue is waiting, whenDue bails without sleeping again or running its callback.
        now = 1_000L
        var initialRuns = 0
        var competitorRuns = 0
        var waiterRuns = 0
        val bailoutSleeps = mutableListOf<Long>()
        var competed = false
        var latePacing: SendRefresh? = null
        latePacing = SendRefresh(every = 30_000, clock = { now }, sleep = { ms ->
            bailoutSleeps += ms
            now += ms
            if (!competed) {
                competed = true
                latePacing!!.ifDue { competitorRuns++ }
            }
        })
        latePacing.ifDue { initialRuns++ }
        now += 10_000
        latePacing.whenDue { waiterRuns++ }
        assertEquals(1, initialRuns)
        assertEquals("competing refresh ran during the wait", 1, competitorRuns)
        assertEquals("waiter bailed out without running its callback", 0, waiterRuns)
        assertEquals("waiter returned without sleeping another interval", listOf(20_000L), bailoutSleeps)
    }
}
