package com.skammessenger.ratchet

import org.json.JSONObject
import com.skammessenger.SodiumRuntime

/** A device's published preview key as the server gives it out: the statement text and the device's signature over it. */
internal class RawPreviewKey(val device:String,val epoch:Long,val statement:String,val sig:String)
/** The cap of a group message's previews (the server's): its first devices get one, the others the names-only notice. */
internal const val GROUP_PREVIEWS_MAX=48
/** This device's own preview key on the server (server/push-preview-v2.js). */
internal interface PushPreviewTransport {
    fun setPreviewKey(device:String,epoch:Long,statement:String,sig:String)
    fun deletePreviewKey(device:String,epoch:Long)
}

/**
 * A closed app's notice says who wrote and what, and neither the server nor
 * Google reads it. The phone that holds its account's notifications publishes a preview key - an X25519 public key in a
 * [keyStatement] signed by its own device key. A sender checks that signature against the device certificate it pinned
 * itself and writes a [Preview] of the new message (its kind and at most [MAX_TEXT] characters of its text, or that a message
 * was changed or removed). The preview is authenticated, not signed (review 2026-10-25: nothing the phone could show others
 * as proof of what was said, as with the messages themselves): crypto_box from the sender device's key (its Ed25519 signing
 * key as X25519) to the preview key; with the sender's certificate it is then sealed to the same key (crypto_box_seal), so
 * Google sees neither who wrote nor what. The phone opens it with the key kept outside the vault ([open]) and shows it only
 * when every check holds: the certificate signed by the sender's account, the box by that device, for this phone's route,
 * fresh, and from the sender the server's own hint names.
 * The trade-off (review 2026-10-25): the box is authenticated both ways, so whoever took this phone's preview secret (kept
 * outside the vault, Keystore-wrapped, readable while the app is locked) and also controlled its wakes could make previews
 * "from" a contact; a signature would have stopped that and given the phone a proof of what was said instead. A preview is
 * a notice line only - the message itself always comes and is checked through its own channel.
 */
internal object PushPreviewWire {
    const val KEY_DOMAIN="SKAM-push-preview-key-v1:"
    const val MAX_TEXT=PushPreviewRules.MAX_TEXT
    /** The sealed preview's base64url length the server takes (PREVIEW_MAX). */
    const val MAX_SEALED=2400
    val KINDS=PushPreviewRules.KINDS
    private val KEY=Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
    private val ID=Regex("[A-Za-z0-9_-]{21}[AQgw]")
    private val SIG=Regex("[A-Za-z0-9_-]{86}")
    private val NONCE=Regex("[A-Za-z0-9_-]{32}")
    private val SEALED=Regex("[A-Za-z0-9_-]{80,2400}")
    private val LOGICAL=Regex("[A-Za-z0-9_.:-]{1,128}")
    /** A wake lives a day; the sender's clock may run a little ahead. */
    private const val FRESH_MS=86_400_000L+10*60_000L
    private val sodium by lazy { SodiumRuntime.instance }

    fun line(text:String?,max:Int=MAX_TEXT):String? = PushPreviewRules.line(text,max)
    fun of(body:DmChatBody,revision:Long):Pair<String,String?>? = PushPreviewRules.of(body,revision)
    fun quiet(body:DmChatBody,revision:Long):Boolean = PushPreviewRules.quiet(body,revision)

