package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import com.skammessenger.history.NativeDmDeliveryPass.Failure
import com.skammessenger.history.NativeDmDeliveryPass.Problem
import com.skammessenger.history.NativeDmDeliveryPass.Result
import com.skammessenger.history.NativeDmDeliveryPass.Stage
import com.skammessenger.history.NativeDmDeliveryPass.Stop
import com.skammessenger.history.NativeDmDeliveryWorker.State
import com.skammessenger.ratchet.*
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Actual pass/loop policy over a borrowed port. Boolean results test the adapter contract only;
 * they do not simulate signature verification, admission, native storage or receiver persistence.
 */
class NativeDmDeliveryWorkerTest {
    private fun id(n:Int)=Base64.getUrlEncoder().withoutPadding().encodeToString(ByteBuffer.allocate(16).putInt(n).array())
    private fun entries(n:Int)=List(n) { DmDeliveryEntry(it.toLong()+1,id(it)) }
    private class Port:NativeDmDeliveryPort,Closeable {
        var pendingBody:()->List<DmDeliveryEntry> = { emptyList() }
        var targetsBody:(String)->List<Int> = { listOf(0) }
        var recoverBody:(String,Int)->Boolean={ _,_->false }
        val pendingCalls=AtomicInteger();val targetCalls=AtomicInteger();val recoveryCalls=AtomicInteger();val closes=AtomicInteger()
        val requests=ArrayList<Pair<String,Int>>()
        override fun pending():List<DmDeliveryEntry> { pendingCalls.incrementAndGet();return pendingBody() }
        override fun targets(logicalId:String):List<Int> { targetCalls.incrementAndGet();return targetsBody(logicalId) }
        override fun recover(logicalId:String,index:Int):Boolean {
            recoveryCalls.incrementAndGet();requests.add(logicalId to index);return recoverBody(logicalId,index)
        }
        override fun close() { closes.incrementAndGet() }
    }
    private class Scheduler:NativeDmWorkScheduler {
        class Task(val at:Long,val action:()->Unit) { var ran=false;var cancelled=false }
        var now=0L;var failure:Throwable?=null;var rejected:(()->Unit)?=null
        val tasks=ArrayList<Task>();val closes=AtomicInteger()
        val active get()=tasks.filter { !it.ran && !it.cancelled }
        override fun schedule(delayMs:Long,action:()->Unit):Closeable {
            failure?.let { failure=null;rejected=action;throw it }
            check(delayMs in 0..60000 && active.isEmpty())
            val t=Task(now+delayMs,action);tasks.add(t);return Closeable { t.cancelled=true }
        }
        override fun close() { closes.incrementAndGet() }
        fun runNext() { val t=active.single();now=t.at;t.ran=true;t.action() }
    }
    private inner class Rig:Closeable {
        val port=Port();val scheduler=Scheduler();val results=ArrayList<Result>()
        val pass=NativeDmDeliveryPass(port) { scheduler.now }
        val worker=NativeDmDeliveryWorker(pass,scheduler,onResult={ results.add(it) })
        init { port.pendingBody={ entries(2) } }
        fun delay(ms:Long) { assertEquals(State.SCHEDULED,worker.snapshot().state);assertEquals(ms,scheduler.active.single().at-scheduler.now) }
        override fun close()=worker.close()
    }
    private fun internal(result:Result?) {
        assertEquals(Result(Stop.BLOCKED,failure=Failure(Stage.PENDING,Problem.INTERNAL)),result)
    }

    @Test fun unknownAndVerifiedReturnOnlyCountsAndNeverRemoveDurableWork() {
        val p=Port();val pending=entries(1);var now=0L;p.pendingBody={ pending }
        NativeDmDeliveryPass(p) { now }.use { pass ->
            assertEquals(Result(Stop.WAIT,1,1,1,1,0),pass.pollOnce())
            assertEquals(pending,p.pending());now=2000;p.recoverBody={ _,_->true }
            val got=pass.pollOnce();assertEquals(Result(Stop.WAIT,1,1,1,1,1),got)
            assertEquals(pending,p.pending());assertFalse(got.toString().contains(id(0)))
            assertEquals(2,p.recoveryCalls.get());p.pendingBody={ emptyList() }
            assertEquals(Result(Stop.EMPTY,1),pass.pollOnce())
        }
        assertEquals(0,p.closes.get())
    }

