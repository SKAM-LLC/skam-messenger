package com.skammessenger.chats

import android.content.Context
import com.skammessenger.R

/** How this phone sends to one contact. Kept as the
 * direct chat's LINK mark (on this phone only, never sent); the contact picks their own for this account. */
internal enum class LinkMode(val code:Long,val title:Int,val sub:Int,val icon:String) {
    AUTO(0,R.string.conn_auto,R.string.conn_auto_sub,"swap"),
    INTERNET(1,R.string.conn_internet,R.string.conn_internet_sub,"globe"),
    BLUETOOTH(2,R.string.conn_bluetooth,R.string.conn_bluetooth_sub,"bluetooth"),
    WIFI(3,R.string.conn_wifi,R.string.conn_wifi_sub,"wifi");
    /** As the profile shows it: an earlier «Авто» as «Интернет» (it is no longer offered). */
    fun shown()=if(this==AUTO)INTERNET else this
    companion object {
        fun of(code:Long)=entries.firstOrNull { it.code==code } ?: AUTO
        /** The ways «Способ связи» offers. */
        val offeredWays=listOf(INTERNET,BLUETOOTH,WIFI)
        /** The direct link is in every build now (it was the
         * test app's only while stage 1 was being made). */
        @Suppress("UNUSED_PARAMETER") fun offered(context:Context)=true
    }
}
