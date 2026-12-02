package com.skammessenger.history

import com.skammessenger.host.*

import com.skammessenger.host.JSObject
import com.skammessenger.host.ModuleCall

/** Typed call for the future trusted Crypto ingress hook. A normal ModuleCall
 * must never acquire a current-page ticket after entering the plugin queue.
 * This factory is NOT installed in Capacitor; only a complete, separately agreed
 * ingress + exact reply-endpoint patch may use it. No slot/account/code authority
 * is accepted from JS. The inherited resolver is not the private reply port. */
internal class NativeAccountEntryCryptoCall private constructor(
    callbackId:String,method:String,data:JSObject,
    private val scope:NativeAccountEntryPrivateCalls<JSObject>,
    private val registration:NativeAccountEntryPrivateCalls<JSObject>.Registration,
    private val discardQueued:()->Unit
):ModuleCall("Crypto",callbackId,method,data,NativeEntryCalls.UNANSWERABLE) {
    /** Native UI handoff metadata only. The exact publication/source remain original;
     * this marker owns/closes no identity and cannot authorize CODE/network/cutover. */
    class FirstSetup internal constructor(private val identity:()->Unit,private val source:()->Unit,val registrationName:String?=null,
                                          /** «Добавить аккаунт» - beside the accounts there, made with a code. */
                                          val adding:Boolean=false) {
        fun requireCurrent() {source();identity()}
        /** Exact bootstrap metadata only. Survives the intentional old-document retirement,
         * but is checked only BEFORE the original producer revokes this identity itself. */
        fun requireIdentityCurrent()=identity()
        internal fun guarded(guard:()->Unit)=FirstSetup(identity,{source();guard()},registrationName,adding)
    }
    private val firstSetup=java.util.concurrent.atomic.AtomicReference<FirstSetup?>(null)
    internal fun retainFirstSetup(identity:()->Unit,source:()->Unit,registrationName:String?=null,adding:Boolean=false) {
        demand(methodName in setOf("createAndSeal","unlockSealed","unlock","unlockWithLockCode"),VaultError.INVALID)
        demand(firstSetup.compareAndSet(null,FirstSetup(identity,source,registrationName,adding)),VaultError.CONFLICT)
    }
    internal fun firstSetup():FirstSetup?=firstSetup.get()
    /** Runs synchronously on the original plugin worker. A stale/duplicate
     * dispatch stays refused; no ordinary ModuleCall/epoch fallback is allowed. */
    fun execute(body:()->JSObject):Boolean=scope.execute(registration,body)

    companion object {
        /** Trusted Main BEFORE any worker queue; native source and immutable
         * document/reply endpoint captured by the caller, never from call.data.
         * write must honor PrivateCalls' actual-terminal Completion contract.
         * Queue refusal must cancelQueued before losing ownership of this call. */
        fun create(callbackId:String,method:String,data:JSObject,
                   scope:NativeAccountEntryPrivateCalls<JSObject>,current:()->Boolean,
                   write:(Result<JSObject>,NativeAccountEntryPrivateCalls.Completion)->Unit,
                   discard:()->Unit):NativeAccountEntryCryptoCall {
            val registration=scope.admit(Any(),current,write,discard)
            return try { NativeAccountEntryCryptoCall(callbackId,method,data,scope,registration,discard) }
            catch(error:Throwable) { registration.close();throw error }
        }
    }
    /** Only removes an unclaimed exact queue ticket; cannot release running work. */
    fun cancelQueued() { registration.cancelUnclaimed(discardQueued) }
}
