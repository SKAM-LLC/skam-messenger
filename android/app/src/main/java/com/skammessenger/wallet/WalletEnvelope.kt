package com.skammessenger.wallet

import java.nio.ByteBuffer
import javax.crypto.Cipher

/** Versioned, bounded AES-GCM envelope. Contains no plaintext wallet metadata. */
internal class WalletEnvelope private constructor(private val ivBytes: ByteArray, private val encrypted: ByteArray) {
    fun iv(): ByteArray = ivBytes.copyOf()
    fun decrypt(cipher: Cipher): ByteArray {
        cipher.updateAAD(AAD)
        return cipher.doFinal(encrypted)
    }
    fun encode(): ByteArray = ByteBuffer.allocate(MAGIC.size + IV_SIZE + 4 + encrypted.size)
        .put(MAGIC).put(ivBytes).putInt(encrypted.size).put(encrypted).array()

    companion object {
        private val MAGIC = byteArrayOf(0x53, 0x4b, 0x57, 0x01)
        private val AAD = "SKAM-wallet-vault-v1".toByteArray(Charsets.US_ASCII)
        const val MAX_SECRET_BYTES = 4096
        const val IV_SIZE = 12
        const val MAX_FILE_BYTES = 4 + IV_SIZE + 4 + MAX_SECRET_BYTES + 16
        fun encrypt(cipher: Cipher, plaintext: ByteArray): WalletEnvelope {
            require(plaintext.size in 1..MAX_SECRET_BYTES) { "Invalid wallet payload size" }
            require(cipher.iv.size == IV_SIZE) { "Unexpected GCM nonce size" }
            cipher.updateAAD(AAD)
            return WalletEnvelope(cipher.iv.copyOf(), cipher.doFinal(plaintext))
        }
        fun parse(packed: ByteArray): WalletEnvelope {
            require(packed.size in (4 + IV_SIZE + 4 + 17)..MAX_FILE_BYTES) { "Invalid wallet file size" }
            val buffer = ByteBuffer.wrap(packed)
            val magic = ByteArray(4).also(buffer::get)
            require(magic.contentEquals(MAGIC)) { "Unsupported wallet file version" }
            val iv = ByteArray(IV_SIZE).also(buffer::get)
            val size = buffer.int
            require(size == buffer.remaining() && size in 17..(MAX_SECRET_BYTES + 16)) { "Invalid wallet ciphertext size" }
            return WalletEnvelope(iv, ByteArray(size).also(buffer::get))
        }
    }
}
