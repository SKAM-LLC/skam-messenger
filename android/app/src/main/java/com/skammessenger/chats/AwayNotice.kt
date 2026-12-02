package com.skammessenger.chats

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.skammessenger.MainActivity
import com.skammessenger.R

/** The server is about to delete an account nobody has opened for most of its chosen time (server/account-away.js): the
 * phone says so a week before, and opening SKAM keeps the account. Nothing of the account is in the wake. */
object AwayNotice {
    private const val ID=7302

    /** From a wake's data {type:"away", days}. */
    @JvmStatic fun show(context:Context,data:Map<String,String>) {
        if(MainActivity.isInForeground())return
        val days=data["days"]?.toIntOrNull()?.takeIf { it in 1..30 } ?: return
        val manager=context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel=com.skammessenger.MessageSound.messages(context,manager)
        val open=Intent(context,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val tap=PendingIntent.getActivity(context,ID,open,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val text=context.resources.getQuantityString(R.plurals.away_notice,days,days)
        val notice=NotificationCompat.Builder(context,channel).setSmallIcon(R.drawable.ic_stat_skam)
            .setContentTitle("SKAM").setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT).setAutoCancel(true).setContentIntent(tap).build()
        runCatching { manager.notify("skam-away",ID,notice) }
    }
}
