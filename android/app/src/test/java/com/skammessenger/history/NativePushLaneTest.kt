package com.skammessenger.history

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.skammessenger.NativePushSignals
import com.skammessenger.ratchet.DmV2Refusal
import com.skammessenger.ratchet.DmV2TransportFailure
import java.io.Closeable

/** The push lane of an open account (closed-app notifications): the retained hints first, then the route of the latest token;
 * a lost reply is retried, a refusal or a conflict stops it until the next signal. */
class NativePushLaneTest {
    private class Port(var register:()->String?={ "APPLIED" },var hints:()->Int={ 0 }):NativePushPort {
        val calls=mutableListOf<String>()
        override fun register():String? { calls+="register";return register.invoke() }
        override fun wakeQueued():Int { calls+="hints";return hints.invoke() }
    }
    /** Runs what the loop schedules only when the test says so. */
    private class Manual:NativeDmWorkScheduler {
        val queue=ArrayDeque<Pair<Long,()->Unit>>()
        override fun schedule(delayMs:Long,action:()->Unit):Closeable { val item=delayMs to action;queue.add(item);return Closeable { queue.remove(item) } }
        fun next():Long { val (delay,action)=queue.removeFirst();action();return delay }
        override fun close() { queue.clear() }
    }

    @Test fun aPassWakesTheRetainedHintsFirstThenSettlesTheRoute() {
        val port=Port(hints={ 2 })
        val result=NativePushPass(port).pollOnce()
        assertEquals(NativePushPass.Result(NativePushPass.Stop.READY,"APPLIED",2),result)
        assertEquals(listOf("hints","register"),port.calls)
        // No token yet: nothing to register, nothing wrong.
        assertEquals(NativePushPass.Stop.READY,NativePushPass(Port(register={ null })).pollOnce().stop)
    }

    @Test fun aLostReplyIsRetriedWhileARefusalAConflictOrALockStopTheLane() {
        fun stop(port:Port)=NativePushPass(port).pollOnce()
        stop(Port(register={ throw DmV2TransportFailure("lost") })).let {
            assertEquals(NativePushPass.Stop.RETRYABLE,it.stop);assertEquals(NativePushPass.Problem.NETWORK,it.problem)
        }
        stop(Port(register={ "PENDING" })).let { assertEquals(NativePushPass.Stop.RETRYABLE,it.stop) }
        stop(Port(register={ throw DmV2Refusal("Native push v2 is not enabled") },hints={ 1 })).let {
            assertEquals(NativePushPass.Stop.BLOCKED,it.stop);assertEquals(NativePushPass.Problem.REFUSED,it.problem);assertEquals(1,it.hints)
        }
        stop(Port(register={ "CONFLICT" })).let { assertEquals(NativePushPass.Problem.CONFLICT,it.problem) }
        stop(Port(register={ throw VaultException(VaultError.CONFLICT) })).let { assertEquals(NativePushPass.Problem.CONFLICT,it.problem) }
        // A hint queue that cannot be read still lets the route be registered; the worse outcome is reported.
        Port(hints={ throw VaultException(VaultError.UNAVAILABLE) }).let { port ->
            val result=NativePushPass(port).pollOnce()
            assertEquals(listOf("hints","register"),port.calls)
            assertEquals(NativePushPass.Stop.BLOCKED,result.stop);assertEquals(NativePushPass.Problem.STORAGE,result.problem)
            assertEquals("APPLIED",result.stage);assertEquals(VaultError.UNAVAILABLE,result.vaultError)
        }
        stop(Port(register={ throw IllegalArgumentException("odd") })).let { assertEquals(NativePushPass.Problem.INTERNAL,it.problem) }
        // A closed pass does nothing.
        val closed=Port();val pass=NativePushPass(closed);pass.close()
        assertEquals(NativePushPass.Stop.CANCELLED,pass.pollOnce().stop);assertTrue(closed.calls.isEmpty())
    }

    @Test fun theLaneBacksOffOnLostRepliesStopsOnARefusalAndASignalTriesAgain() {
        val port=Port(register={ throw DmV2TransportFailure("lost") })
        val scheduler=Manual();val results=mutableListOf<NativePushPass.Stop>()
        val lane=NativePushWorker(NativePushPass(port),scheduler,onResult={ results+=it.stop })
        assertTrue(lane.wake());assertEquals(0L,scheduler.next())
        // Lost replies: the next attempts wait longer and longer.
        assertEquals(1_000L,scheduler.next());assertEquals(2_000L,scheduler.next())
        // The server refuses (native push off): the lane stops and a wake does nothing more.
        port.register={ throw DmV2Refusal("Native push v2 is not enabled") }
        scheduler.next();assertTrue(scheduler.queue.isEmpty())
        assertEquals(NativeDmWorkerLoop.State.BLOCKED,lane.snapshot().state);assertFalse(lane.wake())
        // A retained hint does not retry a stopped lane; a new token does, and it now settles.
        port.register={ "APPLIED" }
        assertFalse(lane.signal(NativePushSignals.Kind.HINT));assertTrue(scheduler.queue.isEmpty())
        assertTrue(lane.signal(NativePushSignals.Kind.TOKEN));scheduler.next()
        assertEquals(NativeDmWorkerLoop.State.IDLE,lane.snapshot().state)
        assertEquals(listOf(NativePushPass.Stop.RETRYABLE,NativePushPass.Stop.RETRYABLE,NativePushPass.Stop.RETRYABLE,
            NativePushPass.Stop.BLOCKED,NativePushPass.Stop.READY),results)
        // Idle, a signal is an ordinary wake; after close nothing runs.
        assertTrue(lane.signal(NativePushSignals.Kind.HINT));lane.close();assertTrue(scheduler.queue.isEmpty())
        assertFalse(lane.signal(NativePushSignals.Kind.TOKEN))
    }

    @Test fun aNewTokenThatComesWhileAPassStopsIsTriedOnceMore() {
        val scheduler=Manual();lateinit var lane:NativePushWorker
        var calls=0
        val port=Port(register={ calls++
            // The token rotates while the first pass runs, and that pass is refused.
            if(calls==1) { assertTrue(lane.signal(NativePushSignals.Kind.TOKEN));throw DmV2Refusal("Native push v2 is not enabled") }
            "APPLIED" })
        lane=NativePushWorker(NativePushPass(port),scheduler)
        lane.wake();scheduler.next()
        // The stop did not swallow the new token: one more pass is armed, and it settles.
        assertEquals(1,scheduler.queue.size);scheduler.next()
        assertEquals(2,calls);assertEquals(NativeDmWorkerLoop.State.IDLE,lane.snapshot().state)
    }
}
