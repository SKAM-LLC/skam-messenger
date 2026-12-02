package com.skammessenger.chats

import androidx.activity.ComponentActivity
import com.skammessenger.R

/** What «Кошельки и подарки» opens (NativeTextPlugin): the wallet, the groups' pots and the gifts' settings - each still the
 * flow it was (the wallet its own native window; pots and gifts the page's sheets, shown natively). Main thread. */
internal interface FinanceSource {
    fun alive():Boolean
    fun run(task:Runnable):Boolean
    fun open(what:String)
}

/** Settings → «Кошельки и подарки» natively (screens.js organizeSettings
 * "finance"): «Мои кошельки», «Кассы · Nile», «Получать подарки». Main thread. */
internal class NativeFinanceScreen private constructor(activity:ComponentActivity,private val source:FinanceSource,onClosed:()->Unit):
    NativeSettingsCover(activity,R.string.settings_finance,onClosed) {
    companion object {
        fun show(activity:ComponentActivity,source:FinanceSource,onClosed:()->Unit)=NativeFinanceScreen(activity,source,onClosed).also { it.mount() }
    }
    private var openedAt=0L
    override fun alive()=source.alive()
    override fun run(task:Runnable)=source.run(task)
    private fun once(what:String) { val now=android.os.SystemClock.elapsedRealtime();if(now-openedAt<1500)return;openedAt=now;source.open(what) }
    override fun render() {
        body.removeAllViews()
        val card=group(null)
        // No connected wallets any more - no line under «Мои кошельки». The eye at its end: the wallet in the tab bar or not (WalletTab); crossed out while it is hidden.
        val hidden=WalletTab.hidden(activity)
        row(card,s(R.string.fin_wallet),null,null,end=Triple(if(hidden)"eye-off" else "eye",s(if(hidden)R.string.fin_show_wallet else R.string.fin_hide_wallet)) {
            WalletTab.setHidden(activity,!hidden);render() }) { once("wallet") }
        if(com.skammessenger.Store.testnet(activity))row(card,s(R.string.fin_pots),null,null) { once("pots") } // not in Play (К2)
        row(card,s(R.string.fin_gifts),null,null) { once("gifts") }
    }
}
