package com.skammessenger.chats

/** A voice message or a file of a media row (a photo goes by mediaId/mediaKey). */
internal data class ChatAttachment(val kind:String,val id:String,val key:String,val mime:String,val name:String?,val bytes:Long,
                                   val durationMs:Long?=null,val waveform:List<Int>?=null)

/** One stored DM/group history row as the page receives it (NativeDmBridgeWire.page/groupPage), the fields the native
 * chat needs. [mediaKind]: photo, gif, voice, file or album for a media row. */
internal data class NativeRow(
    val id:String,
    val sender:String,
    val ts:Long,
    val revision:Long,
    val kind:String,
    val text:String?=null,
    val caption:String?=null,
    val mediaKind:String?=null,
    /** A photo (or an album's first photo): its id, key and size, for the native chat's preview. */
    val mediaId:String?=null,
    val mediaKey:String?=null,
    val mediaWidth:Int=0,
    val mediaHeight:Int=0,
    /** Its blurred preview (base64url of a tiny JPEG), when the sender put one. */
    val mediaThumb:String?=null,
    val attachment:ChatAttachment?=null,
    val replyAuthor:String?=null,
    val replyLogicalId:String?=null,
    val replyQuote:String?=null,
    val forwardAuthor:String?=null,
    val mentions:List<String>?=null,
    val targetAuthor:String?=null,
    val targetLogicalId:String?=null,
    val emoji:String?=null,
    /** A pin row: whether its target is pinned (true) or taken off (false). */
    val pinned:Boolean?=null,
    /** An auto-delete row: the chat's new time, in seconds (0: off). */
    val ttl:Long?=null,
    val upTo:Long?=null,
    val callId:String?=null,
    val outcome:String?=null,
    val durationMs:Long?=null,
    val giftAsset:String?=null,
    val giftAmount:String?=null,
    /** A group invitation card: its group and invitation. */
    val inviteGroup:Long?=null,
    val inviteId:String?=null,
    /** The media's whole descriptor as stored (its text: a stable equality), for forwarding it as it is. */
    val mediaJson:String?=null,
    /** A group's «clear»: the time up to which its history goes for everyone. */
    val before:Long?=null,
)

/** A message as the native chat draws it (the web's folded model). */
internal data class FoldedMessage(
    val id:String,
    val sender:String,
    val ts:Long,
    var revision:Long,
    var text:String?,
    var notice:Boolean=false,
    var mediaKind:String?=null,
    val mediaId:String?=null,
    val mediaKey:String?=null,
    val mediaWidth:Int=0,
    val mediaHeight:Int=0,
    /** Its blurred preview (base64url of a tiny JPEG), when the sender put one. */
    val mediaThumb:String?=null,
    var attachment:ChatAttachment?=null,
    val replyAuthor:String?=null,
    val replyText:String?=null,
    val replyId:String?=null,
    val forwardedFrom:String?=null,
    val mentions:List<String>?=null,
    var editedAt:Long?=null,
    var deleted:Boolean=false,
    val isCall:Boolean=false,
    val callDirection:String?=null,
    val callOutcome:String?=null,
    val callSeconds:Int?=null,
    val isGift:Boolean=false,
    val isInvite:Boolean=false,
    val inviteGroup:Long?=null,
    val inviteId:String?=null,
    val mediaJson:String?=null,
    /** A line of the chat itself, drawn in its middle as a date is (an auto-delete change), never a bubble. */
    val service:Boolean=false,
    /** What a notice is - call, gift, unreadable, unsupported,
     * invite, cleared or ttl - so its words can be made where it is shown; null for a message. */
    var noticeKind:String?=null,
    val giftAsset:String?=null,
    val giftAmount:String?=null,
)

/** The words the fold puts into notices (resources, so the fold stays pure and testable). */
internal class FoldTexts(
    val unsupported:String,
    val unreadable:String,
    val groupInvite:String,
    val call:(direction:String,outcome:String,seconds:Int?)->String,
    val gift:(asset:String,amount:String)->String,
    /** The notice where a group's owner or administrator cleared its history for everyone ("" : none). */
    val cleared:String="",
    /** The notice of an auto-delete change: who ([mine]: this account) and the new time in seconds (0: off). */
    val ttl:(mine:Boolean,seconds:Long)->String={ _,_ -> "" },
)

