package com.skammessenger.chats

import org.json.JSONObject

/** An invitation that adds the account by itself shows no card - the group just appears in the list, and its
 * chat says who added the account. The same rules as public/js/group-join.js (joinsAutomatically, inviteHidden), from the
 * account's settings kept in its vault (sm_group_join, sm_group_added_by: the page's localStorage values as text). Pure. */
internal object GroupJoin {
    data class Mode(val mode:String,val since:Long)
    /** sm_group_join: absent = automatic since 0; unreadable or unknown = by invitation (never joins by itself). */
    fun mode(settings:JSONObject?):Mode {
        if(settings==null || !settings.has("sm_group_join"))return Mode("auto",0)
        val v=runCatching { JSONObject(settings.optString("sm_group_join")) }.getOrNull() ?: return Mode("invite",0)
        val m=v.optString("mode");val since=v.opt("since")
        return if((m=="auto" || m=="contacts") && since is Number && since.toLong()>=0 && since.toDouble()==since.toLong().toDouble()) Mode(m,since.toLong())
            else Mode("invite",0)
    }
    fun joinsAutomatically(mode:Mode,ts:Long,isContact:Boolean)=ts>=mode.since && (mode.mode=="auto" || (mode.mode=="contacts" && isContact))
    /** Whether a direct chat leaves out an invitation row of [sender] made at [ts]: this account's own, or an automatic one. */
    fun hidden(mode:Mode,me:String,sender:String,ts:Long,isContact:(String)->Boolean,asked:Boolean=false)=sender==me || asked || joinsAutomatically(mode,ts,isContact(sender))
    /** When this account asked to join [group] by an invite link (sm_group_requested, group-join.js requestedAt): within the
     * request's 7 days (and not ahead of this phone by more than 5 minutes), else null. */
    fun requestedAt(settings:JSONObject?,group:Long,now:Long):Long? {
        val all=runCatching { JSONObject(settings?.optString("sm_group_requested") ?: return null) }.getOrNull() ?: return null
        val at=all.opt(group.toString()) as? Number ?: return null
        val v=at.toLong()
        return if(at.toDouble()==v.toDouble() && v>now-7*86400_000L && v<=now+300_000L)v else null
    }
    /** Whether the invitation of [group] from [sender] made at [ts] is accepted without a tap (native-group-invite.js
     * autoAcceptNativeInvites): one of a group this account asked to join by a link whatever its date or the mode, else the
     * mode's own rule; never one dated more than 5 minutes ahead of this phone. */
    fun acceptsAutomatically(mode:Mode,asked:Long?,ts:Long,now:Long,isContact:Boolean)=
        ts<=now+300_000L && (asked!=null || (mode.mode!="invite" && joinsAutomatically(mode,ts,isContact)))
    /** Who added this account to [group] and when (sm_group_added_by), or null. */
    fun addedBy(settings:JSONObject?,group:Long):Pair<String,Long>? {
        val all=runCatching { JSONObject(settings?.optString("sm_group_added_by") ?: return null) }.getOrNull() ?: return null
        val e=all.optJSONObject(group.toString()) ?: return null
        val by=e.optString("by").takeIf { Regex("^[A-Za-z0-9_-]{43}$").matches(it) } ?: return null
        return by to e.optLong("at")
    }
}

/** Which invitation rows the native screens leave out, for the account open now (NativeTextPlugin sets it; null: none). */
internal object InviteVisibility {
    /** (sender, ts, group: 0 when the row names none) -> hidden. */
    @Volatile var rule:((sender:String,ts:Long,group:Long)->Boolean)?=null
    fun hidden(kind:String,sender:String,ts:Long,group:Long=0)=kind=="group-invite" && rule?.let { r -> runCatching { r(sender,ts,group) }.getOrDefault(false) }==true
}
