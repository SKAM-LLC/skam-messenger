package com.skammessenger.chats

import org.json.JSONArray
import org.json.JSONObject

/** A chat's list line as the vault
 * keeps it, written with the messages. It is folded with [NEUTRAL] words, so it holds no language: a notice keeps its kind
 * (and a call's or a gift's facts) and gets its words where it is shown ([localize]). Folding and counting are ChatSummary's
 * own, so a kept line is the line the list reads from the chat's tail. Pure. */
internal object ChatLines {
    /** 2: the newest message's blurred preview kept too; lines of 1 read again. */
    const val VERSION=2
    /** Characters of a message's text kept (the row shows 60). */
    const val TEXT_MAX=ListLinesCodec.TEXT_MAX
    private val KINDS=setOf("call","gift","unreadable","unsupported","invite","cleared","ttl")
    /** Words that say nothing in any language yet keep the fold's choices the list makes: a group's clear shows a notice
     * (it needs some words), an auto-delete change shows none in the list (its words are empty there too). */
    val NEUTRAL=FoldTexts("\u0000unsupported","\u0000unreadable","\u0000invite",{ _,_,_ -> "\u0000call" },{ _,_ -> "\u0000gift" },
        cleared="\u0000cleared",ttl={ _,_ -> "" })

    fun direct(rows:List<NativeRow>,peer:String,me:String,seen:Long,cleared:Long,limit:Int,
               accepts:(String,String)->Boolean={ _,_ -> true },hidden:Set<String> = emptySet()):ChatSummary.Line =
        ChatSummary.direct(rows,peer,me,seen,cleared,NEUTRAL,limit,accepts,hidden)
    fun group(rows:List<NativeRow>,me:String,seen:Long,cleared:Long,limit:Int,moderators:Set<String> = emptySet(),
              hidden:Set<String> = emptySet(),kept:Map<String,Boolean> = emptyMap()):ChatSummary.Line =
        ChatSummary.group(rows,me,seen,cleared,NEUTRAL,limit,moderators,hidden,kept)

    /** What a kept line becomes after one more stored row: [line] (null: to be folded again from the chat's tail) and the
     * ids an earlier edit, tombstone or removal waits on ([pending]: when one of them arrives, the line is folded again). */
    class Step(val line:ChatSummary.Line?,val pending:Set<String>)
    /** At most this many ids wait in a kept line (NativeChatLines: more -> that chat is always folded again). */
    const val PENDING_MAX=32

    /**
     * [line] (folded over the whole history before [row], with this device's [seen] and [cleared]
     * marks) moved on by [row], the row stored next - only where that is certain to be what folding the whole history again
     * gives; anything else asks for the fold ([Step.line] null). [peer]: a direct chat's other side, null for a group.
     * A new revision-0 text, media or gift becomes the newest message and counts as unread when it is the other side's and
     * after the marks (a message of mine sees everything before it); reactions, pins, pot events and the other side's read
     * markers change nothing; a call (one line per call), an invitation card, unreadable content, an edit, a tombstone, a
     * removal, a clear, an auto-delete change, a read marker of mine, a chat with auto-delete ever on, a message an earlier
     * revision waits on, and the other side's media in a direct chat (whether it shows hangs on this account's incoming
     * choice, which only the list knows) are folded again.
     */
    fun step(line:ChatSummary.Line?,seen:Long,cleared:Long,pending:Set<String>,row:NativeRow,me:String,peer:String?):Step {
        fun waits(id:String):Set<String> = pending+id
        when(row.kind) {
            "reaction","pin","pot" -> return Step(line,pending)
            "read" -> return if(row.sender==me)Step(null,pending) else Step(line,pending)
            "remove" -> return Step(null,row.targetAuthor?.let { a -> row.targetLogicalId?.let { waits("$a:$it") } } ?: pending)
        }
        if(row.revision!=0L)return Step(null,waits(row.id))
        if(row.id in pending)return Step(null,pending-row.id)
        if(line==null || row.kind !in setOf("text","media","gift"))return Step(null,pending)
        if(line.ttl>0L || line.last?.id==row.id || (peer!=null && row.kind=="media" && row.sender!=me))return Step(null,pending)
        if(row.ts<=cleared)return Step(line,pending)
        val m=NativeRowFold.fold(listOf(row),NEUTRAL,me,group=peer==null).messages.singleOrNull() ?: return Step(null,pending)
        val threshold=maxOf(seen,cleared,line.readUpTo)
        return if(row.sender==me) Step(line.copy(last=m,unread=0,mentioned=false,more=false,nothing=false),pending)
        else {
            val counts=(peer==null || row.sender==peer) && row.ts>threshold
            Step(line.copy(last=m,unread=line.unread+(if(counts)1 else 0),
                mentioned=line.mentioned || (peer==null && counts && m.mentions?.contains(me)==true),nothing=false),pending)
        }
    }

