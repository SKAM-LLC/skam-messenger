package com.skammessenger.history

/**
 * The chats whose list head (count, newest time) or marks this process
 * wrote since the chat list last asked - between its whole reads the list reads again only theirs. In memory only: a chat
 * named needlessly (a transaction rolled back, another account's chat) costs one read, a chat left out waits for the
 * list's next whole read.
 */
internal object ChatTouches {
    private const val MAX=4096
    private val keys=java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val overflow=java.util.concurrent.atomic.AtomicBoolean(false)
    /** [key]: "dm:<peer>" or "group:<id>". Any thread. */
    fun touch(key:String) { if(keys.size>=MAX)overflow.set(true) else keys.add(key) }
    /** The chats named since the last take; null: more than [MAX] - every head is to be read. Any thread. */
    fun take():Set<String>? {
        val lost=overflow.getAndSet(false)
        val out=HashSet<String>();val it=keys.iterator()
        while(it.hasNext()) { out.add(it.next());it.remove() }
        return if(lost)null else out
    }
}