/** public/js/native-text-fold.js foldNativeRows, natively: rows in append order -> messages in arrival order of their
 * originals, reactions[target][sender] = emoji, readUpTo[sender]. An edit replaces the text inside the 2-hour window
 * (the highest revision wins; at one revision the later, then the larger text), a tombstone is final, a reaction's latest
 * per sender+target wins (an empty emoji removes it), media the person does not accept from that sender is left out,
 * and content this version cannot read is a notice. Pure. */
internal object NativeRowFold {
    const val EDIT_WINDOW_MS=2*60*60*1000L
    /** How far ahead of this phone's clock a pin may be dated (review 2026-11-23). */
    const val PIN_SKEW_MS=5*60*1000L
    /** [clearedBefore]: a group's history was cleared for everyone by a row of this time (0: never); [decided]: the group
     * removals and clears of others this fold decided for the first time (to be kept, so they never change later). */
    data class Result(val messages:List<FoldedMessage>,val reactions:Map<String,Map<String,String>>,val readUpTo:Map<String,Long>,
                      val clearedBefore:Long=0L,val decided:Map<String,Boolean> = emptyMap(),
                      /** The message pinned on top of the chat ("author:logicalId"), null when none. */
                      val pinned:String?=null,
                      /** The chat's time now in seconds (0: off), and the messages it took
                       * away from the view by [now] (their ids; decided again at every fold). */
                      val ttl:Long=0L,val expired:List<String> = emptyList(),
                      /** The longest auto-delete time any change of this history set (0: never on): while it is above 0 the
                       * messages may still go by the clock alone, even after the time was turned off again. */
                      val ttlMax:Long=0L)
    private data class Reaction(val ts:Long,val target:String,val sender:String,val emoji:String)

