package com.skammessenger.link

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Test builds only (src/debug): drives NearbyLink from the PC, for two phones side by side, and logs under SKAMLINK
 * (adb logcat -s SKAMLINK). Actions skam.link.START / RAW / SEND (extra «text») / STATUS / KEYS / AWAKE / STOP, sent with
 * adb shell am broadcast -n <package>/com.skammessenger.link.LinkProbeReceiver -a <action>.
 * No account and no chat message: the bytes are the test's own.
 */
class LinkProbeReceiver:BroadcastReceiver() {
    companion object { private var lock:android.os.PowerManager.WakeLock?=null }
    /** The screen stays on while a link test runs (half an hour at most), the phone's own settings untouched. */
    @Suppress("DEPRECATION")
    private fun awake(context:Context,on:Boolean) {
        lock?.let { if(it.isHeld)it.release() };lock=null
        if(on)lock=(context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
            .newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP,"skam:linktest")
            .apply { acquire(30*60_000L) }
    }
    override fun onReceive(context:Context,intent:Intent) {
        val app=context.applicationContext
        when(intent.action) {
            // The open account's link (LinkSession: HELLO / PROOF, the contact named in the log); RAW: bytes only.
            "skam.link.START" -> { awake(app,true);LinkSession.start(app) }
            "skam.link.RAW" -> NearbyLink.start(app,object:NearbyLink.Listener {
                override fun received(endpoint:String,bytes:ByteArray) {
                    android.util.Log.i("SKAMLINK","received from $endpoint: ${bytes.size} bytes: ${String(bytes,Charsets.UTF_8).take(80)}")
                }
            })
            "skam.link.SEND" -> {
                val text=intent.getStringExtra("text") ?: "ping ${System.currentTimeMillis()}"
                android.util.Log.i("SKAMLINK","sent to ${NearbyLink.send(app,text.toByteArray(Charsets.UTF_8))}")
            }
            "skam.link.STATUS" -> android.util.Log.i("SKAMLINK","running=${NearbyLink.running} peers=${NearbyLink.peers()} known=${LinkSession.known().mapValues { it.value.first.take(8) }}")
            "skam.link.STOP" -> { LinkSession.stop(app);NearbyLink.stop(app);awake(app,false) }
            // Only the screen held on (the link starts by itself now): a test phone must not go dark and lock.
            "skam.link.AWAKE" -> awake(app,true)
            // The text lanes (incoming, outgoing, delivery...) as they are now: why a message does not come.
            "skam.link.WORKERS" -> { val s=LinkHost.source
                if(s==null)android.util.Log.i("SKAMLINK","workers: no account open") else s.run(Runnable {
                    val text=runCatching { s.workers() }.getOrElse { "failed: "+it.javaClass.simpleName }
                    text.chunked(900).forEach { android.util.Log.i("SKAMLINK","workers: $it") } }) }
            // The pair keys this phone holds: a short fingerprint each (SHA-256 of the key, 4 bytes), never the key itself.
            "skam.link.KEYS" -> { val s=LinkHost.source
                if(s==null)android.util.Log.i("SKAMLINK","keys: no account open") else s.run(Runnable { val keys=s.keys(s.peers())
                    try { android.util.Log.i("SKAMLINK","keys: ${keys.size} "+keys.entries.joinToString { (k,v) -> "${k.first.take(8)}/${k.second.take(6)}="+
                        java.security.MessageDigest.getInstance("SHA-256").digest(v).copyOf(4).joinToString("") { "%02x".format(it) } }) }
                    finally { keys.values.forEach { it.fill(0) } } }) }
        }
    }
}
