package com.skammessenger.wallet

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class NativeWalletDeliveryFenceTest {
    @Test fun cancellationBeforePolicyCleanupRejectsPreviouslyCheckedResult() {
        val policy=WalletForegroundPolicy { 0L }
        val fence=NativeWalletDeliveryFence()
        assertTrue(policy.started());assertTrue(policy.beginPrompt())
        assertTrue(policy.visible()) // Result passed its preliminary UI guards.
        assertTrue(fence.close()) // Close wins before policy cleanup can run.
        assertTrue(policy.endPrompt()) // This formerly allowed stale success.
        assertFalse(fence.accept())
        assertTrue(fence.isClosed())
        policy.close()
        assertFalse(fence.close());assertFalse(fence.accept())
    }
    @Test fun acceptedDeliveryDoesNotPreventLaterCancellationOrAllowSecondDelivery() {
        val fence=NativeWalletDeliveryFence()
        assertTrue(fence.accept());assertFalse(fence.isClosed())
        assertFalse(fence.accept())
        assertTrue(fence.close());assertTrue(fence.isClosed())
        assertFalse(fence.accept());assertFalse(fence.close())
    }
    @Test fun concurrentDeliveryClaimsHaveExactlyOneWinnerWithoutBlockingCleanup() {
        val fence=NativeWalletDeliveryFence()
        val pool=Executors.newFixedThreadPool(2)
        val start=CountDownLatch(1)
        try {
            val pending=(1..2).map { pool.submit<Boolean> { start.await();fence.accept() } }
            start.countDown()
            assertEquals(1,pending.count { it.get(1,TimeUnit.SECONDS) })
            assertTrue(fence.close());assertTrue(fence.isClosed())
            assertFalse(fence.accept())
        } finally { start.countDown();pool.shutdownNow() }
    }
}
