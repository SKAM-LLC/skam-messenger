package com.skammessenger.history

import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Must enqueue asynchronously, never call action inline before schedule returns. */
internal interface NativeDmWorkScheduler:Closeable {
    fun schedule(delayMs:Long,action:()->Unit):Closeable
}

/** Shared scheduling policy only: no identity, storage, encryption, ACK or admission decisions.
 * The typed borrowed pass remains the authority for all native progress. A terminal error blocks
 * only this loop; explicit retry never changes identity, storage or protocol authorization.
 */
internal class NativeDmWorkerLoop<R:Any>(
    private val pass:Closeable,
    private val poll:()->R,
    private val decision:(R)->Decision,
    private val internalFailure:()->R,
    private val scheduler:NativeDmWorkScheduler,
    private val onResult:(R)->Unit={},
    private val continuationDelayMs:Long=1000,
    /** For [Decision.REST]: how long the result says nothing can be done (kept within the continuation delay..60 s). */
    private val restDelayMs:(R)->Long={ 60_000L },
    private val nativeCloseRecord:NativeAccountEntryCloseCapture.Record?=null,
    private val nativeDomain:NativeAccountEntryScopeDrain.WorkerProducer?=null,
):Closeable {
    init {nativeCloseRecord?.retain(this);nativeDomain?.owned(this);require(continuationDelayMs in 1..60_000L)}
    /** [REST]: nothing can be done before a known time (the work waits on others, not on a failure): the loop looks again
     * then, and the first wake runs it at once, unlike a [RETRY] or [RESOURCE_WAIT] backoff. */
    /** [QUIET]: like [REST] (the result says when anything can be done; a wake runs it at once), but a quiet scan is no network
     * reply, so the failure streaks are kept as with [BUSY] (device profile 2026-10-15). */
    enum class Decision { IDLE, CONTINUE, BUSY, RETRY, RESOURCE_WAIT, BLOCK, REST, QUIET }
    enum class State { IDLE, SCHEDULED, RUNNING, BLOCKED, CLOSED }
    data class Snapshot<R:Any>(val state:State,val networkFailures:Int,val lastResult:R?)
    private val lock=Any()
    private var state=State.IDLE
    private var generation=0L
    private var scheduled:Closeable?=null
    private var dirty=false
    private var networkFailures=0
    private var resourceWaits=0
    private var lastResult:R?=null
    /** The scheduled run ends a [Decision.REST]: a wake brings it forward. */
    private var resting=false

    fun snapshot():Snapshot<R> =synchronized(lock) { Snapshot(state,networkFailures,lastResult) }
    fun wake():Boolean {
        var failure:R?=null
        val accepted=synchronized(lock) {
            when(state) {
                State.CLOSED,State.BLOCKED->false
                State.SCHEDULED,State.RUNNING->{
                    dirty=true
                    if(state==State.SCHEDULED && resting) { scheduled?.close();scheduled=null;failure=armLocked(0) }
                    true
                }
                State.IDLE->{ dirty=true;failure=armLocked(0);true }
            }
        }
        failure?.let(::notifyResult)
        return accepted
    }
    fun retry():Boolean {
        var failure:R?=null
        val accepted=synchronized(lock) {
            if(state!=State.BLOCKED)false
            else { networkFailures=0;resourceWaits=0;dirty=true;failure=armLocked(0);true }
        }
        failure?.let(::notifyResult)
        return accepted
    }
    /** The connection is back. A run waiting out a network backoff ([Decision.RETRY])
     * goes now and the streak restarts; a run in flight keeps its result, but its next network retry waits the first step
     * only. A [Decision.REST], a [Decision.RESOURCE_WAIT], a blocked or an idle loop is left as it is (a wake decides those). */
    fun expedite():Boolean {
        var failure:R?=null
        val accepted=synchronized(lock) {
            when {
                // resourceWaits>0: the scheduled run is a local capacity wait, which nothing expedites.
                state==State.SCHEDULED && !resting && networkFailures>0 && resourceWaits==0->{
                    scheduled?.close();scheduled=null;networkFailures=0;failure=armLocked(0);true
                }
                state==State.RUNNING && networkFailures>0->{ networkFailures=0;true }
                else->false
            }
        }
        failure?.let(::notifyResult)
        return accepted
    }
    /** Caller holds lock, including handle publication; an executor callback waits until it releases. */
    private fun armLocked(delayMs:Long,rest:Boolean=false):R? {
        val token=++generation
        state=State.SCHEDULED;resting=false
        return try {
            scheduled=scheduler.schedule(delayMs) { run(token) }
            resting=rest
            null
        } catch(_:Exception) {
            scheduled=null;state=State.BLOCKED;dirty=false
            internalFailure().also { lastResult=it }
        } catch(error:Error) {
            // Even a fatal scheduler failure must not claim a task exists when none was armed.
            ++generation;scheduled=null;state=State.BLOCKED;dirty=false;lastResult=internalFailure()
            throw error
        }
    }
    private fun run(token:Long) {
        val admitted=synchronized(lock) {
            if(state!=State.SCHEDULED || generation!=token)false
            else { scheduled=null;state=State.RUNNING;dirty=false;true }
        }
        if(!admitted)return
        var result:R?=null
        try {
            result=try { poll() } catch(_:Exception) { internalFailure() }
        } finally {
            // A fatal Error propagates, but cannot strand this worker in RUNNING or schedule a loop.
            finish(token,result)
        }
    }
    private fun finish(token:Long,result:R?) {
        var notification:R?=null
        synchronized(lock) {
            if(state!=State.RUNNING || generation!=token)return
            val got=result ?: internalFailure()
            lastResult=got;notification=got
            val decided=decision(got)
            val delay:Long?=when(decided) {
                Decision.IDLE->{ networkFailures=0;resourceWaits=0;if(dirty)continuationDelayMs else null }
                Decision.REST->{
                    networkFailures=0;resourceWaits=0
                    if(dirty)continuationDelayMs else restDelayMs(got).coerceIn(continuationDelayMs,60_000L)
                }
                Decision.CONTINUE->{ networkFailures=0;resourceWaits=0;continuationDelayMs }
                Decision.BUSY->continuationDelayMs
                Decision.QUIET->if(dirty)continuationDelayMs else restDelayMs(got).coerceIn(continuationDelayMs,60_000L)
                Decision.RETRY->{
                    resourceWaits=0;networkFailures=(networkFailures+1).coerceAtMost(7)
                    (1000L shl (networkFailures-1)).coerceAtLeast(continuationDelayMs).coerceAtMost(60_000L)
                }
                // Local capacity waiting is not a failed/successful network exchange. Its own
                // capped streak preserves network backoff accounting and cannot be expedited
                // by hints. The borrowed native pass rechecks authority and capacity each turn.
                Decision.RESOURCE_WAIT->{
                    resourceWaits=(resourceWaits+1).coerceAtMost(7)
                    (1000L shl (resourceWaits-1)).coerceAtLeast(continuationDelayMs).coerceAtMost(60_000L)
                }
                Decision.BLOCK->{
                    state=State.BLOCKED;dirty=false;null
                }
            }
            if(state!=State.BLOCKED) {
                if(delay==null) { state=State.IDLE;resting=false }
                else armLocked(delay,(decided==Decision.REST || decided==Decision.QUIET) && !dirty)?.let { notification=it }
            }
        }
        notification?.let(::notifyResult)
    }
    private fun notifyResult(result:R)=synchronized(lock) {
        if(state==State.CLOSED)return@synchronized
        // Serialize observer admission with close, so a late result cannot publish after close.
        // Observer must be brief and post UI work asynchronously; UI must check its account scope.
        // Reentrant close/wake from this trusted callback is permitted, no history lock is held.
        try { onResult(result) } catch(_:Exception) { /* Fixed typed result remains inspectable. */ }
        catch(error:Error) {
            // finish may have already armed a continuation. A fatal observer failure stops it;
            // cancellation cannot rewind the preceding native commit or close the borrowed runtime.
            if(state==State.CLOSED)throw error // An observer's reentrant close is terminal.
            ++generation;val handle=scheduled;scheduled=null
            state=State.BLOCKED;dirty=false;lastResult=internalFailure()
            try { handle?.close() } finally { throw error }
        }
    }
    /** Only the exact native first closer may consume these acquisitions. */
    private fun closeCaptured() {
        nativeCloseRecord!!.firstClose {
            var descriptionFailure:Throwable?=null
            val handle=synchronized(lock) {
                check(state!=State.CLOSED) {"Lost exact first native loop closer"}
                ++generation;state=State.CLOSED;dirty=false
                val exact=scheduled // Retain/describe BEFORE drop; preserve local cleanup on metadata fault.
                try {exact?.let {if(nativeDomain!=null)nativeDomain.owned(it) else nativeCloseRecord.retainClosing(it)}}
                catch(error:Throwable) {descriptionFailure=error}
                scheduled=null;exact
            }
            val failure=descriptionFailure
            if(failure!=null) {
                nativeWorkerCapturedCompensate(failure,listOf({handle?.close()},{pass.close()},{scheduler.close()}))
                throw failure
            }
            NativeAccountEntryCloseCapture.closeAll(listOf(
                {handle?.close();Unit},{pass.close()},{scheduler.close()}))
        }
    }

    override fun close() {
        if(nativeCloseRecord!=null) {closeCaptured();return}
        val handle=synchronized(lock) {
            if(state==State.CLOSED)return
            ++generation;state=State.CLOSED;dirty=false
            scheduled.also { scheduled=null }
        }
        try { handle?.close() } finally { try { pass.close() } finally { scheduler.close() } }
    }
}


