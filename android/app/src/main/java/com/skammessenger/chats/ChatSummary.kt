package com.skammessenger.chats

/** The chat list line of one chat (public/js/native-chat-summary.js, natively): its latest message not deleted and how
 * many messages this device has not seen yet, from the tail of its history and this device's marks. Pure. */
internal object ChatSummary {
    /** [nothing]: not one message to show (S23 2026-11-20: an inviter's direct line held only the hidden group invitation). */
    /** [readUpTo]: this account's own read marker in a direct chat (its other phones'); [ttl]: the longest auto-delete time
     * its history ever set, in seconds (0: never; messages may go by the clock) - what a line kept in the vault needs to
     * move on by itself (ChatLines.step). */
    data class Line(val last:FoldedMessage?,val unread:Int,val mentioned:Boolean,val more:Boolean,val nothing:Boolean=false,
                    val readUpTo:Long=0L,val ttl:Long=0L)

    /** A direct chat. Seen = max(this device's seen, cleared, this account's read marker); writing (not a call) means what
     * came before was seen; a call counts only when missed. [more]: the tail was full and all of it unread. */
    fun direct(rows:List<NativeRow>,peer:String,me:String,seen:Long,cleared:Long,texts:FoldTexts,limit:Int,
               accepts:(String,String)->Boolean={ _,_ -> true },hidden:Set<String> = emptySet()):Line {
        val folded=NativeRowFold.fold(rows,texts,me,accepts=accepts)
        val messages=folded.messages.filter { it.ts>cleared && it.id !in hidden }
        val threshold=maxOf(seen,cleared,folded.readUpTo[me] ?: 0L)
        var after=0
        messages.forEachIndexed { i,m -> if(m.sender==me && !m.isCall)after=i+1 }
        val unread=messages.drop(after).count { it.sender==peer && !it.deleted && it.ts>threshold && (!it.isCall || it.callOutcome=="missed") }
        val start=folded.messages.any { (it.sender==me && !it.isCall) || it.ts<=threshold }
        return Line(messages.lastOrNull { !it.deleted },unread,false,unread>0 && rows.size>=limit && !start,messages.isEmpty(),
            folded.readUpTo[me] ?: 0L,folded.ttlMax)
    }
    /** A group: the other members' messages after this device's marks and its own latest message; whether one tags it. */
    fun group(rows:List<NativeRow>,me:String,seen:Long,cleared:Long,texts:FoldTexts,limit:Int,moderators:Set<String> = emptySet(),
              hidden:Set<String> = emptySet(),kept:Map<String,Boolean> = emptyMap()):Line {
        val folded=NativeRowFold.fold(rows,texts,me,group=true,moderators=moderators,kept=kept)
        val messages=folded.messages.filter { it.ts>cleared && it.id !in hidden };val threshold=maxOf(seen,cleared)
        var after=0
        messages.forEachIndexed { i,m -> if(m.sender==me)after=i+1 }
        val fresh=messages.drop(after).filter { it.sender!=me && !it.deleted && it.ts>threshold }
        val start=folded.messages.any { it.sender==me || it.ts<=threshold }
        return Line(messages.lastOrNull { !it.deleted },fresh.size,fresh.any { it.mentions?.contains(me)==true },fresh.isNotEmpty() && rows.size>=limit && !start,
            ttl=folded.ttlMax)
    }
    /** The preview (public/js/messages.js previewText for a V2 message): «Сообщение удалено», or «Вы: » / the author in a
     * group, then the text (an attachment's name first) on one line, at most 60 characters. */
    /** [nade]: a group's grenade said by its name (ChatNades.label), null for any other message. */
    fun preview(m:FoldedMessage,me:String,group:Boolean,you:String,author:(String)->String,media:(String)->String,deleted:String,
        nade:((FoldedMessage)->String?)?=null):String {
        if(m.deleted)return deleted
        // A resource drops its trailing space («You: » came out «You:Voice message»): one space here.
        val who=if(m.sender==me && !m.isCall)(if(you.isBlank())"" else you.trimEnd()+" ") else if(group)author(m.sender)+": " else ""
        // A shared contact (ContactShare): its mark and name, not the link.
        val body=m.mediaKind?.let { kind -> media(kind)+(if(!m.text.isNullOrEmpty())": "+m.text else "") } ?: nade?.invoke(m)
            ?: ContactShare.preview(m.text) ?: m.text.orEmpty()
        val line=body.replace('\n',' ')
        val cps=line.codePoints().limit(61).toArray()
        // A longer text ends in «…» (UI audit 2026-10-31: «…so no transfe» was cut mid-word with nothing to show it).
        return who+if(cps.size>60)String(cps,0,60).trimEnd()+"…" else String(cps,0,cps.size)
    }
}
