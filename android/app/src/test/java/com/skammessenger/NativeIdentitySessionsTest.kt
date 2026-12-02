package com.skammessenger

import org.junit.Assert.*
import org.junit.Test
import com.skammessenger.ratchet.DmV2TransportFailure

class NativeIdentitySessionsTest {
    @Test fun lockAndSameAccountReloadNeverReviveAFormerLease() {
        val source=NativeIdentitySessions();assertNull(source.snapshot())
        val a=source.replace("A");var revoked=0;a.onRevoked { revoked++ }
        a.requireCurrent();val a2=source.replace("A")
        assertEquals(1,revoked);assertThrows(IllegalStateException::class.java) { a.requireCurrent() }
        a2.requireCurrent();source.invalidate();source.invalidate();assertNull(source.snapshot())
        assertThrows(IllegalStateException::class.java) { a2.requireCurrent() };assertEquals(1,revoked)
    }
    @Test fun subscriptionsCloseAndStaleSubscriptionsCannotBeInstalled() {
        val source=NativeIdentitySessions();val a=source.replace("A");var calls=0
        val closed=a.onRevoked { calls++ };closed.close();closed.close();a.onRevoked { calls++ }
        source.replace("B");assertEquals(1,calls)
        assertThrows(IllegalStateException::class.java) { a.onRevoked { calls++ } };assertEquals(1,calls)
    }
    @Test fun failingRevocationStillInvalidatesEverySubscriberAndDoesNotPublishANewLease() {
        val source=NativeIdentitySessions();val a=source.replace("A");var second=false
        a.onRevoked { throw IllegalStateException("fault") };a.onRevoked { second=true }
        assertThrows(IllegalStateException::class.java) { source.replace("B") }
        assertTrue(second);assertNull(source.snapshot());assertThrows(IllegalStateException::class.java) { a.requireCurrent() }
    }
    private fun denied(block:()->Unit) { assertThrows(DmV2TransportFailure::class.java) { block() } }
    @Test fun requestRequiresExactSocketIdentityAndOriginBeforeAndAfterItsReply() {
        val source=NativeIdentitySessions();val a=source.replace("A");val c=NativeDmConnection("A","https://qa.invalid",a)
        val admission=NativeDmRequestScope.begin(c,a,"A",a,"https://qa.invalid");admission.check(c,a)
        denied { NativeDmRequestScope.begin(c,a,"B") };denied { NativeDmRequestScope.begin(c,a,"A",expectedOrigin="https://other.invalid") }
        denied { admission.check(NativeDmConnection("A",c.origin,a),a) };denied { admission.check(null,a) }
        source.replace("B");val again=source.replace("A")
        denied { admission.check(c,again) };denied { NativeDmRequestScope.begin(c,again,"A") }
        val fresh=NativeDmConnection("A",c.origin,again)
        denied { NativeDmRequestScope.begin(fresh,again,"A",a) }
        NativeDmRequestScope.begin(fresh,again,"A",again,c.origin).check(fresh,again)
    }
    @Test fun connectionRevocationIsTerminalIndependentOfSameAccountIdentityAndObserverFaults() {
        val source=NativeIdentitySessions();val a=source.replace("A")
        val c=NativeDmConnection("A","https://qa.invalid",a);var calls=0
        val cancelled=c.onRevoked { fail("cancelled observer") };cancelled.close()
        c.onRevoked { throw IllegalArgumentException("private observer fault") }
        c.onRevoked { calls++ }
        val scope=NativeDmRequestScope.begin(c,a,"A",expectedConnection=c)
        c.revoke();c.revoke();assertEquals(1,calls);a.requireCurrent()
        denied { scope.check(c,a) };denied { NativeDmRequestScope.begin(c,a,"A") }
        c.onRevoked { calls++ };assertEquals(2,calls)
        val new=NativeDmConnection("A",c.origin,a)
        denied { NativeDmRequestScope.begin(new,a,"A",expectedConnection=c) }
        NativeDmRequestScope.begin(new,a,"A",expectedConnection=new).check(new,a)
    }
    @Test fun racingConnectionSubscriptionCannotMissRevocationAndCanBeRemovedOnce() {
        val pool=java.util.concurrent.Executors.newFixedThreadPool(2)
        try { repeat(200) {
            val source=NativeIdentitySessions();val a=source.replace("A")
            val c=NativeDmConnection("A","https://qa.invalid",a)
            val barrier=java.util.concurrent.CyclicBarrier(2)
            val calls=java.util.concurrent.atomic.AtomicInteger()
            val registration=pool.submit<java.io.Closeable> { barrier.await();c.onRevoked { calls.incrementAndGet() } }
            val revoke=pool.submit { barrier.await();c.revoke() }
            val subscription=registration.get(5,java.util.concurrent.TimeUnit.SECONDS)
            revoke.get(5,java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(1,calls.get());subscription.close();subscription.close();c.revoke()
            assertEquals(1,calls.get())
        } } finally { pool.shutdownNow() }
    }

}
