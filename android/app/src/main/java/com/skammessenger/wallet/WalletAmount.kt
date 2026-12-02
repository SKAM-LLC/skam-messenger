package com.skammessenger.wallet

import java.math.BigInteger

/** Exact atomic-unit conversion. No Double, locale guessing or silent rounding.
 * This is parsing only: network limits, available balance and fees belong to
 * each chain adapter. It does not authorize or broadcast transactions.
 */
internal object WalletAmount {
    val UINT256_MAX: BigInteger = BigInteger.ONE.shiftLeft(256).subtract(BigInteger.ONE)
    private val decimal = Regex("(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?")

    fun parse(text: String, decimals: Int, maximum: BigInteger = UINT256_MAX): BigInteger {
        require(decimals in 0..255 && maximum.signum() >= 0) { "Invalid asset precision or limit" }
        require(text.length in 1..400 && decimal.matches(text)) { "Invalid decimal amount" }
        val parts = text.split('.', limit = 2)
        val fraction = parts.getOrElse(1) { "" }
        require(fraction.length <= decimals) { "Amount exceeds asset precision" }
        val units = BigInteger(parts[0] + fraction.padEnd(decimals, '0'))
        require(units <= maximum) { "Amount exceeds asset limit" }
        return units
    }

    fun parseTransfer(text: String, decimals: Int, maximum: BigInteger = UINT256_MAX): BigInteger {
        val amount = parse(text, decimals, maximum)
        require(amount.signum() > 0) { "Transfer amount must be positive" }
        return amount
    }

    // BigInteger.longValueExact is unavailable on Android 11. Keep exact bounds explicitly.
    fun toLongExact(units: BigInteger): Long {
        require(units >= BigInteger.valueOf(Long.MIN_VALUE) && units <= BigInteger.valueOf(Long.MAX_VALUE)) { "Amount exceeds signed 64-bit range" }
        return units.toLong()
    }

    fun format(units: BigInteger, decimals: Int): String {
        require(decimals in 0..255 && units.signum() >= 0 && units <= UINT256_MAX)
        if (decimals == 0) return units.toString()
        val padded = units.toString().padStart(decimals + 1, '0')
        val whole = padded.dropLast(decimals)
        val fraction = padded.takeLast(decimals).trimEnd('0')
        return if (fraction.isEmpty()) whole else "$whole.$fraction"
    }
}
