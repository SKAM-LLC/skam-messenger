package com.skammessenger.wallet

import org.json.JSONObject
import com.skammessenger.history.NativeAccountSlot
import com.skammessenger.history.NativeWalletCiphertext
import com.skammessenger.history.NativeWalletControlCandidate
import com.skammessenger.history.VaultError
import com.skammessenger.history.VaultException
import com.skammessenger.history.VaultFormat
import com.skammessenger.history.WalletControlFamily
import com.skammessenger.history.demand
import java.io.Closeable
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** A v2 account with a SKAM PIN creates its own wallet (there is no v1 wallet to link), and that
 * wallet is sealed by the account's slot: its envelope is the ordinary wallet envelope under a random seal key the slot keeps,
 * not the phone's screen-lock key. The wallet process makes the recovery and seals it; the main process stores only the
 * envelope, the seal key and the public addresses, and gives the seal key back only after the SKAM PIN or the account's
 * own SKAM fingerprint (NativeWalletLeaseBroker.unsealRemote). */
internal object WalletSealedCustody {
    /** The new wallet as it leaves the wallet process. [close] wipes the envelope and the seal key. */
    class Sealed internal constructor(val envelope: ByteArray, val seal: ByteArray, val accounts: String) : Closeable {
        override fun close() { envelope.fill(0); seal.fill(0) }
    }

    private val AAD = "SKAM-wallet-vault-v1".toByteArray(Charsets.US_ASCII)
    private const val HEADER = 4 + WalletEnvelope.IV_SIZE + 4
    /** Checklist 50 (2026-10-18): AES-256-GCM through libsodium, over the seal key array this code owns and wipes; the
     * platform cipher keeps its own copy of a SecretKeySpec's key, so it is used only when the CPU has no AES instructions. */
    private fun sodium() = com.skammessenger.SodiumRuntime.instance.takeIf { it.cryptoAeadAES256GCMIsAvailable() }

    /** Wallet process, worker: [recovery] sealed under a fresh key, with its public addresses (the linked wallets' format). */
    fun seal(recovery: WalletRecovery): Sealed {
        val seal = ByteArray(com.skammessenger.history.NativeHistoryStore.WALLET_SEAL_BYTES).also { SecureRandom().nextBytes(it) }
        val plain = recovery.encode()
        try {
            val envelope = encrypt(seal, plain)
            val a = WalletNativeCore.accounts(recovery)
            val json = JSONObject().put("v", 1).put("vault", "skam-v2-sealed").put("ethereum", a.ethereum).put("bitcoin", a.bitcoin)
                .put("bitcoinTestnet", a.bitcoinTestnet).put("tron", a.tron).put("bitcoinPublic", a.bitcoinPublic).toString()
            WalletV2Accounts.parse(json)
            return Sealed(envelope, seal, json)
        } catch (e: Exception) { seal.fill(0); throw e }
        finally { plain.fill(0) }
    }

    /** The envelope (WalletEnvelope's v1 framing: magic, nonce, length, AES-256-GCM with its AAD) of [plain] under [seal]. */
    internal fun encrypt(seal: ByteArray, plain: ByteArray): ByteArray {
        demand(seal.size == com.skammessenger.history.NativeHistoryStore.WALLET_SEAL_BYTES && plain.size in 1..WalletEnvelope.MAX_SECRET_BYTES, VaultError.INVALID)
        val iv = ByteArray(WalletEnvelope.IV_SIZE).also { SecureRandom().nextBytes(it) }
        val out = ByteArray(plain.size + 16)
        val native = sodium()
        if (native != null) demand(native.cryptoAeadAES256GCMEncrypt(out, null, plain, plain.size.toLong(), AAD, AAD.size.toLong(), null, iv, seal), VaultError.UNAVAILABLE)
        else Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(seal, "AES"), GCMParameterSpec(128, iv)); updateAAD(AAD)
            doFinal(plain, 0, plain.size, out, 0)
        }
        return try { ByteBuffer.allocate(HEADER + out.size).put(byteArrayOf(0x53, 0x4b, 0x57, 0x01)).put(iv).putInt(out.size).put(out).array()
            .also { WalletEnvelope.parse(it) } } finally { out.fill(0) }
    }
    /** Wallet process: the plaintext of a sealed envelope [packed] under [seal] (CORRUPT when it does not authenticate). The
     * caller wipes the result; [packed] and [seal] stay the caller's. */
    internal fun open(seal: ByteArray, packed: ByteArray): ByteArray {
        demand(seal.size == com.skammessenger.history.NativeHistoryStore.WALLET_SEAL_BYTES && packed.size > HEADER + 16, VaultError.CORRUPT)
        val buffer = ByteBuffer.wrap(packed)
        demand(buffer.int == 0x534b5701, VaultError.CORRUPT)
        val iv = ByteArray(WalletEnvelope.IV_SIZE).also { buffer.get(it) }
        val size = buffer.int
        demand(size == packed.size - HEADER && size in 17..(WalletEnvelope.MAX_SECRET_BYTES + 16), VaultError.CORRUPT)
        val out = ByteArray(size - 16)
        val native = sodium()
        if (native != null) {
            val cipherText = packed.copyOfRange(HEADER, packed.size)
            val ok = try { native.cryptoAeadAES256GCMDecrypt(out, null, null, cipherText, cipherText.size.toLong(), AAD, AAD.size.toLong(), iv, seal) }
                finally { cipherText.fill(0) }
            if (!ok) { out.fill(0); throw VaultException(VaultError.CORRUPT) }
            return out
        }
        try {
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(seal, "AES"), GCMParameterSpec(128, iv)); updateAAD(AAD)
                demand(doFinal(packed, HEADER, size, out, 0) == out.size, VaultError.CORRUPT)
            }
            return out
        } catch (e: VaultException) { out.fill(0); throw e }
        catch (_: Exception) { out.fill(0); throw VaultException(VaultError.CORRUPT) }
    }

    /** Main process, worker: [slot]'s new wallet in one transaction (custody, controls with [accounts], the seal key).
     * Refused without a SKAM PIN or over any existing wallet. */
    fun store(slot: NativeAccountSlot, envelope: ByteArray, seal: ByteArray, accounts: String) {
        demand(seal.size == com.skammessenger.history.NativeHistoryStore.WALLET_SEAL_BYTES && accounts.length <= 4096, VaultError.INVALID)
        try { WalletV2Accounts.parse(accounts) } catch (_: Exception) { throw VaultException(VaultError.INVALID) }
        val account = slot.account
        NativeWalletCiphertext.systemAuthV1(envelope).use { wallet ->
            val fingerprint = VaultFormat.digest(envelope)
            try {
                val families = WalletControlFamily.entries.associateWith {
                    if (it == WalletControlFamily.PUBLIC_ACCOUNTS) accounts.toByteArray(Charsets.UTF_8) else ByteArray(0)
                }
                NativeWalletControlCandidate.fromNative(account, fingerprint, families).use { controls ->
                    slot.storeSealedWallet(wallet, controls, seal)
                }
            } finally { fingerprint.fill(0) }
        }
    }
}
