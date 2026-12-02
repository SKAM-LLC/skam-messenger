package com.skammessenger.wallet

import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

/** Public price snapshot only; never contains wallet secrets. */
internal data class WalletGiftQuote(val requestedUsd:String,val amount:BigInteger,
    val assetPrice:BigDecimal,val feePrice:BigDecimal?) {
    init {
        require(amount.signum()>0 && assetPrice.signum()>0)
        require(feePrice==null || feePrice.signum()>0)
    }
}

internal data class WalletPaymentPreview(val amount:String,val fee:String,val total:String,
    val feeLabel:String,val gift:String?,val feeUsd:String?,val totalUsd:String?) {
    companion object {
        fun usd(value:BigDecimal):String {
            require(value.signum()>=0)
            if(value.signum()>0&&value<BigDecimal("0.01"))return "< $0.01"
            return "$"+value.setScale(2,RoundingMode.HALF_UP).toPlainString()
        }
        fun create(amount:BigInteger,decimals:Int,symbol:String,fee:BigInteger?,feeDecimals:Int,
                   feeSymbol:String,sameAsset:Boolean,feeLabel:String,gift:WalletGiftQuote?):WalletPaymentPreview {
            require(amount.signum()>0 && decimals in 0..18 && feeDecimals in 0..18)
            require(fee==null || fee.signum()>=0)
            if(sameAsset)require(decimals==feeDecimals&&symbol==feeSymbol)
            gift?.let{require(it.amount==amount)}
            val sent=WalletAmount.format(amount,decimals)+" "+symbol
            val feeText=fee?.let{WalletAmount.format(it,feeDecimals)+" "+feeSymbol}?:"Определит внешний кошелёк"
            val total=when {fee==null->sent+" + комиссия кошелька";sameAsset->WalletAmount.format(amount+fee,decimals)+" "+symbol;else->sent+" + "+feeText}
            val cost=if(fee!=null&&gift?.feePrice!=null)BigDecimal(fee,feeDecimals)*gift.feePrice else null
            val totalFiat=if(cost!=null&&gift!=null)BigDecimal(amount,decimals)*gift.assetPrice+cost else null
            return WalletPaymentPreview(sent,feeText,total,feeLabel,gift?.let{"Подарок на "+usd(BigDecimal(it.requestedUsd.replace(',','.')))},
                cost?.let{"≈ "+usd(it)},totalFiat?.let{"≈ "+usd(it)})
        }
    }
}

/** Adjust unsigned fee bids only. Recipient, amount, nonce, gas limit and quote age stay fixed. */
internal object WalletFeeSpeed {
    fun percent(value:BigInteger,percent:Int):BigInteger {
        require(value.signum()>=0 && value<=WalletAmount.UINT256_MAX && percent in 100..300)
        return value.multiply(BigInteger.valueOf(percent.toLong())).add(BigInteger.valueOf(99)).divide(BigInteger.valueOf(100))
    }
    fun evm(draft:WalletEvmDraft,percent:Int):WalletEvmDraft = draft.copy(
        maxFeePerGas=percent(draft.maxFeePerGas,percent),
        priorityFeePerGas=percent(draft.priorityFeePerGas,percent).let{if(percent>100)it.max(draft.priorityFeePerGas+BigInteger.ONE)else it})
    fun bitcoin(rate:Long,percent:Int):Long {
        require(rate in 1..10_000)
        return WalletAmount.toLongExact(percent(BigInteger.valueOf(rate),percent)).also{require(it in 1..10_000){"Ставка Bitcoin выше допустимого предела"}}
    }
}

/** design/integration/05: the one review card of a transfer (EVM, Bitcoin, Tron) - the amount and its euros, the whole address in
 * groups of four (the first and last groups are the ones to compare), the network, the fee with its euros and what leaves the
 * wallet. Euros only from fetched prices: otherwise «нет данных». */
internal data class WalletReviewCard(val amount:String,val amountEur:String,val address:List<String>,val network:String?,
    val fee:String,val feeEur:String,val debit:String)
internal object WalletReview {
    const val NO_DATA="нет данных"
    fun groups(address:String):List<String> { require(address.isNotBlank());return address.chunked(4) }
    fun eur(value:BigDecimal?):String = value?.let{"≈ "+WalletPortfolio.euro(it)} ?: NO_DATA
    fun card(amount:BigInteger,decimals:Int,symbol:String,fee:BigInteger,feeDecimals:Int,feeSymbol:String,
             to:String?,network:String?,price:BigDecimal?,feePrice:BigDecimal?):WalletReviewCard {
        // [to] and [network] null: the review screen shows them itself (its protected snapshot, test-wallet-dashboard-navigation).
        require(amount.signum()>0 && fee.signum()>=0 && decimals in 0..18 && feeDecimals in 0..18 && network?.isBlank()!=true)
        val same=symbol==feeSymbol&&decimals==feeDecimals
        val amountText=WalletAmount.format(amount,decimals)+" "+symbol
        val feeText=WalletAmount.format(fee,feeDecimals)+" "+feeSymbol
        val debit=if(same)WalletAmount.format(amount+fee,decimals)+" "+symbol else amountText+" + "+feeText
        return WalletReviewCard(amountText,eur(price?.let{BigDecimal(amount,decimals)*it}),to?.let(::groups)?:emptyList(),network,
            feeText,eur(feePrice?.let{BigDecimal(fee,feeDecimals)*it}),debit)
    }
}
