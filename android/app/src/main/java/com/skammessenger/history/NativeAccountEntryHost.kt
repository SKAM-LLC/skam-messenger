package com.skammessenger.history

import android.os.Handler
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Headless native lifecycle coordinator. No store is opened or closed here.
 * The integration borrows ONE existing store through a native Lease and installs
 * all private bridge adapters before using this host. Overlay alone is not a gate.
 * root onDisposed is NOT a global resource proof: lease.release must cancel/join
 * all owned SDK/network/page work, including partial/throwing mount and late actors.
 * No JS/Intent, slot selection, authentication, ordinary admission or auto enrollment. */
internal class NativeAccountEntryHost private constructor(
    private val lifecycle:Lifecycle,private val reservation:NativeAccountEntryBarrier.Owner,
    private val cancelPage:()->Unit,
    private val borrow:((NativeAccountEntryBarrier.Owner,()->Boolean,(Lease)->Unit)->Lease),private var onClosed:((Result)->Unit)?,
    private val drainTimeout:Long,private val cleanupTimeout:Long,
):Closeable {
    internal interface Screen:Closeable {
        /** close is a nonblocking Main request; onDisposed proves root cleanup. */
        /** Called on Main; only the existing bounded genuine system prompt gap. */
        fun holdsCredentialPrompt():Boolean
    }
    internal interface Lease {
        /** Nonblocking Main only. Mount existing Entry with active and an exact disposal hook.
         * Throwing/partial mounts stay owned by this lease's release scope. */
        fun mount(active:()->Boolean,onDisposed:()->Unit):Screen
        /** Off Main, nonblocking request to cancel/join owned work. Invoke done(true)
         * only AFTER actual cleanup, not after queueing it or shutdownNow. Never
         * close the borrowed shared store. Failure/uncertainty reports false. */
        fun release(done:(Boolean)->Unit)
    }
    internal enum class End { CANCELLED, FAILED }
    /** pageReleased is ownership cleanup only; never account/SDK/enrollment success. */
    internal data class Result(val pageReleased:Boolean,val end:End)
    private val main=Handler(Looper.getMainLooper())
    private val acquisition=Executors.newSingleThreadExecutor()
    // Fence and its monotonic deadline are published in one atomic transition.
    private val closing=AtomicReference<Long?>(null)
    private val ready=AtomicBoolean(false)
    private val acquired=AtomicReference<Lease?>(null)
    private val acquisitionDone=AtomicBoolean(false)
    private val rootDone=AtomicBoolean(true)
    private val releaseStarted=AtomicBoolean(false)
    private val proofDelivered=AtomicBoolean(false)
    private val scopeDone=AtomicBoolean(false)
    private val pageDrained=AtomicBoolean(false)
    private val completed=AtomicBoolean(false)
    private val uiCancellationRequested=AtomicBoolean(false)
    private val end=AtomicReference(End.CANCELLED)
    private var screen:Screen?=null // Main only.
    private val expired=Runnable { finish(false) }
    private val observer=LifecycleEventObserver { _,event -> when(event) {
        Lifecycle.Event.ON_STOP -> {
            if(!ready.get() || !active() || runCatching { screen?.holdsCredentialPrompt() }.getOrDefault(false)!=true)close()
        }
        Lifecycle.Event.ON_START -> if(ready.get() && !active())close()
        Lifecycle.Event.ON_DESTROY -> close()
        else -> Unit
    } }
    init {
        try {
            lifecycle.addObserver(observer)
            acquisition.execute {
                try {
                    cancelPage() // Nonblocking requests AFTER reserve, BEFORE old Call drain/borrow.
                    reservation.awaitReady(drainTimeout);ready.set(true)
                    demand(active(),VaultError.LOCKED)
                    val issuerThread=Thread.currentThread();var offering=true
                    val retain:(Lease)->Unit={ loan ->
                        demand(Thread.currentThread()===issuerThread && offering,VaultError.INVALID)
                        val previous=acquired.get()
                        demand(previous===loan || (previous==null && acquired.compareAndSet(null,loan)),VaultError.CONFLICT)
                    }
                    val loan:Lease
                    try {loan=borrow(reservation,::active,retain)} finally {offering=false}
                    demand(acquired.get()===loan,VaultError.INVALID) // No foreign returned Lease grants disposal authority.
                    demand(active(),VaultError.LOCKED)
                    main.post { mount(loan) }
                } catch(_:Throwable) { if(closing.get()==null)end.set(End.FAILED);close() }
                finally { acquisitionDone.set(true);main.post { release() } }
            }
        } catch(_:Throwable) { acquisitionDone.set(true);end.set(End.FAILED);close() }
    }
    /** This can be called under identity monitors: fence/post only, never cleanup. */
    private fun active():Boolean {
        if(closing.get()!=null)return false
        if(!runCatching { reservation.requireCurrent() }.isSuccess) { close();return false }
        return closing.get()==null
    }
    private fun mount(loan:Lease) {
        if(!active() || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) { close();return }
        rootDone.set(false)
        try {
            screen=loan.mount(::active) {
                rootDone.set(true);close();main.post { maybeFinish() }
            }
            if(!active() || rootDone.get())close()
        } catch(_:Throwable) {
            // A partial actor is still in the lease's global cleanup scope.
            rootDone.set(true);end.set(End.FAILED);close()
        }
    }
    override fun close() {
        if(!closing.compareAndSet(null,System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(cleanupTimeout)))return
        reservation.fence()
        main.post {
            val remaining=closing.get()!!-System.nanoTime()
            main.postDelayed(expired,if(remaining<=0)0 else (remaining+999_999)/1_000_000)
            val child=screen;screen=null
            try { child?.close() } catch(_:Throwable) { end.set(End.FAILED) }
            try { lifecycle.removeObserver(observer) } catch(_:Throwable) { end.set(End.FAILED) }
            uiCancellationRequested.set(true) // Request issued, NOT an async disposal proof.
            release();maybeFinish()
        }
    }
    private fun release() {
        if(closing.get()==null || !acquisitionDone.get() || !releaseStarted.compareAndSet(false,true))return
        try { demand(submitScopeCleanup(Runnable {
            val loan=acquired.getAndSet(null)
            val proof:(Boolean)->Unit={ actual ->
                if(proofDelivered.compareAndSet(false,true)) {
                    if(actual)scopeDone.set(true) else end.set(End.FAILED)
                    main.post { if(actual)maybeFinish() else finish(false) }
                }
            }
            try {
                if(loan==null)proof(true) else loan.release(proof)
                // Never wait for page Calls on the shared scope-cleanup lane:
                // an old captured Use can require a cleanup task queued there.
                acquisition.execute {
                    try {reservation.awaitPageDrain(drainTimeout);pageDrained.set(true);main.post {maybeFinish()}}
                    catch(_:Throwable) {end.set(End.FAILED);main.post {finish(false)}}
                    finally {acquisition.shutdown()}
                }
            } catch(_:Throwable) { end.set(End.FAILED);main.post { finish(false) };acquisition.shutdown() }
        }),VaultError.UNAVAILABLE) } catch(_:Throwable) { end.set(End.FAILED);finish(false);acquisition.shutdown() }
    }
    private fun maybeFinish() {
        if(closing.get()!=null && uiCancellationRequested.get() && rootDone.get() && acquisitionDone.get() && scopeDone.get() && pageDrained.get())finish(true)
    }
    private fun finish(releasePage:Boolean) {
        if(!completed.compareAndSet(false,true))return
        main.removeCallbacks(expired)
        // Queued proofs can precede an overdue Handler timer. The monotonic
        // deadline fences release itself, not only the timer's queue position.
        val released=releasePage && System.nanoTime()<closing.get()!! && runCatching { reservation.finishDisposed() }.isSuccess
        if(!released)end.set(End.FAILED) // A late proof after a terminal failure never reopens the page.
        val callback=onClosed;onClosed=null
        try { callback?.invoke(Result(released,end.get())) } catch(_:Throwable) { }
    }
    companion object {
        /** The existing Host cleanup lane, shared with captured page entries.
         * It is never a Store/Net/Push/Session actor queue and owns no account.
         * Submission is a request only. Each exact lease supplies its own proof.
         * Replaces per-Host cleanup executors; no observer queue is added beside them. */
        private val scopeCleanup by lazy { NativeStallWatch.singleThread("entry cleanup","SKAM native entry disposal") } // a stuck task is logged
        internal fun submitScopeCleanup(task:Runnable):Boolean=try {scopeCleanup.execute(task);true}
            catch(_:java.util.concurrent.RejectedExecutionException) {false}
        /** Trusted native UI only. borrow obtains the bridge's existing store and
         * constructs a Lease handle off Main. It MUST NOT open a store, start actors,
         * reserve resources or authenticate; a throw leaves no cleanup ownership.
         * If acquisition needs side effects, its scope must be owned BEFORE them;
         * that requires a different adapter contract. Ready is not authentication. */
        fun attach(lifecycle:Lifecycle,barrier:NativeAccountEntryBarrier,expectedPage:Long,
                   cancelPage:()->Unit,
                   borrow:((()->Boolean)->Lease),onClosed:(Result)->Unit,
                   drainTimeout:Long=15_000,cleanupTimeout:Long=30_000):NativeAccountEntryHost =
            attachWithOwner(lifecycle,barrier,expectedPage,cancelPage,{_,active,retain->borrow(active).also(retain)},onClosed,drainTimeout,cleanupTimeout)

        /** Exact reservation from THIS host, delivered only after old page Calls return.
         * Use this owner for borrowForNativeEntry; do not reserve a second owner.
         * Construct the Lease metadata first; call retain(exactLease) BEFORE any
         * fallible source loan, auth, Slot or actor acquisition. Retain is valid
         * only on this borrower stack/thread, one exact Lease; a throw after retain
         * still receives release. Return that same Lease. Active is a fence, never
         * an alternative owner or a cleanup/SDK/account proof. No foreign returned
         * Lease is disposed; callbacks escaping this borrower stack are refused. */
        fun attachWithOwner(lifecycle:Lifecycle,barrier:NativeAccountEntryBarrier,expectedPage:Long,
                   cancelPage:()->Unit,
                   borrow:((NativeAccountEntryBarrier.Owner,()->Boolean,(Lease)->Unit)->Lease),onClosed:(Result)->Unit,
                   drainTimeout:Long=15_000,cleanupTimeout:Long=30_000):NativeAccountEntryHost {
            demand(Looper.myLooper()==Looper.getMainLooper(),VaultError.UNAVAILABLE)
            demand(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED),VaultError.LOCKED)
            demand(drainTimeout in 1..30_000 && cleanupTimeout in 1..30_000,VaultError.INVALID)
            return NativeAccountEntryHost(lifecycle,barrier.reserve(expectedPage),cancelPage,borrow,onClosed,drainTimeout,cleanupTimeout)
        }
    }
}
