package com.skammessenger.history

import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** A new account has one phrase of 12 words - BIP-39 over 16 bytes of entropy - for itself and its
 * wallet, which is made from the same words by the wallets' own standard (WalletNativeCore), so one phrase brings back both.
 * Accounts made before keep their 24 words (the Ed25519 seed itself) and nothing about them changes.
 * The account's key comes from the entropy ONE WAY - its
 * 32-byte Ed25519 seed is the first half of HMAC-SHA512 keyed with [LABEL] over the entropy - so the account's key, wherever
 * it is (loaded while the account is open, moved to another phone by QR), never gives the phrase or the wallet. The entropy
 * itself is kept apart in the account's vault and opens only as the recovery phrase does (the code, or the phone's screen
 * lock). The key's strength is the phrase's: 128 bits, as every 12-word wallet. */
internal object NativePhraseSeed {
    const val ENTROPY = 16
    private val LABEL = "SKAM account key v2".toByteArray(Charsets.US_ASCII)

    /** Fresh entropy for a new account (the caller wipes it). */
    fun fresh(): ByteArray = ByteArray(ENTROPY).also { SecureRandom().nextBytes(it) }

    /** The account seed of [entropy] (16 bytes), one way. The caller wipes both. */
    fun seed(entropy: ByteArray): ByteArray {
        demand(entropy.size == ENTROPY, VaultError.INVALID)
        val mac = Mac.getInstance("HmacSHA512").apply { init(SecretKeySpec(LABEL, "HmacSHA512")) }.doFinal(entropy)
        try { return mac.copyOf(32) } finally { mac.fill(0) }
    }

    /** The account [seed] opens (its Ed25519 public key, as HistoryAccount names it). */
    fun account(seed: ByteArray): String {
        demand(seed.size == 32, VaultError.INVALID)
        val pk = ByteArray(32); val sk = ByteArray(64)
        try {
            demand(com.skammessenger.SodiumRuntime.instance.cryptoSignSeedKeypair(pk, sk, seed), VaultError.UNAVAILABLE)
            return com.skammessenger.ratchet.DmV2Wire.base64Url(pk)
        } finally { sk.fill(0) }
    }
}
