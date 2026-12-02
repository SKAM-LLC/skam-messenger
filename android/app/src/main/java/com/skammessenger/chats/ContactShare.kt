package com.skammessenger.chats

/**
 * «Контакт» in a chat: an ordinary text of two lines - «👤» and the
 * person's name, then their profile link (ProfileLink: the short SKAM ID, else the @handle). This app draws it as a card that
 * opens the person; an older one shows the text, its link still opening the profile. Nothing new goes over the wire.
 */
internal object ContactShare {
    private const val MARK="👤 "
    private val SHAPE=Regex("^"+Regex.escape(MARK)+"([^\\n]{1,64})\\n"+Regex.escape(ProfileLink.BASE)+"([A-Za-z0-9_]{5,32})$")

    fun text(name:String,link:String)=MARK+name.replace('\n',' ').trim().take(64)+"\n"+link
    /** The name and the profile code of a shared contact, or null for any other text. */
    fun parse(text:String?):Pair<String,String>? = text?.let { SHAPE.matchEntire(it) }?.let { m -> m.groupValues[1].trim() to m.groupValues[2] }
    /** A shared contact as the chat list's line says it: the mark and the name. */
    fun preview(text:String?):String? = parse(text)?.let { MARK+it.first }
    /** A profile link's code (a short SKAM ID or an @handle), or null. */
    fun code(href:String):String? = href.takeIf { it.startsWith(ProfileLink.BASE) }?.removePrefix(ProfileLink.BASE)?.takeIf { Regex("[A-Za-z0-9_]{5,32}").matches(it) }
}
