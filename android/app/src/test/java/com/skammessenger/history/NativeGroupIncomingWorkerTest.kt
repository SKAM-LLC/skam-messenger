package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import com.skammessenger.ratchet.DmV2TransportFailure
import java.io.Closeable
import java.util.concurrent.atomic.AtomicInteger

/** Scheduling of the group lane only: the pass results are DTOs, nothing here receives or acknowledges. */
class NativeGroupIncomingWorkerTest {
    private class VirtualScheduler:NativeDmWorkScheduler {
        class Task(val at:Long,val action:()->Unit) { var cancelled=false;var ran=false }
        val tasks=ArrayList<Task>();var now=0L
        val active get()=tasks.filter { !it.cancelled && !it.ran }
        override fun schedule(delayMs:Long,action:()->Unit):Closeable {
            check(delayMs in 0..60_000);check(active.isEmpty())
            val task=Task(now+delayMs,action);tasks.add(task)
            return Closeable { task.cancelled=true }
        }
        override fun close() {}
        fun runNext() { val task=active.single();now=task.at;task.ran=true;task.action() }
    }
    private fun pass(stored:Int,more:Boolean=false)=NativeDmRuntime.GroupReceivePass(stored,stored,0,0,more)

    @Test fun aFullPassContinuesAnEmptyOneIdlesANetworkFailureRetriesAndAnythingElseBlocks() {
        val scheduler=VirtualScheduler();val calls=AtomicInteger();val seen=ArrayList<NativeGroupIncomingWorker.Result>()
        val answers=ArrayList<()->NativeDmRuntime.GroupReceivePass>()
        answers.add { pass(100,more=true) };answers.add { pass(3) }
        answers.add { throw DmV2TransportFailure("offline") };answers.add { pass(0) }
        answers.add { throw IllegalStateException("broken") }
        val worker=NativeGroupIncomingWorker({ answers[calls.getAndIncrement()]() },scheduler,onResult={ seen.add(it) })
        worker.use {
            assertTrue(it.wake());assertEquals(0,calls.get())
            scheduler.runNext()
            assertEquals(NativeGroupIncomingWorker.Stop.MORE,seen.last().stop);assertEquals(100,seen.last().pass!!.stored)
            scheduler.runNext()
            assertEquals(NativeGroupIncomingWorker.Stop.IDLE,seen.last().stop)
            assertEquals(NativeDmWorkerLoop.State.IDLE,it.snapshot().state);assertTrue(scheduler.active.isEmpty())
            assertTrue(it.wake());scheduler.runNext()
            assertEquals(NativeGroupIncomingWorker.Result(NativeGroupIncomingWorker.Stop.RETRYABLE,problem="network"),seen.last())
            assertEquals(1,it.snapshot().networkFailures);scheduler.runNext()
            assertEquals(NativeGroupIncomingWorker.Stop.IDLE,seen.last().stop);assertEquals(0,it.snapshot().networkFailures)
            assertTrue(it.wake());scheduler.runNext()
            assertEquals(NativeGroupIncomingWorker.Result(NativeGroupIncomingWorker.Stop.BLOCKED,problem="IllegalStateException"),seen.last())
            assertEquals(NativeDmWorkerLoop.State.BLOCKED,it.snapshot().state)
            assertFalse("a blocked lane ignores wakes",it.wake())
            assertEquals(5,calls.get())
        }
        assertFalse(worker.wake())
    }

    @Test fun theOutgoingLaneBacksOffOnTransientRefusalsAndNetworkFailuresAndContinuesWhileMoreIsQueued() {
        val scheduler=VirtualScheduler();val calls=AtomicInteger();val seen=ArrayList<NativeGroupOutgoingWorker.Result>()
        val answers=listOf<()->NativeDmRuntime.GroupSendPass>({ NativeDmRuntime.GroupSendPass(25,0,0,more=true) },
            { NativeDmRuntime.GroupSendPass(1,0,1,more=false,transient=true) },{ throw DmV2TransportFailure("offline") },
            { NativeDmRuntime.GroupSendPass(1,1,0,more=false) })
        val worker=NativeGroupOutgoingWorker({ answers[calls.getAndIncrement()]() },scheduler,onResult={ seen.add(it) })
        worker.use {
            assertTrue(it.wake());scheduler.runNext()
            assertEquals(NativeGroupOutgoingWorker.Stop.MORE,seen.last().stop);assertEquals(1000L,scheduler.active.single().at-scheduler.now)
            scheduler.runNext()
            assertEquals(NativeGroupOutgoingWorker.Stop.RETRYABLE,seen.last().stop);assertEquals("transient",seen.last().problem)
            assertEquals(1,it.snapshot().networkFailures)
            scheduler.runNext()
            assertEquals(NativeGroupOutgoingWorker.Result(NativeGroupOutgoingWorker.Stop.RETRYABLE,problem="network"),seen.last())
            assertEquals(2,it.snapshot().networkFailures);assertEquals(2000L,scheduler.active.single().at-scheduler.now)
            scheduler.runNext()
            assertEquals(NativeGroupOutgoingWorker.Stop.IDLE,seen.last().stop);assertEquals(NativeDmWorkerLoop.State.IDLE,it.snapshot().state)
            assertEquals(4,calls.get())
        }
    }
}
