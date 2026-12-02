package com.skammessenger.chats

import android.content.Context
import java.util.concurrent.CopyOnWriteArrayList

/** «Кошелёк» hidden from the tab bar:
 * «Настройки» takes its place and «Профиль» comes after it. The wallet still opens from «Кошельки и подарки». A setting of
 * this phone. */
internal object WalletTab {
    private const val PREFS="skam_tabs"
    private const val KEY="wallet_hidden"
    private val listeners=CopyOnWriteArrayList<()->Unit>()
    fun hidden(context:Context):Boolean=runCatching { context.applicationContext.getSharedPreferences(PREFS,Context.MODE_PRIVATE).getBoolean(KEY,false) }.getOrDefault(false)
    /** Main: kept, and the tab bar follows at once. */
    fun setHidden(context:Context,on:Boolean) {
        runCatching { context.applicationContext.getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit().putBoolean(KEY,on).apply() }
        for(l in listeners)runCatching { l() }
    }
    fun listen(change:()->Unit):()->Unit { listeners.add(change);return { listeners.remove(change) } }
}
