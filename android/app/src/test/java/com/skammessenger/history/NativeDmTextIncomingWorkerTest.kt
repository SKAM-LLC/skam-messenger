package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import com.skammessenger.history.NativeDmTextIncomingCoordinator.Committed
import com.skammessenger.history.NativeDmTextIncomingCoordinator.Failure
import com.skammessenger.history.NativeDmTextIncomingCoordinator.Problem
import com.skammessenger.history.NativeDmTextIncomingCoordinator.Result
import com.skammessenger.history.NativeDmTextIncomingCoordinator.Stage
import com.skammessenger.history.NativeDmTextIncomingCoordinator.Stop
import com.skammessenger.history.NativeDmTextIncomingWorker.State
import com.skammessenger.ratchet.DmChatRoute
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Wrapper scheduling only. DTO fixtures do not simulate native receive, ACK, keys or storage. */
class NativeDmTextIncomingWorkerTest {
    private class Pass(var body:()->Result={ Result(Stop.EMPTY) }):NativeDmIncomingWorkerPass {
        val calls=AtomicInteger();val closes=AtomicInteger()
        override fun pollOnce():Result { calls.incrementAndGet();return body() }
        override fun close() { closes.incrementAndGet() }
    }
    private class VirtualScheduler:NativeDmWorkScheduler {
        class Task(val at:Long,val action:()->Unit) { var cancelled=false;var ran=false;var closes=0 }
        val tasks=ArrayList<Task>();val closes=AtomicInteger()
        var now=0L;var failNext:Throwable?=null;var rejectedAction:(()->Unit)?=null
        val active get()=tasks.filter { !it.cancelled && !it.ran }
        override fun schedule(delayMs:Long,action:()->Unit):Closeable {
            failNext?.let { failNext=null;rejectedAction=action;throw it }
            check(delayMs in 0..60_000);check(active.isEmpty())
            val task=Task(now+delayMs,action);tasks.add(task)
            return Closeable { task.cancelled=true;task.closes++ }
        }
        override fun close() { closes.incrementAndGet() }
        fun runNext() { val task=active.single();now=task.at;task.ran=true;task.action() }
        fun advance(delta:Long) {
            val until=now+delta;var runs=0
            while(active.any { it.at<=until }) { check(++runs<=100);runNext() }
            now=until
        }
    }
    private class Rig(observer:(Result)->Unit={}):Closeable {
        val pass=Pass();val scheduler=VirtualScheduler();val observed=ArrayList<Result>()
        val worker=NativeDmTextIncomingWorker(pass,scheduler,onResult={ observed.add(it);observer(it) })
        override fun close()=worker.close()
        fun state(expected:State) { assertEquals(expected,worker.snapshot().state) }
        fun delay(expected:Long) { state(State.SCHEDULED);assertEquals(expected,scheduler.active.single().at-scheduler.now) }
    }
    private fun ackNetwork()=Result(Stop.RETRYABLE,pendingReads=1,ackAttempts=1,
        failure=Failure(Stage.ACK,42,Problem.NETWORK))
    private fun page()=Result(Stop.PAGE_COMPLETE,committed=listOf(Committed(42,
        DmChatRoute("B".repeat(42)+"A","A".repeat(43),"C".repeat(21)+"A",0,123,false),
        "d".repeat(64),false,true)),pendingReads=2,fetchCalls=1,receiveAttempts=1,ackAttempts=1,ackConfirmed=1)
    private fun internal(result:Result?) {
        assertEquals(Result(Stop.BLOCKED,failure=Failure(Stage.PENDING,null,Problem.INTERNAL)),result)
    }

