package com.skammessenger.history

import android.os.Looper
import android.os.SystemClock
import com.skammessenger.ratchet.*
import java.io.Closeable
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/** Trusted native port only. Receive/ACK admission and durable state belong to the runtime. */
internal interface NativeDmTextIncomingPort {
    fun pendingTextAcks():List<DmAckEntry>
    fun acknowledgeText(key:String):Long
    /** Several acks in one request: per key its msgId or what [acknowledgeText] would have thrown. One by one by default. */
    fun acknowledgeTexts(keys:List<String>):List<Result<Long>> = keys.map { runCatching { acknowledgeText(it) } }
    fun fetchTextPage(limit:Int):List<IncomingEnvelope>
    /** [sender]'s own waiting envelopes first; empty here by default. */
    fun fetchTextPageFrom(sender:String,limit:Int):List<IncomingEnvelope> = emptyList()
    /** The page after [after], a pass-local msgId (never durable), read only past group controls still waiting for a roster. */
    fun fetchTextPage(limit:Int,after:Long):List<IncomingEnvelope> =
        if(after==0L)fetchTextPage(limit) else throw DmProtocolException("paging")
    fun receiveText(raw:IncomingEnvelope):NativeDmMessageFlow.ReceivedText
    /** A run of text envelopes in one commit (NativeDmMessageFlow.receiveTexts): results up to and including the first
     * failure. Null: not available here - one by one through [receiveText]. */
    fun receiveTexts(raws:List<IncomingEnvelope>):List<kotlin.Result<NativeDmMessageFlow.ReceivedText>>? = null
    /** A DM envelope the server routed as a group control: handled (then acknowledged like text) or waiting, never chat. */
    fun receiveGroupControl(raw:IncomingEnvelope):NativeDmMessageFlow.ReceivedControl = throw DmProtocolException("not_chat")
    /** Pins the newer roster that waiting controls of [groups] need; how many heads moved (none: no catch-up here). */
    fun catchUpGroupRosters(groups:Set<Long>):Int = 0
    /** The pass's end: acks the server confirmed and still held for a commit are recorded (NativeDmMessageFlow, plan step 4). */
    fun recordHeldAcks() {}
}

/** Explicit native sealed-custody lane. Omission disables this lane; no empty fallback implementation. */
internal interface NativeDmTextSealedPort {
    fun queuedLockedTexts():Int
    fun drainLockedTexts(limit:Int):List<NativeDmMessageFlow.ReceivedText>
}

/** Borrows an explicitly opened runtime; no provisioning, bridge or cutover admission. */
internal class NativeDmRuntimeTextIncomingPort(private val runtime:NativeDmRuntime):NativeDmTextIncomingPort,NativeDmTextSealedPort {
    override fun pendingTextAcks()=runtime.pendingTextAcks()
    override fun acknowledgeText(key:String)=runtime.acknowledgeText(key)
    override fun acknowledgeTexts(keys:List<String>)=runtime.acknowledgeTexts(keys)
    override fun fetchTextPage(limit:Int)=runtime.fetchTextPage(limit)
    override fun fetchTextPageFrom(sender:String,limit:Int)=runtime.fetchTextPageFrom(sender,limit)
    override fun fetchTextPage(limit:Int,after:Long)=runtime.fetchTextPage(limit,after)
    override fun receiveText(raw:IncomingEnvelope)=runtime.receiveText(raw)
    override fun receiveTexts(raws:List<IncomingEnvelope>)=runtime.receiveTexts(raws)
    override fun receiveGroupControl(raw:IncomingEnvelope)=runtime.receiveGroupControl(raw)
    override fun catchUpGroupRosters(groups:Set<Long>)=runtime.catchUpGroupRosters(groups)
    override fun recordHeldAcks()=runtime.recordHeldAcks()
    override fun queuedLockedTexts()=runtime.queuedLockedTexts()
    override fun drainLockedTexts(limit:Int)=runtime.drainLockedTexts(limit)
}

/** One explicit shadow poll, off UI. No scheduler, durable cursor, background retry or runtime ownership.
 * Group controls the server routed to this device are handled in queue order like text; one still waiting for its roster
 * is left queued and read past (within a pass, and from where the last pass stopped inside such a run), never blocking.
 * close() cancels progression, not an already admitted runtime call or its durable commit. In particular,
 * an ACK already in flight may become CONFIRMED even if this pass subsequently reports CANCELLED.
 * Time budgets bound admission of subsequent calls; a blocking native/network call can overrun them.
 */
