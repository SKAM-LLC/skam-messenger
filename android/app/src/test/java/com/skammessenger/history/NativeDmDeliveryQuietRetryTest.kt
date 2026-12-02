package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import com.skammessenger.history.NativeDmDeliveryPass.Problem
import com.skammessenger.history.NativeDmDeliveryPass.Result
import com.skammessenger.history.NativeDmDeliveryPass.Stop
import com.skammessenger.history.NativeDmDeliveryWorker.State
import com.skammessenger.ratchet.DmV2TransportFailure
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Actual scheduling pass over a borrowed port. true/false exercise the adapter contract only;
 * these tests do not manufacture a native storage proof or recipient acknowledgement.
 */
class NativeDmDeliveryQuietRetryTest {
    private fun id(n:Int)=Base64.getUrlEncoder().withoutPadding().encodeToString(ByteBuffer.allocate(16).putInt(n).array())
    private fun entry(n:Int)=DmDeliveryEntry(n.toLong(),id(n))
    private class Port:NativeDmDeliveryPort,Closeable {
        var rows:List<DmDeliveryEntry> = emptyList()
        var indices:(String)->List<Int> = { listOf(0) }
        var body:(String,Int)->Boolean={ _,_->false }
        var age:Long?=null
        override fun ageMs(logicalId:String,index:Int)=age
        var now=0L
        val calls=ArrayList<Triple<Long,String,Int>>()
        val closes=AtomicInteger()
        override fun pending()=rows
        override fun targets(logicalId:String)=indices(logicalId)
        override fun recover(logicalId:String,index:Int):Boolean {
            calls.add(Triple(now,logicalId,index));return body(logicalId,index)
        }
        override fun close() { closes.incrementAndGet() }
    }
    private class Scheduler:NativeDmWorkScheduler {
        class Task(val at:Long,val action:()->Unit) { var ran=false;var cancelled=false }
        var now=0L;val tasks=ArrayList<Task>();var closes=0
        val active get()=tasks.filter { !it.ran && !it.cancelled }
        override fun schedule(delayMs:Long,action:()->Unit):Closeable {
            check(delayMs in 0..60000 && active.isEmpty())
            val t=Task(now+delayMs,action);tasks.add(t);return Closeable { t.cancelled=true }
        }
        override fun close() { closes++ }
        fun runNext() { val t=active.single();now=t.at;t.ran=true;t.action() }
        fun until(time:Long) {
            var count=0
            while(active.any { it.at<=time }) { check(++count<1000);runNext() }
            now=time
        }
    }
    private inner class Rig:Closeable {
        val port=Port().also { it.rows=listOf(entry(1)) }
        val scheduler=Scheduler();val observed=ArrayList<Result>()
        val pass=NativeDmDeliveryPass(port) { scheduler.now.also { port.now=it } }
        val worker=NativeDmDeliveryWorker(pass,scheduler,onResult={ observed.add(it) })
        override fun close()=worker.close()
    }
    // One JVM reflection handle, never used by production or per tick. Inspect only owned,
    // bounded bookkeeping to prove pruning/capacity rather than inventing a separate algorithm.
    private val cellsField by lazy {
        NativeDmDeliveryPass::class.java.getDeclaredField("unknownRetries").apply { isAccessible=true }
    }
    private fun cells(pass:NativeDmDeliveryPass):Int {
        val buckets=cellsField.get(pass) as Map<*,*>
        assertTrue(buckets.size<=512)
        return buckets.values.map { val bucket=it as Map<*,*>;assertTrue(bucket.size<=63);bucket.size }.sum()
    }

