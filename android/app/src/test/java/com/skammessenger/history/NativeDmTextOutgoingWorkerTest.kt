package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import com.skammessenger.history.NativeDmTextOutgoingCoordinator.Result
import com.skammessenger.history.NativeDmTextOutgoingCoordinator.Stop
import com.skammessenger.history.NativeDmTextOutgoingWorker.State
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Scheduling policy only: no Android calls, native admission, keys, storage or network. */
class NativeDmTextOutgoingWorkerTest {
    private class Pass(var body:()->Result={ Result(Stop.EMPTY) }):NativeDmOutgoingWorkerPass {
        val calls=AtomicInteger();val closes=AtomicInteger()
        override fun pollOnce():Result { calls.incrementAndGet();return body() }
        override fun close() { closes.incrementAndGet() }
    }
    private class VirtualScheduler:NativeDmWorkScheduler {
        class Task(val at:Long,val action:()->Unit) { var cancelled=false;var ran=false }
        val tasks=ArrayList<Task>();val closes=AtomicInteger()
        var now=0L;var rejectNext=false;var fatalNext:Error?=null;var rejectedAction:(()->Unit)?=null
        val active get()=tasks.filter { !it.cancelled && !it.ran }
        override fun schedule(delayMs:Long,action:()->Unit):Closeable {
            fatalNext?.let { fatalNext=null;rejectedAction=action;throw it }
            if(rejectNext) { rejectNext=false;throw IllegalStateException("private scheduler detail") }
            check(delayMs in 0..60_000);check(active.isEmpty())
            val task=Task(now+delayMs,action);tasks.add(task)
            return Closeable { task.cancelled=true }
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
        val worker=NativeDmTextOutgoingWorker(pass,scheduler,onResult={ observed.add(it);observer(it) })
        override fun close()=worker.close()
        fun state(expected:State) { assertEquals(expected,worker.snapshot().state) }
        fun delay(expected:Long) { state(State.SCHEDULED);assertEquals(expected,scheduler.active.single().at-scheduler.now) }
    }
    private fun internal(result:Result?) {
        assertEquals(Result(Stop.BLOCKED,failure=NativeDmTextOutgoingCoordinator.Failure(
            NativeDmTextOutgoingCoordinator.Stage.PENDING,null,NativeDmTextOutgoingCoordinator.Problem.INTERNAL)),result)
    }

