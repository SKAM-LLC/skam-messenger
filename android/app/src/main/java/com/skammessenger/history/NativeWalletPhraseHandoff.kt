package com.skammessenger.history

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/** A 12-word account's phrase on its way to the wallet
 * process for that account's creation visit. The main process puts it right after the account's own code (or the phone's
 * screen lock) opened it (NativeIdentityBackupScreen); the creation lease takes it once (NativeWalletLeaseBroker.phraseRemote)
 * and the wallet is made and sealed there, as every new wallet is - its keys are never worked out in the main process. One at
 * a time, in this process only; wiped when taken, replaced, dropped or after [TTL_MS]. */
internal object NativeWalletPhraseHandoff {
    private const val TTL_MS = 2 * 60 * 1000L
    private var account: String? = null
    private var entropy: ByteArray? = null
    private var at = 0L

    /** Keeps a copy of [value] (16 bytes) for [forAccount]'s next creation visit. */
    @Synchronized fun put(forAccount: String, value: ByteArray) {
        demand(value.size == NativePhraseSeed.ENTROPY, VaultError.INVALID)
        drop()
        account = forAccount; entropy = value.copyOf(); at = SystemClock.elapsedRealtime()
        val mine = at
        runCatching { Handler(Looper.getMainLooper()).postDelayed({ synchronized(this) { if (at == mine) drop() } }, TTL_MS + 1000) }
    }
    /** The phrase for [forAccount], once (the caller wipes it); null for another account or after its time. */
    @Synchronized fun take(forAccount: String): ByteArray? {
        val value = entropy; val owner = account
        account = null; entropy = null
        if (value == null) return null
        if (owner != forAccount || SystemClock.elapsedRealtime() - at > TTL_MS) { value.fill(0); return null }
        return value
    }
    @Synchronized fun drop() { entropy?.fill(0); entropy = null; account = null }
}
