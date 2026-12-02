package com.skammessenger.wallet

import org.junit.Assert.*
import org.junit.Test

/** A further wallet is the phrase's BIP44 account n - the same
 * material under another account index, named «skam:<n>» in the list. */
class WalletSkamAccountsTest {
    private fun rejects(block: () -> Unit) { try { block(); fail("accepted") } catch (_: Exception) {} }

    @Test fun anotherAccountIsTheSameMaterialOwnedApart() {
        val base = WalletRecovery(ByteArray(16) { 5 }, "")
        assertEquals(0, base.account)
        val third = base.forAccount(3)
        assertEquals(3, third.account)
        // The account is never encoded: the payload of both is the same phrase.
        assertArrayEquals(base.encode(), third.encode())
        // Closing one leaves the other usable.
        third.close(); rejects { third.encode() }
        base.useMaterial { e, _ -> assertEquals(5, e[0].toInt()) }
        rejects { base.forAccount(WalletRecovery.MAX_ACCOUNT + 1) }
        rejects { base.forAccount(-1) }
        base.forAccount(WalletRecovery.MAX_ACCOUNT).use { assertEquals(19, it.account) }
        base.close(); rejects { base.forAccount(1) }
    }

    @Test fun onlySkamOneToNineteenNamesAFurtherWallet() {
        for (n in 1..19) assertEquals(n, NativeWalletPublicSchema.skamAccount("skam:$n"))
        for (id in listOf("skam:0", "skam:20", "skam:01", "skam:1a", "native", "skam:", "skam:-1", "Skam:1", "skam:1 "))
            rejects { NativeWalletPublicSchema.skamAccount(id) }
    }
}