    /** Review 2026-10-25: no time in it (a statement published again says nothing of when the account was open). */
    fun keyStatement(server:String,account:String,device:String,epoch:Long,key:String):String =
        JSONObject().put("v",1).put("server",server).put("account",account).put("device",device).put("epoch",epoch)
            .put("key",key).toString()
    class KeyStatement(val server:String,val account:String,val device:String,val epoch:Long,val key:String)
    private fun exact(o:JSONObject,keys:Set<String>,optional:Set<String> = emptySet()):Boolean {
        val present=o.keys().asSequence().toSet();return present.containsAll(keys) && present.all { it in keys || it in optional }
    }
    private fun JSONObject.long(name:String):Long? = (opt(name) as? Number)?.takeIf { it is Int || it is Long }?.toLong()
    private fun JSONObject.str(name:String,re:Regex?=null):String? = (opt(name) as? String)?.takeIf { re==null || re.matches(it) }
    fun parseKeyStatement(text:String):KeyStatement? {
        try {
            if(text.length>600)return null
            val o=JSONObject(text)
            if(!exact(o,setOf("v","server","account","device","epoch","key")) || o.long("v")!=1L)return null
            val server=o.str("server") ?: return null;val account=o.str("account",KEY) ?: return null
            val device=o.str("device",ID) ?: return null;val epoch=o.long("epoch")?.takeIf { it in 1..1_000_000_000L } ?: return null
            val key=o.str("key",KEY) ?: return null
            return KeyStatement(server,account,device,epoch,key)
        } catch(_:Exception) { return null }
    }
    /** [raw] for the device the sender verified ([signingKey] from its pinned certificate): its key, or null. */
    fun verifiedKey(raw:RawPreviewKey,server:String,account:String,device:String,epoch:Long,signingKey:String):ByteArray? {
        if(raw.device!=device || raw.epoch!=epoch || !SIG.matches(raw.sig))return null
        val s=parseKeyStatement(raw.statement) ?: return null
        if(s.server!=server || s.account!=account || s.device!=device || s.epoch!=epoch)return null
        if(!DeviceIdentity.verify(KEY_DOMAIN,raw.statement.toByteArray(Charsets.UTF_8),raw.sig,signingKey))return null
        return DeviceIdentity.decodeKey(s.key).takeIf { it.size==32 }
    }

    /** [rev]: the message's revision (0 new; each edit and the deletion its own, so a second edit is not the first). [group]: the
     * v2 group it was written in (null: a direct chat). */
    class Preview(val server:String,val from:String,val fromDevice:String,val fromEpoch:Long,val to:String,val toDevice:String,
                  val toEpoch:Long,val id:String,val rev:Long,val at:Long,val kind:String,val text:String?,val group:Long?=null)
    fun previewStatement(p:Preview):String = JSONObject().put("v",1).put("server",p.server).put("from",p.from)
        .put("fromDevice",p.fromDevice).put("fromEpoch",p.fromEpoch).put("to",p.to).put("toDevice",p.toDevice).put("toEpoch",p.toEpoch)
        .put("id",p.id).put("rev",p.rev).put("at",p.at).put("kind",p.kind).apply { p.text?.let { put("text",it) };p.group?.let { put("group",it) } }.toString()
    private fun parsePreview(text:String):Preview? {
        try {
            val o=JSONObject(text)
            if(!exact(o,setOf("v","server","from","fromDevice","fromEpoch","to","toDevice","toEpoch","id","rev","at","kind"),setOf("text","group")) || o.long("v")!=1L)return null
            val p=Preview(o.str("server") ?: return null,o.str("from",KEY) ?: return null,o.str("fromDevice",ID) ?: return null,
                o.long("fromEpoch") ?: return null,o.str("to",KEY) ?: return null,o.str("toDevice",ID) ?: return null,
                o.long("toEpoch") ?: return null,o.str("id",LOGICAL) ?: return null,o.long("rev")?.takeIf { it>=0 } ?: return null,o.long("at") ?: return null,
                o.str("kind") ?: return null,if(o.has("text"))(o.str("text") ?: return null) else null,
                if(o.has("group"))(o.long("group")?.takeIf { it>=1 } ?: return null) else null)
            return p.takeIf { it.kind in KINDS && (it.text==null || line(it.text)!=null) }
        } catch(_:Exception) { return null }
    }

