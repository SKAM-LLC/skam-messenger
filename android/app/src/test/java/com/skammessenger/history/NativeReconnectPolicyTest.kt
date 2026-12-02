package com.skammessenger.history

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The page's V2 reconnect loop (connection.js) as NativeReconnectPolicy. */
class NativeReconnectPolicyTest {
    private fun policy(r:Double=.5)=NativeReconnectPolicy { r }.apply { markReady();markLost() }

    @Test fun classifies() {
        assertEquals(SignInRefusal.LOCK,NativeReconnectPolicy.classify("LOCKED",null))
        assertEquals(SignInRefusal.UPDATE,NativeReconnectPolicy.classify("CLIENT_UPDATE_REQUIRED","x"))
        assertEquals(SignInRefusal.SUSPENDED,NativeReconnectPolicy.classify("ACCOUNT_SUSPENDED",null))
        assertEquals(SignInRefusal.SUSPENDED,NativeReconnectPolicy.classify("AUTH_REJECTED",NativeReconnectPolicy.SUSPENDED_TEXT))
        assertEquals(SignInRefusal.DELETED,NativeReconnectPolicy.classify("AUTH_REJECTED","Account deleted"))
        assertEquals(SignInRefusal.DELETED,NativeReconnectPolicy.classify(null,"Account permanently deleted"))
        assertEquals(SignInRefusal.RETRY,NativeReconnectPolicy.classify("AUTH_REJECTED","Account deleted soon"))
        assertEquals(SignInRefusal.RETRY,NativeReconnectPolicy.classify(null,null))
    }
    @Test fun nothingBeforeReadyOrWhenUp() {
        val p=NativeReconnectPolicy { .5 }
        p.markLost();assertNull(p.next(false,true))
        p.markReady();assertEquals(1000L,p.next(false,true))
        p.started();assertNull(p.next(false,true)) // one attempt at a time
        p.succeeded(open=true);assertNull(p.next(false,true)) // not lost any more
    }
    @Test fun stepsGrowAndJitter() {
        val p=policy()
        val seen=ArrayList<Long?>()
        repeat(7) { seen.add(p.next(false,true));p.started();assertTrue(p.failed("NETWORK","x")) }
        assertEquals(listOf(1000L,2000L,5000L,10000L,30000L,30000L,30000L),seen)
        assertEquals(24000L,policy(0.0).apply { repeat(5) { started();failed(null,null) } }.next(false,true))
        assertEquals(1200L,policy(1.0).next(false,true))
    }
    @Test fun nowUnlessOffline() {
        val p=policy()
        assertEquals(0L,p.next(true,true))
        assertEquals(30000L,p.next(true,false)) // offline: the slow end, even when asked for now
        assertEquals(4,p.step)
    }
    @Test fun authRejectedWaitsAtTheSlowEnd() {
        val p=policy();p.started();assertTrue(p.failed("AUTH_REJECTED","server says no"))
        assertEquals(30000L,p.next(false,true))
    }
    @Test fun successResetsAndADropMeanwhileTriesAgain() {
        val p=policy();repeat(3) { p.started();p.failed(null,null) }
        p.started();p.succeeded(open=false)
        assertEquals(0,p.step);assertEquals(1000L,p.next(false,true))
    }
    @Test fun terminalRefusalsStop() {
        for(code in listOf("LOCKED","CLIENT_UPDATE_REQUIRED","ACCOUNT_SUSPENDED")) {
            val p=policy();p.started();assertFalse(p.failed(code,null));assertNull(p.next(true,true));assertFalse(p.shouldTry(false,false,true))
        }
        val p=policy();p.started();assertFalse(p.failed(null,"Account deleted"));assertEquals(SignInRefusal.DELETED,p.ended)
    }
    @Test fun backgroundWaitsUnlessInACall() {
        val p=policy()
        assertFalse(p.shouldTry(background=true,inCall=false,online=true))
        assertTrue(p.shouldTry(background=true,inCall=true,online=true))
        assertFalse(p.shouldTry(background=false,inCall=false,online=false));assertEquals(4,p.step)
        assertTrue(p.shouldTry(background=false,inCall=false,online=true))
    }
    @Test fun stopEnds() { val p=policy();p.stop();assertNull(p.next(true,true)) }
}
