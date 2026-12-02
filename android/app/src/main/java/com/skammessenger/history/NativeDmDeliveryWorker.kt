package com.skammessenger.history

import com.skammessenger.ratchet.*
import java.io.Closeable
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/** Borrowed runtime boundary. true means a verified proof returned after the owner's FULL commit;
 * false is unknown. Neither this port nor the pass grants authority or owns durable cleanup.
 */
internal interface NativeDmDeliveryPort {
    fun pending():List<DmDeliveryEntry>
    fun targets(logicalId:String):List<Int>
    /** true is a committed local UNKNOWN stop, never a successful network reply. */
    fun settle(logicalId:String,index:Int):Boolean=false
    fun recover(logicalId:String,index:Int):Boolean
    fun recover(logicalId:String,index:Int,cancelled:()->Boolean):Boolean=recover(logicalId,index)
    /** How long ago the target was admitted (wall clock, ms), or null when it cannot be read. */
    fun ageMs(logicalId:String,index:Int):Long? = null
}

/** One synchronous native pass, with independent message/target rotation and at most one recovery.
 * UNKNOWN cells back off per target from 2 to 60 seconds, then 5 min, 15 min and
 * hourly. Any hint clears the short delays; a STORAGE_ACK hint (a recipient's device stored one of this account's messages)
 * also brings each long one forward, at most once every PULL_MS and newest message first, its failure count kept; another
 * target's confirmation never shortens a delay.
 * Cursor state is process-local scheduling metadata only. Cancellation cannot undo an admitted FULL
 * commit, but suppresses its result. close never closes the borrowed port/runtime.
 */
