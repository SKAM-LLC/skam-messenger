package com.skammessenger.wallet

import java.text.Normalizer
import java.util.Locale

/** UI input validation only. Wallet Core must still verify BIP39 checksum. */
internal object WalletRecoveryInput {
    fun words(input: String): String {
        require(input.length <= 512 && '\u0000' !in input) { "Invalid recovery phrase" }
        val normalized = Normalizer.normalize(input, Normalizer.Form.NFKD).trim().lowercase(Locale.ROOT)
        val words = normalized.split(Regex("\\s+"))
        require(words.size in setOf(12, 15, 18, 21, 24) && words.all { it.matches(Regex("[a-z]{3,8}")) }) {
            "Enter a valid English BIP39 recovery phrase"
        }
        return words.joinToString(" ")
    }
    fun passphrase(input: String): String {
        require(input.length <= 1024 && '\u0000' !in input) { "Invalid BIP39 passphrase" }
        // Preserve spaces and case: changing them would silently derive another wallet.
        val normalized = Normalizer.normalize(input, Normalizer.Form.NFKD)
        val bytes = normalized.toByteArray(Charsets.UTF_8)
        try { require(bytes.size <= 1024) { "BIP39 passphrase is too long" } } finally { bytes.fill(0) }
        return normalized
    }
    /** The same validated passphrase as UTF-8 bytes the caller owns and wipes (WalletRecovery keeps no String of it). */
    fun passphraseBytes(input: String): ByteArray = passphrase(input).toByteArray(Charsets.UTF_8)
}
