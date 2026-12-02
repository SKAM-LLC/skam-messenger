package com.skammessenger.history

import com.skammessenger.host.*

import com.skammessenger.host.JSObject
import org.json.JSONObject

/** Common NativeText route adapter. Uninstalled; source authority is the early
 * typed call, not these additional native gateway/page predicates. The actual
 * plugin supplies its existing executor and ticket check. No new owner/resources.
 * Special auth/lifecycle/producer chains must be adapted before enabling factory. */
internal object NativeAccountEntryNativeTextCommon {
    fun trusted(call:NativeAccountEntryNativeTextCall,current:()->Boolean,action:()->Unit):Boolean=
        NativeAccountEntryNativeTextDispatch.main(call) {
            demand(current(),VaultError.UNAVAILABLE)
            action()
        }

    fun enqueue(call:NativeAccountEntryNativeTextCall,submit:(Runnable)->Boolean,
                current:()->Boolean,ticketCurrent:(String)->Boolean,
                action:()->Pair<String,JSONObject>,finished:()->Unit={},failed:()->Unit={}):NativeAccountEntryNativeTextDispatch.Submission {
        val parent=call.requireWork()
        val state=NativeAccountEntryNativeTextDispatch.worker(call,submit,{
            demand(current(),VaultError.LOCKED)
            val (ticket,result)=action()
            NativeAccountEntryNativeTextDispatch.main(call) {
                demand(current() && ticketCurrent(ticket),VaultError.LOCKED)
                val text=result.toString() ?: throw VaultException(VaultError.INVALID)
                // Serialization may invoke native code: do not arm a reply to an
                // entry that changed during it. Ingress still checks final source.
                demand(current() && ticketCurrent(ticket),VaultError.LOCKED)
                call.requireWork().reply(Result.success(JSObject(text)),{current() && ticketCurrent(ticket)})
            }
        },finished,failed)
        if(state!=NativeAccountEntryNativeTextDispatch.Submission.ACCEPTED)
            parent.reply(Result.failure(VaultException(VaultError.UNAVAILABLE)))
        // Reply intent never proves worker/cleanup/transport completion, including
        // a sender that may have started before throwing or falsely refusing.
        return state
    }
}