    /** [group]: a group's rows, where [moderators] (its owner and the administrators with the right) remove others' messages
     * and [clearers] clear it for everyone, every other author removing only their own; a direct chat's either participant
     * removes any of its messages. A group row of that kind already in [kept] keeps its first decision (review 2026-10-25: an
     * administrator who later leaves never brings the history back); the others are decided now ([Result.decided]). */
    fun fold(rows:List<NativeRow>,texts:FoldTexts,me:String?,group:Boolean=false,moderators:Set<String> = emptySet(),
             clearers:Set<String> = moderators,kept:Map<String,Boolean> = emptyMap(),
             now:Long=System.currentTimeMillis(),accepts:(sender:String,kind:String)->Boolean={ _,_ -> true }):Result {
        val messages=ArrayList<FoldedMessage>();val byId=HashMap<String,FoldedMessage>()
        val revisions=LinkedHashMap<String,MutableList<NativeRow>>()
        val reactionByPair=LinkedHashMap<String,Reaction>();val readUpTo=HashMap<String,Long>()
        val removed=HashSet<String>();var clearedBefore=0L;var clearNotice:String?=null;var clearAt=0
        val pins=ArrayList<Triple<Long,String,Boolean>>()
        val ttls=ArrayList<Triple<Int,Long,Long>>() // (place in arrival order, time, seconds)
        val arrived=HashMap<String,Int>() // a message's place in arrival order
        val decided=LinkedHashMap<String,Boolean>()
        // The line this phone kept of a call it was called on and the caller's record of it are one line.
        val callsShown=HashSet<String>()
        fun counts(row:NativeRow,by:Set<String>):Boolean = kept[row.id] ?: decided[row.id] ?: (row.sender in by).also { decided[row.id]=it }
        for((place,row) in rows.withIndex()) {
            if(row.kind=="read") { readUpTo[row.sender]=maxOf(readUpTo[row.sender] ?: 0L,row.upTo ?: 0L);continue }
            // A shared pot's event (pots.js ingestNativePotRows reads them): a control message, never a line of the chat.
            if(row.kind=="pot")continue
            // A message removed for everyone - by its author; in a direct chat by either side; in a group by
            // its owner or an administrator. Applied after every row is read (it may come before its target).
            if(row.kind=="remove") {
                val author=row.targetAuthor ?: continue;val logical=row.targetLogicalId ?: continue
                if(row.sender==author || !group || counts(row,moderators))removed.add("$author:$logical")
                continue
            }
            if(row.kind=="clear") {
                if(!group || byId.containsKey(row.id) || !counts(row,clearers))continue
                // What came to this phone before it goes (review 2026-10-25: never by the senders' own clocks); the latest
                // clear says so where it stands, the earlier ones go with what they cleared.
                clearedBefore=minOf(row.before ?: 0L,row.ts);clearAt=messages.size
                if(texts.cleared.isNotEmpty()) { val m=FoldedMessage(row.id,row.sender,row.ts,0,texts.cleared,notice=true,noticeKind="cleared");byId[row.id]=m;messages.add(m);clearNotice=row.id }
                continue
            }
            // Pins, decided after every row is read (their order here is not their
            // time). In a group only its moderators pin, a decision kept as removals are (review 2026-11-23); a pin dated
            // more than PIN_SKEW_MS ahead is ignored - it could never be replaced.
            if(row.kind=="pin") {
                val author=row.targetAuthor ?: continue;val logical=row.targetLogicalId ?: continue
                if(row.ts>now+PIN_SKEW_MS || (group && !counts(row,moderators)))continue
                pins.add(Triple(row.ts,"$author:$logical",row.pinned==true))
                continue
            }
            // A change of the chat's time, said where it stands; it
            // applies to the messages written after it. In a group only its moderators set it (kept as removals are); one
            // dated more than PIN_SKEW_MS ahead is ignored, as a pin.
            if(row.kind=="ttl") {
                val seconds=row.ttl ?: continue
                if(byId.containsKey(row.id) || row.ts>now+PIN_SKEW_MS || (group && !counts(row,moderators)))continue
                ttls.add(Triple(place,row.ts,seconds))
                val words=texts.ttl(row.sender==me,seconds)
                if(words.isNotEmpty()) { val m=FoldedMessage(row.id,row.sender,row.ts,0,words,notice=true,service=true,noticeKind="ttl");byId[row.id]=m;messages.add(m) }
                continue
            }
            if(row.kind=="reaction") {
                val target=row.targetAuthor+":"+row.targetLogicalId;val pair=row.sender+"\n"+target
                val old=reactionByPair[pair]
                // The author's time decides; on a tie the row stored later wins.
                if(old==null || row.ts>=old.ts)reactionByPair[pair]=Reaction(row.ts,target,row.sender,row.emoji.orEmpty())
                continue
            }
            if(row.revision==0L) {
                if(byId.containsKey(row.id))continue
                if(row.kind=="call" && row.callId!=null && !callsShown.add(row.sender+"\n"+row.callId))continue
                if(row.kind=="media" && !accepts(row.sender,if(row.mediaKind=="voice")"voice" else "media"))continue
                val m=when(row.kind) {
                    "call" -> {
                        val out=row.sender==me
                        val outcome=if(!out && row.outcome=="cancelled")"missed" else row.outcome.orEmpty()
                        val seconds=if(outcome=="answered")((row.durationMs ?: 0L)/1000L).toInt() else null
                        val direction=if(out)"out" else "in"
                        FoldedMessage(row.id,row.sender,row.ts,0,texts.call(direction,outcome,seconds),notice=true,isCall=true,
                            callDirection=direction,callOutcome=outcome,callSeconds=seconds,noticeKind="call")
                    }
                    "gift" -> FoldedMessage(row.id,row.sender,row.ts,0,texts.gift(row.giftAsset.orEmpty(),row.giftAmount.orEmpty()),notice=true,isGift=true,
                        noticeKind="gift",giftAsset=row.giftAsset.orEmpty(),giftAmount=row.giftAmount.orEmpty())
                    else -> FoldedMessage(row.id,row.sender,row.ts,0,
                        text=when(row.kind) { "text" -> row.text;"media" -> row.caption ?: "";"unreadable" -> texts.unreadable;"group-invite" -> texts.groupInvite;else -> texts.unsupported },
                        notice=row.kind!="text" && row.kind!="media",
                        mediaKind=if(row.kind=="media")row.mediaKind else null,
                        mediaId=if(row.kind=="media")row.mediaId else null,mediaKey=if(row.kind=="media")row.mediaKey else null,
                        mediaWidth=row.mediaWidth,mediaHeight=row.mediaHeight,mediaThumb=if(row.kind=="media")row.mediaThumb else null,
                        attachment=if(row.kind=="media")row.attachment else null,
                        replyAuthor=row.replyAuthor,replyText=row.replyQuote,
                        replyId=if(row.replyAuthor!=null)row.replyAuthor+":"+row.replyLogicalId else null,
                        forwardedFrom=row.forwardAuthor,mentions=row.mentions?.toList(),isInvite=row.kind=="group-invite",
                        inviteGroup=row.inviteGroup,inviteId=row.inviteId,mediaJson=if(row.kind=="media")row.mediaJson else null,
                        noticeKind=when(row.kind) { "text","media" -> null;"unreadable" -> "unreadable";"group-invite" -> "invite";else -> "unsupported" })
                }
                byId[row.id]=m;messages.add(m);arrived[row.id]=place;continue
            }
            revisions.getOrPut(row.id) { ArrayList() }.add(row)
        }
        for((id,list) in revisions) {
            val m=byId[id] ?: continue // The original has not arrived (or is left out): wait for it.
            if(m.service)continue // an auto-delete notice is never edited or deleted away (review 2026-11-23: a silent change)
            for(row in list)m.revision=maxOf(m.revision,row.revision)
            if(list.any { it.kind=="deleted" }) { m.deleted=true;m.text=null;m.mediaKind=null;m.attachment=null;continue }
            if(m.notice)continue
            var best:NativeRow?=null
            for(row in list) {
                if(row.kind=="text" && (row.ts-m.ts>EDIT_WINDOW_MS || row.ts<m.ts))continue
                val b=best
                if(b==null || row.revision>b.revision ||
                    row.revision==b.revision && (row.ts>b.ts || row.ts==b.ts && (row.text ?: "")>(b.text ?: "")))best=row
            }
            val b=best
            if(b?.kind=="text") { m.text=b.text;m.editedAt=b.ts }
            else if(b!=null) { m.text=texts.unsupported;m.notice=true;m.noticeKind="unsupported";m.mediaKind=null;m.attachment=null }
        }
        for(id in removed)byId[id]?.let { m -> if(!m.notice || m.isCall || m.isGift) { m.deleted=true;m.text=null;m.mediaKind=null;m.attachment=null } }
        if(clearAt>0) { val gone=messages.subList(0,clearAt).filter { it.id!=clearNotice }.mapTo(HashSet()) { it.id };messages.removeAll { it.id in gone } }
        val reactions=LinkedHashMap<String,MutableMap<String,String>>()
        for(r in reactionByPair.values) {
            if(r.emoji.isEmpty())continue
            val target=byId[r.target] ?: continue
            if(target.deleted)continue
            reactions.getOrPut(r.target) { LinkedHashMap() }[r.sender]=r.emoji
        }
        // The latest pin is shown unless that same message was unpinned at its time or later (an unpin of another message
        // changes nothing).
        val latest=pins.filter { it.third }.maxByOrNull { it.first }
        val pinned=latest?.takeIf { p -> pins.none { !it.third && it.second==p.second && it.first>=p.first } }?.second
            ?.takeIf { id -> byId[id]?.let { !it.deleted } ?: false }
        // Auto-delete: a message goes that long after it was written when the chat's time was set before it came to this phone
        // (arrival order alone: the times are the authors' own - a change dated back never reaches what came here before it,
        // a message dated back is not kept out of it, review 2026-11-23). Notices stay: the changes, calls, gifts (the record
        // of a transfer). Decided again at every fold, never kept (a wrong clock must not take anything for good).
        val expired=ArrayList<String>()
        if(ttls.isNotEmpty()) messages.removeAll { m ->
            if(m.notice)return@removeAll false
            val at=arrived[m.id] ?: return@removeAll false
            val seconds=ttls.lastOrNull { it.first<at }?.third ?: 0L
            (seconds>0L && m.ts+seconds*1000L<=now).also { if(it)expired.add(m.id) }
        }
        // A reply keeps no quote of a message that went.
        if(expired.isNotEmpty()) { val gone=expired.toHashSet()
            for(i in messages.indices) { val m=messages[i];if(m.replyId!=null && m.replyId in gone)messages[i]=m.copy(replyText=null) } }
        val ttlNow=ttls.lastOrNull()?.third ?: 0L
        return Result(messages,reactions,readUpTo,clearedBefore,decided.filterKeys { it !in kept },
            pinned?.takeIf { it !in expired },ttlNow,expired,ttls.maxOfOrNull { it.third } ?: 0L)
    }
}
