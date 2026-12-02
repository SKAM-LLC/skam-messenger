package com.skammessenger

import com.skammessenger.host.*

import android.os.Handler
import android.os.Looper
import com.skammessenger.host.JSObject
import com.skammessenger.host.ModuleCall
import com.skammessenger.history.NativeAccountEntryWalletIngress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** A Wallet call a native screen makes itself, never the page
 * (no JS can make one). Like the page's typed call (history/NativeAccountEntryWalletCall) it carries the account identity
 * captured natively when it was made ([owner]): WalletPlugin acts only for that account while it is still the open one, and
 * answers once through [done] on the main thread - (data, null, null) on success, (null, words, code) on a refusal in the
 * wallet's own words. Every ordinary response refuses. */
internal class NativeWalletCall(method:String,data:JSObject,private val owner:NativeIdentitySession,
                                private val done:(JSObject?,String?,String?)->Unit)
    :ModuleCall("Wallet","native-wallet-"+SEQUENCE.incrementAndGet(),method,data,REFUSED) {
    companion object {
        private val SEQUENCE=AtomicLong()
        private val main=Handler(Looper.getMainLooper())
        /** Its ordinary answer is never used: WalletPlugin answers it through [ok] / [fail] only. */
        private val REFUSED=object:ModuleCall.Answer {
            override fun resolved(data:JSObject?)=throw IllegalStateException("A native wallet call answers through WalletPlugin only")
            override fun rejected(message:String?,code:String?,error:Exception?,data:JSObject?)=throw IllegalStateException("A native wallet call answers through WalletPlugin only")
        }
    }
    private val answered=AtomicBoolean(false)
    fun ok(data:JSObject?) { if(answered.compareAndSet(false,true)) { val d=data ?: JSObject();main.post { done(d,null,null) } } }
    fun fail(message:String?,code:String?) {
        if(answered.compareAndSet(false,true)) { val m=message ?: NativeAccountEntryWalletIngress.UNAVAILABLE;main.post { done(null,m,code) } }
    }
    /** The plugin is gone (its activity destroyed): the call ends without an answer. */
    fun abandon() { answered.set(true) }
    /** The account this call was made for, while it is still the open one (a relock or another account refuses). */
    fun ownerKey():String {
        try { owner.requireCurrent() }
        catch(_:Throwable) { throw NativeAccountEntryWalletIngress.PublicWalletFailure(NativeAccountEntryWalletIngress.ACCOUNT_CHANGED,"ACCOUNT_CHANGED") }
        return owner.account
    }
    override fun resolve(data:JSObject?) { refused() }
    override fun resolve() { refused() }
    override fun reject(msg:String?,code:String?,ex:Exception?,data:JSObject?) { refused() }
    override fun setKeepAlive(keepAlive:Boolean?) { if(keepAlive!=false)refused() }
    private fun refused():Nothing=throw IllegalStateException("A native wallet call answers through WalletPlugin only")
}
