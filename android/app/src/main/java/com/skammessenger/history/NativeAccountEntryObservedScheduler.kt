package com.skammessenger.history

import java.io.Closeable

/** Only the native captured factories use this wrapper. Existing completion
 * owns request/task/first-close observation; the exact scheduler proves physical
 * executor termination separately. Neither result proves SDK/account shutdown.
 * No callbacks/cleanup/waits run under the completion gate. */
internal class NativeAccountEntryObservedScheduler private constructor(
    private val scheduler:NativeAccountEntrySchedulerTermination,
    private val owner:Any,
    private val identity:Any,
):NativeDmWorkScheduler {
    private val completion=NativeAccountEntryLifecycleCompletion()
    private val binding=completion.bind(owner,identity,scheduler)

    data class Snapshot(val actors:NativeAccountEntryLifecycleCompletion.Snapshot,val terminated:Boolean) {
        val returned:Boolean get()=terminated &&
            (actors.state==NativeAccountEntryLifecycleCompletion.State.RETURNED ||
                actors.state==NativeAccountEntryLifecycleCompletion.State.FAULTED)
        val successful:Boolean get()=returned && actors.failures.isEmpty()
    }

    override fun schedule(delayMs:Long,action:()->Unit):Closeable {
        val request=binding.beginRequest() ?: error("Native worker scheduler is closed")
        var task:NativeAccountEntryLifecycleCompletion.Task?=null
        try {
            task=request.reserveTask() ?: error("Native worker scheduler closed before task reservation")
            val held=task
            // Register BEFORE the first scheduler queue, including a callback
            // that starts concurrently while schedule is still on its stack.
            val handle=scheduler.schedule(delayMs) {held.run {action()}}
            return Closeable {
                held.refuseBeforeClaim() // Never retires a task that already claimed its body.
                try {handle.close()} // cancel(false) is not physical executor termination.
                catch(error:Throwable) {held.cleanupFault(error);throw error}
            }
        } catch(error:Throwable) {
            // Atomic guard is actual prestart refusal even if the delegate
            // enqueued before throwing. A claimed task remains held through finally.
            task?.refuseBeforeClaim()
            request.fault(error)
            throw error
        } finally {request.returned()}
    }

    override fun close() {
        val actor=binding.beginClose() ?: return
        try {scheduler.close()}
        catch(error:Throwable) {actor.fault(error);throw error}
        finally {actor.returned()}
    }

    /** Native loop callbacks may also run on the scheduling caller after an
     * enqueue refusal. Hold their actual synchronous stack in either context;
     * retain faults BEFORE the legacy loop catches observer exceptions. No queue
     * or callback runs under the completion gate; reentrant close cannot retire
     * this admitted actor until its finally returns. */
    fun <T> observeCallback(body:()->T):T {
        val actor=binding.beginRequest() ?: error("Native worker callback is fenced")
        try {return body()}
        catch(error:Throwable) {actor.fault(error);throw error}
        finally {actor.returned()}
    }

    fun snapshot()=Snapshot(completion.snapshot(),scheduler.isTerminated())
    internal fun ownedBy(creator:Any)=owner===creator
    internal fun boundTo(expectedOwner:Any,expectedIdentity:Any)=
        owner===expectedOwner && identity===expectedIdentity && completion.boundTo(owner,identity,scheduler)

    /** Off Main, outside all observed queues/monitors. Bounded monotonic budget
     * is shared by task-return observation and physical executor termination.
     * Timeout/interrupt/duplicate close never manufactures either proof. */
    fun awaitReturns(timeoutMillis:Long):Snapshot {
        require(timeoutMillis in 0..60_000)
        if(Thread.currentThread().isInterrupted)throw InterruptedException("Native worker wait interrupted")
        val deadline=System.nanoTime()+timeoutMillis*1_000_000
        val actors=completion.awaitReturns(timeoutMillis)
        val remaining=(deadline-System.nanoTime()).coerceAtLeast(0)/1_000_000
        val terminated=scheduler.awaitTermination(remaining)
        return Snapshot(actors,terminated)
    }

    companion object {
        /** Caller reserves its capture record BEFORE this resource producer.
         * Exact pass/runtime refs are borrowed; this wrapper never closes them. */
        fun singleThread(name:String,owner:Any,identity:Any):NativeAccountEntryObservedScheduler {
            val scheduler=NativeAccountEntryWorkerSchedulers.singleThread(name)
            try {return NativeAccountEntryObservedScheduler(scheduler,owner,identity)}
            catch(failure:Throwable) {
                try {scheduler.close()} catch(cleanup:Throwable) {
                    if(cleanup!==failure && failure.suppressed.none {it===cleanup})failure.addSuppressed(cleanup)
                }
                throw failure
            }
        }

        /** Fixture/native producer may supply an exact scheduler, never a JS port.
         * Its acquisition remains caller-owned until the wrapper returns. */
        internal fun take(scheduler:NativeAccountEntrySchedulerTermination,owner:Any,identity:Any)=
            NativeAccountEntryObservedScheduler(scheduler,owner,identity)
    }
}
