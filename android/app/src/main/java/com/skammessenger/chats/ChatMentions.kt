package com.skammessenger.chats

/** Mentions in a group (public/js/mentions.js, natively). The text shows @handle (or @Name without a handle); the message
 * carries the tagged members' keys. A member's token is the handle, otherwise the first word of the name the person chose
 * (never this account's private nickname: the text goes to every member), otherwise the key's first 8 characters. Pure. */
internal object ChatMentions {
    const val MAX=20
    data class Member(val account:String,val handle:String?,val name:String?)
    data class Candidate(val account:String,val name:String,val handle:String?,val token:String)
    private val TAG=Regex("(^|[^\\p{L}\\p{N}_@])@([\\p{L}\\p{N}_.-]{1,32})")
    private val TYPING=Regex("(^|\\s)@([\\p{L}\\p{N}_.-]{0,32})$")
    private val NOT_TOKEN=Regex("[^\\p{L}\\p{N}_.-]")

    fun token(m:Member):String {
        m.handle?.takeIf { it.isNotEmpty() }?.let { return it }
        val word=(m.name ?: "").trim().split(Regex("\\s+")).firstOrNull().orEmpty().replace(NOT_TOKEN,"")
        return word.ifEmpty { m.account.take(8) }
    }
    /** The members (not [me]) tagged in [text], in the order they appear, at most [MAX]. */
    fun collect(text:String,members:List<Member>,me:String):List<String> {
        val byToken=LinkedHashMap<String,String>()
        for(m in members) {
            if(m.account==me)continue
            m.handle?.takeIf { it.isNotEmpty() }?.let { byToken[it.lowercase()]=m.account }
            val t=token(m).lowercase();if(!byToken.containsKey(t))byToken[t]=m.account
        }
        val found=ArrayList<String>()
        for(match in TAG.findAll(text)) {
            val account=byToken[match.groupValues[2].lowercase().trimEnd('.','-')] ?: continue
            if(account !in found)found.add(account)
            if(found.size>=MAX)break
        }
        return found
    }
    /** The query being typed after "@" just before the cursor, or null. */
    fun typing(before:String):String? = TYPING.find(before)?.groupValues?.get(2)
    /** Members (not [me]) whose handle or name starts with [query], best first, at most [limit]. */
    fun candidates(query:String,members:List<Member>,me:String,limit:Int=6):List<Candidate> {
        val q=query.lowercase()
        return members.filter { it.account!=me }.mapNotNull { m ->
            val handle=m.handle.orEmpty();val name=m.name?.takeIf { it.isNotBlank() } ?: m.account.take(8);val t=token(m)
            val rank=when {
                q.isEmpty() -> 1
                handle.lowercase().startsWith(q) -> 0
                name.lowercase().startsWith(q) || t.lowercase().startsWith(q) -> 1
                name.lowercase().split(Regex("\\s+")).any { it.startsWith(q) } -> 2
                else -> return@mapNotNull null
            }
            rank to Candidate(m.account,name,m.handle?.takeIf { it.isNotEmpty() },t)
        }.sortedWith(compareBy<Pair<Int,Candidate>> { it.first }.thenBy { it.second.name.lowercase() }).take(limit).map { it.second }
    }
    /** Where the @tokens of [mentions] sit in [text] (start, end exclusive, account), to colour them. */
    fun spans(text:String,mentions:List<String>,members:List<Member>):List<Triple<Int,Int,String>> {
        if(mentions.isEmpty())return emptyList()
        val tokens=HashMap<String,String>()
        for(account in mentions) {
            val m=members.firstOrNull { it.account==account } ?: Member(account,null,null)
            m.handle?.takeIf { it.isNotEmpty() }?.let { tokens[it.lowercase()]=account }
            tokens[token(m).lowercase()]=account
        }
        return TAG.findAll(text).mapNotNull { match ->
            val word=match.groupValues[2].trimEnd('.','-');val account=tokens[word.lowercase()] ?: return@mapNotNull null
            val start=match.range.first+match.groupValues[1].length
            Triple(start,start+1+word.length,account)
        }.toList()
    }
}
