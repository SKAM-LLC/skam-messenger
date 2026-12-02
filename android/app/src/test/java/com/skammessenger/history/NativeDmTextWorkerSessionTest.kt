package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import com.skammessenger.history.NativeDmTextIncomingCoordinator.Result as InResult
import com.skammessenger.history.NativeDmTextIncomingCoordinator.Stop as InStop
import com.skammessenger.history.NativeDmTextIncomingWorker.State as InState
import com.skammessenger.history.NativeDmTextOutgoingCoordinator.Result as OutResult
import com.skammessenger.history.NativeDmTextOutgoingCoordinator.Stop as OutStop
import com.skammessenger.history.NativeDmTextOutgoingWorker.State as OutState
import com.skammessenger.ratchet.DmChatRoute
import java.io.Closeable
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Ownership and lane policy only; no native runtime, keys, network or durable admission simulation. */
class NativeDmTextWorkerSessionTest {
    private class Resource(val name:String,private val trace:MutableList<String>):Closeable {
        val closes=AtomicInteger();var fault:Throwable?=null;var onClose:()->Unit={}
        override fun close() { closes.incrementAndGet();trace.add(name);onClose();fault?.let { throw it } }
    }
    private class Incoming(trace:MutableList<String>):NativeDmIncomingWorkerPass {
        val owner=Resource("incoming-pass",trace);val calls=AtomicInteger()
        var body:()->InResult={ InResult(InStop.EMPTY) }
        override fun pollOnce():InResult { calls.incrementAndGet();return body() }
        override fun close()=owner.close()
    }
    private class Outgoing(trace:MutableList<String>):NativeDmOutgoingWorkerPass {
        val owner=Resource("outgoing-pass",trace);val calls=AtomicInteger()
        var body:()->OutResult={ OutResult(OutStop.EMPTY) }
        override fun pollOnce():OutResult { calls.incrementAndGet();return body() }
        override fun close()=owner.close()
    }
    private class VirtualScheduler(private val lane:String,private val trace:MutableList<String>):NativeDmWorkScheduler {
        class Task(val at:Long,val action:()->Unit) { var ran=false;var cancelled=false;var closes=0 }
        val owner=Resource("$lane-scheduler",trace);val tasks=ArrayList<Task>();var now=0L
        val active get()=tasks.filter { !it.ran && !it.cancelled }
        override fun schedule(delayMs:Long,action:()->Unit):Closeable {
            check(owner.closes.get()==0 && delayMs in 0..60_000 && active.isEmpty())
            val task=Task(now+delayMs,action);tasks.add(task)
            return Closeable { task.cancelled=true;task.closes++;trace.add("$lane-task") }
        }
        override fun close()=owner.close()
        fun runNext() { val task=active.single();now=task.at;task.ran=true;task.action() }
        fun advance(delta:Long) {
            val until=now+delta;var runs=0
            while(active.any { it.at<=until }) { check(++runs<=100);runNext() };now=until
        }
    }
    private class Rig:Closeable {
        val trace=Collections.synchronizedList(ArrayList<String>())
        val runtime=Resource("runtime",trace);val incomingPass=Incoming(trace);val outgoingPass=Outgoing(trace)
        val incomingScheduler=VirtualScheduler("incoming",trace);val outgoingScheduler=VirtualScheduler("outgoing",trace)
        val incomingNotices=AtomicInteger();val outgoingNotices=AtomicInteger()
        val incoming=NativeDmTextIncomingWorker(incomingPass,incomingScheduler,onResult={ incomingNotices.incrementAndGet() })
        val outgoing=NativeDmTextOutgoingWorker(outgoingPass,outgoingScheduler,onResult={ outgoingNotices.incrementAndGet() })
        val session=NativeDmTextWorkerSession(incoming,outgoing,runtime)
        override fun close()=session.close()
        fun terminal() {
            val got=session.snapshot();assertTrue(got.closed)
            assertEquals(InState.CLOSED,got.incoming.state);assertEquals(OutState.CLOSED,got.outgoing.state)
            assertFalse(session.wakeIncoming());assertFalse(session.wakeOutgoing())
            assertFalse(session.retryIncoming());assertFalse(session.retryOutgoing())
            assertFalse(session.wakeDelivery());assertFalse(session.retryDelivery())
            assertEquals(NativeDmTextWorkerSession.WakeResult(false,false),session.wakeAll())
        }
        fun ownersClosedOnce() {
            listOf(runtime,incomingPass.owner,incomingScheduler.owner,outgoingPass.owner,outgoingScheduler.owner)
                .forEach { assertEquals(it.name,1,it.closes.get()) }
        }
    }
    private fun page()=InResult(InStop.PAGE_COMPLETE,committed=listOf(NativeDmTextIncomingCoordinator.Committed(42,
        DmChatRoute("B".repeat(42)+"A","A".repeat(43),"C".repeat(21)+"A",0,123,false),"d".repeat(64),false,true)))

