package com.skammessenger.link

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.skammessenger.MainActivity
import com.skammessenger.R

/**
 * The direct link goes on with SKAM in the background - Android keeps the process (and Nearby's
 * connections) only for a foreground service, here of the connected-device kind, with its quiet line in the shade. Started
 * when SKAM leaves the screen while the link runs, stopped when SKAM is back or the account locks. It carries nothing itself.
 */
class LinkService:Service() {
    override fun onBind(intent:Intent?):IBinder?=null
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        val type=if(Build.VERSION.SDK_INT>=29)ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        try { ServiceCompat.startForeground(this,NOTIFICATION,notification(this),type);foreground=true } catch(_:Throwable) { stopSelf();return START_NOT_STICKY }
        // Stopped before it got here (SKAM back on screen at once): it went to the foreground as Android requires, and goes.
        if(!wanted) { foreground=false;ServiceCompat.stopForeground(this,ServiceCompat.STOP_FOREGROUND_REMOVE);stopSelf() }
        return START_NOT_STICKY
    }
    override fun onDestroy() { foreground=false;super.onDestroy() }
    companion object {
        private const val NOTIFICATION=4711
        private const val CHANNEL="skam-link"
        /** 06: SKAM crashed (ForegroundServiceDidNotStartInTimeException) - the service was stopped
         * after startForegroundService and before it had gone to the foreground (SKAM left the screen and came back at once),
         * which Android punishes. [stop] then only says it is not wanted; the service, once started, goes by itself. */
        @Volatile private var wanted=false
        @Volatile private var foreground=false
        fun start(context:Context) { wanted=true;runCatching { androidx.core.content.ContextCompat.startForegroundService(context,Intent(context,LinkService::class.java)) } }
        fun stop(context:Context) { wanted=false;if(foreground)runCatching { context.stopService(Intent(context,LinkService::class.java)) } }
        private fun notification(context:Context):Notification {
            if(Build.VERSION.SDK_INT>=26)context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL,context.getString(R.string.link_service_title),NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false);setSound(null,null);enableVibration(false);enableLights(false) })
            val open=PendingIntent.getActivity(context,0,Intent(context,MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            return NotificationCompat.Builder(context,CHANNEL).setSmallIcon(R.drawable.ic_stat_skam)
                .setContentTitle(context.getString(R.string.link_service_title)).setContentText(context.getString(R.string.link_service_text))
                .setShowWhen(false).setSilent(true).setLocalOnly(true).setOngoing(true).setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE).setContentIntent(open).build()
        }
    }
}
