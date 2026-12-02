package com.skammessenger.history

import android.os.Handler
import android.os.Looper
import com.skammessenger.CryptoPlugin
import com.skammessenger.MainActivity
import com.skammessenger.host.JSObject
import java.util.concurrent.atomic.AtomicLong

/** The vault's creation and restore with no page. They stay where they are
 * pinned - CryptoPlugin's own createAndSeal / unlock, which take only an admitted call (NativeAccountEntryCryptoCall) - and
 * keep every check of theirs; only who admits the call changed. The page's document did it before (the relay, the document
 * challenge and the reply receipt); now the native session does, on Main, against the native entry's epoch, and the call
 * runs on the modules' worker as the page's did on Capacitor's. A first setup the vault made goes straight to the native
 * entry (MainActivity.startNativeFirstSetup) once the answer is out - what the page's receipt did. Main. */
internal class NativeVaultCalls(private val activity:MainActivity,private val page:NativeAccountEntryPrivatePage) {
    private val calls=NativeAccountEntryPrivateCalls<JSObject>(page)
    private val main=Handler(Looper.getMainLooper())

    /** [method]: "createAndSeal" or "unlock" (a restore by the phrase window's one-time handle); [data] as secrets.js made it
     * ({randomSeal, name[, add]} or {phrase, randomSeal, name[, add]}). [done] once, on Main. */
    fun ask(crypto:CryptoPlugin,method:String,data:JSObject,answer:(Result<JSObject>)->Unit) {
        demand(Looper.myLooper()==Looper.getMainLooper(),VaultError.UNAVAILABLE)
        val once=java.util.concurrent.atomic.AtomicBoolean(false)
        val done={ r:Result<JSObject> -> if(once.compareAndSet(false,true))answer(r) }
        demand(method in METHODS,VaultError.UNAVAILABLE)
        val epoch=page.pageEpoch()
        val current={ epoch==page.pageEpoch() && !activity.isFinishing && !activity.isDestroyed }
        lateinit var admitted:NativeAccountEntryCryptoCall
        val call=try {
            NativeAccountEntryCryptoCall.create("native-vault-"+SEQUENCE.incrementAndGet(),method,data,calls,current,
                write={ result,completion ->
                    try {
                        val first=if(result.isSuccess)admitted.firstSetup() else null
                        main.post {
                            done(result)
                            if(first!=null) try { first.requireCurrent();if(current())activity.startNativeFirstSetup(first) } catch(_:Throwable) { }
                        }
                    } finally { completion.finish() }
                },discard={}).also { admitted=it }
        } catch(error:Throwable) { done(Result.failure(error));return }
        val queued=crypto.execute(Runnable {
            try {
                when(method) {
                    "createAndSeal" -> crypto.createAndSeal(call)
                    "unlock" -> crypto.unlock(call)
                }
            } catch(error:Throwable) { runCatching { call.cancelQueued() };main.post { done(Result.failure(error)) } }
        })
        // The modules' worker is gone (the activity is being destroyed): the admitted call is cancelled, not left queued.
        if(!queued) { runCatching { call.cancelQueued() };done(Result.failure(VaultException(VaultError.UNAVAILABLE))) }
    }

    private companion object {
        val METHODS=setOf("createAndSeal","unlock")
        val SEQUENCE=AtomicLong()
    }
}
