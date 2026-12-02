package com.skammessenger.chats

import org.json.JSONArray
import org.json.JSONObject

/** The chat list's lines kept in the account's vault
 * (NativeUiSettings.lines, under the same key as the messages), so a start shows each chat's last message and unread count
 * from one small record instead of decrypting its last 50 rows. A kept line is used only while its chat's signature (count,
 * time, marks, policy) is still the one it was made for and the phone's language is the same; anything else is read again.
 * Only what the row shows is kept: the message's sender, time, kind and up to [TEXT_MAX] characters of its text. Pure. */
internal object ListLinesCodec {
    /** One chat's kept line: [signature] it was made for, the line, its full unread count past the tail ([deep]) and a direct
     * chat's name as the row showed it ([name]; asked again after a start). A group's
     * [title] and the chat's mute ([muted]: until when, -1 for good) too - the start draws the rows from these alone. */
    data class Kept(val signature:String,val line:ChatSummary.Line,val deep:Int?,val name:String?=null,val title:String?=null,val muted:Long=0L)

    /** 2: the newest message's blurred preview kept too; lines of 1 read again. */
    const val VERSION=2
    /** The newest chats whose message keeps its blurred preview, and the longest one kept (base64url of a tiny JPEG). */
    const val THUMBS_MAX=300
    const val THUMB_CHARS=2048
    /** Characters of a message's text kept (the row shows 60). */
    const val TEXT_MAX=200
    /** Chats kept at most, the newest first (NativeUiSettings.MAX_LINES bounds the bytes). */
    const val CHATS_MAX=1000

    private fun clip(s:String?):String? {
        if(s==null)return null
        val cps=s.codePoints().limit(TEXT_MAX.toLong()).toArray()
        return String(cps,0,cps.size)
    }
    private fun message(m:FoldedMessage,thumb:Boolean)=JSONObject().apply {
        put("id",m.id);put("s",m.sender);put("ts",m.ts)
        if(thumb)m.mediaThumb?.takeIf { it.length<=THUMB_CHARS && m.mediaKind!=null }?.let { put("th",it) }
        clip(m.text)?.let { put("t",it) }
        if(m.notice)put("n",true)
        m.mediaKind?.let { put("mk",it) }
        if(m.mediaId!=null)put("m",true)
        m.editedAt?.let { put("e",it) }
        m.mentions?.let { put("at",JSONArray(it.take(64))) }
        if(m.deleted)put("d",true)
        if(m.isCall)put("c",true)
        m.callDirection?.let { put("cd",it) }
        m.callOutcome?.let { put("co",it) }
    }
    private fun message(o:JSONObject):FoldedMessage {
        val id=o.getString("id");val sender=o.getString("s");val ts=o.getLong("ts")
        require(id.length in 1..256 && sender.length in 1..256)
        return FoldedMessage(id=id,sender=sender,ts=ts,revision=0L,text=if(o.has("t"))o.getString("t") else null,notice=o.optBoolean("n"),
            mediaKind=if(o.has("mk"))o.getString("mk") else null,mediaId=if(o.optBoolean("m"))"" else null,
            mediaThumb=if(o.has("th"))o.getString("th").takeIf { it.length<=THUMB_CHARS } else null,
            mentions=o.optJSONArray("at")?.let { a -> (0 until minOf(a.length(),64)).map { a.getString(it) } },
            editedAt=if(o.has("e"))o.getLong("e") else null,deleted=o.optBoolean("d"),isCall=o.optBoolean("c"),
            callDirection=if(o.has("cd"))o.getString("cd") else null,callOutcome=if(o.has("co"))o.getString("co") else null)
    }

    private fun entry(k:Kept,thumb:Boolean=true)=JSONObject().apply {
        val l=k.line
        put("sig",k.signature);put("u",l.unread)
        if(l.mentioned)put("men",true)
        if(l.more)put("more",true)
        if(l.nothing)put("none",true)
        k.deep?.let { put("deep",it) }
        k.name?.let { put("nm",it.take(128)) }
        k.title?.let { put("gt",it.take(128)) }
        if(k.muted!=0L)put("mu",k.muted)
        l.last?.let { put("last",message(it,thumb)) }
    }
    /** Whether [a] and [b] would be kept as the same (only what [encode] keeps counts: a line read back is never the one
     * folded - its message's revision, media id and the like are not kept). */
    fun same(a:Kept?,b:Kept)=a!=null && entry(a).toString()==entry(b).toString()
    /** [kept] by chat key, with each chat's time for the order ([order]: the newest [CHATS_MAX] are kept). */
    fun encode(kept:Map<String,Kept>,order:Map<String,Long>,locale:String):ByteArray {
        val chats=JSONObject()
        for((i,e) in kept.entries.sortedByDescending { order[it.key] ?: 0L }.take(CHATS_MAX).withIndex())chats.put(e.key,entry(e.value,i<THUMBS_MAX))
        return JSONObject().put("v",VERSION).put("locale",locale).put("chats",chats).toString().toByteArray(Charsets.UTF_8)
    }
    /** The kept lines, or empty when they were made in another version or language, or cannot be read. */
    fun decode(bytes:ByteArray,locale:String):Map<String,Kept> = runCatching {
        val o=JSONObject(String(bytes,Charsets.UTF_8))
        if(o.optInt("v")!=VERSION || o.optString("locale")!=locale)return emptyMap()
        val chats=o.getJSONObject("chats");val out=HashMap<String,Kept>()
        for(key in chats.keys()) {
            if(!(key.startsWith("dm:") || key.startsWith("group:")) || key.length>300)continue
            val c=chats.getJSONObject(key)
            val unread=c.getInt("u");if(unread<0)continue
            val line=ChatSummary.Line(c.optJSONObject("last")?.let { message(it) },unread,c.optBoolean("men"),c.optBoolean("more"),c.optBoolean("none"))
            out[key]=Kept(c.getString("sig"),line,if(c.has("deep"))c.getInt("deep").takeIf { it>=0 } else null,
                if(key.startsWith("dm:") && c.has("nm"))c.getString("nm").take(128) else null,
                if(key.startsWith("group:") && c.has("gt"))c.getString("gt").take(128) else null,c.optLong("mu"))
        }
        out
    }.getOrDefault(emptyMap())
}
