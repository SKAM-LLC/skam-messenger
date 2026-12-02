package com.skammessenger.history

import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import com.skammessenger.ratchet.*

/** Closed-app notifications. While an account is open, its phone keeps the native push
 * route of this installation's latest token registered with the server (an unknown outcome is finished with the same request
 * first, NativeDmTextAccountSession.synchronizePushToken), so the server can wake this device with a sealed hint when the app
 * is closed; the hints retained meanwhile wake the lanes. A server with native push off refuses: the lane stops until the next
 * open or a new token. The token and keys never leave native code. */
internal interface NativePushPort {
    /** The registration stage reached: APPLIED, PENDING, CONFLICT, or null while this installation has no token. */
    fun register():String?
    /** Wakes the lanes for the retained hints that are this account's; how many there were. */
    fun wakeQueued():Int
}
internal class NativePushPass(private val port:NativePushPort):Closeable {
    enum class Stop { READY, BUSY, CANCELLED, RETRYABLE, BLOCKED }
    enum class Problem { NETWORK, REFUSED, CONFLICT, STORAGE, INTERNAL }
    data class Result(val stop:Stop,val stage:String?=null,val hints:Int=0,val problem:Problem?=null,val vaultError:VaultError?=null)
    private val closed=AtomicBoolean(false)
    private val busy=AtomicBoolean(false)
    fun pollOnce():Result {
        if(closed.get())return Result(Stop.CANCELLED)
        if(!busy.compareAndSet(false,true))return Result(Stop.BUSY)
        try {
            // The retained hints first: local, and the reason the person opened the app. A queue that cannot be read must not
            // cost the account its route: the registration runs anyway, and the worse outcome is reported.
            var hints=0;var hintFailure:Exception?=null
            try { hints=port.wakeQueued() } catch(error:Exception) { hintFailure=error }
            if(closed.get())return Result(Stop.CANCELLED)
            val stage=try { port.register() } catch(error:Exception) { return failure(error,hints) }
            if(closed.get())return Result(Stop.CANCELLED)
            hintFailure?.let { return failure(it,hints).copy(stage=stage) }
            return when(stage) {
                "CONFLICT"->Result(Stop.BLOCKED,stage,hints,Problem.CONFLICT)
                "PENDING"->Result(Stop.RETRYABLE,stage,hints,Problem.NETWORK)
                else->Result(Stop.READY,stage,hints)
            }
        } finally { busy.set(false) }
    }
    private fun failure(error:Exception,hints:Int):Result = when {
        closed.get()->Result(Stop.CANCELLED,hints=hints)
        error is DmV2TransportFailure->Result(Stop.RETRYABLE,hints=hints,problem=Problem.NETWORK)
        error is DmV2Refusal->Result(Stop.BLOCKED,hints=hints,problem=Problem.REFUSED)
        error is VaultException && error.code==VaultError.CONFLICT->Result(Stop.BLOCKED,hints=hints,problem=Problem.CONFLICT,vaultError=error.code)
        error is VaultException->Result(Stop.BLOCKED,hints=hints,problem=Problem.STORAGE,vaultError=error.code)
        else->Result(Stop.BLOCKED,hints=hints,problem=Problem.INTERNAL)
    }
    override fun close() { closed.set(true) }
}

/** One pass at open and at each signal (a new installation token, a retained hint); a lost reply is retried with backoff.
 * A refusal or a conflict stops the lane until the next new token; a retained hint only wakes a lane that runs. */
