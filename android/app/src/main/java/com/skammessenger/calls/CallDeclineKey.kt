package com.skammessenger.calls

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * «Отклонить» from a locked phone. The vault opens only with the code, so a
 * locked phone has no key to sign the end-to-end "reject" and the caller heard ringing until its own timeout. This is one more
 * key, in Android Keystore: P-256, made in the phone's chip (StrongBox where there is one) and never leaving it, usable without
 * the code. The server (server/call-decline.js) accepts it for ONE thing: declining a call that is ringing for an account that
 * registered it from this phone while unlocked ([register]). It cannot send, read or sign in. Nothing secret is kept by the app.
 */
internal object CallDeclineKey {
    private const val ALIAS="skam-call-decline-v1"
    private const val DOMAIN="SKAM-call-decline-v1"
    private val REF=Regex("[0-9a-f]{64}")
    private val registered=java.util.Collections.synchronizedSet(HashSet<String>())

    private fun b64(bytes:ByteArray)=android.util.Base64.encodeToString(bytes,
        android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
    @Synchronized private fun entry():KeyStore.PrivateKeyEntry {
        val store=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getEntry(ALIAS,null) as? KeyStore.PrivateKeyEntry)?.let { return it }
        fun make(strongBox:Boolean) {
            val spec=KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1")).setDigests(KeyProperties.DIGEST_SHA256)
            if(strongBox && Build.VERSION.SDK_INT>=28)spec.setIsStrongBoxBacked(true)
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC,"AndroidKeyStore").apply { initialize(spec.build()) }.generateKeyPair()
        }
        try { make(true) } catch(_:Exception) { runCatching { store.deleteEntry(ALIAS) };make(false) }
        return store.getEntry(ALIAS,null) as KeyStore.PrivateKeyEntry
    }
    /** The public key (X.509 SubjectPublicKeyInfo DER, base64url); the key is made on first use. */
    fun publicKey():String=b64(entry().certificate.publicKey.encoded)
    private fun sign(input:ByteArray):String=Signature.getInstance("SHA256withECDSA").run { initSign(entry().privateKey);update(input);b64(sign()) }

    /** Tells [account]'s server this phone's key (once per process and account), over its signed-in connection [request]
     * (set_call_decline_key). A server without it, or no connection: nothing, tried again on the next sign-in. Off the UI thread. */
    fun register(account:String,request:(JSONObject)->JSONObject) {
        if(account in registered)return
        try {
            request(JSONObject().put("t","set_call_decline_key").put("key",publicKey()))
            registered.add(account)
        } catch(_:Throwable) { }
    }

    /** [decline] on a thread of its own, against this build's server; [done] after it (a receiver's goAsync finish). */
    @JvmStatic fun declineInBackground(ref:String,done:Runnable?) {
        Thread({ try { decline(com.skammessenger.history.DeviceLinkHttp.buildOrigin(),ref) } finally { done?.run() } },"skam-call-decline")
            .apply { isDaemon=true }.start()
    }
    /** Declines the call the server named [ref] (its call wake), signed by this phone's key: true when the server took it (the
     * caller is told at once); false when it rang no more, the key is not registered for the called account, or no network.
     * Off the UI thread; at most ~8 s. */
    fun decline(origin:String,ref:String):Boolean {
        if(!REF.matches(ref))return false
        return try {
            val at=System.currentTimeMillis()
            val body=JSONObject().put("ref",ref).put("key",publicKey()).put("at",at)
                .put("sig",sign("$DOMAIN\n$origin\n$ref\n$at".toByteArray(Charsets.UTF_8))).toString().toByteArray(Charsets.UTF_8)
            val c=(URL("$origin/call-decline/v1").openConnection() as HttpURLConnection).apply {
                connectTimeout=4_000;readTimeout=4_000;useCaches=false;instanceFollowRedirects=false
                requestMethod="POST";doOutput=true;setRequestProperty("Content-Type","application/json; charset=utf-8")
                setFixedLengthStreamingMode(body.size)
            }
            try { c.outputStream.use { it.write(body) };c.responseCode==200 } finally { c.disconnect() }
        } catch(_:Throwable) { false }
    }
}
