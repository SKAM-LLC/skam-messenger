package com.skammessenger.chats

import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Groups v2 invite links: the format shared with server/group-link-format.js. A link is
 * `<server>/g/#<T>` with a 32-byte secret T; its id and the seed of its Ed25519 join key are HMAC-SHA256 of T, so the server
 * never sees T, and a request to join is signed with the join key - the owner's phone checks it from its own copy of T.
 * Pure (JVM-tested against the server's vectors); the signing itself is GroupLinkKeys (sodium). */
internal object GroupLinkFormat {
    private val TOKEN=Regex("^[A-Za-z0-9_-]{43}$")
    private val SAFE=Regex("^[A-Za-z0-9_-]+$")
    private val ORIGIN=Regex("^https://[a-z0-9.-]{1,253}(?::[0-9]{1,5})?$")
    private val ISO=Regex("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z$")
    const val REQUEST_DOMAIN="SKAM-group-join-request-v2:"

    fun url(server:String,token:String):String { require(ORIGIN.matches(server) && decode(token)!=null);return "$server/g/#$token" }
    /** The first link to [server]'s groups in [text] - where it stands and its secret - or null. Only this server's links:
     * one naming another server is no link of this account. */
    fun find(text:String,server:String):Pair<IntRange,String>? {
        if(!ORIGIN.matches(server))return null
        val m=Regex(Regex.escape(server)+"/g/?#([A-Za-z0-9_-]{43})(?![A-Za-z0-9_-])").find(text) ?: return null
        val token=m.groupValues[1]
        return if(decode(token)==null)null else m.range to token
    }
    fun token(text:String,server:String)=find(text.trim(),server)?.second
    /** The 32 bytes of a canonical secret, or null. */
    fun decode(token:String):ByteArray? {
        if(!TOKEN.matches(token))return null
        val bytes=runCatching { Base64.getUrlDecoder().decode(token) }.getOrNull() ?: return null
        return if(bytes.size==32 && b64(bytes)==token)bytes else null
    }
    fun b64(bytes:ByteArray):String=Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    private fun hmac(token:String,label:String):ByteArray {
        val key=decode(token) ?: throw IllegalArgumentException("link secret")
        try { return Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key,"HmacSHA256")) }.doFinal(label.toByteArray(Charsets.UTF_8)) }
        finally { key.fill(0) }
    }
    fun linkId(token:String):String=hmac(token,"SKAM-group-link-id-v2").copyOfRange(0,16).let { b64(it) }
    /** The join key's seed (32 bytes; the caller wipes it). */
    fun seed(token:String):ByteArray=hmac(token,"SKAM-group-link-join-v2")
    /** The signed bytes of a request: fixed key order, every value from a strict alphabet (nothing to escape). */
    fun requestBytes(server:String,linkId:String,account:String,requestId:String,issued:String):ByteArray {
        require(ORIGIN.matches(server) && SAFE.matches(linkId) && linkId.length==22 && SAFE.matches(account) && account.length==43 &&
            SAFE.matches(requestId) && requestId.length==22 && ISO.matches(issued))
        return (REQUEST_DOMAIN+"{\"v\":2,\"server\":\"$server\",\"linkId\":\"$linkId\",\"account\":\"$account\",\"requestId\":\"$requestId\",\"issued\":\"$issued\"}")
            .toByteArray(Charsets.UTF_8)
    }
    /** Phase 2: an administrator's approval of one request, signed by its DEVICE key under [APPROVAL_DOMAIN]
     * (server/group-link-format.js approvalBytes): fixed key order, strict values. */
    const val APPROVAL_DOMAIN="SKAM-group-join-approval-v2:"
    fun approvalBytes(server:String,group:Long,account:String,requestId:String,admin:String,device:String,epoch:Long,issued:String):ByteArray {
        require(ORIGIN.matches(server) && group in 1..9007199254740991L && SAFE.matches(account) && account.length==43 && SAFE.matches(requestId) && requestId.length==22 &&
            SAFE.matches(admin) && admin.length==43 && SAFE.matches(device) && device.length==22 && epoch in 1..1_000_000_000L && ISO.matches(issued))
        return ("{\"v\":2,\"server\":\"$server\",\"group\":$group,\"account\":\"$account\",\"requestId\":\"$requestId\",\"admin\":{\"account\":\"$admin\",\"device\":\"$device\",\"epoch\":$epoch},\"issued\":\"$issued\"}")
            .toByteArray(Charsets.UTF_8)
    }
    /** The fields of an approval's exact text, or null when the text is not the canonical form of its own fields. */
    data class Approval(val server:String,val group:Long,val account:String,val requestId:String,val admin:String,val device:String,val epoch:Long,val issued:String)
    fun parseApproval(text:String):Approval? = runCatching {
        val o=org.json.JSONObject(text);val a=o.getJSONObject("admin")
        val f=Approval(o.getString("server"),o.getLong("group"),o.getString("account"),o.getString("requestId"),a.getString("account"),a.getString("device"),a.getLong("epoch"),o.getString("issued"))
        if(String(approvalBytes(f.server,f.group,f.account,f.requestId,f.admin,f.device,f.epoch,f.issued),Charsets.UTF_8)==text)f else null
    }.getOrNull()
    /** A time as the request carries it: UTC, whole seconds. */
    fun iso(ms:Long):String=java.time.Instant.ofEpochSecond(ms/1000).toString()
}
