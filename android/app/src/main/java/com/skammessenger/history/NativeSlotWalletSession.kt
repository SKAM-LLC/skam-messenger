package com.skammessenger.history

import android.os.Looper
import com.skammessenger.wallet.WalletEnvelope
import com.skammessenger.wallet.WalletRecovery
import com.skammessenger.wallet.SlotWalletSystemCipher
import java.io.Closeable
import java.security.GeneralSecurityException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher

/** Main-process native owner, not an IPC endpoint/plugin/Activity. Exact captured slot admission;
 * neither an Intent owner string nor global WalletVault can select or replace the account.
 * Only existing custody is opened. The production provider requires the real per-use key.
 * Explicit synthetic provider is for isolated native qualification, not a QA/ordinary switch. */
internal class NativeSlotWalletSession private constructor(private val slot:NativeAccountSlot,
    private val cipherFor:(WalletEnvelope)->Cipher):Closeable {
    private val closed=AtomicBoolean(false)
    private val current=AtomicReference<Unlock?>(null)
    private var identitySubscription:Closeable?=null
    init {
        try {
            identitySubscription=slot.identity.onRevoked { fence() }
            guard()
        } catch(e:Throwable) { close();throw e }
    }
    // NativeAccountSlot already owns the sole store-lock -> identity-revocation binding.
    // Subscribe to that exact identity; never replace/add a second restored-account binding.
    // Identity callbacks may hold their own monitors: atomic admission ONLY here.
    // Secret cleanup is guaranteed non-inline, never waits for recovery/store/UI/network.
    private fun fence() { closed.set(true);current.getAndSet(null)?.fence() }
    private fun guard() {
        worker();demand(!closed.get(),VaultError.LOCKED);slot.requireWalletOwner()
        demand(!closed.get(),VaultError.LOCKED)
    }
    private fun sourceMatches(expected:ByteArray) {
        guard()
        slot.withWalletCiphertext { value -> value.loan { packed ->
            val digest=VaultFormat.digest(packed)
            try { demand(VaultFormat.equal(digest,expected),VaultError.CONFLICT) }
            finally { digest.fill(0) }
        } }
        guard()
    }
    /** Prepare a cipher for a manual system CryptoObject prompt, NOT an unlocked wallet.
     * A new operation cancels the old one; no root/phrase/seed is returned here. */
    fun beginUnlock():Unlock {
        guard()
        var produced:Unlock?=null
        try {
            slot.withWalletCiphertext { value -> value.loan { packed ->
                guard();val envelope=WalletEnvelope.parse(packed)
                val cipher=try { cipherFor(envelope) }
                    catch(_:Exception) { throw VaultException(VaultError.UNAVAILABLE) }
                guard();produced=Unlock(cipher,envelope,VaultFormat.digest(packed))
            } }
            val operation=produced!!
            current.getAndSet(operation)?.close()
            operation.guardOperation();return operation
        } catch(e:Throwable) { produced?.close();throw e }
    }
    /** The exact cipher is consumed once, even if auth/decryption/validation fails. Recovery
     * exists only inside this native callback and carries owner checks on EVERY material loan.
     * Late callback output is refused. Already handed bytes/Strings cannot be retroactively unread. */
    inner class Unlock internal constructor(val cipher:Cipher,private val envelope:WalletEnvelope,
        private val expected:ByteArray):Closeable {
        private val used=AtomicBoolean(false)
        private val ended=AtomicBoolean(false)
        private val recovery=AtomicReference<WalletRecovery?>(null)
        internal fun guardOperation() {
            guard();demand(!ended.get() && current.get()===this,VaultError.LOCKED)
        }
        private fun guardMaterial() { guardOperation();sourceMatches(expected);guardOperation() }
        fun <T> use(authorized:Cipher,action:(WalletRecovery)->T):T {
            guardOperation()
            if(authorized!==cipher) { close();throw VaultException(VaultError.INVALID) }
            demand(used.compareAndSet(false,true),VaultError.LOCKED)
            var plain:ByteArray?=null
            try {
                guardMaterial()
                plain=try { envelope.decrypt(authorized) }
                    catch(_:AEADBadTagException) { throw VaultException(VaultError.CORRUPT) }
                    catch(_:GeneralSecurityException) { throw VaultException(VaultError.LOCKED) }
                guardMaterial()
                val decoded=try { WalletRecovery.decodeBound(plain,::guardMaterial) }
                    catch(_:java.nio.charset.CharacterCodingException) { throw VaultException(VaultError.CORRUPT) }
                    catch(_:IllegalArgumentException) { throw VaultException(VaultError.CORRUPT) }
                recovery.set(decoded)
                guardMaterial()
                val result=decoded.use { action(it) }
                guardMaterial();return result
            } finally { plain?.fill(0);close() }
        }
        internal fun fence() {
            ended.set(true)
            cleanup.execute { close() }
        }
        override fun close() {
            ended.set(true)
            current.compareAndSet(this,null);recovery.getAndSet(null)?.close();expected.fill(0)
            // Cleanup still runs if a decode raced an earlier atomic fence.
        }
    }
    override fun close() {
        closed.set(true);current.getAndSet(null)?.close()
        identitySubscription?.close()
        // Does not close the account slot or another session selected in the meantime.
    }
    companion object {
        private fun worker() { check(Looper.myLooper()!=Looper.getMainLooper()) { "Wallet slot work must run off UI" } }
        private val cleanup=java.util.concurrent.Executors.newSingleThreadExecutor { action ->
            Thread(action,"skam-wallet-cleanup").apply { isDaemon=true }
        }
        @androidx.annotation.RequiresApi(30)
        fun open(slot:NativeAccountSlot):NativeSlotWalletSession {
            worker();slot.requireWalletOwner()
            val owner=NativeSlotWalletSession(slot,SlotWalletSystemCipher::begin)
            try { owner.guard();return owner } catch(e:Throwable) { owner.close();throw e }
        }
        /** Explicit trusted native fixture only. No production feature flag/origin/JS enables it. */
        internal fun isolated(slot:NativeAccountSlot,provider:(WalletEnvelope)->Cipher):NativeSlotWalletSession {
            worker();slot.requireWalletOwner()
            val owner=NativeSlotWalletSession(slot,provider)
            try { owner.guard();return owner } catch(e:Throwable) { owner.close();throw e }
        }
    }
}
