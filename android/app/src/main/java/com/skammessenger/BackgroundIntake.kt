package com.skammessenger

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import com.skammessenger.history.NativeDmRuntime
import com.skammessenger.history.NativeDmRuntimeTextIncomingPort
import com.skammessenger.history.NativeDmTextIncomingCoordinator
import com.skammessenger.history.VaultError
import com.skammessenger.history.VaultException
import com.skammessenger.history.VaultProcess
import com.skammessenger.ratchet.DmV2Refusal
import com.skammessenger.ratchet.DmV2TransportFailure
import java.io.Closeable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** The closed app receives by
 * itself. A message push (CallMessagingService) starts [BackgroundIntakeService]; it opens the account the vault's background
 * opener names (NativeHistoryStore.unlockWithBackground: the last opening within 24 h, intake keys only), signs in on its own
 * [IntakeLine] with the intake key the server lets fetch and acknowledge only, and runs the ordinary intake passes until the
 * queue is empty. Nothing runs while SKAM's window has the account open (its own session receives), without an opener, or
 * with the switch off. The notices themselves still come from the pushes (NativePushWake). */
internal object BackgroundIntake {
    private val running=AtomicBoolean(false)
    /** When the current run was asked for: a run whose service never started (the process killed first) frees the flag. */
    @Volatile private var runSince=0L
    @Volatile private var again=false
    /** At most this long per run (a short foreground service lasts about three minutes). */
    private const val BUDGET_MS=150_000L
    /** QA builds only (BackgroundIntakeQaReceiver --el budget): a shorter next run, to see one end with messages left and the
     * server's follow-up wake («дозапрос») start the next. */
    @Volatile private var qaNextBudget=0L
    internal fun qaBudget(ms:Long) { if(BuildConfig.QA_BUILD && ms in 5_000L..BUDGET_MS)qaNextBudget=ms }
    internal fun nextBudget():Long { val qa=qaNextBudget;qaNextBudget=0L;return if(BuildConfig.QA_BUILD && qa>0L)qa else BUDGET_MS }

    /** A push (or the QA trigger) asks for a run; one at a time, a request during a run makes it go on once more. Without a
     * live opener or with the switch off nothing starts (review 2026-11-22: no service and no notice for nothing). */
    fun kick(context:Context) {
        val app=context.applicationContext
        if(!running.get()) {
            val ready=runCatching { VaultProcess.use(app) { it.backgroundIntakeOn() && it.backgroundOpenerUntil()!=null } }.getOrDefault(false)
            if(!ready)return
        }
        val now=android.os.SystemClock.elapsedRealtime()
        if(running.get() && now-runSince>BUDGET_MS+60_000L)running.set(false)
        if(!running.compareAndSet(false,true)) { again=true;return }
        runSince=now
        val started=runCatching {
            val intent=Intent(app,BackgroundIntakeService::class.java)
            if(Build.VERSION.SDK_INT>=26)app.startForegroundService(intent) else app.startService(intent)
        }.isSuccess
        if(!started) {
            // Not allowed to start a service now (no push exemption): a short run in this process with a wake lock.
            Thread({ try { runHeld(app,30_000L) } finally { finishRun() } },"skam-background-intake").start()
        }
    }
    internal fun finishRun() { running.set(false) }

