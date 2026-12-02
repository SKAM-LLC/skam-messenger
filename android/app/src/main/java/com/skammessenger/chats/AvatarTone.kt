package com.skammessenger.chats

import android.graphics.Color

/** An avatar's colour from its account id (public/js/tone-presentation.js avatarTone, natively): the same six top/bottom
 * pairs and the same hash over the id's UTF-16 units, so a person has the same colour on the web and native screens. */
internal object AvatarTone {
    private val COLORS=listOf("#98A6B6" to "#6E7D8E","#9CB3A6" to "#6C8878","#C3AE94" to "#957D61","#C49C91" to "#96706A",
        "#AB9BB6" to "#7E6C8C","#AAA8A2" to "#7E7C76")
    /** The index into the six pairs (the web's (hash*31+code)>>>0, modulo 6). */
    fun index(id:String):Int {
        var hash=0L
        for(c in id)hash=(hash*31+c.code) and 0xFFFFFFFFL
        return (hash%COLORS.size).toInt()
    }
    /** Top and bottom of the avatar's gradient. */
    fun colors(id:String):Pair<Int,Int> { val (top,bottom)=COLORS[index(id)];return Color.parseColor(top) to Color.parseColor(bottom) }
}
