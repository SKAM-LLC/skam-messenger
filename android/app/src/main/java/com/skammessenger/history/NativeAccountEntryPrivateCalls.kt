package com.skammessenger.history

import android.os.Looper
import java.io.Closeable
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicReference

/** Native ingress for synchronous private calls, NOT an installed Capacitor hook.
 * Admit on trusted Main BEFORE the first plugin queue; key is the native call
 * object, never a JS callback ID/epoch. execute runs on the existing worker,
 * without another queue or a new executor. A body must finish all its actual work
 * and cleanup before returning; asynchronous routes need their own Use/forks.
 *
 * write starts the FINAL checked Main emission to an immutable document/reply
 * endpoint, not PluginCall.resolve followed by an unchecked MessageHandler hop.
 * It MUST call Completion.finish only after actual emission/cleanup (including
 * any evaluation callback), or confirmed refusal before starting. Returning or
 * throwing does NOT certify completion. current/discard/write run outside locks. No
 * identity, slot, store, auth or server ownership is created here. */
internal class NativeAccountEntryPrivateCalls<T>(private val page:NativeAccountEntryPrivatePage) {
    private val monitor=Any()
    private val queued=IdentityHashMap<Any,Pending>()

    /** Both ingress source/frame validation and later source validation belong
     * to the native caller. current runs on Main only; a throw fails closed. */
    fun admit(key:Any,current:()->Boolean,write:(Result<T>,Completion)->Unit,discard:()->Unit):Registration {
        onMain()
        demand(current(),VaultError.UNAVAILABLE)
        val pending=Pending(page.begin(page.pageEpoch()),current,write,discard)
        val accepted=synchronized(monitor) {
            if(queued.containsKey(key))false else { queued[key]=pending;true }
        }
        if(!accepted) { pending.use.close();throw VaultException(VaultError.CONFLICT) }
        return Registration(key,pending)
    }

    /** The first queue carries this exact native registration, not a late lookup
     * by key. False means cancelled/duplicate; never run a fallback body. Claim
     * is atomic with cancellation; after claim only actual worker finally and
     * the final reply hop/transport proof can end the page Use. */
    fun execute(registration:Registration,body:()->T):Boolean {
        demand(Looper.myLooper()!=Looper.getMainLooper(),VaultError.UNAVAILABLE)
        if(registration.owner!==this)return false
        val pending=registration.claim() ?: return false
        try {
            val outcome=try {
                pending.use.requireCurrent()
                val value=body()
                pending.use.requireCurrent()
                Result.success(value)
            } catch(error:Throwable) { Result.failure<T>(error) }
            val payload=AtomicReference<Result<T>?>(outcome)
            val completion=try { Completion(pending.use.fork()) } catch(_:Throwable) {
                payload.set(null);safely(pending.discard);return true
            }
            var started=false // A rejected queue runs discard on its worker only.
            pending.use.postReply({
                demand(pending.current(),VaultError.UNAVAILABLE)
                val result=payload.getAndSet(null) ?: throw VaultException(VaultError.UNAVAILABLE)
                started=true
                pending.write(result,completion)
            },{
                payload.set(null)
                // Once the endpoint may have started, even a throwing writer is
                // ambiguous. Only its actual terminal proof ends the transport.
                if(!started)completion.finish()
                pending.discard()
            })
        } finally { pending.use.close() }
        return true
    }

    /** Exact native enqueue refusal/cancel. Removing a queued key prevents a late
     * runnable from entering its body; it is NOT cancellation of a claimed worker.
     * Stale/duplicate handles cannot cancel a replacement with the same key. */
    inner class Registration internal constructor(private val key:Any,private val pending:Pending):Closeable {
        internal val owner get()=this@NativeAccountEntryPrivateCalls
        internal fun claim():Pending?=synchronized(monitor) {
            if(queued[key]===pending) { queued.remove(key);pending } else null
        }
        /** Run native unsent cleanup only if cancellation won the claim race.
         * The exact Use remains held through cleanup, including a throwing one.
         * Callback runs outside the monitor; a claimed worker owns its reply. */
        fun cancelUnclaimed(cleanup:()->Unit):Boolean {
            val removed=synchronized(monitor) {
                if(queued[key]===pending) { queued.remove(key);true } else false
            }
            if(removed)try { cleanup() } finally { pending.use.close() }
            return removed
        }
        override fun close() { cancelUnclaimed {} }
    }
    class Completion internal constructor(private val use:NativeAccountEntryPrivatePage.Use,
                                          private val finalCurrent:()->Boolean={true}) {
        /** Native Main-only final ticket/identity guard; run after serialization
         * before endpoint start. Unrelated default transports preserve true. */
        internal fun requireCurrent() {use.requireCurrent();demand(finalCurrent(),VaultError.LOCKED)}
        /** Native actual terminal proof, not timeout, return, cancel request or
         * PluginCall.release. Idempotent; may run on the actual callback thread. */
        fun finish() { use.close() }
    }
    internal inner class Pending(
        val use:NativeAccountEntryPrivatePage.Use,
        val current:()->Boolean,
        val write:(Result<T>,Completion)->Unit,
        val discard:()->Unit
    )
    private fun safely(action:()->Unit) { try { action() } catch(_:Throwable) { } }
    private fun onMain()=demand(Looper.myLooper()==Looper.getMainLooper(),VaultError.UNAVAILABLE)
}