    /** [line] with its newest message's notice said in [texts] (a message keeps its own text). */
    fun localize(line:ChatSummary.Line,texts:FoldTexts):ChatSummary.Line {
        val m=line.last ?: return line
        val words=when(m.noticeKind) {
            null,"ttl" -> return line
            "call" -> texts.call(m.callDirection.orEmpty(),m.callOutcome.orEmpty(),m.callSeconds)
            "gift" -> texts.gift(m.giftAsset.orEmpty(),m.giftAmount.orEmpty())
            "unreadable" -> texts.unreadable
            "invite" -> texts.groupInvite
            "cleared" -> texts.cleared
            else -> texts.unsupported
        }
        return line.copy(last=m.copy(text=words))
    }

    private fun clip(s:String?):String? {
        if(s==null)return null
        val cps=s.codePoints().limit(TEXT_MAX.toLong()).toArray()
        return String(cps,0,cps.size)
    }
    private fun message(m:FoldedMessage)=JSONObject().apply {
        put("id",m.id);put("s",m.sender);put("ts",m.ts)
        // A notice's words are made where it is shown; a message keeps up to TEXT_MAX characters of its own.
        if(m.noticeKind==null)clip(m.text)?.let { put("t",it) }
        if(m.notice)put("n",true)
        m.noticeKind?.let { put("k",it) }
        m.mediaKind?.let { put("mk",it) }
        if(m.mediaId!=null)put("m",true)
        m.mediaThumb?.takeIf { it.length<=ListLinesCodec.THUMB_CHARS && m.mediaKind!=null }?.let { put("th",it) }
        m.editedAt?.let { put("e",it) }
        m.mentions?.let { put("at",JSONArray(it.take(64))) }
        if(m.isCall)put("c",true)
        m.callDirection?.let { put("cd",it) }
        m.callOutcome?.let { put("co",it) }
        m.callSeconds?.let { put("cs",it) }
        if(m.isGift)put("g",true)
        m.giftAsset?.let { put("ga",it.take(64)) }
        m.giftAmount?.let { put("gv",it.take(64)) }
        if(m.isInvite)put("i",true)
    }
    private fun message(o:JSONObject):FoldedMessage {
        val id=o.getString("id");val sender=o.getString("s");val ts=o.getLong("ts")
        require(id.length in 1..256 && sender.length in 1..256)
        val kind=if(o.has("k"))o.getString("k") else null
        require(kind==null || kind in KINDS)
        fun str(k:String)=if(o.has(k))o.getString(k) else null
        return FoldedMessage(id=id,sender=sender,ts=ts,revision=0L,text=str("t"),notice=o.optBoolean("n"),
            mediaKind=str("mk"),mediaId=if(o.optBoolean("m"))"" else null,mediaThumb=str("th")?.takeIf { it.length<=ListLinesCodec.THUMB_CHARS },
            mentions=o.optJSONArray("at")?.let { a -> (0 until minOf(a.length(),64)).map { a.getString(it) } },
            editedAt=if(o.has("e"))o.getLong("e") else null,isCall=o.optBoolean("c"),
            callDirection=str("cd"),callOutcome=str("co"),callSeconds=if(o.has("cs"))o.getInt("cs") else null,
            isGift=o.optBoolean("g"),isInvite=o.optBoolean("i"),noticeKind=kind,giftAsset=str("ga"),giftAmount=str("gv"))
    }

    fun encode(line:ChatSummary.Line):ByteArray = JSONObject().apply {
        put("v",VERSION);put("u",line.unread)
        if(line.mentioned)put("men",true)
        if(line.more)put("more",true)
        if(line.nothing)put("none",true)
        if(line.readUpTo!=0L)put("rd",line.readUpTo)
        if(line.ttl!=0L)put("ttl",line.ttl)
        line.last?.let { put("last",message(it)) }
    }.toString().toByteArray(Charsets.UTF_8)

    /** The line, or null when it was written by another version or cannot be read (the chat is then read again). */
    fun decode(bytes:ByteArray):ChatSummary.Line? = runCatching {
        val o=JSONObject(String(bytes,Charsets.UTF_8))
        if(o.optInt("v")!=VERSION)return null
        val unread=o.getInt("u");require(unread>=0)
        ChatSummary.Line(o.optJSONObject("last")?.let { message(it) },unread,o.optBoolean("men"),o.optBoolean("more"),o.optBoolean("none"),
            o.optLong("rd"),o.optLong("ttl").also { require(it>=0L) })
    }.getOrNull()
}
