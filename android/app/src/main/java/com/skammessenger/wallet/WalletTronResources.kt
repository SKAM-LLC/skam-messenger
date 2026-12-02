package com.skammessenger.wallet

/** Values are refreshed from getaccountresource; delegated resources are included by the node. */
internal data class WalletTronResources(
    val energy: Long = 0, val stakedBandwidth: Long = 0, val freeBandwidth: Long = 0
) {
    init { require(energy >= 0 && stakedBandwidth >= 0 && freeBandwidth >= 0) }
}

internal data class WalletTronResourceQuote(
    val energyUnits: Long, val energyPrice: Long, val bandwidthBytes: Int,
    val energyReserve: Long, val bandwidthReserve: Long
) {
    val feeLimit: Long get() = Math.multiplyExact(energyUnits, energyPrice)
    val reserve: Long get() = Math.addExact(energyReserve, bandwidthReserve)
    init {
        require(energyUnits in 0..6_250_000 && energyPrice in 1..100_000)
        require(bandwidthBytes in 1..1_000 && energyReserve in 0..500_000_000 && bandwidthReserve in 0..50_000_000)
        require(feeLimit <= 500_000_000 && energyReserve <= feeLimit)
    }
}

internal object WalletTronResourcePolicy {
    fun remaining(limit: Long, used: Long): Long {
        require(limit >= 0 && used >= 0)
        return if (used >= limit) 0 else limit - used
    }

    fun energyBudget(estimate: Long): Long {
        require(estimate in 1..5_000_000)
        return (Math.multiplyExact(estimate, 125) + 99) / 100
    }

    /** One raw_data field, one 65-byte signature, one VM result reserve (java-tron: 64). */
    fun bandwidthBytes(rawBytes: Int): Int {
        require(rawBytes in 1..4_096)
        var length = rawBytes
        var varint = 1
        while (length >= 128) { length = length ushr 7; varint++ }
        return 1 + varint + rawBytes + 1 + 1 + 65 + 64
    }

    fun quote(energyUnits: Long, energyPrice: Long, bytes: Int, bytePrice: Long,
              resources: WalletTronResources, activationFee: Long = 0,
              newAccountBandwidthFee: Long = 0, newAccountBandwidthRate: Long = 1,
              createsAccount: Boolean = false): WalletTronResourceQuote {
        require(energyUnits in 0..6_250_000 && energyPrice in 1..100_000)
        require(bytes in 1..1_000 && bytePrice in 1..100_000)
        require(activationFee in 0..50_000_000 && newAccountBandwidthFee in 0..50_000_000 && newAccountBandwidthRate in 1..100)
        val energyBurn = Math.multiplyExact(remaining(energyUnits, resources.energy), energyPrice)
        // Bandwidth pools cannot be combined. A pool must cover the entire transaction.
        // Free bandwidth is an estimate: the chain's shared free pool can change in flight.
        val bandwidthBurn = if (createsAccount) {
            Math.addExact(activationFee, if (resources.stakedBandwidth >= Math.multiplyExact(bytes.toLong(), newAccountBandwidthRate)) 0 else newAccountBandwidthFee)
        } else if (resources.stakedBandwidth >= bytes || resources.freeBandwidth >= bytes) 0
        else Math.multiplyExact(bytes.toLong(), bytePrice)
        return WalletTronResourceQuote(energyUnits, energyPrice, bytes, energyBurn, bandwidthBurn)
    }
}
