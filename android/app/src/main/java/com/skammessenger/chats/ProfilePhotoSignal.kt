package com.skammessenger.chats

/** The photo
 * of [peer] (this account's own too) changed - a new photo kept, or the photo removed; the open screens that show it read it
 * again once. No polling. */
internal object ProfilePhotoSignal {
    private val listeners=java.util.concurrent.CopyOnWriteArraySet<(String)->Unit>()
    fun listen(listener:(String)->Unit):()->Unit { listeners.add(listener);return { listeners.remove(listener) } }
    fun changed(peer:String) { for(l in listeners)runCatching { l(peer) } }
}
