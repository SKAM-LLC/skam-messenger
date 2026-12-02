package com.skammessenger.chats

/**
 * A message's text as the page presents it (public/js/message-presentation.js): the links in it (UI audit S3-04) and a
 * message of one to three emoji shown large without its bubble (S3-15). Pure, so it runs on the JVM tests too.
 */
internal object MessageText {
    /** A link at [start] until [end] of the text: [href] opened, [host] named before a web one opens. */
    class Link(val start:Int,val end:Int,val href:String,val email:Boolean,val host:String)

    // linkSegments' pattern; the page's \b before a web address is the start or a non-[A-Za-z0-9_] character before it.
    // Any Unicode space ends an address, as \s does in JS and on Android (the JVM's \s alone is ASCII: review 2026-10-21).
    private val pattern=Regex("(?<![A-Za-z0-9_])(?:https?://|www\\.)[^\\s\u00A0\u1680\u2000-\u200B\u2028\u2029\u202F\u205F\u3000\uFEFF<>\"«»]+|[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*\\.[A-Za-z]{2,}",
        RegexOption.IGNORE_CASE)
    private const val TRAILING=".,!?;:'\"’”…"

    /** The links in [text]: trailing punctuation stays text, a closing bracket belongs to a link only when it opened one;
     * a web address without a dotted host is no link. */
    fun links(text:String):List<Link> {
        val out=ArrayList<Link>()
        for(match in pattern.findAll(text)) {
            var value=match.value
            while(value.isNotEmpty() && (value.last() in TRAILING || (value.endsWith(")") && value.count { it=='(' }<value.count { it==')' })))
                value=value.dropLast(1)
            if(value.isEmpty())continue
            val email=!Regex("^(?:https?://|www\\.)",RegexOption.IGNORE_CASE).containsMatchIn(value)
            val start=match.range.first
            if(email) { out.add(Link(start,start+value.length,"mailto:$value",true,value.substringAfter('@').lowercase()));continue }
            // A format character (bidi overrides and the like) could reorder what the person reads: no link then (review
            // 2026-10-21). The scheme is lower case, as the page's url.href (an intent's scheme matches case-sensitively).
            if(value.any { Character.getType(it)==Character.FORMAT.toInt() })continue
            val href=if(value.startsWith("www.",ignoreCase=true))"https://$value"
                else value.substringBefore("://").lowercase()+"://"+value.substringAfter("://")
            val host=hostOf(href) ?: continue
            if(!host.contains('.'))continue
            out.add(Link(start,start+value.length,href,false,host))
        }
        return out
    }
    /** The host a web address really opens (after any «user@» part, without the port), lower case; null when there is none. */
    fun hostOf(href:String):String? {
        val rest=href.substringAfter("://","").takeIf { it.isNotEmpty() } ?: return null
        val authority=rest.substring(0,rest.indexOfFirst { it=='/' || it=='?' || it=='#' || it=='\\' }.takeIf { it>=0 } ?: rest.length)
        val hostPort=authority.substringAfterLast('@')
        val host=(if(hostPort.startsWith("["))hostPort.substringBefore(']')+"]" else hostPort.substringBefore(':')).lowercase()
        if(host.isEmpty() || host.any { c -> c.isWhitespace() })return null
        // Named as the page's url.hostname does: punycode (review 2026-10-21: «аррӏе.com» in Cyrillic read as apple.com).
        // A host IDN refuses is no link.
        return if(host.startsWith("["))host else runCatching { java.net.IDN.toASCII(host,0).lowercase() }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /** 1..3 when [text] is only that many emoji (spaces between them aside), otherwise 0 (standaloneEmojiCount). */
    fun standaloneEmojiCount(text:String):Int {
        val value=text.trim()
        if(value.isEmpty() || value.length>100)return 0
        val cps=value.codePoints().toArray().filter { !Character.isWhitespace(it) }
        var i=0;var n=0
        fun mod(at:Int)=at<cps.size && (cps[at]==0xFE0F || cps[at] in 0x1F3FB..0x1F3FF)
        while(i<cps.size) {
            val cp=cps[i]
            when {
                regional(cp) -> { if(i+1>=cps.size || !regional(cps[i+1]))return 0;i+=2 }
                cp in 0x30..0x39 || cp==0x23 || cp==0x2A -> {
                    i++;if(i<cps.size && cps[i]==0xFE0F)i++
                    if(i>=cps.size || cps[i]!=0x20E3)return 0
                    i++
                }
                pictographic(cp) -> {
                    i++;if(mod(i))i++
                    while(i+1<cps.size && cps[i]==0x200D && pictographic(cps[i+1])) { i+=2;if(mod(i))i++ }
                }
                else -> return 0
            }
            if(++n>3)return 0
        }
        return n
    }
    /** Where the emoji of [text] are, as char ranges [start, end) - the
     * same grammar as [standaloneEmojiCount] (flags, keycaps, pictographs with their modifiers and ZWJ joins). */
    fun emojiRanges(text:String):List<IntRange> {
        if(text.isEmpty() || text.length>20000)return emptyList()
        val out=ArrayList<IntRange>()
        var i=0
        fun cpAt(at:Int)=if(at<text.length)Character.codePointAt(text,at) else -1
        fun next(at:Int)=at+Character.charCount(cpAt(at))
        fun mod(at:Int):Int { val c=cpAt(at);return if(c==0xFE0F || c in 0x1F3FB..0x1F3FF)next(at) else at }
        while(i<text.length) {
            val cp=cpAt(i);val start=i
            when {
                regional(cp) && regional(cpAt(next(i))) -> { i=next(next(i));out.add(start until i) }
                (cp in 0x30..0x39 || cp==0x23 || cp==0x2A) && run { var j=next(i);if(cpAt(j)==0xFE0F)j=next(j);cpAt(j)==0x20E3 } -> {
                    var j=next(i);if(cpAt(j)==0xFE0F)j=next(j);i=next(j);out.add(start until i) }
                pictographic(cp) -> {
                    i=mod(next(i))
                    while(cpAt(i)==0x200D && pictographic(cpAt(next(i)))) i=mod(next(next(i)))
                    out.add(start until i)
                }
                else -> i=next(i)
            }
        }
        return out
    }
    private fun regional(cp:Int)=cp in 0x1F1E6..0x1F1FF
    /** Extended_Pictographic, as far as a message's emoji go. */
    private fun pictographic(cp:Int):Boolean = when(cp) {
        0x00A9,0x00AE,0x203C,0x2049,0x2122,0x2139,0x2328,0x23CF,0x24C2,0x25B6,0x25C0,0x2B50,0x2B55,0x3030,0x303D,0x3297,0x3299 -> true
        in 0x2194..0x2199,in 0x21A9..0x21AA,in 0x231A..0x231B,in 0x23E9..0x23F3,in 0x23F8..0x23FA,in 0x25AA..0x25AB,in 0x25FB..0x25FE,
        in 0x2600..0x27BF,in 0x2934..0x2935,in 0x2B05..0x2B07,in 0x2B1B..0x2B1C,in 0x1FC00..0x1FFFD -> true
        in 0x1F000..0x1FAFF -> !regional(cp) && cp !in 0x1F3FB..0x1F3FF
        else -> false
    }
}
