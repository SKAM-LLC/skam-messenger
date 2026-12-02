package com.skammessenger.chats

import android.content.Context

/** The folders over the chat list (Все, Личные,
 * Группы, Непрочитанные) on or off, this phone's choice (on by default); off, the list shows all its chats. Main. */
internal object ChatFolders {
    private const val PREFS="skam-chat-folders"
    private const val ON="on"
    private val listeners=LinkedHashSet<()->Unit>()
    fun on(context:Context):Boolean=context.getSharedPreferences(PREFS,Context.MODE_PRIVATE).getBoolean(ON,true)
    fun set(context:Context,value:Boolean) {
        context.getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit().putBoolean(ON,value).apply()
        for(l in listeners.toList())runCatching { l() }
    }
    /** [l] is told of each change until it is removed (a list that closes). */
    fun listen(l:()->Unit) { listeners.add(l) }
    fun unlisten(l:()->Unit) { listeners.remove(l) }
}
