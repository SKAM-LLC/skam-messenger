package com.skammessenger.history

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** The QR transfer's phone side of [DeviceLink]: sodium's X25519 and XChaCha20-Poly1305, and the server's mailbox
 * (server/device-link.js) over HTTPS. Off the main thread only. */
internal object DeviceLinkSodium:DeviceLink.Crypto {
    private val sodium by lazy { com.skammessenger.SodiumRuntime.instance }
    override fun random(n:Int):ByteArray=sodium.randomBytesBuf(n)
    override fun keypair():Pair<ByteArray,ByteArray> {
        val pk=ByteArray(32);val sk=ByteArray(32)
        demand(sodium.cryptoBoxKeypair(pk,sk),VaultError.UNAVAILABLE)
        return pk to sk
    }
    override fun shared(secret:ByteArray,public:ByteArray):ByteArray? {
        if(secret.size!=32 || public.size!=32)return null
        val out=ByteArray(32)
        // libsodium refuses a point that gives the all-zero secret.
        return if(sodium.cryptoScalarMult(out,secret,public))out else { out.fill(0);null }
    }
    override val nonceBytes=24
    override fun seal(key:ByteArray,nonce:ByteArray,plain:ByteArray,aad:ByteArray):ByteArray {
        val out=ByteArray(plain.size+16)
        demand(sodium.cryptoAeadXChaCha20Poly1305IetfEncrypt(out,null,plain,plain.size.toLong(),aad,aad.size.toLong(),null,nonce,key),VaultError.UNAVAILABLE)
        return out
    }
    override fun open(key:ByteArray,nonce:ByteArray,packed:ByteArray,aad:ByteArray):ByteArray? {
        if(packed.size<16 || nonce.size!=24)return null
        val out=ByteArray(packed.size-16)
        val ok=sodium.cryptoAeadXChaCha20Poly1305IetfDecrypt(out,null,null,packed,packed.size.toLong(),aad,aad.size.toLong(),nonce,key)
        if(!ok) { out.fill(0);return null }
        return out
    }
}

/** The mailbox at [origin] (this build's server: the account's own, or, on a phone without an account yet, the one the app
 * signs in to). A refused or failed request throws: the session's poll tries again on its next turn. */
internal class DeviceLinkHttp(private val origin:String):DeviceLink.Mailbox {
    init { require(origin.startsWith("https://")) }
    override fun get(sid:String,slot:String):String? {
        require(DeviceLink.validSid(sid) && SLOT.matches(slot))
        val c=open("$origin/device-link/v1?sid=$sid&slot=$slot")
        try {
            return when(c.responseCode) {
                200 -> JSONObject(c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }).getString("data").takeIf(DeviceLink::validData)
                    ?: throw IOException("mailbox")
                404 -> null
                else -> throw IOException("mailbox "+c.responseCode)
            }
        } finally { c.disconnect() }
    }
    override fun put(sid:String,slot:String,data:String):Boolean {
        require(DeviceLink.validSid(sid) && SLOT.matches(slot) && DeviceLink.validData(data))
        val c=open("$origin/device-link/v1")
        try {
            c.requestMethod="POST";c.doOutput=true;c.setRequestProperty("Content-Type","application/json")
            val body=JSONObject().put("sid",sid).put("slot",slot).put("data",data).toString().toByteArray(Charsets.UTF_8)
            c.setFixedLengthStreamingMode(body.size)
            c.outputStream.use { it.write(body) }
            return when(c.responseCode) { 200 -> true;409 -> false;else -> throw IOException("mailbox "+c.responseCode) }
        } finally { c.disconnect() }
    }
    private fun open(url:String)=(URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout=8_000;readTimeout=8_000;useCaches=false;instanceFollowRedirects=false
    }
    companion object {
        private val SLOT=Regex("^(hello|seal|hist|end|proof[1-3]|answer[1-3])$")
        /** This build's server for a phone with no account yet (the QA app's own on this PC). */
        fun buildOrigin():String=
            if(com.skammessenger.BuildConfig.QA_BUILD)"https://"+com.skammessenger.BuildConfig.QA_SERVER_URL.removePrefix("wss://").removePrefix("ws://")
            else "https://app.skammessenger.com"
    }
}
