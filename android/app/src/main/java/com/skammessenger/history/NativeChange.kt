package com.skammessenger.history

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet

/** A received chat message is told to the open native screens at once - the list and the open
 * chat read again now instead of at their next poll (1-2 s later). Only that something came: no account, chat or text.
 * Bursts are folded into one wake 120 ms after the first. The polls stay as they were (sends, receipts, edits). */
internal object NativeChange {
    private val main=Handler(Looper.getMainLooper())
    private val listeners=CopyOnWriteArraySet<() -> Unit>()
    @Volatile private var pending=false
    @Volatile private var lastWake=0L
    /** The chats the coming wake is about; [anyChat]: one bump named none (a group pass, a local step) - every chat may have. */
    private val chats=HashSet<String>();private var anyChat=false
    private val chatListeners=CopyOnWriteArraySet<(Set<String>?) -> Unit>()
    private val wake=Runnable { pending=false;lastWake=android.os.SystemClock.elapsedRealtime()
        val which:Set<String>? = synchronized(chats) { val w=if(anyChat)null else HashSet(chats);chats.clear();anyChat=false;w }
        for(l in listeners)runCatching { l() }
        for(l in chatListeners)runCatching { l(which) } }
    /** Any thread: something new was stored. S23 2026-11-20 (170 messages at once): each wake re-read the whole list
     * (0.3-0.9 s) while the intake waited behind it - in a burst the wakes come at most once a second; a lone message is
     * still told 120 ms after it came. */
    fun bump(chat:String?=null) {
        synchronized(chats) { if(chat==null)anyChat=true else chats.add(chat) }
        if(pending)return;pending=true
        val since=android.os.SystemClock.elapsedRealtime()-lastWake
        main.postDelayed(wake,maxOf(120L,1000L-since))
    }
    /** Main thread: [listener] runs on each wake until the returned closer runs. */
    fun listen(listener:()->Unit):()->Unit { listeners.add(listener);return { listeners.remove(listener) } }
    /** Main thread: [listener] gets the chats ("dm:<peer>", "group:<id>") each wake is about, null when a bump named none. */
    fun listenChats(listener:(Set<String>?)->Unit):()->Unit { chatListeners.add(listener);return { chatListeners.remove(listener) } }

    private val deliveryListeners=CopyOnWriteArraySet<() -> Unit>()
    @Volatile private var deliveryPending=false
    private val deliveryWake=Runnable { deliveryPending=false;for(l in deliveryListeners)runCatching { l() } }
    /** Any thread: a message's delivery moved - the server took it for a device, a
     * device signed that it keeps it, or it was refused. The open chat asks its ticks again now instead of every second;
     * the list is not woken. Folded into one wake 300 ms after the first (a burst of acknowledgements). */
    fun deliveryMoved() {
        if(deliveryPending)return;deliveryPending=true
        main.postDelayed(deliveryWake,300L)
    }
    /** Main thread: [listener] runs on each delivery wake until the returned closer runs. */
    fun listenDelivery(listener:()->Unit):()->Unit { deliveryListeners.add(listener);return { deliveryListeners.remove(listener) } }

    private val invited=HashSet<String>()
    private val inviteListeners=CopyOnWriteArraySet<(Set<String>) -> Unit>()
    @Volatile private var invitePending=false
    private val inviteWake=Runnable { invitePending=false
        val chats=synchronized(invited) { HashSet(invited).also { invited.clear() } }
        if(chats.isNotEmpty())for(l in inviteListeners)runCatching { l(chats) } }
    /** Any thread, after the receive is stored: a group invitation card was stored in [chat]
     * ("dm:<peer>"). Folded into one wake 300 ms after the first. */
    fun invited(chat:String) {
        synchronized(invited) { invited.add(chat) }
        if(invitePending)return;invitePending=true
        main.postDelayed(inviteWake,300L)
    }
    private val contactListeners=CopyOnWriteArraySet<() -> Unit>()
    @Volatile private var contactsPending=false
    private val contactsWake=Runnable { contactsPending=false;for(l in contactListeners)runCatching { l() } }
    /** Any thread (TECH-AUDIT-2026-11-24 A, owner's pick «События вместо опроса»): a contact was written - added, renamed, its
     * card read anew from the server. The contacts list reads again now instead of every 2 s. Folded into one wake 300 ms
     * after the first (a start asks several cards). */
    fun contactsChanged() {
        if(contactsPending)return;contactsPending=true
        main.postDelayed(contactsWake,300L)
    }
    /** Main thread: [listener] runs on each contacts wake until the returned closer runs. */
    fun listenContacts(listener:()->Unit):()->Unit { contactListeners.add(listener);return { contactListeners.remove(listener) } }
    /** Main thread: [listener] gets the chats with a new invitation card until the returned closer runs. */
    fun listenInvites(listener:(Set<String>)->Unit):()->Unit { inviteListeners.add(listener);return { inviteListeners.remove(listener) } }
}
