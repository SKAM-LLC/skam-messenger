package com.skammessenger.chats

/** The in-chat message search (NativeChatView): what matches a query and where in a text it is marked. Letter case is ignored
 * character by character in place (never on a lowercased copy), so a marked range always lies on the shown text itself. */
internal object ChatSearch {
    fun hits(text:CharSequence?,query:String):Boolean = query.isNotEmpty() && text!=null && text.toString().contains(query,ignoreCase=true)
    /** The places of [query] in [text], one after another without overlaps (start inclusive, end exclusive). */
    fun ranges(text:CharSequence,query:String):List<IntRange> {
        if(query.isEmpty())return emptyList()
        val s=text.toString();val out=ArrayList<IntRange>();var i=0
        while(i<=s.length-query.length) {
            if(s.regionMatches(i,query,0,query.length,ignoreCase=true)) { out.add(i until i+query.length);i+=query.length } else i++
        }
        return out
    }
    /** The bubbles' keys that match, oldest first: the text, a file's name or a reply's quote; a deleted message never. */
    fun matches(lines:List<ChatLine>,query:String):List<String> =
        if(query.isEmpty())emptyList() else lines.filterIsInstance<ChatLine.Bubble>()
            .filter { !it.deleted && (hits(it.text,query) || hits(it.attachment?.title,query) || hits(it.replyQuote,query)) }.map { it.key }
}
