package com.skammessenger.history

import android.os.Looper
import java.io.Closeable
import java.util.concurrent.TimeUnit

/** Native-only bridge arbitration, NOT an enabled route or an authentication gate.
 * Every private page operation must keep its Call through async work and cleanup.
 * Reserve fences old calls/replies immediately; awaitReady drains them off Main.
 * No callback, key, store, network, UI or cleanup runs under this monitor.
 * The integration must dispose the exact native screen/owner before finishDisposed.
 * Hiding/pausing WebView alone does not satisfy this contract. */
internal class NativeAccountEntryBarrier:Closeable {
    private val monitor=java.lang.Object()
    private val calls=HashSet<Call>()
    private var epoch=0L
    private var destroyed=false
    private var native:Owner?=null

    /** Capture on the trusted page's UI dispatch, before any asynchronous queue. */
    fun pageEpoch():Long=synchronized(monitor) { epoch }

    fun enterPage(expectedPage:Long):Call=synchronized(monitor) {
        demand(!destroyed && native==null && epoch==expectedPage,VaultError.LOCKED)
        Call(expectedPage).also { calls.add(it) }
    }

    inner class Call internal constructor(private val page:Long):Closeable {
        private var ended=false
        /** Recheck before private work and before handing any result to the page.
         * Long-lived workers need checks at their own native ownership boundaries. */
        fun requireCurrent()=synchronized(monitor) {
            demand(!ended && !destroyed && native==null && epoch==page,VaultError.LOCKED)
        }
        override fun close()=synchronized(monitor) {
            if(!ended) { ended=true;calls.remove(this);monitor.notifyAll() }
        }
    }

    /** Only a trusted native coordinator can reserve; never accepts account/slot/code. */
    fun reserve(expectedPage:Long):Owner=synchronized(monitor) {
        demand(!destroyed && native==null && epoch==expectedPage,VaultError.LOCKED)
        epoch++
        Owner().also { native=it }
    }

    inner class Owner internal constructor() {
        private var fenced=false
        private var ready=false
        private var disposed=false
        private var sourceRetired=false
        private fun current() {
            demand(native===this && !disposed && !fenced && !destroyed,VaultError.LOCKED)
        }
        private fun uninterrupted() {
            if(Thread.currentThread().isInterrupted) { fenced=true;throw VaultException(VaultError.LOCKED) }
        }
        /** No UI wait. Timeout/interruption leaves the page blocked until explicit
         * disposal plus drain; neither path guesses that queued work has stopped. */
        fun awaitReady(timeoutMillis:Long) {
            demand(Looper.myLooper()!=Looper.getMainLooper(),VaultError.UNAVAILABLE)
            demand(timeoutMillis in 1..30_000,VaultError.INVALID)
            val deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
            synchronized(monitor) {
                try {
                    current();uninterrupted()
                    while(calls.isNotEmpty()) {
                        current();uninterrupted()
                        val remaining=deadline-System.nanoTime()
                        if(remaining<=0) { fenced=true;throw VaultException(VaultError.UNAVAILABLE) }
                        TimeUnit.NANOSECONDS.timedWait(monitor,remaining)
                    }
                    current();uninterrupted();ready=true
                } catch(error:InterruptedException) {
                    fenced=true;Thread.currentThread().interrupt();throw VaultException(VaultError.LOCKED)
                }
            }
        }
        fun requireCurrent()=synchronized(monitor) { current();demand(ready,VaultError.LOCKED) }
        /** Only the original native ingress calls this after the old execution roots
         * returned AND a fresh replacement document answered its native challenge. */
        fun sourceRetirementReturned() {
            demand(Looper.myLooper()==Looper.getMainLooper(),VaultError.UNAVAILABLE)
            synchronized(monitor) {current();demand(ready,VaultError.LOCKED);sourceRetired=true}
        }
        fun requireSourceRetired()=synchronized(monitor) {current();demand(ready && sourceRetired,VaultError.UNAVAILABLE)}
        /** Cleanup can wait for old page calls AFTER a fence/destroy. This proves
         * only their drain, not native screen/SDK/network disposal. Never releases
         * the owner by itself, including on timeout or interruption. */
        fun awaitPageDrain(timeoutMillis:Long) {
            demand(Looper.myLooper()!=Looper.getMainLooper(),VaultError.UNAVAILABLE)
            demand(timeoutMillis in 1..30_000,VaultError.INVALID)
            val deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
            synchronized(monitor) {
                try {
                    fun owned() { demand(native===this && !disposed,VaultError.LOCKED);uninterrupted() }
                    owned()
                    while(calls.isNotEmpty()) {
                        val remaining=deadline-System.nanoTime()
                        if(remaining<=0) { fenced=true;throw VaultException(VaultError.UNAVAILABLE) }
                        TimeUnit.NANOSECONDS.timedWait(monitor,remaining);owned()
                    }
                    owned()
                } catch(error:InterruptedException) {
                    fenced=true;Thread.currentThread().interrupt();throw VaultException(VaultError.LOCKED)
                }
            }
        }
        /** Safe under identity monitors: short fence only, no cleanup or callback. */
        fun fence()=synchronized(monitor) {
            if(native===this && !disposed) { fenced=true;monitor.notifyAll() }
        }
        /** Caller has already awaited exact screen/owner/store-use cleanup. This is
         * not a close() shortcut: call in finally only AFTER that disposal completes.
         * Early completion with old page workers still running is refused. */
        fun finishDisposed()=synchronized(monitor) {
            if(disposed)return@synchronized
            demand(native===this && calls.isEmpty(),VaultError.CONFLICT)
            fenced=true;disposed=true;native=null;epoch++;monitor.notifyAll()
        }
    }

    /** Reload/background may fence without awaiting work on Main. Never releases
     * a reserved owner: late slot restoration must finish its exact disposal first. */
    fun pageChanged()=synchronized(monitor) {
        epoch++;native?.fence();monitor.notifyAll()
    }
    override fun close()=synchronized(monitor) {
        destroyed=true;epoch++;native?.fence();monitor.notifyAll()
    }
}
