package com.skammessenger.history

import android.os.Handler
import android.os.Looper
import java.io.Closeable

/** Native page-operation adapter, not installed bridge policy or authentication.
 * One instance/barrier per native page host; all private plugin routes must share
 * it. Each Use ends only after its actual work/cleanup. Fork BEFORE queueing async
 * work. A cancel callback requests exact-actor cancellation; it never proves done.
 * Slot/account/keys, source/ticket checks and ordinary admission stay with callers.
 * No callbacks or cleanup execute under registry/operation/barrier monitors. */
internal class NativeAccountEntryPrivatePage:Closeable {
    val barrier=NativeAccountEntryBarrier()
    private val main=Handler(Looper.getMainLooper())
    private val registry=Any()
    private val operations=HashSet<Operation>()
    fun pageEpoch():Long=barrier.pageEpoch()

    /** Trusted Main dispatch captures epoch before queueing work; no JS epoch. */
    fun begin(expectedPage:Long):Use {
        onMain()
        val call=barrier.enterPage(expectedPage)
        val operation=Operation(call)
        synchronized(registry) { operations.add(operation) }
        return operation.first
    }

    /** Off-Main nonblocking cancellation request for Host's pre-drain hook.
     * Call only AFTER native reservation. Every old Call still needs actual Use
     * cleanup. A throwing request is reported after requesting ALL other actors. */
    fun cancelBeforeDrain() {
        val snapshot=synchronized(registry) { operations.toList() }
        var failed=false
        snapshot.forEach { if(!it.cancel())failed=true }
        if(failed)throw VaultException(VaultError.UNAVAILABLE)
    }
    fun pageChanged() { onMain();barrier.pageChanged();cancelBeforeDrain() }
    override fun close() { onMain();barrier.close();cancelBeforeDrain() }

    internal inner class Use internal constructor(private val operation:Operation):Closeable {
        private var ended=false // operation.monitor only
        fun requireCurrent() {
            synchronized(operation.monitor) { demand(!ended && !operation.cancelled,VaultError.LOCKED) }
            operation.call.requireCurrent()
        }
        /** This fork must be held through the async actor's actual cleanup. */
        fun fork():Use {
            requireCurrent()
            return synchronized(operation.monitor) {
                demand(!ended && !operation.cancelled,VaultError.LOCKED)
                Use(operation).also { operation.uses.add(it) }
            }
        }
        /** Short thread-safe exact actor request, safe to call after a late bind.
         * Unbinding cannot retract a request already claimed for delivery. Caller
         * must capture an exact nonce/owner, never "cancel whatever is current". */
        fun onCancel(request:()->Unit):Closeable {
            val binding=Binding(request)
            val claimed=synchronized(operation.monitor) {
                demand(!ended,VaultError.LOCKED)
                operation.bindings.add(binding)
                if(operation.cancelled)operation.claim(binding) else null
            }
            if(claimed!=null && !claimed.invoke())throw VaultException(VaultError.UNAVAILABLE)
            return Closeable { synchronized(operation.monitor) {
                operation.bindings.remove(binding);binding.request=null
            } }
        }
        /** Recheck on Main before result/source/ticket delivery; reserve is Main.
         * discard MUST be thread-safe native cleanup/sanitized rejection, including
         * enqueue refusal; do not include private payload or exception text. A hop
         * holds its own Use through delivery/discard cleanup. Worker still closes
         * its original Use independently in its actual terminal finally. */
        fun postReply(deliver:()->Unit,discard:()->Unit):Boolean {
            val hop=try { fork() } catch(_:Throwable) { safely(discard);return false }
            val queued=try { main.post {
                try { hop.requireCurrent();deliver() } catch(_:Throwable) { safely(discard) }
                finally { hop.close() }
            } } catch(_:Throwable) { false }
            if(!queued) { try { safely(discard) } finally { hop.close() } }
            return queued
        }
        override fun close() {
            val last=synchronized(operation.monitor) {
                if(ended)return
                ended=true;operation.uses.remove(this)
                if(operation.uses.isEmpty()) {
                    operation.bindings.forEach { it.request=null };operation.bindings.clear();true
                } else false
            }
            if(last) {
                operation.call.close()
                synchronized(registry) { operations.remove(operation) }
            }
        }
    }
    internal inner class Operation(val call:NativeAccountEntryBarrier.Call) {
        val monitor=Any()
        val uses=HashSet<Use>()
        val bindings=HashSet<Binding>()
        var cancelled=false
        val first=Use(this).also { uses.add(it) }
        /** monitor held: request execution is itself part of actual Call drain,
         * including a late bind concurrent with the original Use's final close. */
        fun claim(binding:Binding):Request? {
            val action=binding.claim() ?: return null
            return Request(action,Use(this).also { uses.add(it) })
        }
        fun cancel():Boolean {
            val claimed=synchronized(monitor) {
                cancelled=true;bindings.mapNotNull { claim(it) }
            }
            var okay=true
            claimed.forEach { if(!it.invoke())okay=false }
            return okay
        }
    }
    internal class Request(private val action:()->Unit,private val use:Use) {
        fun invoke():Boolean=try { runCatching(action).isSuccess } finally { use.close() }
    }
    internal class Binding(var request:(()->Unit)?) {
        fun claim()=request.also { request=null }
    }
    private fun safely(action:()->Unit) { try { action() } catch(_:Throwable) { } }
    private fun onMain()=demand(Looper.myLooper()==Looper.getMainLooper(),VaultError.UNAVAILABLE)
}
