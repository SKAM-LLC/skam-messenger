package com.skammessenger.history

import android.os.SystemClock

/** Secrets review 2026-10-20 (point 50, finding 3): SKAM codes typed on the native pad (NativeUnlockPad) for native checks
 * that run in later calls (the wallet gate, the code change, «Скрыть аккаунт»): they wait here, in this process only, under
 * one-time references the page holds instead of the codes - "#h:" and 32 hex digits, which no PIN or pattern can be. A
 * code field of a native method takes such a reference in the code's place ([resolve]). At most four wait; a take, five
 * minutes or a fifth one wipe them. */
internal object NativeTypedCode {
    const val PREFIX="#h:"
    private const val TTL_MS=5*60*1000L
    private const val MAX=8
    private val timer by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private class Held(val code:CharArray,val at:Long)
    private val held=LinkedHashMap<String,Held>()

    /** Keeps [value] (now this object's, wiped when it goes) and answers its reference ("#h:…"). */
    @JvmStatic @Synchronized fun put(value:CharArray):String {
        expire()
        while(held.size>=MAX) { val first=held.keys.first();held.remove(first)?.code?.fill('\u0000') }
        val h=ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        held[h]=Held(value,SystemClock.elapsedRealtime())
        // Review 2026-10-20 (2): wiped at its time even when nothing calls here again.
        runCatching { timer.postDelayed({ synchronized(this) { expire() } },TTL_MS+1000) }
        return PREFIX+h
    }
    /** The code for [ref] once (the caller wipes it), or null when none waits under it. */
    @JvmStatic @Synchronized fun take(ref:String?):CharArray? {
        expire()
        val key=key(ref) ?: return null
        return held.remove(key)?.code
    }
    /** Whether [code] is the one waiting under [ref] (it stays). */
    @JvmStatic @Synchronized fun matches(ref:String?,code:CharArray):Boolean {
        expire()
        val waiting=held[key(ref) ?: return false]?.code ?: return false
        if(waiting.size!=code.size)return false
        var diff=0;for(i in code.indices)diff=diff or (waiting[i].code xor code[i].code);return diff==0
    }
    /** A code field's text: a reference is resolved (taken; STALE when nothing waits under it), anything else is null. */
    @JvmStatic fun resolve(text:String):CharArray? {
        if(!text.startsWith(PREFIX))return null
        return take(text) ?: throw VaultException(VaultError.STALE)
    }
    @JvmStatic @Synchronized fun drop() { for(h in held.values)h.code.fill('\u0000');held.clear() }
    private fun key(ref:String?):String? {
        val k=ref?.removePrefix(PREFIX) ?: return null
        return if(k.length==32 && k.all { it in '0'..'9' || it in 'a'..'f' })k else null
    }
    private fun expire() {
        val now=SystemClock.elapsedRealtime()
        val it=held.entries.iterator()
        while(it.hasNext()) { val e=it.next();if(now-e.value.at>TTL_MS) { e.value.code.fill('\u0000');it.remove() } }
    }
}