    @Test fun rotationVisitsBeyond16UnknownEntriesWithoutDroppingThemOrStarvingNewWork() {
        val p=Port();val pending=entries(40);val visited=ArrayList<String>();var now=0L
        p.pendingBody={ pending };p.targetsBody={ visited.add(it);if(it==id(39))listOf(62) else emptyList() }
        NativeDmDeliveryPass(p) { now }.use { pass ->
            assertEquals(Result(Stop.WAIT,1,16,16),pass.pollOnce());now+=2000
            assertEquals(Result(Stop.WAIT,1,16,16),pass.pollOnce());now+=2000
            assertEquals(Result(Stop.WAIT,1,8,8,1),pass.pollOnce())
            assertEquals(pending.map { it.logicalId },visited);assertEquals(listOf(id(39) to 62),p.requests)
            p.targetsBody={ emptyList() };now+=2000
            assertEquals(16,pass.pollOnce().visited);assertEquals(pending,p.pending())
        }
    }

    @Test fun all63TargetsOfTwoMessagesGetTurnsDespiteEveryEarlierNullProof() {
        val p=Port();var now=0L;p.pendingBody={ entries(2) };p.targetsBody={ (0..62).toList() }
        NativeDmDeliveryPass(p) { now }.use { pass ->
            repeat(126) {
                val got=pass.pollOnce();assertEquals(1,got.recoverAttempts);assertEquals(0,got.recovered);now+=2000
            }
            assertEquals((0..62).flatMap { listOf(id(0) to it,id(1) to it) },p.requests)
            assertEquals(126,p.requests.toSet().size)
            p.pendingBody={ entries(512) };p.targetsBody={ listOf(0) }
            repeat(512) { assertEquals(1,pass.pollOnce().recoverAttempts);now+=2000 }
            assertEquals(512,p.requests.takeLast(512).map { it.first }.toSet().size)
        }
    }

    @Test fun capturedRoundFenceRetriesOldTargetsWhileLaterCompletedWorkKeepsArriving() {
        val p=Port();val old=DmDeliveryEntry(1,id(1));val pending=arrayListOf(old);var now=0L
        val oldTargets=ArrayList<Int>();var completed=0
        p.pendingBody={ pending.toList() };p.targetsBody={ if(it==old.logicalId)listOf(0,1) else listOf(0) }
        p.recoverBody={ logical,index ->
            if(logical==old.logicalId) { oldTargets.add(index);false }
            else { completed++;pending.removeAll { it.logicalId==logical };true }
        }
        NativeDmDeliveryPass(p) { now }.use { pass ->
            assertEquals(1,pass.pollOnce().recoverAttempts)
            repeat(128) { offset ->
                val n=offset+2;pending.add(DmDeliveryEntry(n.toLong(),id(n)));now+=2000
                val got=pass.pollOnce()
                assertEquals(1,got.recoverAttempts);assertTrue(got.visited<=16)
                assertEquals(if(p.requests.last().first==old.logicalId)0 else 1,got.recovered)
            }
            assertTrue("later completions must not postpone the old round indefinitely",oldTargets.size>1)
            assertEquals(setOf(0,1),oldTargets.toSet())
            assertEquals(List(oldTargets.size) { it%2 },oldTargets)
            assertTrue(completed>0);assertTrue(pending.contains(old))
        }
    }

    @Test fun roundFenceSurvivesRemovedTailGapsEmptyTargetsAndAnEmptyNamespace() {
        val p=Port();val old=DmDeliveryEntry(1,id(1));val empty=DmDeliveryEntry(100,id(100))
        val tail=DmDeliveryEntry(1000,id(1000));val later=DmDeliveryEntry(2000,id(2000))
        val pending=arrayListOf(old,empty,tail);var now=0L
        p.pendingBody={ pending.toList() }
        p.targetsBody={ if(it==empty.logicalId || it==tail.logicalId)emptyList() else listOf(0) }
        p.recoverBody={ logical,_ ->
            if(logical==old.logicalId)false else { pending.removeAll { it.logicalId==logical };true }
        }
        NativeDmDeliveryPass(p) { now }.use { pass ->
            assertEquals(1,pass.pollOnce().recoverAttempts) // Captures the round's upper sequence 1000.
            pending.remove(tail);pending.add(later);now+=2000
            assertEquals(Result(Stop.WAIT,1,1,1),pass.pollOnce()) // No query of the appended 2000 yet.
            assertEquals(listOf(old.logicalId to 0),p.requests)
            now+=2000;assertEquals(Result(Stop.WAIT,1,1,1,1),pass.pollOnce()) // Wrap to the unresolved head.
            now+=2000;assertEquals(Result(Stop.WAIT,1,2,2,1,1),pass.pollOnce())
            assertEquals(listOf(old.logicalId to 0,old.logicalId to 0,later.logicalId to 0),p.requests)
            assertEquals(listOf(old,empty),pending)
            pending.clear();assertEquals(Result(Stop.EMPTY,1),pass.pollOnce())
            pending.add(DmDeliveryEntry(10000,id(10000)));now+=2000
            assertEquals(Result(Stop.WAIT,1,1,1,1,1),pass.pollOnce());assertTrue(pending.isEmpty())
        }
    }

