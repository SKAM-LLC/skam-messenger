package com.skammessenger.chats

import org.json.JSONArray
import org.json.JSONObject

/** This account's choice of who may send it what (incoming-policy.js / incoming-privacy.js, natively): for messages, photos
 * and files ("media") and voice messages, each "all", "mutual" (mutual contacts only) or "none". The server refuses messages
 * itself, but it cannot see what an end-to-end message carries, so photos, files and voice from someone not allowed are left
 * out where they are shown (NativeRowFold accepts). Pure. */
internal class IncomingPolicy(val messages:String,val media:String,val voice:String,val mutual:Set<String>) {
    companion object {
        private val VALUES=setOf("all","mutual","none")
        private val KEY=Regex("^[A-Za-z0-9_-]{43}$")
        /** The server's privacy_state ({policy:{messages, media, voice}, mutual:[accounts]}), or null when it is not one. */
        fun parse(o:JSONObject?):IncomingPolicy? {
            val p=o?.optJSONObject("policy") ?: return null
            val m=p.optString("messages");val media=p.optString("media");val voice=p.optString("voice")
            if(m !in VALUES || media !in VALUES || voice !in VALUES)return null
            val a=o.optJSONArray("mutual") ?: return null
            if(a.length()>100_000)return null
            val mutual=HashSet<String>()
            for(i in 0 until a.length()) { val s=a.opt(i) as? String ?: return null;if(!KEY.matches(s))return null;mutual.add(s) }
            return IncomingPolicy(m,media,voice,mutual)
        }
    }
    private fun allows(value:String,peer:String)=value=="all" || (value=="mutual" && peer in mutual)
    /** Whether [peer] may send this account [kind]: "message", "media" or "voice" (allowsIncoming). */
    fun accepts(peer:String,kind:String)=allows(messages,peer) && (kind=="message" || allows(if(kind=="voice")voice else media,peer))
    /** The same choice as the server's reply shape, to keep (and read back with [parse]). */
    fun toJson():JSONObject=JSONObject().put("policy",JSONObject().put("messages",messages).put("media",media).put("voice",voice))
        .put("mutual",JSONArray().also { a -> mutual.sorted().forEach { a.put(it) } })
}