internal class NativePushWorker(
    pass:NativePushPass,
    scheduler:NativeDmWorkScheduler,
    onResult:(NativePushPass.Result)->Unit={},
    private val nativeRecord:NativeAccountEntryCloseCapture.Record?=null,
    nativeLoopRecord:NativeAccountEntryCloseCapture.Record?=null,
    private val nativeCreator:NativePushPort?=null,
    private val nativeScheduler:NativeAccountEntryObservedScheduler?=null,
):Closeable {
    init {nativeRecord?.retain(this)}
    private val tokens=AtomicLong()
    @Volatile private var passTokens=0L
    private val loop=NativeDmWorkerLoop(pass,{ passTokens=tokens.get();pass.pollOnce() },{ result ->
        when(result.stop) {
            NativePushPass.Stop.READY->NativeDmWorkerLoop.Decision.IDLE
            NativePushPass.Stop.BUSY->NativeDmWorkerLoop.Decision.BUSY
            NativePushPass.Stop.RETRYABLE->NativeDmWorkerLoop.Decision.RETRY
            NativePushPass.Stop.BLOCKED,NativePushPass.Stop.CANCELLED->NativeDmWorkerLoop.Decision.BLOCK
        }
    },{ NativePushPass.Result(NativePushPass.Stop.BLOCKED,problem=NativePushPass.Problem.INTERNAL) },scheduler,{ result ->
        onResult(result)
        // A new token that came while a pass ran and the pass then stopped: try once more (the new token may settle it).
        if(result.stop==NativePushPass.Stop.BLOCKED && tokens.get()!=passTokens)retry()
    },nativeCloseRecord=nativeLoopRecord)
    fun snapshot()=loop.snapshot()
    fun wake():Boolean=loop.wake()
    fun retry():Boolean=loop.retry()
    /** A new token: look again, and after a stop try once more (it may settle what the old one could not). A retained hint:
     * look again only while the lane runs (a stopped lane is not retried hint by hint). */
    fun signal(kind:com.skammessenger.NativePushSignals.Kind):Boolean {
        if(kind!=com.skammessenger.NativePushSignals.Kind.TOKEN)return wake()
        tokens.incrementAndGet();return wake() || retry()
    }
    override fun close() {
        val receipt=nativeRecord
        if(receipt==null)loop.close() else receipt.firstClose {loop.close()}
    }
    /** Native-only observation of this exact physical executor, no wait on Main. */
    internal fun nativeSnapshot(expectedCreator:NativePushPort):NativeAccountEntryObservedScheduler.Snapshot {
        check(nativeCreator===expectedCreator) {"Requires exact Push creator"}
        return (nativeScheduler ?: error("Unobserved Push lane")).snapshot()
    }
    internal fun awaitNativeReturns(expectedCreator:NativePushPort,ms:Long):NativeAccountEntryObservedScheduler.Snapshot {
        check(nativeCreator===expectedCreator) {"Requires exact Push creator"}
        return (nativeScheduler ?: error("Unobserved Push lane")).awaitReturns(ms)
    }
    companion object {
        /** Native-only, inactive until the complete captured Session factory is
         * installed. The borrowed port selects no account or SDK authority. */
        internal fun createCaptured(port:NativePushPort,capture:NativeAccountEntryCloseCapture,
            drain:NativeAccountEntryScopeDrain,onResult:(NativePushPass.Result)->Unit={}):NativePushWorker =
            capture.producing {
                val receipt=capture.reserve()
                var loopReceipt:NativeAccountEntryCloseCapture.Record?=null
                var pass:NativePushPass?=null
                var scheduler:NativeAccountEntryObservedScheduler?=null
                var lane:NativePushWorker?=null
                try {
                    val producer=drain.producer(receipt,port)
                    producer.borrowed(port)
                    pass=NativePushPass(port);receipt.retain(pass)
                    scheduler=NativeAccountEntryObservedScheduler.singleThread("skam-native-push",port,port)
                    receipt.retain(scheduler)
                    val exactScheduler=scheduler
                    fun evidence(subject:Any)=drain.port(subject,port,NativeAccountEntryScopeDrain.Kind.WORKER,
                        {_,ms->exactScheduler.awaitReturns(ms).let {
                            NativeAccountEntryScopeDrain.Observation(it.returned,it.actors.failures)}},
                        {exactScheduler.snapshot().let {
                            NativeAccountEntryScopeDrain.Observation(it.returned,it.actors.failures)}})
                    producer.owned(pass,listOf(evidence(pass)))
                    producer.owned(scheduler,listOf(drain.workerPort(scheduler,port)))
                    loopReceipt=capture.reserve()
                    val loopProducer=drain.producer(loopReceipt,port)
                    loopProducer.borrowed(port)
                    lane=NativePushWorker(pass,scheduler,{result->exactScheduler.observeCallback {onResult(result)}},
                        receipt,loopReceipt,port,scheduler)
                    receipt.retain(lane)
                    producer.owned(lane,listOf(evidence(lane)))
                    loopProducer.owned(lane.loop,listOf(evidence(lane.loop)))
                    lane
                } catch(failure:Throwable) {
                    // No holder is published while construction can still acquire.
                    // Partial constructor references confer no external authority:
                    // this exact producer compensates its own returned acquisitions.
                    try {
                        val returned=lane
                        if(returned!=null)returned.close()
                        else receipt.firstClose {
                            val cleanup={NativeAccountEntryCloseCapture.closeAll(listOf(
                                {pass?.close();Unit},{scheduler?.close();Unit}))}
                            val loopRecord=loopReceipt
                            if(loopRecord==null)cleanup() else check(loopRecord.firstClose(cleanup)) {
                                "Lost exact constructing Push loop cleanup"
                            }
                        }
                    } catch(cleanup:Throwable) {
                        if(cleanup!==failure && failure.suppressed.none {it===cleanup})failure.addSuppressed(cleanup)
                    }
                    throw failure
                }
            }


        fun create(port:NativePushPort,onResult:(NativePushPass.Result)->Unit={}):NativePushWorker =
            NativePushWorker(NativePushPass(port),NativeDmWorkSchedulers.singleThread("skam-native-push"),onResult)
    }
}
