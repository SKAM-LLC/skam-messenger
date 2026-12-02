package com.skammessenger

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Base64
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/** The phone's own wake channel. When it is on,
 * the account's push route names this installation's channel token (NativePushTokenInbox.latest) instead of the Firebase
 * one, and [KeepAliveService] holds a socket to the server that delivers the same sealed wakes Firebase would - so new
 * messages and calls arrive at once while the app is closed, without Google. The socket carries no account and no keys:
 * the random token is its only name, and every wake is sealed under the route's own key as a Firebase one is.
 * Installation-wide (the phone's notifications are one account's, DURESS-SPEC §7). */
internal object KeepAlive {
    private const val FILE="skam-keep-alive"
    private val TOKEN=Regex("skam-channel:[A-Za-z0-9_-]{43}")
    private fun prefs(c:Context)=c.applicationContext.getSharedPreferences(FILE,Context.MODE_PRIVATE)
    /** Never in the Google Play build: its foreground service type is not one Play allows here. */
    /** Never on - push comes through Firebase. */
    fun enabled(@Suppress("UNUSED_PARAMETER") context:Context)=false
    /** At the app's start: a channel turned on before is turned off for good (its token goes, the route names Firebase
     * again) and the service stops. */
    fun retire(context:Context) {
        if(prefs(context).getBoolean("on",false)) set(context,false) else sync(context)
    }
    /** This installation's channel token (made once; a new one when the setting is turned on again). */
    @Synchronized fun token(context:Context):String {
        prefs(context).getString("token",null)?.takeIf { TOKEN.matches(it) }?.let { return it }
        val raw=ByteArray(32).also { SecureRandom().nextBytes(it) }
        val token="skam-channel:"+Base64.encodeToString(raw,Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        raw.fill(0)
        check(prefs(context).edit().putString("token",token).commit())
        return token
    }
    /** The setting changed: the service starts or stops, and the open account's push lane registers its route again. */
    @Synchronized fun set(context:Context,on:Boolean) {
        if(on)return // Never turned on again.
        val p=prefs(context)
        // Off forgets the token: a later «on» names a new channel, the old one leads nowhere.
        check((if(on)p.edit().putBoolean("on",true) else p.edit().putBoolean("on",false).remove("token")).commit())
        sync(context)
        NativePushSignals.changed(NativePushSignals.Kind.TOKEN)
    }
    /** The service as the setting says (the app's start, the setting, the service's own restart). */
    fun sync(context:Context) {
        val app=context.applicationContext
        val intent=Intent(app,KeepAliveService::class.java)
        try {
            if(enabled(app)) androidx.core.content.ContextCompat.startForegroundService(app,intent) else app.stopService(intent)
        } catch(_:Exception) { /* Not allowed from here now (a background start): the app's next start tries again. */ }
    }
    /** The server this build talks to, as a socket address. */
    fun serverUrl():String=if(BuildConfig.QA_BUILD)BuildConfig.QA_SERVER_URL else "wss://app.skammessenger.com"
}

class KeepAliveService:Service() {
    companion object {
        // A new quiet channel - Android never lowers a channel a phone already has.
        private const val CHANNEL="keep_alive_quiet"
        private const val OLD_CHANNEL="keep_alive"
        private const val NOTIFICATION=7300
        private val STEPS=longArrayOf(2_000,5_000,10_000,30_000,60_000)
    }
    private val main=Handler(Looper.getMainLooper())
    private var socket:WebSocket?=null
    private var step=0
    private var stopped=false
    private val client:OkHttpClient by lazy {
        // Pings keep the line (and the carrier's NAT) open; a missed pong ends the socket and the service dials again.
        OkHttpClient.Builder().pingInterval(25,TimeUnit.SECONDS).connectTimeout(20,TimeUnit.SECONDS).readTimeout(0,TimeUnit.SECONDS).build()
    }

    override fun onBind(intent:Intent?):IBinder?=null

    override fun onCreate() {
        super.onCreate()
        val manager=getSystemService(NotificationManager::class.java)
        if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.O) {
            runCatching { manager?.deleteNotificationChannel(OLD_CHANNEL) }
            if(manager?.getNotificationChannel(CHANNEL)==null)
                manager?.createNotificationChannel(NotificationChannel(CHANNEL,getString(R.string.keepalive_channel),NotificationManager.IMPORTANCE_MIN).apply {
                    setShowBadge(false);setSound(null,null);enableVibration(false);enableLights(false)
                    lockscreenVisibility=Notification.VISIBILITY_SECRET })
        }
        val open=PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        // «Скрыть»: the system page of this one channel - turned off there, the line stays and nothing is shown.
        val hide=if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.O) PendingIntent.getActivity(this,1,
            Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE,packageName)
                .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID,CHANNEL).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) else null
        val shown:Notification=NotificationCompat.Builder(this,CHANNEL).setSmallIcon(R.drawable.ic_stat_skam)
            .setContentTitle(getString(R.string.keepalive_title)).setShowWhen(false).setSilent(true).setLocalOnly(true)
            .setOngoing(true).setPriority(NotificationCompat.PRIORITY_MIN).setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(open).setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .apply { if(hide!=null)addAction(0,getString(R.string.keepalive_hide),hide) }.build()
        val type=if(Build.VERSION.SDK_INT>=34)ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING else 0
        ServiceCompat.startForeground(this,NOTIFICATION,shown,type)
    }

    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        if(!KeepAlive.enabled(this)) { stopSelf();return START_NOT_STICKY }
        if(socket==null)dial()
        return START_STICKY
    }

    private fun dial() {
        if(stopped || !KeepAlive.enabled(this))return
        val token=KeepAlive.token(this)
        socket=client.newWebSocket(Request.Builder().url(KeepAlive.serverUrl()).build(),object:WebSocketListener() {
            override fun onOpen(webSocket:WebSocket,response:Response) {
                webSocket.send(JSONObject().put("t","wake_channel").put("token",token).put("id",1).toString())
            }
            override fun onMessage(webSocket:WebSocket,text:String) {
                val m=try { JSONObject(text) } catch(_:Exception) { return }
                when(m.optString("t")) {
                    // The channel is taken: the backoff starts again from its first step.
                    "wake_channel" -> step=0
                    "wake" -> {
                        val data=m.optJSONObject("data") ?: return
                        val map=HashMap<String,String>()
                        for(k in data.keys()) data.opt(k)?.let { v -> if(v is String) map[k]=v }
                        main.post { CallMessagingService.handleWake(applicationContext,map) }
                    }
                }
            }
            override fun onClosed(webSocket:WebSocket,code:Int,reason:String) = again(webSocket)
            override fun onFailure(webSocket:WebSocket,t:Throwable,response:Response?) = again(webSocket)
        })
    }
    private fun again(webSocket:WebSocket) {
        main.post {
            if(socket!==webSocket)return@post
            socket=null
            if(stopped || !KeepAlive.enabled(this)) { stopSelf();return@post }
            val wait=STEPS[minOf(step,STEPS.size-1)];step++
            main.postDelayed({ if(socket==null)dial() },wait)
        }
    }

    override fun onDestroy() {
        stopped=true
        main.removeCallbacksAndMessages(null)
        runCatching { socket?.close(1000,"off") };socket=null
        super.onDestroy()
    }
}
