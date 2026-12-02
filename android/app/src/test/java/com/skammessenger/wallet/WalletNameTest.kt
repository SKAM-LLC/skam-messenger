package com.skammessenger.wallet

import org.junit.Assert.*
import org.junit.Test

class WalletNameTest {
    @Test fun keepsUserLanguageAndEmoji(){
        assertEquals("Личный ☕",WalletName.normalize("  Личный ☕  "))
        assertEquals("Travel / 2026",WalletName.normalize("Travel / 2026"))
        assertEquals("<Savings>",WalletName.normalize("<Savings>"))
    }
    @Test fun rejectsEmptyAndOversizedNames(){
        for(value in listOf("","   ","x".repeat(61)))assertTrue(runCatching{WalletName.normalize(value)}.isFailure)
        assertEquals(60,WalletName.normalize("x".repeat(60)).length)
    }
    @Test fun preventsMultilineAndDirectionSpoofing(){
        for(value in listOf("Savings\nFake", "Savings\u0000", "Pay\u202e123", "Pay\u2066123"))
            assertTrue(runCatching{WalletName.normalize(value)}.isFailure)
    }
}
