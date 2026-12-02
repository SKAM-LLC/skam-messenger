package com.skammessenger.chats

import org.json.JSONArray
import org.json.JSONObject

/** «S.K.A.M — system», this phone's own read-only chat. Its messages are written here only
 * (never sent or received), in the account's vault settings under "nk_system" (a native key the page never sees). A link
 * message holds its code while the session may still use it; once the session ends the code is dropped and only the outcome
 * stays. Pure (JVM-tested). */
internal object SystemChat {
    const val KEY="system"
    const val NAME="S.K.A.M — system"
    const val SETTING="nk_system"
    private const val MAX=30
    /** THANKS: the thanks after a frame bought in Google Play. DELETE: the server's one-time code that deletes the account
     * on the site (server/deletion-requests.js), DELETE_ENDED once it no longer works. */
    enum class State { WAITING, DONE, REFUSED, ENDED, THANKS, DELETE, DELETE_ENDED }
    private fun coded(s:State)=s==State.WAITING || s==State.DELETE
    private fun over(s:State)=if(s==State.DELETE)State.DELETE_ENDED else State.ENDED
    data class Message(val id:String,val ts:Long,val code:String?,val until:Long,val state:State)

    fun of(raw:Any?):List<Message> {
        val a=raw as? JSONArray ?: return emptyList()
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.mapNotNull { o ->
            val id=o.optString("id").takeIf { it.matches(Regex("^[A-Za-z0-9_-]{1,32}$")) } ?: return@mapNotNull null
            val state=runCatching { State.valueOf(o.optString("state")) }.getOrNull() ?: return@mapNotNull null
            val code=o.optString("code").takeIf { coded(state) && it.matches(Regex("^[0-9]{6}$")) }
            Message(id,o.optLong("ts"),code,o.optLong("until"),if(coded(state) && code==null)over(state) else state)
        }.sortedBy { it.ts }.takeLast(MAX)
    }
    fun json(list:List<Message>):JSONArray = JSONArray().apply {
        list.takeLast(MAX).forEach { m -> put(JSONObject().put("id",m.id).put("ts",m.ts).put("until",m.until).put("state",m.state.name)
            .apply { if(coded(m.state) && m.code!=null)put("code",m.code) }) }
    }
    fun added(list:List<Message>,m:Message)=(list.filter { it.id!=m.id }+m).sortedBy { it.ts }.takeLast(MAX)
    /** The session [id] is over: its code goes, its outcome stays. */
    fun ended(list:List<Message>,id:String,state:State)=list.map { if(it.id==id && it.state==State.WAITING)it.copy(code=null,state=state) else it }
    /** A code past its time is no code any more (a session the app could not finish, e.g. it was closed). */
    fun current(list:List<Message>,now:Long)=list.map { if(coded(it.state) && now>it.until)it.copy(code=null,state=over(it.state)) else it }
}
