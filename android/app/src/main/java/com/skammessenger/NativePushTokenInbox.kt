package com.skammessenger

import android.content.Context
import android.os.Looper
import android.util.AtomicFile
import com.skammessenger.ratchet.NativePushRouteWire
import com.skammessenger.ratchet.DmV2TransportFailure
import java.io.File
import java.nio.ByteBuffer
import java.security.SecureRandom

/** Latest installation-wide FCM address, NOT an account/slot/key/registration receipt.
 * Same private main process as CallMessagingService. Fixed-size noBackup AtomicFile,
 * native file API is not exposed to JavaScript/logs. The service still preserves its legacy
 * registration event until qualified cutover. No Keystore/account/network on this callback.
 * SDK can supply it again; file persistence does not prove server registration/delivery. */
internal object NativePushTokenInbox {
    enum class Saved { STORED, UNCHANGED, INVALID, UNAVAILABLE }
    const val BYTES=8192
    private const val MAGIC=0x53505432
    private val monitor=Any()
    private var callbackEpoch=0L
    private var acquiring=false
    private val completionExecutor=java.util.concurrent.Executors.newSingleThreadExecutor { action ->
        Thread(action,"skam-push-token").apply { isDaemon=true }
    }
    private class InvalidSnapshot:IllegalStateException("Push token state unavailable")
    private fun format(ok:Boolean) { if(!ok)throw InvalidSnapshot() }
    private fun file(c:Context)=AtomicFile(File(c.noBackupFilesDir,"native-push-token-v2/latest.bin"))
    private fun offMain()=check(Looper.myLooper()!=Looper.getMainLooper()) { "Push token work must run off UI" }
    private fun valid(token:String):Boolean=try { NativePushRouteWire.validateToken(token);true }
        catch(_:DmV2TransportFailure) { false }
    private fun read(f:AtomicFile):String? {
        if(!f.baseFile.exists()&&!File(f.baseFile.path+".bak").exists())return null
        val raw=f.openRead().use { it.readBytesBounded() }
        try {
            format(raw.size==BYTES)
            val b=ByteBuffer.wrap(raw)
            format(b.int==MAGIC && b.int==1)
            val size=b.int
            format(size in 1..4096)
            val bytes=ByteArray(size);b.get(bytes)
            val token=try {
                format(bytes.all { (it.toInt() and 255) in 33..126 })
                String(bytes,Charsets.US_ASCII)
            } finally { bytes.fill(0) }
            format(valid(token))
            return token
        } finally { raw.fill(0) }
    }
    private fun java.io.InputStream.readBytesBounded():ByteArray {
        val raw=ByteArray(BYTES+1)
        try {
            var count=0
            while(count<raw.size) { val n=read(raw,count,raw.size-count);if(n<0)break;count+=n }
            return raw.copyOf(count)
        } finally { raw.fill(0) }
    }
    /** Missing is distinct from corrupt/unreadable. Reading never resets a bad snapshot.
     * A trusted new SDK callback may repair this advisory file, never the slot registration. */
    fun latest(context:Context):String? {
        offMain()
        // With the phone's own channel on, the route names the channel (KeepAliveService), not Firebase.
        if(KeepAlive.enabled(context))return KeepAlive.token(context)
        return synchronized(monitor) { read(file(context)) }
    }
    /** Capture SDK's already existing token too: upgrades need not receive onNewToken.
     * This is installation-level SDK work, not slot opening or messenger registration. */
    @JvmStatic fun captureCurrent(context:Context) {
        val app=context.applicationContext
        requestCurrent(app) { done ->
            com.google.firebase.messaging.FirebaseMessaging.getInstance().token.addOnCompleteListener(completionExecutor) { task ->
                done(if(task.isSuccessful)task.result else null)
            }
        }
    }
    /** Native source injection for isolated tests. An old in-flight initial read cannot win over
     * any newer onNewToken/record event, and concurrent initial reads coalesce. No raw failures. */
    internal fun requestCurrent(context:Context,start:((String?)->Unit)->Unit) {
        val ticket=synchronized(monitor) {
            if(acquiring)return
            acquiring=true;callbackEpoch
        }
        val completed=java.util.concurrent.atomic.AtomicBoolean(false)
        val done:(String?)->Unit={ token ->
            if(completed.compareAndSet(false,true)) {
                // Decided and written under the monitor (a newer callback always wins); the signal goes after it.
                val saved=synchronized(monitor) {
                    acquiring=false
                    if(callbackEpoch==ticket && token!=null && valid(token)) { offMain();store(context,token) } else null
                }
                if(saved==Saved.STORED)NativePushSignals.changed(NativePushSignals.Kind.TOKEN)
            }
        }
        try { start(done) } catch(_:Exception) { done(null) }
    }
    @JvmStatic fun record(context:Context,token:String):Saved {
        if(!valid(token))return Saved.INVALID // No file/directory touched for malformed callback.
        offMain()
        // A new token: the open account's push lane registers it (outside the monitor).
        return store(context,token).also { if(it==Saved.STORED)NativePushSignals.changed(NativePushSignals.Kind.TOKEN) }
    }
    private fun store(context:Context,token:String):Saved {
        return synchronized(monitor) {
            check(callbackEpoch<Long.MAX_VALUE);callbackEpoch++ // Even duplicates invalidate an older initial SDK read.
            try {
                val target=file(context)
                val previous=try { read(target) } catch(_:InvalidSnapshot) { null }
                if(previous==token)return@synchronized Saved.UNCHANGED
                check(target.baseFile.parentFile!!.let { it.isDirectory || it.mkdirs() })
                val raw=ByteArray(BYTES).also { SecureRandom().nextBytes(it) }
                val bytes=token.toByteArray(Charsets.US_ASCII)
                try {
                    ByteBuffer.wrap(raw).putInt(MAGIC).putInt(1).putInt(bytes.size).put(bytes)
                    val stream=target.startWrite()
                    try { stream.write(raw);target.finishWrite(stream) }
                    catch(e:Exception) { target.failWrite(stream);throw e }
                    check(read(target)==token) { "Push token state unavailable" }
                } finally { raw.fill(0);bytes.fill(0) }
                Saved.STORED
            } catch(_:Exception) { Saved.UNAVAILABLE }
        }
    }
}
