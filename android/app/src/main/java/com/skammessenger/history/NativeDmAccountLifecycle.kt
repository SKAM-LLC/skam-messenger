package com.skammessenger.history

import com.skammessenger.NativeIdentitySession
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Identity callback fences admission synchronously, then only enqueues non-inline cleanup.
 * No vault, network, worker or UI monitor is entered by that callback. The private scheduler
 * cannot run cleanup inline or wait for it, even when cleanup starts before schedule returns.
 * Scheduling failure leaves admission revoked and is visible as failed; explicit owner close
 * remains responsible for disposal. No raw exception or account material is published/logged.
 */
internal class NativeDmAccountLifecycle(
    private val identity:NativeIdentitySession,
    private val signal:()->Boolean,
    private val cleanup:()->Unit,
    private val scheduler:NativeDmWorkScheduler=NativeDmWorkSchedulers.singleThread("SKAM dm account-close"),
    private val nativeCompletion:NativeAccountEntryLifecycleCompletion?=null,
    private val nativeRecord:NativeAccountEntryCloseCapture.Record?=null,
):Closeable {
    init {nativeRecord?.retain(this)}
    private val started=AtomicBoolean(false)
    private val requested=AtomicBoolean(false)
    private val disposed=AtomicBoolean(false)
    private val failure=AtomicBoolean(false)
    private val subscription=AtomicReference<Closeable?>(null)
    private val queued=AtomicReference<Closeable?>(null)
    val failed:Boolean get()=failure.get()
    private val observation=nativeCompletion?.bind(this,identity,scheduler)

    fun start() {
        val native=observation
        if(native==null)startOwned() else startCaptured(native)
    }
    private fun startOwned() {
        check(!disposed.get() && started.compareAndSet(false,true)) { "Account lifecycle already started or closed" }
        val binding=identity.onRevoked(::requestCleanup)
        subscription.set(binding)
        // An asynchronous cleanup/close can finish before subscription publication.
        if(disposed.get())subscription.getAndSet(null)?.close()
    }
    private fun requestCleanup() {
        val native=observation
        if(native==null)requestCleanupOwned() else requestCleanupCaptured(native)
    }
    private fun requestCleanupOwned() {
        if(disposed.get() || !requested.compareAndSet(false,true))return
        try { if(!signal())return }
        catch(_:Throwable) { failure.set(true);return }
        val task=try { scheduler.schedule(0) {
            try { if(!disposed.get())cleanup() } catch(_:Throwable) { failure.set(true) }
            finally { try { close() } catch(_:Throwable) { failure.set(true) } }
        } } catch(_:Throwable) {
            // A concurrent explicit close may have shut the queue after the atomic signal.
            if(!disposed.get())failure.set(true)
            return
        }
        queued.set(task)
        // A fast non-inline task may already have disposed the queue before handle publication.
        try { if(disposed.get())queued.getAndSet(null)?.close() }
        catch(_:Throwable) { failure.set(true) }
    }
    override fun close() {
        val native=observation
        if(native==null)closeOwned() else closeCaptured(native)
    }
    private fun startCaptured(observation:NativeAccountEntryLifecycleCompletion.Binding) {
        val actor=checkNotNull(observation.beginStart()) {"Account lifecycle already closed"}
        try {
            check(!disposed.get() && started.compareAndSet(false,true)) {"Account lifecycle already started or closed"}
            val binding=identity.onRevokedCaptured(::requestCleanup) {actor.retain(it)}
            subscription.set(binding)
            if(disposed.get())subscription.getAndSet(null)?.close()
        } catch(error:Throwable) {actor.fault(error);throw error}
        finally {actor.returned()}
    }

    private fun requestCleanupCaptured(observation:NativeAccountEntryLifecycleCompletion.Binding) {
        val actor=observation.beginRequest() ?: return
        try {
            if(disposed.get() || !requested.compareAndSet(false,true))return
            try {if(!signal())return}
            catch(error:Throwable) {actor.fault(error);failure.set(true);return}
            val execution=actor.reserveTask() ?: return
            val task=try {scheduler.schedule(0) {execution.run(::cleanupCaptured)}}
            catch(error:Throwable) {
                actor.fault(error);execution.refuseBeforeClaim()
                if(!disposed.get())failure.set(true)
                return
            }
            actor.retain(task) // Actual scheduling stack retains late handles, even after first close.
            queued.set(task)
            try {if(disposed.get())queued.getAndSet(null)?.close()}
            catch(error:Throwable) {actor.fault(error);failure.set(true)}
        } catch(error:Throwable) {actor.fault(error);throw error}
        finally {actor.returned()}
    }

    private fun cleanupCaptured(actor:NativeAccountEntryLifecycleCompletion.Actor) {
        var primary:Throwable?=null
        try {if(!disposed.get())cleanup()}
        catch(error:Throwable) {primary=error;actor.fault(error);failure.set(true)}
        finally {
            try {close()}
            catch(error:Throwable) {
                actor.fault(error);failure.set(true)
                primary?.let {if(it!==error && it.suppressed.none {fault->fault===error})it.addSuppressed(error)}
            }
        }
    }

    private fun closeCaptured(observation:NativeAccountEntryLifecycleCompletion.Binding) {
        val actor=observation.beginClose() ?: return // A duplicate never settles the first stack.
        try {
            val receipt=checkNotNull(nativeRecord)
            check(receipt.firstClose {
                receipt.retainClosing(this)
                receipt.retainClosing(scheduler)
                check(!disposed.get()) {"Lost exact lifecycle first closer"}
                closeOwned()
            }) {"Lost exact lifecycle capture ownership"}
        } catch(error:Throwable) {actor.fault(error);throw error}
        finally {actor.returned()}
    }

    /** Native observation, not cleanup or admission authority. Off Main and
     * outside identity/store monitors and this executor is mandatory to await. */
    internal fun nativePort(capture:NativeAccountEntryCloseCapture,
        drain:NativeAccountEntryScopeDrain):NativeAccountEntryScopeDrain.Port {
        check(nativeRecord?.belongsTo(capture)==true) {"Requires exact lifecycle capture"}
        drain.producer(checkNotNull(nativeRecord),this) // Same capture issuer BEFORE building/reading any port.
        val completion=checkNotNull(nativeCompletion)
        val physical=scheduler as? NativeAccountEntrySchedulerTermination ?: error("Unobserved lifecycle executor")
        return drain.lifecyclePort(this,this,identity,completion,physical)
    }

    companion object {
        internal fun createCaptured(identity:com.skammessenger.NativeIdentitySession,
            signal:()->Boolean,cleanup:()->Unit,capture:NativeAccountEntryCloseCapture,
            drain:NativeAccountEntryScopeDrain):NativeDmAccountLifecycle =createCapturedWith(
                identity,signal,cleanup,capture,drain,
                {NativeAccountEntryWorkerSchedulers.singleThread("SKAM dm account-close")},{})

        /** Fixed native production above. Private ports below permit disposable
         * constructor/postcheck faults to be tested without Android/account data. */
        private fun createCapturedWith(identity:com.skammessenger.NativeIdentitySession,
            signal:()->Boolean,cleanup:()->Unit,capture:NativeAccountEntryCloseCapture,
            drain:NativeAccountEntryScopeDrain,produce:()->NativeAccountEntrySchedulerTermination,
            afterConstruct:(NativeDmAccountLifecycle)->Unit):NativeDmAccountLifecycle =capture.producing {
            val receipt=capture.reserve() // BEFORE physical executor acquisition or constructor.
            val completion=NativeAccountEntryLifecycleCompletion()
            var acquired:NativeAccountEntrySchedulerTermination?=null
            var owner:NativeDmAccountLifecycle?=null
            try {
                drain.producer(receipt,identity) // Exact capture/scope BEFORE physical acquisition.
                receipt.retain(identity);receipt.retain(completion)
                val physical=produce()
                acquired=physical // Local exact compensation authority BEFORE retain/postcheck.
                receipt.retain(physical)
                val result=NativeDmAccountLifecycle(identity,signal,cleanup,physical,completion,receipt)
                owner=result // BEFORE native declarations and producer postcheck.
                val actor=checkNotNull(result.observation?.beginStart()) {"Lifecycle producer already fenced"}
                try {
                    val producer=drain.producer(receipt,result)
                    producer.borrowed(identity);producer.borrowed(completion)
                    val port=result.nativePort(capture,drain)
                    producer.owned(result,listOf(port))
                    producer.owned(physical,listOf(drain.port(physical,result,
                        NativeAccountEntryScopeDrain.Kind.LIFECYCLE,{_,ms->port.await(ms)},{port.read()})))
                    afterConstruct(result)
                } catch(failure:Throwable) {actor.fault(failure);throw failure}
                finally {actor.returned()}
                result
            } catch(failure:Throwable) {
                try {
                    val result=owner
                    if(result!=null)result.close()
                    else receipt.firstClose {acquired?.close()}
                } catch(cleanupFailure:Throwable) {
                    if(cleanupFailure!==failure && failure.suppressed.none {it===cleanupFailure})
                        failure.addSuppressed(cleanupFailure)
                }
                throw failure
            }
        }
    }

    private fun closeOwned() {
        if(!disposed.compareAndSet(false,true))return
        var first:Throwable?=null
        listOfNotNull(queued.getAndSet(null),subscription.getAndSet(null),scheduler).forEach { resource ->
            try { resource.close() } catch(error:Throwable) {
                failure.set(true)
                val previous=first
                if(previous==null)first=error else if(previous!==error)previous.addSuppressed(error)
            }
        }
        first?.let { throw it }
    }
}
