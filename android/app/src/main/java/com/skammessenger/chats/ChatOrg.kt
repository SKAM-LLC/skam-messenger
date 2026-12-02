package com.skammessenger.chats

import org.json.JSONArray
import org.json.JSONObject

/** The chats this account pinned (in their order) and archived (when), as kept in its
 * encrypted settings («nk_chat_org»). Plain data; pinning moves a chat to the top, archiving takes it off the list. */
internal data class ChatOrg(val pinned:List<String> = emptyList(), val archived:Map<String,Long> = emptyMap()) {
    fun toJson():JSONObject = JSONObject().put("pinned",JSONArray(pinned))
        .put("archived",JSONObject().apply { for((k,at) in archived)put(k,at) })

    /** [key] after [action] ("pin", "unpin", "archive", "unarchive") at [now]: an archived chat is unpinned and a chat pinned
     * comes out of the archive, as in Telegram. */
    fun apply(key:String,action:String,now:Long):ChatOrg = when(action) {
        "pin" -> copy(pinned=listOf(key)+(pinned-key),archived=archived-key)
        "unpin" -> copy(pinned=pinned-key)
        "archive" -> copy(pinned=pinned-key,archived=archived+(key to now))
        "unarchive" -> copy(archived=archived-key)
        else -> this
    }

    companion object {
        private val KEY=Regex("^(dm:\\S{1,200}|group:[0-9]{1,19})$")
        /** Read leniently: unknown or malformed keys are dropped; at most 500 of each. */
        fun of(o:JSONObject?):ChatOrg {
            if(o==null)return ChatOrg()
            val pins=o.optJSONArray("pinned")?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf { k -> KEY.matches(k) } } }.orEmpty().distinct().take(500)
            val arch=o.optJSONObject("archived")?.let { a -> a.keys().asSequence().filter { KEY.matches(it) }.take(500).toList().associateWith { a.optLong(it) } }.orEmpty()
            return ChatOrg(pins,arch)
        }
    }
}
