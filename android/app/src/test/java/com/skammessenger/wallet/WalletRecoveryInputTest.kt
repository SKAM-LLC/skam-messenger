package com.skammessenger.wallet

import org.junit.Assert.*
import org.junit.Test

class WalletRecoveryInputTest {
    private val words = List(11) { "abandon" }.plus("about").joinToString(" ")
    private fun rejects(block: () -> Unit) {
        try { block(); fail("Invalid input accepted") } catch (_: IllegalArgumentException) {}
    }
    @Test fun acceptsWhitespaceAndCaseWithoutInventingWords() {
        assertEquals(words, WalletRecoveryInput.words("  " + words.uppercase().replace(" ", "\n\t") + "  "))
        rejects { WalletRecoveryInput.words(words.replaceFirst("abandon", "aband0n")) }
        rejects { WalletRecoveryInput.words(words + "\u0000") }
        rejects { WalletRecoveryInput.words("1. " + words) }
        rejects { WalletRecoveryInput.words(words + " abandon") }
    }
    @Test fun passphraseIsNfkdButNotTrimmedOrLowercased() {
        assertEquals(" Cafe\u0301 ", WalletRecoveryInput.passphrase(" Café "))
        assertNotEquals(WalletRecoveryInput.passphrase(" TREZOR"), WalletRecoveryInput.passphrase("TREZOR"))
        assertNotEquals(WalletRecoveryInput.passphrase("TREZOR"), WalletRecoveryInput.passphrase("trezor"))
        rejects { WalletRecoveryInput.passphrase("a\u0000b") }
    }
}