    @Test fun networkAttemptAdvancesBothCursorsAndCannotRetryTheSameHeadImmediately() {
        val p=Port();var now=0L;p.pendingBody={ entries(2) };p.targetsBody={ listOf(0,1) }
        p.recoverBody={ _,_->throw DmV2TransportFailure("private network detail") }
        NativeDmDeliveryPass(p) { now }.use { pass ->
            val got=pass.pollOnce();assertEquals(Stop.RETRYABLE,got.stop);assertEquals(1,got.recoverAttempts)
            assertEquals(Failure(Stage.RECOVER,Problem.NETWORK),got.failure)
            p.recoverBody={ _,_->false };assertEquals(0,pass.pollOnce().recoverAttempts)
            now+=2000;pass.pollOnce();now+=2000;pass.pollOnce()
            assertEquals(listOf(id(0) to 0,id(1) to 0,id(0) to 1),p.requests)
        }
    }

    @Test fun malformedPendingAndTargetSnapshotsBlockBeforeRecovery() {
        val valid=entries(2)
        val badPending=listOf(entries(513),valid.reversed(),listOf(valid[0],valid[1].copy(sequence=1)),
            listOf(valid[0],valid[1].copy(logicalId=id(0))),listOf(DmDeliveryEntry(0,id(0))),
            listOf(DmDeliveryEntry(9007199254740992L,id(0))),listOf(DmDeliveryEntry(1,"A".repeat(21)+"B")))
        for(rows in badPending) {
            val p=Port();p.pendingBody={ rows }
            NativeDmDeliveryPass(p) { 0L }.use { pass ->
                assertEquals(Failure(Stage.PENDING,Problem.PROTOCOL),pass.pollOnce().failure)
                assertEquals(0,p.targetCalls.get());assertEquals(0,p.recoveryCalls.get())
            }
        }
        for(targets in listOf(listOf(-1),listOf(63),listOf(0,0),listOf(1,0),(0..63).toList())) {
            val p=Port();p.pendingBody={ valid };p.targetsBody={ targets }
            NativeDmDeliveryPass(p) { 0L }.use { pass ->
                val got=pass.pollOnce();assertEquals(Stop.BLOCKED,got.stop)
                assertEquals(Failure(Stage.TARGETS,Problem.PROTOCOL),got.failure);assertEquals(0,p.recoveryCalls.get())
            }
        }
        val huge=object:AbstractList<DmDeliveryEntry>() {
            override val size=513
            override fun get(index:Int):DmDeliveryEntry=throw AssertionError("oversized snapshot traversed")
        }
        val p=Port();p.pendingBody={ huge }
        NativeDmDeliveryPass(p) { 0L }.use { assertEquals(Problem.PROTOCOL,it.pollOnce().failure!!.problem) }
    }

    @Test fun snapshotsAreDefensivelyCopiedBeforePortReentrancyOrValidation() {
        val p=Port();val source=entries(2).toMutableList();p.pendingBody={ source }
        p.targetsBody={ if(it==id(0)) { source.clear();emptyList() } else listOf(2) }
        NativeDmDeliveryPass(p) { 0L }.use { pass ->
            assertEquals(1,pass.pollOnce().recoverAttempts);assertEquals(listOf(id(1) to 2),p.requests)
        }
        var reads=0
        val targets=object:AbstractList<Int>() {
            override val size=1
            override fun get(index:Int):Int { reads++;return if(reads==1)62 else -1 }
        }
        p.pendingBody={ entries(1) };p.targetsBody={ targets };p.requests.clear()
        NativeDmDeliveryPass(p) { 0L }.use { assertEquals(1,it.pollOnce().recoverAttempts) }
        assertEquals(1,reads);assertEquals(listOf(id(0) to 62),p.requests)
    }

