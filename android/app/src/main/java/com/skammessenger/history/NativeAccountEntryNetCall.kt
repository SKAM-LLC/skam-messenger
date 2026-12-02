package com.skammessenger.history

import com.skammessenger.host.*

import com.skammessenger.host.JSObject
import com.skammessenger.host.ModuleCall

/** Typed private Net call: the original plugin worker claims the early native Registration
 * and runs the Net route inside its Work; every ordinary Capacitor response leaf refuses, so an answer goes only through
 * that Work (NetPlugin forks it for the actor that answers later). The listener routes never reach Plugin's base bodies:
 * [route] runs instead (NativeAccountEntryNetIngress). Mirrors NativeAccountEntryNativeTextCall. */
internal class NativeAccountEntryNetCall private constructor(
    callbackId:String,method:String,data:JSObject,
    private val scope:NativeAccountEntryAsyncCalls<JSObject>,
    private val registration:NativeAccountEntryAsyncCalls<JSObject>.Registration,
    private val discardQueued:()->Unit,
    private val route:((NativeAccountEntryAsyncCalls<JSObject>.Work)->Unit)?
):ModuleCall("Net",callbackId,method,data,NativeEntryCalls.UNANSWERABLE) {
    private val active=ThreadLocal<NativeAccountEntryAsyncCalls<JSObject>.Work>()
    /** On the ORIGINAL plugin worker, before PluginHandle.invoke: false when cancelled or claimed twice (nothing ran). */
    fun invoke(action:Runnable):Boolean=scope.dispatch(registration) {work->
        val own=route
        if(own!=null) {own(work);return@dispatch}
        demand(active.get()==null,VaultError.CONFLICT);work.requireCurrent();active.set(work)
        try {action.run()} finally {active.remove()}
    }
    /** The route's Work, on its worker during the original body only; fork it for a later answer. */
    internal fun requireWork():NativeAccountEntryAsyncCalls<JSObject>.Work=
        (active.get() ?: throw VaultException(VaultError.UNAVAILABLE)).also {it.requireCurrent()}
    fun cancelQueued() {registration.cancelUnclaimed(discardQueued)}
    companion object {
        /** A typed Net call made natively (NativeSessionCalls): the same admission as
         * the page's, its answer written to [write] instead of the page. */
        fun create(callbackId:String,method:String,data:JSObject,
                   scope:NativeAccountEntryAsyncCalls<JSObject>,current:()->Boolean,
                   write:(Result<JSObject>,NativeAccountEntryPrivateCalls.Completion)->Unit,
                   discard:()->Unit):NativeAccountEntryNetCall {
            demand(callbackId!=ModuleCall.CALLBACK_ID_DANGLING,VaultError.UNAVAILABLE)
            val registration=scope.admit(Any(),current,write,discard)
            return try {NativeAccountEntryNetCall(callbackId,method,data,scope,registration,discard,null)}
            catch(error:Throwable) {registration.cancelUnclaimed(discard);throw error}
        }
        internal fun registered(callbackId:String,method:String,data:JSObject,
                                scope:NativeAccountEntryAsyncCalls<JSObject>,
                                registration:NativeAccountEntryAsyncCalls<JSObject>.Registration,discard:()->Unit,
                                route:((NativeAccountEntryAsyncCalls<JSObject>.Work)->Unit)?):NativeAccountEntryNetCall=
            NativeAccountEntryNetCall(callbackId,method,data,scope,registration,discard,route)
    }
    // Independent sinks in Capacitor 6.2.1: refuse each before logging or touching the shared reply proxy.
    override fun resolve(data:JSObject?) {unavailableResponse()}
    override fun resolve() {unavailableResponse()}
    override fun reject(msg:String?,code:String?,ex:Exception?,data:JSObject?) {unavailableResponse()}
    override fun setKeepAlive(keepAlive:Boolean?) {demand(keepAlive==false,VaultError.UNAVAILABLE)}
    private fun unavailableResponse():Nothing=throw VaultException(VaultError.UNAVAILABLE)
}
