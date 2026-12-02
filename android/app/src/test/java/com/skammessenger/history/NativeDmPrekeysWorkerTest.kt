package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import com.skammessenger.history.NativeDmPrekeysPass.Problem
import com.skammessenger.history.NativeDmPrekeysPass.Result
import com.skammessenger.history.NativeDmPrekeysPass.Stop
import com.skammessenger.history.NativeDmPrekeysWorker.State
import com.skammessenger.ratchet.DmV2Refusal
import com.skammessenger.ratchet.DmV2TransportFailure
import com.skammessenger.ratchet.EnrollmentException
import com.skammessenger.ratchet.PrekeyCounters
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Actual pass/worker policy over a borrowed port; no enrollment, native keys, disk or HTTP. */
class NativeDmPrekeysWorkerTest {
    private class Port(var body:()->PrekeyCounters={ PrekeyCounters(0,0,null) }):NativeDmPrekeysPort,Closeable {
        val calls=AtomicInteger();val closes=AtomicInteger()
        override fun checkKeys():PrekeyCounters { calls.incrementAndGet();return body() }
        override fun close() { closes.incrementAndGet() }
    }
    private class VirtualScheduler:NativeDmWorkScheduler {
        class Task(val at:Long,val action:()->Unit) { var ran=false;var cancelled=false;var closes=0 }
        val tasks=ArrayList<Task>();val closes=AtomicInteger()
        var now=0L;var failNext:Throwable?=null;var rejectedAction:(()->Unit)?=null
        val active get()=tasks.filter { !it.ran && !it.cancelled }
        override fun schedule(delayMs:Long,action:()->Unit):Closeable {
            failNext?.let { failNext=null;rejectedAction=action;throw it }
            check(delayMs in 0..60_000 && active.isEmpty())
            val task=Task(now+delayMs,action);tasks.add(task)
            return Closeable { task.cancelled=true;task.closes++ }
        }
        override fun close() { closes.incrementAndGet() }
        fun runNext() { val task=active.single();now=task.at;task.ran=true;task.action() }
        fun advance(delta:Long) {
            val until=now+delta;var runs=0
            while(active.any { it.at<=until }) { check(++runs<=100);runNext() };now=until
        }
    }
    private class Rig:Closeable {
        val port=Port();val pass=NativeDmPrekeysPass(port);val scheduler=VirtualScheduler();val observed=ArrayList<Result>()
        val worker=NativeDmPrekeysWorker(pass,scheduler,onResult={ observed.add(it) })
        override fun close()=worker.close()
        fun state(expected:State) { assertEquals(expected,worker.snapshot().state) }
        fun delay(expected:Long) { state(State.SCHEDULED);assertEquals(expected,scheduler.active.single().at-scheduler.now) }
    }
    private fun internal(result:Result?) { assertEquals(Result(Stop.BLOCKED,problem=Problem.INTERNAL),result) }