    /** Device profile 2026-10-15 (Fold5): an idle worker re-read the vault every 2 s while its only target waited 60 s. A finished
     * quiet round now rests until the earliest delay is due; a wake (a new send, a hint) runs it at once; the streak is kept. */
    @Test fun aFinishedQuietRoundRestsUntilTheEarliestDelayAndAWakeRunsItAtOnce() {
        Rig().use { r ->
            r.worker.wake();r.scheduler.until(122000) // attempts at 0, 2, 6, 14, 30, 62, 122 s; the cell now waits 5 min
            r.scheduler.runNext() // the pass after the attempt: quiet, the round finished
            val quiet=r.observed.last()
            assertEquals(Stop.WAIT,quiet.stop);assertEquals(0,quiet.recoverAttempts);assertEquals(298000L,quiet.restMs)
            assertEquals(184000L,r.scheduler.active.single().at) // not 126000: no rescans while nothing is due (60 s at most)
            val scans=r.observed.size;r.scheduler.until(183999);assertEquals(scans,r.observed.size)
            r.worker.wake();assertEquals(r.scheduler.now,r.scheduler.active.single().at) // a wake brings the rest forward
            assertEquals(0,r.worker.snapshot().networkFailures)
        }
    }

    @Test fun quietUnknownAttemptTimesDoubleToSixtySecondsWhileScansContinueEveryTwoSeconds() {
        Rig().use { r ->
            r.worker.wake();r.scheduler.until(122000)
            assertEquals(listOf(0L,2000L,6000L,14000L,30000L,62000L,122000L),r.port.calls.map { it.first })
            assertEquals(1,cells(r.pass));assertTrue(r.observed.all { it.stop==Stop.WAIT && it.recovered==0 })
            assertTrue(r.observed.any { it.recoverAttempts==0 && it.visited==1 })
            assertEquals(2000L,r.scheduler.active.single().at-r.scheduler.now)
            // After seven silent answers the target waits 5 min, then 15 min, then an hour
            // (scans every 60 s at most meanwhile, the last one right at the due time).
            r.scheduler.until(421999);assertEquals(7,r.port.calls.size)
            r.scheduler.until(422000);assertEquals(422000L,r.port.calls.last().first)
            r.scheduler.until(422000+900000-1);assertEquals(8,r.port.calls.size)
            r.scheduler.until(422000+900000);assertEquals(422000L+900000,r.port.calls.last().first)
            r.scheduler.until(1322000+3600000-1);assertEquals(9,r.port.calls.size)
            r.scheduler.until(1322000+3600000);assertEquals(1322000L+3600000,r.port.calls.last().first)
            r.scheduler.until(4922000+3600000);assertEquals(11,r.port.calls.size) // hourly from then on
            assertEquals(0,r.worker.snapshot().networkFailures);assertEquals(listOf(entry(1)),r.port.rows)
        }
    }

    @Test fun anOldMessagesSilentTargetGoesStraightToTheLongDelays() {
        Rig().use { r ->
            r.port.age=600000L // sent ten minutes ago (a restart lost the counts kept in memory)
            r.worker.wake();r.scheduler.until(1000);assertEquals(1,r.port.calls.size)
            r.scheduler.until(299999);assertEquals(1,r.port.calls.size) // not 2, 4, 8 … seconds: five minutes
            r.scheduler.until(300000);assertEquals(2,r.port.calls.size)
            r.port.age=1000L;r.scheduler.until(300000+900000);assertEquals(3,r.port.calls.size) // its count goes on (15 min)
        }
    }

    @Test fun aStorageAckHintBringsALongWaitingTargetForwardAtMostOnceEveryTenMinutesAndKeepsItsCount() {
        Rig().use { r ->
            r.worker.wake();r.scheduler.until(122000) // seven silent answers: the cell now waits 5 min
            r.scheduler.until(130000);assertEquals(7,r.port.calls.size)
            repeat(5) { r.worker.wake();r.scheduler.until(r.scheduler.now+2000) } // own sends, a reconnect: the long delay stays
            assertEquals(7,r.port.calls.size)
            r.worker.ackHint();r.scheduler.until(r.scheduler.now+2000) // a recipient's device stored something: asked now
            assertEquals(8,r.port.calls.size)
            val eighth=r.port.calls.last().first
            // Review 2026-11-24: that ask failed - asked once more about 30 s later (the phone may store its waiting messages
            // oldest first), then more hints within ten minutes pull nothing.
            repeat(20) { r.worker.ackHint();r.scheduler.until(r.scheduler.now+10000) }
            assertEquals(9,r.port.calls.size)
            assertTrue(r.port.calls.last().first in eighth+30000..eighth+32000)
            // Its count was kept and climbs only now: after the ninth silent answer it waits 15 min, not 2 s or 5 min.
            r.scheduler.until(eighth+600000+10000);assertEquals(9,r.port.calls.size)
            r.worker.ackHint();r.scheduler.until(r.scheduler.now+2000) // ten minutes on, a hint brings it forward again
            assertEquals(10,r.port.calls.size)
        }
    }

