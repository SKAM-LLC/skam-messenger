package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import java.io.Closeable

/** When the connection comes back, a lane waiting out a network backoff runs now instead of
 * up to a minute later; nothing else in the loop's policy moves. Scheduling policy only, no runtime. */
class NativeDmWorkerLoopExpediteTest {
    /** Runs what the loop schedules only when the test says so, and shows the delay it asked for. */
    private class Manual:NativeDmWorkScheduler {
        class Item(val delay:Long,val action:()->Unit)
        val queue=ArrayList<Item>()
        override fun schedule(delayMs:Long,action:()->Unit):Closeable { val item=Item(delayMs,action);queue.add(item);return Closeable { queue.remove(item) } }
        fun pending():Long=queue.single().delay
        fun next() { val item=queue.removeAt(0);item.action() }
        override fun close() { queue.clear() }
    }
    private fun loop(results:ArrayDeque<String>,scheduler:Manual,during:()->Unit={}):NativeDmWorkerLoop<String> =
        NativeDmWorkerLoop(Closeable {},{ during();results.removeFirst() },{ when(it) {
            "retry"->NativeDmWorkerLoop.Decision.RETRY
            "wait"->NativeDmWorkerLoop.Decision.RESOURCE_WAIT
            "rest"->NativeDmWorkerLoop.Decision.REST
            "block"->NativeDmWorkerLoop.Decision.BLOCK
            else->NativeDmWorkerLoop.Decision.IDLE
        } },{ "internal" },scheduler)

    @Test fun aNetworkBackoffRunsAtOnceAndItsStreakRestarts() {
        val scheduler=Manual();val results=ArrayDeque(listOf("retry","retry","retry","idle"))
        loop(results,scheduler).use { loop ->
            assertTrue(loop.wake());assertEquals(0L,scheduler.pending())
            scheduler.next();assertEquals(1000L,scheduler.pending())
            scheduler.next();assertEquals(2000L,scheduler.pending());assertEquals(2,loop.snapshot().networkFailures)
            assertTrue(loop.expedite())
            assertEquals("the backoff is replaced, not doubled",0L,scheduler.pending());assertEquals(0,loop.snapshot().networkFailures)
            assertFalse("nothing left to expedite",loop.expedite())
            scheduler.next();assertEquals("a new failure starts at the first step",1000L,scheduler.pending())
            scheduler.next();assertTrue(scheduler.queue.isEmpty());assertEquals(NativeDmWorkerLoop.State.IDLE,loop.snapshot().state)
        }
    }

    @Test fun restResourceWaitIdleBlockedAndClosedLoopsAreLeftAsTheyAre() {
        val scheduler=Manual()
        loop(ArrayDeque(listOf("rest")),scheduler).use { loop ->
            assertFalse(loop.expedite());assertTrue(scheduler.queue.isEmpty()) // IDLE
            loop.wake();scheduler.next();assertEquals(60_000L,scheduler.pending())
            assertFalse("a rest waits on others, a wake decides it",loop.expedite());assertEquals(60_000L,scheduler.pending())
        }
        scheduler.close()
        loop(ArrayDeque(listOf("retry","wait")),scheduler).use { loop ->
            loop.wake();scheduler.next();scheduler.next();assertEquals(1000L,scheduler.pending())
            assertEquals(1,loop.snapshot().networkFailures)
            assertFalse("local capacity waiting is never expedited",loop.expedite());assertEquals(1000L,scheduler.pending())
            assertEquals(1,loop.snapshot().networkFailures)
        }
        scheduler.close()
        loop(ArrayDeque(listOf("retry","block")),scheduler).use { loop ->
            loop.wake();scheduler.next();scheduler.next()
            assertEquals(NativeDmWorkerLoop.State.BLOCKED,loop.snapshot().state);assertFalse(loop.expedite());assertTrue(scheduler.queue.isEmpty())
        }
        scheduler.close()
        val closed=loop(ArrayDeque(listOf("retry")),scheduler);closed.wake();scheduler.next();closed.close()
        assertFalse(closed.expedite());assertTrue(scheduler.queue.isEmpty())
    }

    @Test fun aRunInFlightKeepsItsResultButItsNextRetryWaitsTheFirstStepOnly() {
        val scheduler=Manual();var expedite:(()->Boolean)?=null;var during=false
        val results=ArrayDeque(listOf("retry","retry","retry","idle"))
        val worker=loop(results,scheduler) { if(during)assertTrue(expedite!!()) }
        expedite=worker::expedite
        worker.use {
            worker.wake();scheduler.next();scheduler.next();assertEquals(2000L,scheduler.pending())
            during=true;scheduler.next();during=false // The connection came back while this run was failing.
            assertEquals(1000L,scheduler.pending());assertEquals(1,worker.snapshot().networkFailures)
        }
    }
}
