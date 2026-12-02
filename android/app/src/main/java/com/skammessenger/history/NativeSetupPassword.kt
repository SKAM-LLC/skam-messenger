package com.skammessenger.history

import android.os.SystemClock

/** The SKAM password typed on the native registration screen (NativeWelcomeScreen)
 * waits here for the one createAndSeal the page then asks with {held:true} - the password never reaches the page. One
 * password at a time, taken once, gone after [TTL_MS]; a new one or [clear] wipes the old array. */
internal object NativeSetupPassword {
    private const val TTL_MS=120_000L
    private var held:CharArray?=null
    private var at=0L

    private val main=android.os.Handler(android.os.Looper.getMainLooper())
    @Synchronized fun put(chars:CharArray) {
        held?.fill('\u0000');held=chars;val stamp=SystemClock.elapsedRealtime();at=stamp
        main.postDelayed({ expire(stamp) },TTL_MS)
    }
    @Synchronized private fun expire(stamp:Long) { if(held!=null && at==stamp)clear() }
    /** The held password (the caller wipes it), or null when none is there or it is too old. */
    @Synchronized fun take():CharArray? {
        val chars=held ?: return null
        held=null
        if(SystemClock.elapsedRealtime()-at>TTL_MS) { chars.fill('\u0000');return null }
        return chars
    }
    @Synchronized fun clear() { held?.fill('\u0000');held=null }
}
