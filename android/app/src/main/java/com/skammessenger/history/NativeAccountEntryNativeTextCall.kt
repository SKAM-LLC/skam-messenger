package com.skammessenger.history

import com.skammessenger.host.*

import com.skammessenger.host.JSObject
import com.skammessenger.host.ModuleCall

/** Future typed NativeText call; factory currently uninstalled. No late-current
 * epoch/callback lookup, inherited response fallback or automatic slot admission.
 * Caller must validate the pinned public method allowlist and exact native
 * source/document before create; this factory does not infer either from data.
 * Actual NativeText methods must receive the dispatch Work, fork before all
 * async queues/prompts/cleanup, and use Work.reply instead of resolve/reject. */
internal class NativeAccountEntryNativeTextCall private constructor(
    callbackId:String,method:String,data:JSObject,
    private val scope:NativeAccountEntryAsyncCalls<JSObject>,
    private val registration:NativeAccountEntryAsyncCalls<JSObject>.Registration,
    private val discardQueued:()->Unit
):ModuleCall("NativeText",callbackId,method,data,NativeEntryCalls.UNANSWERABLE) {
    private val active=ThreadLocal<NativeAccountEntryAsyncCalls<JSObject>.Work>()
    fun dispatch(action:(NativeAccountEntryAsyncCalls<JSObject>.Work)->Unit):Boolean=scope.dispatch(registration,action)
    /** Future vendor invokes this on its ORIGINAL plugin worker. The native
     * Registration is claimed before PluginHandle.invoke; every original method
     * sees only this call's Work, never a late callback/epoch lookup. */
    fun invoke(action:Runnable):Boolean=dispatch {work->inWork(work) {action.run()}}
    internal fun requireWork():NativeAccountEntryAsyncCalls<JSObject>.Work=
        (active.get() ?: throw VaultException(VaultError.UNAVAILABLE)).also {it.requireCurrent()}
    /** Internal continuations carry a previously acquired exact Work. Not a
     * PluginMethod/JS capability; no nested binding, and thread context is always
     * removed before returning to the shared worker or Main queue. */
    internal fun inWork(work:NativeAccountEntryAsyncCalls<JSObject>.Work,action:()->Unit) {
        demand(work.belongsTo(registration),VaultError.UNAVAILABLE)
        demand(active.get()==null,VaultError.CONFLICT);work.requireCurrent();active.set(work)
        try {action()} finally {active.remove()}
    }
    fun cancelQueued() {registration.cancelUnclaimed(discardQueued)}
    companion object {
        internal fun registered(callbackId:String,method:String,data:JSObject,
                                scope:NativeAccountEntryAsyncCalls<JSObject>,
                                registration:NativeAccountEntryAsyncCalls<JSObject>.Registration,
                                discard:()->Unit):NativeAccountEntryNativeTextCall=
            NativeAccountEntryNativeTextCall(callbackId,method,data,scope,registration,discard)
        fun create(callbackId:String,method:String,data:JSObject,
                   scope:NativeAccountEntryAsyncCalls<JSObject>,current:()->Boolean,
                   write:(Result<JSObject>,NativeAccountEntryPrivateCalls.Completion)->Unit,
                   discard:()->Unit):NativeAccountEntryNativeTextCall {
            demand(callbackId!=ModuleCall.CALLBACK_ID_DANGLING,VaultError.UNAVAILABLE)
            val registration=scope.admit(Any(),current,write,discard)
            return try {NativeAccountEntryNativeTextCall(callbackId,method,data,scope,registration,discard)}
            catch(error:Throwable) {registration.cancelUnclaimed(discard);throw error}
        }
    }
    // These are independent sinks in actual Capacitor 6.2.1, not all delegated
    // to resolve/reject. Refuse before logging or touching mutable replyProxy.
    override fun resolve(data:JSObject?) {unavailableResponse()}
    override fun resolve() {unavailableResponse()}
    override fun reject(msg:String?,code:String?,ex:Exception?,data:JSObject?) {unavailableResponse()}
    override fun setKeepAlive(keepAlive:Boolean?) {demand(keepAlive==false,VaultError.UNAVAILABLE)}
    private fun unavailableResponse():Nothing=throw VaultException(VaultError.UNAVAILABLE)
}
