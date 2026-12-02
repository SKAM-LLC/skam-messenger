package com.skammessenger.history

import java.io.Closeable

/** The borrowed pass owns native admission, durable progress and typed errors. */
internal interface NativeDmOutgoingWorkerPass:Closeable {
    fun pollOnce():NativeDmTextOutgoingCoordinator.Result
}

/** Explicit shadow worker, never registered in JS or attached to ordinary app lifecycle.
 * Wake coalesces signals without bypassing backoff; a queue that only waits on recipient devices (a full queue) rests until
 * the first of them may go, and a wake (a new message) runs it at once. close prevents future passes/callbacks,
 * but an admitted native call can commit; the borrowed runtime is never closed by this worker.
 * Exact SUBMIT/CAPACITY/FULL waits use separate bounded resource backoff, not a terminal block.
 * Every retry re-enters the existing native source/history/capacity guards; no cross-lane callback.
 */
internal class NativeDmTextOutgoingWorker(
    pass:NativeDmOutgoingWorkerPass,
    scheduler:NativeDmWorkScheduler,
    onResult:(NativeDmTextOutgoingCoordinator.Result)->Unit={},
    private val nativeClose:NativeAccountEntryCloseCapture.Record?=null,
    private val nativeDomain:NativeAccountEntryScopeDrain.WorkerProducer?=null,
):Closeable {
    init {nativeDomain?.owned(this)}
    enum class State { IDLE, SCHEDULED, RUNNING, BLOCKED, CLOSED }
    data class Snapshot(val state:State,val networkFailures:Int,val lastResult:NativeDmTextOutgoingCoordinator.Result?)
    private val loop=NativeDmWorkerLoop(pass,pass::pollOnce,{ result ->
        when(result.stop) {
            NativeDmTextOutgoingCoordinator.Stop.EMPTY->NativeDmWorkerLoop.Decision.IDLE
            NativeDmTextOutgoingCoordinator.Stop.BUDGET->NativeDmWorkerLoop.Decision.CONTINUE
            NativeDmTextOutgoingCoordinator.Stop.BUSY->NativeDmWorkerLoop.Decision.BUSY
            NativeDmTextOutgoingCoordinator.Stop.RETRYABLE->NativeDmWorkerLoop.Decision.RETRY
            NativeDmTextOutgoingCoordinator.Stop.WAITING->NativeDmWorkerLoop.Decision.REST
            NativeDmTextOutgoingCoordinator.Stop.BLOCKED->if(
                result.failure?.stage==NativeDmTextOutgoingCoordinator.Stage.SUBMIT &&
                result.failure.problem==NativeDmTextOutgoingCoordinator.Problem.CAPACITY &&
                result.failure.vaultError==VaultError.FULL)NativeDmWorkerLoop.Decision.RESOURCE_WAIT
                else NativeDmWorkerLoop.Decision.BLOCK
            NativeDmTextOutgoingCoordinator.Stop.CANCELLED->NativeDmWorkerLoop.Decision.BLOCK
        }
    },{ NativeDmTextOutgoingCoordinator.Result(NativeDmTextOutgoingCoordinator.Stop.BLOCKED,
        failure=NativeDmTextOutgoingCoordinator.Failure(NativeDmTextOutgoingCoordinator.Stage.PENDING,null,NativeDmTextOutgoingCoordinator.Problem.INTERNAL)) },scheduler,onResult,
        restDelayMs={ result -> result.restMs },nativeCloseRecord=nativeClose,nativeDomain=nativeDomain)
    fun snapshot():Snapshot {
        val got=loop.snapshot()
        val state=when(got.state) {
            NativeDmWorkerLoop.State.IDLE->State.IDLE
            NativeDmWorkerLoop.State.SCHEDULED->State.SCHEDULED
            NativeDmWorkerLoop.State.RUNNING->State.RUNNING
            NativeDmWorkerLoop.State.BLOCKED->State.BLOCKED
            NativeDmWorkerLoop.State.CLOSED->State.CLOSED
        }
        return Snapshot(state,got.networkFailures,got.lastResult)
    }
    fun wake():Boolean=loop.wake()
    fun retry():Boolean=loop.retry()
    fun expedite():Boolean=loop.expedite() // The connection is back.
    internal fun capturedBy(capture:NativeAccountEntryCloseCapture,runtime:NativeDmRuntime,drain:NativeAccountEntryScopeDrain):Boolean=
        nativeClose?.belongsTo(capture)==true && nativeDomain?.createdBy(runtime,drain)==true
    override fun close()=loop.close()
    companion object {
        /** Native-only producer. Borrow the exact runtime; this worker never owns it. */
        internal fun forRuntimeCaptured(runtime:NativeDmRuntime,capture:NativeAccountEntryCloseCapture,drain:NativeAccountEntryScopeDrain?=null,
            onResult:(NativeDmTextOutgoingCoordinator.Result)->Unit={}):NativeDmTextOutgoingWorker {
            demand(runtime.capturedBy(capture),VaultError.UNAVAILABLE) // Foreign refuses BEFORE compensation.
            return capture.producing {
                val receipt=capture.reserve() // BEFORE any coordinator/pass/scheduler/worker producer.
                var pass:NativeDmOutgoingWorkerPass?=null;var scheduler:NativeDmWorkScheduler?=null
                var worker:NativeDmTextOutgoingWorker?=null
                var coordinator:NativeDmTextOutgoingCoordinator?=null
                try {
                    drain?.producer(receipt,runtime)?.borrowed(runtime) // Issuer before nested acquisition.
                    receipt.retain(runtime) // Borrowed exact ref, not a disposal grant.
                    val port=NativeDmRuntimeTextOutgoingPort(runtime);receipt.retain(port)
                    val acquiredCoordinator=NativeDmTextOutgoingCoordinator(port)
                    coordinator=acquiredCoordinator;receipt.retain(acquiredCoordinator)
                    val acquired=object:NativeDmOutgoingWorkerPass {
                        override fun pollOnce()=acquiredCoordinator.pollOnce()
                        override fun close()=acquiredCoordinator.close()
                    }
                    pass=acquired;receipt.retain(acquired)
                    val allocated=NativeAccountEntryObservedScheduler.singleThread("skam-dm-outgoing",acquired,runtime)
                    scheduler=allocated;receipt.retain(allocated) // Explicit scheduler BEFORE Worker/Loop construction.
                    val domain=drain?.workerProducer(receipt,runtime,acquired,allocated)
                    domain?.let {it.owned(acquired);it.owned(allocated);listOf(port,acquiredCoordinator).forEach(it::owned)}
                    val result=NativeDmTextOutgoingWorker(acquired,allocated,{value->allocated.observeCallback {onResult(value)}},nativeClose=receipt,nativeDomain=domain)
                    worker=result;receipt.retain(result)
                    demand(runtime.capturedBy(capture),VaultError.UNAVAILABLE)
                    result
                } catch(failure:Throwable) {
                    nativeWorkerCapturedCompensate(failure,listOf({
                        val result=worker
                        if(result!=null)result.close() // Its loop owns the SAME first-close receipt.
                        else receipt.firstClose {
                            nativeWorkerCapturedCloseAll(listOf({if(pass!=null)pass?.close() else coordinator?.close()},{scheduler?.close()}))
                        }
                    }))
                    throw failure
                }
            }
        }
        fun create(pass:NativeDmOutgoingWorkerPass,onResult:(NativeDmTextOutgoingCoordinator.Result)->Unit={}):NativeDmTextOutgoingWorker =
            NativeDmTextOutgoingWorker(pass,NativeDmWorkSchedulers.singleThread("skam-dm-outgoing"),onResult)
        fun forRuntime(runtime:NativeDmRuntime,onResult:(NativeDmTextOutgoingCoordinator.Result)->Unit={}):NativeDmTextOutgoingWorker {
            val coordinator=NativeDmTextOutgoingCoordinator(NativeDmRuntimeTextOutgoingPort(runtime))
            return create(object:NativeDmOutgoingWorkerPass {
                override fun pollOnce()=coordinator.pollOnce()
                override fun close()=coordinator.close()
            },onResult)
        }
    }
}
