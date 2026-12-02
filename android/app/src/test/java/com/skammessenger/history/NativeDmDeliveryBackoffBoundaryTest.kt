package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import com.skammessenger.ratchet.DmV2TransportFailure
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.Base64

/** Independent regression: a quiet scan is not evidence that the network recovered. */
class NativeDmDeliveryBackoffBoundaryTest {
    private fun entry(n:Int)=DmDeliveryEntry(n.toLong(),Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteBuffer.allocate(16).putInt(n).array()))
    private class Scheduler:NativeDmWorkScheduler {
        var now=0L
        var at:Long?=null
        var action:(()->Unit)?=null
        override fun schedule(delayMs:Long,action:()->Unit):Closeable {
            check(this.action==null)
            this.at=now+delayMs;this.action=action
            return Closeable { this.action=null;this.at=null }
        }
        fun runNext() {
            val next=checkNotNull(action);now=checkNotNull(at);action=null;at=null;next()
        }
        override fun close() { action=null;at=null }
    }
    @Test fun quietScansBetweenNetworkFailuresMustNotResetTheRetryStreak() {
        val scheduler=Scheduler()
        var pending=(1..16).map { entry(it) }
        val failing=entry(17)
        var attempts=0
        val port=object:NativeDmDeliveryPort {
            override fun pending()=pending
            override fun targets(logicalId:String)=listOf(0)
            override fun recover(logicalId:String,index:Int):Boolean {
                attempts++
                if(logicalId==failing.logicalId)throw DmV2TransportFailure("unavailable")
                return false
            }
        }
        val pass=NativeDmDeliveryPass(port) { scheduler.now }
        NativeDmDeliveryWorker(pass,scheduler).use { worker ->
            worker.wake()
            // Six rounds of genuine UNKNOWN replies give all 16 entries a 60s quiet delay.
            repeat(96) { scheduler.runNext();assertEquals(1,worker.snapshot().lastResult!!.recoverAttempts) }
            assertEquals(96,attempts)
            pending=pending+failing
            scheduler.runNext() // Scan the 16 quiet entries; the new tail waits its fair turn.
            assertEquals(16,worker.snapshot().lastResult!!.visited)
            assertEquals(0,worker.snapshot().lastResult!!.recoverAttempts)
            scheduler.runNext() // First transport failure at the new tail.
            assertEquals(1,worker.snapshot().networkFailures)
            scheduler.runNext() // A quiet-only scan cannot establish network recovery.
            assertEquals(16,worker.snapshot().lastResult!!.visited)
            assertEquals(0,worker.snapshot().lastResult!!.recoverAttempts)
            assertEquals("a pass without a recovery request erased the failure streak",1,worker.snapshot().networkFailures)
            scheduler.runNext();assertEquals(2,worker.snapshot().networkFailures)
            scheduler.runNext();assertEquals(0,worker.snapshot().lastResult!!.recoverAttempts)
            assertEquals(2,worker.snapshot().networkFailures)
            scheduler.runNext();assertEquals(3,worker.snapshot().networkFailures)
            assertEquals(4000L,checkNotNull(scheduler.at)-scheduler.now)
            // A real successful server reply, even UNKNOWN, does establish network recovery.
            pending=listOf(entry(18))
            scheduler.runNext();assertEquals(1,worker.snapshot().lastResult!!.recoverAttempts)
            assertEquals(0,worker.snapshot().networkFailures)
            assertEquals(2000L,checkNotNull(scheduler.at)-scheduler.now)
            assertEquals(100,attempts)
        }
    }
    @Test fun localSettlementBetweenNetworkFailuresMustNotCountAsNetworkRecovery() {
        val scheduler=Scheduler()
        var pending=(1..4).map { entry(it) }
        val local=entry(2)
        val replies=ArrayList<String>()
        val port=object:NativeDmDeliveryPort {
            override fun pending()=pending
            override fun targets(logicalId:String)=listOf(0)
            override fun settle(logicalId:String,index:Int):Boolean {
                if(logicalId!=local.logicalId)return false
                pending=pending.filterNot { it.logicalId==logicalId };return true
            }
            override fun recover(logicalId:String,index:Int):Boolean {
                // The previous mixed factory returned false for local settlement here.
                // It looked identical to a successful HTTP UNKNOWN reply to the loop.
                if(logicalId==local.logicalId)return false
                replies.add(logicalId)
                if(logicalId==entry(1).logicalId || logicalId==entry(3).logicalId)
                    throw DmV2TransportFailure("unavailable")
                return false
            }
        }
        NativeDmDeliveryWorker(NativeDmDeliveryPass(port) { scheduler.now },scheduler).use { worker ->
            worker.wake();scheduler.runNext();assertEquals(1,worker.snapshot().networkFailures)
            scheduler.runNext()
            assertEquals("a local stop erased the transport-failure streak",1,worker.snapshot().networkFailures)
            assertEquals(0,worker.snapshot().lastResult!!.recoverAttempts)
            assertEquals(1,worker.snapshot().lastResult!!.localStops)
            assertEquals(0,worker.snapshot().lastResult!!.recovered)
            assertEquals(listOf(entry(1).logicalId),replies)
            scheduler.runNext();assertEquals(2,worker.snapshot().networkFailures)
            scheduler.runNext();assertEquals(0,worker.snapshot().networkFailures)
            assertEquals(listOf(entry(1).logicalId,entry(3).logicalId,entry(4).logicalId),replies)
            assertEquals(1,worker.snapshot().lastResult!!.recoverAttempts)
            assertEquals(0,worker.snapshot().lastResult!!.localStops)
        }
    }
    @Test fun scopedStorageAckThrottleBacksOffGloballyWithoutProofOrLocalSettlement() {
        val scheduler=Scheduler();var attempts=0
        val port=object:NativeDmDeliveryPort {
            override fun pending()=listOf(entry(1))
            override fun targets(logicalId:String)=listOf(0)
            override fun recover(logicalId:String,index:Int):Boolean {
                attempts++;if(attempts<=3)throw DmDeliveryRateLimited();return false
            }
        }
        NativeDmDeliveryWorker(NativeDmDeliveryPass(port) { scheduler.now },scheduler).use { worker ->
            assertTrue(worker.wake())
            repeat(3) { n ->
                scheduler.runNext();val result=worker.snapshot().lastResult!!
                assertEquals(NativeDmDeliveryPass.Stop.RETRYABLE,result.stop)
                assertEquals(NativeDmDeliveryPass.Problem.RATE_LIMIT,result.failure!!.problem)
                assertEquals(1,result.recoverAttempts);assertEquals(0,result.recovered);assertEquals(0,result.localStops)
                assertEquals(n+1,worker.snapshot().networkFailures)
            }
            assertEquals(4000L,checkNotNull(scheduler.at)-scheduler.now)
            scheduler.runNext();assertEquals(4,attempts)
            assertEquals(0,worker.snapshot().networkFailures)
            assertEquals(NativeDmDeliveryPass.Stop.WAIT,worker.snapshot().lastResult!!.stop)
            assertEquals(0,worker.snapshot().lastResult!!.recovered)
        }
    }
}
