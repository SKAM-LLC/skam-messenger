package com.skammessenger

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import com.skammessenger.history.VaultError
import com.skammessenger.history.VaultException

/** Queue custody only. No fake Slot, source retirement or authentication proof. */
class OrdinaryIdentityStoreWorkTest {
    private class Marker:RuntimeException("original Store fault")

    @Test fun interruptDoesNotReturnWhileActualStoreWorkIsHeld()=heldWork(null)
    @Test fun interruptedWaitStillThrowsTheExactActualStoreFault()=heldWork(Marker())

    private fun heldWork(original:Throwable?) {
        val started=CountDownLatch(1);val release=CountDownLatch(1)
        val callerStarted=CountDownLatch(1);val returned=CountDownLatch(1)
        val actualFinally=AtomicBoolean(false);val abandoned=AtomicBoolean(false)
        val outcome=AtomicReference<Throwable?>();val interruptRestored=AtomicBoolean(false)
        val queue=Executors.newSingleThreadExecutor()
        val task=FutureTask {
            started.countDown()
            try {
                check(release.await(5,TimeUnit.SECONDS))
                if(original!=null)throw original
                "actual return"
            } finally {actualFinally.set(true)}
        }
        val caller=Thread {
            callerStarted.countDown()
            try {awaitOrdinaryIdentityStoreWork(task,abandoned);outcome.set(AssertionError("unexpected success"))}
            catch(error:Throwable) {outcome.set(error)}
            finally {interruptRestored.set(Thread.currentThread().isInterrupted);returned.countDown()}
        }
        try {
            queue.execute(task)
            assertTrue(started.await(5,TimeUnit.SECONDS))
            caller.start();assertTrue(callerStarted.await(5,TimeUnit.SECONDS));caller.interrupt()
            assertFalse("interrupt must not orphan the held original task",returned.await(100,TimeUnit.MILLISECONDS))
            assertFalse(actualFinally.get())
            release.countDown()
            assertTrue(returned.await(5,TimeUnit.SECONDS))
            assertTrue(actualFinally.get());assertTrue(abandoned.get());assertTrue(interruptRestored.get())
            if(original!=null)assertSame(original,outcome.get())
            else assertEquals(VaultError.LOCKED,(outcome.get() as VaultException).code)
        } finally {
            release.countDown();caller.join(5_000);queue.shutdown();queue.awaitTermination(5,TimeUnit.SECONDS)
        }
    }
}