    @Test fun pageCompletionResetsAckBackoffPublishesMetadataThenEmptyStopsPolling() {
        Rig().use { r ->
            val results=listOf(ackNetwork(),page(),Result(Stop.EMPTY,fetchCalls=1))
            var index=0;r.pass.body={ results[index++] };assertTrue(r.worker.wake())
            assertEquals(0,r.pass.calls.get());r.scheduler.runNext();r.delay(1000)
            assertEquals(1,r.worker.snapshot().networkFailures);assertSame(results[0],r.observed.single())
            assertEquals(Failure(Stage.ACK,42,Problem.NETWORK),r.observed.single().failure)
            assertEquals(0,r.observed.single().fetchCalls)
            r.scheduler.runNext();r.delay(100);assertEquals(0,r.worker.snapshot().networkFailures) // a page: the next at once (2026-11-20)
            assertSame(results[1],r.worker.snapshot().lastResult);assertSame(results[1],r.observed.last())
            assertEquals(results[1].committed,r.observed.last().committed)
            assertEquals("d".repeat(64),r.observed.last().committed.single().recordId)
            assertTrue(r.observed.last().committed.single().duplicateLogical)
            r.scheduler.advance(99);assertEquals(2,r.pass.calls.get());r.scheduler.advance(1)
            r.state(State.IDLE);assertSame(results[2],r.worker.snapshot().lastResult)
            r.scheduler.advance(120_000);assertEquals(3,r.pass.calls.get());assertEquals(results,r.observed)
        }
    }
    @Test fun pendingAckNetworkBackoffCapsAndRepeatedWakesCannotExpediteIt() {
        Rig().use { r ->
            r.pass.body={ ackNetwork() };r.worker.wake()
            listOf(1000L,2000L,4000L,8000L,16000L,32000L,60000L,60000L).forEachIndexed { index,delay ->
                r.scheduler.runNext();r.delay(delay)
                assertEquals(minOf(index+1,7),r.worker.snapshot().networkFailures)
                val deadline=r.scheduler.active.single().at;r.scheduler.advance(500)
                repeat(12) { assertTrue(r.worker.wake()) };assertFalse(r.worker.retry())
                assertEquals(deadline,r.scheduler.active.single().at);assertEquals(index+1,r.pass.calls.get())
                assertEquals(Failure(Stage.ACK,42,Problem.NETWORK),r.worker.snapshot().lastResult?.failure)
            }
        }
    }
    @Test fun busyRetainsFailuresButBudgetAndEmptyResetThem() {
        Rig().use { r ->
            val results=listOf(ackNetwork(),Result(Stop.BUSY),Result(Stop.BUDGET),ackNetwork(),Result(Stop.EMPTY))
            var index=0;r.pass.body={ results[index++] };r.worker.wake()
            listOf(1,1,0,1,0).forEachIndexed { i,failures ->
                r.scheduler.runNext();assertEquals(failures,r.worker.snapshot().networkFailures)
                assertSame(results[i],r.worker.snapshot().lastResult)
                // A network failure waits a second; a busy or a budget pass goes on after 100 ms (2026-11-20).
                if(i<4)r.delay(if(i==0 || i==3)1000 else 100) else { r.state(State.IDLE);assertTrue(r.scheduler.active.isEmpty()) }
            }
        }
    }
    @Test fun coalescedRunningWakesCauseOneDelayedPassAndStaleCallbacksDoNothing() {
        Rig().use { r ->
            r.state(State.IDLE);assertNull(r.worker.snapshot().lastResult);assertFalse(r.worker.retry())
            r.worker.wake();repeat(12) { assertTrue(r.worker.wake()) };val first=r.scheduler.active.single()
            assertEquals(1,r.scheduler.tasks.size);assertEquals(0,r.pass.calls.get())
            r.pass.body={ r.state(State.RUNNING);repeat(12) { assertTrue(r.worker.wake()) };Result(Stop.EMPTY) }
            r.scheduler.runNext();r.delay(100);first.action();assertEquals(1,r.pass.calls.get())
            r.pass.body={ Result(Stop.EMPTY) };r.scheduler.advance(100);r.state(State.IDLE)
            first.action();assertEquals(2,r.pass.calls.get());assertTrue(r.scheduler.active.isEmpty())
        }
    }
    @Test fun typedMalformedAuthorizationAndCapacityFailuresAndCancellationDoNotSpin() {
        val results=listOf(
            Result(Stop.BLOCKED,failure=Failure(Stage.PENDING,null,Problem.BATCH)),
            Result(Stop.BLOCKED,failure=Failure(Stage.FETCH,null,Problem.PROTOCOL)),
            Result(Stop.BLOCKED,failure=Failure(Stage.RECEIVE,42,Problem.CONTENT)),
            Result(Stop.BLOCKED,failure=Failure(Stage.ACK,42,Problem.AUTHORIZATION,VaultError.LOCKED)),
            Result(Stop.BLOCKED,failure=Failure(Stage.PENDING,null,Problem.CAPACITY,VaultError.FULL)),
            Result(Stop.CANCELLED))
        results.forEach { result -> Rig().use { r ->
            r.pass.body={ ackNetwork() };r.worker.wake();r.scheduler.runNext()
            r.pass.body={ result };r.scheduler.runNext();r.state(State.BLOCKED)
            assertEquals(1,r.worker.snapshot().networkFailures)
            assertSame(result,r.worker.snapshot().lastResult);assertSame(result,r.observed.last())
            assertFalse(r.worker.wake());r.scheduler.advance(600_000);assertEquals(2,r.pass.calls.get())
            assertTrue(r.scheduler.active.isEmpty());assertTrue(r.worker.retry());r.delay(0)
            assertEquals(0,r.worker.snapshot().networkFailures);assertFalse(r.worker.retry())
            r.pass.body={ Result(Stop.EMPTY) };r.scheduler.runNext();r.state(State.IDLE)
        } }
    }
    @Test fun passExceptionsAreSanitizedWhileFatalErrorsBlockAndPropagateUnchanged() {
        listOf(IllegalStateException("private pass detail"),LinkageError("private fatal pass detail")).forEach { fault ->
            Rig().use { r ->
                r.pass.body={ throw fault };r.worker.wake()
                val thrown=try { r.scheduler.runNext();null } catch(e:Error) { e }
                if(fault is Error)assertSame(fault,thrown) else assertNull(thrown)
                r.state(State.BLOCKED);internal(r.worker.snapshot().lastResult);internal(r.observed.single())
                assertTrue(r.scheduler.active.isEmpty());assertFalse(r.worker.wake())
                r.pass.body={ Result(Stop.EMPTY) };assertTrue(r.worker.retry());r.scheduler.runNext();r.state(State.IDLE)
            }
        }
    }
    @Test fun schedulerExceptionsAndErrorsFailStopForInitialAndPageContinuationTasks() {
        listOf(false,true).forEach { continuation ->
            listOf(IllegalStateException("private scheduler detail"),LinkageError("private fatal scheduler detail")).forEach { fault ->
                Rig().use { r ->
                    if(!continuation)r.scheduler.failNext=fault
                    r.pass.body={ r.scheduler.failNext=fault;page() }
                    val thrown=try { r.worker.wake();if(continuation)r.scheduler.runNext();null } catch(e:Error) { e }
                    if(fault is Error)assertSame(fault,thrown) else { assertNull(thrown);internal(r.observed.single()) }
                    r.state(State.BLOCKED);internal(r.worker.snapshot().lastResult);assertFalse(r.worker.wake())
                    assertTrue(r.scheduler.active.isEmpty());val calls=if(continuation)1 else 0
                    val stale=checkNotNull(r.scheduler.rejectedAction);stale();assertEquals(calls,r.pass.calls.get())
                    r.pass.body={ Result(Stop.EMPTY) };assertTrue(r.worker.retry());stale();r.delay(0)
                    assertEquals(calls,r.pass.calls.get());r.scheduler.runNext();r.state(State.IDLE)
                }
            }
        }
    }
    @Test fun observerExceptionRetainsPageMetadataAndCannotStrandTheContinuation() {
        Rig { throw IllegalArgumentException("private observer detail") }.use { r ->
            val page=page();r.pass.body={ page };r.worker.wake();r.scheduler.runNext()
            assertSame(page,r.worker.snapshot().lastResult);assertSame(page,r.observed.single());r.delay(100)
            r.pass.body={ Result(Stop.EMPTY) };r.scheduler.runNext();r.state(State.IDLE)
            assertEquals(2,r.observed.size);assertEquals(2,r.pass.calls.get());assertTrue(r.scheduler.active.isEmpty())
        }
    }
    @Test fun fatalObserverCancelsPageContinuationAndReentrantCloseRemainsTerminal() {
        listOf(false,true).forEach { closes ->
            val fatal=LinkageError("private fatal observer detail");var throwFatal=true;lateinit var r:Rig
            r=Rig { if(throwFatal) { if(closes)r.close();throw fatal } }
            r.use {
                val page=page();r.pass.body={ page };r.worker.wake()
                val thrown=try { r.scheduler.runNext();null } catch(e:Error) { e }
                assertSame(fatal,thrown);assertSame(page,r.observed.single());assertFalse(r.worker.wake())
                val stale=r.scheduler.tasks.last();assertTrue(stale.cancelled);assertEquals(1,stale.closes)
                stale.action();assertEquals(1,r.pass.calls.get());assertTrue(r.scheduler.active.isEmpty())
                if(closes) {
                    r.state(State.CLOSED);assertSame(page,r.worker.snapshot().lastResult);assertFalse(r.worker.retry())
                    r.close();assertEquals(1,r.pass.closes.get());assertEquals(1,r.scheduler.closes.get())
                } else {
                    r.state(State.BLOCKED);internal(r.worker.snapshot().lastResult);throwFatal=false
                    r.pass.body={ Result(Stop.EMPTY) };assertTrue(r.worker.retry());stale.action();r.delay(0)
                    assertEquals(1,r.pass.calls.get());r.scheduler.runNext();r.state(State.IDLE)
                }
            }
        }
    }
    @Test fun closeDuringAdmittedPassSuppressesLateCommittedMetadataAndDirtyContinuation() {
        val r=Rig();val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val pool=Executors.newSingleThreadExecutor()
        try {
            r.worker.wake();r.scheduler.runNext();val previous=r.worker.snapshot().lastResult
            r.pass.body={ entered.countDown();check(release.await(5,TimeUnit.SECONDS));page() }
            r.worker.wake();val running=pool.submit { r.scheduler.runNext() }
            assertTrue(entered.await(5,TimeUnit.SECONDS));r.state(State.RUNNING)
            repeat(12) { assertTrue(r.worker.wake()) };r.close();r.close();r.state(State.CLOSED)
            assertFalse(r.worker.wake());assertFalse(r.worker.retry());release.countDown();running.get(5,TimeUnit.SECONDS)
            assertSame(previous,r.worker.snapshot().lastResult);assertEquals(1,r.observed.size)
            assertEquals(2,r.pass.calls.get());assertTrue(r.scheduler.active.isEmpty())
            assertEquals(1,r.pass.closes.get());assertEquals(1,r.scheduler.closes.get())
        } finally { release.countDown();r.close();pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS)) }
    }
    @Test fun closeCancelsPendingPageTaskOnceAndStaleCallbackCannotPollOrPublish() {
        val r=Rig();val page=page();r.pass.body={ page };r.worker.wake();r.scheduler.runNext()
        val task=r.scheduler.active.single();r.close();r.close();r.state(State.CLOSED)
        assertTrue(task.cancelled);assertEquals(1,task.closes);task.action()
        assertFalse(r.worker.wake());assertFalse(r.worker.retry());assertSame(page,r.worker.snapshot().lastResult)
        assertEquals(1,r.pass.calls.get());assertEquals(1,r.observed.size);assertTrue(r.scheduler.active.isEmpty())
        assertEquals(1,r.pass.closes.get());assertEquals(1,r.scheduler.closes.get())
    }
    @Test fun defaultFactoryPollsOffCallerOnDaemonAndClosesPassExactlyOnce() {
        val caller=Thread.currentThread();val thread=AtomicReference<Thread>();val observed=CountDownLatch(1)
        val pass=Pass { thread.set(Thread.currentThread());Result(Stop.EMPTY) }
        val worker=NativeDmTextIncomingWorker.create(pass) { observed.countDown() }
        try {
            assertTrue(worker.wake());assertTrue(observed.await(5,TimeUnit.SECONDS))
            assertNotSame(caller,thread.get());assertTrue(thread.get().isDaemon)
            assertEquals(State.IDLE,worker.snapshot().state);assertEquals(1,pass.calls.get())
        } finally { worker.close();worker.close() }
        assertEquals(1,pass.closes.get());assertEquals(State.CLOSED,worker.snapshot().state)
    }
}
