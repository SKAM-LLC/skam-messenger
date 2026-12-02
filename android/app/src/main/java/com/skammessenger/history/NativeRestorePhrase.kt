package com.skammessenger.history

import android.os.SystemClock

/** Secrets review 2026-10-20 (point 51, finding 1): the setup screen's «Вход по фразе восстановления» no longer types the 24
 * words into the page, which then derived the account key in JS and sent it to native as text. The words go into the native
 * secure window (NativeRecoveryPhraseEntryScreen); its seed waits here, in this process only, for the identity loader's
 * `unlock({phrase})` - the page holds only this one-time handle. One seed at a time; a new one, a take, a mismatch or ten
 * minutes wipe it. */
internal object NativeRestorePhrase {
    private const val TTL_MS=10*60*1000L
    private var handle:String?=null
    private var seed:ByteArray?=null
    private var at=0L

    /** Keeps [value] (now this object's, wiped when it goes) and answers its handle. */
    @Synchronized fun put(value:ByteArray):String {
        drop()
        val h=ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        handle=h;seed=value;at=SystemClock.elapsedRealtime()
        // Review 2026-10-20 (2): wiped at its time even when the restoration never comes.
        runCatching { android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ synchronized(this) { if(handle==h)drop() } },TTL_MS+1000) }
        return h
    }
    /** The seed for [h] once (the caller wipes it); STALE when it is not the one waiting or it waited too long. */
    @Synchronized fun take(h:String):ByteArray {
        val expected=handle;val value=seed
        handle=null;seed=null
        val fresh=SystemClock.elapsedRealtime()-at<=TTL_MS
        val same=expected!=null && java.security.MessageDigest.isEqual(expected.toByteArray(Charsets.US_ASCII),h.toByteArray(Charsets.US_ASCII))
        if(value==null || !same || !fresh) { value?.fill(0);throw VaultException(VaultError.STALE) }
        return value
    }
    @Synchronized fun drop() { seed?.fill(0);seed=null;handle=null }
    /** A copy of the seed waiting under [h] (the caller wipes it) - for PhraseAccountProbe - or null. */
    @Synchronized fun seedCopy(h:String):ByteArray? {
        val value=seed ?: return null
        if(handle!=h)return null
        return value.copyOf()
    }
    /** The account the seed waiting under [h] opens (its public key only) - for the 12 words' entropy
     * waiting for that account (NativePhrasePending). */
    @Synchronized fun account(h:String):String? {
        val value=seed ?: return null
        if(handle!=h)return null
        return NativePhraseSeed.account(value)
    }
}
