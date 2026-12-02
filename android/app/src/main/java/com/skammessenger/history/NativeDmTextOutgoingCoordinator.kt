package com.skammessenger.history

import android.os.Looper
import android.os.SystemClock
import com.skammessenger.ratchet.*
import java.io.Closeable
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/** Trusted native port. Only the runtime can admit exact packets and commit admission receipts. */
internal interface NativeDmTextOutgoingPort {
    /** Links without the internet: the targets kept over the direct link, settled before any send (no server copy). */
    fun settleLinked():Int = 0
    fun pendingFanouts():List<DmSendEntry>
    fun submitFanout(logicalId:String,maxTargets:Int):NativeDmMessageFlow.FanoutSubmission
}

/** Borrowed runtime, never owns its account, lock, namespace or cutover decision. */
internal class NativeDmRuntimeTextOutgoingPort(private val runtime:NativeDmRuntime):NativeDmTextOutgoingPort {
    override fun settleLinked()=runtime.settleLinked()
    override fun pendingFanouts()=runtime.pendingFanouts()
    override fun submitFanout(logicalId:String,maxTargets:Int)=runtime.submitFanout(logicalId,maxTargets)
}

/** Finite shadow queue pass, off the UI thread; not wired to ordinary chats or a scheduler.
 * One target per runtime call lets cancellation/deadlines stop before the next network call.
 * An already admitted call may finish and commit after close(); neither close nor a failed reply
 * rewinds its durable journal. A blocking network call may overrun the admission time budget.
 */
