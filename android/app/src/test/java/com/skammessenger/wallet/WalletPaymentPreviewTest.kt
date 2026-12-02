package com.skammessenger.wallet

import java.math.BigDecimal
import java.math.BigInteger
import org.junit.Assert.*
import org.junit.Test

class WalletPaymentPreviewTest {
    private fun n(s:String)=BigInteger(s)
    private fun rejects(action:()->Unit){assertTrue(runCatching(action).isFailure)}
    private fun draft()=WalletEvmDraft("0x"+"12".repeat(20),"0x"+"34".repeat(20),n("20000000"),n("7"),n("65000"),n("3000000000"),n("1000000000"),100,WalletEvmAsset.USDT_ERC20)
    private val gift=WalletGiftQuote("20",n("20000000"),BigDecimal.ONE,BigDecimal("3000"))
    @Test fun twentyDollarTokenGiftKeepsEthFeeSeparate(){
        val p=WalletPaymentPreview.create(n("20000000"),6,"USDT",n("200000000000000"),18,"ETH",false,"Максимальная комиссия",gift)
        assertEquals("20 USDT",p.amount)
        assertEquals("0.0002 ETH",p.fee)
        assertEquals("20 USDT + 0.0002 ETH",p.total)
        assertEquals("≈ $0.60",p.feeUsd)
        assertEquals("≈ $20.60",p.totalUsd)
    }
    @Test fun bitcoinAddsFeeInTheSameUnits(){
        val q=WalletGiftQuote("20",n("20000"),BigDecimal("100000"),BigDecimal("100000"))
        val p=WalletPaymentPreview.create(n("20000"),8,"BTC",n("500"),8,"BTC",true,"Комиссия",q)
        assertEquals("0.000205 BTC",p.total)
        assertEquals("≈ $20.50",p.totalUsd)
    }
    @Test fun unknownExternalFeeIsNeverDisplayedAsZero(){
        val p=WalletPaymentPreview.create(n("20000"),8,"BTC",null,8,"BTC",true,"Комиссия",null)
        assertEquals("Определит внешний кошелёк",p.fee)
        assertTrue(p.total.contains("+ комиссия"))
        assertNull(p.feeUsd);assertNull(p.totalUsd)
    }
    @Test fun absentFeeExchangeRateKeepsNativeFeeVisible(){
        val p=WalletPaymentPreview.create(gift.amount,6,"USDT",n("1000000"),6,"TRX",false,"Оценка",gift.copy(feePrice=null))
        assertEquals("1 TRX",p.fee);assertNull(p.feeUsd);assertNull(p.totalUsd)
    }
    @Test fun zeroResourceFeeIsARealZero(){
        val p=WalletPaymentPreview.create(gift.amount,6,"USDT",BigInteger.ZERO,6,"TRX",false,"Оценка",gift.copy(feePrice=BigDecimal("0.3")))
        assertEquals("0 TRX",p.fee);assertEquals("≈ $20.00",p.totalUsd)
    }
    @Test fun smallPositiveFeeDoesNotRoundToZero(){assertEquals("< $0.01",WalletPaymentPreview.usd(BigDecimal("0.0000001")))}
    @Test fun fiatTotalUsesActualCryptoAmountNotTheTypedTarget(){
        val q=WalletGiftQuote("20",n("6666666"),BigDecimal("3"),BigDecimal("3"))
        val p=WalletPaymentPreview.create(q.amount,6,"COIN",n("10000"),6,"COIN",true,"Комиссия",q)
        assertEquals("6.676666 COIN",p.total);assertEquals("≈ $20.03",p.totalUsd)
    }
    @Test fun mismatchedSnapshotAndMixedUnitAdditionFailClosed(){
        rejects{WalletPaymentPreview.create(n("1"),6,"USDT",n("1"),18,"ETH",false,"fee",gift)}
        rejects{WalletPaymentPreview.create(n("1"),6,"USDT",n("1"),18,"ETH",true,"fee",null)}
    }
    @Test fun boostChangesOnlyFeeBids(){
        val d=draft();val fast=WalletFeeSpeed.evm(d,115)
        assertEquals(d.copy(maxFeePerGas=n("3450000000"),priorityFeePerGas=n("1150000000")),fast)
        assertEquals(d.amount,fast.amount);assertEquals(d.gasLimit,fast.gasLimit);assertEquals(d.createdAtElapsed,fast.createdAtElapsed)
    }
    @Test fun normalPresetRestoresTheOriginalBid(){val d=draft();assertEquals(d,WalletFeeSpeed.evm(d,100))}
    @Test fun boostKeepsZeroTipFromStayingZero(){assertEquals(BigInteger.ONE,WalletFeeSpeed.evm(draft().copy(priorityFeePerGas=BigInteger.ZERO),115).priorityFeePerGas)}
    @Test fun changingRatesDoesNotRefreshAnExpiredQuote(){val d=WalletFeeSpeed.evm(draft(),115);rejects{d.requireCurrent(90_101)}}
    @Test fun cannotEscapeExistingAbsoluteFeeLimit(){
        val high=draft().copy(maxFeePerGas=n("150000000000"))
        rejects{WalletFeeSpeed.evm(high,115)}
    }
    @Test fun bitcoinRoundingIsUpwardAndBounded(){
        assertEquals(3L,WalletFeeSpeed.bitcoin(2,115));assertEquals(115L,WalletFeeSpeed.bitcoin(100,115))
        rejects{WalletFeeSpeed.bitcoin(10000,115)};rejects{WalletFeeSpeed.bitcoin(1,99)}
    }
    @Test fun raisedFeesExposeFundingGapBeforeApproval(){
        val d=draft().copy(availableNative=draft().maximumFee)
        assertEquals(BigInteger.ZERO,d.fundingGap)
        assertTrue(WalletFeeSpeed.evm(d,115).fundingGap.signum()>0)
    }
    // design/integration/05: the one review card.
    @Test fun reviewCardShowsTheWholeAddressInFours(){
        val c=WalletReview.card(java.math.BigInteger.valueOf(1_500_000),6,"USDT",java.math.BigInteger.valueOf(2_000_000),6,"TRX",
            "TXYZabcd1234efgh5678ijkl90mnopqrst","Tron · TRC-20",java.math.BigDecimal("0.9"),null)
        assertEquals("TXYZabcd1234efgh5678ijkl90mnopqrst",c.address.joinToString(""))
        assertTrue(c.address.dropLast(1).all{it.length==4})
        assertEquals("Tron · TRC-20",c.network)
        assertTrue(c.amountEur.startsWith("≈ "))
        assertEquals(WalletReview.NO_DATA,c.feeEur) // no TRX price fetched: never made up
        assertTrue(c.debit.contains(" + ")) // the fee is in another coin
    }
    @Test fun reviewCardSumsTheFeeOfTheSameCoin(){
        val c=WalletReview.card(java.math.BigInteger.valueOf(100_000),8,"BTC",java.math.BigInteger.valueOf(2_000),8,"BTC","bc1qxyz","Bitcoin",null,null)
        assertEquals(WalletAmount.format(java.math.BigInteger.valueOf(102_000),8)+" BTC",c.debit)
        assertEquals(WalletReview.NO_DATA,c.amountEur)
    }
}