    @Test fun hintBurstsAndEmptyToNonemptyTransitionsCannotBypassTwoSecondCooldown() {
        val p=Port();var now=0L;p.pendingBody={ entries(1) }
        NativeDmDeliveryPass(p) { now }.use { pass ->
            assertEquals(1,pass.pollOnce().recoverAttempts)
            repeat(100) { assertEquals(0,pass.pollOnce().recoverAttempts) }
            p.pendingBody={ emptyList() };assertEquals(Stop.EMPTY,pass.pollOnce().stop)
            p.pendingBody={ entries(1) };now=1999;assertEquals(0,pass.pollOnce().recoverAttempts)
            now=2000;assertEquals(1,pass.pollOnce().recoverAttempts);assertEquals(2,p.recoveryCalls.get())
        }
    }

    @Test fun negativeBackwardsAndLargeMonotonicValuesReanchorWithoutOverflowOrAHotLoop() {
        val p=Port();var now=10000L;p.pendingBody={ entries(1) }
        NativeDmDeliveryPass(p) { now }.use { pass ->
            pass.pollOnce();now=9000;assertEquals(0,pass.pollOnce().recoverAttempts)
            now=10999;assertEquals(0,pass.pollOnce().recoverAttempts);now=11000;assertEquals(1,pass.pollOnce().recoverAttempts)
            now=-1;assertEquals(Failure(Stage.CLOCK,Problem.CLOCK),pass.pollOnce().failure)
            now=0;assertEquals(0,pass.pollOnce().recoverAttempts)
            now=1999;assertEquals(0,pass.pollOnce().recoverAttempts);now=2000;assertEquals(1,pass.pollOnce().recoverAttempts)
        }
        now=Long.MAX_VALUE-2000
        NativeDmDeliveryPass(p) { now }.use { pass ->
            pass.pollOnce();now=Long.MAX_VALUE-1;assertEquals(0,pass.pollOnce().recoverAttempts)
            now=Long.MAX_VALUE;assertEquals(1,pass.pollOnce().recoverAttempts)
            now=0;assertEquals(0,pass.pollOnce().recoverAttempts);now=2000;assertEquals(1,pass.pollOnce().recoverAttempts)
        }
    }

    @Test fun typedStageFailuresNeverPublishIdsCodesOrExceptionText() {
        val errors=listOf<Pair<Exception,Problem>>(DmV2TransportFailure("SECRET") to Problem.NETWORK,
            DmV2Refusal("SECRET") to Problem.REFUSED,DeviceIdentityException("SECRET") to Problem.IDENTITY,
            DmProtocolException("SECRET") to Problem.PROTOCOL,EnrollmentException("SECRET","SECRET") to Problem.ENROLLMENT,
            DmV2BundleException("SECRET") to Problem.BUNDLE,IllegalStateException("SECRET") to Problem.INTERNAL,
            IllegalArgumentException("SECRET") to Problem.INTERNAL)+VaultError.values().map { VaultException(it) to Problem.STORAGE }
        for(stage in listOf(Stage.PENDING,Stage.TARGETS,Stage.RECOVER))for((error,problem) in errors) {
            val p=Port();p.pendingBody={ if(stage==Stage.PENDING)throw error else entries(1) }
            p.targetsBody={ if(stage==Stage.TARGETS)throw error else listOf(0) }
            p.recoverBody={ _,_->throw error }
            NativeDmDeliveryPass(p) { 0L }.use { pass ->
                val got=pass.pollOnce();assertEquals(if(problem==Problem.NETWORK)Stop.RETRYABLE else Stop.BLOCKED,got.stop)
                assertEquals(Failure(stage,problem,(error as? VaultException)?.code),got.failure)
                assertFalse(got.toString().contains("SECRET"));assertFalse(got.toString().contains(id(0)))
                assertEquals(if(stage==Stage.RECOVER)1 else 0,got.recoverAttempts)
            }
        }
    }

