package com.skammessenger.calls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The call rules ported from calls.js / call-ice.js / call-notifications.js (CallGates). */
class CallGatesTest {
    private var t=1_000_000L
    private val clock={ t }
    private val peer="A".repeat(42)+"A"
    private val ref="ab".repeat(32)

    @Test fun noticeDeadline() {
        assertEquals(t+30_000,CallNotice(ref,5,30_000).deadline(t))
        assertEquals(0L,CallNotice("bad",5,30_000).deadline(t))
        assertEquals(0L,CallNotice(ref,5,CallTiming.RING_MS+1).deadline(t))
        assertEquals(0L,CallNotice(ref,5,1000,receivedAt=t+1).deadline(t)) // received in the future
        assertFalse(CallNotice(ref,5,1000,receivedAt=t-2000).live(t))
    }
    @Test fun inviteFreshness() {
        assertTrue(CallTiming.inviteFresh(null,0))
        assertTrue(CallTiming.inviteFresh(1000,1000+CallTiming.RING_MS))
        assertFalse(CallTiming.inviteFresh(1000,1000+CallTiming.RING_MS+CallTiming.CLOCK_SKEW_MS+1))
        assertFalse(CallTiming.inviteFresh(1000+CallTiming.CLOCK_SKEW_MS+1,1000))
    }
    @Test fun endedCallsRememberAndForget() {
        val e=EndedCalls(clock)
        assertFalse(e.ended(peer,"c1"))
        assertTrue(e.ended(peer,"c1",remember=true))
        assertTrue(e.ended(peer,"c1"))
        assertTrue(e.ended(peer,null))
        t+=CallTiming.RETIRE_MS
        assertFalse(e.ended(peer,"c1"))
    }
    @Test fun iceQueueKeepsPerCallOnceAndBounded() {
        val q=CallIceQueue(clock)
        val p=IcePath("0",0,"candidate:1 1 udp 1 1.2.3.4 5 typ host")
        assertTrue(q.push(peer,"c1",p))
        assertFalse(q.push(peer,"c1",p)) // a repeat
        assertFalse(q.push("short","c1",p))
        assertFalse(q.push(peer,"c1",IcePath("0",70000,"x")))
        assertFalse(q.push(peer,"c1",IcePath("0",0,"нелатиница")))
        assertEquals(emptyList<IcePath>(),q.take(peer,"c2"))
        assertEquals(listOf(p),q.take(peer,"c1"))
        assertEquals(emptyList<IcePath>(),q.take(peer,"c1"))
        for(i in 0 until 130) q.push(peer,"c3",IcePath("0",0,"cand $i"))
        assertEquals(128,q.take(peer,"c3").size)
    }
    @Test fun iceQueueExpires() {
        val q=CallIceQueue(clock)
        q.push(peer,"c1",IcePath(null,0,"cand"))
        t+=CallTiming.RETIRE_MS
        assertEquals(emptyList<IcePath>(),q.take(peer,"c1"))
    }
    @Test fun noticeGateOncePerRingingCall() {
        val g=CallNoticeGate(clock)
        assertTrue(g.request(ref,7,20_000))
        assertFalse(g.take(true,"cd".repeat(32),7,t+10_000)) // another call
        assertFalse(g.take(false,ref,7,t+10_000))            // not ringing
        assertTrue(g.take(true,ref,7,t+10_000))
        assertFalse(g.request(ref,7,20_000))                 // used
    }
    @Test fun noticeGateFinishAndStale() {
        val g=CallNoticeGate(clock)
        g.finish(ref)
        assertFalse(g.request(ref,7,20_000))
        val other="ef".repeat(32)
        assertTrue(g.request(other,7,1_000))
        t+=1_001
        assertFalse(g.take(true,other,7,t+5_000))
    }
}
