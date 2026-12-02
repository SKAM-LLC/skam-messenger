package com.skammessenger

import org.junit.Assert.*
import org.junit.Test
import java.io.Closeable
import java.util.ArrayDeque
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Pure pump policy; no Net/Crypto/runtime admission or executor ownership is simulated. */
class NativeDmHintPumpTest {
    private class VirtualExecutor {
        private val queue=ArrayDeque<()->Unit>()
        val submissions=AtomicInteger();var maxQueued=0
        @Volatile var reject:Throwable?=null
        @Volatile var lastAttempt:(()->Unit)?=null
        val queued get()=synchronized(queue) { queue.size }
        fun submit(action:()->Unit)=synchronized(queue) {
            submissions.incrementAndGet();lastAttempt=action
            reject?.let { reject=null;throw it }
            queue.addLast(action);maxQueued=maxOf(maxQueued,queue.size)
        }
        fun take():()->Unit=synchronized(queue) { queue.removeFirst() }
        fun runNext() { take()() }
    }
    private class Rig(alive:()->Boolean={ true },hint:(NativeDmHint)->Unit={},detach:()->Unit={}):Closeable {
        val executor=VirtualExecutor();val received=Collections.synchronizedList(ArrayList<NativeDmHint>())
        val detached=AtomicInteger()
        val pump=NativeDmHintPump(alive,executor::submit,{ received.add(it);hint(it) },{ detached.incrementAndGet();detach() })
        override fun close()=pump.close()
    }
    private fun thrown(action:()->Unit):Throwable?=try { action();null } catch(failure:Throwable) { failure }

