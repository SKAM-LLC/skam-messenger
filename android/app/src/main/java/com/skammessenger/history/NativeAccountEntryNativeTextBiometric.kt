package com.skammessenger.history

import com.skammessenger.host.*

import android.os.CancellationSignal
import android.os.Looper
import com.skammessenger.host.JSObject
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher

/** Producer -> exact prompt -> captured worker cleanup integration. Uninstalled.
 * Called inside original typed Work, before queueing. Ports use the existing
 * executor/store/gateway and exact creator; no current-vault cleanup, retry or
 * auth success is synthesized. Successful open must explicitly transfer its
 * binding before cleanup; enrollment abandonment must preserve a durable commit.
 * The host must independently prove first scope/SDK cleanup, not CallDrain. */
internal object NativeAccountEntryNativeTextBiometric {
    internal interface Pending {
        /** Main reservation is owned before any worker queue; produce off Main. */
        fun produce():Owned
        /** Captured pre-producer reservation cleanup, not current-id lookup. */
        fun close()
    }
    internal interface Owned {
        val cipher:Cipher
        fun currentOnMain():Boolean
        fun currentOnWorker():Boolean
        fun finalCurrent():Boolean
        fun finish(authorized:Cipher):JSObject
        /** Actual captured creator cleanup, always off Main, including fence. */
        fun close()
    }

    fun start(call:NativeAccountEntryNativeTextCall,submit:(Runnable)->Boolean,
              cleanupSubmit:(Runnable)->Boolean,prepare:()->Pending,
              launch:(Cipher,CancellationSignal,(Cipher?)->Unit)->NativeAccountEntryBiometricPrompt.Launch,
              failed:(Throwable)->Unit):NativeAccountEntryNativeTextDispatch.Submission {
        val parent=call.requireWork()
        parent.requireSourceOnMain() // BEFORE reservation/acquisition, not only prompt launch.
        val reservationCleanup=parent.fork() // BEFORE prepare/reservation and every queue.
        val pending=try {prepare()} catch(error:Throwable) {reservationCleanup.close();throw error}
        val transferred=AtomicBoolean(false);val cleanupQueued=AtomicBoolean(false);val cleanupClaimed=AtomicBoolean(false)
        val finished={
            if(transferred.get())reservationCleanup.close()
            else if(cleanupQueued.compareAndSet(false,true)) {
                val cleanupTask=Runnable {
                    if(Looper.myLooper()==Looper.getMainLooper()) {report(failed,VaultException(VaultError.UNAVAILABLE));return@Runnable}
                    if(!cleanupClaimed.compareAndSet(false,true))return@Runnable
                    try {pending.close()} catch(error:Throwable) {report(failed,error)}
                    finally {reservationCleanup.close()}
                }
                try {if(!cleanupSubmit(cleanupTask))report(failed,VaultException(VaultError.UNAVAILABLE))}
                catch(error:Throwable) {report(failed,error)} // ambiguous: do not retire cleanup.
            }
        }
        val state=try {NativeAccountEntryNativeTextDispatch.worker(call,submit,{
            val work=call.requireWork()
            val actor=NativeAccountEntryProducedResource.handoff(pending::produce,{owned->
                NativeAccountEntryBiometricPrompt.reserve(work,owned.cipher,{task->
                    if(!submit(task))throw RejectedExecutionException("Native biometric cleanup refused")
                },owned::finish,owned::close,owned::currentOnMain,owned::currentOnWorker,
                    owned::finalCurrent,failed)
            },{owned->
                try {owned.close()} catch(error:Throwable) {report(failed,error);throw error}
            })
            transferred.set(true)
            // Owned is transferred to the already-held prompt/cleanup actors.
            // launch catches its own queue/platform ambiguity and retains them.
            try {actor.launch(launch)} catch(error:Throwable) {
                report(failed,error)
                try {actor.abandonBeforeLaunch()} catch(cleanup:Throwable) {
                    if(cleanup!==error)error.addSuppressed(cleanup);report(failed,cleanup)
                }
                throw error
            }
        },finished,failed={report(failed,VaultException(VaultError.UNAVAILABLE))})}
        catch(error:Throwable) {finished();throw error}
        if(state!=NativeAccountEntryNativeTextDispatch.Submission.ACCEPTED)
            parent.reply(Result.failure(VaultException(VaultError.UNAVAILABLE)))
        return state
    }
    private fun report(failed:(Throwable)->Unit,error:Throwable) {
        try {failed(error)} catch(report:Throwable) {if(report!==error)error.addSuppressed(report)}
    }
}