/** Existing capture helper with identity-distinct cleanup faults; never a join. */
internal fun nativeWorkerCapturedCloseAll(actions:List<()->Unit>) {
    val seen=java.util.IdentityHashMap<Throwable,Boolean>()
    NativeAccountEntryCloseCapture.closeAll(actions.map {action->{
        try {action()} catch(error:Throwable) {if(seen.put(error,true)==null)throw error}
    }})
}
/** Preserve the production failure, independently attempt every locally owned cleanup. */
internal fun nativeWorkerCapturedCompensate(failure:Throwable,actions:List<()->Unit>) {
    actions.forEach {action->
        try {action()} catch(cleanup:Throwable) {
            if(cleanup!==failure && failure.suppressed.none {it===cleanup})failure.addSuppressed(cleanup)
        }
    }
}

internal object NativeDmWorkSchedulers {
    /** Shutdown does not interrupt an admitted runtime call; the caller owns the runtime itself. */
    fun singleThread(name:String):NativeDmWorkScheduler {
        val executor=Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task,name).also { it.isDaemon=true }
        }
        return object:NativeDmWorkScheduler {
            override fun schedule(delayMs:Long,action:()->Unit):Closeable {
                require(delayMs in 0..60_000)
                val future=executor.schedule({ action() },delayMs,TimeUnit.MILLISECONDS)
                return Closeable { future.cancel(false) }
            }
            override fun close() { executor.shutdown() }
        }
    }
}
