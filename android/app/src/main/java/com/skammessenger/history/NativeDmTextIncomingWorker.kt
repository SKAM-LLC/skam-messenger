package com.skammessenger.history

import java.io.Closeable

/** The borrowed pass owns native admission, durable progress and typed errors. */
internal interface NativeDmIncomingWorkerPass:Closeable {
    fun pollOnce():NativeDmTextIncomingCoordinator.Result
}

/** Explicit shadow worker, never registered in JS or attached to ordinary app lifecycle.
 * Wake coalesces signals without bypassing backoff. close prevents future passes/callbacks,
 * but an admitted native call can commit; the borrowed runtime is never closed by this worker.
 */
internal class NativeDmTextIncomingWorker(
    pass:NativeDmIncomingWorkerPass,
    scheduler:NativeDmWorkScheduler,
    onResult:(NativeDmTextIncomingCoordinator.Result)->Unit={},
    private val nativeClose:NativeAccountEntryCloseCapture.Record?=null,
    private val nativeDomain:NativeAccountEntryScopeDrain.WorkerProducer?=null,
):Closeable {
    init {nativeDomain?.owned(this)}
    enum class State { IDLE, SCHEDULED, RUNNING, BLOCKED, CLOSED }
    data class Snapshot(val state:State,val networkFailures:Int,val lastResult:NativeDmTextIncomingCoordinator.Result?)
    private val loop=NativeDmWorkerLoop(pass,pass::pollOnce,{ result ->
        when(result.stop) {
            NativeDmTextIncomingCoordinator.Stop.EMPTY->NativeDmWorkerLoop.Decision.IDLE
            NativeDmTextIncomingCoordinator.Stop.PAGE_COMPLETE,NativeDmTextIncomingCoordinator.Stop.BUDGET->NativeDmWorkerLoop.Decision.CONTINUE
            NativeDmTextIncomingCoordinator.Stop.BUSY->NativeDmWorkerLoop.Decision.BUSY
            NativeDmTextIncomingCoordinator.Stop.RETRYABLE->NativeDmWorkerLoop.Decision.RETRY
            NativeDmTextIncomingCoordinator.Stop.BLOCKED,NativeDmTextIncomingCoordinator.Stop.CANCELLED->NativeDmWorkerLoop.Decision.BLOCK
        }
    },{ NativeDmTextIncomingCoordinator.Result(NativeDmTextIncomingCoordinator.Stop.BLOCKED,
        failure=NativeDmTextIncomingCoordinator.Failure(NativeDmTextIncomingCoordinator.Stage.PENDING,null,NativeDmTextIncomingCoordinator.Problem.INTERNAL)) },scheduler,onResult,
        // S23 2026-11-20: a backlog of 170 waited a second after every 25 - the next page follows at once now.
        continuationDelayMs=100,nativeCloseRecord=nativeClose,nativeDomain=nativeDomain)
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
            onResult:(NativeDmTextIncomingCoordinator.Result)->Unit={}):NativeDmTextIncomingWorker {
            demand(runtime.capturedBy(capture),VaultError.UNAVAILABLE) // Foreign refuses BEFORE compensation.
            return capture.producing {
                val receipt=capture.reserve() // BEFORE any coordinator/pass/scheduler/worker producer.
                var pass:NativeDmIncomingWorkerPass?=null;var scheduler:NativeDmWorkScheduler?=null
                var worker:NativeDmTextIncomingWorker?=null
                var coordinator:NativeDmTextIncomingCoordinator?=null
                try {
                    drain?.producer(receipt,runtime)?.borrowed(runtime) // Issuer before nested acquisition.
                    receipt.retain(runtime) // Borrowed exact ref, not a disposal grant.
                    val port=NativeDmRuntimeTextIncomingPort(runtime);receipt.retain(port)
                    val acquiredCoordinator=NativeDmTextIncomingCoordinator(port,sealedPort=port)
                    coordinator=acquiredCoordinator;receipt.retain(acquiredCoordinator)
                    val acquired=object:NativeDmIncomingWorkerPass {
                        override fun pollOnce()=acquiredCoordinator.pollOnce()
                        override fun close()=acquiredCoordinator.close()
                    }
                    pass=acquired;receipt.retain(acquired)
                    val allocated=NativeAccountEntryObservedScheduler.singleThread("skam-dm-incoming",acquired,runtime)
                    scheduler=allocated;receipt.retain(allocated) // Explicit scheduler BEFORE Worker/Loop construction.
                    val domain=drain?.workerProducer(receipt,runtime,acquired,allocated)
                    domain?.let {it.owned(acquired);it.owned(allocated);listOf(port,acquiredCoordinator).forEach(it::owned)}
                    val result=NativeDmTextIncomingWorker(acquired,allocated,{value->allocated.observeCallback {onResult(value)}},nativeClose=receipt,nativeDomain=domain)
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
        fun create(pass:NativeDmIncomingWorkerPass,onResult:(NativeDmTextIncomingCoordinator.Result)->Unit={}):NativeDmTextIncomingWorker =
            NativeDmTextIncomingWorker(pass,NativeDmWorkSchedulers.singleThread("skam-dm-incoming"),onResult)
        fun forRuntime(runtime:NativeDmRuntime,onResult:(NativeDmTextIncomingCoordinator.Result)->Unit={}):NativeDmTextIncomingWorker {
            val port=NativeDmRuntimeTextIncomingPort(runtime)
            val coordinator=NativeDmTextIncomingCoordinator(port,sealedPort=port)
            return create(object:NativeDmIncomingWorkerPass {
                override fun pollOnce()=coordinator.pollOnce()
                override fun close()=coordinator.close()
            },onResult)
        }
    }
}
