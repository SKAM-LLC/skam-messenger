package com.skammessenger.wallet

import java.math.BigInteger
import org.junit.Assert.*
import org.junit.Test

class WalletAmountTest {
    private fun rejects(block: () -> Unit) {
        try { block(); fail("Invalid amount accepted") } catch (_: IllegalArgumentException) {}
    }
    @Test fun exactLongConversionRejectsOverflow() {
        for (value in listOf(Long.MIN_VALUE, -1L, 0L, 1L, Long.MAX_VALUE))
            assertEquals(value, WalletAmount.toLongExact(BigInteger.valueOf(value)))
        rejects { WalletAmount.toLongExact(BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE)) }
        rejects { WalletAmount.toLongExact(BigInteger.valueOf(Long.MIN_VALUE).subtract(BigInteger.ONE)) }
        rejects { WalletAmount.toLongExact(WalletAmount.UINT256_MAX) }
    }
    @Test fun exactSmallestUnits() {
        assertEquals(BigInteger.ONE, WalletAmount.parseTransfer("0.00000001", 8))
        assertEquals(BigInteger.ONE, WalletAmount.parseTransfer("0.000000000000000001", 18))
        assertEquals(BigInteger("1234567"), WalletAmount.parse("1.234567", 6))
    }
    @Test fun neverRoundsLargeBalances() {
        assertEquals(BigInteger("900719925474099300000001"), WalletAmount.parse("9007199254740993.00000001", 8))
        assertEquals("9007199254740993.00000001", WalletAmount.format(BigInteger("900719925474099300000001"), 8))
    }
    @Test fun rejectsAmbiguousOrMalformedAmounts() {
        for (s in listOf("", " ", "1 ", " 1", "+1", "-1", "1e18", "NaN", "Infinity", "1,5", "1,000", "01", ".1", "1.", "1.2.3", "١", "１", "1\n"))
            rejects { WalletAmount.parse(s, 18) }
        rejects { WalletAmount.parse("9".repeat(401), 18) }
    }
    @Test fun rejectsExtraPrecisionEvenWhenTrailingZero() {
        rejects { WalletAmount.parse("0.000000001", 8) }
        rejects { WalletAmount.parse("1.000000000", 8) }
        rejects { WalletAmount.parse("1.0", 0) }
    }
    @Test fun boundsAndZeroAreExplicit() {
        val max = WalletAmount.UINT256_MAX
        assertEquals(max, WalletAmount.parse(max.toString(), 0))
        rejects { WalletAmount.parse(max.add(BigInteger.ONE).toString(), 0) }
        rejects { WalletAmount.parse("21", 0, BigInteger("20")) }
        assertEquals(BigInteger.ZERO, WalletAmount.parse("0", 18))
        rejects { WalletAmount.parseTransfer("0.00", 18) }
        rejects { WalletAmount.parse("1", -1) }
        rejects { WalletAmount.parse("1", 256) }
    }
    @Test fun formattingRoundTripsEverySupportedPrecision() {
        for (d in 0..255) for (n in listOf(BigInteger.ZERO, BigInteger.ONE, BigInteger("123456789"), WalletAmount.UINT256_MAX))
            assertEquals(n, WalletAmount.parse(WalletAmount.format(n, d), d))
    }
}
