package com.skammessenger.wallet

import java.math.BigDecimal
import java.math.BigInteger

/** One coin of the home screen (design/integration/05): one row a coin, its networks inside - Tether's TRC-20 and ERC-20
 * balances under one «Tether». [amount] is the coin's sum over the networks whose balance came (null: none yet);
 * [eur] only when every network's balance and the coin's price came (prices are never made up). */
internal data class WalletCoinLine(val id:String,val title:String,val subtitle:String?,val logo:String,val chips:List<String>,
    val networks:List<WalletNetworkLine>,val amount:String?,val eur:BigDecimal?) {
    val assets get()=networks.map{it.asset}
}
/** One network of a coin: its chip («TRC-20») and that network's own balance and euros. */
internal data class WalletNetworkLine(val asset:WalletAsset,val chip:String,val amount:String?,val eur:BigDecimal?)

/** Display-only freshness: never used for signing or spendable amounts. */
internal object WalletBalancePresentation {
    fun assetStatus(asset:WalletAsset,state:WalletBalanceState):String {
        val value=state.balances[asset]
        val time=value?.at?.let{java.text.SimpleDateFormat("dd.MM HH:mm",java.util.Locale.getDefault()).format(java.util.Date(it))}
        return when {
            asset in state.pending -> if(value==null) "Запрашиваем баланс…" else "Обновляем · сохранено $time"
            asset in state.failed -> if(value==null) "Баланс не получен" else "Не обновлено · данные $time"
            asset in state.refreshed -> "Обновлено $time"
            value!=null -> "Сохранено $time"
            else -> "Ожидаем данные сети"
        }
    }

    private class Group(val id:String,val title:String,val subtitle:String?,val logo:String,val members:List<Pair<WalletAsset,String>>)
    private val GROUPS=listOf(
        Group("btc","Bitcoin","BTC","bitcoin",listOf(WalletAsset.BTC to "")),
        Group("eth","Ethereum","ETH","ethereum",listOf(WalletAsset.ETH to "")),
        Group("usdt","Tether",null,"usdt",listOf(WalletAsset.USDT_TRON to "TRC-20",WalletAsset.USDT_ETH to "ERC-20")),
        Group("usdc","USD Coin",null,"usdc",listOf(WalletAsset.USDC_ETH to "ERC-20")),
        // The ticker alone, as the other coins (was «TRX · для комиссий в сети Tron»).
        Group("trx","Tron","TRX","tron",listOf(WalletAsset.TRX to "")),
    )

    /** The home screen's coins for [assets] (in the groups' order; an asset outside them is a coin of its own). */
    fun coins(state:WalletBalanceState,assets:List<WalletAsset> = WalletAsset.main):List<WalletCoinLine> {
        val lines=GROUPS.mapNotNull { g ->
            val members=g.members.filter{it.first in assets}
            if(members.isEmpty())null else line(g.id,g.title,g.subtitle,g.logo,members,state)
        }
        val grouped=GROUPS.flatMap{g->g.members.map{it.first}}.toSet()
        val others=assets.filter{it !in grouped}.map{a->line(a.name.lowercase(),a.title,a.network,a.logo,listOf(a to ""),state)}
        return lines+others
    }
    private fun line(id:String,title:String,subtitle:String?,logo:String,members:List<Pair<WalletAsset,String>>,state:WalletBalanceState):WalletCoinLine {
        val networks=members.map{(asset,chip)->
            val value=state.balances[asset]?.amount
            WalletNetworkLine(asset,chip,value?.let(asset::amount),value?.let{euros(asset,it,state)})
        }
        val known=members.mapNotNull{(asset,_)->state.balances[asset]?.amount?.let{asset to it}}
        val first=members.first().first
        // One coin's networks share its decimals and symbol (USDT 6 on Tron and on Ethereum).
        val sum=if(known.isEmpty())null else known.fold(BigInteger.ZERO){s,(_,v)->s+v}
        val amount=sum?.let(first::amount)
        val eur=if(networks.all{it.eur!=null})networks.fold(BigDecimal.ZERO){s,n->s+n.eur!!} else null
        return WalletCoinLine(id,title,subtitle,logo,members.map{it.second}.filter{it.isNotEmpty()},networks,amount,eur)
    }
    private fun euros(asset:WalletAsset,amount:BigInteger,state:WalletBalanceState):BigDecimal?=
        state.quotes[asset.priceId]?.let{BigDecimal(amount,asset.decimals)*it.eur}
}