    @Test fun oneCheckPublishesOnlyCountersAndFallbackPresenceAtValidBoundaries() {
        val cases=listOf(PrekeyCounters(0,0,null),PrekeyCounters(100,9007199254740991L,"A".repeat(32)),
            PrekeyCounters(1,1,"not_to_publish_key_123"))+listOf("+","/","_","-","a0+/_-Z9").map { PrekeyCounters(50,0,it) }
        cases.forEach { counters ->
            val port=Port { counters };val pass=NativeDmPrekeysPass(port)
            assertEquals(Result(Stop.READY,counters.oneTimeKeys,counters.consumedRetained,counters.fallbackKeyId!=null),pass.pollOnce())
            assertEquals(1,port.calls.get());pass.close();pass.close();assertEquals(Result(Stop.CANCELLED),pass.pollOnce())
            assertEquals(1,port.calls.get());assertEquals(0,port.closes.get())
        }
        val port=Port { PrekeyCounters(1,2,"not_to_publish_key_123") }
        NativeDmPrekeysPass(port).use { assertFalse(it.pollOnce().toString().contains("not_to_publish_key_123")) }
    }
    @Test fun malformedCountersAndKeyIdsBlockWithoutPublishingInvalidMetadata() {
        val bad=listOf(PrekeyCounters(-1,0,null),PrekeyCounters(101,0,null),PrekeyCounters(Long.MAX_VALUE,0,null),
            PrekeyCounters(0,-1,null),PrekeyCounters(0,9007199254740992L,null),PrekeyCounters(0,Long.MAX_VALUE,null))+
            listOf("","A".repeat(33),"a=","a b","a.b","a\n","\uFEFFa","é").map { PrekeyCounters(0,0,it) }
        bad.forEach { counters ->
            val port=Port { counters };NativeDmPrekeysPass(port).use { pass ->
                assertEquals(Result(Stop.BLOCKED,problem=Problem.PROTOCOL),pass.pollOnce());assertEquals(1,port.calls.get())
                port.body={ PrekeyCounters(0,0,null) };assertEquals(Result(Stop.READY,0,0,false),pass.pollOnce())
                assertEquals(2,port.calls.get())
            }
        }
    }
    @Test fun failuresMapToSanitizedTypedProblemsWithoutCounterOrExceptionPublication() {
        val detail="private exception detail"
        val cases=listOf(
            DmV2TransportFailure(detail) to Result(Stop.RETRYABLE,problem=Problem.NETWORK),
            DmV2Refusal(detail) to Result(Stop.BLOCKED,problem=Problem.REFUSED),
            EnrollmentException("revoked",detail) to Result(Stop.BLOCKED,problem=Problem.ENROLLMENT),
            IllegalStateException(detail) to Result(Stop.BLOCKED,problem=Problem.ENROLLMENT),
            IllegalArgumentException(detail) to Result(Stop.BLOCKED,problem=Problem.INTERNAL),
            Exception(detail) to Result(Stop.BLOCKED,problem=Problem.INTERNAL))
        cases.forEach { (failure,expected) ->
            val port=Port { throw failure };NativeDmPrekeysPass(port).use { pass ->
                val result=pass.pollOnce();assertEquals(expected,result);assertFalse(result.toString().contains(detail))
                assertEquals(1,port.calls.get())
            }
        }
    }
    @Test fun vaultExceptionsPrecedeIllegalStateAndPreserveEveryTypedVaultCode() {
        VaultError.values().forEach { code ->
            val port=Port { throw VaultException(code) };NativeDmPrekeysPass(port).use { pass ->
                val result=pass.pollOnce();assertEquals(Result(Stop.BLOCKED,problem=Problem.STORAGE,vaultError=code),result)
                assertFalse(result.toString().contains("Native history:"));assertEquals(1,port.calls.get())
            }
        }
    }
    @Test fun concurrentPassIsBusyAndCloseSuppressesLateCountersOrNetworkFailure() {
        val pool=Executors.newSingleThreadExecutor()
        try { listOf(false,true).forEach { throwsAfterClose ->
            val entered=CountDownLatch(1);val release=CountDownLatch(1)
            val port=Port { entered.countDown();check(release.await(5,TimeUnit.SECONDS))
                if(throwsAfterClose)throw DmV2TransportFailure("late private failure") else PrekeyCounters(100,1,"late_key") }
            val pass=NativeDmPrekeysPass(port)
            try {
                val running=pool.submit<Result> { pass.pollOnce() };assertTrue(entered.await(5,TimeUnit.SECONDS))
                assertEquals(Result(Stop.BUSY),pass.pollOnce());assertEquals(1,port.calls.get());pass.close();pass.close()
                assertEquals(Result(Stop.CANCELLED),pass.pollOnce());release.countDown()
                assertEquals(Result(Stop.CANCELLED),running.get(5,TimeUnit.SECONDS));assertEquals(1,port.calls.get())
                assertEquals(0,port.closes.get())
            } finally { release.countDown();pass.close() }
        } } finally { pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS)) }
    }
    @Test fun fatalPassErrorPropagatesUnchangedAndReleasesBusyAdmission() {
        val fatal=LinkageError("private fatal pass detail");val port=Port { throw fatal }
        NativeDmPrekeysPass(port).use { pass ->
            val thrown=try { pass.pollOnce();null } catch(error:Error) { error };assertSame(fatal,thrown)
            port.body={ PrekeyCounters(0,0,null) };assertEquals(Result(Stop.READY,0,0,false),pass.pollOnce())
            assertEquals(2,port.calls.get())
        }
    }
    @Test fun workerCoalescesRunningWakesThenReadyIdlesWithoutPeriodicChecks() {
        Rig().use { r ->
            r.state(State.IDLE);assertNull(r.worker.snapshot().lastResult);assertFalse(r.worker.retry())
            assertTrue(r.worker.wake());repeat(12) { assertTrue(r.worker.wake()) };val old=r.scheduler.active.single()
            r.delay(0);assertEquals(0,r.port.calls.get());assertEquals(1,r.scheduler.tasks.size)
            r.port.body={ r.state(State.RUNNING);repeat(12) { assertTrue(r.worker.wake()) };PrekeyCounters(100,0,"key_id") }
            r.scheduler.runNext();r.delay(1000);assertEquals(Result(Stop.READY,100,0,true),r.worker.snapshot().lastResult)
            old.action();assertEquals(1,r.port.calls.get());r.port.body={ PrekeyCounters(0,0,null) }
            r.scheduler.advance(999);assertEquals(1,r.port.calls.get());r.scheduler.advance(1);r.state(State.IDLE)
            r.scheduler.advance(600_000);old.action();assertEquals(2,r.port.calls.get());assertTrue(r.scheduler.active.isEmpty())
            assertEquals(Result(Stop.READY,0,0,false),r.worker.snapshot().lastResult)
        }
    }
    @Test fun networkBackoffCapsAndWakesCannotExpediteItWhileReadyResetsFailures() {
        Rig().use { r ->
            r.port.body={ throw DmV2TransportFailure("private network detail") };r.worker.wake()
            listOf(1000L,2000L,4000L,8000L,16000L,32000L,60000L,60000L).forEachIndexed { index,delay ->
                r.scheduler.runNext();r.delay(delay);assertEquals(minOf(index+1,7),r.worker.snapshot().networkFailures)
                assertEquals(Result(Stop.RETRYABLE,problem=Problem.NETWORK),r.worker.snapshot().lastResult)
                val due=r.scheduler.active.single().at;r.scheduler.advance(500);repeat(12) { assertTrue(r.worker.wake()) }
                assertEquals(due,r.scheduler.active.single().at);assertFalse(r.worker.retry());assertEquals(index+1,r.port.calls.get())
            }
            r.port.body={ PrekeyCounters(0,0,null) };r.scheduler.runNext();r.state(State.IDLE)
            assertEquals(0,r.worker.snapshot().networkFailures);assertEquals(9,r.port.calls.get());assertTrue(r.scheduler.active.isEmpty())
        }
    }
    @Test fun busyWorkerRetainsNetworkFailuresAndDoesNotIssueAnotherCheck() {
        val r=Rig();val entered=CountDownLatch(1);val release=CountDownLatch(1);val pool=Executors.newSingleThreadExecutor()
        try {
            r.port.body={ throw DmV2TransportFailure("private network detail") };r.worker.wake();r.scheduler.runNext()
            r.port.body={ entered.countDown();check(release.await(5,TimeUnit.SECONDS));PrekeyCounters(0,0,null) }
            val checking=pool.submit<Result> { r.pass.pollOnce() };assertTrue(entered.await(5,TimeUnit.SECONDS))
            r.scheduler.runNext();r.delay(1000);assertEquals(Result(Stop.BUSY),r.worker.snapshot().lastResult)
            assertEquals(1,r.worker.snapshot().networkFailures);assertEquals(2,r.port.calls.get())
            release.countDown();assertEquals(Result(Stop.READY,0,0,false),checking.get(5,TimeUnit.SECONDS))
            r.port.body={ PrekeyCounters(0,0,null) };r.scheduler.runNext();r.state(State.IDLE)
            assertEquals(0,r.worker.snapshot().networkFailures);assertEquals(3,r.port.calls.get())
        } finally { release.countDown();r.close();pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS)) }
    }
    @Test fun blockedNeedsExplicitRetryAndRetryCannotReopenACancelledPass() {
        listOf(false,true).forEach { cancelled -> Rig().use { r ->
            if(cancelled)r.pass.close() else r.port.body={ throw DmV2Refusal("private refusal") }
            r.worker.wake();r.scheduler.runNext();r.state(State.BLOCKED)
            assertEquals(if(cancelled)Result(Stop.CANCELLED) else Result(Stop.BLOCKED,problem=Problem.REFUSED),r.worker.snapshot().lastResult)
            assertFalse(r.worker.wake());r.scheduler.advance(600_000);assertTrue(r.scheduler.active.isEmpty())
            assertEquals(if(cancelled)0 else 1,r.port.calls.get());r.port.body={ PrekeyCounters(0,0,null) }
            assertTrue(r.worker.retry());r.delay(0);assertFalse(r.worker.retry());r.scheduler.runNext()
            r.state(if(cancelled)State.BLOCKED else State.IDLE);assertEquals(if(cancelled)0 else 2,r.port.calls.get())
        } }
    }
    @Test fun closeDuringWorkerCheckSuppressesObserverAndCountersWithoutClosingBorrowedPort() {
        val r=Rig();val entered=CountDownLatch(1);val release=CountDownLatch(1);val pool=Executors.newSingleThreadExecutor()
        try {
            r.worker.wake();r.scheduler.runNext();val previous=r.worker.snapshot().lastResult
            r.port.body={ entered.countDown();check(release.await(5,TimeUnit.SECONDS));PrekeyCounters(100,1,"late_key") }
            r.worker.wake();val running=pool.submit { r.scheduler.runNext() };assertTrue(entered.await(5,TimeUnit.SECONDS))
            r.state(State.RUNNING);assertTrue(r.worker.wake());r.close();r.close();r.state(State.CLOSED)
            assertFalse(r.worker.wake());assertFalse(r.worker.retry());release.countDown();running.get(5,TimeUnit.SECONDS)
            assertSame(previous,r.worker.snapshot().lastResult);assertEquals(1,r.observed.size);assertEquals(2,r.port.calls.get())
            assertEquals(Result(Stop.CANCELLED),r.pass.pollOnce());assertEquals(1,r.scheduler.closes.get())
            assertEquals(0,r.port.closes.get());assertTrue(r.scheduler.active.isEmpty())
        } finally { release.countDown();r.close();pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS)) }
    }
    @Test fun fatalPassAndSchedulerFaultsLeaveWorkerBlockedWithFixedInternalResult() {
        Rig().use { r ->
            val fatal=LinkageError("private fatal pass detail");r.port.body={ throw fatal };r.worker.wake()
            val thrown=try { r.scheduler.runNext();null } catch(error:Error) { error };assertSame(fatal,thrown)
            r.state(State.BLOCKED);internal(r.worker.snapshot().lastResult);internal(r.observed.single())
            assertTrue(r.scheduler.active.isEmpty());r.port.body={ PrekeyCounters(0,0,null) }
            assertTrue(r.worker.retry());r.scheduler.runNext();r.state(State.IDLE)
        }
        listOf(false,true).forEach { continuation ->
            listOf(IllegalStateException("private scheduler detail"),LinkageError("private fatal scheduler detail")).forEach { fault ->
                Rig().use { r ->
                    if(!continuation)r.scheduler.failNext=fault
                    r.port.body={ r.scheduler.failNext=fault;throw DmV2TransportFailure("private network detail") }
                    val thrown=try { r.worker.wake();if(continuation)r.scheduler.runNext();null } catch(error:Error) { error }
                    if(fault is Error)assertSame(fault,thrown) else assertNull(thrown)
                    r.state(State.BLOCKED);internal(r.worker.snapshot().lastResult);assertFalse(r.worker.wake())
                    val stale=checkNotNull(r.scheduler.rejectedAction);val calls=if(continuation)1 else 0
                    assertTrue(r.scheduler.active.isEmpty());r.port.body={ PrekeyCounters(0,0,null) };assertTrue(r.worker.retry());stale()
                    r.delay(0);assertEquals(calls,r.port.calls.get());r.scheduler.runNext();r.state(State.IDLE)
                }
            }
        }
    }
    @Test fun factoryRunsOffCallerOnDaemonPublishesNoKeyIdAndBorrowsPort() {
        val caller=Thread.currentThread();val checked=AtomicReference<Thread>();val observed=AtomicReference<Result>()
        val done=CountDownLatch(1);val port=Port { checked.set(Thread.currentThread());PrekeyCounters(100,1,"private_key_id") }
        val worker=NativeDmPrekeysWorker.create(port) { observed.set(it);done.countDown() }
        try {
            assertTrue(worker.wake());assertTrue(done.await(5,TimeUnit.SECONDS));assertNotSame(caller,checked.get());assertTrue(checked.get().isDaemon)
            assertEquals(Result(Stop.READY,100,1,true),observed.get());assertFalse(observed.get().toString().contains("private_key_id"))
            assertEquals(State.IDLE,worker.snapshot().state);assertEquals(1,port.calls.get())
        } finally { worker.close();worker.close() }
        assertEquals(0,port.closes.get());assertFalse(worker.wake());assertFalse(worker.retry())
    }
}