    @Test fun workerUsesTwoSecondContinuationAndCappedNetworkBackoffWithoutWakeExpediting() {
        Rig().use { r ->
            r.port.recoverBody={ _,_->throw DmV2TransportFailure("SECRET") };assertTrue(r.worker.wake())
            for((i,delay) in listOf(2000L,2000L,4000L,8000L,16000L,32000L,60000L,60000L).withIndex()) {
                r.scheduler.runNext();r.delay(delay)
                assertEquals((i+1).coerceAtMost(7),r.worker.snapshot().networkFailures)
                val armed=r.scheduler.active.single();repeat(100) { assertTrue(r.worker.wake()) }
                assertSame(armed,r.scheduler.active.single());assertFalse(r.worker.retry())
                assertEquals(i+1,r.port.recoveryCalls.get())
            }
            r.port.recoverBody={ _,_->false };r.scheduler.runNext();r.delay(2000)
            assertEquals(0,r.worker.snapshot().networkFailures);r.port.pendingBody={ emptyList() }
            r.scheduler.runNext();assertEquals(State.IDLE,r.worker.snapshot().state)
        }
    }

    @Test fun explicitRetryAndClockRecoveryNeverUndoCooldownOrConfirmedUnknownDistinction() {
        Rig().use { r ->
            r.port.recoverBody={ _,_->throw DmV2Refusal("SECRET") };r.worker.wake();r.scheduler.runNext()
            assertEquals(State.BLOCKED,r.worker.snapshot().state);assertFalse(r.worker.wake());assertEquals(1,r.port.recoveryCalls.get())
            r.port.recoverBody={ _,_->false };assertTrue(r.worker.retry());r.delay(0)
            r.scheduler.runNext();r.delay(2000);assertEquals(1,r.port.recoveryCalls.get())
            r.scheduler.runNext();assertEquals(listOf(id(0) to 0,id(1) to 0),r.port.requests)
        }
        Rig().use { r ->
            r.scheduler.now=-1;r.worker.wake();r.scheduler.runNext();assertEquals(State.BLOCKED,r.worker.snapshot().state)
            assertEquals(Problem.CLOCK,r.worker.snapshot().lastResult!!.failure!!.problem)
            r.scheduler.now=0;assertTrue(r.worker.retry());r.scheduler.runNext();r.delay(2000)
            assertEquals(0,r.port.recoveryCalls.get());r.scheduler.runNext();assertEquals(1,r.port.recoveryCalls.get())
        }
    }

    @Test fun terminalProtocolRequiresExplicitRetryAndCancelledFutureNeverReadsThePort() {
        val r=Rig()
        try {
            r.port.pendingBody={ entries(2).reversed() };r.worker.wake();val stale=r.scheduler.active.single()
            r.scheduler.runNext();assertEquals(State.BLOCKED,r.worker.snapshot().state);assertTrue(r.scheduler.active.isEmpty())
            assertFalse(r.worker.wake());r.port.pendingBody={ emptyList() };assertTrue(r.worker.retry())
            stale.action();assertEquals(1,r.port.pendingCalls.get());r.scheduler.runNext()
            assertEquals(State.IDLE,r.worker.snapshot().state);r.worker.wake();val future=r.scheduler.active.single()
            r.close();r.close();future.action();assertTrue(future.cancelled)
            assertEquals(State.CLOSED,r.worker.snapshot().state);assertFalse(r.worker.wake());assertFalse(r.worker.retry())
            assertEquals(2,r.port.pendingCalls.get());assertEquals(1,r.scheduler.closes.get());assertEquals(0,r.port.closes.get())
        } finally { r.close() }
    }

