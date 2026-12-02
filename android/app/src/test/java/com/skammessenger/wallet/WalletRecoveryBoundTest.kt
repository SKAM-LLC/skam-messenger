package com.skammessenger.wallet

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class WalletRecoveryBoundTest {
    private fun payload()=WalletRecovery(ByteArray(32){23},"fixture").use { it.encode() }
    private fun rejected(block:()->Unit) {
        try { block();fail("revoked recovery loan accepted") }
        catch(e:IllegalStateException) { assertEquals("fixture revoked",e.message) }
    }
    @Test fun boundDecodeCannotIgnoreAnAlreadyRevokedOwner() {
        val raw=payload();try { rejected { WalletRecovery.decodeBound(raw) { error("fixture revoked") } } }
        finally { raw.fill(0) }
    }
    @Test fun secondLoanInsideCallbackAndLateResultAreRefusedAndCopiesWiped() {
        val alive=AtomicBoolean(true);val raw=payload();var copy:ByteArray?=null
        val recovery=try { WalletRecovery.decodeBound(raw) { check(alive.get()){ "fixture revoked" } } }
        finally { raw.fill(0) }
        try {
            rejected { recovery.useMaterial { entropy,_ ->
                copy=entropy;alive.set(false)
                rejected { recovery.useMaterial { _,_ -> fail("second loan") } };7
            } }
            assertTrue(copy!!.all { it==0.toByte() })
        } finally { recovery.close() }
    }
    @Test fun closeDoesNotWaitForTheMaterialCallbackMonitor() {
        val recovery=WalletRecovery(ByteArray(32){24},"fixture")
        val entered=CountDownLatch(1);val closed=CountDownLatch(1);val executor=Executors.newSingleThreadExecutor()
        val task=executor.submit { check(entered.await(3,TimeUnit.SECONDS));recovery.close();closed.countDown() }
        try {
            try {
                recovery.useMaterial { _,_ -> entered.countDown();assertTrue(closed.await(2,TimeUnit.SECONDS));7 }
                fail("late unbound callback result accepted after close")
            } catch(e:IllegalStateException) { assertEquals("Wallet material is closed",e.message) }
            task.get(3,TimeUnit.SECONDS)
        } finally { entered.countDown();recovery.close();executor.shutdownNow() }
    }
}
