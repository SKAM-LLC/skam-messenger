package com.skammessenger.wallet

import com.skammessenger.NativeTextPlugin
import com.skammessenger.history.VaultError
import com.skammessenger.history.VaultException
import java.util.concurrent.atomic.AtomicReference

/** A v2 account's wallet opens with that account's SKAM PIN, or with its own SKAM fingerprint
 * when that is on - never the phone's own screen lock, and never for an account without a PIN (no wallet is opened or
 * created without one). Once opened it opens again without asking until SKAM restarts or the wallet's lock button locks it.
 * Worker threads only: the PIN check derives keys and both checks read the vault. */
object WalletOpenGate {
    /** The wallet activity's result after its padlock: the page goes back to the chats. */
    const val WALLET_LOCKED="walletLocked"
    /** The account whose wallet was opened in this process (null: ask). Process memory only, so a restart asks again. */
    private val unlocked=AtomicReference<String?>(null)

    @JvmStatic fun isUnlocked(owner:String):Boolean = unlocked.get()==owner
    @JvmStatic fun markUnlocked(owner:String) { unlocked.set(owner) }
    /** The wallet's lock button (or another account): the next opening asks again. */
    @JvmStatic fun lock() { unlocked.set(null);present.set(null) }
    /** The account whose SKAM PIN or fingerprint was just given, and when
     * (elapsedRealtime). Within [PRESENT_MS] the broker's PRESENT unseal hands the seal over without asking again - the
     * phrase or a transfer right after opening. Process memory; the wallet's lock, SKAM's lock and a restart clear it. */
    private const val PRESENT_MS=60_000L
    private val present=AtomicReference<Pair<String,Long>?>(null)
    @JvmStatic fun markPresent(owner:String) { present.set(owner to android.os.SystemClock.elapsedRealtime()) }
    @JvmStatic fun freshPresence(owner:String):Boolean = present.get()?.let { (who,at) ->
        who==owner && android.os.SystemClock.elapsedRealtime()-at in 0..PRESENT_MS } ?: false

    /** Main: the vault learns this window is on screen (it may have opened after its onStart). */
    @JvmStatic fun noteWindowVisible(text:NativeTextPlugin,activity:android.app.Activity):Boolean = try { text.noteWindowVisible(activity) } catch(_:Exception) { false }
    /** Whether the open account [owner] has a PIN; false also when it is not the open account any more. */
    @JvmStatic fun pinEnabled(text:NativeTextPlugin,owner:String):Boolean = try { text.walletPinEnabled(owner) } catch(_:Exception) { false }

    /** "ok", "wrong" (counted as an unlock attempt), "backoff" (paused after wrong ones), "no-pin" or "locked" (the account
     * changed or closed). [code] is wiped here. */
    @JvmStatic fun verifyCode(text:NativeTextPlugin,owner:String,code:CharArray):String = try {
        text.verifyWalletCode(owner,code);markUnlocked(owner);markPresent(owner);"ok"
    } catch(e:VaultException) {
        when(e.code) { VaultError.LOCKED -> if(pinEnabled(text,owner))"wrong" else "locked"; VaultError.BACKOFF -> "backoff"
            VaultError.CONFLICT -> "no-pin"; else -> "locked" }
    } catch(_:Exception) { "locked" } finally { code.fill('\u0000') }

    /** The cipher of this account's own fingerprint record when its SKAM fingerprint is on, else null (the PIN is asked). */
    @JvmStatic fun beginBiometric(text:NativeTextPlugin,owner:String):javax.crypto.Cipher? =
        try { text.beginWalletBiometric(owner) } catch(_:Exception) { null }

    /** True when the authorized cipher opened exactly this account's slot; the wallet is then open for this process. */
    @JvmStatic fun finishBiometric(text:NativeTextPlugin,owner:String,authorized:javax.crypto.Cipher):Boolean =
        try { text.finishWalletBiometric(owner,authorized);markUnlocked(owner);markPresent(owner);true } catch(_:Exception) { false }
}