internal class NativeDmDeliveryPass(
    private val port:NativeDmDeliveryPort,
    private val clock:()->Long=BootClock::elapsed,
):Closeable {
    enum class Stop { EMPTY, WAIT, BUSY, CANCELLED, RETRYABLE, BLOCKED }
    enum class Stage { CLOCK, PENDING, TARGETS, SETTLE, RECOVER }
    enum class Problem { NETWORK, RATE_LIMIT, REFUSED, STORAGE, IDENTITY, PROTOCOL, ENROLLMENT, BUNDLE, CLOCK, INTERNAL }
    data class Failure(val stage:Stage,val problem:Problem,val vaultError:VaultError?=null)
    /** Counts only; no logical/device IDs, proofs, signatures, plaintext or exception text. */
    /** [restMs] (a quiet WAIT only): how long nothing in the finished round can be attempted - the earliest UNKNOWN delay
     * still to run, or [QUIET_EMPTY_MS] when no target has one; 0 when the round goes on. */
    data class Result(val stop:Stop,val pendingReads:Int=0,val visited:Int=0,val targetReads:Int=0,
        val recoverAttempts:Int=0,val recovered:Int=0,val failure:Failure?=null,val localStops:Int=0,val restMs:Long=0)
    private val closed=AtomicBoolean(false)
    private val busy=AtomicBoolean(false)
    private val signalled=AtomicBoolean(false)
    private var lastSequence=0L
    private var roundHighWater=0L
    private val lastTargets=HashMap<Long,Int>()
    /** [pulledAt]: when a STORAGE_ACK hint last brought this target forward (null: never); [hintRetried]: that pull's failed ask
     * got its one quick retry (retryAfterHint). */
    private data class UnknownRetry(val failures:Int,val since:Long,val delayMs:Long,val pulledAt:Long?=null,val hintRetried:Boolean=false)
    // Composite (sequence,index) keys: at most 512 buckets, each with at most 63 cells.
    private val unknownRetries=HashMap<Long,MutableMap<Int,UnknownRetry>>()
    private var lastObserved:Long?=null
    private var cooldownSince:Long?=null
    private var needsAnchor=false

    private class BadSnapshot:RuntimeException()
    private class BadClock:RuntimeException()
    private fun shape(ok:Boolean) { if(!ok)throw BadSnapshot() }
    private fun now():Long {
        val n=clock()
        if(n<0) { unknownRetries.clear();needsAnchor=true;lastObserved=null;throw BadClock() }
        val old=lastObserved
        // A new/noncomparable time origin cannot erase an earlier request's cooldown. It requires
        // two seconds of progress under the new origin; repeated backwards jumps remain conservative.
        if(needsAnchor || (old!=null && n<old)) { unknownRetries.clear();cooldownSince=n;needsAnchor=false }
        lastObserved=n
        return n
    }
    private fun cooling(n:Long):Boolean = cooldownSince?.let { n-it<CONTINUATION_MS } ?: false

    /** Advisory only. A signal admitted during a running call is consumed by the next pass. */
    fun signal() { if(!closed.get()) { signalled.set(true);signals++ } }
    private val ackSignalled=AtomicBoolean(false)
    /** A STORAGE_ACK hint: as [signal], and the long-waiting targets are asked again (see [pullLong]). */
    fun ackSignal() { if(!closed.get()) { ackSignalled.set(true);signal() } }
    // QA counts: what this lane did a minute - no ids, no content.
    @Volatile private var signals=0
    private var passes=0;private var recovers=0;private var recovered=0;private var reportAt=0L
    private fun report(n:Long,pending:Int) {
        if(!com.skammessenger.BuildConfig.QA_BUILD)return
        if(reportAt==0L) { reportAt=n;return }
        if(n-reportAt<60_000L)return
        val cells=unknownRetries.values.sumOf { it.size };val worst=unknownRetries.values.flatMap { it.values }.maxOfOrNull { it.failures } ?: 0
        runCatching { android.util.Log.w("SKAM","delivery: "+(n-reportAt)/1000+" s: "+passes+" passes, "+recovers+" asked, "+recovered+
            " confirmed, "+signals+" signals; "+pending+" messages waiting, "+cells+" targets backing off (most failures "+worst+")") }
        reportAt=n;passes=0;recovers=0;recovered=0;signals=0
    }
    private fun eligible(sequence:Long,index:Int,n:Long):Boolean {
        val cell=unknownRetries[sequence]?.get(index) ?: return true
        // Compare elapsed differences, never add a deadline that can overflow near Long.MAX_VALUE.
        return n>=cell.since && n-cell.since>=cell.delayMs
    }
    /** The earliest remaining UNKNOWN delay at [n], or null without a delay. */
    private fun earliestDue(n:Long):Long? {
        var best:Long?=null
        for(cells in unknownRetries.values)for(cell in cells.values) {
            val left=if(n>=cell.since)(cell.delayMs-(n-cell.since)).coerceAtLeast(0L) else cell.delayMs
            if(best==null || left<best)best=left
        }
        return best
    }
    /** [aged]: a target first seen silent in this pass's life whose message went out AGED_MS ago or more starts on the long
     * delays. */
    private fun unknown(sequence:Long,index:Int,n:Long,aged:Boolean=false) {
        val cells=unknownRetries.getOrPut(sequence) { HashMap() }
        val before=cells[index]?.failures ?: (if(aged)LONG_FAILURES-1 else 0)
        val failures=(before+1).coerceAtMost(LONG_FAILURES+2)
        cells[index]=UnknownRetry(failures,n,delayAfter(failures),cells[index]?.pulledAt,cells[index]?.hintRetried ?: false)
    }
    /** Review 2026-11-24: a long-waiting target a hint brought forward and whose ask failed - most likely the recipient's phone
     * stores its waiting messages oldest first and the newest, asked first, is not stored yet - is asked once more in
     * HINT_RETRY_MS before its count climbs (to 15 min, an hour); its count stays long, so a wake keeps the cell. Once a pull:
     * a dead phone's target gets at most these two asks every PULL_MS. False: not such a target (the usual ladder). */
    private fun retryAfterHint(sequence:Long,index:Int,n:Long):Boolean {
        val cell=unknownRetries[sequence]?.get(index) ?: return false
        if(cell.failures<LONG_FAILURES || cell.hintRetried || cell.pulledAt==null || n<cell.pulledAt || n-cell.pulledAt>=PULL_MS)return false
        unknownRetries.getValue(sequence)[index]=cell.copy(since=n,delayMs=HINT_RETRY_MS,hintRetried=true)
        return true
    }
    private fun delayAfter(failures:Int):Long = when {
        failures<=LONG_FAILURES-1 -> (CONTINUATION_MS shl (failures-1)).coerceAtMost(60_000L)
        failures==LONG_FAILURES -> 300_000L
        failures==LONG_FAILURES+1 -> 900_000L
        else -> 3_600_000L
    }
    /** Any hint: the short delays end now (a new message's targets are asked again at once). */
    private fun woken() {
        for(cells in unknownRetries.values)cells.values.removeAll { it.failures<LONG_FAILURES }
        unknownRetries.values.removeAll { it.isEmpty() }
    }
    /** A STORAGE_ACK hint's work: the pending messages newest first; each of their due targets is asked once before the round
     * goes on ([hintAsked]: sequence shl 6 or index). */
    private val hintQueue=ArrayDeque<Long>()
    private val hintAsked=HashSet<Long>()
    /** A STORAGE_ACK hint: what a recipient's device just stored is most likely among the newest messages - they are asked
     * first, newest first (a fresh message's tick, or a returning phone's, shows in seconds, not after a start's sweep of old
     * silent targets ahead of it in the round). Each long-waiting target not brought forward within PULL_MS is due now too,
     * its count kept; the others keep their delays and are passed over. */
    private fun hinted(n:Long,pending:List<DmDeliveryEntry>) {
        for(cells in unknownRetries.values) for(e in cells.entries) { val c=e.value
            if(c.failures>=LONG_FAILURES && (c.pulledAt==null || n<c.pulledAt || n-c.pulledAt>=PULL_MS))
                e.setValue(c.copy(since=n,delayMs=0L,pulledAt=n,hintRetried=false))
        }
        hintQueue.clear();hintAsked.clear()
        for(i in pending.indices.reversed())hintQueue.addLast(pending[i].sequence)
    }
    private fun pruneTargets(sequence:Long,targets:List<Int>) {
        val cells=unknownRetries[sequence] ?: return
        cells.keys.retainAll(targets.toSet())
        if(cells.isEmpty())unknownRetries.remove(sequence)
    }

    private fun pendingSnapshot():List<DmDeliveryEntry> {
        val source=port.pending()
        shape(source.size in 0..DmDeliveryQueueCodec.MAX_ENTRIES)
        val owned=ArrayList(source)
        shape(owned.size in 0..DmDeliveryQueueCodec.MAX_ENTRIES)
        var previous=0L
        val ids=HashSet<String>()
        for(entry in owned) {
            shape(entry.sequence in 1..SAFE && entry.sequence>previous &&
                ID.matches(entry.logicalId) && ids.add(entry.logicalId))
            previous=entry.sequence
        }
        return Collections.unmodifiableList(owned)
    }
    private fun targetSnapshot(logicalId:String):List<Int> {
        val source=port.targets(logicalId)
        shape(source.size in 0..63)
        val owned=ArrayList(source)
        shape(owned.size in 0..63)
        var previous=-1
        for(index in owned) { shape(index in 0..62 && index>previous);previous=index }
        return Collections.unmodifiableList(owned)
    }

    fun pollOnce():Result {
        if(closed.get())return Result(Stop.CANCELLED)
        if(!busy.compareAndSet(false,true))return Result(Stop.BUSY)
        var stage=Stage.CLOCK
        var pendingReads=0;var visited=0;var targetReads=0;var attempts=0;var localStops=0
        fun result(stop:Stop,recovered:Int=0,failure:Failure?=null)=
            Result(stop,pendingReads,visited,targetReads,attempts,recovered,failure,localStops)
        try {
            if(closed.get())return Result(Stop.CANCELLED)
            val started=now()
            val acked=ackSignalled.getAndSet(false)
            if(signalled.getAndSet(false) || acked)woken()
            stage=Stage.PENDING;pendingReads++
            val pending=pendingSnapshot()
            passes++;report(now(),pending.size)
            if(closed.get())return Result(Stop.CANCELLED)
            val sequences=pending.mapTo(HashSet<Long>()) { it.sequence }
            lastTargets.keys.retainAll(sequences);unknownRetries.keys.retainAll(sequences)
            if(pending.isEmpty()) { lastSequence=0;roundHighWater=0;return result(Stop.EMPTY) }
            if(acked)hinted(started,pending)
            stage=Stage.CLOCK
            if(cooling(now()))return result(Stop.WAIT)
            // A STORAGE_ACK hint's messages first, newest first, one target a pass, each due target once.
            while(hintQueue.isNotEmpty()) {
                val sequence=hintQueue.first()
                val entry=pending.firstOrNull { it.sequence==sequence }
                if(entry==null) { hintQueue.removeFirst();continue }
                if(closed.get())return Result(Stop.CANCELLED)
                stage=Stage.TARGETS;visited++;targetReads++
                val targets=targetSnapshot(entry.logicalId)
                val dueAt=now()
                val index=targets.firstOrNull { (sequence shl 6 or it.toLong()) !in hintAsked && eligible(sequence,it,dueAt) }
                if(index==null) { hintQueue.removeFirst();continue }
                hintAsked.add(sequence shl 6 or index.toLong())
                if(closed.get())return Result(Stop.CANCELLED)
                stage=Stage.SETTLE
                if(port.settle(entry.logicalId,index)) {
                    unknownRetries[sequence]?.remove(index);if(unknownRetries[sequence]?.isEmpty()==true)unknownRetries.remove(sequence)
                    localStops++;return result(Stop.WAIT)
                }
                if(closed.get())return Result(Stop.CANCELLED)
                stage=Stage.CLOCK
                val requestAt=now()
                if(cooling(requestAt)) { hintAsked.remove(sequence shl 6 or index.toLong());return result(Stop.WAIT) }
                stage=Stage.RECOVER;attempts++;recovers++
                val confirmed=try { port.recover(entry.logicalId,index) { closed.get() } }
                finally { lastTargets[sequence]=index;cooldownSince=requestAt }
                if(closed.get())return Result(Stop.CANCELLED)
                if(confirmed) {
                    this.recovered++
                    unknownRetries[sequence]?.remove(index);if(unknownRetries[sequence]?.isEmpty()==true)unknownRetries.remove(sequence)
                } else {
                    stage=Stage.CLOCK
                    val finishedAt=now()
                    if(closed.get())return Result(Stop.CANCELLED)
                    if(!retryAfterHint(sequence,index,finishedAt))unknown(sequence,index,finishedAt)
                }
                return result(Stop.WAIT,if(confirmed)1 else 0)
            }
            // A round has a fixed upper sequence. Later arrivals cannot extend its tail and
            // postpone wrap to an unresolved head. Removed tail entries finish the round too.
            if(roundHighWater==0L || pending.none { it.sequence>lastSequence && it.sequence<=roundHighWater }) {
                lastSequence=0;roundHighWater=pending.last().sequence
            }
            val start=pending.indexOfFirst { it.sequence>lastSequence }
            val end=pending.indexOfLast { it.sequence<=roundHighWater }
            // Finish at the fence even when every remaining target list is empty. The next
            // scheduled pass starts a new round; no repeated scans or second query in this pass.
            repeat(minOf(MAX_VISITED,end-start+1)) { offset ->
                if(closed.get())return Result(Stop.CANCELLED)
                val entry=pending[start+offset]
                stage=Stage.TARGETS;visited++;targetReads++
                val targets=targetSnapshot(entry.logicalId)
                if(closed.get())return Result(Stop.CANCELLED)
                pruneTargets(entry.sequence,targets)
                if(targets.isEmpty()) {
                    lastSequence=entry.sequence // Advance past unknown work, never delete it.
                } else {
                    stage=Stage.CLOCK
                    val admittedAt=now()
                    if(cooling(admittedAt))return result(Stop.WAIT)
                    val last=lastTargets[entry.sequence] ?: -1
                    val index=targets.firstOrNull { it>last && eligible(entry.sequence,it,admittedAt) }
                        ?: targets.firstOrNull { eligible(entry.sequence,it,admittedAt) }
                    if(index==null) {
                        lastSequence=entry.sequence // Quiet targets do not hold up the next message.
                    } else {
                        if(closed.get())return Result(Stop.CANCELLED)
                        stage=Stage.SETTLE
                        val settled=port.settle(entry.logicalId,index)
                        if(closed.get())return Result(Stop.CANCELLED)
                        if(settled) {
                            lastSequence=entry.sequence;lastTargets[entry.sequence]=index
                            unknownRetries[entry.sequence]?.remove(index)
                            if(unknownRetries[entry.sequence]?.isEmpty()==true)unknownRetries.remove(entry.sequence)
                            localStops++
                            return result(Stop.WAIT) // No HTTP reply: preserve the transport-failure streak.
                        }
                        stage=Stage.CLOCK
                        val requestAt=now()
                        if(cooling(requestAt))return result(Stop.WAIT)
                        if(closed.get())return Result(Stop.CANCELLED)
                        stage=Stage.RECOVER;attempts++
                        val recovered=try { port.recover(entry.logicalId,index) { closed.get() } }
                        finally {
                            // Even null, network loss or a fatal error consumed this scheduling turn.
                            lastSequence=entry.sequence;lastTargets[entry.sequence]=index;cooldownSince=requestAt
                        }
                        if(closed.get())return Result(Stop.CANCELLED)
                        recovers++
                        if(recovered) {
                            this.recovered++
                            unknownRetries[entry.sequence]?.remove(index)
                            if(unknownRetries[entry.sequence]?.isEmpty()==true)unknownRetries.remove(entry.sequence)
                        } else {
                            stage=Stage.CLOCK
                            val finishedAt=now() // UNKNOWN delay starts after the actual reply.
                            if(closed.get())return Result(Stop.CANCELLED)
                            val first=unknownRetries[entry.sequence]?.get(index)==null
                            val aged=first && (runCatching { port.ageMs(entry.logicalId,index) }.getOrNull() ?: 0L)>=AGED_MS
                            unknown(entry.sequence,index,finishedAt,aged)
                        }
                        return result(Stop.WAIT,if(recovered)1 else 0)
                    }
                }
            }
            // Device profile 2026-10-15 (Fold5): a finished round in which nothing was due rests until the earliest delay instead
            // of re-reading the vault every 2 s; a round that goes on (more entries after MAX_VISITED) keeps the 2 s pace.
            val quietRest=if(lastSequence>=roundHighWater)(earliestDue(now()) ?: QUIET_EMPTY_MS) else 0L
            return result(Stop.WAIT).copy(restMs=quietRest)
        } catch(e:Exception) {
            if(closed.get() || e is DmDeliveryCancelled)return Result(Stop.CANCELLED)
            val problem=when(e) {
                is BadClock->Problem.CLOCK
                is BadSnapshot,is DmProtocolException->Problem.PROTOCOL
                is DmV2TransportFailure->Problem.NETWORK
                is DmDeliveryRateLimited->Problem.RATE_LIMIT
                is DmV2Refusal->Problem.REFUSED
                is VaultException->Problem.STORAGE
                is DeviceIdentityException->Problem.IDENTITY
                is EnrollmentException->Problem.ENROLLMENT
                is DmV2BundleException->Problem.BUNDLE
                else->Problem.INTERNAL
            }
            return result(if(problem==Problem.NETWORK || problem==Problem.RATE_LIMIT)Stop.RETRYABLE else Stop.BLOCKED,
                failure=Failure(stage,problem,(e as? VaultException)?.code))
        } finally { busy.set(false) }
    }
    override fun close() { closed.set(true) }
    companion object {
        const val MAX_VISITED=16
        /** A quiet round with no UNKNOWN delay at all (nothing to attempt until a signal or new targets). */
        const val QUIET_EMPTY_MS=10_000L
        /** The failure count from which a target's delay is long (5 min and more; see delayAfter). */
        const val LONG_FAILURES=7
        /** A long delay is brought forward by a STORAGE_ACK hint at most this often (each target its own). */
        const val PULL_MS=600_000L
        /** A long-waiting target's second ask after a hint's failed one (see retryAfterHint). */
        const val HINT_RETRY_MS=30_000L
        /** A message this old whose target is still silent goes straight to the long delays (see unknown). */
        const val AGED_MS=120_000L
        const val CONTINUATION_MS=2000L
        private const val SAFE=9007199254740991L
        private val ID=Regex("[A-Za-z0-9_-]{21}[AQgw]")
    }
}

