package com.skammessenger.ratchet

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** Inner text format 1 carried inside a crypto-v2 envelope. Shape/canonicality are not authentication.
 * Signature + AEAD must succeed before routing or storing the parsed content. No keys or storage here.
 */
internal class DmChatContentException(val code:String):RuntimeException(code)
internal data class DmChatText(val server:String,val from:String,val to:String,val logicalId:String,
                               val revision:Long,val createdAt:Long,val text:String)
internal data class DmChatRoute(val chat:String,val author:String,val logicalId:String,val revision:Long,
                              val createdAt:Long,val outgoing:Boolean)
/** Inner content format 2 (2026-10-06): a reply names a message of this chat with a short quote; a forward names
 * the original author; revision 0 is a new message, a later text revision an edit and a `deleted` revision the
 * author's tombstone; a reaction (revision 0, empty emoji removes) is its own event, the latest per (from, target)
 * winning; a media message (revision 0) carries the descriptor of a file encrypted and uploaded as in v1, an
 * optional caption and forward. Format 1 messages read as [DmChatMessage.format] 1 text. */
internal data class DmChatReply(val author:String,val logicalId:String,val quote:String)
internal data class DmChatTarget(val author:String,val logicalId:String)
/** One encrypted file as in v1 (server id, file key, size, type), with integer-only extras. */
internal data class DmChatMediaItem(val id:String,val key:String,val bytes:Long,val mime:String,val name:String?=null,
                                    val width:Int?=null,val height:Int?=null,val durationMs:Long?=null,val waveform:List<Int>?=null,
                                    /** A photo's or GIF's blurred preview: base64url of a tiny JPEG. */
                                    val thumb:String?=null)
/** photo/gif/voice/file: exactly one item; album: 2..10 JPEG photos. */
internal data class DmChatMedia(val kind:String,val items:List<DmChatMediaItem>)
internal sealed class DmChatBody {
    /** [mentions]: group text only, the accounts tagged with @ (1..[DmChatContent.MAX_MENTIONS], never the author). */
    data class Text(val text:String,val reply:DmChatReply?=null,val forward:String?=null,val mentions:List<String>?=null):DmChatBody()
    object Deleted:DmChatBody() { override fun toString()="Deleted" }
    data class Reaction(val target:DmChatTarget,val emoji:String):DmChatBody()
    /** [target] pinned on top of the chat for both sides, or ([pinned] false) taken
     * off it. The latest pin of a chat wins; in a group only its owner's and administrators' count (the receiver's check). */
    data class Pin(val target:DmChatTarget,val pinned:Boolean):DmChatBody()
    /** The chat's messages sent from now on go from both sides
     * [seconds] after they were written; 0 turns it off. One of [DmChatContent.TTL_CHOICES]; in a group only its owner's
     * and administrators' count (the receiver's check). */
    data class Ttl(val seconds:Long):DmChatBody()
    data class Media(val media:DmChatMedia,val caption:String?=null,val forward:String?=null):DmChatBody()
    /** The sender has read the other participant's messages created up to [upTo] (ms); the highest per sender wins. */
    data class Read(val upTo:Long):DmChatBody()
    /** The caller's record of a call: the chat entry on both sides. [durationMs] comes with an answered call only. */
    data class Call(val callId:String,val outcome:String,val durationMs:Long?=null):DmChatBody()
    /** The sender's record of a gift (2026-10-08): what its wallet signed and sent to the address the recipient gave in its
     * encrypted profile card — the currency, the transaction id, that address (ethereum in lower case) and the amount in
     * the currency's smallest units. A claim of the sender, not the network's confirmation. Never in a group. */
    data class Gift(val asset:String,val hash:String,val address:String,val amount:String):DmChatBody()
    /** A shared pot's event (2026-10-08, pots in v2 groups): the signed event of pot-protocol.js exactly as signed, in a group
     * only. Typed, so no text of a v2 group is ever read as a control. */
    data class Pot(val payload:String,val sig:String):DmChatBody()
    /** [target] removed for everyone - by its author, the other participant of a
     * direct chat, or a group's owner or administrator. Who is believed is the receiver's fold's decision. */
    data class Remove(val target:DmChatTarget):DmChatBody()
    /** A group's owner or administrator cleared its history for everyone: messages created up to [before] (ms) are not shown. */
    data class Clear(val before:Long):DmChatBody()
}
internal data class DmChatMessage(val server:String,val from:String,val to:String,val logicalId:String,
                                  val revision:Long,val createdAt:Long,val body:DmChatBody,val format:Int=2)
/** The routing header of a message whatever its content: what the store keys and acknowledges it by. */
internal data class DmChatHeader(val server:String,val from:String,val to:String,val logicalId:String,
                                 val revision:Long,val createdAt:Long)
/** Group message (2026-10-07): the Megolm plaintext of a group envelope. Format 2 with [group] (the server's group id)
 * in place of `to`; the body is text (reply, forward, edit, mentions), a tombstone, a reaction or media under the
 * format 2 rules, without read markers or call records, and a reply or reaction may name any author. */
internal data class GroupChatMessage(val server:String,val group:Long,val from:String,val logicalId:String,
                                     val revision:Long,val createdAt:Long,val body:DmChatBody)
/** The routing header of a group message whatever its content. */
internal data class GroupChatHeader(val server:String,val group:Long,val from:String,val logicalId:String,
                                    val revision:Long,val createdAt:Long)
