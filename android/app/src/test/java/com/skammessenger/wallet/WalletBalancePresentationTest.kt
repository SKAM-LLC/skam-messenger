package com.skammessenger.wallet

import org.junit.Assert.*
import org.junit.Test
import java.math.BigInteger

class WalletBalancePresentationTest {
    private val asset=WalletAsset.ETH
    private val saved=WalletBalanceState(balances=mapOf(asset to WalletBalanceValue(BigInteger.ZERO,1700000000000L)))
    @Test fun cachedZeroIsNotPresentedAsFresh(){
        assertTrue(WalletBalancePresentation.assetStatus(asset,saved).startsWith("Сохранено"))
        assertTrue(WalletBalancePresentation.assetStatus(asset,saved.copy(pending=setOf(asset))).startsWith("Обновляем"))
        assertTrue(WalletBalancePresentation.assetStatus(asset,saved.copy(failed=setOf(asset))).startsWith("Не обновлено"))
        assertTrue(WalletBalancePresentation.assetStatus(asset,saved.copy(refreshed=setOf(asset))).startsWith("Обновлено"))
    }
    @Test fun missingBalanceIsNeverZero(){
        val state=WalletBalanceState()
        assertEquals("Ожидаем данные сети",WalletBalancePresentation.assetStatus(asset,state))
        assertEquals("Запрашиваем баланс…",WalletBalancePresentation.assetStatus(asset,state.copy(pending=setOf(asset))))
        assertEquals("Баланс не получен",WalletBalancePresentation.assetStatus(asset,state.copy(failed=setOf(asset))))
        assertNull(state.totalFor(listOf(asset)))
    }
    @Test fun oneFailedNetworkDoesNotMarkOthersFailed(){
        val state=saved.copy(failed=setOf(WalletAsset.BTC),refreshed=setOf(asset))
        assertTrue(WalletBalancePresentation.assetStatus(asset,state).startsWith("Обновлено"))
        assertEquals("Баланс не получен",WalletBalancePresentation.assetStatus(WalletAsset.BTC,state))
    }
    // design/integration/05: one row a coin, its networks inside.
    private fun value(n:Long)=WalletBalanceValue(BigInteger.valueOf(n),1700000000000L)
    private fun quote(eur:String)=WalletPortfolio.Quote(java.math.BigDecimal(eur),1700000000000L)
    @Test fun coinsGroupTetherNetworksUnderOneRow(){
        val state=WalletBalanceState(balances=mapOf(WalletAsset.USDT_TRON to value(1_500_000),WalletAsset.USDT_ETH to value(2_000_000)),
            quotes=mapOf("tether" to quote("0.9")))
        val coins=WalletBalancePresentation.coins(state)
        assertEquals(listOf("btc","eth","usdt","usdc","trx"),coins.map{it.id})
        val usdt=coins.single{it.id=="usdt"}
        assertEquals("Tether",usdt.title)
        assertEquals(listOf("TRC-20","ERC-20"),usdt.chips)
        assertEquals(listOf(WalletAsset.USDT_TRON,WalletAsset.USDT_ETH),usdt.assets)
        assertEquals(WalletAsset.USDT_TRON.amount(BigInteger.valueOf(3_500_000)),usdt.amount)
        assertEquals(0,java.math.BigDecimal("3.15").compareTo(usdt.eur))
        assertEquals(WalletAsset.USDT_TRON.amount(BigInteger.valueOf(1_500_000)),usdt.networks[0].amount)
        assertEquals(0,java.math.BigDecimal("1.8").compareTo(usdt.networks[1].eur))
    }
    @Test fun coinsNeverMakeUpPricesOrBalances(){
        val state=WalletBalanceState(balances=mapOf(WalletAsset.USDT_TRON to value(1_000_000)),quotes=mapOf("tether" to quote("1")))
        val usdt=WalletBalancePresentation.coins(state).single{it.id=="usdt"}
        assertNotNull(usdt.amount) // the network that answered
        assertNull("no euros while a network's balance is missing",usdt.eur)
        assertNull(usdt.networks[1].amount)
        val btc=WalletBalancePresentation.coins(WalletBalanceState(balances=mapOf(WalletAsset.BTC to value(100_000)))).single{it.id=="btc"}
        assertNotNull(btc.amount);assertNull("no price, no euros",btc.eur)
        val empty=WalletBalancePresentation.coins(WalletBalanceState())
        assertTrue(empty.all{it.amount==null&&it.eur==null})
    }
    @Test fun coinsNameTheirNetworksAlways(){
        val coins=WalletBalancePresentation.coins(WalletBalanceState())
        assertEquals("TRX",coins.single{it.id=="trx"}.subtitle) // The ticker alone.
        assertEquals(listOf("ERC-20"),coins.single{it.id=="usdc"}.chips)
        assertEquals("BTC",coins.single{it.id=="btc"}.subtitle)
        // An asset outside the groups is a coin of its own.
        assertEquals(listOf("test_eth"),WalletBalancePresentation.coins(WalletBalanceState(),listOf(WalletAsset.TEST_ETH)).map{it.id})
    }
}
