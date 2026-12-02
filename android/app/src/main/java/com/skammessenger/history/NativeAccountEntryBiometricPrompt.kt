package com.skammessenger.history

import com.skammessenger.host.*

import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import com.skammessenger.host.JSObject
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher

/** Uninstalled native prompt lifetime, not authentication or platform completion
 * evidence. Reserve BEFORE launch. Caller compensates owned resources if reserve
 * throws. cleanup captures the exact creator, never the current vault. The worker
 * queue is an existing executor; submission throw is ambiguous and retains Work.
 * Scope failure is independent of a reply and MUST prevent successful host release.
 * Main predicates check exact source/document/ticket before prompt and callback;
 * worker predicate checks exact creator/ticket before mutation. Delivery's final
 * predicate is separate. These native checks never accept authority from JS.
 */
internal class NativeAccountEntryBiometricPrompt private constructor(
    private val launchWork:NativeAccountEntryAsyncCalls<JSObject>.Work,
    private val promptWork:NativeAccountEntryAsyncCalls<JSObject>.Work,
    private val cleanupWork:NativeAccountEntryAsyncCalls<JSObject>.Work,
    private val cancelWork:NativeAccountEntryAsyncCalls<JSObject>.Work,
    private val cipher:Cipher,
    private val worker:(Runnable)->Unit,
    private val finish:(Cipher)->JSObject,
    private val cleanup:()->Unit,
    private val currentOnMain:()->Boolean,
    private val currentOnWorker:()->Boolean,
    private val finalCurrent:()->Boolean,
    private val failed:(Throwable)->Unit
) {
    enum class Launch { STARTED, REFUSED_BEFORE_START }
    private val main=Handler(Looper.getMainLooper())
    private val signal=CancellationSignal()
    private val launched=AtomicBoolean(false)
    private val terminal=AtomicBoolean(false)
    private val launchReturned=AtomicBoolean(false)
    private val settlementQueued=AtomicBoolean(false)
    private val pendingOutcome=AtomicReference<Result<Cipher>?>(null)
    private val workerClaimed=AtomicBoolean(false)
    private val fault=AtomicReference<Throwable?>()
    private val cancelMonitor=Any()
    private val cancelRequested=AtomicBoolean(false)
    private var cancelClaimed=false // short monitor: no callbacks/platform calls
    private var cancelRetired=false
    private var binding:Closeable?=null // installed before launch, retired on Main terminal

    fun scopeFailure():Throwable?=fault.get()

    /** Exact reservation abandoned before launch; owned resources still clean on
     * the already-held worker. Cannot retract an already queued/started launch. */
    fun abandonBeforeLaunch() {
        demand(launched.compareAndSet(false,true),VaultError.CONFLICT)
        prestartFailure(VaultException(VaultError.LOCKED));launchEnded()
    }

    /** Port must return REFUSED only when authenticate definitely never started.
     * STARTED return, throwing launch, negative button, timeout and cancel return
     * do NOT end the prompt. Only the platform terminal callback may do so.
     * The port uses this exact signal/cipher and a Main executor. */
    fun launch(start:(Cipher,CancellationSignal,(Cipher?)->Unit)->Launch) {
        demand(launched.compareAndSet(false,true),VaultError.CONFLICT)
        try {binding=promptWork.onCancel {requestCancel()}}
        catch(error:Throwable) {record(error);prestartFailure(error);launchEnded();return}
        val task=Runnable {
            try {
                try {
                    launchWork.requireSourceOnMain();demand(currentOnMain(),VaultError.LOCKED)
                    demand(!cancelRequested.get() && !signal.isCanceled,VaultError.LOCKED)
                }
                catch(error:Throwable) {prestartFailure(error);return@Runnable}
                try {
                    if(start(cipher,signal,::completed)==Launch.REFUSED_BEFORE_START)
                        prestartFailure(VaultException(VaultError.UNAVAILABLE))
                } catch(error:Throwable) {
                    // authenticate may already be running; retain prompt/cleanup.
                    record(error);requestCancel()
                }
            } finally {launchEnded()}
        }
        try {
            if(!main.post(task)) {prestartFailure(VaultException(VaultError.UNAVAILABLE));launchEnded()}
        } catch(error:Throwable) {record(error)} // possible enqueue: retain launch too
    }

    /** Short exact cancellation REQUEST, any thread. It never settles or releases
     * actors. Local cancel gestures use this. Android's platform negative listener
     * is a separate actual dialog-dismissed terminal event (see Platform port).
     * Delivery on Main serializes actual signal.cancel with authenticate: Android
     * can silently return if a concurrent cancel wins its internal prestart check.
     * The preheld cancel Work ends only after delivery, or known queue refusal. */
    fun requestCancel() {
        val claimed=synchronized(cancelMonitor) {
            if(cancelClaimed || cancelRetired)false else {
                cancelRequested.set(true);cancelClaimed=true;true
            }
        }
        if(!claimed)return
        val task=Runnable {
            try {signal.cancel()} catch(error:Throwable) {record(error)}
            finally {cancelWork.close()}
        }
        try {
            if(!main.post(task)) {record(VaultException(VaultError.UNAVAILABLE));cancelWork.close()}
        } catch(error:Throwable) {record(error)} // possible queue: retain actual cancel actor
    }

    private fun completed(authorized:Cipher?) {
        if(Looper.myLooper()!=Looper.getMainLooper()) {record(VaultException(VaultError.UNAVAILABLE));return}
        if(terminal.get())return
        try {promptWork.requireSourceOnMain();demand(currentOnMain(),VaultError.LOCKED)}
        catch(error:Throwable) {settle(Result.failure(error));return}
        val outcome=when {
            authorized==null -> Result.failure<Cipher>(NativeAccountEntryNativeTextIngress.PublicFailure(
                NativeAccountEntryNativeTextIngress.PublicOutcome.CANCELLED))
            authorized!==cipher -> Result.failure<Cipher>(VaultException(VaultError.INVALID))
            else -> Result.success(authorized)
        }
        settle(outcome)
    }

    // Only a known prestart path may settle without a platform callback.
    private fun prestartFailure(error:Throwable)=settle(Result.failure(error))

    private fun settle(outcome:Result<Cipher>) {
        if(!terminal.compareAndSet(false,true))return
        try {binding?.close()} catch(error:Throwable) {record(error)}
        pendingOutcome.set(outcome)
        queueSettlement()
    }

    private fun launchEnded() {
        if(!launchReturned.compareAndSet(false,true))return
        try {queueSettlement()} finally {launchWork.close()}
    }

    private fun queueSettlement() {
        // An inline terminal callback does not attest that authenticate's own
        // stack has returned. Never abandon/use its cipher while that stack lives.
        if(!launchReturned.get() || !terminal.get())return
        val outcome=pendingOutcome.get() ?: return
        if(!settlementQueued.compareAndSet(false,true))return
        pendingOutcome.set(null)
        val unusedCancel=synchronized(cancelMonitor) {
            if(cancelClaimed || cancelRetired)false else {cancelRetired=true;true}
        }
        if(unusedCancel)cancelWork.close() // no cancellation task ever owned this actor
        val task=Runnable {
            // An inline Main "worker" is not allowed to run resource cleanup or
            // claim terminal completion. A later real worker can still claim it.
            if(Looper.myLooper()==Looper.getMainLooper()) {record(VaultException(VaultError.UNAVAILABLE));return@Runnable}
            if(!workerClaimed.compareAndSet(false,true))return@Runnable
            var result:Result<JSObject>
            try {
                result=try {
                    cleanupWork.requireCurrent();demand(currentOnWorker(),VaultError.LOCKED)
                    Result.success(finish(outcome.getOrThrow()))
                }
                       catch(error:Throwable) {Result.failure(error)}
                try {cleanup()} catch(error:Throwable) {
                    record(error)
                    val original=result.exceptionOrNull()
                    if(original!=null && original!==error)original.addSuppressed(error)
                    else result=Result.failure(error)
                }
                cleanupWork.reply(result,finalCurrent)
            } finally {cleanupWork.close()}
        }
        try {worker(task)} catch(error:Throwable) {record(error)}
        finally {promptWork.close()}
    }

    private fun record(error:Throwable) {
        if(!fault.compareAndSet(null,error))fault.get()?.let {if(it!==error)it.addSuppressed(error)}
        try {failed(error)} catch(report:Throwable) {
            fault.get()?.let {if(it!==report)it.addSuppressed(report)}
        }
    }

    companion object {
        /** Work ownership is acquired before any Main/prompt/cleanup queue. No
         * new executor, store, account, key, admission or auth success is created. */
        fun reserve(root:NativeAccountEntryAsyncCalls<JSObject>.Work,cipher:Cipher,
                    worker:(Runnable)->Unit,finish:(Cipher)->JSObject,cleanup:()->Unit,
                    currentOnMain:()->Boolean,currentOnWorker:()->Boolean,
                    finalCurrent:()->Boolean,failed:(Throwable)->Unit):NativeAccountEntryBiometricPrompt {
            val launch=root.fork()
            val prompt=try {root.fork()} catch(error:Throwable) {launch.close();throw error}
            val cleanupActor=try {root.fork()} catch(error:Throwable) {prompt.close();launch.close();throw error}
            val cancelActor=try {root.fork()} catch(error:Throwable) {cleanupActor.close();prompt.close();launch.close();throw error}
            return NativeAccountEntryBiometricPrompt(launch,prompt,cleanupActor,cancelActor,cipher,worker,finish,cleanup,
                currentOnMain,currentOnWorker,finalCurrent,failed)
        }
    }
}