    @Test fun aStorageAckHintAsksTheNewestLongWaitingMessageFirst() {
        val p=Port();p.rows=(1..5).map { entry(it) };p.age=600000L
        val scheduler=Scheduler()
        val pass=NativeDmDeliveryPass(p) { scheduler.now.also { p.now=it } }
        NativeDmDeliveryWorker(pass,scheduler).use { worker ->
            worker.wake();scheduler.until(20000) // each of the five asked once: old messages, so all on the long delays
            assertEquals(5,p.calls.size)
            worker.ackHint();scheduler.until(scheduler.now)
            assertEquals(entry(5).logicalId,p.calls[5].second) // the newest first, not the oldest
        }
    }

    @Test fun aStorageAckHintAsksEveryTargetOfTheNewestMessageBeforeOlderOnes() {
        val p=Port();p.rows=(1..3).map { entry(it) };p.indices={ listOf(0,1,2) };p.age=600000L
        val scheduler=Scheduler()
        val pass=NativeDmDeliveryPass(p) { scheduler.now.also { p.now=it } }
        NativeDmDeliveryWorker(pass,scheduler).use { worker ->
            worker.wake();scheduler.until(60000) // nine old targets asked once each: all on the long delays now
            assertEquals(9,p.calls.size)
            worker.ackHint();scheduler.until(scheduler.now+4000)
            val next=p.calls.drop(9).take(3)
            assertTrue(next.all { it.second==entry(3).logicalId });assertEquals(listOf(0,1,2),next.map { it.third })
        }
    }

    @Test fun aStorageAckHintAsksTheNewestMessageFirstWhileARoundOfOlderOnesIsUnderWay() {
        val p=Port();p.rows=(1..5).map { entry(it) } // fresh messages: short delays, a round going oldest first
        val scheduler=Scheduler()
        val pass=NativeDmDeliveryPass(p) { scheduler.now.also { p.now=it } }
        NativeDmDeliveryWorker(pass,scheduler).use { worker ->
            worker.wake();scheduler.until(4000) // entries 1, 2 and 3 asked
            assertEquals(listOf(1,2,3).map { entry(it).logicalId },p.calls.map { it.second })
            worker.ackHint();scheduler.until(6000) // a device stored something: the newest message next, not entry 4
            assertEquals(entry(5).logicalId,p.calls[3].second)
        }
    }

    @Test fun quietDelayStartsAfterActualReplyNotBeforeABlockingCall() {
        val p=Port();p.rows=listOf(entry(1));p.body={ _,_->p.now=10000;false }
        NativeDmDeliveryPass(p) { p.now }.use { pass ->
            assertEquals(1,pass.pollOnce().recoverAttempts)
            p.body={ _,_->false };p.now=11999;assertEquals(0,pass.pollOnce().recoverAttempts)
            p.now=12000;assertEquals(1,pass.pollOnce().recoverAttempts)
            assertEquals(listOf(0L,12000L),p.calls.map { it.first })
        }
    }

    @Test fun eachTargetOwnsItsDelayAndRoundRotationContinuesToOtherMessages() {
        val p=Port();p.rows=listOf(entry(1),entry(2));p.indices={ if(it==id(1))listOf(0,1) else listOf(0) }
        NativeDmDeliveryPass(p) { p.now }.use { pass ->
            for(time in listOf(0L,2000L,4000L,6000L,8000L,10000L,12000L)) {
                p.now=time;val got=pass.pollOnce()
                assertTrue(got.recoverAttempts<=1);assertTrue(got.visited<=16);assertEquals(0,got.recovered)
            }
            assertEquals(listOf(id(1) to 0,id(2) to 0,id(1) to 1,id(2) to 0,id(1) to 0,id(2) to 0,id(1) to 1),
                p.calls.map { it.second to it.third })
            assertEquals(3,cells(pass))
        }
    }

