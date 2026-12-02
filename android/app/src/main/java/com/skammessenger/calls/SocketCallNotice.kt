package com.skammessenger.calls

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import com.skammessenger.MainActivity
import com.skammessenger.R

/** The line in the shade for an incoming call SKAM's own connection brought while SKAM is not on screen and no push showed
 * it. The server pushes every call (server/index.js rtc_signal), and CallMessagingService shows that push's line (7001)
 * unless SKAM is open; so this line covers what the push does not: a call that came while SKAM was open and SKAM then left
 * the screen, and a phone the push does not reach (emulators 2026-11-04 on the local server: the ringtone with nothing on
 * the screen). The caller, «Отклонить» and «Ответить»; a tap opens SKAM's own call screen. Silent itself: the ring stays
 * IncomingRingtone's, by SKAM's «Звук на звонок». No full-screen start: MainActivity does not show over the lock screen
 * (review 2026-11-04). Main thread only. */
object SocketCallNotice {
    const val ID=7003 // CallMessagingService 7001/7100, CallForegroundService 7002
    private const val PUSH_ID=7001 // CallMessagingService.NOTIFICATION_ID (package-private there)
    private const val CHANNEL="skam-calls-background"
    private const val EXTRA_ACTION="com.skammessenger.SOCKET_CALL"
    private const val EXTRA_NONCE="com.skammessenger.SOCKET_CALL_NONCE"
    private const val ACTION_DECLINE="com.skammessenger.SOCKET_CALL_DECLINE"
    /** The line shown now: its nonce, the call it is for, and its decline receiver. */
    private var nonce:String?=null
    private var callId:String?=null
    private var receiver:BroadcastReceiver?=null

    /** Shows the line for the call [call] from [name] (nothing when a push's line shows the call, or the app may not post),
     * [decline] for its «Отклонить»; the system takes it away after [ringLeftMs] whatever SKAM does (a SKAM Android froze in
     * the background cannot). A line already up for the same call stays; one swiped away or timed out is shown again. */
    fun show(context:Context,call:String,name:String,ringLeftMs:Long,decline:()->Unit) {
        val app=context.applicationContext
        val manager=app.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val active=runCatching { manager.activeNotifications.map { it.id } }.getOrDefault(emptyList())
        if(PUSH_ID in active) { hide(app);return }
        if(nonce!=null && callId==call && ID in active)return
        hide(app)
        if(Build.VERSION.SDK_INT>=33 && app.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)return
        if(Build.VERSION.SDK_INT>=26 && manager.getNotificationChannel(CHANNEL)==null)
            manager.createNotificationChannel(NotificationChannel(CHANNEL,app.getString(R.string.call_channel_background),NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null,null);enableVibration(false);description=app.getString(R.string.call_channel_description) })
        val n=java.util.UUID.randomUUID().toString()
        // FLAG_CANCEL_CURRENT: an earlier line's buttons stop working instead of carrying this line's nonce (review 2026-11-04).
        val flags=PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT
        fun open(action:String,code:Int)=PendingIntent.getActivity(app,code,Intent(app,MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra(EXTRA_ACTION,action).putExtra(EXTRA_NONCE,n),flags)
        val declined=PendingIntent.getBroadcast(app,ID,Intent(ACTION_DECLINE).setPackage(app.packageName).putExtra(EXTRA_NONCE,n),flags)
        val who=name.trim().ifEmpty { null }
        // A locked screen that hides private content shows only «SKAM · Входящий звонок», without buttons.
        val hidden=NotificationCompat.Builder(app,CHANNEL).setSmallIcon(R.drawable.ic_call_notification)
            .setContentTitle(app.getString(R.string.call_notification_title)).build()
        val line=NotificationCompat.Builder(app,CHANNEL)
            .setSmallIcon(R.drawable.ic_call_notification).setColor(0xFF21409A.toInt())
            // An unknown caller is said so, never "SKAM" alone.
            .setContentTitle(who ?: app.getString(R.string.call_unknown_caller))
            .setContentText(app.getString(R.string.call_notification_title))
            .setCategory(NotificationCompat.CATEGORY_CALL).setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(hidden)
            .setOngoing(true).setAutoCancel(false).setSound(null).setVibrate(null)
            .setTimeoutAfter(ringLeftMs.coerceIn(1_000L,CallTiming.RING_MS)+2_000L)
            .setContentIntent(open("open",ID+1))
            .addAction(0,app.getString(R.string.call_decline),declined)
            .addAction(0,app.getString(R.string.call_accept),open("accept",ID+2))
            .build()
        val r=object:BroadcastReceiver() {
            override fun onReceive(c:Context?,intent:Intent?) { val shown=nonce
                if(shown!=null && intent?.getStringExtra(EXTRA_NONCE)==shown) { hide(app);decline() } }
        }
        try { if(Build.VERSION.SDK_INT>=33)app.registerReceiver(r,IntentFilter(ACTION_DECLINE),Context.RECEIVER_NOT_EXPORTED)
            else app.registerReceiver(r,IntentFilter(ACTION_DECLINE)) }
        catch(_:RuntimeException) { return }
        nonce=n;callId=call;receiver=r
        try { manager.notify(ID,line) } catch(_:RuntimeException) { hide(app) }
    }

    /** Takes the line away (the call answered, declined or over, a push's line shown, SKAM started again). */
    fun hide(context:Context) {
        val app=context.applicationContext
        nonce=null;callId=null
        receiver?.let { runCatching { app.unregisterReceiver(it) } };receiver=null
        (app.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.cancel(ID)
    }

    /** The call a press on the line shown now asked SKAM to answer, from the intent that brought SKAM up; null for a tap that
     * only opens, any other intent, or an older line. */
    fun answered(intent:Intent?):String? {
        val action=intent?.getStringExtra(EXTRA_ACTION) ?: return null
        val n=intent.getStringExtra(EXTRA_NONCE)
        intent.removeExtra(EXTRA_ACTION);intent.removeExtra(EXTRA_NONCE)
        return callId.takeIf { action=="accept" && n!=null && n==nonce }
    }
}
