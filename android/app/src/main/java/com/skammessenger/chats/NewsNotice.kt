package com.skammessenger.chats

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.skammessenger.MainActivity
import com.skammessenger.R

/** A new post of «S.K.A.M - news» for an account that turned its notifications on (server/push.js
 * sendOfficialPush): the post's title in the phone's language - SKAM's own public words, nothing of any account - under the
 * channel's name, on its own notification channel («Новости SKAM»); a tap opens SKAM. Not while SKAM is in front. */
object NewsNotice {
    private const val CHANNEL=com.skammessenger.MessageSound.NEWS
    private const val ID=7301

    /** From a wake's data {type:"official", id, ru, en}. */
    @JvmStatic fun show(context:Context,data:Map<String,String>) {
        if(MainActivity.isInForeground())return
        val id=data["id"]?.takeIf { Regex("[a-z0-9-]{1,40}").matches(it) } ?: return
        val lang=runCatching { context.resources.configuration.locales[0].language }.getOrDefault("en")
        val title=(if(lang in setOf("ru","uk","be"))data["ru"] else data["en"])?.trim()?.take(120)?.takeIf { it.isNotEmpty() }
            ?: data["en"]?.trim()?.take(120)?.takeIf { it.isNotEmpty() } ?: return
        val manager=context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        com.skammessenger.MessageSound.news(context,manager)
        val open=Intent(context,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val tap=PendingIntent.getActivity(context,ID,open,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notice=NotificationCompat.Builder(context,CHANNEL).setSmallIcon(R.drawable.ic_stat_skam)
            .setContentTitle(OfficialChannel.NAME).setContentText(title)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT).setSound(com.skammessenger.MessageSound.uri(context)) // Android 7
            .setAutoCancel(true).setContentIntent(tap).build()
        runCatching { manager.notify("skam-news:$id",ID,notice) }
    }
}
