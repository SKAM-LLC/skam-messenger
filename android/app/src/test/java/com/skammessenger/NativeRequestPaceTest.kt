package com.skammessenger

import org.junit.Assert.*
import org.junit.Test

/** Pure JVM: a fake clock and sleep; no socket. */
class NativeRequestPaceTest {
    @Test fun atMostTheGivenNumberGoInAnySecondAndTheNextWaitsForTheOldestToAge() {
        var t=0L;val slept=ArrayList<Long>()
        val pace=NativeRequestPace(6,{ t },{ ms -> slept.add(ms);t+=ms*1_000_000 })
        repeat(6) { pace.acquire() }
        assertTrue("the first six go at once",slept.isEmpty())
        t+=200_000_000
        pace.acquire()
        assertEquals("the seventh waits until the first is a second old",listOf(800L),slept)
        // The window slides: requests spread over the next second go at once again.
        repeat(5) { t+=150_000_000;pace.acquire() }
        assertEquals(listOf(800L),slept)
        pace.acquire()
        assertEquals(2,slept.size);assertTrue(slept[1] in 1L..1000L)
    }

    @Test fun aBadRateIsRefused() {
        for(rate in listOf(0,21,-1)) try { NativeRequestPace(rate);fail("rate $rate accepted") } catch(_:IllegalArgumentException) {}
    }
}