    @Test fun laterCompletionsCannotExtendTheRoundOrStarveEligibleOriginalTargets() {
        val p=Port();val old=entry(1);val pending=arrayListOf(old)
        p.rows=pending;p.indices={ if(it==old.logicalId)listOf(0,1) else listOf(0) }
        p.body={ logical,_ -> if(logical==old.logicalId)false else { pending.removeAll { it.logicalId==logical };true } }
        NativeDmDeliveryPass(p) { p.now }.use { pass ->
            pass.pollOnce()
            repeat(128) { i ->
                pending.add(entry(i+2));p.now+=2000;val got=pass.pollOnce()
                assertTrue(got.visited<=16);assertTrue(got.recoverAttempts<=1)
                if(got.recoverAttempts==1)assertEquals(if(p.calls.last().second==old.logicalId)0 else 1,got.recovered)
            }
            val oldCalls=p.calls.filter { it.second==old.logicalId }
            assertTrue(oldCalls.size>2);assertEquals(setOf(0,1),oldCalls.map { it.third }.toSet())
            assertTrue(p.calls.any { it.second!=old.logicalId });assertTrue(pending.contains(old))
            for(index in 0..1) {
                val times=oldCalls.filter { it.third==index }.map { it.first }
                for(i in 1 until times.size) {
                    val delay=(2000L shl (i-1).coerceAtMost(5)).coerceAtMost(60000)
                    assertTrue(times[i]-times[i-1]>=delay)
                }
            }
        }
    }

    @Test fun advisorySignalClearsOnlyQuietCellsNotRotationFenceOrGlobalCooldown() {
        val p=Port();p.rows=listOf(entry(1),entry(2));p.indices={ listOf(0,1) }
        NativeDmDeliveryPass(p) { p.now }.use { pass ->
            pass.pollOnce();p.now=1000;repeat(100) { pass.signal() }
            assertEquals(0,pass.pollOnce().recoverAttempts);assertEquals(0,cells(pass))
            p.rows=listOf(entry(1),entry(2),entry(3));p.now=2000
            assertEquals(1,pass.pollOnce().recoverAttempts);assertEquals(id(2),p.calls.last().second)
            p.now=4000;pass.signal();pass.pollOnce()
            assertEquals(id(1) to 1,p.calls.last().let { it.second to it.third })
        }
        val one=Port();one.rows=listOf(entry(1))
        NativeDmDeliveryPass(one) { one.now }.use { pass ->
            pass.pollOnce();one.now=2000;pass.pollOnce() // Next UNKNOWN would normally wait until 6000.
            one.now=3000;pass.signal();assertEquals(0,pass.pollOnce().recoverAttempts)
            one.now=4000;assertEquals(1,pass.pollOnce().recoverAttempts)
            assertEquals(listOf(0L,2000L,4000L),one.calls.map { it.first })
        }
    }

