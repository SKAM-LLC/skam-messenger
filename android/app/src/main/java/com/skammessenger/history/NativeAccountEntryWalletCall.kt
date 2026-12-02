package com.skammessenger.history

import com.skammessenger.host.*

import com.skammessenger.host.JSObject
import com.skammessenger.host.ModuleCall
import com.skammessenger.NativeIdentitySession
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Typed private Wallet call: the original plugin worker claims the early
 * native Registration and runs the Wallet route inside its Work. The route holds one answer port, forked from that Work in
 * its original body; the actor that finishes (the prompt, the SDK or pot worker, the activity result) answers through it
 * once. Every ordinary Capacitor response leaf refuses. [owner] is the account identity captured at admission (null for the
 * public routes or when no account was open); the page never names it. Mirrors NativeAccountEntryNetCall. */
internal class NativeAccountEntryWalletCall private constructor(
    callbackId:String,method:String,data:JSObject,
    private val scope:NativeAccountEntryAsyncCalls<JSObject>,
    private val registration:NativeAccountEntryAsyncCalls<JSObject>.Registration,
    private val discardQueued:()->Unit,
    private val owner:NativeIdentitySession?
):ModuleCall("Wallet",callbackId,method,data,NativeEntryCalls.UNANSWERABLE) {
    private val active=ThreadLocal<NativeAccountEntryAsyncCalls<JSObject>.Work>()
    private val port=AtomicReference<NativeAccountEntryAsyncCalls<JSObject>.Work?>()
    private val answered=AtomicBoolean(false)
    /** On the ORIGINAL plugin worker, before PluginHandle.invoke: false when cancelled or claimed twice (nothing ran). A
     * body that throws answers its held port with that failure (the root's own reply is then refused). */
    fun invoke(action:Runnable):Boolean=scope.dispatch(registration) {work->
        demand(active.get()==null,VaultError.CONFLICT);work.requireCurrent();active.set(work)
        try {action.run()}
        catch(error:Throwable) {answer(Result.failure(error));throw error}
        finally {active.remove()}
    }
    /** In the original body only: forks its Work once as this call's answer port. Later calls (an activity result) find
     * the port already held. */
    fun hold() {
        if(port.get()!=null || answered.get())return
        val work=active.get() ?: throw VaultException(VaultError.UNAVAILABLE)
        work.requireCurrent()
        port.set(work.fork())
    }
    fun ok(data:JSObject?)=answer(Result.success(data ?: JSObject()))
    /** [message] is native words (WalletPlugin's sentences, or an exception's own text only when it is one). */
    fun fail(message:String?,code:String?)=answer(Result.failure(NativeAccountEntryWalletIngress.PublicWalletFailure(message,code)))
    /** The plugin is gone (its activity destroyed after the page closed): the port closes without an answer, retiring its
     * unsent reservation. A late actor's answer is then nothing. */
    fun abandon() {if(answered.compareAndSet(false,true))port.getAndSet(null)?.close()}
    private fun answer(outcome:Result<JSObject>) {
        if(!answered.compareAndSet(false,true))return
        val work=port.getAndSet(null) ?: return // not held yet: the root replies in dispatch
        try {work.reply(outcome)} finally {work.close()}
    }
    /** The account this call was made for, while it is still the open one: the same identity object as at admission (a
     * relock or reload of the same key is another identity). */
    fun ownerKey():String {
        val session=owner ?: throw NativeAccountEntryWalletIngress.PublicWalletFailure("Разблокируйте мессенджер",null)
        try {session.requireCurrent()}
        catch(_:Throwable) {throw NativeAccountEntryWalletIngress.PublicWalletFailure(NativeAccountEntryWalletIngress.ACCOUNT_CHANGED,"ACCOUNT_CHANGED")}
        return session.account
    }
    fun cancelQueued() {registration.cancelUnclaimed(discardQueued)}
    companion object {
        internal fun registered(callbackId:String,method:String,data:JSObject,
                                scope:NativeAccountEntryAsyncCalls<JSObject>,
                                registration:NativeAccountEntryAsyncCalls<JSObject>.Registration,discard:()->Unit,
                                owner:NativeIdentitySession?):NativeAccountEntryWalletCall=
            NativeAccountEntryWalletCall(callbackId,method,data,scope,registration,discard,owner)
    }
    // Independent sinks in Capacitor 6.2.1: refuse each before logging or touching the shared reply proxy.
    override fun resolve(data:JSObject?) {unavailableResponse()}
    override fun resolve() {unavailableResponse()}
    override fun reject(msg:String?,code:String?,ex:Exception?,data:JSObject?) {unavailableResponse()}
    override fun setKeepAlive(keepAlive:Boolean?) {demand(keepAlive==false,VaultError.UNAVAILABLE)}
    private fun unavailableResponse():Nothing=throw VaultException(VaultError.UNAVAILABLE)
}