    @Test fun bitsCoalesceAndOldCompletedTaskCannotConsumeANewerTurn() {
        Rig().use { r ->
            repeat(1000) { NativeDmHint.values().forEach { assertTrue(r.pump.offer(it)) } }
            assertEquals(1,r.executor.queued);assertEquals(1,r.executor.submissions.get());assertTrue(r.received.isEmpty())
            val old=r.executor.take();old();assertEquals(NativeDmHint.values().toList(),r.received)
            assertEquals(0,r.executor.queued);assertEquals(1,r.executor.maxQueued)
            assertTrue(r.pump.offer(NativeDmHint.INCOMING));old();assertEquals(NativeDmHint.values().size,r.received.size)
            r.executor.runNext();assertEquals(NativeDmHint.values().size+1,r.received.size);assertEquals(0,r.detached.get())
        }
    }
    @Test fun heldCallbackBoundsPendingBitsAndConcurrentCloseNeverWaitsForIt() {
        val pool=Executors.newFixedThreadPool(3)
        try { listOf(false,true).forEach { closeHeld ->
            val entered=CountDownLatch(1);val release=CountDownLatch(1);val go=CountDownLatch(1);val first=AtomicBoolean(true)
            val r=Rig(hint={ if(first.compareAndSet(true,false)) { entered.countDown();check(release.await(5,TimeUnit.SECONDS)) } })
            try {
                r.pump.offer(NativeDmHint.INCOMING);val running=pool.submit { r.executor.runNext() }
                assertTrue(entered.await(5,TimeUnit.SECONDS))
                val offers=pool.submit { check(go.await(5,TimeUnit.SECONDS));repeat(1000) { NativeDmHint.values().forEach { r.pump.offer(it) } } }
                val closing=if(closeHeld)pool.submit { check(go.await(5,TimeUnit.SECONDS));r.close() } else null
                go.countDown();closing?.get(5,TimeUnit.SECONDS);offers.get(5,TimeUnit.SECONDS)
                assertEquals(1,r.received.size);assertEquals(0,r.detached.get())
                assertEquals(0,r.executor.queued);assertEquals(1,r.executor.submissions.get())
                release.countDown();running.get(5,TimeUnit.SECONDS)
                if(closeHeld) {
                    assertEquals(1,r.received.size);assertEquals(1,r.detached.get());assertFalse(r.pump.offer(NativeDmHint.STORAGE_ACK))
                } else {
                    assertEquals(NativeDmHint.values().size,r.received.size);assertEquals(1,r.executor.queued);r.executor.runNext()
                    assertEquals(NativeDmHint.values().toList()+NativeDmHint.INCOMING,r.received)
                    r.close();assertEquals(1,r.executor.queued);r.executor.runNext();assertEquals(1,r.detached.get())
                }
                assertEquals(1,r.executor.maxQueued)
            } finally { release.countDown();go.countDown();r.close() }
        } } finally { pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS)) }
    }
    @Test fun closeBeforeQueuedRunDropsHintsAndDetachesExactlyOnceAsynchronously() {
        val checks=AtomicInteger();val r=Rig(alive={ checks.incrementAndGet();true })
        r.pump.offer(NativeDmHint.INCOMING);val task=r.executor.take();r.close();r.close()
        assertTrue(r.received.isEmpty());assertEquals(0,r.detached.get());assertEquals(1,r.executor.submissions.get())
        task();task();r.close();assertFalse(r.pump.offer(NativeDmHint.PREKEYS_LOW))
        assertTrue(r.received.isEmpty());assertEquals(1,r.detached.get());assertEquals(1,checks.get())
        assertEquals(0,r.executor.queued)
    }
    @Test fun deadAtOfferTerminatesEvenIfAliveLaterReturnsTrue() {
        val live=AtomicBoolean(false);val checks=AtomicInteger()
        val r=Rig(alive={ checks.incrementAndGet();live.get() })
        assertFalse(r.pump.offer(NativeDmHint.INCOMING));assertEquals(1,r.executor.queued);assertEquals(0,r.detached.get())
        live.set(true);assertFalse(r.pump.offer(NativeDmHint.STORAGE_ACK));assertEquals(1,checks.get())
        r.executor.runNext();r.close();assertTrue(r.received.isEmpty());assertEquals(1,r.detached.get())
        assertEquals(1,r.executor.submissions.get())
    }
    @Test fun aliveIsCheckedBeforeEveryHintAndFalseDropsRemainingBits() {
        val live=AtomicBoolean(true);val r=Rig(alive=live::get,hint={ live.set(false) })
        NativeDmHint.values().forEach { assertTrue(r.pump.offer(it)) };r.executor.runNext()
        assertEquals(listOf(NativeDmHint.INCOMING),r.received);assertEquals(1,r.detached.get())
        live.set(true);assertFalse(r.pump.offer(NativeDmHint.INCOMING));r.close();assertEquals(0,r.executor.queued)
    }
    @Test fun closeDuringHeldAliveCheckRevokesBeforeHintAdmissionWithoutHoldingMonitor() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val checks=AtomicInteger()
        val pool=Executors.newFixedThreadPool(2)
        val r=Rig(alive={ if(checks.incrementAndGet()==2) { entered.countDown();check(release.await(5,TimeUnit.SECONDS)) };true })
        try {
            r.pump.offer(NativeDmHint.INCOMING);val running=pool.submit { r.executor.runNext() }
            assertTrue(entered.await(5,TimeUnit.SECONDS));pool.submit { r.close() }.get(5,TimeUnit.SECONDS)
            assertEquals(0,r.detached.get());release.countDown();running.get(5,TimeUnit.SECONDS)
            assertTrue(r.received.isEmpty());assertEquals(1,r.detached.get());assertFalse(r.pump.offer(NativeDmHint.INCOMING))
            assertEquals(1,r.executor.submissions.get())
        } finally { release.countDown();r.close();pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS)) }
    }
    @Test fun reentrantOfferAndCloseAndCrossThreadDetachCallsCannotDeadlock() {
        val pool=Executors.newSingleThreadExecutor();val closing=AtomicBoolean(false);lateinit var r:Rig
        r=Rig(hint={ hint ->
            if(hint==NativeDmHint.INCOMING) {
                repeat(2) { assertTrue(r.pump.offer(NativeDmHint.STORAGE_ACK));assertTrue(r.pump.offer(NativeDmHint.PREKEYS_LOW)) }
            } else {
                closing.set(true);r.close();closing.set(false);assertFalse(r.pump.offer(NativeDmHint.INCOMING))
            }
        },detach={
            assertFalse(closing.get())
            pool.submit { r.close();assertFalse(r.pump.offer(NativeDmHint.INCOMING)) }.get(5,TimeUnit.SECONDS)
        })
        try {
            r.pump.offer(NativeDmHint.INCOMING);r.executor.runNext()
            assertEquals(listOf(NativeDmHint.INCOMING,NativeDmHint.STORAGE_ACK),r.received)
            assertEquals(1,r.detached.get());assertEquals(1,r.executor.submissions.get());assertEquals(0,r.executor.queued)
        } finally { r.close();pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS)) }
    }
    @Test fun hintExceptionsAndErrorsFailStopAndRetainPrimaryFailureIfDetachAlsoThrows() {
        listOf(IllegalStateException("private hint detail"),LinkageError("private fatal hint detail")).forEach { fault ->
            val cleanup=IllegalArgumentException("private detach detail")
            val r=Rig(hint={ throw fault },detach={ throw cleanup })
            NativeDmHint.values().forEach { r.pump.offer(it) }
            assertSame(fault,thrown { r.executor.runNext() });assertArrayEquals(arrayOf<Throwable>(cleanup),fault.suppressed)
            assertEquals(1,r.received.size);assertEquals(1,r.detached.get());assertFalse(r.pump.offer(NativeDmHint.INCOMING))
            r.close();assertEquals(0,r.executor.queued);assertEquals(1,r.executor.submissions.get())
        }
    }
    @Test fun aliveExceptionsAndErrorsFailStopAtOfferAndAtDeliveryWithoutRetrying() {
        listOf(false,true).forEach { atDelivery ->
            listOf(IllegalStateException("private alive detail"),LinkageError("private fatal alive detail")).forEach { fault ->
                var fails=!atDelivery;val r=Rig(alive={ if(fails)throw fault else true })
                val result=if(atDelivery) {
                    assertTrue(r.pump.offer(NativeDmHint.INCOMING));fails=true;thrown { r.executor.runNext() }
                } else thrown { r.pump.offer(NativeDmHint.INCOMING) }
                assertSame(fault,result);assertFalse(r.pump.offer(NativeDmHint.STORAGE_ACK))
                if(!atDelivery) { assertEquals(0,r.detached.get());r.executor.runNext() }
                assertTrue(r.received.isEmpty());assertEquals(1,r.detached.get());r.close()
                assertEquals(0,r.executor.queued);assertEquals(1,r.executor.submissions.get())
            }
        }
    }
    @Test fun executorRejectionIsTerminalPropagatesAndNeverFallsBackToInlineDetach() {
        listOf(false,true).forEach { whileClosing ->
            listOf(IllegalStateException("private executor detail"),LinkageError("private fatal executor detail")).forEach { fault ->
                val r=Rig();r.executor.reject=fault
                val result=thrown { if(whileClosing)r.close() else r.pump.offer(NativeDmHint.INCOMING) }
                assertSame(fault,result);assertFalse(r.pump.offer(NativeDmHint.INCOMING));r.close();r.close()
                // Submission failure requires owner cleanup; even ambiguously queued work is stale.
                checkNotNull(r.executor.lastAttempt)();assertTrue(r.received.isEmpty());assertEquals(0,r.detached.get())
                assertEquals(0,r.executor.queued);assertEquals(1,r.executor.submissions.get())
            }
        }
    }
    @Test fun failedDetachedCallbackStaysTerminalAndIsNeverScheduledAgain() {
        listOf(IllegalStateException("private detach detail"),LinkageError("private fatal detach detail")).forEach { fault ->
            val r=Rig(detach={ throw fault });r.close();assertEquals(0,r.detached.get())
            val action=r.executor.take();assertSame(fault,thrown { action() })
            r.close();action();assertFalse(r.pump.offer(NativeDmHint.INCOMING))
            assertEquals(1,r.detached.get());assertTrue(r.received.isEmpty());assertEquals(0,r.executor.queued)
            assertEquals(1,r.executor.submissions.get())
        }
    }
    @Test fun oldPumpCannotReviveOrStealReplacementHintsAcrossAliveAba() {
        val executor=VirtualExecutor();val live=AtomicBoolean(true);val received=ArrayList<String>()
        val oldDetached=AtomicInteger();val newDetached=AtomicInteger()
        val old=NativeDmHintPump(live::get,executor::submit,{ received.add("old:$it") },{ oldDetached.incrementAndGet() })
        old.offer(NativeDmHint.INCOMING);val stale=executor.take();live.set(false);stale()
        assertTrue(received.isEmpty());assertEquals(1,oldDetached.get());live.set(true)
        val replacement=NativeDmHintPump(live::get,executor::submit,{ received.add("new:$it") },{ newDetached.incrementAndGet() })
        assertFalse(old.offer(NativeDmHint.INCOMING));replacement.offer(NativeDmHint.STORAGE_ACK);stale()
        assertTrue(received.isEmpty());executor.runNext();assertEquals(listOf("new:STORAGE_ACK"),received)
        old.close();stale();assertEquals(1,oldDetached.get());assertEquals(0,newDetached.get())
        replacement.close();executor.runNext();assertEquals(1,newDetached.get())
    }
    @Test fun continuousHintsYieldAfterOneDeliveryPerKindSoAnotherOwnerCanDetach() {
        val kinds=NativeDmHint.values().size
        val executor=VirtualExecutor();val hints=AtomicInteger();val firstDetached=AtomicInteger();val otherDetached=AtomicInteger()
        lateinit var first:NativeDmHintPump
        first=NativeDmHintPump({ true },executor::submit,
            { hints.incrementAndGet();assertTrue(first.offer(NativeDmHint.INCOMING)) },{ firstDetached.incrementAndGet() })
        val other=NativeDmHintPump({ true },executor::submit,{ fail("closed owner admitted hint") },{ otherDetached.incrementAndGet() })
        first.offer(NativeDmHint.INCOMING);other.close();val stale=executor.take();stale()
        assertEquals(kinds,hints.get());assertEquals(2,executor.queued);assertEquals(0,otherDetached.get())
        executor.runNext();assertEquals(1,otherDetached.get());assertEquals(kinds,hints.get())
        first.close();executor.runNext();stale();assertEquals(1,firstDetached.get())
        assertEquals(kinds,hints.get());assertEquals(0,executor.queued);assertFalse(first.offer(NativeDmHint.INCOMING))
    }
    @Test fun realExecutorDeliversOffCallerAndRemainsExternallyOwnedAfterClose() {
        val caller=Thread.currentThread();val hintThread=AtomicReference<Thread>();val detachThread=AtomicReference<Thread>()
        val hinted=CountDownLatch(1);val detached=CountDownLatch(1)
        val executor=Executors.newSingleThreadExecutor { task -> Thread(task,"hint-pump-test").also { it.isDaemon=true } }
        val pump=NativeDmHintPump({ true },{ action -> executor.execute { action() } },
            { hintThread.set(Thread.currentThread());hinted.countDown() },{ detachThread.set(Thread.currentThread());detached.countDown() })
        try {
            assertTrue(pump.offer(NativeDmHint.INCOMING));assertTrue(hinted.await(5,TimeUnit.SECONDS))
            pump.close();assertTrue(detached.await(5,TimeUnit.SECONDS));assertFalse(pump.offer(NativeDmHint.STORAGE_ACK))
            assertNotSame(caller,hintThread.get());assertNotSame(caller,detachThread.get())
            assertEquals(42,executor.submit<Int> { 42 }.get(5,TimeUnit.SECONDS).toInt())
        } finally { pump.close();executor.shutdownNow();assertTrue(executor.awaitTermination(5,TimeUnit.SECONDS)) }
    }
}