    /** The sealed sizes: a preview is padded to the first that holds it, so a wake's size says little of the text's length. */
    private val BUCKETS=listOf(1200,1700)
    /** The sealed preview for one device: the statement boxed from the sender device's key ([signingSecret], its Ed25519
     * secret, used here as X25519) to [key], with the sender's certificate, padded ([BUCKETS]) and sealed to [key];
     * base64url. A text too long for one wake is cut until it fits; null when it never does. */
    fun seal(p:Preview,cert:String,certSig:String,signingSecret:ByteArray,key:ByteArray):String? {
        require(key.size==32)
        val mine=ByteArray(32)
        try {
            if(!sodium.convertSecretKeyEd25519ToCurve25519(mine,signingSecret))return null
            var text=p.text
            repeat(3) {
                val statement=previewStatement(Preview(p.server,p.from,p.fromDevice,p.fromEpoch,p.to,p.toDevice,p.toEpoch,p.id,p.rev,p.at,p.kind,text,p.group))
                    .toByteArray(Charsets.UTF_8)
                val nonce=ByteArray(24).also { java.security.SecureRandom().nextBytes(it) }
                val boxed=ByteArray(statement.size+16)
                if(!sodium.cryptoBoxEasy(boxed,statement,statement.size.toLong(),nonce,key,mine))return null
                val body=JSONObject().put("v",1).put("cert",cert).put("certSig",certSig).put("n",DmV2Wire.base64Url(nonce))
                    .put("b",DmV2Wire.base64Url(boxed))
                // ,"pad":"…" adds 9 bytes and the pad itself (ASCII, never escaped).
                val size=body.toString().toByteArray(Charsets.UTF_8).size
                val bucket=BUCKETS.firstOrNull { it>=size+9 }
                if(bucket!=null) {
                    body.put("pad","0".repeat(bucket-size-9))
                    val plain=body.toString().toByteArray(Charsets.UTF_8)
                    try {
                        val sealed=ByteArray(plain.size+48)
                        if(!sodium.cryptoBoxSeal(sealed,plain,plain.size.toLong(),key))return null
                        return DmV2Wire.base64Url(sealed).takeIf { it.length<=MAX_SEALED }
                    } finally { plain.fill(0) }
                }
                text=text?.let { t -> line(t,t.codePointCount(0,t.length)/2) }
            }
            return null
        } finally { mine.fill(0) }
    }
    /** [sealed] opened with this phone's preview key pair and checked against everything the phone knows: its route
     * ([server], [account], [device], [epoch]) and the sender and group the server's hint names ([from], [group]); null on
     * anything else. */
    fun open(sealed:String,pub:ByteArray,secret:ByteArray,server:String,account:String,device:String,epoch:Long,from:String,
             group:Long?,now:Long):Preview? {
        if(!SEALED.matches(sealed) || pub.size!=32 || secret.size!=32)return null
        val packed=try { DeviceIdentity.decodeKey(sealed) } catch(_:Exception) { return null }
        if(packed.size<=48)return null
        val plain=ByteArray(packed.size-48)
        try {
            if(!sodium.cryptoBoxSealOpen(plain,packed,packed.size.toLong(),pub,secret))return null
            val o=JSONObject(String(plain,Charsets.UTF_8))
            if(!exact(o,setOf("v","cert","certSig","n","b"),setOf("pad")) || o.long("v")!=1L)return null
            val certText=o.str("cert") ?: return null;val certSig=o.str("certSig",SIG) ?: return null
            val nonce=DeviceIdentity.decodeKey(o.str("n",NONCE) ?: return null).takeIf { it.size==24 } ?: return null
            val boxed=DeviceIdentity.decodeKey(o.str("b") ?: return null).takeIf { it.size in 17..2048 } ?: return null
            val certBytes=certText.toByteArray(Charsets.UTF_8)
            val cert=DeviceIdentity.parseCertificate(certBytes)
            // The certificate is the sender account's own (its key is the account id), for this server, valid now.
            if(cert.account!=from || cert.server!=server || !DeviceIdentity.verify(DmV2Wire.DEVICE_DOMAIN,certBytes,certSig,cert.account))return null
            if(cert.expires.toEpochMilli()<now-5*60_000L || cert.issued.toEpochMilli()>now+5*60_000L)return null
            val theirs=ByteArray(32)
            if(!sodium.convertPublicKeyEd25519ToCurve25519(theirs,DeviceIdentity.decodeKey(cert.signingKey)))return null
            val statement=ByteArray(boxed.size-16)
            try {
                if(!sodium.cryptoBoxOpenEasy(statement,boxed,boxed.size.toLong(),nonce,theirs,secret))return null
                val p=parsePreview(String(statement,Charsets.UTF_8)) ?: return null
                if(p.server!=server || p.from!=from || p.fromDevice!=cert.device || p.fromEpoch!=cert.epoch ||
                    p.to!=account || p.toDevice!=device || p.toEpoch!=epoch || p.group!=group)return null
                if(p.at<now-FRESH_MS || p.at>now+10*60_000L)return null
                return p
            } finally { statement.fill(0) }
        } catch(_:Exception) { return null } finally { plain.fill(0);packed.fill(0) }
    }
}

