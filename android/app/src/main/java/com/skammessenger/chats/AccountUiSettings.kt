package com.skammessenger.chats

import org.json.JSONObject

/**
 * A V2 account's interface settings as its vault keeps them:
 * one JSON object of the page's localStorage keys to their raw string values. Read here with the page's defaults, and written
 * by the page's rules - only its keys, at most 1 MiB (old handwriting fonts are left out first), a choice saved at once
 * ([immediate]), one key at a time ([changed]). Pure; the vault read and write are the caller's (NativeDmTextGateway
 * uiSettingsText / putUiSettings).
 */
internal class AccountUiSettings private constructor(private val values:JSONObject) {
    companion object {
        val KEYS=setOf("sm_text_scale","sm_lang","sm_notif_settings","sm_snooze_until","sm_chat_appearance","sm_fonts","sm_active_font",
            "sm_screen_protect","sm_send_receipts","sm_keep_media","sm_group_join","sm_wallet_phrase","sm_duress","sm_peer_frames",
            "sm_group_added_by","sm_group_requested","sm_error_reports","sm_auto_media",
            // "1" once the chats' call marks are built (NativeTextPlugin.callEntries).
            "sm_call_index")
        /** Saved at once by the page (a lock right after the choice never loses it). */
        val IMMEDIATE=setOf("sm_group_join","sm_send_receipts","sm_screen_protect","sm_keep_media","sm_auto_media","sm_wallet_phrase","sm_duress","sm_group_requested")
        /** NativeUiSettings.MAX_SETTINGS. */
        const val MAX_BYTES=1024*1024
        /** The vault's text (null or unreadable: no settings yet - every default). Keys the page does not keep are dropped. */
        fun of(text:String?):AccountUiSettings {
            val o=runCatching { JSONObject(text ?: "{}") }.getOrNull() ?: JSONObject()
            val kept=JSONObject()
            for(k in o.keys().asSequence().toList()) if(k in KEYS) (o.opt(k) as? String)?.let { kept.put(k,it) }
            return AccountUiSettings(kept)
        }
        fun immediate(key:String)=key in IMMEDIATE
        /** sm_group_join's raw value as the page's group-join.js groupJoinMode reads it: unset "auto"; {mode:"auto"|"contacts",
         * since: a whole number ≥ 0} that mode; anything else "invite". */
        fun groupJoinOf(raw:String?):String {
            if(raw==null)return "auto"
            val o=runCatching { org.json.JSONTokener(raw).nextValue() as? JSONObject }.getOrNull() ?: return "invite"
            val mode=o.opt("mode") as? String;val since=o.opt("since")
            val whole=(since is Int && since>=0) || (since is Long && since in 0..9_007_199_254_740_991L)
            return if((mode=="auto" || mode=="contacts") && whole)mode else "invite"
        }
        /** The raw value for choosing [mode] at [now] (group-join.js setGroupJoinMode): the same one when it is in force already. */
        fun groupJoinChoice(raw:String?,mode:String,now:Long):String? = when {
            groupJoinOf(raw)==mode -> raw
            mode=="invite" -> JSONObject().put("mode","invite").toString()
            else -> JSONObject().put("mode",mode).put("since",now).toString()
        }
        /** The vault's whole [text] with [key] set to [value] (null removes it). Every other entry stays as it is, this side's
         * own "nk_…" keys too (review 2026-11-03: a text rebuilt from [of] lost the owner's group-link secrets). Null when
         * [key] is not the page's. Over [MAX_BYTES] the old handwriting fonts go first, as the page's snapshot does. */
        fun changed(text:String?,key:String,value:String?):String? {
            if(key !in KEYS)return null
            val next=runCatching { JSONObject(text ?: "{}") }.getOrNull() ?: JSONObject()
            if(value==null)next.remove(key) else next.put(key,value)
            var out=next.toString()
            if(out.toByteArray(Charsets.UTF_8).size>MAX_BYTES) { next.remove("sm_fonts");next.remove("sm_active_font");out=next.toString() }
            return out
        }
        /** sm_notif_settings ([old], its raw value) with one choice changed ("showContent", "msgSound", "callSound"), in the
         * page's shape (notifications.js saveNotifSettings: all three); null for another name. */
        fun notificationChoice(old:String?,name:String,on:Boolean):String? {
            if(name !in setOf("showContent","msgSound","callSound"))return null
            val n=old?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
            for(k in listOf("showContent","msgSound","callSound"))if(!n.has(k))n.put(k,true)
            return n.put(name,on).toString()
        }
    }
    fun raw(key:String):String?=values.opt(key) as? String
    private fun json(key:String):Any?=raw(key)?.let { runCatching { org.json.JSONTokener(it).nextValue() }.getOrNull() }

    /** sm_notif_settings: {showContent, msgSound, callSound}, each on unless turned off. */
    fun showContent()=(json("sm_notif_settings") as? JSONObject)?.optBoolean("showContent",true) ?: true
    fun messageSound()=(json("sm_notif_settings") as? JSONObject)?.optBoolean("msgSound",true) ?: true
    fun callSound()=(json("sm_notif_settings") as? JSONObject)?.optBoolean("callSound",true) ?: true
    /** sm_send_receipts: on when unset or unreadable, otherwise only a JSON true (account-settings.js read(...) === true). */
    /** Always on. */
    fun sendReceipts():Boolean=true
    /** sm_snooze_until: null (off), -1 (until turned on) or until that ms. */
    fun snoozeUntil():Long?=(json("sm_snooze_until") as? Number)?.toLong()
    /** sm_keep_media: on unless "0". */
    fun keepMedia()=raw("sm_keep_media")?.trim()?.trim('"')!="0"
    /** sm_auto_media: photos and voice messages downloaded by themselves, on unless "0". */
    fun autoMedia()=raw("sm_auto_media")?.trim()?.trim('"')!="0"
    /** sm_group_join: how this account is added to groups ([groupJoinOf]). */
    fun groupJoin()=groupJoinOf(raw("sm_group_join"))
    /** sm_screen_protect: screenshots allowed unless "1". */
    fun screenshots()=raw("sm_screen_protect")!="1"
    /** sm_text_scale: 0.7..2, 1 when unset or unreadable. */
    fun textScale()=raw("sm_text_scale")?.toDoubleOrNull()?.takeIf { it.isFinite() && it>0 }?.coerceIn(.7,2.0) ?: 1.0

    override fun toString()=values.toString()
}
