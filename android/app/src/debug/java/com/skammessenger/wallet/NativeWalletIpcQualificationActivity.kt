package com.skammessenger.wallet

import android.os.*
import android.content.Intent
import androidx.activity.ComponentActivity
import com.skammessenger.history.NativeWalletLeaseBroker
import com.skammessenger.history.VaultError
import com.skammessenger.history.VaultException
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher

/** Debug-only, non-exported real :wallet host. Accepts only a native-issued opaque
 * lease and a native instrumentation reply address. No global wallet/file/key,
 * WebView, recovery, system prompt, spending or account selection. Reports only
 * ciphertext digest/length, PID/UID and fixed status. Never compiled into release. */
class NativeWalletIpcQualificationActivity:ComponentActivity() {
    private val main=Handler(Looper.getMainLooper())
    private val worker=ThreadPoolExecutor(1,1,0L,TimeUnit.MILLISECONDS,
        ArrayBlockingQueue<Runnable>(2),ThreadPoolExecutor.AbortPolicy())
    private var receiver:ResultReceiver?=null
    private var channel:NativeWalletForegroundTransport?=null
    private var host:NativeWalletForegroundLifecycle?=null
    private var began=false
    private var leaseToken:String?=null
    private val control=Messenger(object:Handler(Looper.getMainLooper()) {
        override fun handleMessage(message:Message) {
            if(message.sendingUid!=Process.myUid() || message.obj!=null ||
                message.arg1!=0 || message.arg2!=0 || message.peekData()?.isEmpty==false)return
            when(message.what) {
                CHECK -> try { worker.execute {
                    try { channel!!.check();report("checked") }
                    catch(error:Exception) { report("denied",fixed(error)) }
                } } catch(_:Exception) { report("denied",VaultError.UNAVAILABLE) }
                FINISH -> finishAndRemoveTask()
            }
        }
    })
    override fun onCreate(state:Bundle?) {
        super.onCreate(state)
        try {
            val extra=intent.extras ?: throw VaultException(VaultError.INVALID)
            if(extra.keySet()!=setOf("token","receiver"))throw VaultException(VaultError.INVALID)
            val token=extra.getString("token") ?: throw VaultException(VaultError.INVALID)
            NativeWalletLeaseBroker.validateToken(token)
            receiver=extra.getParcelable("receiver") ?: throw VaultException(VaultError.INVALID)
            leaseToken=token
            if(intent.action==DISMISS){finishAndRemoveTask();return}
            val remote=NativeWalletForegroundTransport(this,token);channel=remote
            host=NativeWalletForegroundLifecycle.isolated(this,lifecycle,remote,
                object:NativeWalletSystemPrompt {
                    override fun request(title:String,cipher:Cipher,authorized:(Cipher)->Unit,cancelled:()->Unit) {
                        throw VaultException(VaultError.UNAVAILABLE) // This fixture cannot authenticate.
                    }
                    override fun cancel() {}
                }, { throw VaultException(VaultError.UNAVAILABLE) }) // No provider or plaintext path.
        } catch(_:Exception) { finishAndRemoveTask() }
    }
    override fun onNewIntent(intent:Intent) {
        super.onNewIntent(intent)
        // Cleanup is independent of the first result/control Messenger. Exact token
        // prevents a late dismissal of one fixture from finishing another host.
        if(intent.action!=DISMISS)return
        try {
            val extra=intent.extras ?: return
            if(extra.keySet()!=setOf("token","receiver") || extra.getString("token")!=leaseToken)return
            val reply=extra.getParcelable<ResultReceiver>("receiver") ?: return
            receiver=reply;finishAndRemoveTask()
        } catch(_:Exception) { /* Unknown cleanup cannot select a different host. */ }
    }
    override fun onStart() {
        super.onStart()
        if(!began && host!=null) {
            began=true
            // Runs after real LifecycleRegistry START dispatch, not a visibility extra.
            main.post { try { worker.execute {
                var bytes:ByteArray?=null
                var digest:ByteArray?=null
                try {
                    bytes=channel!!.take()
                    digest=MessageDigest.getInstance("SHA-256").digest(bytes)
                    channel!!.check()
                    report("taken",length=bytes.size,digest=digest)
                } catch(error:Exception) {
                    report("denied",fixed(error));main.post { finishAndRemoveTask() }
                } finally { bytes?.fill(0);digest?.fill(0) }
            } } catch(_:Exception) { finishAndRemoveTask() } }
        }
    }
    private fun fixed(error:Exception):VaultError=(error as? VaultException)?.code ?: VaultError.UNAVAILABLE
    private fun report(status:String,error:VaultError?=null,length:Int=0,digest:ByteArray?=null) {
        receiver?.send(0,Bundle().apply {
            putString("status",status);putInt("pid",Process.myPid());putInt("uid",Process.myUid())
            putParcelable("control",control)
            if(error!=null)putString("error",error.name)
            if(digest!=null){putInt("length",length);putByteArray("digest",digest.copyOf())}
        })
    }
    override fun onDestroy() {
        host?.close();channel?.close();worker.shutdownNow()
        report("destroyed");receiver=null
        main.removeCallbacksAndMessages(null);super.onDestroy()
    }
    companion object {
        const val CHECK=1;const val FINISH=2
        const val DISMISS="com.skammessenger.wallet.IPC_QUALIFICATION_DISMISS"
    }
}
