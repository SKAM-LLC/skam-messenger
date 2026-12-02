package com.skammessenger.history

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/** The entropy of the account being
 * made or brought back on this phone - a new account, the phrase window's 12 words, another phone's QR - from the welcome until
 * the vault's creation commits it with that account (NativeAccountSlot provisioning, NativeHistoryStore.createWithIdentity).
 * In this process only; one entropy at a time.
 * Fail closed (security reviews 2026-11-22): every account a phrase was put for is promised its words for the life of this
 * process. Its creation copies the phrase without taking it ([phraseFor]); only the committed creation ([done]) ends the
 * promise. When the entropy is gone - replaced by another account's, dropped after a refused call, or wiped after [TTL_MS] - the
 * promised account is refused (CONFLICT) rather than made without its words; an account never promised (an older one's 24
 * words) gets none. */
internal object NativePhrasePending {
    private const val TTL_MS = 30 * 60 * 1000L
    private val promised = HashSet<String>()
    private var account: String? = null
    private var entropy: ByteArray? = null
    private var at = 0L

    /** Keeps a copy of [value] (16 bytes) for [forAccount] and promises that account its words. */
    @Synchronized fun put(forAccount: String, value: ByteArray) {
        demand(value.size == NativePhraseSeed.ENTROPY, VaultError.INVALID)
        drop()
        promised += forAccount
        account = forAccount; entropy = value.copyOf(); at = SystemClock.elapsedRealtime()
        val mine = at
        runCatching { Handler(Looper.getMainLooper()).postDelayed({ synchronized(this) { if (at == mine) drop() } }, TTL_MS + 1000) }
    }
    /** A copy of the phrase for [forAccount] (the caller closes it); null for an account never promised one; CONFLICT for one
     * promised whose words are gone - that account is not made without them. */
    @Synchronized fun phraseFor(forAccount: String): NativeAccountPhrase? {
        if (forAccount !in promised) return null
        val value = entropy
        if (account != forAccount || value == null || SystemClock.elapsedRealtime() - at > TTL_MS) { drop(); throw VaultException(VaultError.CONFLICT) }
        return NativeAccountPhrase.copy(value)
    }
    /** The creation of [forAccount] committed: its phrase is in its vault; the promise ends and the entropy goes. */
    @Synchronized fun done(forAccount: String) { promised -= forAccount; if (account == forAccount) drop() }
    /** Whether a phrase waits for [forAccount]. */
    @Synchronized fun waiting(forAccount: String) = entropy != null && account == forAccount && SystemClock.elapsedRealtime() - at <= TTL_MS
    /** The entropy goes (the promises stay). */
    @Synchronized fun drop() { entropy?.fill(0); entropy = null; account = null }
}
