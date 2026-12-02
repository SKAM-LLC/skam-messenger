package com.skammessenger.history

/** What a failed sign-in of an open V2 entry means (connection.js nativeReconnectFailed / handleNativeLoginRefusal). */
internal enum class SignInRefusal {
    /** The entry ended (its vault locked): it asks for its code as any lock does; no more tries. */
    LOCK,
    /** The server refuses this version: the update window, no more tries. */
    UPDATE,
    /** Blocked by the SKAM administration: the locked notice, no more tries. */
    SUSPENDED,
    /** The account is deleted on the server: its erase if this phone asked for it, otherwise said and closed; no more tries. */
    DELETED,
    /** Anything else: tried again later. */
    RETRY,
}

/**
 * A lost connection of an open V2 entry is signed in again on the entry's own line,
 * never locking it - 1, 2, 5, 10 s, then every 30 s, each ±20 %. Offline jumps to the 30 s step; in the background without a
 * call nothing is tried until the app is back or the network returns; a refusal the server may lift (AUTH_REJECTED) is asked
 * again only at the slow end; a refusal that ends trying stops it. The policy of the page's loop (connection.js
 * scheduleNativeReconnect / runNativeReconnect), pure: the caller owns the timer and the attempt. Not thread-safe.
 */
internal class NativeReconnectPolicy(private val random:()->Double={ Math.random() }) {
    companion object {
        val STEPS_MS=longArrayOf(1000,2000,5000,10000,30000)
        /** The server's words for a suspended account (server/moderation.js), when it gives no code. */
        const val SUSPENDED_TEXT="Аккаунт заблокирован администрацией SKAM"
        private val DELETED=Regex("^Account (permanently )?deleted$")
        /** What [code] / [message] of a failed sign-in means. */
        fun classify(code:String?,message:String?):SignInRefusal = when {
            code=="LOCKED" -> SignInRefusal.LOCK
            code=="CLIENT_UPDATE_REQUIRED" -> SignInRefusal.UPDATE
            code=="ACCOUNT_SUSPENDED" || message==SUSPENDED_TEXT -> SignInRefusal.SUSPENDED
            message!=null && DELETED.matches(message) -> SignInRefusal.DELETED
            else -> SignInRefusal.RETRY
        }
    }
    /** The first sign-in finished: a loss from now on is reconnected. */
    var ready=false;private set
    /** The connection is lost and not back yet. */
    var lost=false;private set
    /** An attempt is under way (one at a time). */
    var busy=false;private set
    /** A refusal ended trying (update, suspended, deleted, lock): nothing is scheduled any more. */
    var ended:SignInRefusal?=null;private set
    var step=0;private set

    fun markReady() { ready=true }
    fun markLost() { lost=true }
    /** How long until the next attempt (ms), or null when none is due: not ready, not lost, busy or ended. [now]: the network
     * came back or the app is on screen again - at once, unless offline. */
    fun next(now:Boolean,online:Boolean):Long? {
        if(!ready || !lost || busy || ended!=null)return null
        if(!online)step=STEPS_MS.size-1
        val base=if(now && online)0L else STEPS_MS[minOf(step,STEPS_MS.size-1)]
        return Math.round(base*(0.8+random()*0.4))
    }
    /** Whether an attempt should start now (the timer fired): never in the background without a call, never offline
     * (then [next] waits at the slow end). */
    fun shouldTry(background:Boolean,inCall:Boolean,online:Boolean):Boolean {
        if(!ready || !lost || busy || ended!=null)return false
        if(background && !inCall)return false
        if(!online) { step=STEPS_MS.size-1;return false }
        return true
    }
    fun started() { busy=true }
    /** Signed in again: [open] whether the connection stayed up through it (a drop meanwhile is tried again). */
    fun succeeded(open:Boolean) { busy=false;step=0;lost=!open }
    /** The attempt failed; true when another is to be scheduled. */
    fun failed(code:String?,message:String?):Boolean {
        busy=false
        val r=classify(code,message)
        if(r!=SignInRefusal.RETRY) { ended=r;return false }
        step=if(code=="AUTH_REJECTED")STEPS_MS.size-1 else minOf(step+1,STEPS_MS.size-1)
        return true
    }
    /** The attempt could not run now (the page's own one still going): asked again at the same step. */
    fun deferred() { busy=false }
    /** The entry closed (a lock, another account): nothing more. */
    fun stop() { ended=ended ?: SignInRefusal.LOCK;busy=false }
}
