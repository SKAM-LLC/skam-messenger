package com.skammessenger.wallet

import android.os.Build
import android.os.Looper
import com.skammessenger.history.VaultError
import com.skammessenger.history.VaultException
import com.skammessenger.history.demand
import java.io.Closeable
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher

/** One native recovery operation over an already issued lease. This neither selects an
 * account nor grants spending authority. Only ciphertext crosses the supplied channel;
 * recovery is callback-scoped and each material loan rechecks the main owner's admission.
 * There is no remote identity callback: CHECK and atomic local cancellation fence access.
 * Bytes/Strings already handed to a trusted callback cannot be retroactively recalled.
 * Channel contract: close() MUST be an atomic, UI-safe, nonblocking local fence. It must
 * dispatch any RELEASE/network work itself and never acquire the recovery monitor. */
internal class NativeRemoteWalletUnlock private constructor(
    private val channel: NativeWalletLeaseChannel,
    private val promptCipher: Cipher,
    packed: ByteArray,
    /** A SKAM-sealed wallet's own seal key: it opens the envelope here (WalletSealedCustody.open),
     * and [promptCipher] is only this operation's token. Wiped on close. */
    private val sealKey: ByteArray? = null,
) : Closeable {
    private val ended = AtomicBoolean(false)
    private val used = AtomicBoolean(false)
    private val ciphertext = AtomicReference<ByteArray?>(packed)
    private val recovery = AtomicReference<WalletRecovery?>(null)

    /** Obtain off UI, then hand this exact instance to the system CryptoObject prompt. */
    val cipher: Cipher
        get() { guard(); return promptCipher }

    private fun guard() {
        try {
            worker()
            demand(!ended.get(), VaultError.LOCKED)
            transport { channel.check() }
            demand(!ended.get(), VaultError.LOCKED)
        } catch (failure: Exception) {
            close()
            throw fixed(failure, VaultError.UNAVAILABLE)
        }
    }

    /** Consumes even a wrong cipher or a failed guard/decryption. No secret is exported or
     * serialized to IPC. A retained WalletRecovery remains fenced after this callback. */
    fun <T> use(authorized: Cipher, callback: (WalletRecovery) -> T): T {
        demand(used.compareAndSet(false, true), VaultError.LOCKED)
        var packed: ByteArray? = null
        var plain: ByteArray? = null
        var decoded: WalletRecovery? = null
        try {
            guard()
            demand(authorized === promptCipher, VaultError.INVALID)
            packed = ciphertext.getAndSet(null) ?: throw VaultException(VaultError.LOCKED)
            guard()
            plain = try {
                if (sealKey != null) WalletSealedCustody.open(sealKey, packed) else {
                    authorized.updateAAD(AAD)
                    authorized.doFinal(packed, HEADER_BYTES, packed.size - HEADER_BYTES)
                }
            } catch (e: VaultException) { throw e }
            catch (_: AEADBadTagException) { throw VaultException(VaultError.CORRUPT) }
            catch (_: GeneralSecurityException) { throw VaultException(VaultError.LOCKED) }
            catch (_: Exception) { throw VaultException(VaultError.CORRUPT) }
            guard()
            decoded = WalletRecovery.decodeBound(plain, ::guard)
            plain.fill(0)
            plain = null
            recovery.set(decoded)
            guard()
            val result = callback(decoded)
            guard()
            return result
        } catch (failure: Exception) {
            // Includes strict UTF-8/payload validation and callback failures. Never attach
            // provider/decrypt/recovery exception messages or causes to a public error.
            throw fixed(failure, VaultError.CORRUPT)
        } finally {
            // Fence first, including when a decode published after concurrent close().
            close()
            plain?.fill(0)
            packed?.fill(0)
            decoded?.close()
        }
    }

    /** UI-safe local fence and immediate channel fence, never behind a recovery monitor.
     * Only eventual buffer/recovery cleanup is dispatched; it may wait on the daemon worker.
     * The use worker also wipes its locally owned packet/plaintext and closes recovery before
     * returning, including when decode published after a concurrent close(). */
    override fun close() {
        val first = ended.compareAndSet(false, true)
        sealKey?.fill(0)
        if (first) quietlyClose(channel)
        val packed = ciphertext.getAndSet(null)
        val decoded = recovery.getAndSet(null)
        if (packed != null || decoded != null) cleanup.execute {
            packed?.fill(0)
            decoded?.close()
        }
    }

    companion object {
        private const val HEADER_BYTES = 4 + WalletEnvelope.IV_SIZE + 4
        private const val MIN_CIPHER_BYTES = 17
        private val AAD = "SKAM-wallet-vault-v1".toByteArray(Charsets.US_ASCII)
        // A held recovery monitor may delay secret cleanup, never the inline admission/
        // channel fences. Worker count is bounded, as in NativeSlotWalletSession.
        private val cleanup = Executors.newSingleThreadExecutor { action ->
            Thread(action, "skam-remote-wallet-cleanup").apply { isDaemon = true }
        }

        private fun worker() {
            demand(Looper.myLooper() != Looper.getMainLooper(), VaultError.UNAVAILABLE)
        }

        private fun fixed(failure: Exception, fallback: VaultError) =
            VaultException((failure as? VaultException)?.code ?: fallback)

        private fun <T> transport(action: () -> T): T = try { action() }
            catch (failure: Exception) { throw fixed(failure, VaultError.UNAVAILABLE) }

        private fun quietlyClose(channel: NativeWalletLeaseChannel) {
            try { channel.close() } catch (_: Exception) { /* No raw errors/logs. */ }
        }

        /** Production uses only the existing, validated per-use system key. The runtime
         * API check is mandatory; there is no QA fallback, creation or global wallet file. */
        fun open(channel: NativeWalletLeaseChannel): NativeRemoteWalletUnlock {
            try {
                worker()
                demand(Build.VERSION.SDK_INT >= 30, VaultError.UNAVAILABLE)
            } catch (failure: Exception) {
                quietlyClose(channel)
                throw fixed(failure, VaultError.UNAVAILABLE)
            }
            return prepare(channel, SlotWalletSystemCipher::begin)
        }

        /** Trusted native Android fixtures ONLY, like NativeSlotWalletSession.isolated.
         * No ordinary flag, caller origin, Intent or JS bridge can select this provider.
         * Providers initialize from envelope.iv(); the ciphertext is never loaned to them. */
        internal fun isolated(channel: NativeWalletLeaseChannel,
            provider: (WalletEnvelope) -> Cipher): NativeRemoteWalletUnlock = prepare(channel, provider)

        private fun prepare(channel: NativeWalletLeaseChannel,
            provider: (WalletEnvelope) -> Cipher): NativeRemoteWalletUnlock {
            var received: ByteArray? = null
            var captured: ByteArray? = null
            var operation: NativeRemoteWalletUnlock? = null
            var admitted = false
            try {
                worker()
                received = transport { channel.take() }
                // CHECK is illegal before a successful TAKE, including on factory failure.
                transport { channel.check() }
                demand(received.size in (HEADER_BYTES + MIN_CIPHER_BYTES)..WalletEnvelope.MAX_FILE_BYTES,
                    VaultError.CORRUPT)
                captured = received.copyOf()
                received.fill(0)
                validateEnvelope(captured)
                // WalletEnvelope has no wiping API. Parse an IV-only template instead of
                // making inaccessible copies of the captured ciphertext. begin() needs
                // only this nonce. Decryption below uses the exact owned TAKE snapshot.
                val template = ByteArray(HEADER_BYTES + MIN_CIPHER_BYTES)
                val cipher = try {
                    captured.copyInto(template, endIndex = 4 + WalletEnvelope.IV_SIZE)
                    ByteBuffer.wrap(template).putInt(4 + WalletEnvelope.IV_SIZE, MIN_CIPHER_BYTES)
                    provider(WalletEnvelope.parse(template))
                } catch (_: Exception) { throw VaultException(VaultError.UNAVAILABLE) }
                catch (_: LinkageError) { throw VaultException(VaultError.UNAVAILABLE) }
                finally { template.fill(0) }
                operation = NativeRemoteWalletUnlock(channel, cipher, captured)
                captured = null // Ownership transferred; failures below close the operation.
                operation.guard()
                admitted = true
                return operation
            } catch (failure: Exception) {
                throw fixed(failure, VaultError.CORRUPT)
            } finally {
                received?.fill(0)
                if (!admitted) {
                    // Also retire owned buffers/channel on non-Exception failures.
                    captured?.fill(0)
                    if (operation != null) operation.close()
                    else quietlyClose(channel)
                }
            }
        }

        /** A SKAM-sealed wallet. [unsealed] is the UNSEAL reply (seal key, envelope), given after
         * the main process checked this account's SKAM PIN or fingerprint; the cipher is the seal key's own. [unsealed] and the
         * seal key copy are wiped here; the envelope copy is owned by the operation. */
        fun sealed(channel: NativeWalletLeaseChannel, unsealed: ByteArray): NativeRemoteWalletUnlock {
            var seal: ByteArray? = null
            var captured: ByteArray? = null
            var operation: NativeRemoteWalletUnlock? = null
            var admitted = false
            try {
                worker()
                val decoder = com.skammessenger.history.VaultFormat.Decoder(unsealed)
                seal = decoder.bytes(64); captured = decoder.bytes(WalletEnvelope.MAX_FILE_BYTES); decoder.end()
                demand(captured.size in (HEADER_BYTES + MIN_CIPHER_BYTES)..WalletEnvelope.MAX_FILE_BYTES, VaultError.CORRUPT)
                validateEnvelope(captured)
                demand(seal.size == com.skammessenger.history.NativeHistoryStore.WALLET_SEAL_BYTES, VaultError.CORRUPT)
                transport { channel.check() }
                // The token the caller hands back to use(); never initialized, never a key holder.
                val token = try { Cipher.getInstance("AES/GCM/NoPadding") } catch (_: Exception) { throw VaultException(VaultError.UNAVAILABLE) }
                operation = NativeRemoteWalletUnlock(channel, token, captured, seal)
                captured = null; seal = null // Ownership transferred; failures below close the operation.
                operation.guard()
                admitted = true
                return operation
            } catch (failure: Exception) {
                throw fixed(failure, VaultError.CORRUPT)
            } finally {
                unsealed.fill(0); seal?.fill(0)
                if (!admitted) {
                    captured?.fill(0)
                    if (operation != null) operation.close() else quietlyClose(channel)
                }
            }
        }

        /** Same v1 framing as WalletEnvelope, with no unowned ciphertext allocations. */
        private fun validateEnvelope(packed: ByteArray) {
            demand(packed[0] == 0x53.toByte() && packed[1] == 0x4b.toByte() &&
                packed[2] == 0x57.toByte() && packed[3] == 1.toByte(), VaultError.CORRUPT)
            val size = ByteBuffer.wrap(packed).getInt(4 + WalletEnvelope.IV_SIZE)
            demand(size == packed.size - HEADER_BYTES &&
                size in MIN_CIPHER_BYTES..(WalletEnvelope.MAX_SECRET_BYTES + 16), VaultError.CORRUPT)
        }
    }
}