    @Test fun singleflightAndCloseSuppressAnAdmittedLateRecoveryWithoutClosingBorrowedPort() {
        val r=Rig();val entered=CountDownLatch(1);val release=CountDownLatch(1);val finished=AtomicInteger()
        val pool=Executors.newSingleThreadExecutor()
        try {
            r.port.recoverBody={ _,_->entered.countDown();check(release.await(5,TimeUnit.SECONDS));finished.incrementAndGet();true }
            r.worker.wake();val running=pool.submit { r.scheduler.runNext() }
            assertTrue(entered.await(5,TimeUnit.SECONDS));assertEquals(State.RUNNING,r.worker.snapshot().state)
            assertEquals(Result(Stop.BUSY),r.pass.pollOnce());assertEquals(1,r.port.pendingCalls.get())
            repeat(50) { assertTrue(r.worker.wake()) };r.close();assertEquals(State.CLOSED,r.worker.snapshot().state)
            release.countDown();running.get(5,TimeUnit.SECONDS)
            assertEquals(1,finished.get());assertTrue(r.results.isEmpty());assertNull(r.worker.snapshot().lastResult)
            assertEquals(Result(Stop.CANCELLED),r.pass.pollOnce());assertEquals(0,r.port.closes.get())
            assertTrue(r.scheduler.active.isEmpty())
        } finally { release.countDown();r.close();pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS)) }
    }

    @Test fun schedulerAndPassFatalErrorsFailStopWithStaleActionsAndSanitizedResults() {
        Rig().use { r ->
            r.scheduler.failure=IllegalStateException("SECRET");assertTrue(r.worker.wake())
            assertEquals(State.BLOCKED,r.worker.snapshot().state);internal(r.worker.snapshot().lastResult)
            val stale=checkNotNull(r.scheduler.rejected);stale();assertEquals(0,r.port.pendingCalls.get())
            assertTrue(r.worker.retry());stale();assertEquals(0,r.port.pendingCalls.get());r.scheduler.runNext();r.delay(2000)
        }
        Rig().use { r ->
            val fatal=LinkageError("SECRET");r.port.recoverBody={ _,_->throw fatal };r.worker.wake()
            val caught=try { r.scheduler.runNext();null } catch(e:Error) { e }
            assertSame(fatal,caught);assertEquals(State.BLOCKED,r.worker.snapshot().state)
            internal(r.worker.snapshot().lastResult);assertTrue(r.scheduler.active.isEmpty())
            r.port.recoverBody={ _,_->false };r.worker.retry();r.scheduler.runNext();assertEquals(1,r.port.recoveryCalls.get())
            r.scheduler.runNext();assertEquals(listOf(id(0) to 0,id(1) to 0),r.port.requests)
        }
    }

    @Test fun genericLoopDefaultAndConfiguredDelayCoverContinueBusyDirtyIdleAndRetryMinimum() {
        for(delay in listOf(1L,1000L,2000L,60000L))for(decision in NativeDmWorkerLoop.Decision.values().filter { it!=NativeDmWorkerLoop.Decision.BLOCK }) {
            val scheduler=Scheduler();lateinit var loop:NativeDmWorkerLoop<String>
            loop=NativeDmWorkerLoop(Closeable {},{ if(decision==NativeDmWorkerLoop.Decision.IDLE)loop.wake();"result" },
                { decision },{ "internal" },scheduler,continuationDelayMs=delay)
            loop.use { it.wake();scheduler.runNext()
                assertEquals(when(decision) {
                    NativeDmWorkerLoop.Decision.RETRY,NativeDmWorkerLoop.Decision.RESOURCE_WAIT->maxOf(1000L,delay)
                    NativeDmWorkerLoop.Decision.REST,NativeDmWorkerLoop.Decision.QUIET->60_000L // the default rest: a minute
                    else->delay
                },scheduler.active.single().at)
            }
        }
        for(delay in listOf(0L,60001L))try {
            NativeDmWorkerLoop(Closeable {},{ "r" },{ NativeDmWorkerLoop.Decision.IDLE },{ "i" },Scheduler(),continuationDelayMs=delay)
            fail("invalid continuation delay accepted")
        } catch(_:IllegalArgumentException) {}
        val scheduler=Scheduler()
        NativeDmWorkerLoop(Closeable {},{ "r" },{ NativeDmWorkerLoop.Decision.CONTINUE },{ "i" },scheduler).use {
            it.wake();scheduler.runNext();assertEquals(1000L,scheduler.active.single().at)
        }
    }

    @Test fun productionFactoryRunsOffCallerOnDaemonAndKeepsThePortBorrowed() {
        val p=Port();val thread=AtomicReference<Thread>();val notified=CountDownLatch(1);val caller=Thread.currentThread()
        p.pendingBody={ thread.set(Thread.currentThread());emptyList() }
        val worker=NativeDmDeliveryWorker.create(p) { notified.countDown() }
        try {
            worker.wake();assertTrue(notified.await(5,TimeUnit.SECONDS));assertNotSame(caller,thread.get())
            assertTrue(thread.get().isDaemon);assertEquals(State.IDLE,worker.snapshot().state)
        } finally { worker.close();worker.close() }
        assertEquals(0,p.closes.get())
    }
}