    /** One run with a partial wake lock: open, sign in, receive until empty, close everything - all of it, the passes a push
     * during the run asks for included, within ONE [budget] (review 2026-11-22: a short service lasts about three minutes). */
    internal fun runHeld(context:Context,budget:Long=BUDGET_MS) {
        val deadline=android.os.SystemClock.elapsedRealtime()+budget
        val power=context.getSystemService(PowerManager::class.java)
        val lock=power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"skam:background-intake")
        lock?.acquire(budget+10_000L)
        try {
            do { again=false;runOnce(context,deadline) } while(again && android.os.SystemClock.elapsedRealtime()<deadline-15_000L)
        } finally { runCatching { lock?.release() } }
    }

    private fun runOnce(context:Context,deadline:Long) {
        val store=VaultProcess.acquire(context)
        try {
            if(!store.backgroundIntakeOn() || store.backgroundOpenerUntil()==null)return
            val session=try { store.unlockWithBackground() }
                catch(e:VaultException) { android.util.Log.w("SKAM","background intake: no opening ("+e.code+")");return }
            try {
                val seed=store.backgroundIntakeSeed(session)
                try {
                    var line:IntakeLine?=null
                    val runtime=NativeDmRuntime.attachBackground(store,session) { payload ->
                        (line ?: throw DmV2TransportFailure("нет соединения")).request(payload)
                    }
                    try {
                        val target=runtime.intakeTarget()
                        line=IntakeLine.connect(session.account.server,session.account.account,target.first,target.second,seed)
                        try { receive(runtime,deadline) } finally { line.close() }
                    } finally { runCatching { runtime.close() } }
                } finally { seed.fill(0) }
            } finally { runCatching { store.lockSession(session) } }
        } catch(e:Throwable) {
            android.util.Log.w("SKAM","background intake stopped: "+e.javaClass.simpleName+" "+(e as? VaultException)?.code+" "+(e.message?.take(80) ?: "")+
                " at "+e.stackTrace.take(4).joinToString(" < ") { it.className.substringAfterLast('.')+"."+it.methodName+":"+it.lineNumber })
        } finally { VaultProcess.release(store) }
    }

    private fun receive(runtime:NativeDmRuntime,deadline:Long) {
        val port=NativeDmRuntimeTextIncomingPort(runtime)
        val coordinator=NativeDmTextIncomingCoordinator(port,sealedPort=port)
        try {
            var total=0;var retries=0;val started=android.os.SystemClock.elapsedRealtime()
            while(android.os.SystemClock.elapsedRealtime()<deadline) {
                val result=coordinator.pollOnce()
                total+=result.committed.size
                when(result.stop) {
                    NativeDmTextIncomingCoordinator.Stop.PAGE_COMPLETE,NativeDmTextIncomingCoordinator.Stop.BUDGET-> { retries=0;continue }
                    // A network that keeps failing ends the run; the next push starts another.
                    NativeDmTextIncomingCoordinator.Stop.BUSY,NativeDmTextIncomingCoordinator.Stop.RETRYABLE-> { if(++retries>=10)break;Thread.sleep(500) }
                    else->break
                }
            }
            android.util.Log.w("SKAM","background intake: $total received in ${android.os.SystemClock.elapsedRealtime()-started} ms")
        } finally { runCatching { coordinator.close() } }
    }
}

/** The closed app's own line to the server, signed in with the window's intake key: the server lets it
 * fetch and acknowledge this device's messages only - no sending, no device or account change. No account key on it. */
internal class IntakeLine private constructor(private val socket:WebSocket,private val replies:ConcurrentHashMap<Int,CompletableFuture<JSONObject>>):Closeable {
    private val nextId=AtomicInteger(1)
    fun request(payload:JSONObject,timeoutSeconds:Long=20):JSONObject {
        val id=nextId.getAndIncrement()
        val reply=CompletableFuture<JSONObject>()
        replies[id]=reply
        try {
            if(!socket.send(JSONObject(payload.toString()).put("id",id).toString()))throw DmV2TransportFailure("не удалось отправить")
            val answer=try { reply.get(timeoutSeconds,TimeUnit.SECONDS) }
                catch(_:java.util.concurrent.TimeoutException) { throw DmV2TransportFailure("сервер не ответил") }
                catch(e:java.util.concurrent.ExecutionException) { throw DmV2TransportFailure(e.cause?.message ?: "связь оборвалась") }
            if(answer.optString("t")=="error") {
                val message=answer.optString("error")
                if(message in NetPlugin.TRANSIENT_SERVER_ERRORS)throw DmV2TransportFailure(message)
                throw DmV2Refusal(message)
            }
            return answer
        } finally { replies.remove(id) }
    }
    override fun close() {
        runCatching { socket.close(1000,"done") }
        replies.values.forEach { it.completeExceptionally(IllegalStateException("closed")) }
    }

