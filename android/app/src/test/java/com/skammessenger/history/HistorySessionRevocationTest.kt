package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Lock binding races without Android, keys, disk or owner state. */
class HistorySessionRevocationTest {
    private fun session():HistorySession {
        val slot=SlotPosition(0,ByteArray(32),List(4) { it.toString().repeat(64) },ByteArray(4096),ByteArray(256),0,ByteArray(512))
        return HistorySession(Any(),OpenedSlot(slot,ByteArray(48) { 1 },HistoryAccount("https://fixture.invalid","A".repeat(43))),0)
    }
    private fun rejects(expected:VaultError,block:()->Unit) {
        try { block();fail("invalid binding accepted") } catch(e:VaultException) { assertEquals(expected,e.code) }
    }
    @Test fun callbackFailureStillRevokesAndWipesTheSessionExactlyOnce() {
        val s=session();val n=AtomicInteger()
        s.onStoreLocked { n.incrementAndGet();error("fixture failure") }
        try { s.revoke();fail("failure swallowed") } catch(e:IllegalStateException) { assertEquals("fixture failure",e.message) }
        assertTrue(s.closed);assertTrue(s.opened.wrapped.all { it==0.toByte() });s.revoke();s.lockRestoredAccount();assertEquals(1,n.get())
        rejects(VaultError.LOCKED) { s.onStoreLocked { n.incrementAndGet() } };assertEquals(1,n.get())
    }
    @Test fun competingBindingCannotRemoveTheFirstAndClosedSubscriptionNeverFires() {
        val s=session();val first=AtomicInteger();val second=AtomicInteger()
        val registration=s.onStoreLocked { first.incrementAndGet() }
        rejects(VaultError.CONFLICT) { s.onStoreLocked { second.incrementAndGet() } }
        s.lockRestoredAccount();s.revoke();registration.close();assertEquals(1,first.get());assertEquals(0,second.get())
        val other=session();other.onStoreLocked { second.incrementAndGet() }.close();other.revoke();assertEquals(0,second.get())
    }
    @Test fun concurrentSubscribeAndRevokeNeverMissAnInstalledBindingOrCallItTwice() {
        val pool=Executors.newFixedThreadPool(2)
        try { repeat(200) {
            val s=session();val calls=AtomicInteger();val go=CountDownLatch(1)
            val bind=pool.submit<Boolean> {
                check(go.await(5,TimeUnit.SECONDS))
                try { s.onStoreLocked { calls.incrementAndGet() };true }
                catch(e:VaultException) { assertEquals(VaultError.LOCKED,e.code);false }
            }
            val revoke=pool.submit { check(go.await(5,TimeUnit.SECONDS));s.revoke() }
            go.countDown();val installed=bind.get(5,TimeUnit.SECONDS);revoke.get(5,TimeUnit.SECONDS)
            assertTrue(s.closed);assertTrue(calls.get() in 0..1);if(installed)assertEquals(1,calls.get())
            s.revoke();assertTrue(calls.get() in 0..1)
        } } finally { pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS)) }
    }
}
