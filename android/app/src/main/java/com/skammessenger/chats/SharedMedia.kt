package com.skammessenger.chats

/** One entry of a chat's «Медиа» (the Telegram-like shared media tabs): its message [key], [kind]
 * ("photo", "file", "voice" or "link"), what it shows and when. */
internal data class SharedItem(val key:String,val kind:String,val title:String,val ts:Long,val sender:String,
    /** The encrypted attachment
     * (its id and key), a photo's sent preview, a voice message's length and shape. */
    val mediaId:String?=null,val mediaKey:String?=null,val thumb:String?=null,val durationMs:Long=0L,val waveform:List<Int>?=null)

/** A chat's shared media from this phone's own history (the server knows nothing of it): photos and albums, files, voice
 * messages and links, newest first. Deleted messages never; a message with a link and a photo counts for both. Pure. */
internal object SharedMedia {
    val KINDS=listOf("photo","file","voice","link")
    private val LINK=Regex("""(?i)\b(?:https?://|www\.)[^\s<>"]+""")
    fun links(text:String?):List<String> = if(text.isNullOrEmpty())emptyList() else LINK.findAll(text).map { it.value.trimEnd('.',',',')',';','!','?') }.toList()
    fun items(messages:List<FoldedMessage>,fileTitle:String="",voiceTitle:String=""):List<SharedItem> {
        val out=ArrayList<SharedItem>()
        for(m in messages) {
            if(m.deleted || m.notice)continue
            when {
                m.mediaKind=="album" -> {
                    // Each photo of an album on its own («#p<n>»: the message is the part before «#», as a link's).
                    val photos=runCatching { org.json.JSONObject(m.mediaJson ?: "").optJSONArray("items") }.getOrNull()
                    val n=photos?.length() ?: 0
                    if(n==0)out.add(SharedItem(m.id,"photo",m.text.orEmpty(),m.ts,m.sender))
                    for(i in 0 until n) { val p=photos!!.optJSONObject(i) ?: continue
                        out.add(SharedItem(m.id+"#p"+i,"photo",m.text.orEmpty(),m.ts,m.sender,p.optString("id").ifEmpty { null },p.optString("key").ifEmpty { null },
                            p.optString("thumb").ifEmpty { null })) }
                }
                m.mediaKind=="photo" || m.mediaKind=="gif" -> out.add(SharedItem(m.id,"photo",m.text.orEmpty(),m.ts,m.sender,m.mediaId,m.mediaKey,m.mediaThumb))
                m.attachment?.kind=="voice" -> out.add(SharedItem(m.id,"voice",voiceTitle,m.ts,m.sender,m.attachment?.id,m.attachment?.key,null,
                    m.attachment?.durationMs ?: 0L,m.attachment?.waveform))
                m.attachment?.kind=="file" -> out.add(SharedItem(m.id,"file",m.attachment?.name ?: fileTitle,m.ts,m.sender))
            }
            for(l in links(m.text)) out.add(SharedItem(m.id+"#"+l,"link",l,m.ts,m.sender))
        }
        return out.sortedByDescending { it.ts }
    }
}
