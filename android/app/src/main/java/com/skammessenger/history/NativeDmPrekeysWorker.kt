package com.skammessenger.history

import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import com.skammessenger.ratchet.*

/** Existing published-device key policy only. Never opens/enrolls/resets an account or signs UI data. */
internal interface NativeDmPrekeysPort { fun checkKeys():PrekeyCounters }
internal class NativeDmPrekeysPass(private val port:NativeDmPrekeysPort):Closeable {
    enum class Stop { READY, BUSY, CANCELLED, RETRYABLE, BLOCKED }
    enum class Problem { NETWORK, REFUSED, ENROLLMENT, STORAGE, PROTOCOL, INTERNAL }
    data class Result(val stop:Stop,val oneTimeKeys:Long?=null,val consumedRetained:Long?=null,
        val hasFallback:Boolean?=null,val problem:Problem?=null,val vaultError:VaultError?=null)
    private val closed=AtomicBoolean(false)
    private val busy=AtomicBoolean(false)
    fun pollOnce():Result {
        if(closed.get())return Result(Stop.CANCELLED)
        if(!busy.compareAndSet(false,true))return Result(Stop.BUSY)
        try {
            if(closed.get())return Result(Stop.CANCELLED)
            val counters=try { port.checkKeys() }
            catch(error:Exception) {
                if(closed.get())return Result(Stop.CANCELLED)
                return when(error) {
                    is DmV2TransportFailure -> Result(Stop.RETRYABLE,problem=Problem.NETWORK)
                    is DmV2Refusal -> Result(Stop.BLOCKED,problem=Problem.REFUSED)
                    is VaultException -> Result(Stop.BLOCKED,problem=Problem.STORAGE,vaultError=error.code)
                    is EnrollmentException,is IllegalStateException -> Result(Stop.BLOCKED,problem=Problem.ENROLLMENT)
                    else -> Result(Stop.BLOCKED,problem=Problem.INTERNAL)
                }
            }
            if(closed.get())return Result(Stop.CANCELLED)
            if(counters.oneTimeKeys !in 0..100 || counters.consumedRetained !in 0..9007199254740991L ||
                (counters.fallbackKeyId!=null && !KEY_ID.matches(counters.fallbackKeyId)))
                return Result(Stop.BLOCKED,problem=Problem.PROTOCOL)
            return Result(Stop.READY,counters.oneTimeKeys,counters.consumedRetained,counters.fallbackKeyId!=null)
        } finally { busy.set(false) }
    }
    override fun close() { closed.set(true) }
    companion object { private val KEY_ID=Regex("[A-Za-z0-9+/_-]{1,32}") }
}

/** One independent bounded check/publish pass. No periodic polling, no implicit enrollment,
 * no reset and no fallback rotation policy added here. A low-water hint only wakes a counters
 * request for the current published device; exact pending publications are owned by enrollment.
 */
internal class NativeDmPrekeysWorker(
    pass:NativeDmPrekeysPass,
    scheduler:NativeDmWorkScheduler,
    onResult:(NativeDmPrekeysPass.Result)->Unit={},
    private val nativeClose:NativeAccountEntryCloseCapture.Record?=null,
    private val nativeDomain:NativeAccountEntryScopeDrain.WorkerProducer?=null,
):Closeable {
    init {nativeDomain?.owned(this)}
    enum class State { IDLE, SCHEDULED, RUNNING, BLOCKED, CLOSED }
    data class Snapshot(val state:State,val networkFailures:Int,val lastResult:NativeDmPrekeysPass.Result?)
    private val loop=NativeDmWorkerLoop(pass,pass::pollOnce,{ result ->
        when(result.stop) {
            NativeDmPrekeysPass.Stop.READY->NativeDmWorkerLoop.Decision.IDLE
            NativeDmPrekeysPass.Stop.BUSY->NativeDmWorkerLoop.Decision.BUSY
            NativeDmPrekeysPass.Stop.RETRYABLE->NativeDmWorkerLoop.Decision.RETRY
            NativeDmPrekeysPass.Stop.BLOCKED,NativeDmPrekeysPass.Stop.CANCELLED->NativeDmWorkerLoop.Decision.BLOCK
        }
    },{ NativeDmPrekeysPass.Result(NativeDmPrekeysPass.Stop.BLOCKED,problem=NativeDmPrekeysPass.Problem.INTERNAL) },scheduler,onResult,nativeCloseRecord=nativeClose,nativeDomain=nativeDomain)
    fun snapshot():Snapshot {
        val got=loop.snapshot()
        return Snapshot(State.valueOf(got.state.name),got.networkFailures,got.lastResult)
    }
    fun wake()=loop.wake()
    fun retry()=loop.retry()
    fun expedite()=loop.expedite() // The connection is back.
    internal fun capturedBy(capture:NativeAccountEntryCloseCapture,runtime:NativeDmRuntime,drain:NativeAccountEntryScopeDrain):Boolean=
        nativeClose?.belongsTo(capture)==true && nativeDomain?.createdBy(runtime,drain)==true
    override fun close()=loop.close()
    companion object {
        /** Native-only producer. Borrow the exact runtime; this worker never owns it. */
        internal fun forRuntimeCaptured(runtime:NativeDmRuntime,capture:NativeAccountEntryCloseCapture,drain:NativeAccountEntryScopeDrain?=null,
            onResult:(NativeDmPrekeysPass.Result)->Unit={}):NativeDmPrekeysWorker {
            demand(runtime.capturedBy(capture),VaultError.UNAVAILABLE) // Foreign refuses BEFORE compensation.
            return capture.producing {
                val receipt=capture.reserve() // BEFORE any coordinator/pass/scheduler/worker producer.
                var pass:NativeDmPrekeysPass?=null;var scheduler:NativeDmWorkScheduler?=null
                var worker:NativeDmPrekeysWorker?=null
                try {
                    drain?.producer(receipt,runtime)?.borrowed(runtime) // Issuer before nested acquisition.
                    receipt.retain(runtime) // Borrowed exact ref, not a disposal grant.
                    val port=object:NativeDmPrekeysPort {
                        override fun checkKeys()=runtime.checkKeys()
                    }
                    receipt.retain(port)
                    val acquired=NativeDmPrekeysPass(port)
                    pass=acquired;receipt.retain(acquired)
                    val allocated=NativeAccountEntryObservedScheduler.singleThread("skam-dm-prekeys",acquired,runtime)
                    scheduler=allocated;receipt.retain(allocated) // Explicit scheduler BEFORE Worker/Loop construction.
                    val domain=drain?.workerProducer(receipt,runtime,acquired,allocated)
                    domain?.let {it.owned(acquired);it.owned(allocated);listOf(port).forEach(it::owned)}
                    val result=NativeDmPrekeysWorker(acquired,allocated,{value->allocated.observeCallback {onResult(value)}},nativeClose=receipt,nativeDomain=domain)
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
        fun create(port:NativeDmPrekeysPort,onResult:(NativeDmPrekeysPass.Result)->Unit={}):NativeDmPrekeysWorker =
            NativeDmPrekeysWorker(NativeDmPrekeysPass(port),NativeDmWorkSchedulers.singleThread("skam-dm-prekeys"),onResult)
        fun forRuntime(runtime:NativeDmRuntime)=create(object:NativeDmPrekeysPort {
            override fun checkKeys()=runtime.checkKeys()
        })
    }
}
