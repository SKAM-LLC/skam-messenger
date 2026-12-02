package com.skammessenger.wallet

import java.math.BigInteger

/** Local fail-closed limits independent of node estimates and fiat quotes.
 * Native-asset fees also have a relative cap with a small transaction floor.
 * Token amounts and ETH fees have different units: never compare them directly.
 */
internal object WalletFeePolicy {
    val ETH_ABSOLUTE=BigInteger("10000000000000000") // 0.01 ETH
    private val ETH_FLOOR=BigInteger("500000000000000") // 0.0005 ETH
    fun ethereum(amount:BigInteger,fee:BigInteger,token:Boolean) {
        require(fee.signum()>0 && fee<=ETH_ABSOLUTE){"Комиссия выше лимита безопасности 0.01 ETH. Повторите позже"}
        if(!token)require(fee<=amount.divide(BigInteger.valueOf(5)).max(ETH_FLOOR)){"Комиссия слишком велика относительно суммы. Увеличьте сумму или повторите позже"}
    }
    fun bitcoin(amount:Long,fee:Long) {
        require(amount>0 && fee>0 && fee<=100_000L && fee<=maxOf(1_000L,amount/5)) {
            "Комиссия Bitcoin выше лимита безопасности: 0.001 BTC или 20% суммы (минимальный бюджет 1000 sat)"
        }
    }
    fun highEthereum(amount:BigInteger,fee:BigInteger,token:Boolean)=
        if(token)fee>BigInteger("1000000000000000") else fee.multiply(BigInteger.valueOf(20))>amount
    fun highBitcoin(amount:Long,fee:Long)=BigInteger.valueOf(fee).multiply(BigInteger.valueOf(20))>BigInteger.valueOf(amount)
}
