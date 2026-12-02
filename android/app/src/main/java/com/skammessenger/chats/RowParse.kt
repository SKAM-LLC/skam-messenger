package com.skammessenger.chats

import org.json.JSONArray
import org.json.JSONObject

/** A stored row in the page's wire format (NativeDmBridgeWire.page / groupPage / tails) as the fold's row. */
internal object RowParse {
    fun row(o:JSONObject):NativeRow? {
        val id=o.optString("id").takeIf { it.isNotEmpty() } ?: return null
        // An automatic join (or the account's own invitation) is no message of the chat (GroupJoin).
        if(InviteVisibility.hidden(o.optString("kind"),o.optString("sender"),o.optLong("ts"),o.optLong("group")))return null
        fun str(k:String)=if(o.has(k) && !o.isNull(k))o.optString(k) else null
        val reply=o.optJSONObject("reply");val forward=o.optJSONObject("forward");val target=o.optJSONObject("target")
        val media=o.optJSONObject("media")
        val mentions=o.optJSONArray("mentions")?.let { a -> List(a.length()) { a.optString(it) } }
        // A photo, or an album's first photo: what the native chat previews.
        val photo=media?.let { m -> if(m.optString("kind")=="album")m.optJSONArray("items")?.optJSONObject(0) else if(m.optString("kind")=="photo" || m.optString("kind")=="gif")m else null }
        val attachment=media?.takeIf { it.optString("kind")=="voice" || it.optString("kind")=="file" }?.let { m ->
            val fileId=m.optString("id");val key=m.optString("key")
            if(fileId.isEmpty() || key.isEmpty())null
            else ChatAttachment(m.optString("kind"),fileId,key,m.optString("mime"),m.optString("name").takeIf { m.has("name") && it.isNotEmpty() },
                m.optLong("bytes"),if(m.has("durationMs"))m.optLong("durationMs") else null,
                m.optJSONArray("waveform")?.let { a -> List(a.length()) { a.optInt(it).coerceIn(0,255) } })
        }
        return NativeRow(id,o.optString("sender"),o.optLong("ts"),o.optLong("revision"),o.optString("kind"),
            text=str("text"),caption=str("caption"),mediaKind=media?.optString("kind"),
            mediaId=photo?.optString("id")?.takeIf { it.isNotEmpty() },mediaKey=photo?.optString("key")?.takeIf { it.isNotEmpty() },
            mediaWidth=photo?.optInt("width") ?: 0,mediaHeight=photo?.optInt("height") ?: 0,
            mediaThumb=photo?.optString("thumb")?.takeIf { it.isNotEmpty() },attachment=attachment,
            replyAuthor=reply?.optString("author"),replyLogicalId=reply?.optString("logicalId"),replyQuote=reply?.optString("quote"),
            forwardAuthor=forward?.optString("author"),mentions=mentions,targetAuthor=target?.optString("author"),targetLogicalId=target?.optString("logicalId"),
            emoji=str("emoji"),pinned=if(o.optString("kind")=="pin" && o.opt("pinned") is Boolean)o.optBoolean("pinned") else null,
            ttl=if(o.optString("kind")=="ttl" && o.opt("seconds") is Number)o.optLong("seconds") else null,upTo=if(o.has("upTo"))o.optLong("upTo") else null,callId=str("callId"),outcome=str("outcome"),
            durationMs=if(o.has("durationMs"))o.optLong("durationMs") else null,giftAsset=str("asset"),giftAmount=str("amount"),
            inviteGroup=if(o.optString("kind")=="group-invite" && o.optLong("group")>0)o.optLong("group") else null,
            inviteId=if(o.optString("kind")=="group-invite")str("invitationId") else null,mediaJson=media?.toString(),
            before=if(o.optString("kind")=="clear" && o.has("before"))o.optLong("before") else null)
    }
    fun rows(a:JSONArray?):List<NativeRow> { if(a==null)return emptyList();return (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(::row) } }
}