    @Test fun signalDuringHeldFalseReplySurvivesBusyCallAndClearsTheNewDelayNextPass() {
        val p=Port();p.rows=listOf(entry(1));val pass=NativeDmDeliveryPass(p) { p.now }
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val pool=Executors.newSingleThreadExecutor()
        try {
            pass.pollOnce();p.now=2000;pass.pollOnce();p.now=6000
            p.body={ _,_->entered.countDown();check(release.await(5,TimeUnit.SECONDS));false }
            val held=pool.submit<Result> { pass.pollOnce() };assertTrue(entered.await(5,TimeUnit.SECONDS))
            repeat(100) { pass.signal() };assertEquals(Result(Stop.BUSY),pass.pollOnce())
            release.countDown();assertEquals(0,held.get(5,TimeUnit.SECONDS).recovered)
            p.body={ _,_->false };p.now=8000;assertEquals(1,pass.pollOnce().recoverAttempts)
            p.now=10000;assertEquals(1,pass.pollOnce().recoverAttempts)
            p.now=12000;assertEquals(0,pass.pollOnce().recoverAttempts)
            p.now=14000;assertEquals(1,pass.pollOnce().recoverAttempts)
            assertEquals(listOf(0L,2000L,6000L,8000L,10000L,14000L),p.calls.map { it.first })
        } finally { release.countDown();pass.close();pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS)) }
    }

    @Test fun networkThrowDoesNotCreateOrIncreaseAnUnknownCell() {
        val p=Port();p.rows=listOf(entry(1))
        NativeDmDeliveryPass(p) { p.now }.use { pass ->
            pass.pollOnce();p.now=2000;pass.pollOnce();p.now=6000
            p.body={ _,_->throw DmV2TransportFailure("private detail") }
            val got=pass.pollOnce();assertEquals(Stop.RETRYABLE,got.stop);assertEquals(Problem.NETWORK,got.failure!!.problem)
            assertEquals(1,cells(pass));p.body={ _,_->false }
            p.now=7999;assertEquals(0,pass.pollOnce().recoverAttempts)
            p.now=8000;assertEquals(1,pass.pollOnce().recoverAttempts)
            p.now=14000;assertEquals(0,pass.pollOnce().recoverAttempts)
            p.now=16000;assertEquals(1,pass.pollOnce().recoverAttempts)
            assertEquals(listOf(0L,2000L,6000L,8000L,16000L),p.calls.map { it.first })
        }
        val empty=Port();empty.rows=listOf(entry(1));empty.body={ _,_->throw DmV2TransportFailure("private") }
        NativeDmDeliveryPass(empty) { empty.now }.use { pass ->
            assertEquals(Stop.RETRYABLE,pass.pollOnce().stop);assertEquals(0,cells(pass))
        }
    }

    @Test fun workerSignalsDoNotExpediteNetworkBackoffOrUnblockTerminalWithoutRetry() {
        Rig().use { r ->
            r.port.body={ _,_->throw DmV2TransportFailure("private") };r.worker.wake()
            repeat(3) { r.scheduler.runNext() }
            assertEquals(8000L,r.scheduler.active.single().at)
            val armed=r.scheduler.active.single()
            repeat(100) { assertTrue(r.worker.wake());assertFalse(r.worker.retry()) }
            assertSame(armed,r.scheduler.active.single());r.scheduler.until(7999);assertEquals(3,r.port.calls.size)
            r.scheduler.until(8000);assertEquals(listOf(0L,2000L,4000L,8000L),r.port.calls.map { it.first })
        }
        Rig().use { r ->
            r.port.body={ _,_->throw VaultException(VaultError.STALE) };r.worker.wake();r.scheduler.runNext()
            assertEquals(State.BLOCKED,r.worker.snapshot().state);assertFalse(r.worker.wake())
            r.pass.signal();assertTrue(r.scheduler.active.isEmpty());r.port.body={ _,_->false }
            assertTrue(r.worker.retry());r.scheduler.runNext();assertEquals(1,r.port.calls.size)
            r.scheduler.runNext();assertEquals(listOf(0L,2000L),r.port.calls.map { it.first })
        }
    }

    @Test fun targetAndSequencePruningRemovesDeadCellsBeforeTheirOldDueTime() {
        val p=Port();p.rows=listOf(entry(1))
        NativeDmDeliveryPass(p) { p.now }.use { pass ->
            pass.pollOnce();p.now=2000;pass.pollOnce();assertEquals(1,cells(pass))
            p.indices={ emptyList() };p.now=4000;assertEquals(0,pass.pollOnce().recoverAttempts);assertEquals(0,cells(pass))
            p.indices={ listOf(0) };p.now=5000;assertEquals(1,pass.pollOnce().recoverAttempts)
            p.now=7000;pass.pollOnce() // The restored cell now waits four seconds, until 11000.
            p.rows=emptyList();assertEquals(Stop.EMPTY,pass.pollOnce().stop);assertEquals(0,cells(pass))
            p.rows=listOf(entry(1));p.now=9000;assertEquals(1,pass.pollOnce().recoverAttempts)
        }
    }

    @Test fun cacheCapacityIs512By63AndCorruptScopeNeverCreatesExtraCells() {
        val p=Port();p.rows=(1..512).map { entry(it) };p.indices={ (0..62).toList() }
        NativeDmDeliveryPass(p) { p.now }.use { pass ->
            repeat(512*63) { assertEquals(1,pass.pollOnce().recoverAttempts);p.now+=2000 }
            assertEquals(512*63,cells(pass))
            p.rows=listOf(entry(513));p.indices={ listOf(62) };pass.pollOnce();assertEquals(1,cells(pass))
            p.indices={ listOf(63) };p.now+=2000
            assertEquals(Problem.PROTOCOL,pass.pollOnce().failure!!.problem);assertEquals(1,cells(pass))
            p.rows=listOf(DmDeliveryEntry(0,id(513)))
            assertEquals(Problem.PROTOCOL,pass.pollOnce().failure!!.problem);assertEquals(1,cells(pass))
            p.rows=emptyList();assertEquals(Stop.EMPTY,pass.pollOnce().stop);assertEquals(0,cells(pass))
        }
    }

    @Test fun clockOriginChangesClearUnknownCellsAndUseConservativeGlobalReanchorWithoutOverflow() {
        val p=Port();p.rows=listOf(entry(1))
        NativeDmDeliveryPass(p) { p.now }.use { pass ->
            for(time in listOf(0L,2000L,6000L,14000L,30000L,62000L)) { p.now=time;pass.pollOnce() }
            p.now=100;assertEquals(0,pass.pollOnce().recoverAttempts);assertEquals(0,cells(pass))
            p.now=2099;assertEquals(0,pass.pollOnce().recoverAttempts);p.now=2100;assertEquals(1,pass.pollOnce().recoverAttempts)
            p.now=-1;assertEquals(Problem.CLOCK,pass.pollOnce().failure!!.problem);assertEquals(0,cells(pass))
            p.now=0;assertEquals(0,pass.pollOnce().recoverAttempts)
            p.now=2000;assertEquals(1,pass.pollOnce().recoverAttempts)
        }
        p.now=Long.MAX_VALUE-2000
        NativeDmDeliveryPass(p) { p.now }.use { pass ->
            pass.pollOnce();p.now=Long.MAX_VALUE;assertEquals(1,pass.pollOnce().recoverAttempts)
            pass.signal();assertEquals(0,pass.pollOnce().recoverAttempts) // Signal cannot overflow/erase global cooldown.
            p.now=0;assertEquals(0,pass.pollOnce().recoverAttempts);p.now=2000;assertEquals(1,pass.pollOnce().recoverAttempts)
        }
    }

    @Test fun trueRemovesOnlyItsQuietCellWithoutClearingDurableQueueOrClaimingUnknownProof() {
        val p=Port();p.rows=listOf(entry(1))
        NativeDmDeliveryPass(p) { p.now }.use { pass ->
            assertEquals(0,pass.pollOnce().recovered);assertEquals(1,cells(pass))
            p.now=2000;p.body={ _,_->true };val got=pass.pollOnce()
            assertEquals(1,got.recovered);assertEquals(0,cells(pass));assertEquals(listOf(entry(1)),p.rows)
            p.now=4000;p.body={ _,_->false };assertEquals(0,pass.pollOnce().recovered)
            assertEquals(1,cells(pass));p.now=6000;assertEquals(1,pass.pollOnce().recoverAttempts)
        }
    }

    @Test fun closeDuringHeldReplySuppressesLateMetadataAndNeverClosesBorrowedPort() {
        for(proof in listOf(false,true)) {
            val r=Rig();val entered=CountDownLatch(1);val release=CountDownLatch(1);val pool=Executors.newSingleThreadExecutor()
            try {
                r.port.body={ _,_->entered.countDown();check(release.await(5,TimeUnit.SECONDS));proof }
                r.worker.wake();val running=pool.submit { r.scheduler.runNext() }
                assertTrue(entered.await(5,TimeUnit.SECONDS));r.worker.wake();r.close()
                release.countDown();running.get(5,TimeUnit.SECONDS)
                assertEquals(State.CLOSED,r.worker.snapshot().state);assertNull(r.worker.snapshot().lastResult)
                assertTrue(r.observed.isEmpty());assertEquals(0,cells(r.pass))
                assertEquals(Result(Stop.CANCELLED),r.pass.pollOnce());assertEquals(0,r.port.closes.get())
                assertFalse(r.worker.wake());assertFalse(r.worker.retry());assertTrue(r.scheduler.active.isEmpty())
            } finally { release.countDown();r.close();pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS)) }
        }
    }
}