    @Test fun wakeIsDeferredAndCoalescesScheduledAndRunningSignals() {
        Rig().use { r ->
            r.state(State.IDLE);assertNull(r.worker.snapshot().lastResult);assertFalse(r.worker.retry())
            assertTrue(r.worker.wake());repeat(20) { assertTrue(r.worker.wake()) }
            r.delay(0);assertEquals(0,r.pass.calls.get());assertEquals(1,r.scheduler.tasks.size)
            r.pass.body={
                r.state(State.RUNNING);assertTrue(r.scheduler.active.isEmpty())
                repeat(20) { assertTrue(r.worker.wake()) };Result(Stop.EMPTY)
            }
            r.scheduler.runNext();assertEquals(1,r.pass.calls.get());r.delay(1000)
            r.pass.body={ Result(Stop.EMPTY) }
            r.scheduler.advance(999);assertEquals(1,r.pass.calls.get())
            r.scheduler.advance(1);assertEquals(2,r.pass.calls.get());r.state(State.IDLE)
            assertTrue(r.scheduler.active.isEmpty());assertEquals(0,r.worker.snapshot().networkFailures)
        }
    }
    @Test fun aQueueThatOnlyWaitsRestsUntilItsTimeAndAWakeRunsItAtOnce() {
        Rig().use { r ->
            r.pass.body={ Result(Stop.WAITING,restMs=5000) };r.worker.wake()
            r.scheduler.runNext();r.delay(5000);assertEquals(0,r.worker.snapshot().networkFailures)
            // A new message ends the rest at once.
            assertTrue(r.worker.wake());r.delay(0)
            r.scheduler.runNext();assertEquals(2,r.pass.calls.get());r.delay(5000)
            // The rest stays within the continuation delay and a minute.
            r.pass.body={ Result(Stop.WAITING,restMs=0) };r.scheduler.runNext();r.delay(1000)
            r.pass.body={ Result(Stop.WAITING,restMs=600_000) };r.scheduler.runNext();r.delay(60_000)
            // A backoff after it keeps its deadline against a wake, as before.
            r.pass.body={ Result(Stop.RETRYABLE) };r.scheduler.runNext();r.delay(1000)
            val deadline=r.scheduler.active.single().at
            assertTrue(r.worker.wake());assertEquals(deadline,r.scheduler.active.single().at)
        }
    }
    @Test fun retryableBackoffCapsAndWakeCannotExpediteItsDeadline() {
        Rig().use { r ->
            r.pass.body={ Result(Stop.RETRYABLE) };r.worker.wake()
            listOf(1000L,2000L,4000L,8000L,16000L,32000L,60000L,60000L).forEachIndexed { index,delay ->
                r.scheduler.runNext();r.delay(delay)
                assertEquals(minOf(index+1,7),r.worker.snapshot().networkFailures)
                val deadline=r.scheduler.active.single().at
                r.scheduler.advance(500);repeat(10) { assertTrue(r.worker.wake()) }
                assertEquals(deadline,r.scheduler.active.single().at);assertFalse(r.worker.retry())
                assertEquals(index+1,r.pass.calls.get())
            }
        }
    }
    @Test fun busyKeepsFailureCountWhileBudgetAndEmptyResetIt() {
        Rig().use { r ->
            val results=listOf(Stop.RETRYABLE,Stop.BUSY,Stop.BUDGET,Stop.RETRYABLE,Stop.EMPTY).map { Result(it) }
            var index=0;r.pass.body={ results[index++] };r.worker.wake()
            listOf(1,1,0,1,0).forEachIndexed { i,failures ->
                r.scheduler.runNext();assertEquals(failures,r.worker.snapshot().networkFailures)
                assertSame(results[i],r.worker.snapshot().lastResult)
                if(i<4)r.delay(1000) else { r.state(State.IDLE);assertTrue(r.scheduler.active.isEmpty()) }
            }
            assertEquals(results,r.observed)
        }
    }
    @Test fun blockedAndCancelledRequireExplicitRetryAndResetBackoff() {
        listOf(Stop.BLOCKED,Stop.CANCELLED).forEach { stop -> Rig().use { r ->
            r.pass.body={ Result(Stop.RETRYABLE) };r.worker.wake();r.scheduler.runNext()
            r.pass.body={ Result(stop) };r.scheduler.runNext();r.state(State.BLOCKED)
            assertEquals(1,r.worker.snapshot().networkFailures);assertFalse(r.worker.wake())
            assertTrue(r.scheduler.active.isEmpty());assertEquals(2,r.pass.calls.get())
            assertTrue(r.worker.retry());r.delay(0);assertEquals(0,r.worker.snapshot().networkFailures)
            assertFalse(r.worker.retry());r.pass.body={ Result(Stop.EMPTY) }
            r.scheduler.runNext();r.state(State.IDLE);assertFalse(r.worker.retry())
        } }
    }
    @Test fun passExceptionProducesOnlyFixedInternalFailureAndCanBeRetried() {
        Rig().use { r ->
            r.pass.body={ throw IllegalArgumentException("private pass detail") }
            r.worker.wake();r.scheduler.runNext();r.state(State.BLOCKED)
            internal(r.worker.snapshot().lastResult);internal(r.observed.single())
            assertTrue(r.scheduler.active.isEmpty());assertFalse(r.worker.wake())
            r.pass.body={ Result(Stop.EMPTY) };assertTrue(r.worker.retry())
            r.scheduler.runNext();r.state(State.IDLE);assertEquals(2,r.pass.calls.get())
        }
    }
    @Test fun fatalPassErrorBlocksCleansUpAndPropagatesTheSameError() {
        Rig().use { r ->
            val fatal=AssertionError("fatal fixture");r.pass.body={ throw fatal };r.worker.wake()
            val thrown=try { r.scheduler.runNext();null } catch(e:AssertionError) { e }
            assertSame(fatal,thrown);r.state(State.BLOCKED);internal(r.worker.snapshot().lastResult)
            assertTrue(r.scheduler.active.isEmpty());assertFalse(r.worker.wake())
            r.pass.body={ Result(Stop.EMPTY) };assertTrue(r.worker.retry());r.scheduler.runNext()
            r.state(State.IDLE)
        }
    }
    @Test fun throwingObserverRetainsResultsAndCannotStrandTheNextPass() {
        Rig { throw IllegalStateException("private observer detail") }.use { r ->
            val budget=Result(Stop.BUDGET);val empty=Result(Stop.EMPTY)
            r.pass.body={ budget };r.worker.wake();r.scheduler.runNext()
            assertSame(budget,r.worker.snapshot().lastResult);r.delay(1000)
            r.pass.body={ empty };r.scheduler.runNext();r.state(State.IDLE)
            assertSame(empty,r.worker.snapshot().lastResult);assertEquals(listOf(budget,empty),r.observed)
            assertEquals(2,r.pass.calls.get());assertTrue(r.scheduler.active.isEmpty())
        }
    }
    @Test fun initialAndRescheduleExceptionsFailClosedWithoutRawDetails() {
        listOf(false,true).forEach { duringFinish -> Rig().use { r ->
            r.scheduler.rejectNext=!duringFinish
            r.pass.body={ r.scheduler.rejectNext=true;Result(Stop.BUDGET) }
            assertTrue(r.worker.wake());if(duringFinish)r.scheduler.runNext()
            r.state(State.BLOCKED);internal(r.worker.snapshot().lastResult);internal(r.observed.single())
            assertTrue(r.scheduler.active.isEmpty());assertFalse(r.worker.wake())
            assertEquals(if(duringFinish)1 else 0,r.pass.calls.get())
            r.pass.body={ Result(Stop.EMPTY) };assertTrue(r.worker.retry());r.delay(0)
            r.scheduler.runNext();r.state(State.IDLE)
        } }
    }
    @Test fun schedulerErrorsPropagateAndInvalidateInitialAndContinuationCallbacks() {
        listOf(false,true).forEach { duringFinish -> Rig().use { r ->
            val fatal=LinkageError("private fatal scheduler detail")
            if(!duringFinish)r.scheduler.fatalNext=fatal
            r.pass.body={ r.scheduler.fatalNext=fatal;Result(Stop.BUDGET) }
            val thrown=try { r.worker.wake();if(duringFinish)r.scheduler.runNext();null } catch(e:Error) { e }
            assertSame(fatal,thrown);r.state(State.BLOCKED);internal(r.worker.snapshot().lastResult)
            assertTrue(r.scheduler.active.isEmpty());assertFalse(r.worker.wake())
            val calls=if(duringFinish)1 else 0;assertEquals(calls,r.pass.calls.get())
            val stale=checkNotNull(r.scheduler.rejectedAction);stale();assertEquals(calls,r.pass.calls.get())
            r.pass.body={ Result(Stop.EMPTY) };assertTrue(r.worker.retry());stale()
            r.delay(0);assertEquals(calls,r.pass.calls.get());r.scheduler.runNext();r.state(State.IDLE)
        } }
    }
    @Test fun observerErrorCancelsAnArmedBudgetContinuationAndRethrowsUnchanged() {
        val fatal=LinkageError("private fatal observer detail");var throwFatal=true
        Rig { if(throwFatal)throw fatal }.use { r ->
            val budget=Result(Stop.BUDGET);r.pass.body={ budget };r.worker.wake()
            val thrown=try { r.scheduler.runNext();null } catch(e:Error) { e }
            assertSame(fatal,thrown);r.state(State.BLOCKED);internal(r.worker.snapshot().lastResult)
            assertSame(budget,r.observed.single());assertFalse(r.worker.wake())
            val stale=r.scheduler.tasks.last();assertTrue(stale.cancelled);assertTrue(r.scheduler.active.isEmpty())
            stale.action();assertEquals(1,r.pass.calls.get());r.state(State.BLOCKED)
            throwFatal=false;r.pass.body={ Result(Stop.EMPTY) };assertTrue(r.worker.retry());stale.action()
            r.delay(0);assertEquals(1,r.pass.calls.get());r.scheduler.runNext();r.state(State.IDLE)
        }
    }
    @Test fun observerCloseThenErrorCannotResurrectClosedWorkerOrRecloseResources() {
        val fatal=LinkageError("fatal after observer close");lateinit var r:Rig
        r=Rig { r.close();throw fatal }
        r.use {
            val budget=Result(Stop.BUDGET);r.pass.body={ budget };r.worker.wake()
            val thrown=try { r.scheduler.runNext();null } catch(e:Error) { e }
            assertSame(fatal,thrown);r.state(State.CLOSED);assertSame(budget,r.worker.snapshot().lastResult)
            assertFalse(r.worker.wake());assertFalse(r.worker.retry());r.close()
            val stale=r.scheduler.tasks.last();assertTrue(stale.cancelled);stale.action()
            assertEquals(1,r.pass.calls.get());assertEquals(1,r.pass.closes.get())
            assertEquals(1,r.scheduler.closes.get());assertSame(budget,r.observed.single())
            assertTrue(r.scheduler.active.isEmpty());r.state(State.CLOSED)
        }
    }
    @Test fun obsoleteAndDuplicateCallbacksCannotConsumeANewerGeneration() {
        Rig().use { r ->
            r.pass.body={ Result(Stop.BLOCKED) };r.worker.wake()
            val old=r.scheduler.active.single();r.scheduler.runNext()
            assertTrue(r.worker.retry());val current=r.scheduler.active.single()
            old.action();assertEquals(1,r.pass.calls.get());assertSame(current,r.scheduler.active.single())
            r.pass.body={ Result(Stop.BUDGET) };r.scheduler.runNext();r.delay(1000)
            current.action();assertEquals(2,r.pass.calls.get());r.delay(1000)
            r.pass.body={ Result(Stop.EMPTY) };r.scheduler.runNext();r.state(State.IDLE)
            current.action();assertEquals(3,r.pass.calls.get());assertTrue(r.scheduler.active.isEmpty())
        }
    }
    @Test fun closeCancelsTheFutureAndClosesBothOwnersExactlyOnce() {
        val r=Rig();r.worker.wake();val task=r.scheduler.active.single()
        r.close();r.close();r.state(State.CLOSED);assertTrue(task.cancelled)
        assertFalse(r.worker.wake());assertFalse(r.worker.retry());task.action()
        assertEquals(0,r.pass.calls.get());assertEquals(1,r.pass.closes.get())
        assertEquals(1,r.scheduler.closes.get());assertTrue(r.observed.isEmpty())
        assertNull(r.worker.snapshot().lastResult);assertTrue(r.scheduler.active.isEmpty())
    }
    @Test fun closeDuringAnAdmittedPassSuppressesLateProgressAndObserver() {
        val r=Rig();val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val pool=Executors.newSingleThreadExecutor()
        try {
            r.worker.wake();r.scheduler.runNext();val previous=r.worker.snapshot().lastResult
            r.pass.body={
                entered.countDown();check(release.await(5,TimeUnit.SECONDS))
                Result(Stop.BUDGET,progress=listOf(NativeDmTextOutgoingCoordinator.Progress("A".repeat(22),1,1,true)))
            }
            r.worker.wake();val running=pool.submit { r.scheduler.runNext() }
            assertTrue(entered.await(5,TimeUnit.SECONDS));r.state(State.RUNNING)
            repeat(20) { assertTrue(r.worker.wake()) };r.close();r.close();r.state(State.CLOSED)
            assertFalse(r.worker.wake());assertFalse(r.worker.retry())
            release.countDown();running.get(5,TimeUnit.SECONDS)
            assertSame(previous,r.worker.snapshot().lastResult);assertEquals(1,r.observed.size)
            assertEquals(2,r.pass.calls.get());assertEquals(1,r.pass.closes.get())
            assertEquals(1,r.scheduler.closes.get());assertTrue(r.scheduler.active.isEmpty())
        } finally { release.countDown();r.close();pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS)) }
    }
    @Test fun defaultExecutorRunsOffTheCallerOnADaemonAndClosesThePassOnce() {
        val caller=Thread.currentThread();val thread=AtomicReference<Thread>();val observed=CountDownLatch(1)
        val pass=Pass { thread.set(Thread.currentThread());Result(Stop.EMPTY) }
        val worker=NativeDmTextOutgoingWorker.create(pass) { observed.countDown() }
        try {
            assertTrue(worker.wake());assertTrue(observed.await(5,TimeUnit.SECONDS))
            assertNotSame(caller,thread.get());assertTrue(thread.get().isDaemon)
            assertEquals(State.IDLE,worker.snapshot().state);assertEquals(1,pass.calls.get())
        } finally { worker.close();worker.close() }
        assertEquals(1,pass.closes.get());assertEquals(State.CLOSED,worker.snapshot().state)
    }

    private fun capacity(stage:NativeDmTextOutgoingCoordinator.Stage=NativeDmTextOutgoingCoordinator.Stage.SUBMIT,
                         code:VaultError?=VaultError.FULL)=Result(Stop.BLOCKED,
        failure=NativeDmTextOutgoingCoordinator.Failure(stage,null,NativeDmTextOutgoingCoordinator.Problem.CAPACITY,code))

    @Test fun capacityWaitAutoResumesWithoutExplicitRetryAndDoesNotCountNetworkFailures() {
        Rig().use { r ->
            val full=capacity();r.pass.body={ full };r.worker.wake()
            listOf(1000L,2000L,4000L,8000L,16000L,32000L,60000L,60000L).forEachIndexed { index,delay ->
                r.scheduler.runNext();r.delay(delay)
                assertSame(full,r.worker.snapshot().lastResult);assertEquals(0,r.worker.snapshot().networkFailures)
                val due=r.scheduler.active.single().at
                r.scheduler.advance(100);repeat(10) { assertTrue(r.worker.wake()) }
                assertEquals(due,r.scheduler.active.single().at);assertFalse(r.worker.retry())
                assertEquals(index+1,r.pass.calls.get())
            }
            // Capacity becomes available on a later native pass. Neither an explicit retry nor
            // an observer/push is required, and the old delayed callback cannot expedite the run.
            r.pass.body={ Result(Stop.EMPTY) };r.scheduler.runNext();r.state(State.IDLE)
            assertEquals(9,r.pass.calls.get());assertEquals(0,r.worker.snapshot().networkFailures)
            assertTrue(r.scheduler.active.isEmpty())
        }
    }
    @Test fun capacityRetryRequiresExactSubmitFullAndNeverResumesAuthorizationOrOtherFatalErrors() {
        val failures=listOf(capacity(NativeDmTextOutgoingCoordinator.Stage.PENDING),capacity(code=null),
            capacity(code=VaultError.CORRUPT),capacity().copy(stop=Stop.CANCELLED))+
            NativeDmTextOutgoingCoordinator.Problem.values().filter { it!=NativeDmTextOutgoingCoordinator.Problem.CAPACITY }.map {
                Result(Stop.BLOCKED,failure=NativeDmTextOutgoingCoordinator.Failure(
                    NativeDmTextOutgoingCoordinator.Stage.SUBMIT,null,it,VaultError.FULL))
            }
        for(full in failures)Rig().use { r ->
            r.pass.body={ full };r.worker.wake();r.scheduler.runNext();r.state(State.BLOCKED)
            assertSame(full,r.worker.snapshot().lastResult);assertTrue(r.scheduler.active.isEmpty())
            assertFalse(r.worker.wake());assertEquals(1,r.pass.calls.get())
        }
    }
    @Test fun capacityAndNetworkStreaksAreSeparateAndBusyPreservesBoth() {
        Rig().use { r ->
            val results=listOf(Result(Stop.RETRYABLE),capacity(),Result(Stop.BUSY),capacity(),
                Result(Stop.RETRYABLE),capacity(),Result(Stop.EMPTY))
            val network=listOf(1,1,1,1,2,2,0);val delays=listOf(1000L,1000L,1000L,2000L,2000L,1000L)
            var cursor=0;r.pass.body={ results[cursor++] };r.worker.wake()
            results.forEachIndexed { index,result ->
                r.scheduler.runNext();assertSame(result,r.worker.snapshot().lastResult)
                assertEquals(network[index],r.worker.snapshot().networkFailures)
                if(index<delays.size)r.delay(delays[index]) else r.state(State.IDLE)
            }
            assertTrue(r.scheduler.active.isEmpty())
        }
    }
    @Test fun closeCancelsCapacityWaitAndStaleCallbackCannotResurrectIt() {
        Rig().use { r ->
            r.pass.body={ capacity() };r.worker.wake();r.scheduler.runNext();r.delay(1000)
            val stale=r.scheduler.active.single();val notices=r.observed.size
            r.close();stale.action();r.state(State.CLOSED)
            assertEquals(1,r.pass.calls.get());assertEquals(notices,r.observed.size)
            assertTrue(r.scheduler.active.isEmpty());assertFalse(r.worker.wake());assertFalse(r.worker.retry())
            assertEquals(1,r.pass.closes.get());assertEquals(1,r.scheduler.closes.get())
        }
    }
}