    companion object {
        private const val DOMAIN="SKAM-intake-auth-v1:"
        private val client by lazy { OkHttpClient.Builder().readTimeout(0,TimeUnit.MILLISECONDS).pingInterval(25,TimeUnit.SECONDS).build() }
        /** Signs in with [seed]'s key for [device]/[epoch] of [account]; refuses anything but this build's own server. */
        fun connect(origin:String,account:String,device:String,epoch:Long,seed:ByteArray):IntakeLine {
            val permitted=if(BuildConfig.QA_BUILD)BuildConfig.QA_SERVER_URL else "wss://app.skammessenger.com"
            val url="wss://"+origin.removePrefix("https://")
            if(!origin.startsWith("https://") || url!=permitted)throw VaultException(VaultError.WRONG_SCOPE)
            val pk=ByteArray(32);val sk=ByteArray(64)
            if(!SodiumRuntime.instance.cryptoSignSeedKeypair(pk,sk,seed)) { sk.fill(0);throw VaultException(VaultError.UNAVAILABLE) }
            val key=java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(pk)
            val replies=ConcurrentHashMap<Int,CompletableFuture<JSONObject>>()
            val authed=CompletableFuture<JSONObject>()
            val listener=object:WebSocketListener() {
                override fun onMessage(webSocket:WebSocket,text:String) {
                    val m=runCatching { JSONObject(text) }.getOrNull() ?: return
                    if(m.optString("t")=="challenge" && !authed.isDone) {
                        val challenge=java.util.Base64.getUrlDecoder().decode(m.optString("challenge"))
                        val signed=DOMAIN.toByteArray(Charsets.UTF_8)+challenge
                        val sig=ByteArray(64)
                        val ok=SodiumRuntime.instance.cryptoSignDetached(sig,signed,signed.size.toLong(),sk)
                        sk.fill(0)
                        if(!ok) { authed.completeExceptionally(IllegalStateException("sign"));return }
                        webSocket.send(JSONObject().put("id",0).put("t","auth_intake").put("account",account).put("device",device)
                            .put("epoch",epoch).put("key",key).put("sig",java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(sig))
                            .put("clientBuild",BuildConfig.VERSION_CODE).toString())
                        return
                    }
                    val id=m.optInt("id",-1)
                    if(id==0 && !authed.isDone) { if(m.optString("t")=="authed_intake")authed.complete(m) else authed.completeExceptionally(DmV2Refusal(m.optString("error")));return }
                    replies[id]?.complete(m)
                }
                override fun onFailure(webSocket:WebSocket,t:Throwable,response:Response?) {
                    authed.completeExceptionally(t);replies.values.forEach { it.completeExceptionally(t) }
                }
                override fun onClosed(webSocket:WebSocket,code:Int,reason:String) {
                    val e=IllegalStateException("closed $code");authed.completeExceptionally(e);replies.values.forEach { it.completeExceptionally(e) }
                }
            }
            val socket=client.newWebSocket(Request.Builder().url(url).build(),listener)
            try { authed.get(15,TimeUnit.SECONDS) }
            catch(e:Throwable) { sk.fill(0);socket.cancel();throw DmV2TransportFailure("вход приёма не прошёл: "+((e as? java.util.concurrent.ExecutionException)?.cause?.message ?: e.javaClass.simpleName)) }
            return IntakeLine(socket,replies)
        }
    }
}

/** The short foreground service of one run (Android 14+: shortService, started from a high-priority push). Its notice says
 * only that messages are being received. */
class BackgroundIntakeService:Service() {
    override fun onBind(intent:Intent?):IBinder?=null
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        val notice=notice()
        val type=if(Build.VERSION.SDK_INT>=34)ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE else 0
        val ok=runCatching { ServiceCompat.startForeground(this,NOTICE_ID,notice,type) }.isSuccess
        if(!ok) { BackgroundIntake.finishRun();stopSelf();return START_NOT_STICKY }
        Thread({
            try { BackgroundIntake.runHeld(applicationContext,BackgroundIntake.nextBudget()) }
            finally { BackgroundIntake.finishRun();runCatching { ServiceCompat.stopForeground(this,ServiceCompat.STOP_FOREGROUND_REMOVE) };stopSelf() }
        },"skam-background-intake").start()
        return START_NOT_STICKY
    }
    // Android 14 calls the first, 15+ the second when the short service's time is up.
    override fun onTimeout(startId:Int) { BackgroundIntake.finishRun();stopSelf() }
    override fun onTimeout(startId:Int,fgsType:Int) { BackgroundIntake.finishRun();stopSelf() }
    private fun notice():Notification {
        val manager=getSystemService(NotificationManager::class.java)
        if(Build.VERSION.SDK_INT>=26 && manager?.getNotificationChannel(CHANNEL)==null)
            manager?.createNotificationChannel(NotificationChannel(CHANNEL,getString(R.string.background_intake_channel),NotificationManager.IMPORTANCE_MIN))
        return NotificationCompat.Builder(this,CHANNEL).setSmallIcon(R.drawable.ic_stat_skam)
            .setContentTitle(getString(R.string.background_intake_notice)).setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true).setSilent(true).build()
    }
    companion object {
        private const val CHANNEL="background_intake"
        private const val NOTICE_ID=7302
    }
}

/** QA builds only: `adb shell am broadcast -n com.skammessenger.qa/com.skammessenger.BackgroundIntakeQaReceiver` starts a
 * run as a message push would (the local QA server has no Firebase); `--el budget 20000` makes that run 20 s long. Does nothing
 * in any other build. */
class BackgroundIntakeQaReceiver:android.content.BroadcastReceiver() {
    override fun onReceive(context:Context,intent:Intent) {
        if(!BuildConfig.QA_BUILD)return
        BackgroundIntake.qaBudget(intent.getLongExtra("budget",0L))
        BackgroundIntake.kick(context)
    }
}
