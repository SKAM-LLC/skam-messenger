package com.skammessenger.history

import android.os.Handler
import android.os.Looper
import java.io.Closeable
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Async private dispatch, NOT installed bridge policy. Admit on trusted Main
 * before the FIRST queue; the original runnable carries this exact Registration.
 * Work.fork BEFORE each worker/prompt/cleanup queue, then close only after actual
 * terminal cleanup. A cancelled request, result discard, executor shutdown or
 * PluginCall.release is never cleanup proof. Source/ticket/identity stay with
 * callers; no store/account/auth/prompt or new worker executor is created here. */
internal class NativeAccountEntryAsyncCalls<T>(private val page:NativeAccountEntryPrivatePage) {
    private val main=Handler(Looper.getMainLooper())
    private val monitor=Any()
    private val queued=IdentityHashMap<Any,Pending>()

    /** current is native exact source/document; Main-only, never reconstructed
     * from JS options or current callbackId. write is the FINAL immutable endpoint
     * emission; its Completion needs actual transport proof or prestart refusal. */
    fun admit(key:Any,current:()->Boolean,write:(Result<T>,NativeAccountEntryPrivateCalls.Completion)->Unit,
              discard:()->Unit):Registration {
        onMain();demand(current(),VaultError.UNAVAILABLE)
        val pending=Pending(page.begin(page.pageEpoch()),current,write,discard)
        val accepted=synchronized(monitor) { if(queued.containsKey(key))false else {queued[key]=pending;true} }
        if(!accepted) {pending.use.close();throw VaultException(VaultError.CONFLICT)}
        return Registration(key,pending)
    }
    /** Runs on the original plugin worker, no additional queue. Callback may
     * schedule only already-forked Work; root disposal cannot end those children.
     * Exceptions become one checked private result; cleanup remains independent. */
    fun dispatch(registration:Registration,body:(Work)->Unit):Boolean {
        demand(Looper.myLooper()!=Looper.getMainLooper(),VaultError.UNAVAILABLE)
        if(registration.owner!==this)return false
        val pending=registration.claim() ?: return false
        val root=Work(pending,pending.use)
        try {root.requireCurrent();body(root)}
        catch(error:Throwable) {root.reply(Result.failure(error))}
        finally {root.close()}
        return true
    }
    inner class Registration internal constructor(private val key:Any,private val pending:Pending):Closeable {
        internal val owner get()=this@NativeAccountEntryAsyncCalls
        internal fun matches(value:Pending):Boolean=pending===value
        internal fun claim():Pending?=synchronized(monitor) {
            if(queued[key]===pending) {queued.remove(key);pending} else null
        }
        fun cancelUnclaimed(cleanup:()->Unit):Boolean {
            val removed=synchronized(monitor) {if(queued[key]===pending) {queued.remove(key);true} else false}
            if(removed)try {cleanup()} finally {pending.use.close()}
            return removed
        }
        override fun close() {cancelUnclaimed {}}
    }
    /** One Work belongs to one actual actor; methods and its terminal close are
     * not invoked concurrently by that actor. Different actors need forks. */
    inner class Work internal constructor(private val pending:Pending,private val use:NativeAccountEntryPrivatePage.Use):Closeable {
        init {pending.actors.incrementAndGet()}
        private val ended=AtomicBoolean(false)
        internal fun belongsTo(registration:Registration):Boolean=
            registration.owner===this@NativeAccountEntryAsyncCalls && registration.matches(pending)
        fun requireCurrent() {demand(!ended.get(),VaultError.LOCKED);use.requireCurrent()}
        /** Exact native document/source guard for prompt launch and callbacks.
         * Main only; never substitute the current URL or a JS account/ticket. */
        internal fun requireSourceOnMain() {
            onMain();requireCurrent();demand(pending.current(),VaultError.UNAVAILABLE)
            requireCurrent() // A native source predicate can reenter page invalidation.
        }
        /** Acquire before queueing. If submission may have started and throws,
         * retain Work until actual completion; only proven prestart rejection
         * allows immediate close. Cleanup after fencing must use an existing Work. */
        fun fork():Work {requireCurrent();return Work(pending,use.fork())}
        /** Exact actor cancellation REQUEST; this callback itself is retained by
         * PrivatePage. Async cancellation needs its own previously held Work. */
        fun onCancel(request:()->Unit):Closeable {
            demand(!ended.get(),VaultError.LOCKED);return use.onCancel(request)
        }
        /** Main continuation retains one independent child through action and
         * native refusal cleanup. The action must fork before scheduling further
         * work. refused may run AFTER partial action start: it must tolerate that
         * state and must not infer absence of mutation or dispose a live actor.
         * Async refusal cleanup needs a previously held fork. No payload/error
         * may enter the ordinary Capacitor resolver. */
        fun postMain(action:(Work)->Unit,refused:()->Unit):Boolean {
            val child=try {fork()} catch(_:Throwable) {safely(refused);return false}
            val accepted=try {main.post {
                try {child.requireCurrent();demand(pending.current(),VaultError.UNAVAILABLE);action(child)}
                catch(_:Throwable) {safely(refused)} finally {child.close()}
            }} catch(_:Throwable) {false}
            if(!accepted)try {safely(refused)} finally {child.close()}
            return accepted
        }
        /** One final outcome, independent of outstanding worker/prompt/cleanup.
         * Returning true means claimed reply intent, NOT emitted/transport done.
         * No retry after failed/missing delivery; stale result is native discard. */
        fun reply(outcome:Result<T>,finalCurrent:()->Boolean={true}):Boolean {
            if(ended.get())return false // late root cannot consume its active child's reply
            if(!pending.replied.compareAndSet(false,true))return false
            val payload=AtomicReference<Result<T>?>(outcome)
            val completion=try {NativeAccountEntryPrivateCalls.Completion(use.fork(),finalCurrent)}
            catch(_:Throwable) {payload.set(null);safely(pending.discard);return true}
            var started=false
            use.postReply({
                demand(pending.current(),VaultError.UNAVAILABLE)
                completion.requireCurrent()
                val result=payload.getAndSet(null) ?: throw VaultException(VaultError.UNAVAILABLE)
                started=true;pending.write(result,completion)
            },{
                payload.set(null)
                if(!started)completion.finish() // possible-start throw must retain transport
                pending.discard()
            })
            return true
        }
        /** Caller attests actual work/cleanup terminal; never closes siblings. */
        override fun close() {
            if(!ended.compareAndSet(false,true))return
            try {
                // A claimed async call may terminate without any reply. Cancel
                // only its UNSENT reservation after the final actual actor; root
                // return while a child is live must not retire that child's port.
                if(pending.actors.decrementAndGet()==0 && !pending.replied.get())safely(pending.discard)
            } finally {use.close()}
        }
    }
    internal inner class Pending(val use:NativeAccountEntryPrivatePage.Use,val current:()->Boolean,
                                val write:(Result<T>,NativeAccountEntryPrivateCalls.Completion)->Unit,val discard:()->Unit) {
        val replied=AtomicBoolean(false)
        val actors=AtomicInteger()
    }
    private fun safely(action:()->Unit) {try {action()} catch(_:Throwable) {}}
    private fun onMain()=demand(Looper.myLooper()==Looper.getMainLooper(),VaultError.UNAVAILABLE)
}