internal class NativeDmTextIncomingCoordinator(
    private val port:NativeDmTextIncomingPort,
    private val sealedPort:NativeDmTextSealedPort?=null,
    private val clock:()->Long=SystemClock::elapsedRealtime,
):Closeable {
    /** Keep the previous positional clock constructor; sealed custody remains an explicit opt-in. */
    constructor(port:NativeDmTextIncomingPort,clock:()->Long):this(port,null,clock)
    /** A pass takes up to a thousand (25 before), in pages
     * of up to [NativeDmMessageFlow.MAX_PAGE] and runs of [RUN] in one commit each. */
    data class Budget(val maxAcks:Int=1000,val maxReceives:Int=1000,val timeMs:Long=15_000,val maxDrainAttempts:Int=16,
                      val maxPages:Int=40) {
        init { require(maxAcks in 0..1000 && maxReceives in 0..1000 && timeMs in 1..60_000 && maxDrainAttempts in 0..32 && maxPages in 2..80) }
    }
    enum class Stop { EMPTY, PAGE_COMPLETE, BUSY, CANCELLED, BUDGET, BLOCKED, RETRYABLE }
    enum class Stage { PENDING, DRAIN, FETCH, RECEIVE, ACK }
    enum class Problem { NETWORK, PROTOCOL, CONTENT, IDENTITY, BUNDLE, AUTHORIZATION, REFUSED, STORAGE, CAPACITY, BATCH, INTERNAL }
    data class Failure(val stage:Stage,val msgId:Long?,val problem:Problem,val vaultError:VaultError?=null)
    /** Public routing metadata only; no body, ciphertext, signature or exception text. */
    data class Committed(val msgId:Long,val route:DmChatRoute,val recordId:String,
                         val duplicateEnvelope:Boolean,val duplicateLogical:Boolean)
    /** [textControls]: envelopes on the ordinary DM route handled without a chat row (a group root from another device of this
     * account, a key share or invitation refused there). */
    data class Result(val stop:Stop,val committed:List<Committed> = emptyList(),val pendingReads:Int=0,
                      val fetchCalls:Int=0,val receiveAttempts:Int=0,val ackAttempts:Int=0,
                      val ackConfirmed:Int=0,val failure:Failure?=null,
                      val drainCalls:Int=0,val drainedTexts:Int=0,val sealedRemaining:Boolean?=null,
                      val controls:Int=0,val waitingControls:Int=0,val ackGone:Int=0,val rosterCatchUps:Int=0,val textControls:Int=0)
    private val running=AtomicBoolean(false)
    /** Where reading may continue past the run of waiting controls behind the queue head (memory only; the head is always read
     * first). It only grows - every row below it was read by an earlier pass - except that every [RESCAN_MS] a pass reads the
     * whole run again, since a roster pinned meanwhile can make part of it actionable. */
    @Volatile private var resumeAfter=0L
    @Volatile private var rescannedAt:Long?=null
    /** When this coordinator last asked to pin a newer roster for a group with waiting controls (memory only). */
    private val catchUps=HashMap<Long,Long>()
    private val cancelled=AtomicBoolean(false)

    override fun close() { cancelled.set(true);ackLane.shutdown() }
    /** A run's acks go out here while the next run is received - the
     * phone's work and the server's round trip at once. One request in flight; a pass waits for it before it ends. */
    private val ackLane=java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r,"skam-dm-incoming-acks").apply { isDaemon=true } }
    private companion object { const val RESCAN_MS=300_000L;const val CATCH_UP_MS=60_000L
        /** Text envelopes received in one commit (and acknowledged together right after it). */
        const val RUN=100 }

    fun pollOnce(budget:Budget=Budget()):Result {
        check(Looper.myLooper()!=Looper.getMainLooper()) { "Native incoming work must run off the UI thread" }
        if(cancelled.get())return Result(Stop.CANCELLED)
        if(!running.compareAndSet(false,true))return Result(Stop.BUSY)
        try { return pass(budget) } finally { running.set(false) }
    }
    private fun pass(budget:Budget):Result {
        val started=clock();val gcAtStart=IntakeClock.gc()
        val committed=ArrayList<Committed>()
        var pendingReads=0;var fetchCalls=0;var receives=0;var acks=0;var confirmed=0
        var drainCalls=0;var drainedTexts=0;var sealedRemaining:Boolean?=null;var controls=0;var waiting=0;var gone=0;var textControls=0
        var stage=Stage.PENDING;var msgId:Long?=null
        val waitingGroups=HashSet<Long>();var caughtUp=0
        // S23 2026-11-20 (170 messages from 10 accounts came at ~2 a second): where a pass spends its time.
        var fetchMs=0L;var receiveMs=0L;var ackMs=0L
        /** The run's acks in flight on [ackLane] with what was sent ([pass] settles it before it ends). */
        var lane:Pair<List<Pair<String,Long>>,java.util.concurrent.Future<List<kotlin.Result<Long>>>>?=null
        fun timed(add:(Long)->Unit,since:Long) { add(SystemClock.elapsedRealtime()-since) }
        fun resultOf(stop:Stop,failure:Failure?)=Result(stop,
            Collections.unmodifiableList(ArrayList(committed)),pendingReads,fetchCalls,receives,acks,confirmed,failure,drainCalls,drainedTexts,sealedRemaining,
            controls,waiting,gone,caughtUp,textControls)
        fun result(stop:Stop,failure:Failure?=null):Result {
            // A pass ending with a run's acks still in flight waits for them (their work is durable either way): never two
            // passes' acks at once.
            lane?.let { runCatching { it.second.get() } };lane=null
            // Plan step 4: the acks confirmed since the last run's commit are recorded now - the next pass must not send them again.
            runCatching { port.recordHeldAcks() }
            if(receives>0 || failure!=null) try { android.util.Log.w("SKAM",
            "incoming: pass $stop, $receives in ${clock()-started} ms (fetch $fetchMs, receive $receiveMs, ack $ackMs, $fetchCalls pages; ${IntakeClock.take()}${IntakeClock.gcSince(gcAtStart)})") } catch(_:Throwable) { }
            return resultOf(stop,failure) }
        /** The end of the queue: controls that wait for a roster this device pinned an older revision of ask for the newer one
         * (once a minute per group); when a head moved, the next pass reads the run again from the head. */
        fun finished(stop:Stop):Result {
            val at=clock()
            val due=waitingGroups.filterTo(HashSet()) { group -> catchUps[group].let { it==null || at-it>=CATCH_UP_MS } }
            if(due.isEmpty() || cancelled.get())return result(stop)
            due.forEach { catchUps[it]=at }
            stage=Stage.FETCH;msgId=null
            caughtUp=port.catchUpGroupRosters(due)
            if(caughtUp<=0)return result(stop)
            resumeAfter=0L;rescannedAt=null
            return result(Stop.PAGE_COMPLETE)
        }
        fun stopped():Stop? = when {
            cancelled.get()->Stop.CANCELLED
            clock()-started>=budget.timeMs->Stop.BUDGET
            else->null
        }
        fun blocked(problem:Problem):Result {
            try { android.util.Log.w("SKAM","incoming: pass blocked at $stage, $problem") } catch(_:Throwable) { }
            return result(Stop.BLOCKED,Failure(stage,msgId,problem))
        }
        fun flushPending():Result? {
            // Re-read after each drained snapshot. A concurrently appended work item cannot be
            // discarded merely because the server already omits earlier acknowledged envelopes.
            while(true) {
                stopped()?.let { return result(it) }
                stage=Stage.PENDING;msgId=null
                pendingReads++
                val pending=port.pendingTextAcks()
                stopped()?.let { return result(it) }
                if(pending.size>DmAckQueueCodec.MAX_ENTRIES ||
                    pending.any { it.msgId !in 1..9007199254740991L } ||
                    pending.zipWithNext().any { (a,b)->a.msgId>=b.msgId } ||
                    pending.map { it.receiptKey }.toSet().size!=pending.size)return blocked(Problem.BATCH)
                if(pending.isEmpty())return null
                // The waiting acks go in requests of up to [RUN] (one round trip each, not one per message).
                for(chunk in pending.chunked(RUN)) {
                    stopped()?.let { return result(it) }
                    if(acks>=budget.maxAcks)return result(Stop.BUDGET)
                    val part=chunk.take(budget.maxAcks-acks)
                    stage=Stage.ACK;msgId=part.first().msgId;acks+=part.size
                    val outcomes=if(part.size==1)listOf(runCatching { port.acknowledgeText(part[0].receiptKey) })
                        else port.acknowledgeTexts(part.map { it.receiptKey })
                    if(outcomes.size!=part.size)return blocked(Problem.PROTOCOL)
                    for((n,outcome) in outcomes.withIndex()) {
                        val entry=part[n];msgId=entry.msgId
                        // An envelope the server no longer holds ends its work without a delivery and never stops the pass.
                        val got=outcome.getOrElse { e ->
                            if(e !is DmAckGone)throw e
                            if(e.msgId!=entry.msgId)return blocked(Problem.PROTOCOL)
                            gone++;null
                        } ?: continue
                        if(got==entry.msgId)confirmed++
                        if(got!=entry.msgId)return blocked(Problem.PROTOCOL)
                    }
                    stopped()?.let { return result(it) }
                }
                if(acks>=budget.maxAcks)return result(Stop.BUDGET)
            }
        }
        try {
            flushPending()?.let { return it }
            if(sealedPort!=null)while(true) {
                stopped()?.let { return result(it) }
                stage=Stage.DRAIN;msgId=null;sealedRemaining=null
                val queued=sealedPort.queuedLockedTexts()
                stopped()?.let { return result(it) }
                if(queued !in 0..VaultFormat.INBOX_ROWS)return blocked(Problem.BATCH)
                sealedRemaining=queued>0
                if(queued==0)break
                if(drainCalls>=budget.maxDrainAttempts || acks>=budget.maxAcks)return result(Stop.BUDGET)
                stopped()?.let { return result(it) }
                // Admit one row at a time: poison costs budget too, and an admitted FULL may overrun.
                // A returned receive result is not ACK authority; only the re-read durable queue is.
                sealedRemaining=null;drainCalls++
                val rows=sealedPort.drainLockedTexts(1)
                val valid=try {
                    if(rows.size>1)false else { drainedTexts+=rows.size;true }
                } finally { rows.forEach { it.wipe() } }
                stopped()?.let { return result(it) }
                if(!valid)return blocked(Problem.BATCH)
                flushPending()?.let { return it }
                // Empty poison output does not mean empty custody. Re-read the authoritative count.
            }
            stopped()?.let { return result(it) }
            if(acks>=budget.maxAcks || receives>=budget.maxReceives)return result(Stop.BUDGET)
            val limit=budget.maxReceives.coerceIn(1,NativeDmMessageFlow.MAX_PAGE)
            clock().let { at -> if(rescannedAt.let { it==null || at-it>=RESCAN_MS }) { resumeAfter=0L;rescannedAt=at } }
            var after=0L;var pages=0
            // S23 2026-11-20: a round trip per ack made a backlog crawl - a page's acks go in one request after its receives
            // (each committed receive is durable PENDING work until then; a pass cut short leaves it to the next pass).
            val toAck=ArrayList<Pair<String,Long>>()
            /** The answers to [sent], checked in order. */
            fun checkAcks(sent:List<Pair<String,Long>>,outcomes:List<kotlin.Result<Long>>):Result? {
                if(outcomes.size!=sent.size)return blocked(Problem.PROTOCOL)
                for((n,outcome) in outcomes.withIndex()) {
                    val expected=sent[n].second;msgId=expected
                    val got=outcome.getOrElse { e ->
                        if(e !is DmAckGone)throw e
                        if(e.msgId!=expected)return blocked(Problem.PROTOCOL)
                        gone++;null
                    } ?: continue
                    if(got!=expected)return blocked(Problem.PROTOCOL)
                    confirmed++
                }
                return null
            }
            /** The previous run's acks on [ackLane]: waited for, then checked as if sent here. */
            fun settleLane():Result? {
                val sending=lane ?: return null
                lane=null
                stage=Stage.ACK;msgId=null
                val waitAt=SystemClock.elapsedRealtime()
                val outcomes=try { sending.second.get() }
                    catch(e:java.util.concurrent.ExecutionException) { throw (e.cause as? Exception) ?: e }
                timed({ ackMs+=it },waitAt)
                return checkAcks(sending.first,outcomes)
            }
            fun flushAcks():Result? {
                settleLane()?.let { return it }
                if(toAck.isEmpty())return null
                stage=Stage.ACK;msgId=null
                val ackAt=SystemClock.elapsedRealtime()
                val sent=ArrayList(toAck);toAck.clear()
                val outcomes=port.acknowledgeTexts(sent.map { it.first })
                timed({ ackMs+=it },ackAt)
                return checkAcks(sent,outcomes)
            }
            /** A run's acks sent on [ackLane] while the next run is received (the previous run's settled first). */
            fun laneAcks():Result? {
                settleLane()?.let { return it }
                if(toAck.isEmpty())return null
                val sent=ArrayList(toAck);toAck.clear()
                lane=sent to ackLane.submit(java.util.concurrent.Callable { port.acknowledgeTexts(sent.map { it.first }) })
                return null
            }
            // With a chat open, the first page of a pass is that person's own waiting
            // envelopes when there are any (in their order, so the Olm chain stays in order); this pass ends with that page and
            // the next one asks again, until none are left - then the whole queue as before.
            val focus=NativeIntakeFocus.peer
            var focused=false
            while(true) {
                stage=Stage.FETCH;msgId=null;fetchCalls++;pages++
                val fetchAt=SystemClock.elapsedRealtime()
                val page=(if(pages==1 && focus!=null) port.fetchTextPageFrom(focus,limit).also { focused=it.isNotEmpty() }.takeIf { it.isNotEmpty() } else null)
                    ?: port.fetchTextPage(limit,after)
                timed({ fetchMs+=it },fetchAt)
                stopped()?.let { return result(it) }
                if(page.size>limit || page.any { it.msgId !in (after+1)..9007199254740991L } ||
                    page.zipWithNext().any { (a,b)->a.msgId>=b.msgId })return blocked(Problem.BATCH)
                if(page.isEmpty()) { resumeAfter=maxOf(resumeAfter,after);return finished(if(receives>0)Stop.PAGE_COMPLETE else Stop.EMPTY) }
                var parked=0
                var at=0
                while(at<page.size) {
                    stopped()?.let { return result(it) }
                    if(receives>=budget.maxReceives || acks>=budget.maxAcks) { flushAcks()?.let { return it };return result(Stop.BUDGET) }
                    // A chat opened meanwhile: this pass ends between runs, the next one starts with that chat (a moment, not a page).
                    if(!focused && at>0) NativeIntakeFocus.peer?.let { now -> if(now!=focus) { flushAcks()?.let { return it };return result(Stop.PAGE_COMPLETE) } }
                    // A run of text envelopes in one commit (up to the next group control, within the budget),
                    // acknowledged together right after it. One alone, or where this Android cannot batch, goes as before.
                    var end=at
                    val room=minOf(RUN,budget.maxReceives-receives,budget.maxAcks-acks)
                    while(end<page.size && page[end].purpose==null && end-at<room)end++
                    if(end-at>1) {
                        val run=page.subList(at,end)
                        stage=Stage.RECEIVE;msgId=run[0].msgId
                        val receiveAt=SystemClock.elapsedRealtime()
                        val got=IntakeClock.spot("run") { port.receiveTexts(run) }
                        // Empty: the first envelope needs its sender looked up first - it goes alone below.
                        if(got!=null && got.isNotEmpty()) {
                            timed({ receiveMs+=it },receiveAt)
                            if(got.size>run.size || got.dropLast(1).any { it.isFailure }) {
                                got.forEach { it.getOrNull()?.wipe() };return blocked(Problem.BATCH)
                            }
                            for((n,outcome) in got.withIndex()) {
                                val raw=run[n];msgId=raw.msgId;receives++
                                // A failure ends the run; those committed before it are PENDING work, acknowledged by a later pass.
                                val received=outcome.getOrElse { e -> throw e }
                                val receiptKey=try {
                                    if(received.isChat)committed.add(Committed(raw.msgId,received.route.copy(),received.recordId,
                                        received.duplicateEnvelope,received.duplicateLogical)) else textControls++
                                    if(received.isChat && !received.duplicateEnvelope && !received.duplicateLogical) { NativeChange.bump(received.route.chat)
                                        if(received.invite)NativeChange.invited(received.route.chat) }
                                    received.receiptKey
                                } finally { received.wipe() }
                                acks++;toAck.add(receiptKey to raw.msgId)
                            }
                            at+=got.size
                            laneAcks()?.let { return it }
                            try { Thread.sleep(3) } catch(_:InterruptedException) { Thread.currentThread().interrupt() }
                            continue
                        }
                    }
                    val raw=page[at++]
                    stage=Stage.RECEIVE;msgId=raw.msgId
                    receives++
                    val receiptKey=if(raw.purpose!=null) {
                        val control=port.receiveGroupControl(raw)
                        // Still waiting for its roster: not a receive and no ACK; the server keeps it for a later pass.
                        if(control.receiptKey==null) { receives--;waiting++;parked++;waitingGroups.add(raw.purpose.group);continue }
                        controls++;control.receiptKey
                    } else {
                        val receiveAt=SystemClock.elapsedRealtime()
                        val received=port.receiveText(raw)
                        timed({ receiveMs+=it },receiveAt)
                        try {
                            // A handled envelope that is not chat (a group key on the ordinary route, a group root from another
                            // device of this account) is acknowledged, never listed.
                            if(received.isChat)committed.add(Committed(raw.msgId,received.route.copy(),received.recordId,
                                received.duplicateEnvelope,received.duplicateLogical)) else textControls++
                            if(received.isChat && !received.duplicateEnvelope && !received.duplicateLogical) { NativeChange.bump(received.route.chat)
                                if(received.invite)NativeChange.invited(received.route.chat) }
                            received.receiptKey
                        } finally { received.wipe() }
                    }
                    // A committed receive interrupted here is resumed from its durable PENDING work.
                    stopped()?.let { return result(it) }
                    if(acks>=budget.maxAcks) { flushAcks()?.let { return it };return result(Stop.BUDGET) }
                    acks++;toAck.add(receiptKey to raw.msgId)
                    // S23 2026-11-20: back-to-back receives held the store's lock so the list could not read for 16 s of a
                    // burst - a moment between them lets it in (the store's monitor is not fair).
                    try { Thread.sleep(3) } catch(_:InterruptedException) { Thread.currentThread().interrupt() }
                }
                flushAcks()?.let { return it }
                stopped()?.let { return result(it) }
                // The open chat's page: no position in the whole queue is learned from it.
                if(focused) { try { android.util.Log.w("SKAM","incoming: the open chat first, ${page.size}") } catch(_:Throwable) { };return result(Stop.PAGE_COMPLETE) }
                // The end of the queue: every row up to here has been read.
                if(page.size<limit)resumeAfter=maxOf(resumeAfter,page.last().msgId)
                if(parked==0)return finished(Stop.PAGE_COMPLETE)
                if(page.size<limit)return finished(if(receives>0)Stop.PAGE_COMPLETE else Stop.EMPTY)
                // A full page held controls still waiting for their roster: read on past them. After the head page a pass
                // continues from where the previous one stopped inside such a run, so each pass reaches further.
                after=if(pages==1)maxOf(page.last().msgId,resumeAfter) else page.last().msgId
                resumeAfter=after
                stopped()?.let { return result(it) }
                if(pages>=budget.maxPages || acks>=budget.maxAcks || receives>=budget.maxReceives)return result(Stop.BUDGET)
            }
        } catch(e:Exception) {
            if(cancelled.get())return result(Stop.CANCELLED)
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
            // S23 2026-11-20 (10 accounts, 170 messages): the queue stopped at 120 and stayed - with nothing in the log. The
            // stage and the kind of failure only (no ids, text or keys).
            try { android.util.Log.w("SKAM","incoming: pass stopped at $stage, $problem, ${e.javaClass.simpleName} ${(e as? VaultException)?.code ?: ""}"+
                ((e as? DmV2Refusal ?: e as? DmV2TransportFailure)?.message?.take(60)?.let { " ($it)" } ?: "")) } catch(_:Throwable) { }
            return result(if(problem==Problem.NETWORK)Stop.RETRYABLE else Stop.BLOCKED,
                Failure(stage,msgId,problem,(e as? VaultException)?.code))
        }
    }
}