internal class NativeDmTextOutgoingCoordinator(
    private val port:NativeDmTextOutgoingPort,
    private val clock:()->Long=SystemClock::elapsedRealtime,
):Closeable {
    data class Budget(val maxSubmissions:Int=25,val timeMs:Long=15_000) {
        init { require(maxSubmissions in 0..25 && timeMs in 1..60_000) }
    }
    /** [WAITING]: every queued fanout waits for its recipient devices (a full queue) for [Result.restMs] at most. */
    enum class Stop { EMPTY, BUSY, CANCELLED, BUDGET, BLOCKED, RETRYABLE, WAITING }
    enum class Stage { PENDING, SUBMIT }
    enum class Problem { NETWORK, PROTOCOL, CONTENT, IDENTITY, BUNDLE, AUTHORIZATION, REFUSED, STORAGE, CAPACITY, BATCH, INTERNAL }
    data class Failure(val stage:Stage,val logicalId:String?,val problem:Problem,val vaultError:VaultError?=null)
    /** Public progress only. Server admission never asserts recipient delivery or storage. [refusedTargets]: refused for
     * good by the server; the fanout is [settled] once no target is left to send. */
    data class Progress(val logicalId:String,val targetCount:Int,val admittedTargets:Int,val allAdmitted:Boolean,
                        val refusedTargets:Int=0,val settled:Boolean=allAdmitted)
    /** reportedNetworkAttempts excludes a throwing call whose outcome/attempt count is unknown. */
    data class Result(val stop:Stop,val progress:List<Progress> = emptyList(),val pendingReads:Int=0,
                      val submissionCalls:Int=0,val reportedNetworkAttempts:Int=0,
                      val failedSubmissionOutcomeUnknown:Boolean=false,val failure:Failure?=null,val restMs:Long=0)
    private val running=AtomicBoolean(false)
    /** Fanouts whose every unsent target waits for its device (a full recipient queue), until when on [clock] (memory only, across
     * passes): passed over without a runtime call until then, so the messages after them go on. */
    private val resting=HashMap<String,Long>()
    private val cancelled=AtomicBoolean(false)
    private val packetId=Regex("[A-Za-z0-9_-]{21}[AQgw]")
    private val safe=9007199254740991L

    override fun close() { cancelled.set(true) }
    fun pollOnce(budget:Budget=Budget()):Result {
        check(Looper.myLooper()!=Looper.getMainLooper()) { "Native outgoing work must run off the UI thread" }
        if(cancelled.get())return Result(Stop.CANCELLED)
        if(!running.compareAndSet(false,true))return Result(Stop.BUSY)
        try { return pass(budget) } finally { running.set(false) }
    }
    private fun pass(budget:Budget):Result {
        val started=clock()
        val progress=LinkedHashMap<String,Progress>()
        val completed=HashSet<String>()
        var reads=0;var submissions=0;var reportedAttempts=0
        var stage=Stage.PENDING;var logicalId:String?=null
        fun result(stop:Stop,failure:Failure?=null,unknown:Boolean=false,restMs:Long=0)=Result(stop,
            Collections.unmodifiableList(ArrayList(progress.values)),reads,submissions,reportedAttempts,unknown,failure,restMs)
        fun stopped():Stop? = when {
            cancelled.get()->Stop.CANCELLED
            clock()-started>=budget.timeMs->Stop.BUDGET
            else->null
        }
        fun blocked(problem:Problem)=result(Stop.BLOCKED,Failure(stage,logicalId,problem))
        // Copies the other phone kept over the direct link go nowhere else (links without the internet).
        runCatching { port.settleLinked() }
        try {
            while(true) {
                stopped()?.let { return result(it) }
                stage=Stage.PENDING;logicalId=null;reads++
                val pending=port.pendingFanouts()
                stopped()?.let { return result(it) }
                if(pending.size>DmSendQueueCodec.MAX_ENTRIES ||
                    pending.any { it.sequence !in 1..safe || !packetId.matches(it.logicalId) } ||
                    pending.zipWithNext().any { (a,b)->a.sequence>=b.sequence } ||
                    pending.map { it.logicalId }.toSet().size!=pending.size ||
                    pending.any { it.logicalId in completed })return blocked(Problem.BATCH)
                val at=clock()
                resting.keys.retainAll(pending.mapTo(HashSet()) { it.logicalId })
                val entry=pending.firstOrNull { (resting[it.logicalId] ?: at)<=at } ?: return if(pending.isEmpty())result(Stop.EMPTY)
                    // Everything queued waits for its devices: the lane rests until the first may go; a new message wakes it.
                    else result(Stop.WAITING,restMs=pending.minOf { resting.getValue(it.logicalId) }-at)
                if(submissions>=budget.maxSubmissions)return result(Stop.BUDGET)
                stage=Stage.SUBMIT;logicalId=entry.logicalId;submissions++
                val got=port.submitFanout(entry.logicalId,1)
                // Every admitted call can use at most one network attempt. Zero is legitimate
                // only when another runtime has already committed all of this fanout's targets.
                val prior=progress[entry.logicalId]
                // A target is settled when the server admitted it or refused it for good; an attempt settles one target, or the
                // server asked its device to wait (deferred). A fanout with targets left and none to try now rests for [waitMs].
                val settledTargets=got.admitted.size+got.refused
                val before=prior?.let { it.admittedTargets+it.refusedTargets } ?: 0
                if(got.logicalId!=entry.logicalId || got.targetCount !in 1..63 ||
                    got.admitted.size !in 0..got.targetCount || got.refused !in 0..got.targetCount || got.deferred !in 0..got.targetCount ||
                    settledTargets+got.deferred>got.targetCount || got.networkAttempts !in 0..1 ||
                    got.waitMs !in 0..DmV2SendRefusals.DEFER_MS || (got.deferred>0)!=(got.waitMs>0) ||
                    got.allAdmitted!=(got.admitted.size==got.targetCount) || got.settled!=(settledTargets==got.targetCount) ||
                    (got.networkAttempts==0 && !got.settled && got.deferred==0) ||
                    (settledTargets<got.networkAttempts && got.deferred==0) ||
                    (prior!=null && (got.targetCount!=prior.targetCount || settledTargets<before ||
                        (settledTargets<before+got.networkAttempts && got.deferred==0))))return blocked(Problem.PROTOCOL)
                reportedAttempts+=got.networkAttempts
                progress[entry.logicalId]=Progress(entry.logicalId,got.targetCount,got.admitted.size,got.allAdmitted,got.refused,got.settled)
                if(got.settled) { completed.add(entry.logicalId);resting.remove(entry.logicalId) }
                else if(got.networkAttempts==0)resting[entry.logicalId]=clock()+got.waitMs
                // Always rediscover durable pending work, never keep a stale in-memory cursor.
            }
        } catch(e:Exception) {
            if(cancelled.get())return result(Stop.CANCELLED,unknown=stage==Stage.SUBMIT)
            val problem=when(e) {
                is DmV2TransportFailure->Problem.NETWORK
                is DmV2Refusal->Problem.REFUSED
                is DmProtocolException->Problem.PROTOCOL
                is DmChatContentException->Problem.CONTENT
                is DeviceIdentityException->Problem.IDENTITY
                is DmV2BundleException->Problem.BUNDLE
                is EnrollmentException->Problem.AUTHORIZATION
                is VaultException->when(e.code) {
                    VaultError.LOCKED,VaultError.UNAVAILABLE,VaultError.WRONG_SCOPE,VaultError.STALE,VaultError.PROTECTED->Problem.AUTHORIZATION
                    VaultError.FULL->Problem.CAPACITY
                    else->Problem.STORAGE
                }
                else->Problem.INTERNAL
            }
            // A refusal for now backs off like the network; any other one stops the lane.
            val later=problem==Problem.NETWORK || e is DmV2Refusal && e.message in DmV2SendRefusals.TRANSIENT
            return result(if(later)Stop.RETRYABLE else Stop.BLOCKED,
                Failure(stage,logicalId,problem,(e as? VaultException)?.code),stage==Stage.SUBMIT)
        }
    }
}