/** The previews' pure rules, without the crypto (JVM tests): a notice line's text, what a message shows, what wakes nobody. */
internal object PushPreviewRules {
    const val MAX_TEXT=160
    /** A new message's kinds, then a reaction, a missed call, a message changed or removed (by its id), and a group's step
     * no person waits for ("quiet": a moderator's removal, a cleared history, a pot's step - the phone shows nothing). */
    val KINDS=setOf("text","photo","album","gif","voice","file","gift","reaction","call","edit","delete","quiet")
    private val CONTROL=Regex("[\\u0000-\\u001f\\u007f-\\u009f\\u2028\\u2029]+")
    /** A message's text as a notice line: control characters (and line breaks) become one space, at most [max] characters
     * (code points; a surrogate pair is never cut), trimmed; null when nothing is left. */
    fun line(text:String?,max:Int=MAX_TEXT):String? {
        val flat=CONTROL.replace(text ?: return null," ").trim()
        if(flat.isEmpty())return null
        if(flat.codePointCount(0,flat.length)<=max)return flat
        return flat.substring(0,flat.offsetByCodePoints(0,max)).trimEnd()+"…"
    }
    /** What a message shows in the notice: its kind and its text (a caption, an emoji); null for what is not shown (a read
     * mark, a call both sides saw, a pot step). [revision] above 0: an edit (its new text) or a deletion. */
    fun of(body:DmChatBody,revision:Long):Pair<String,String?>? = if(revision>0L) when(body) {
        is DmChatBody.Text -> "edit" to line(body.text)
        is DmChatBody.Media -> "edit" to line(body.caption)
        DmChatBody.Deleted -> "delete" to null
        else -> null
    } else when(body) {
        is DmChatBody.Text -> line(body.text)?.let { "text" to it }
        is DmChatBody.Media -> body.media.kind.takeIf { it in KINDS }?.let { it to line(body.caption) }
        is DmChatBody.Gift -> "gift" to null
        is DmChatBody.Reaction -> line(body.emoji,8)?.let { "reaction" to it }
        is DmChatBody.Call -> if(body.outcome=="missed" || body.outcome=="cancelled")"call" to null else null
        // A group's control steps (a direct chat sends them quiet or never has them).
        is DmChatBody.Remove, is DmChatBody.Clear, is DmChatBody.Pot, is DmChatBody.Pin, is DmChatBody.Ttl -> "quiet" to null
        else -> null
    }
    /** A message no person waits for wakes nobody's closed app (the server's quiet send): a read mark, a call both sides saw. */
    fun quiet(body:DmChatBody,revision:Long):Boolean = revision==0L && (body is DmChatBody.Read || body is DmChatBody.Pin || body is DmChatBody.Ttl ||
        (body is DmChatBody.Call && (body.outcome=="answered" || body.outcome=="declined")))
}