/** Explicit recovery lane only; no ordinary-v2 hook or runtime ownership. Signals cannot expedite
 * a scheduled retry, and the pass enforces cooldown even after explicit retry or an IDLE wake.
 */
internal class NativeDmDeliveryWorker(
    private val pass:NativeDmDeliveryPass,
    scheduler:NativeDmWorkScheduler,
    onResult:(NativeDmDeliveryPass.Result)->Unit={},
    private val nativeClose:NativeAccountEntryCloseCapture.Record?=null,
    private val nativeDomain:NativeAccountEntryScopeDrain.WorkerProducer?=null,
):Closeable {
    init {nativeDomain?.owned(this)}
    enum class State { IDLE, SCHEDULED, RUNNING, BLOCKED, CLOSED }
    data class Snapshot(val state:State,val networkFailures:Int,val lastResult:NativeDmDeliveryPass.Result?)
    private val loop=NativeDmWorkerLoop(pass,pass::pollOnce,{ result ->
        when(result.stop) {
            NativeDmDeliveryPass.Stop.EMPTY->NativeDmWorkerLoop.Decision.IDLE
            // A quiet-only scan is not a successful network reply. Continue scanning without
            // erasing the transport-failure streak; the shared BUSY decision preserves it.
            NativeDmDeliveryPass.Stop.WAIT->if(result.recoverAttempts!=0)NativeDmWorkerLoop.Decision.CONTINUE
                // A finished quiet round rests until its earliest delay (a wake runs it at once); the streak is kept as with BUSY.
                else if(result.restMs>NativeDmDeliveryPass.CONTINUATION_MS)NativeDmWorkerLoop.Decision.QUIET
                else NativeDmWorkerLoop.Decision.BUSY
            NativeDmDeliveryPass.Stop.BUSY->NativeDmWorkerLoop.Decision.BUSY
            NativeDmDeliveryPass.Stop.RETRYABLE->NativeDmWorkerLoop.Decision.RETRY
            NativeDmDeliveryPass.Stop.BLOCKED,NativeDmDeliveryPass.Stop.CANCELLED->NativeDmWorkerLoop.Decision.BLOCK
        }
    },{ NativeDmDeliveryPass.Result(NativeDmDeliveryPass.Stop.BLOCKED,
        failure=NativeDmDeliveryPass.Failure(NativeDmDeliveryPass.Stage.PENDING,NativeDmDeliveryPass.Problem.INTERNAL)) },
        scheduler,onResult,continuationDelayMs=NativeDmDeliveryPass.CONTINUATION_MS,restDelayMs={ it.restMs },
        nativeCloseRecord=nativeClose,nativeDomain=nativeDomain)
    fun snapshot():Snapshot {
        val got=loop.snapshot()
        return Snapshot(State.valueOf(got.state.name),got.networkFailures,got.lastResult)
    }
    fun wake():Boolean { pass.signal();return loop.wake() }
    /** A STORAGE_ACK hint: a recipient's device stored one of this account's messages. */
    fun ackHint():Boolean { pass.ackSignal();return loop.wake() }
    fun retry():Boolean { pass.signal();return loop.retry() }
    // The connection is back. Review 2026-11-24: as a storage-ack hint too - a hint
    // missed while offline is never sent again, so the long delays come forward here (each at most once every PULL_MS).
    fun expedite():Boolean { pass.ackSignal();return loop.expedite() }
    internal fun capturedBy(capture:NativeAccountEntryCloseCapture,runtime:NativeDmRuntime,drain:NativeAccountEntryScopeDrain):Boolean=
        nativeClose?.belongsTo(capture)==true && nativeDomain?.createdBy(runtime,drain)==true
    override fun close()=loop.close()
    companion object {
        /** Native-only producer. Borrow the exact runtime; this worker never owns it. */
        internal fun forRuntimeCaptured(runtime:NativeDmRuntime,capture:NativeAccountEntryCloseCapture,drain:NativeAccountEntryScopeDrain?=null,
            onResult:(NativeDmDeliveryPass.Result)->Unit={}):NativeDmDeliveryWorker {
            demand(runtime.capturedBy(capture),VaultError.UNAVAILABLE) // Foreign refuses BEFORE compensation.
            return capture.producing {
                val receipt=capture.reserve() // BEFORE any coordinator/pass/scheduler/worker producer.
                var pass:NativeDmDeliveryPass?=null;var scheduler:NativeDmWorkScheduler?=null
                var worker:NativeDmDeliveryWorker?=null
                try {
                    drain?.producer(receipt,runtime)?.borrowed(runtime) // Issuer before nested acquisition.
                    receipt.retain(runtime) // Borrowed exact ref, not a disposal grant.
                    val port=object:NativeDmDeliveryPort {
                        override fun pending()=runtime.pendingDeliveryFanouts()
                        override fun targets(logicalId:String)=runtime.pendingDeliveryTargets(logicalId)
                        override fun settle(logicalId:String,index:Int)=runtime.settleDeliveryRecovery(logicalId,index)!=null
                        override fun recover(logicalId:String,index:Int)=runtime.refreshDeliveryAck(logicalId,index)!=null
                        override fun recover(logicalId:String,index:Int,cancelled:()->Boolean)=
                            runtime.refreshDeliveryAck(logicalId,index) { !cancelled() }!=null
                        override fun ageMs(logicalId:String,index:Int)=runtime.deliveryAgeMs(logicalId,index)
                    }
                    receipt.retain(port)
                    val acquired=NativeDmDeliveryPass(port)
                    pass=acquired;receipt.retain(acquired)
                    val allocated=NativeAccountEntryObservedScheduler.singleThread("skam-dm-delivery",acquired,runtime)
                    scheduler=allocated;receipt.retain(allocated) // Explicit scheduler BEFORE Worker/Loop construction.
                    val domain=drain?.workerProducer(receipt,runtime,acquired,allocated)
                    domain?.let {it.owned(acquired);it.owned(allocated);listOf(port).forEach(it::owned)}
                    val result=NativeDmDeliveryWorker(acquired,allocated,{value->allocated.observeCallback {onResult(value)}},nativeClose=receipt,nativeDomain=domain)
                    worker=result;receipt.retain(result)
                    demand(runtime.capturedBy(capture),VaultError.UNAVAILABLE)
                    result
                } catch(failure:Throwable) {
                    nativeWorkerCapturedCompensate(failure,listOf({
                        val result=worker
                        if(result!=null)result.close() // Its loop owns the SAME first-close receipt.
                        else receipt.firstClose {
                            nativeWorkerCapturedCloseAll(listOf({pass?.close()},{scheduler?.close()}))
                        }
                    }))
                    throw failure
                }
            }
        }
        fun create(port:NativeDmDeliveryPort,onResult:(NativeDmDeliveryPass.Result)->Unit={}):NativeDmDeliveryWorker =
            NativeDmDeliveryWorker(NativeDmDeliveryPass(port),NativeDmWorkSchedulers.singleThread("skam-dm-delivery"),onResult)
        fun forRuntime(runtime:NativeDmRuntime,onResult:(NativeDmDeliveryPass.Result)->Unit={}):NativeDmDeliveryWorker =
            create(object:NativeDmDeliveryPort {
                override fun pending()=runtime.pendingDeliveryFanouts()
                override fun targets(logicalId:String)=runtime.pendingDeliveryTargets(logicalId)
                override fun settle(logicalId:String,index:Int)=runtime.settleDeliveryRecovery(logicalId,index)!=null
                override fun recover(logicalId:String,index:Int)=runtime.refreshDeliveryAck(logicalId,index)!=null
                override fun recover(logicalId:String,index:Int,cancelled:()->Boolean)=
                    runtime.refreshDeliveryAck(logicalId,index) { !cancelled() }!=null
            },onResult)
    }
}