internal object DmChatContent {
    /** «Автоудаление»: off, a day, a week, a month. */
    val TTL_CHOICES=setOf(0L,86_400L,604_800L,2_592_000L)
    const val MAX_BYTES=46080
    const val MAX_TEXT_BYTES=32768
    private const val SAFE=9007199254740991L
    private val ORIGIN=Regex("https://[a-z0-9][a-z0-9.-]{0,252}(:[1-9][0-9]{1,4})?")
    private val ACCOUNT=com.skammessenger.history.IdShape.KEY_32
    private val ID=com.skammessenger.history.IdShape.ID_16
    private fun fail(code:String):Nothing=throw DmChatContentException(code)
    private fun need(test:Boolean,code:String) { if(!test)fail(code) }
    private fun exact(o:JSONObject,fields:Set<String>) { need(o.keys().asSequence().toSet()==fields,"shape") }
    private fun string(o:JSONObject,key:String):String=(o.opt(key) as? String) ?: fail("field")
    private fun integer(o:JSONObject,key:String):Long=when(val value=o.opt(key)) {
        is Int -> value.toLong()
        is Long -> value
        is Double -> if(value.isFinite() && value==Math.floor(value) && Math.abs(value)<=SAFE.toDouble())value.toLong() else fail("field")
        else -> fail("field")
    }
    /** JSON can carry escaped unpaired surrogates even though the original UTF-8 is valid. */
    private fun wellFormed(text:String):Boolean {
        var at=0
        while(at<text.length) {
            val c=text[at++]
            if(c in '\uD800'..'\uDBFF') {
                if(at>=text.length || text[at] !in '\uDC00'..'\uDFFF')return false
                at++
            } else if(c in '\uDC00'..'\uDFFF')return false
        }
        return true
    }
    private fun validate(value:DmChatText) {
        need(ORIGIN.matches(value.server) && ACCOUNT.matches(value.from) && ACCOUNT.matches(value.to) &&
            ID.matches(value.logicalId) && value.revision==0L && value.createdAt in 0..SAFE,"field")
        need(wellFormed(value.text),"utf8")
        need(value.text.toByteArray(Charsets.UTF_8).size in 1..MAX_TEXT_BYTES,"size")
    }
    /** JSON.stringify-compatible quoting: slash/Unicode stay literal, controls use lower-case escapes. */
    private fun quote(value:String):String=buildString {
        val slash=92.toChar()
        append(34.toChar())
        for(c in value) when(c.code) {
            34,92 -> { append(slash);append(c) }
            8 -> { append(slash);append('b') }
            12 -> { append(slash);append('f') }
            10 -> { append(slash);append('n') }
            13 -> { append(slash);append('r') }
            9 -> { append(slash);append('t') }
            in 0..31 -> { append(slash);append('u');append(c.code.toString(16).padStart(4,'0')) }
            else -> append(c)
        }
        append(34.toChar())
    }
    fun bytes(value:DmChatText):ByteArray {
        validate(value)
        val canonical="""{"t":"msg","v":1,"server":${quote(value.server)},"from":${quote(value.from)},"to":${quote(value.to)},"logicalId":${quote(value.logicalId)},"revision":0,"createdAt":${value.createdAt},"content":{"type":"text","text":${quote(value.text)}}}"""
        val bytes=canonical.toByteArray(Charsets.UTF_8)
        if(bytes.size !in 1..MAX_BYTES) { bytes.fill(0);fail("size") }
        return bytes
    }
    private fun json(bytes:ByteArray):JSONObject {
        need(bytes.size in 1..MAX_BYTES,"size")
        val text=try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch(_:Exception) { fail("utf8") }
        need(text.firstOrNull()!='\uFEFF',"json")
        return try {
            val parser=JSONTokener(text);val obj=parser.nextValue()
            need(parser.nextClean()=='\u0000',"json");obj as? JSONObject ?: fail("shape")
        } catch(e:DmChatContentException) { throw e } catch(_:Exception) { fail("json") }
    }
    fun parse(bytes:ByteArray):DmChatText = parseV1(bytes,json(bytes))
    private fun parseV1(bytes:ByteArray,o:JSONObject):DmChatText {
        exact(o,setOf("t","v","server","from","to","logicalId","revision","createdAt","content"))
        need(string(o,"t")=="msg" && integer(o,"v")==1L,"field")
        val content=o.opt("content") as? JSONObject ?: fail("shape")
        exact(content,setOf("type","text"));need(string(content,"type")=="text","field")
        val value=DmChatText(string(o,"server"),string(o,"from"),string(o,"to"),string(o,"logicalId"),
            integer(o,"revision"),integer(o,"createdAt"),string(content,"text"))
        val canonical=bytes(value)
        try { need(canonical.contentEquals(bytes),"canonical") } finally { canonical.fill(0) }
        return value
    }
    // ---------- Inner content format 2 (2026-10-06) ----------
    const val MAX_QUOTE_CODEPOINTS=140
    const val MAX_QUOTE_BYTES=560
    const val MAX_EMOJI_BYTES=64
    /** The storage acknowledgement carries the revision with this bound; a larger one could be stored but never acknowledged. */
    const val MAX_REVISION=1_000_000_000L
    private val CONTROLS=Regex("[\u0000-\u001f\u007f-\u009f]")
    const val MAX_FILE_BYTES=12L*1024*1024-40
    const val MAX_CAPTION_CODEPOINTS=1024
    private val MEDIA_ID=com.skammessenger.history.IdShape.CHARS_43
    private val CALL_ID=com.skammessenger.history.IdShape.b64(1,100)
    val CALL_OUTCOMES=setOf("answered","declined","cancelled","missed")
    const val MAX_CALL_MS=86_400_000L
    /** Stage 2 of the photos' blurred previews: this phone puts «thumb» into the photos it sends. Off until
     * the server's minimum client version is a release that reads it - an older app refuses a message with it («shape»).
     * While off, a draft's «thumb» (a forward copies the received one) is dropped before it is sent (NativeDmBridgeWire.mediaDraft).
     * On since 2026-11-04: the server lets in 2.0.57 (357) and newer only,
     * and every one of them reads it (2827d5fc). */
    const val SEND_THUMBS=true
    private val GIFT_ADDRESS=mapOf("ethereum" to Regex("0x[0-9a-f]{40}"),"tron" to Regex("T[1-9A-HJ-NP-Za-km-z]{33}"),
        "bitcoin" to Regex("bc1[ac-hj-np-z02-9]{11,87}|[13][1-9A-HJ-NP-Za-km-z]{25,34}"))
    private val GIFT_HASH=mapOf("ethereum" to Regex("0x[0-9a-f]{64}"),"tron" to Regex("[0-9a-f]{64}"),"bitcoin" to Regex("[0-9a-f]{64}"))
    private val GIFT_AMOUNT=Regex("[1-9][0-9]{0,77}")
    const val MAX_POT_EVENT_BYTES=12000
    private val POT_SIG=com.skammessenger.history.IdShape.SIG_86
    private val MAX_GIFT_UNITS=java.math.BigInteger.ONE.shiftLeft(256).subtract(java.math.BigInteger.ONE)
    /** A gift's currency (gift-protocol.js GIFT_ASSETS), its chain's transaction id and address forms, a positive amount. */
    private fun giftValid(asset:Any?,hash:Any?,address:Any?,amount:Any?):Boolean {
        val chain=(asset as? String)?.let { GiftProfiles.ASSETS[it] } ?: return false
        return address is String && GIFT_ADDRESS.getValue(chain).matches(address) && hash is String && GIFT_HASH.getValue(chain).matches(hash) &&
            amount is String && GIFT_AMOUNT.matches(amount) && java.math.BigInteger(amount)<=MAX_GIFT_UNITS
    }
    private val MIME=Regex("[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]{0,63}/[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]{0,63}")
    private val MEDIA_EXTRA=mapOf("photo" to listOf("name","width","height","thumb"),"gif" to listOf("name","width","height","thumb"),
        "voice" to listOf("durationMs","waveform"),"file" to listOf("name"))
    /** A photo's blurred preview: base64url of a tiny JPEG, at most 2 KB. */
    private val THUMB_FORM=Regex("[A-Za-z0-9_-]{16,2731}")
    /** 2731 characters at most (2048 bytes); a length no base64url has (one over a multiple of 4) is refused. */
    private fun thumbValid(value:String)=THUMB_FORM.matches(value) && value.length%4!=1
    private val ALBUM_ITEM=setOf("id","key","bytes","mime","width","height")
    private fun wholeNumber(value:Any?):Long?=when(value) {
        is Int -> value.toLong()
        is Long -> value
        is Double -> if(value.isFinite() && value==Math.floor(value) && Math.abs(value)<=SAFE.toDouble())value.toLong() else null
        else -> null
    }
    private fun within(value:Any?,lo:Long,hi:Long):Long?=wholeNumber(value)?.takeIf { it in lo..hi }
    /** Same checks, same order and same codes as normalizeMedia in public/js/dm-chat-content.js. */
    private fun parseMedia(value:Any?):DmChatMedia {
        val m=value as? JSONObject ?: fail("shape")
        if(m.opt("kind")=="album") {
            exact(m,setOf("kind","items"))
            val items=m.opt("items") as? org.json.JSONArray
            need(items!=null && items.length() in 2..10,"field")
            val parsed=(0 until items!!.length()).map { n ->
                val item=items.opt(n) as? JSONObject ?: fail("shape")
                val itemKeys=item.keys().asSequence().toSet()
                need(itemKeys.all { it in ALBUM_ITEM || it=="thumb" } && ALBUM_ITEM.all { it in itemKeys },"shape")
                val id=item.opt("id") as? String;val key=item.opt("key") as? String
                val bytes=within(item.opt("bytes"),1,MAX_FILE_BYTES)
                val width=within(item.opt("width"),1,16384);val height=within(item.opt("height"),1,16384)
                need(id!=null && MEDIA_ID.matches(id) && key!=null && MEDIA_ID.matches(key) && bytes!=null &&
                    item.opt("mime")=="image/jpeg" && width!=null && height!=null,"field")
                val thumb=if(item.has("thumb"))(item.opt("thumb") as? String)?.takeIf { thumbValid(it) } ?: fail("field") else null
                DmChatMediaItem(id!!,key!!,bytes!!,"image/jpeg",width=width!!.toInt(),height=height!!.toInt(),thumb=thumb)
            }
            need(parsed.map { it.id }.toSet().size==parsed.size,"field")
            return DmChatMedia("album",parsed)
        }
        val kind=m.opt("kind") as? String
        val extra=kind?.let { MEDIA_EXTRA[it] }
        need(extra!=null,"field")
        val keys=m.keys().asSequence().toSet()
        need(keys.all { it in setOf("kind","id","key","bytes","mime")+extra!! } && listOf("id","key","bytes","mime").all { it in keys },"shape")
        val id=m.opt("id") as? String;val key=m.opt("key") as? String;val mime=m.opt("mime") as? String
        val bytes=within(m.opt("bytes"),1,MAX_FILE_BYTES)
        need(id!=null && MEDIA_ID.matches(id) && key!=null && MEDIA_ID.matches(key) && bytes!=null && mime!=null && MIME.matches(mime),"field")
        var name:String?=null
        if(m.has("name")) {
            val text=m.opt("name") as? String ?: fail("field")
            need(wellFormed(text),"utf8");need(text.isNotEmpty() && !CONTROLS.containsMatchIn(text),"field")
            need(text.codePointCount(0,text.length)<=255 && text.toByteArray(Charsets.UTF_8).size<=1020,"size");name=text
        }
        var width:Int?=null;var height:Int?=null
        if(m.has("width") || m.has("height")) {
            val w=within(m.opt("width"),1,16384);val h=within(m.opt("height"),1,16384)
            need(w!=null && h!=null,"field");width=w!!.toInt();height=h!!.toInt()
        } else need(kind!="photo","field") // A photo carries its size.
        var duration:Long?=null
        if(m.has("durationMs")) { duration=within(m.opt("durationMs"),0,86_400_000);need(duration!=null,"field") }
        var waveform:List<Int>?=null
        if(m.has("waveform")) {
            val array=m.opt("waveform") as? org.json.JSONArray
            val values=array?.let { a -> (0 until a.length()).map { within(a.opt(it),0,255) } }
            need(values!=null && values.size in 32..48 && values.all { it!=null },"field")
            waveform=values!!.map { it!!.toInt() }
        }
        val thumb=if(m.has("thumb"))(m.opt("thumb") as? String)?.takeIf { thumbValid(it) } ?: fail("field") else null
        return DmChatMedia(kind!!,listOf(DmChatMediaItem(id!!,key!!,bytes!!,mime!!,name,width,height,duration,waveform,thumb)))
    }
    private fun validateMedia(m:DmChatMedia) {
        if(m.kind=="album") {
            need(m.items.size in 2..10 && m.items.map { it.id }.toSet().size==m.items.size,"field")
            for(i in m.items) need(MEDIA_ID.matches(i.id) && MEDIA_ID.matches(i.key) && i.bytes in 1..MAX_FILE_BYTES &&
                i.mime=="image/jpeg" && i.width!=null && i.width in 1..16384 && i.height!=null && i.height in 1..16384 &&
                i.name==null && i.durationMs==null && i.waveform==null && (i.thumb==null || thumbValid(i.thumb)),"field")
            return
        }
        val extra=MEDIA_EXTRA[m.kind];need(extra!=null && m.items.size==1,"field")
        val i=m.items.single()
        need(MEDIA_ID.matches(i.id) && MEDIA_ID.matches(i.key) && i.bytes in 1..MAX_FILE_BYTES && MIME.matches(i.mime),"field")
        need((i.name==null || "name" in extra!!) && (i.width==null && i.height==null || "width" in extra!!) &&
            (i.durationMs==null || "durationMs" in extra!!) && (i.waveform==null || "waveform" in extra!!) &&
            (i.thumb==null || "thumb" in extra!! && thumbValid(i.thumb)),"field")
        i.name?.let {
            need(wellFormed(it),"utf8");need(it.isNotEmpty() && !CONTROLS.containsMatchIn(it),"field")
            need(it.codePointCount(0,it.length)<=255 && it.toByteArray(Charsets.UTF_8).size<=1020,"size")
        }
        if(i.width!=null || i.height!=null) need(i.width!=null && i.width in 1..16384 && i.height!=null && i.height in 1..16384,"field")
        else need(m.kind!="photo","field")
        i.durationMs?.let { need(it in 0L..86_400_000L,"field") }
        i.waveform?.let { need(it.size in 32..48 && it.all { n -> n in 0..255 },"field") }
    }
    private fun mediaJson(m:DmChatMedia):String {
        val q=34.toChar()
        fun field(name:String)="$q$name$q:"
        if(m.kind=="album") return "{"+field("kind")+quote("album")+","+field("items")+"["+m.items.joinToString(",") {
            "{"+field("id")+quote(it.id)+","+field("key")+quote(it.key)+","+field("bytes")+it.bytes+","+field("mime")+quote(it.mime)+
                ","+field("width")+it.width+","+field("height")+it.height+(it.thumb?.let { t -> ","+field("thumb")+quote(t) } ?: "")+"}" }+"]}"
        val i=m.items.single()
        return buildString {
            append("{").append(field("kind")).append(quote(m.kind)).append(",").append(field("id")).append(quote(i.id))
            append(",").append(field("key")).append(quote(i.key)).append(",").append(field("bytes")).append(i.bytes)
            append(",").append(field("mime")).append(quote(i.mime))
            i.name?.let { append(",").append(field("name")).append(quote(it)) }
            if(i.width!=null) append(",").append(field("width")).append(i.width).append(",").append(field("height")).append(i.height)
            i.durationMs?.let { append(",").append(field("durationMs")).append(it) }
            i.waveform?.let { append(",").append(field("waveform")).append("[").append(it.joinToString(",")).append("]") }
            i.thumb?.let { append(",").append(field("thumb")).append(quote(it)) }
            append("}")
        }
    }
    private fun twoKey(o:JSONObject,key:String,fields:Set<String>,participants:Set<String>?,withId:Boolean):Pair<String,String?> {
        val value=o.opt(key) as? JSONObject ?: fail("shape")
        exact(value,fields)
        val author=value.opt("author") as? String
        need(author!=null && ACCOUNT.matches(author) && (participants==null || author in participants),"field")
        if(!withId)return author!! to null
        val id=value.opt("logicalId") as? String
        need(id!=null && ID.matches(id),"field")
        return author!! to id
    }
    private fun reference(o:JSONObject,key:String,fields:Set<String>,participants:Set<String>?,withId:Boolean):JSONObject {
        twoKey(o,key,fields,participants,withId);return o.getJSONObject(key)
    }
    /** Field checks in the same order as public/js/dm-chat-content.js, so both refuse with the same code. */
    private fun parseV2(o:JSONObject):DmChatMessage {
        exact(o,setOf("t","v","server","from","to","logicalId","revision","createdAt","content"))
        need(o.opt("t")=="msg" && integer(o,"v")==2L,"field")
        val server=o.opt("server") as? String;val from=o.opt("from") as? String;val to=o.opt("to") as? String
        val logicalId=o.opt("logicalId") as? String
        need(server!=null && ORIGIN.matches(server) && from!=null && ACCOUNT.matches(from) && to!=null && ACCOUNT.matches(to) &&
            logicalId!=null && ID.matches(logicalId),"field")
        val revision=integer(o,"revision");val createdAt=integer(o,"createdAt")
        need(revision in 0..MAX_REVISION && createdAt in 0..SAFE,"field")
        val content=o.opt("content") as? JSONObject ?: fail("shape")
        return DmChatMessage(server!!,from!!,to!!,logicalId!!,revision,createdAt,parseBody(content,revision,Kind(setOf(from,to),from,false)),2)
    }
    /** What a chat accepts: a DM names its two [participants] and takes every format 2 type; a group names nobody in
     * particular (its roster changes over time, so a reply or reaction target is the receiver's check), takes no read
     * markers or call records in this revision, and its text may tag accounts other than the [author] with @. */
    private class Kind(val participants:Set<String>?,val author:String,val group:Boolean)
    private fun parseBody(content:JSONObject,revision:Long,kind:Kind):DmChatBody {
        val type=content.opt("type")
        need(type=="text" || type=="deleted" || type=="reaction" || type=="pin" || type=="ttl" || type=="media" || type=="remove" || (!kind.group && (type=="call" || type=="read" || type=="gift")) ||
            (kind.group && (type=="pot" || type=="clear")),"field")
        val participants=kind.participants
        return when(type) {
            "text" -> {
                val keys=mutableSetOf("type","text");if(content.has("reply"))keys.add("reply");if(content.has("forward"))keys.add("forward")
                if(kind.group && content.has("mentions"))keys.add("mentions")
                exact(content,keys)
                val text=content.opt("text") as? String ?: fail("field")
                need(wellFormed(text),"utf8");need(text.toByteArray(Charsets.UTF_8).size in 1..MAX_TEXT_BYTES,"size")
                val reply=if(content.has("reply")) {
                    need(revision==0L,"field") // An edit replaces the text only; the original keeps its reply.
                    val r=reference(content,"reply",setOf("author","logicalId","quote"),participants,true)
                    val quote=r.opt("quote") as? String ?: fail("field")
                    need(wellFormed(quote),"utf8")
                    need(quote.codePointCount(0,quote.length)<=MAX_QUOTE_CODEPOINTS && quote.toByteArray(Charsets.UTF_8).size<=MAX_QUOTE_BYTES,"size")
                    DmChatReply(r.getString("author"),r.getString("logicalId"),quote)
                } else null
                val forward=if(content.has("forward")) {
                    need(revision==0L,"field")
                    twoKey(content,"forward",setOf("author"),null,false).first
                } else null
                val mentions=if(content.has("mentions")) {
                    // Group text only: the accounts tagged with @ (as in v1, at most 20), on the original and never in a forward.
                    need(revision==0L && forward==null,"field")
                    val list=content.opt("mentions") as? JSONArray ?: fail("field")
                    need(list.length() in 1..MAX_MENTIONS,"field")
                    val accounts=List(list.length()) { list.opt(it) as? String ?: fail("field") }
                    need(accounts.all { ACCOUNT.matches(it) && it!=kind.author } && accounts.toSet().size==accounts.size,"field")
                    accounts
                } else null
                DmChatBody.Text(text,reply,forward,mentions)
            }
            "deleted" -> { exact(content,setOf("type"));need(revision>=1L,"field");DmChatBody.Deleted }
            "call" -> {
                val keys=mutableSetOf("type","callId","outcome");if(content.has("durationMs"))keys.add("durationMs")
                exact(content,keys);need(revision==0L,"field")
                val callId=content.opt("callId") as? String
                need(callId!=null && CALL_ID.matches(callId),"field")
                val outcome=content.opt("outcome") as? String
                need(outcome!=null && outcome in CALL_OUTCOMES,"field")
                // An answered call says how long it lasted; the others never carry a duration.
                need(content.has("durationMs")==(outcome=="answered"),"field")
                val duration=if(outcome=="answered") within(content.opt("durationMs"),0,MAX_CALL_MS).also { need(it!=null,"field") } else null
                DmChatBody.Call(callId!!,outcome!!,duration)
            }
            "pot" -> {
                exact(content,setOf("type","payload","sig"));need(revision==0L,"field")
                val payload=content.opt("payload") as? String;val sig=content.opt("sig") as? String
                need(payload!=null && sig!=null && POT_SIG.matches(sig),"field")
                need(wellFormed(payload!!),"utf8");need(payload.toByteArray(Charsets.UTF_8).size in 1..MAX_POT_EVENT_BYTES,"size")
                DmChatBody.Pot(payload,sig!!)
            }
            "gift" -> {
                exact(content,setOf("type","asset","hash","address","amount"));need(revision==0L,"field")
                need(giftValid(content.opt("asset"),content.opt("hash"),content.opt("address"),content.opt("amount")),"field")
                DmChatBody.Gift(content.getString("asset"),content.getString("hash"),content.getString("address"),content.getString("amount"))
            }
            "read" -> {
                exact(content,setOf("type","upTo"));need(revision==0L,"field")
                val upTo=wholeNumber(content.opt("upTo"))
                need(upTo!=null && upTo in 0..SAFE,"field")
                DmChatBody.Read(upTo!!)
            }
            "media" -> {
                val keys=mutableSetOf("type","media");if(content.has("caption"))keys.add("caption");if(content.has("forward"))keys.add("forward")
                exact(content,keys)
                need(revision==0L,"field")
                val media=parseMedia(content.opt("media"))
                val caption=if(content.has("caption")) {
                    val text=content.opt("caption") as? String ?: fail("field")
                    need(wellFormed(text),"utf8");need(text.isNotEmpty(),"field") // An empty caption is left out.
                    need(text.codePointCount(0,text.length)<=MAX_CAPTION_CODEPOINTS,"size");text
                } else null
                val forward=if(content.has("forward"))twoKey(content,"forward",setOf("author"),null,false).first else null
                DmChatBody.Media(media,caption,forward)
            }
            "reaction" -> {
                exact(content,setOf("type","target","emoji"));need(revision==0L,"field")
                val (author,id)=twoKey(content,"target",setOf("author","logicalId"),participants,true)
                val emoji=content.opt("emoji") as? String ?: fail("field")
                need(wellFormed(emoji),"utf8");need(!CONTROLS.containsMatchIn(emoji),"field")
                need(emoji.toByteArray(Charsets.UTF_8).size<=MAX_EMOJI_BYTES,"size")
                DmChatBody.Reaction(DmChatTarget(author,id!!),emoji)
            }
            "pin" -> {
                exact(content,setOf("type","target","pinned"));need(revision==0L,"field")
                val (author,id)=twoKey(content,"target",setOf("author","logicalId"),participants,true)
                val pinned=content.opt("pinned") as? Boolean ?: fail("field")
                DmChatBody.Pin(DmChatTarget(author,id!!),pinned)
            }
            "ttl" -> {
                exact(content,setOf("type","seconds"));need(revision==0L,"field")
                val seconds=within(content.opt("seconds"),0,SAFE) ?: fail("field")
                need(seconds in TTL_CHOICES,"field")
                DmChatBody.Ttl(seconds)
            }
            "remove" -> {
                exact(content,setOf("type","target"));need(revision==0L,"field")
                val (author,id)=twoKey(content,"target",setOf("author","logicalId"),participants,true)
                DmChatBody.Remove(DmChatTarget(author,id!!))
            }
            "clear" -> {
                exact(content,setOf("type","before"));need(revision==0L,"field")
                val before=within(content.opt("before"),0,SAFE) ?: fail("field")
                DmChatBody.Clear(before)
            }
            else -> fail("field")
        }
    }
    /** The same constraints for a natively built value (no JSON shape involved). */
    private fun validateV2(m:DmChatMessage) {
        need(m.format==2 && ORIGIN.matches(m.server) && ACCOUNT.matches(m.from) && ACCOUNT.matches(m.to) &&
            ID.matches(m.logicalId) && m.revision in 0..MAX_REVISION && m.createdAt in 0..SAFE,"field")
        validateBody(m.body,m.revision,Kind(setOf(m.from,m.to),m.from,false))
    }
    private fun validateBody(body:DmChatBody,revision:Long,kind:Kind) {
        val participants=kind.participants
        fun named(author:String)=ACCOUNT.matches(author) && (participants==null || author in participants)
        when(val b=body) {
            is DmChatBody.Text -> {
                need(wellFormed(b.text),"utf8");need(b.text.toByteArray(Charsets.UTF_8).size in 1..MAX_TEXT_BYTES,"size")
                b.reply?.let {
                    need(revision==0L && named(it.author) && ID.matches(it.logicalId),"field")
                    need(wellFormed(it.quote),"utf8")
                    need(it.quote.codePointCount(0,it.quote.length)<=MAX_QUOTE_CODEPOINTS && it.quote.toByteArray(Charsets.UTF_8).size<=MAX_QUOTE_BYTES,"size")
                }
                b.forward?.let { need(revision==0L && ACCOUNT.matches(it),"field") }
                b.mentions?.let { list ->
                    need(kind.group,"shape")
                    need(revision==0L && b.forward==null && list.size in 1..MAX_MENTIONS &&
                        list.all { ACCOUNT.matches(it) && it!=kind.author } && list.toSet().size==list.size,"field")
                }
            }
            DmChatBody.Deleted -> need(revision>=1L,"field")
            is DmChatBody.Read -> need(!kind.group && revision==0L && b.upTo in 0..SAFE,"field")
            is DmChatBody.Call -> need(!kind.group && revision==0L && CALL_ID.matches(b.callId) && b.outcome in CALL_OUTCOMES &&
                (b.durationMs!=null)==(b.outcome=="answered") && (b.durationMs==null || b.durationMs in 0..MAX_CALL_MS),"field")
            is DmChatBody.Gift -> need(!kind.group && revision==0L && giftValid(b.asset,b.hash,b.address,b.amount),"field")
            is DmChatBody.Pot -> {
                need(kind.group && revision==0L && POT_SIG.matches(b.sig),"field")
                need(wellFormed(b.payload),"utf8");need(b.payload.toByteArray(Charsets.UTF_8).size in 1..MAX_POT_EVENT_BYTES,"size")
            }
            is DmChatBody.Media -> {
                need(revision==0L,"field");validateMedia(b.media)
                b.caption?.let { need(wellFormed(it),"utf8");need(it.isNotEmpty(),"field");need(it.codePointCount(0,it.length)<=MAX_CAPTION_CODEPOINTS,"size") }
                b.forward?.let { need(ACCOUNT.matches(it),"field") }
            }
            is DmChatBody.Reaction -> {
                need(revision==0L && named(b.target.author) && ID.matches(b.target.logicalId),"field")
                need(wellFormed(b.emoji),"utf8");need(!CONTROLS.containsMatchIn(b.emoji),"field")
                need(b.emoji.toByteArray(Charsets.UTF_8).size<=MAX_EMOJI_BYTES,"size")
            }
            is DmChatBody.Remove -> need(revision==0L && named(b.target.author) && ID.matches(b.target.logicalId),"field")
            is DmChatBody.Pin -> need(revision==0L && named(b.target.author) && ID.matches(b.target.logicalId),"field")
            is DmChatBody.Ttl -> need(revision==0L && b.seconds in TTL_CHOICES,"field")
            is DmChatBody.Clear -> need(kind.group && revision==0L && b.before in 0..SAFE,"field")
        }
    }
    private fun bodyJson(body:DmChatBody):String = when(val b=body) {
        is DmChatBody.Text -> buildString {
            append("{\"type\":\"text\",\"text\":").append(quote(b.text))
            b.reply?.let { append(",\"reply\":{\"author\":").append(quote(it.author)).append(",\"logicalId\":")
                .append(quote(it.logicalId)).append(",\"quote\":").append(quote(it.quote)).append('}') }
            b.forward?.let { append(",\"forward\":{\"author\":").append(quote(it)).append('}') }
            b.mentions?.let { list -> append(",\"mentions\":[").append(list.joinToString(",") { quote(it) }).append(']') }
            append('}')
        }
        DmChatBody.Deleted -> "{\"type\":\"deleted\"}"
        is DmChatBody.Read -> "{\"type\":\"read\",\"upTo\":"+b.upTo+"}"
        is DmChatBody.Call -> "{\"type\":\"call\",\"callId\":"+quote(b.callId)+",\"outcome\":"+quote(b.outcome)+
            (b.durationMs?.let { ",\"durationMs\":$it" } ?: "")+"}"
        is DmChatBody.Pot -> "{\"type\":\"pot\",\"payload\":"+quote(b.payload)+",\"sig\":"+quote(b.sig)+"}"
        is DmChatBody.Gift -> "{\"type\":\"gift\",\"asset\":"+quote(b.asset)+",\"hash\":"+quote(b.hash)+",\"address\":"+quote(b.address)+
            ",\"amount\":"+quote(b.amount)+"}"
        is DmChatBody.Media -> "{\"type\":\"media\",\"media\":"+mediaJson(b.media)+(b.caption?.let { ",\"caption\":"+quote(it) } ?: "")+
            (b.forward?.let { ",\"forward\":{\"author\":"+quote(it)+"}" } ?: "")+"}"
        is DmChatBody.Reaction -> "{\"type\":\"reaction\",\"target\":{\"author\":"+quote(b.target.author)+",\"logicalId\":"+
            quote(b.target.logicalId)+"},\"emoji\":"+quote(b.emoji)+"}"
        is DmChatBody.Remove -> "{\"type\":\"remove\",\"target\":{\"author\":"+quote(b.target.author)+",\"logicalId\":"+quote(b.target.logicalId)+"}}"
        is DmChatBody.Ttl -> "{\"type\":\"ttl\",\"seconds\":"+b.seconds+"}"
        is DmChatBody.Pin -> "{\"type\":\"pin\",\"target\":{\"author\":"+quote(b.target.author)+",\"logicalId\":"+quote(b.target.logicalId)+"},\"pinned\":"+b.pinned+"}"
        is DmChatBody.Clear -> "{\"type\":\"clear\",\"before\":"+b.before+"}"
    }
    private fun v2Json(m:DmChatMessage):String =
        "{\"t\":\"msg\",\"v\":2,\"server\":"+quote(m.server)+",\"from\":"+quote(m.from)+",\"to\":"+quote(m.to)+
            ",\"logicalId\":"+quote(m.logicalId)+",\"revision\":"+m.revision+",\"createdAt\":"+m.createdAt+",\"content\":"+bodyJson(m.body)+"}"
    /** Canonical bytes of a format 2 message (or of a format 1 text read back by [parseMessage]). */
    fun messageBytes(value:DmChatMessage):ByteArray {
        if(value.format==1) {
            val text=value.body as? DmChatBody.Text ?: fail("field")
            // Format 1 is a bare text: a reply, forward or mention is refused, never silently dropped (review 4a692dc R2).
            need(text.reply==null && text.forward==null && text.mentions==null,"field")
            return bytes(DmChatText(value.server,value.from,value.to,value.logicalId,value.revision,value.createdAt,text.text))
        }
        validateV2(value)
        val bytes=v2Json(value).toByteArray(Charsets.UTF_8)
        if(bytes.size !in 1..MAX_BYTES) { bytes.fill(0);fail("size") }
        return bytes
    }
    /** Reads format 1 (text) or format 2: strict UTF-8, shape and fields, then exact canonical bytes. */
    fun parseMessage(bytes:ByteArray):DmChatMessage {
        val o=json(bytes)
        val v=o.opt("v")
        val two=(v is Int && v==2) || (v is Long && v==2L) || (v is Double && v==2.0)
        if(!two) {
            val t=parseV1(bytes,o)
            return DmChatMessage(t.server,t.from,t.to,t.logicalId,t.revision,t.createdAt,DmChatBody.Text(t.text),1)
        }
        val value=parseV2(o)
        val canonical=messageBytes(value)
        try { need(canonical.contentEquals(bytes),"canonical") } finally { canonical.fill(0) }
        return value
    }
    // ---------- Verified content this version cannot read (2026-10-06) ----------
    /** Lenient top level of a VERIFIED plaintext whose content this version cannot read (a later format or content
     * type): t:"msg", an integer v >= 1 and the routing fields in their formats, the revision within the
     * acknowledgement's bound; content and other fields are ignored. Null when even that fails. Never proof of origin:
     * the caller routes it against the authenticated envelope exactly like readable content. */
    fun peek(bytes:ByteArray):DmChatHeader? {
        val o=try { json(bytes) } catch(_:DmChatContentException) { return null }
        fun whole(key:String):Long? = when(val value=o.opt(key)) {
            is Int -> value.toLong()
            is Long -> value
            is Double -> if(value.isFinite() && value==Math.floor(value) && Math.abs(value)<=SAFE.toDouble())value.toLong() else null
            else -> null
        }
        val version=whole("v") ?: return null
        val server=o.opt("server") as? String;val from=o.opt("from") as? String;val to=o.opt("to") as? String
        val logicalId=o.opt("logicalId") as? String
        val revision=whole("revision") ?: return null;val createdAt=whole("createdAt") ?: return null
        if(o.opt("t")!="msg" || version<1 || server==null || !ORIGIN.matches(server) || from==null || !ACCOUNT.matches(from) ||
            to==null || !ACCOUNT.matches(to) || logicalId==null || !ID.matches(logicalId) ||
            revision !in 0..MAX_REVISION || createdAt !in 0..SAFE)return null
        return DmChatHeader(server,from,to,logicalId,revision,createdAt)
    }
    fun header(m:DmChatMessage)=DmChatHeader(m.server,m.from,m.to,m.logicalId,m.revision,m.createdAt)
    /** Routing of a header with the same scope rules as readable content; ONLY after signature and AEAD. */
    fun routeHeader(h:DmChatHeader,envelope:DmEnvelope,localAccount:String,localDevice:String):DmChatRoute =
        route(h.server,h.from,h.to,h.logicalId,h.revision,h.createdAt,envelope,localAccount,localDevice)
    private val UNREADABLE="SKAM-unreadable-v1\n".toByteArray(Charsets.UTF_8)
    /** Local-only wrapper, never sent: a verified FOREIGN plaintext without even a readable header. Network content is
     * JSON and starts with '{', so it can never be mistaken for this. */
    fun unreadable(plain:ByteArray):ByteArray=UNREADABLE+plain
    fun isUnreadable(body:ByteArray):Boolean=body.size>=UNREADABLE.size && UNREADABLE.indices.all { body[it]==UNREADABLE[it] }
    private val INVITATION="SKAM-group-invite-v1\n".toByteArray(Charsets.UTF_8)
    /** Local-only wrapper, never sent: a verified `group-invite` control (GroupRosterV2Wire.parseInviteControl) kept in the
     * chat with its inviter as an invitation card. Like [unreadable] it is always foreign, revision 0, and never chat text. */
    fun invitation(control:ByteArray):ByteArray=INVITATION+control
    fun isInvitation(body:ByteArray):Boolean=body.size>=INVITATION.size && INVITATION.indices.all { body[it]==INVITATION[it] }
    /** A copy of the exact control inside an invitation wrapper; null for any other body. */
    fun invitationControl(body:ByteArray):ByteArray? = if(isInvitation(body)) body.copyOfRange(INVITATION.size,body.size) else null
    /** What a stored chat row says about itself: its header and, when this version can read it, the message. An
     * unreadable wrapper takes its header from the row (author:logicalId, revision 0, timestamp) and is always
     * foreign; a row whose body is none of these is corrupt ("stored"). */
    fun stored(body:ByteArray,logical:String,revision:Long,timestamp:Long,localServer:String,localAccount:String):Pair<DmChatHeader,DmChatMessage?> {
        if(isUnreadable(body) || isInvitation(body)) {
            val parts=logical.split(':')
            need(parts.size==2 && ACCOUNT.matches(parts[0]) && ID.matches(parts[1]) && parts[0]!=localAccount &&
                revision==0L && timestamp in 0..SAFE,"stored")
            return DmChatHeader(localServer,parts[0],localAccount,parts[1],0,timestamp) to null
        }
        val message=try { parseMessage(body) } catch(_:DmChatContentException) { null }
        if(message!=null)return header(message) to message
        return (peek(body) ?: fail("stored")) to null
    }
    /** Pure routing of either format, called ONLY after verifying the device signature and decrypting AEAD. */
    fun routeIncoming(value:DmChatMessage,envelope:DmEnvelope,localAccount:String,localDevice:String):DmChatRoute {
        messageBytes(value).fill(0)
        return route(value.server,value.from,value.to,value.logicalId,value.revision,value.createdAt,envelope,localAccount,localDevice)
    }
    /** Pure routing, called ONLY after verifying the device signature and decrypting AEAD. */
    fun routeIncoming(value:DmChatText,envelope:DmEnvelope,localAccount:String,localDevice:String):DmChatRoute {
        bytes(value).fill(0) // Also enforce the encoded-size bound for directly constructed native values.
        return route(value.server,value.from,value.to,value.logicalId,value.revision,value.createdAt,envelope,localAccount,localDevice)
    }
    private fun route(server:String,from:String,to:String,logicalId:String,revision:Long,createdAt:Long,
                      envelope:DmEnvelope,localAccount:String,localDevice:String):DmChatRoute {
        need(ACCOUNT.matches(localAccount) && ID.matches(localDevice) && ORIGIN.matches(envelope.server) &&
            ACCOUNT.matches(envelope.fromAccount) && ACCOUNT.matches(envelope.toAccount) &&
            ID.matches(envelope.fromDevice) && ID.matches(envelope.toDevice),"scope")
        need(envelope.server==server && envelope.fromAccount==from &&
            envelope.toAccount==localAccount && envelope.toDevice==localDevice,"scope")
        val own=from==localAccount
        if(own)need(envelope.fromDevice!=localDevice,"scope") else need(to==localAccount,"scope")
        val peer=if(own)to else from
        return DmChatRoute("dm:$peer",from,logicalId,revision,createdAt,own)
    }
    // ---------- Group messages (2026-10-07) ----------
    /** At most this many accounts tagged with @ in one group text, as in v1. */
    const val MAX_MENTIONS=20
    private val GROUP_FIELDS=setOf("t","v","server","group","from","logicalId","revision","createdAt","content")
    /** Same checks, same order and same codes as normalizeGroup in public/js/dm-chat-content.js. */
    private fun parseGroup(o:JSONObject):GroupChatMessage {
        exact(o,GROUP_FIELDS)
        need(o.opt("t")=="msg" && integer(o,"v")==2L,"field")
        val server=o.opt("server") as? String;val group=wholeNumber(o.opt("group"));val from=o.opt("from") as? String
        val logicalId=o.opt("logicalId") as? String
        need(server!=null && ORIGIN.matches(server) && group!=null && group in 1..SAFE && from!=null && ACCOUNT.matches(from) &&
            logicalId!=null && ID.matches(logicalId),"field")
        val revision=integer(o,"revision");val createdAt=integer(o,"createdAt")
        need(revision in 0..MAX_REVISION && createdAt in 0..SAFE,"field")
        val content=o.opt("content") as? JSONObject ?: fail("shape")
        return GroupChatMessage(server!!,group!!,from!!,logicalId!!,revision,createdAt,parseBody(content,revision,Kind(null,from,true)))
    }
    private fun validateGroup(m:GroupChatMessage) {
        need(ORIGIN.matches(m.server) && m.group in 1..SAFE && ACCOUNT.matches(m.from) && ID.matches(m.logicalId) &&
            m.revision in 0..MAX_REVISION && m.createdAt in 0..SAFE,"field")
        validateBody(m.body,m.revision,Kind(null,m.from,true))
    }
    /** Canonical bytes of a group message: the Megolm plaintext of its group envelope. */
    fun groupMessageBytes(value:GroupChatMessage):ByteArray {
        validateGroup(value)
        val bytes=("{\"t\":\"msg\",\"v\":2,\"server\":"+quote(value.server)+",\"group\":"+value.group+",\"from\":"+quote(value.from)+
            ",\"logicalId\":"+quote(value.logicalId)+",\"revision\":"+value.revision+",\"createdAt\":"+value.createdAt+
            ",\"content\":"+bodyJson(value.body)+"}").toByteArray(Charsets.UTF_8)
        if(bytes.size !in 1..MAX_BYTES) { bytes.fill(0);fail("size") }
        return bytes
    }
    /** Strict UTF-8, shape and fields, then exact canonical bytes. */
    fun parseGroupMessage(bytes:ByteArray):GroupChatMessage {
        val value=parseGroup(json(bytes))
        val canonical=groupMessageBytes(value)
        try { need(canonical.contentEquals(bytes),"canonical") } finally { canonical.fill(0) }
        return value
    }
    /** Lenient top level of a VERIFIED group plaintext this version cannot read (a later format or content type), like
     * [peek]: t:"msg", an integer v >= 1 and the routing fields in their formats; null when even that fails. Never proof
     * of origin: the caller routes it against the authenticated envelope exactly like readable content. */
    fun peekGroup(bytes:ByteArray):GroupChatHeader? {
        val o=try { json(bytes) } catch(_:DmChatContentException) { return null }
        val version=wholeNumber(o.opt("v")) ?: return null
        val server=o.opt("server") as? String;val group=wholeNumber(o.opt("group"));val from=o.opt("from") as? String
        val logicalId=o.opt("logicalId") as? String
        val revision=wholeNumber(o.opt("revision")) ?: return null;val createdAt=wholeNumber(o.opt("createdAt")) ?: return null
        if(o.opt("t")!="msg" || version<1 || server==null || !ORIGIN.matches(server) || group==null || group !in 1..SAFE ||
            from==null || !ACCOUNT.matches(from) || logicalId==null || !ID.matches(logicalId) ||
            revision !in 0..MAX_REVISION || createdAt !in 0..SAFE)return null
        return GroupChatHeader(server,group,from,logicalId,revision,createdAt)
    }
    fun groupHeader(m:GroupChatMessage)=GroupChatHeader(m.server,m.group,m.from,m.logicalId,m.revision,m.createdAt)
    /** What a stored group row says about itself, like [stored]: an unreadable wrapper takes its header from the row
     * (author:logicalId, revision 0, timestamp) and is always foreign; otherwise the readable message, or the header of
     * content this version cannot read; anything else is corrupt ("stored"). */
    fun storedGroup(body:ByteArray,logical:String,revision:Long,timestamp:Long,localServer:String,localAccount:String,
                    group:Long):Pair<GroupChatHeader,GroupChatMessage?> {
        if(isUnreadable(body)) {
            val parts=logical.split(':')
            need(parts.size==2 && ACCOUNT.matches(parts[0]) && ID.matches(parts[1]) && parts[0]!=localAccount &&
                revision==0L && timestamp in 0..SAFE && group in 1..SAFE,"stored")
            return GroupChatHeader(localServer,group,parts[0],parts[1],0,timestamp) to null
        }
        val message=try { parseGroupMessage(body) } catch(_:DmChatContentException) { null }
        if(message!=null)return groupHeader(message) to message
        return (peekGroup(body) ?: fail("stored")) to null
    }
    /** Pure scope binding, called ONLY after the envelope's sender device signature and its Megolm decryption: the
     * message's server, group, author, logicalId and revision must be the envelope's own (routeGroupIncoming in
     * public/js/dm-chat-content.js). A copy of my own message comes from another of my devices. */
    fun routeGroup(value:GroupChatMessage,envelope:GroupEnvelope,localAccount:String,localDevice:String):DmChatRoute {
        groupMessageBytes(value).fill(0)
        return routeGroupHeader(groupHeader(value),envelope,localAccount,localDevice)
    }
    fun routeGroupHeader(h:GroupChatHeader,envelope:GroupEnvelope,localAccount:String,localDevice:String):DmChatRoute {
        need(ACCOUNT.matches(localAccount) && ID.matches(localDevice) && ORIGIN.matches(envelope.server) &&
            ACCOUNT.matches(envelope.from.account) && ID.matches(envelope.from.device),"scope")
        need(h.server==envelope.server && h.group==envelope.group && h.from==envelope.from.account &&
            h.logicalId==envelope.logicalId && h.revision==envelope.revision,"scope")
        val own=h.from==localAccount
        if(own)need(envelope.from.device!=localDevice,"scope")
        return DmChatRoute("group:${h.group}",h.from,h.logicalId,h.revision,h.createdAt,own)
    }
}