    @Test fun blockedAndNetworkFailuresRemainIndependentInBothDirections() {
        Rig().use { r ->
            r.incomingPass.body={ InResult(InStop.BLOCKED) };r.outgoingPass.body={ OutResult(OutStop.RETRYABLE) }
            assertEquals(NativeDmTextWorkerSession.WakeResult(true,true),r.session.wakeAll())
            r.incomingScheduler.runNext();r.outgoingScheduler.runNext()
            assertEquals(InState.BLOCKED,r.session.snapshot().incoming.state)
            assertEquals(1,r.session.snapshot().outgoing.networkFailures);assertFalse(r.session.wakeIncoming())
            r.incomingPass.body={ page() };assertTrue(r.session.retryIncoming());r.incomingScheduler.runNext()
            assertEquals(InState.SCHEDULED,r.session.snapshot().incoming.state)
            assertEquals(1,r.outgoingPass.calls.get());assertEquals(1000L,r.outgoingScheduler.active.single().at)
            r.incomingPass.body={ InResult(InStop.RETRYABLE) };r.incomingScheduler.runNext()
            r.outgoingPass.body={ OutResult(OutStop.BLOCKED) };r.outgoingScheduler.runNext()
            assertEquals(OutState.BLOCKED,r.session.snapshot().outgoing.state)
            r.outgoingPass.body={ OutResult(OutStop.EMPTY) };assertTrue(r.session.retryOutgoing());r.outgoingScheduler.runNext()
            assertEquals(OutState.IDLE,r.session.snapshot().outgoing.state)
            assertEquals(1,r.session.snapshot().incoming.networkFailures);assertEquals(3,r.incomingPass.calls.get())
        }
    }
    @Test fun heldPassInEitherDirectionCannotStarveTheOtherLane() {
        val pool=Executors.newFixedThreadPool(2)
        try { listOf(false,true).forEach { holdIncoming -> Rig().use { r ->
            val entered=CountDownLatch(1);val release=CountDownLatch(1)
            try {
                if(holdIncoming)r.incomingPass.body={ entered.countDown();check(release.await(5,TimeUnit.SECONDS));InResult(InStop.EMPTY) }
                else r.outgoingPass.body={ entered.countDown();check(release.await(5,TimeUnit.SECONDS));OutResult(OutStop.EMPTY) }
                r.session.wakeAll()
                val held=pool.submit { if(holdIncoming)r.incomingScheduler.runNext() else r.outgoingScheduler.runNext() }
                assertTrue(entered.await(5,TimeUnit.SECONDS))
                pool.submit { if(holdIncoming)r.outgoingScheduler.runNext() else r.incomingScheduler.runNext() }.get(5,TimeUnit.SECONDS)
                val got=r.session.snapshot();assertFalse(got.closed)
                assertEquals(if(holdIncoming)InState.RUNNING else InState.IDLE,got.incoming.state)
                assertEquals(if(holdIncoming)OutState.IDLE else OutState.RUNNING,got.outgoing.state)
                assertEquals(1,r.incomingPass.calls.get());assertEquals(1,r.outgoingPass.calls.get())
                release.countDown();held.get(5,TimeUnit.SECONDS)
            } finally { release.countDown() }
        } } } finally { pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS)) }
    }
    @Test fun wakeAllCoalescesAndCannotBypassEitherLanesBackoff() {
        Rig().use { r ->
            r.incomingPass.body={ InResult(InStop.RETRYABLE) };r.outgoingPass.body={ OutResult(OutStop.RETRYABLE) }
            r.session.wakeAll();repeat(12) { assertEquals(NativeDmTextWorkerSession.WakeResult(true,true),r.session.wakeAll()) }
            assertEquals(1,r.incomingScheduler.tasks.size);assertEquals(1,r.outgoingScheduler.tasks.size)
            assertEquals(0,r.incomingPass.calls.get());assertEquals(0,r.outgoingPass.calls.get())
            listOf(1000L,2000L,4000L).forEachIndexed { index,delay ->
                r.incomingScheduler.runNext();r.outgoingScheduler.runNext()
                val inDue=r.incomingScheduler.active.single().at;val outDue=r.outgoingScheduler.active.single().at
                assertEquals(delay,inDue-r.incomingScheduler.now);assertEquals(delay,outDue-r.outgoingScheduler.now)
                r.incomingScheduler.advance(500);r.outgoingScheduler.advance(250)
                repeat(12) { assertEquals(NativeDmTextWorkerSession.WakeResult(true,true),r.session.wakeAll()) }
                assertEquals(inDue,r.incomingScheduler.active.single().at);assertEquals(outDue,r.outgoingScheduler.active.single().at)
                assertFalse(r.session.retryIncoming());assertFalse(r.session.retryOutgoing())
                assertEquals(index+1,r.incomingPass.calls.get());assertEquals(index+1,r.outgoingPass.calls.get())
            }
        }
    }
    @Test fun retryAndSnapshotsReferToTheExactWorkersAndPreserveTypedMetadata() {
        Rig().use { r ->
            val failure=InResult(InStop.BLOCKED,failure=NativeDmTextIncomingCoordinator.Failure(
                NativeDmTextIncomingCoordinator.Stage.ACK,42,NativeDmTextIncomingCoordinator.Problem.AUTHORIZATION,VaultError.LOCKED))
            val out=OutResult(OutStop.EMPTY);val page=page()
            r.incomingPass.body={ failure };r.outgoingPass.body={ out };r.session.wakeAll()
            r.incomingScheduler.runNext();r.outgoingScheduler.runNext();val before=r.session.snapshot()
            assertFalse(before.closed);assertEquals(r.incoming.snapshot(),before.incoming);assertEquals(r.outgoing.snapshot(),before.outgoing)
            assertSame(failure,before.incoming.lastResult);assertSame(out,before.outgoing.lastResult)
            assertTrue(r.session.retryIncoming());assertFalse(r.session.retryOutgoing());assertTrue(r.outgoingScheduler.active.isEmpty())
            r.incomingPass.body={ page };r.incomingScheduler.runNext();val after=r.session.snapshot()
            assertSame(page,after.incoming.lastResult);assertSame(out,after.outgoing.lastResult)
            assertEquals("d".repeat(64),after.incoming.lastResult!!.committed.single().recordId)
            assertSame(failure,before.incoming.lastResult);assertEquals(InState.BLOCKED,before.incoming.state)
        }
    }
    @Test fun closeRevokesRuntimeFirstCancelsBothFuturesAndOwnsEveryResourceOnce() {
        val r=Rig();r.session.wakeAll();val inTask=r.incomingScheduler.active.single();val outTask=r.outgoingScheduler.active.single()
        r.runtime.onClose={ assertEquals(0,r.incomingPass.owner.closes.get());assertEquals(0,r.outgoingPass.owner.closes.get()) }
        r.close();r.close();r.terminal();r.ownersClosedOnce()
        assertEquals(listOf("runtime","incoming-task","incoming-pass","incoming-scheduler","outgoing-task","outgoing-pass","outgoing-scheduler"),r.trace)
        assertTrue(inTask.cancelled);assertTrue(outTask.cancelled);assertEquals(1,inTask.closes);assertEquals(1,outTask.closes)
        inTask.action();outTask.action();assertEquals(0,r.incomingPass.calls.get());assertEquals(0,r.outgoingPass.calls.get())
        assertEquals(0,r.incomingNotices.get());assertEquals(0,r.outgoingNotices.get())
        assertTrue(r.incomingScheduler.active.isEmpty());assertTrue(r.outgoingScheduler.active.isEmpty())
    }
    @Test fun cleanupFaultsStillCloseBothLanesAndPreserveFirstThrowableAndSuppressedOrder() {
        listOf(false,true).forEach { runtimeFails -> Rig().use { r ->
            val runtimeFault=IllegalStateException("runtime cleanup");val incomingFault=LinkageError("incoming cleanup")
            val outgoingFault=IllegalArgumentException("outgoing cleanup")
            if(runtimeFails)r.runtime.fault=runtimeFault
            r.incomingScheduler.owner.fault=incomingFault;r.outgoingPass.owner.fault=outgoingFault;r.session.wakeAll()
            val thrown=try { r.close();null } catch(failure:Throwable) { failure }
            val expected=if(runtimeFails)runtimeFault else incomingFault;assertSame(expected,thrown)
            assertArrayEquals(if(runtimeFails)arrayOf<Throwable>(incomingFault,outgoingFault) else arrayOf<Throwable>(outgoingFault),expected.suppressed)
            r.close();r.terminal();r.ownersClosedOnce()
            assertEquals(listOf("runtime","incoming-task","incoming-pass","incoming-scheduler","outgoing-task","outgoing-pass","outgoing-scheduler"),r.trace)
            r.incomingScheduler.tasks.single().action();r.outgoingScheduler.tasks.single().action()
            assertEquals(0,r.incomingPass.calls.get());assertEquals(0,r.outgoingPass.calls.get())
        } }
    }
    @Test fun closeHandlesScheduledAndInFlightLanesWithoutPublishingLateResults() {
        val pool=Executors.newFixedThreadPool(2)
        try { listOf(true to false,false to true,true to true).forEach { (runIncoming,runOutgoing) -> Rig().use { r ->
            val entered=CountDownLatch((if(runIncoming)1 else 0)+(if(runOutgoing)1 else 0));val release=CountDownLatch(1)
            try {
                r.incomingPass.body={ entered.countDown();check(release.await(5,TimeUnit.SECONDS));page() }
                r.outgoingPass.body={ entered.countDown();check(release.await(5,TimeUnit.SECONDS));OutResult(OutStop.BUDGET) }
                r.session.wakeAll()
                val inFlight=if(runIncoming)pool.submit { r.incomingScheduler.runNext() } else null
                val outFlight=if(runOutgoing)pool.submit { r.outgoingScheduler.runNext() } else null
                assertTrue(entered.await(5,TimeUnit.SECONDS));assertEquals(NativeDmTextWorkerSession.WakeResult(true,true),r.session.wakeAll())
                r.close();r.terminal();r.ownersClosedOnce();assertEquals("runtime",r.trace.first())
                release.countDown();inFlight?.get(5,TimeUnit.SECONDS);outFlight?.get(5,TimeUnit.SECONDS)
                r.incomingScheduler.tasks.forEach { if(!it.ran)assertTrue(it.cancelled);it.action() }
                r.outgoingScheduler.tasks.forEach { if(!it.ran)assertTrue(it.cancelled);it.action() }
                assertEquals(if(runIncoming)1 else 0,r.incomingPass.calls.get());assertEquals(if(runOutgoing)1 else 0,r.outgoingPass.calls.get())
                assertNull(r.session.snapshot().incoming.lastResult);assertNull(r.session.snapshot().outgoing.lastResult)
                assertEquals(0,r.incomingNotices.get());assertEquals(0,r.outgoingNotices.get())
                assertTrue(r.incomingScheduler.active.isEmpty());assertTrue(r.outgoingScheduler.active.isEmpty())
            } finally { release.countDown() }
        } } } finally { pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS)) }
    }
    @Test fun runtimeCleanupCanReenterAndOtherThreadsSeeTerminalSessionWithoutMasterLock() {
        val r=Rig();val pool=Executors.newSingleThreadExecutor()
        try {
            r.session.wakeAll()
            r.runtime.onClose={
                assertEquals(0,r.incomingPass.owner.closes.get());assertEquals(0,r.outgoingPass.owner.closes.get())
                pool.submit {
                    assertTrue(r.session.snapshot().closed)
                    assertEquals(NativeDmTextWorkerSession.WakeResult(false,false),r.session.wakeAll())
                    assertFalse(r.session.retryIncoming());assertFalse(r.session.retryOutgoing());r.session.close()
                }.get(5,TimeUnit.SECONDS)
            }
            r.close();r.terminal();r.ownersClosedOnce();assertEquals("runtime",r.trace.first())
        } finally { r.close();pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS)) }
    }
}
