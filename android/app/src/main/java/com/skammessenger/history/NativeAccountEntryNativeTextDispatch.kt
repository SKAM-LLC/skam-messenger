package com.skammessenger.history

import com.skammessenger.host.*

import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean

/** Original-call continuation adapter for the prepared NativeText integration.
 * Does not own or create an executor, Activity, account, gateway, prompt or store.
 * Actual plugin must call within invoke/inWork, before EVERY queue. Uninstalled.
 * sender(false) is PROVEN prestart refusal; a throw is ambiguous and cannot close
 * the actor. Actual operation/cleanup owns its Work through the terminal finally. */
internal object NativeAccountEntryNativeTextDispatch {
    enum class Submission { ACCEPTED, REFUSED, AMBIGUOUS }
    fun main(call:NativeAccountEntryNativeTextCall,action:()->Unit):Boolean {
        val root=call.requireWork()
        return root.postMain({work->
            try {call.inWork(work,action)} catch(error:Throwable) {work.reply(Result.failure(error))}
        },{}) // Fenced/refused continuation is native discard, not an ordinary reply.
    }

    /** finished must be short thread-safe native cleanup (e.g. code wipe), safe
     * on the submitting thread after confirmed rejection. SQL/auth/SDK cleanup
     * needs its own ALREADY held actor and queue; never infer it from this return.
     * failed records native scope failure separately from public replies/drain. */
    fun worker(call:NativeAccountEntryNativeTextCall,sender:(Runnable)->Boolean,action:()->Unit,
               finished:()->Unit={},failed:()->Unit={}):Submission {
        val root=call.requireWork();val work=root.fork();val claimed=AtomicBoolean(false);val inlineFault=AtomicBoolean(false)
        val task=Runnable {
            // A broken inline-on-Main sender proves no terminal worker cleanup.
            // Leave the actor retained; its owner must obtain actual cleanup proof.
            if(Looper.myLooper()==Looper.getMainLooper()) {inlineFault.set(true);safely(failed);return@Runnable}
            if(!claimed.compareAndSet(false,true))return@Runnable
            try {call.inWork(work,action)} catch(error:Throwable) {work.reply(Result.failure(error))}
            finally {finish(work,finished,failed)}
        }
        val accepted=try {sender(task)} catch(_:Throwable) {safely(failed);return Submission.AMBIGUOUS}
        if(!accepted) {
            if(inlineFault.get())return Submission.AMBIGUOUS // port already ran on Main: refusal is not proof
            if(claimed.compareAndSet(false,true)) {finish(work,finished,failed);return Submission.REFUSED}
            safely(failed);return Submission.AMBIGUOUS // broken port: false after actual start
        }
        return if(inlineFault.get())Submission.AMBIGUOUS else Submission.ACCEPTED
    }
    private fun finish(work:NativeAccountEntryAsyncCalls<com.skammessenger.host.JSObject>.Work,finished:()->Unit,failed:()->Unit) {
        try {finished()} catch(_:Throwable) {safely(failed)} finally {work.close()}
    }
    private fun safely(action:()->Unit) {try {action()} catch(_:Throwable) {}}
}
