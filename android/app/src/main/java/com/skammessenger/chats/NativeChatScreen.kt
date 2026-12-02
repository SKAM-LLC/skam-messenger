package com.skammessenger.chats

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import org.json.JSONArray
import org.json.JSONObject
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi
import java.io.Closeable
import java.security.SecureRandom
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean

/** What a native chat reads and sends: one chat (a direct chat or a V2 group) of the page's open account through its
 * gateway ticket (NativeTextPlugin). Every call runs on the plugin's one text thread ([run]); a lock, a newer open or a
 * reload makes [alive] false and the calls throw. */
/** A message waiting to be forwarded (NativeChatScreen.offerForward): its words, its original author, its stored media. */
internal data class ForwardItem(val text:String,val author:String,val media:String?)

/** What a direct chat's header says of the person (presence_get_v1): online now, the minute they left, or hidden. */
internal data class ChatPresence(val online:Boolean,val at:Long?,val hidden:Boolean)

internal interface ChatSource {
    val me:String
    /** The direct chat's peer; null for a group (no read markers there, and authors are named). */
    val peer:String?
    /** The id the avatar's tone comes from (the list's: the peer, or "group:" and the group). */
    val avatarId:String get()=peer ?: ""
    /** The chat's kept photo (the peer's profile photo or the group's), null when there is none here yet. */
    fun photo():ByteArray? = null
    /** Main thread: the system photo picker (the account stays open while it is in front); [picked] gets the photo or null. */
    fun pickPhoto(picked:(android.net.Uri?)->Unit):Boolean = false
    /** Main thread: the system photo picker for up to [max] photos (an album); [picked] gets them (empty: none). */
    fun pickPhotos(max:Int,picked:(List<android.net.Uri>)->Unit):Boolean = false
    /** Main thread: the system file picker (any file) under the same handoff; [picked] gets the file or null. */
    fun pickFile(picked:(android.net.Uri?)->Unit):Boolean = false
    /** Main thread: the camera (its permission asked first) under the same handoff; [picked] gets the photo or null. */
    fun takePhoto(picked:(android.net.Uri?)->Unit):Boolean = false
    /** Main thread: the system «save as» for a file ([name], [mime]); [picked] gets where to write it or null. */
    fun saveDocument(name:String,mime:String,picked:(android.net.Uri?)->Unit):Boolean = false
    /** Main thread: asks for the microphone; [done] gets whether it was given. */
    fun requestMic(done:(Boolean)->Unit):Boolean = false
    /** Main: the page's «Оформление чатов» - {color: "#rrggbb" or "", background: default|plain|dots|photo, scale}. */
    fun look(done:(JSONObject?)->Unit) { done(null) }
    /** Main: the frames and «Админ» chips of these accounts from the page (ChatListSource.frames). */
    fun frames(keys:List<String>,done:(JSONObject?)->Unit) { done(null) }
    /** Text thread: a group invitation as this account sees it - "joined", "accepted", "expired" or "open"; null unknown. */
    fun inviteState(group:Long,invitationId:String):String? = null
    /** Text thread: accepts the invitation card [id] ("peer:logicalId") from [peer]; throws when it was not. */
    fun acceptInvite(peer:String,id:String) { throw UnsupportedOperationException() }
    /** Main thread: the group's chat natively. */
    fun openGroup(group:Long) {}
    /** Text thread: the account's chat background photo (its vault), or null. */
    fun backgroundPhoto():ByteArray? = null
    /** A group's service line «… добавил(а) вас в группу» (who added this account), or null. Text thread. */
    fun addedBy():String? = null
    /** Main: [text] holds a group's invite link - its «Вступить в группу?» opens (true). */
    fun groupLink(text:String):Boolean = false
    /** Main: a SKAM profile link's [code] (a short SKAM ID or an @handle) opened in the app - the person found, to write to
     * or add; false when it cannot be. */
    fun profileLink(code:String):Boolean = false
    /** Off Main: the people a contact can be shared from (key "dm:<account>", name), by name. */
    fun contactTargets():List<Pair<String,String>> = emptyList()
    /** Off Main: [account]'s name and profile link to share (ContactShare), or null when it has none. */
    fun contactLink(account:String):Pair<String,String>? = null
    /** Off Main: a group's join requests waiting for this account's decision (its
     * owner's or an administrator's); 0 for anyone else or when they cannot be read. */
    fun joinRequests():Int = 0
    /** Main: their list (the group panel's «Заявки на вступление»). */
    fun openJoinRequests() {}
    /** Operations thread: whether this account takes [kind] ("media" / "voice") from [peer] (IncomingPolicy; a direct chat). */
    fun accepts(peer:String,kind:String):Boolean = true
    /** Off Main, its own thread (it asks the server): why this account may not write here now, or null. */
    fun writeBlock():String? = null
    /** After a [writeBlock] reason, on its thread: the way out shown under it (a person this account blocked: «Разблокировать»;
     * label and Main action), or null. */
    fun writeAction():Pair<String,()->Unit>? = null
    /** After [writeBlock], on its thread: whether the group's managers forbade screenshots for every member. */
    fun captureForced():Boolean = false
    /** Its own thread, after [writeBlock] too: the group's grenade rules as last read; null: not known here. */
    fun nadeRules():ChatNades.Rules? = null
    /** Text thread: a group's members with the handle and the name each chose (for mentions); none for a direct chat. */
    fun members():List<ChatMentions.Member> = emptyList()
    /** Main thread: a call to the peer (the page's call screen; the chat steps aside while it is up). Null: no call here. */
    val call:(()->Unit)? get()=null
    /** Main thread: a gift to the peer (the wallet's own window); null: none here (a group). */
    val gift:(()->Unit)? get()=null
    /** Main thread: the peer's profile (the native contact card) or the group's panel. Null: none. */
    val profile:(()->Unit)? get()=null
    /** Text thread: the messages removed from this account's own view of the chat. */
    fun hidden():Set<String> = emptySet()
    fun hide(ids:List<String>) { throw UnsupportedOperationException() }
    /** Main: messages were hidden here (the chat list reads this chat's line again). */
    fun hiddenChanged() {}
    /** Text thread: a group's owner and administrators (they remove others' messages and clear it for everyone); null: a
     * direct chat (either side removes any of its messages). */
    fun moderators():Set<String>? = null
    /** Text thread: who clears a group for everyone (its owner and the administrators with that right). */
    fun clearers():Set<String>? = moderators()
    /** Text thread: whether the group's administrators' rights were read from the server (decisions are kept only then). */
    fun rightsKnown():Boolean = true
    /** Text thread: a group's removals and clears as first decided, and the new ones to keep. */
    fun decisions():Map<String,Boolean> = emptyMap()
    fun keepDecisions(decided:Map<String,Boolean>) {}
    /** Main thread: a group's «⋮» beside [anchor]; null: the header keeps its avatar. */
    val menu:((android.view.View)->Unit)? get()=null
    /** A group author's profile (a tap on their name). */
    fun openPerson(account:String) {}
    /** The encrypted box of attachment [id] this account's vault keeps, or null. Text thread. */
    fun keptBox(id:String):ByteArray? = null
    /** Whether the vault keeps attachment [id] (its index only, nothing read). Text thread. */
    fun hasKept(id:String):Boolean = keptBox(id)?.let { it.fill(0);true } ?: false
    /** Keeps [box] in the vault (when the page's «keep attachments» is on: [keepMedia]). Text thread. */
    fun keepBox(id:String,kind:String,box:ByteArray) {}
    val keepMedia:Boolean get()=false
    /** «Автоматическое скачивание вложений»: off, a photo or voice message comes only when tapped. Text thread. */
    val autoMedia:Boolean get()=true
    /** The chat's own sounds: «Звук на сообщение» on, no «Не беспокоить», the chat not muted. Text thread. */
    val chatSounds:Boolean get()=false
    fun alive():Boolean
    /** Runs [task] on the text thread; false when it is gone. */
    fun run(task:Runnable):Boolean
    /** [run], ahead of the queued background work: the chat's own reads (their order does not matter). */
    fun runFirst(task:Runnable):Boolean = run(task)
    /** The text thread, between two pages of a long read (nothing of the store held): the reads a tap put first run now. */
    fun yieldToTaps():Long = 0L
    fun title():String?
    fun subtitle():String
    /** Text thread: a direct chat's person can be added to the contacts now (not one, nothing pending). */
    fun canAddContact():Boolean = false
    /** Text thread: adds the person; the stage it ends in («applied», «pending», «conflict»). */
    fun addContact():String = "conflict"
    /** Main: the page reads the contact again (its list). */
    fun contactChanged() {}
    /** Text thread: whether [account] is this account's contact - a stranger's messages are
     * also read by the network; a contact's only for disguised links and program files. */
    fun isContact(account:String):Boolean = true
    /** Text thread: the people whose fraud warnings this account turned off («Это не мошенничество»). */
    fun fraudTrusted():Set<String> = emptySet()
    /** Text thread: turns them off for [account]. */
    fun trustFraud(account:String) {}
    /** Main: «Пожаловаться» on [account] with «Мошенничество» chosen; null: none here. */
    val reportFraud:((String)->Unit)? get()=null
    /** The unread messages of every other chat (the back arrow's count). */
    fun otherUnread():Int = 0
    /** One page of the chat's history in the page's wire format ({messages, nextSequence}). */
    fun page(after:Long,limit:Int):JSONObject
    /** The chat's last [limit] rows in the same format (shown first when a chat opens), or null without one. */
    fun tail(limit:Int):JSONObject? = null
    /** Queues or sends one message (a text with its reply, an edit, a tombstone, a reaction - the page's inner format 2);
     * null when it is on its way, otherwise the server's refusal (a group). Throws when nothing was queued. */
    fun sendContent(logicalId:String,revision:Long,createdAt:Long,content:JSONObject):String?
    /** queued | sent | delivered | refused for this account's own messages. */
    fun delivery(logicalIds:List<String>):Map<String,String>
    fun seen(at:Long)
    /** Off Main, its own thread: a direct chat's person - online, the minute they last
     * left, or hidden by their choice; null for a group or without an answer (an older server). */
    fun presence():ChatPresence? = null
    /** Text thread: the chat's seen mark (its newest message from others seen here), 0 when none. */
    fun seenMark():Long = 0L
    /** The chat's «cleared before» mark (this device only): messages up to it are not shown. */
    fun cleared():Long
    /** A person's name (a group's authors). */
    fun name(account:String):String?
    /** The server's address and this account's media token (Bearer, lifetime ms) for the chat's photos. */
    fun mediaServer():String = ""
    fun mediaToken():Pair<String,Long> = throw UnsupportedOperationException()
    /** Where a message can be forwarded: (key, title) of the chats, newest first - "dm:<peer>" or "group:<id>". */
    fun targets():List<Pair<String,String>>
    /** A forward target's photo (its key as in [targets]); off Main. */
    fun targetPhoto(key:String):ByteArray? = null
    /** Main: the chat [key] opened in place of this one with [items] waiting to be forwarded there (NativeChatScreen.offerForward). */
    fun openForward(key:String,items:List<ForwardItem>) {}
    /** The vault's outbox (the page's media-outbox rows, a direct chat only): a text is kept there before it is sent, so a
     * lock or no connection right after Send never loses it; the page sends what is left at its next start. */
    fun outbox():List<Pair<String,String>> = emptyList()
    fun outboxPut(id:String,row:String) {}
    fun outboxRemove(id:String) {}
    /** Whether the line to the server is up and signed in (the outbox is sent only then). */
    fun online():Boolean = true
    /** Links without the internet: the contact's phone is nearby and identified, so the outbox can go without the server. */
    fun linked():Boolean = false
    /** The gateway (phones 2026-11-27): no line, but a contact is nearby to carry a text on to the server, so the outbox goes
     * now - its copies prepared from the devices kept here. */
    fun relayed():Boolean = false
    /** Links without the internet, off Main: the sealed [box] (its id [id], ChatMedia.contentId) kept here, handed to the
     * contact's phone over the direct link and queued to upload once the server is back. False when the contact is not nearby. */
    fun linkBox(id:String,kind:String,box:ByteArray):Boolean = false
    /** Off Main: the contact's proposed way waiting for this person (2 Bluetooth, 3 Wi-Fi, 4 «Авто»), or null. */
    fun linkInvite():Long? = null
    /** Main: the proposed [code] accepted - «Устройства поблизости» asked, the way chosen, the half answered; [done] on Main. */
    fun acceptLink(code:Long,done:(Boolean)->Unit) { done(false) }
    /** Off Main: the contact's proposal declined (not offered again until they propose anew). */
    fun declineLink() {}
    /** Tells the other side this account is typing (the page sends it, at most every 2.5 s as there); [kind] "voice",
     * "photo" or "file" when it is recording or sending one. */
    fun typing(kind:String?=null) {}
    /** Starts hearing «typing…» of this chat ([heard] gets the account typing and what it makes); the returned function stops it. */
    fun hearTyping(heard:(String,String?)->Unit):()->Unit = {}
    /** Forwards one text to [target] as a new message naming its original [author]; null when on its way, else the refusal.
     * [media]: a photo, file or voice message instead - its stored descriptor (the file stays where it is), [text] its caption. */
    fun forward(target:String,text:String,author:String,logicalId:String,createdAt:Long,media:String?=null):String?
}

/** One direct or group chat natively, over the page. It reads the chat's stored
 * history (only the rows added since its last read), folds it as the page does (NativeRowFold), lays it out (ChatLayout)
 * and reads on events (NativeChange) with a safety pass every 15 s while shown. Sending queues the text natively; a refusal or no
 * connection keeps it in the field. It closes on Back, on the account's lock (its source no longer alive), when the
 * activity is destroyed, or when its view leaves the window. Main thread for every view call. */
internal class NativeChatScreen private constructor(private val activity:ComponentActivity,private val source:ChatSource,
                                                     private val onClosed:()->Unit):Closeable {
    /** The rows of the last chats read, while the account is open. Forgotten at a lock or an account change (NativeTextPlugin). */
    object RowCache {
        private val kept=object:LinkedHashMap<String,Pair<List<NativeRow>,Long>>(16,.75f,true) {
            override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,Pair<List<NativeRow>,Long>>?)=size>8 }
        @Synchronized fun get(key:String)=kept[key]
        @Synchronized fun put(key:String,rows:List<NativeRow>,next:Long) { kept[key]=rows to next }
        @Synchronized fun forget() { kept.clear();ScreenCache.forget();StateCache.forget();ShownTitles.forget() }
    }
    /** The names the chat list
     * shows, by account and the chat's [ChatSource.avatarId], so a chat opened from the list has its name in the header at
     * once; the header's own read follows as before. Forgotten with the rows (a lock, an account change). */
    object ShownTitles {
        private val known=java.util.concurrent.ConcurrentHashMap<String,String>()
        fun put(me:String,id:String,title:String) { if(me.isNotEmpty() && id.isNotEmpty() && title.isNotBlank())known["$me|$id"]=title }
        fun get(me:String,id:String):String?=known["$me|$id"]
        fun forget() { known.clear() }
    }
    /** Own messages' final delivery states (delivered, refused) per chat, kept across its openings while the account is open; forgotten with [RowCache]. */
    object StateCache {
        private val kept=HashMap<String,HashMap<String,Pair<Long,String>>>()
        @Synchronized fun of(key:String)=kept.getOrPut(key) { HashMap() }
        @Synchronized fun forget() { kept.clear() }
    }
    /** What a chat showed last - its lines, header and the maps its taps read - while the account is open: an opening draws it at once, before any read on the text thread, and the read then
     * brings what is new. Forgotten with [RowCache]. Main thread. */
    internal class Snapshot(val lines:List<ChatLine>,val shown:Map<String,FoldedMessage>,val reactions:Map<String,Map<String,String>>,
        val keys:Map<String,String>,val attachments:Map<String,ChatAttachment>,val authors:Map<String,String?>,
        val title:String?,val subtitle:String?,val photo:android.graphics.Bitmap?)
    /** Native chats open now (main thread): the chat list reads less often under one. */
    object Open { @Volatile var count=0
        /** The cache keys of the chats on screen now: their last look is theirs to keep, not a background read's. */
        val keys:MutableSet<String> = java.util.Collections.synchronizedSet(HashSet()) }
    object ScreenCache {
        private val kept=object:LinkedHashMap<String,Snapshot>(16,.75f,true) {
            override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,Snapshot>?)=size>24 }
        @Synchronized fun get(key:String)=kept[key]
        @Synchronized fun put(key:String,value:Snapshot) { kept[key]=value }
        @Synchronized fun forget() { kept.clear() }
    }
    companion object {
        /** The shortest time between one member's grenades whatever the group's rule (review 2026-11-10). */
        private const val NADE_GAP_MS=3000L
        /** The open chat's safety pass. */
        private const val POLL_MS=15_000L
        /** [ChatSource.sendContent]'s answer when a group cannot take a text now (no line, or its members' phones not checked
         * since the start): nothing was prepared; a new text waits in the outbox. */
        const val HELD="held"
        /** Whether this build sends pins (review 2026-11-23): every build reads them; the release builds send them once the
         * server's lowest accepted app version reads them too (older apps show «a message from a newer SKAM version»). */
        val PINS_SEND=com.skammessenger.BuildConfig.QA_BUILD
        /** The same for auto-delete changes: every build reads them, the QA builds send them for now. */
        val TTL_SEND=com.skammessenger.BuildConfig.QA_BUILD
        /** The «Непрочитанные сообщения» line's key. */
        private const val UNREAD_KEY="unread"
        /** Pages of 100 rows of the history behind the tail read in one pass (the lane is free between passes). */
        private const val BACKLOG_PAGES=5
        /** The most photos one album holds (the V2 media draft allows 10). */
        const val ALBUM_MAX=10
        /** Mounts the chat over the activity's content. */
        /** The chat's first look made in the background into [ScreenCache] (the list's
         * top chats after a sign-in), so its first opening draws at once too. No view, nothing marked seen or sent. Main thread. */
        /** [again]: a chat that has a last look and got a message is read again into it, so the opening shows the
         * message in place; not a chat on screen, and not over a look its own screen wrote meanwhile. */
        fun prewarm(activity:ComponentActivity,source:ChatSource,again:Boolean=false) {
            require(Looper.myLooper()==Looper.getMainLooper())
            val s=NativeChatScreen(activity,source) {}
            val was=ScreenCache.get(s.cacheKey)
            if(if(again)was==null || s.cacheKey in Open.keys else was!=null)return
            s.headless=true;s.replacing=was
            if(was!=null) { s.headerTitle=was.title;s.headerPhoto=was.photo;was.subtitle?.let { s.subtitle=it };s.refresh(first=false);return }
            val side=(36f*activity.resources.displayMetrics.density).toInt()
            source.run { val name=runCatching { source.title() }.getOrNull();val sub=runCatching { source.subtitle() }.getOrNull()
                val photo=runCatching { ChatAvatar.decode(source.photo(),side) }.getOrNull()
                s.main.post { if(!source.alive())return@post;s.headerTitle=name;s.headerPhoto=photo;sub?.let { s.subtitle=it };s.refresh(first=false) } }
        }
        fun show(activity:ComponentActivity,source:ChatSource,onClosed:()->Unit):NativeChatScreen {
            require(Looper.myLooper()==Looper.getMainLooper())
            return NativeChatScreen(activity,source,onClosed).also { it.mount() }
        }
        private val random=SecureRandom()
        /** The last rules of writing read per chat ("" when it may write), shown at once when it opens again. */
        private val lastWrite=java.util.concurrent.ConcurrentHashMap<String,String>()
        /** The page's nativeLogicalId: 16 random bytes, base64url without padding. */
        fun logicalId():String { val b=ByteArray(16);random.nextBytes(b);return android.util.Base64.encodeToString(b,android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP) }
    }
    private val ui=WalletUi(activity)
    private val main=Handler(Looper.getMainLooper())
    private val closed=AtomicBoolean(false)
    /** Shown now over the page (a page toast is then shown natively: the page's own is under this). */
    fun onTop()=!closed.get() && cover.visibility==View.VISIBLE
    private var stopInsets:()->Unit={}
    private var stopTyping:()->Unit={}
    private var typingSent=0L
    private var subtitle=""
    /** «печатает…» in the header for 3 s after the last notice (the page's handleTypingEvent). */
    private var typingNow=false
    @Volatile private var subtitleRead=0L // the text thread's
    /** A pass a change woke left the header's line for its 5 s pace: one later pass reads it (main thread). */
    private var headerFollow=false
    private val typingEnd=Runnable { typingNow=false;if(!closed.get()) { view.setSubtitle(shownSub(subtitle));view.setTyping(false) } }
    /** The person's «в сети» / «был(а) …» in a direct chat's
     * header in place of the plain encryption line - read when the chat opens and every 30 s while it is in front. */
    @Volatile private var presenceText:String?=null
    private fun shownSub(sub:String):String {
        val p=presenceText ?: return sub
        // The verified code's ✓ stays beside it (review 2026-11-23: it went with the plain line).
        return if(sub==activity.getString(R.string.chats_encrypted))p else if(sub==activity.getString(R.string.chats_verified_sub))"$p · ✓" else sub
    }
    private var presenceAt=0L
    private val presenceTick=object:Runnable { override fun run() {
        if(closed.get() || source.peer==null)return
        main.postDelayed(this,30_000)
        if(!com.skammessenger.MainActivity.isInForeground() || !onTop())return
        presenceAt=android.os.SystemClock.elapsedRealtime()
        Thread({ val p=runCatching { source.presence() }.getOrNull()
            main.post { if(closed.get() || p==null)return@post
                val text=presenceLabel(p);if(text==presenceText)return@post
                presenceText=text;if(!typingNow)view.setSubtitle(shownSub(subtitle)) } },"skam-presence").apply { isDaemon=true }.start()
    } }
    private fun presenceLabel(p:ChatPresence):String {
        if(p.online)return activity.getString(R.string.presence_online)
        val at=p.at ?: return activity.getString(if(p.hidden)R.string.presence_recently else R.string.presence_long_ago)
        val zone=java.util.TimeZone.getDefault();val now=System.currentTimeMillis()
        val day={ t:Long -> java.util.Calendar.getInstance(zone).apply { timeInMillis=t }.let { it.get(java.util.Calendar.YEAR)*400+it.get(java.util.Calendar.DAY_OF_YEAR) } }
        val clock=ChatTime.clock(activity,zone=zone).format(java.util.Date(at))
        return when(day(now)-day(at)) {
            0 -> activity.getString(R.string.presence_today,clock)
            1 -> activity.getString(R.string.presence_yesterday,clock)
            else -> activity.getString(R.string.presence_date,java.text.SimpleDateFormat(android.text.format.DateFormat.getBestDateTimePattern(java.util.Locale.getDefault(),"dMMM"),java.util.Locale.getDefault()).format(java.util.Date(at)))
        }
    }
    /** A group's rules of writing, read again every 30 s and when they changed (recheckWrite). */
    private val writeReading=java.util.concurrent.atomic.AtomicBoolean(false)
    /** The group's grenade rules: a throw of someone they do not allow is a plain text here. Read with the
     * rules of writing; until then the ones last read on this run. */
    @Volatile private var nades:ChatNades.Rules?=if(source.peer==null)runCatching { source.nadeRules() }.getOrNull() else null
    private val writeCheck=object:Runnable { override fun run() { if(closed.get())return
        main.removeCallbacks(this);main.postDelayed(this,30_000)
        if(!writeReading.compareAndSet(false,true))return // one read at a time
        Thread({ try { val r=runCatching { source.writeBlock() };val forced=r.isSuccess && runCatching { source.captureForced() }.getOrDefault(false)
            val way=if(r.getOrNull()!=null)runCatching { source.writeAction() }.getOrNull() else null
            val rules=if(r.isSuccess && source.peer==null)runCatching { source.nadeRules() }.getOrNull() else null
            // The join requests waiting for this account, read with the rules.
            val joins=if(source.peer==null)runCatching { source.joinRequests() }.getOrDefault(0) else 0
            main.post { if(!closed.get() && source.peer==null)view.setJoinRequests(joins) { source.openJoinRequests() }
                if(!closed.get())r.onSuccess { why -> if(why!=writeShown && source.peer!=null) { subtitleRead=0L;readHeader() }
                val hintChanged=(why==null)!=(writeShown==null)
                writeShown=why;peerUnreachable=source.peer!=null && why!=null;view.setWriteBlocked(why,way);forceCapture(forced)
                if(hintChanged && emptyShown)view.setEmptyHint(emptyHint())
                if(rules!=null && rules!=nades) { nades=rules;refresh(first=false) }
                // A group renamed on another phone shows its new name.
                if(source.peer==null)source.runFirst { val named=runCatching { source.title() }.getOrNull()
                    main.post { if(!closed.get() && named!=null && named!=headerTitle)readHeader() } }
                chatKey()?.let { lastWrite[it]=why.orEmpty() } } } } finally { writeReading.set(false) } },"skam-group-rules").apply { isDaemon=true }.start() } }
    /** The group's screenshot ban held while its chat is open (Main). */
    private var captureHold:java.io.Closeable?=null
    private fun forceCapture(on:Boolean) {
        if(on && captureHold==null && !closed.get())captureHold=runCatching { com.skammessenger.ScreenCapturePolicy.force(activity) }.getOrNull()
        else if(!on) { captureHold?.let { h -> runCatching { h.close() } };captureHold=null }
    }
    /** What [writeCheck] last showed (a direct chat's person deleted or blocked: its header is read again when it changes). */
    private var writeShown:String?=null
    /** A direct chat's person deleted or blocked by SKAM's administration: its waiting texts show as not delivered and are not tried again meanwhile. */
    @Volatile private var peerUnreachable=false
    fun recheckWrite() { if(!closed.get() && source.peer==null)main.post(writeCheck) }
    /** Main: the rules of writing read again now, a direct chat's too (its person blocked or unblocked here). */
    fun writeAgain() { if(!closed.get())main.post(writeCheck) }
    /** Main: the group can take nothing any more - the composer goes, «Эта группа больше недоступна» stands in its place. */
    private fun groupUnavailable() {
        val why=activity.getString(R.string.chats_group_unavailable);writeShown=why;if(emptyShown)view.setEmptyHint(emptyHint())
        runCatching { (activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .hideSoftInputFromWindow(view.windowToken,0) }
        view.setWriteBlocked(why)
    }
    /** The chat's ground: the theme's with «Пламя» under the messages (FlameGround). */
    private val ground=FlameGround(activity,ui.theme,live=true,lifecycle=activity.lifecycle)
    private val cover=FrameLayout(activity).apply { isClickable=true;isSaveEnabled=false;setBackground(ground) }
    private lateinit var view:NativeChatView
    private var back:OnBackPressedCallback?=null
    // Read state (the text thread only): every row read so far and where the next read starts.
    private val rows=ArrayList<NativeRow>()
    private var nextSequence=0L
    // A chat opens on its last
    // 100 rows (tail) and reads the rest behind them; the rows read stay in [RowCache] while the account is open, so the
    // next opening reads only what came since. The text thread only.
    private var historyRead=false
    // The history behind the shown tail, read in parts. The text thread only.
    private val backlog=ArrayList<NativeRow>()
    private var backlogAt=0L
    private var cacheLooked=false
    private val cacheKey get()="${source.me}|${source.avatarId}"
    private var lastFold:NativeRowFold.Result?=null;private var lastFoldRows=-1;private var lastFoldCleared=-1L;private var foldAge=0
    private var reading=false
    private val authors=HashMap<String,String?>() // the text thread only
    private var lastCreatedAt=0L
    // Main thread: the messages shown (for the long-press menu), the reply or edit the next send is.
    private var shown:Map<String,FoldedMessage> = emptyMap()
    private var reactionsShown:Map<String,Map<String,String>> = emptyMap()
    private var replyTo:FoldedMessage?=null
    private var editing:FoldedMessage?=null
    /** A retry of the same edit or deletion keeps its creation time, so a lost reply never makes a conflicting revision. */
    private var pendingRevision:Pair<String,Long>?=null
    // Main thread: the picked messages (a long press) and the lines last shown, to redraw the picks at once.
    private val selected=LinkedHashSet<String>()
    private var lastLines:List<ChatLine> = emptyList()
    // The header as last read (kept in ScreenCache for the next opening). Main thread.
    private var headerTitle:String?=null
    private var headerPhoto:android.graphics.Bitmap?=null
    /** When the chat was opened, and whether its first look was logged. */
    private val openedAt=android.os.SystemClock.elapsedRealtime()
    private var firstLogged=false
    /** A background first look (prewarm): no view; the result only goes to ScreenCache. */
    private var headless=false
    /** A background read's last look it reads again (prewarm again): put only over that same one. */
    private var replacing:Snapshot?=null
    /** The first read after the opening is applied: what comes later rises in. */
    private var live=false
    @Volatile private var passParts=""
    /** The newest message of the others this screen marked seen (the text thread's). */
    private var seenMarked=0L
    /** The chat's seen mark as it was on opening (Long.MAX_VALUE: nothing was unread; -1 until read). Text thread. */
    @Volatile private var unreadFrom=-1L
    @Volatile private var unreadJumped=false
    /** The lines just marked their unread messages for the first time: the chat opens there (NativeChatView.openAt). */
    @Volatile private var openUnread=false
    /** The newest message of the others already heard (-1 until the first read: what is there on opening makes no sound);
     * the chat's sounds as last read and when (elapsed). Text thread; [soundsOn] read on Main too. */
    private var heardOther=-1L
    @Volatile private var soundsOn=false
    private var soundsReadAt=0L
    /** The history should be read on the next pass; when it was last read (elapsed). */
    @Volatile private var rowsWanted=true
    @Volatile private var rowsReadAt=0L
    /** The clearing mark as last read and when (elapsed time); null: read it on the next pass. */
    @Volatile private var clearedRead:Pair<Long,Long>?=null
    /** This phone cleared the chat (the plugin's native clearing): the next pass reads the mark again. */
    fun clearedChanged() { clearedRead=null } // the next pass folds again: the mark differs from the folded one
    /** Own messages' final delivery state (delivered, refused) by logical id, with the revision it is for (the text thread's). */
    private val finalStates by lazy { StateCache.of(cacheKey) }
    /** The last state read of own messages still on their way (sent, queued), with its revision, and when the older ones were
     * read last (elapsed) - the text thread's. */
    private val wayStates=HashMap<String,Pair<Long,String>>();private var olderStatesAt=0L
    /** The outbox: written by this screen since the last read, held rows of this chat at the last read, read when (elapsed). */
    @Volatile private var outboxDirty=true
    private var outboxHeld=false
    private var outboxReadAt=0L
    private fun firstShown(cached:Boolean) {
        if(firstLogged)return;firstLogged=true
        if(!headless) { StartSnapshot.finishBrand();com.skammessenger.history.NativeCreatingCover.finishWhole() } // An open chat after the code: the one mark finishes over it.
        runCatching { android.util.Log.w("SKAM","timing: chat shown "+(android.os.SystemClock.elapsedRealtime()-openedAt)+" ms"+(if(cached)" (from memory)" else " ("+passParts+")")) }
    }
    // The text thread only: the outbox is sent when the line comes up, and again at most every 30 s while it is up and the server refused it.
    private var outboxTried=0L
    // Photos: a small cache (main thread), the ids being loaded, the token (text thread) and one media thread.
    private val photos=object:LinkedHashMap<String,android.graphics.Bitmap>(16,.75f,true) {
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,android.graphics.Bitmap>?)=size>40 }
    private val loading=HashSet<String>();private val failedPhotos=HashSet<String>()
    @Volatile private var mediaToken:Pair<String,Long>?=null
    private val mediaThread=java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r,"skam-chat-media").apply { isDaemon=true } }
    /** A task on the media thread; false once the screen closed (its executor shut down) - never an exception on the text
     * thread, which would end the app (review 2026-10-20, 1). A failing task (out of memory, sodium) is dropped, not fatal. */
    private val MAX_FILE=12L*1024*1024-40 // The page's MAX_FILE_BYTES (the box adds 40).
    /** The camera's cache folder emptied: no plain photo outlives the chat that took it (a lock, process death). */
    private fun sweepCamera()=runCatching { java.io.File(activity.cacheDir,"camera").listFiles()?.forEach { it.delete() } }
    // The incoming voice messages kept when shown go on their own thread: a tap or a photo never waits behind them (review
    // 2026-11-03). [keep]: such a task.
    private val keepThread=java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r,"skam-chat-keep").apply { isDaemon=true } }
    private fun media(keep:Boolean=false,task:()->Unit):Boolean = try { (if(keep)keepThread else mediaThread).execute { try { task() } catch(_:Throwable) { } };true }
        catch(_:java.util.concurrent.RejectedExecutionException) { false }
    // Main thread: the dialogs this screen opened, dismissed with it (a lock never leaves names on the screen; review 2).
    private val dialogs=ArrayList<android.app.Dialog>()
    private fun <T:android.app.Dialog> held(dialog:T):T { dialogs.add(dialog);dialog.setOnDismissListener { dialogs.remove(dialog) };return dialog }
    // Main thread: the group authors' names as last read (the text thread keeps its own map; review 4).
    private var authorsShown:Map<String,String?> = emptyMap()
    private var onlineShown=false
    // A group's members for mentions: read at the open and again at most every 30 s (the text thread writes, both read).
    @Volatile private var members:List<ChatMentions.Member> = emptyList()
    private var membersRead=0L
    private var keys:Map<String,String> = emptyMap()
    /** The photos that stand in an album, drawn smaller (set with [lastLines]). */
    private var albumIds:Set<String> = emptySet()
    private fun albumIdsOf(lines:List<ChatLine>)=lines.flatMapTo(HashSet()) { l -> (l as? ChatLine.Bubble)?.album?.map { it.id } ?: emptyList() }
    // Main thread: the voice messages and files shown (by message id) and the one being fetched. The one playing is
    // VoicePlayback's; its bubble follows it.
    private var attachments:Map<String,ChatAttachment> = emptyMap()
    private var fetching:String?=null
    private val voiceChanged:()->Unit={ if(!closed.get())showLines() }
    // The attachments the server no longer has (it keeps them 24 hours): a tap then says so, not «could not» (any thread).
    private val gone=java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    // Main thread: the incoming voice messages asked once to be kept here when shown, as a shown photo is.
    private val voiceAsked=HashSet<String>()
    // «Автоматическое скачивание вложений» off: read once on the text thread; the attachments not fetched
    // for it (any thread) until tapped; the photos tapped (main thread); the messages whose voice came here since (main).
    @Volatile private var autoMedia:Boolean?=null
    private val untapped=java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val askedPhotos=HashSet<String>()
    private val fetchedHere=HashSet<String>()
    /** Files being downloaded by a tap: the share come so far, shown as a ring round its button. Main thread. */
    private val fileLoads=HashMap<String,Float>()
    // Main thread: the voice message being recorded (into memory: memfd, never a file).
    private var recorder:android.media.MediaRecorder?=null;private var recordFd:java.io.FileDescriptor?=null
    private var recordStart=0L;private var recordFull=false;private val levels=ArrayList<Int>()
    private val recordTick=object:Runnable { override fun run() {
        val r=recorder ?: return
        levels.add(runCatching { r.maxAmplitude }.getOrDefault(0))
        view.setRecordingTime(clock(android.os.SystemClock.elapsedRealtime()-recordStart))
        activityNotice("voice")
        // The track drawn live, filling from the left. Past
        // its first 4 s the whole take was squeezed into the 40 bars against its loudest moment - flat bars, one peak drifting
        // left. Now the newest 4 s move to the left as it records, on a fixed scale (a bar keeps its height). The message's own
        // track is still the whole take's (ChatVoice.waveform, at the stop).
        val n=levels.size
        val shown=if(n<=40)levels else levels.subList(n-40,n)
        view.setRecordingLevels(shown.map { ChatVoice.live(it) }+List(40-shown.size) { 0 })
        main.postDelayed(this,100)
    } }
    private var wasOnline=false
    private val observer=LifecycleEventObserver { _,event -> when(event) {
        Lifecycle.Event.ON_DESTROY -> close()
        // Back in front: what came meanwhile is read and marked seen now, not at the next safety pass (no polling).
        Lifecycle.Event.ON_RESUME -> if(!closed.get())refresh()
        Lifecycle.Event.ON_STOP -> dropVoice() // A voice message playing goes on with the screen off.
        else -> Unit
    } }
    /** It reads when something can have changed - a received message, edit, deletion, reaction or read marker
     * (NativeChange), a delivery tick (NativeChange.deliveryMoved), its own actions, coming back in front or out from under
     * another screen - and once every POLL_MS besides, for what has no event (invitations' states, the header's line). */
    private val poll=object:Runnable { override fun run() { if(closed.get())return;if(!source.alive()) { close();return };refresh(fromPoll=true)
        frames.refresh(listOfNotNull(source.peer));main.postDelayed(this,POLL_MS) } }
    /** A lock must end the chat at once, not at the next pass: checked often (a cheap check on the main thread, no vault
     * read); a chat looked at again (a card or a sheet over it closed) reads and marks seen at once. */
    private var lookedAt=true
    /** On ScreenWatch's beat (TECH-AUDIT-2026-11-24 A: a quarter second in front as before, a second with SKAM behind). */
    private var stopWatch:()->Unit={}
    private val watch=object:Runnable { override fun run() { if(closed.get())return;if(!source.alive()) { close();return }
        val now=!headless && cover.visibility==View.VISIBLE && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        if(now && !lookedAt)refresh();lookedAt=now } }
    private var stopDelivery:()->Unit={}
    @Volatile private var passes=0
    private var stopChange:()->Unit={}
    /** Links without the internet: the header's Wi-Fi / Bluetooth mark follows the direct link to this chat's contact. */
    private var stopLink:()->Unit={}
    /** The mark beside the name - Bluetooth or Wi-Fi while the contact is reached directly, the globe while
     * only the internet carries the chat (the test app, where the direct link is offered), nothing offline. Main. */
    private fun linkMark(peer:String) {
        if(peer==source.me) { view.setLink(null);return } // «Избранное»: nothing carries it anywhere
        val direct=com.skammessenger.link.LinkCourier.medium(peer)
        val shown=direct ?: if(LinkMode.offered(activity) && runCatching { source.online() }.getOrDefault(false))"globe" else null
        // Reached directly, how near the phone is.
        view.setLink(shown,if(direct!=null)com.skammessenger.link.LinkSession.bars(peer) else null)
    }
    /** The invitation being answered: the spinner stays until the link is up (at most 25 s), then the card goes. */
    private var inviteBusy=false
    private var inviteAsked=false
    private var inviteShown:Pair<String,String>?=null
    /** Off Main the contact's proposal, then the card on Main (none while the person has a way chosen for it). */
    private fun showInvite(peer:String) {
        if(inviteBusy) { if(com.skammessenger.link.LinkCourier.medium(peer)!=null) { inviteBusy=false;inviteShown=null;view.setLinkInvite(null,null) };return }
        if(inviteAsked)return
        inviteAsked=true
        source.run {
            val code=runCatching { source.linkInvite() }.getOrNull()
            val name=if(code==null)null else runCatching { source.name(peer) }.getOrNull() ?: view.titleText()
            main.post {
                inviteAsked=false
                if(closed.get() || inviteBusy)return@post
                if(code==null || name==null) { inviteShown=null;view.setLinkInvite(null,null);return@post }
                val way=activity.getString(when(code) { 2L->R.string.conn_invite_bluetooth;3L->R.string.conn_invite_wifi;else->R.string.conn_invite_auto })
                val icon=when(code) { 2L->"bluetooth";3L->"wifi";else->"swap" }
                val text=activity.getString(R.string.conn_invite,name,way);inviteShown=text to icon
                view.setLinkInvite(text,icon,onClose={ declineInvite() }) { acceptInvite(peer,code) }
            }
        }
    }
    private fun acceptInvite(peer:String,code:Long) {
        if(inviteBusy)return
        val (text,icon)=inviteShown ?: return
        inviteBusy=true;view.setLinkInvite(text,icon,busy=true,onClose={ declineInvite() })
        source.acceptLink(code) { ok ->
            if(closed.get())return@acceptLink
            if(!ok) { inviteBusy=false;toast(activity.getString(R.string.conn_permission));showInvite(peer);return@acceptLink }
            // Accepted: the circle spins until the phones meet, at most 25 s; the card then goes either way. The half goes over the link too now, so the phones connect when they are near
            // each other, with or without the internet - said when they have not met by then.
            main.postDelayed({ if(!closed.get() && inviteBusy) { inviteBusy=false;view.setLinkInvite(null,null)
                if(com.skammessenger.link.LinkCourier.medium(peer)==null)toast(activity.getString(R.string.conn_invite_later)) } },25_000)
            showInvite(peer)
        }
    }

    /** The card goes; a proposal not accepted yet is declined. */
    private fun declineInvite() {
        val accepted=inviteBusy
        inviteBusy=false;inviteShown=null;view.setLinkInvite(null,null)
        if(!accepted)source.run { runCatching { source.declineLink() } }
    }

    // The peer's frame and chip, as the page's chat header has them (asked again with the poll: they come with lookups).
    private val frames:FrameLooks=FrameLooks(source.me,{ keys,done -> source.frames(keys,done) }) {
        // «Избранное» wears no frame (its picture is a bookmark, not this account's avatar).
        if(!closed.get())source.peer?.takeIf { it!=source.me }?.let { p -> view.setFrame(frames.frame(p),frames.admin(p),frames.seed(p)) } }
    private fun mount() {
        view=NativeChatView(activity,ui,onBack=::close,onCall=source.call?.let { c -> { if(!closed.get() && source.alive())c() } },onSend=::send,onVoice=::startVoice,
            onAttach={ attachMenu() },
            // A message with a group's invite link: a tap asks to join (its menu stays on the long press).
            onTap={ line -> if(selected.isNotEmpty())toggle(line.key) else shown[line.key]?.let { m -> if(m.deleted || m.text.isNullOrEmpty() || !source.groupLink(m.text!!))menu(m) } },
            photoOf={ id -> photoOf(id) },
            gifOf={ id -> gifOf(id) },
            // While messages are picked, a tap anywhere on one picks it (the page's bubble capture), never its link or author.
            onLink={ line,link -> if(selected.isNotEmpty())toggle(line.key) else openLink(link) },
            onAuthor={ line -> if(selected.isNotEmpty())toggle(line.key) else line.authorAccount?.let { a -> if(!closed.get() && source.alive())source.openPerson(a) } },
            onPhoto={ line -> if(selected.isNotEmpty())toggle(line.key) else line.photoId?.let(::tapPhoto) },
            onAlbumPhoto={ line,id -> if(selected.isNotEmpty())toggle(line.key) else tapPhoto(id) },
            photoState={ id -> photoState(id) },
            onAttachment={ line -> if(selected.isNotEmpty())toggle(line.key)
                // A shared contact's card opens the person; a call's card calls back. The menu stays on the rest of the bubble.
                else if(line.contactCode!=null) { if(!closed.get() && source.alive())source.profileLink(line.contactCode) }
                else if(line.call!=null) source.call?.let { c -> if(!closed.get() && source.alive())c() }
                else attachments[line.key]?.let { a -> if(a.kind=="voice")toggleVoice(line.key,a) else openFile(line.key,a) } },
            onVoiceShown={ line -> keepVoice(line) },
            onLongPress={ line -> toggle(line.key) },
            onInvite={ line -> inviteAction(line) },
            onCamera={ if(!closed.get() && source.alive())takePhoto() },
            onForward={ line -> if(selected.isNotEmpty())toggle(line.key) else shown[line.key]?.let { m -> forward(listOf(m)) } },
            // A message swiped right to left is answered at once.
            onSwipeReply={ line -> if(selected.isEmpty() && !closed.get())shown[line.key]?.takeIf { !it.deleted && (!it.notice || it.isCall) }?.let { m -> startReply(m,keyboard=true) } })
        // A swipe left to right carries the whole screen with the finger; let go far enough and it slides on out (close).
        view.backTarget=cover
        val listed=ShownTitles.get(source.me,source.avatarId)
        view.setTitle(listed ?: activity.getString(R.string.chats_name_loading),activity.getString(R.string.chats_encrypted))
        listed?.let { t -> headerTitle=t;view.avatar.set(t.trim().take(1).uppercase(),AvatarTone.colors(source.avatarId),null) }
        source.profile?.let { open -> view.avatar.isClickable=true;view.avatar.contentDescription=activity.getString(R.string.contact_profile)
            view.avatar.setOnClickListener { if(!closed.get() && source.alive())open() }
            view.titleAction={ if(!closed.get() && source.alive())open() } }
        view.warningAction={ b -> if(!closed.get() && source.alive())fraudSheet(b) }
        source.menu?.let { open -> view.useMenu { anchor -> if(!closed.get() && source.alive())open(anchor) } }
        cover.addView(view,FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT))
        cover.translationZ=Motion.OVER_TABS;activity.addContentView(cover,ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT))
        // A wide window: the chat on the right of the list (TwoPane), again whenever the window's width changes.
        fitPane();(cover.parent as? View)?.addOnLayoutChangeListener(paneWatch)
        Open.count++;Open.keys.add(cacheKey)
        // This person's waiting messages are received before the rest of the queue.
        source.peer?.let { com.skammessenger.history.NativeIntakeFocus.peer=it }
        groupOf()?.toLongOrNull()?.let { com.skammessenger.history.NativeIntakeFocus.group=it }
        if(paneLeft>0)Motion.paneIn(cover) else Motion.pushIn(cover)
        stopInsets=ChatInsets.keepEdges(cover,view,view::fitEdges)
        cover.addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v:View)=Unit
            // Posted: closing removes this cover, and the parent may be walking its children now (review 2026-10-20, 11).
            override fun onViewDetachedFromWindow(v:View) { main.post { close() } }
        })
        back=object:OnBackPressedCallback(true) {
            // When Back would close the chat, the chat follows the finger to the right and the
            // list shows under it (Motion.follow, as the chat's own swipe back); let go short of it and the chat comes back.
            private fun closes()=!view.searching() && !view.emojiOpen() && selected.isEmpty() && editing==null && replyTo==null && paneLeft<=0
            private var following=false
            override fun handleOnBackStarted(e:androidx.activity.BackEventCompat) { following=closes() }
            override fun handleOnBackProgressed(e:androidx.activity.BackEventCompat) {
                if(following && !closed.get())Motion.follow(cover,e.progress*cover.width*.92f) }
            override fun handleOnBackCancelled() { if(following && !closed.get())Motion.followBack(cover);following=false }
            override fun handleOnBackPressed() {
            following=false
            // The smallest thing first (UI audit 2026-10-21): the search, the picked messages, the reply or the edit, then the chat.
            when {
                view.searching() -> view.closeSearch()
                view.emojiOpen() -> view.closeEmoji()
                selected.isNotEmpty() -> { selected.clear();showLines() }
                editing!=null -> { editing=null;view.hideBanner();view.input.setText("") }
                replyTo!=null -> { replyTo=null;view.hideBanner() }
                else -> close()
            } } }.also { activity.onBackPressedDispatcher.addCallback(activity,it) }
        activity.lifecycle.addObserver(observer);VoicePlayback.listen(voiceChanged)
        val side=(36f*activity.resources.displayMetrics.density).toInt()
        // The last look of this chat at once (ScreenCache), then the reads.
        ScreenCache.get(cacheKey)?.let { s ->
            shown=s.shown;reactionsShown=s.reactions;lastLines=s.lines;albumIds=albumIdsOf(s.lines);keys=s.keys;attachments=s.attachments;authorsShown=s.authors
            headerTitle=s.title;headerPhoto=s.photo
            s.title?.let { t -> s.subtitle?.let { subtitle=it };view.setTitle(t,subtitle.ifEmpty { activity.getString(R.string.chats_encrypted) })
                view.avatar.set(t.trim().take(1).uppercase(),AvatarTone.colors(source.avatarId),s.photo) }
            // Many new messages in the last look: the chat opens at the first of them, from its first frame.
            val mark=s.lines.indexOfFirst { it.key==UNREAD_KEY }
            if(mark>=0 && s.lines.size-mark>9) { unreadJumped=true;view.openAt(UNREAD_KEY) }
            showLines();firstShown(true)
        }
        readHeader()
        // The peer's photo kept after the chat opened (downloaded a moment later, or changed): the header shows it at once.
        source.peer?.let { p -> stopPhotoSignal=ProfilePhotoSignal.listen { peer -> if(peer==p)main.post { if(!closed.get())readHeader() } } }
        applyLook()
        frames.refresh(listOfNotNull(source.peer))
        main.post(poll);stopWatch=ScreenWatch.add(watch)
        // A received message: this chat reads again now, not at the next poll.
        // Only a change of this chat (or one that names no chat) reads it again.
        val chatKey=source.peer?.let { "dm:$it" } ?: groupOf()?.let { "group:$it" }
        stopChange=com.skammessenger.history.NativeChange.listenChats { which ->
            if(!closed.get() && (which==null || chatKey==null || chatKey in which))refresh() }
        stopDelivery=com.skammessenger.history.NativeChange.listenDelivery { if(!closed.get())refresh(fromPoll=true) }
        source.peer?.let { peer ->
            val mark={ if(!closed.get()) { linkMark(peer);showInvite(peer) } }
            stopLink=com.skammessenger.link.LinkCourier.watch { main.post(mark) };mark()
        }
        // What was read last shows at once; a group never read is
        // held out of sight until its rules come (2 s at most).
        // Without the line the rules cannot come, so the
        // composer shows at once; with it, it waits 0.7 s at most (the rules usually come sooner).
        val lastRead=chatKey()?.let { lastWrite[it] }
        if(lastRead!=null) view.setWriteBlocked(lastRead.ifEmpty { null })
        else if(source.peer==null && runCatching { source.online() }.getOrDefault(false)) {
            view.holdComposer();main.postDelayed({ if(!closed.get())view.releaseComposer() },700) }
        main.post(writeCheck) // A group's rules, a direct chat's person deleted or blocked.
        if(source.peer!=null)main.post(presenceTick)
        stopTyping=source.hearTyping { from,kind -> main.post {
            if(closed.get())return@post
            val who=if(source.peer==null)(authorsShown[from]?.let { "$it " } ?: "") else ""
            // Only the header says it; the three dots under the last message are gone.
            // What is being made - a voice message, a photo, a file - as Telegram says it.
            typingNow=true;view.setSubtitle(who+activity.getString(when(kind) { "voice" -> R.string.chats_typing_voice
                "photo" -> R.string.chats_typing_photo;"file" -> R.string.chats_typing_file;else -> R.string.chats_typing }))
            main.removeCallbacks(typingEnd);main.postDelayed(typingEnd,3000)
        } }
        view.input.addTextChangedListener(object:android.text.TextWatcher {
            override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int)=Unit
            override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int)=Unit
            override fun afterTextChanged(s:android.text.Editable?) {
                val now=System.currentTimeMillis()
                if(!s.isNullOrEmpty() && editing==null && now-typingSent>=2500) { typingSent=now;source.typing() }
                offerMentions()
            }
        })
    }

    private fun toast(text:String)=com.skammessenger.chats.AppNotice.show(activity,text)

    /** Reads the rows added since the last read, folds everything and shows it; marks the peer's newest message seen.
     * [first]: ahead of the queued background work (an opening, a poll); the history's further parts go behind it. */
    /** A refresh asked while a pass was reading (Main). */
    private var again=false
    /** Main: the pass is over; one that was asked meanwhile runs now. */
    private fun passEnded() {
        reading=false
        if(again && !closed.get()) { again=false;main.post { if(!closed.get())refresh(fromPoll=true) } }
    }
    private fun refresh(first:Boolean=true,fromPoll:Boolean=false,catchingUp:Boolean=false) {
        // The history is read when something can have changed it (a received message woke the
        // screen, this screen did something) and every 3 s besides - the 1 s poll alone no longer reads a page each time.
        // Wanted before the busy check: a wake during a pass is read by the next one.
        // A pass that only goes on reading the history (catchingUp) asks for no new rows: nothing changed for it.
        if(!fromPoll && !catchingUp)rowsWanted=true
        // Review 2026-11-24: a wake during a pass (a quick reply, a delivery tick) was dropped until the next 15 s pass since
        // the 1 s poll went (fb521df2); it now starts another pass as this one ends.
        if(reading) { again=true;return }
        reading=true
        val settling=if(settleAfterRead.isEmpty())emptySet() else HashSet(settleAfterRead)
        // Marked seen only while the person looks at the chat: not under the page's call screen, not in the background.
        val looking=!headless && cover.visibility==View.VISIBLE && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        val pass=Runnable {
            if(closed.get()) { main.post { reading=false };return@Runnable }
            passes++
            try {
                if(!cacheLooked) { cacheLooked=true
                    RowCache.get(cacheKey)?.let { (kept,seq) -> rows.addAll(kept);nextSequence=seq;historyRead=true } }
                fun readFrom(start:Long,into:MutableList<NativeRow>):Long {
                    var at=start;var guard=0
                    while(guard++<50) {
                        val page=source.page(at,100)
                        val messages=page.optJSONArray("messages") ?: JSONArray()
                        for(i in 0 until messages.length())messages.optJSONObject(i)?.let { RowParse.row(it) }?.let { into.add(it) }
                        val next=page.opt("nextSequence")
                        if(next is Number) at=next.toLong() else { at+=messages.length().toLong();break }
                    }
                    return at
                }
                val tRead=android.os.SystemClock.elapsedRealtime()
                val before=rows.size
                if(historyRead) { val at=android.os.SystemClock.elapsedRealtime()
                    if(rowsWanted || at-rowsReadAt>=3_000) { rowsWanted=false;rowsReadAt=at;nextSequence=readFrom(nextSequence,rows) } }
                else if(rows.isEmpty()) {
                    // The first look: the tail at once; the whole history on the next pass.
                    val tail=runCatching { source.tail(100) }.getOrNull()
                    rowsWanted=false
                    val messages=tail?.optJSONArray("messages")
                    if(messages!=null && tail.opt("nextSequence") !is Number) {
                        for(i in 0 until messages.length())messages.optJSONObject(i)?.let { RowParse.row(it) }?.let { rows.add(it) }
                        if(messages.length()<100) { nextSequence=messages.length().toLong();historyRead=true } // all of it
                    } else { nextSequence=readFrom(0,rows);historyRead=true }
                } else {
                    // The tail was shown: the history behind it, BACKLOG_PAGES pages a pass; once all of it is read it replaces
                    // the tail (the same rows and the older ones).
                    // Review 2026-10-25: the pass's pages count only together with their position (a failing page re-read
                    // them into the backlog again), and the tail is read again meanwhile (the screen stood still on the first
                    // tail: new, sent and changed rows waited for the whole history).
                    var at=backlogAt;var end=false;var pages=0;val part=ArrayList<NativeRow>()
                    while(pages++<BACKLOG_PAGES) {
                        // A page is ~0.1-0.2 s - a tap's reads and a closing do not wait for all five.
                        if(pages>1) { if(closed.get()) { main.post { reading=false };return@Runnable };source.yieldToTaps() }
                        val page=source.page(at,100)
                        val messages=page.optJSONArray("messages") ?: JSONArray()
                        for(i in 0 until messages.length())messages.optJSONObject(i)?.let { RowParse.row(it) }?.let { part.add(it) }
                        val next=page.opt("nextSequence")
                        if(next is Number) at=next.toLong() else { at+=messages.length().toLong();end=true;break }
                    }
                    backlog.addAll(part);backlogAt=at
                    if(end) { rows.clear();rows.addAll(backlog);backlog.clear();backlogAt=0L;nextSequence=at;historyRead=true }
                    // The
                    // tail is read again only when something changed meanwhile (a message came, this screen sent or marked one).
                    else if(rowsWanted) { rowsWanted=false;source.tail(100)?.optJSONArray("messages")?.let { messages ->
                        val tail=ArrayList<NativeRow>()
                        for(i in 0 until messages.length())messages.optJSONObject(i)?.let { RowParse.row(it) }?.let { tail.add(it) }
                        // The fold is kept by the rows' count, which a sliding tail keeps: it is folded again on a change.
                        if(tail.isNotEmpty() && tail!=rows) { rows.clear();rows.addAll(tail);lastFold=null }
                    } }
                }
                if(historyRead && rows.size!=before)RowCache.put(cacheKey,ArrayList(rows),nextSequence)
                val texts=FoldTexts(activity.getString(R.string.chats_unsupported),activity.getString(R.string.chats_unreadable),
                    activity.getString(R.string.chats_group_invite),{ d,o,s -> callText(d,o,s) },{ a,v -> if(!com.skammessenger.Store.wallet(activity))activity.getString(R.string.chats_not_in_play) else activity.getString(R.string.chats_gift,v+" "+a) },
                    activity.getString(R.string.chats_history_cleared),ttl={ mine,s -> ttlNotice(mine,s) })
                val tFold=android.os.SystemClock.elapsedRealtime()
                // The clearing mark changes
                // only by this phone's own clearing (clearedChanged); read again every 30 s besides.
                val cachedCleared=clearedRead?.takeIf { android.os.SystemClock.elapsedRealtime()-it.second<30_000 }?.first
                val cleared=cachedCleared ?: runCatching { source.cleared() }.onSuccess { clearedRead=it to android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L)
                val hidden=hiddenIds ?: runCatching { source.hidden() }.getOrDefault(emptySet()).also { hiddenIds=it }
                // A direct chat leaves out photos, files and voice its sender may not send this account (incoming-privacy.js).
                // Folded again only when rows came, the clearing moved or messages were hidden (and every 30 s for the incoming
                // choice of a direct chat and a group's administrators).
                val folded=lastFold?.takeIf { rows.size==lastFoldRows && cleared==lastFoldCleared && hidden===lastFoldHidden && ++foldAge<30 } ?: run {
                    val group=source.peer==null
                    // Review 2026-10-25: the rights' state is taken first, so rights read meanwhile never make a kept decision.
                    val known=group && runCatching { source.rightsKnown() }.getOrDefault(false)
                    val read=if(group)runCatching { source.moderators().orEmpty() to source.clearers().orEmpty() } else null
                    val moderators=read?.getOrNull()?.first.orEmpty();val clearers=read?.getOrNull()?.second.orEmpty()
                    // A failed read (or one without the owner) decides nothing for good: the next fold asks again.
                    val reliable=known && read?.isSuccess==true && moderators.isNotEmpty() && clearers.isNotEmpty()
                    moderatorsKnown=moderators
                    val kept=if(group)keptDecisions ?: runCatching { source.decisions() }.getOrDefault(emptyMap()).also { keptDecisions=it } else emptyMap()
                    (if(!group)NativeRowFold.fold(rows,texts,source.me) { p,k -> source.accepts(p,k) } else NativeRowFold.fold(rows,texts,source.me,group=true,moderators=moderators,clearers=clearers,kept=kept)
                        .also { r -> if(r.decided.isNotEmpty() && reliable && runCatching { source.keepDecisions(r.decided) }.isSuccess)keptDecisions=kept+r.decided })
                        .let { r -> if(cleared<=0L && hidden.isEmpty())r else r.copy(messages=r.messages.filter { it.ts>cleared && it.id !in hidden }) }
                        .also { lastFold=it;lastFoldRows=rows.size;lastFoldCleared=cleared;lastFoldHidden=hidden;foldAge=0 }
                }
                val tRest=android.os.SystemClock.elapsedRealtime()
                val own=folded.messages.filter { it.sender==source.me && !it.notice && !it.deleted }.takeLast(100)
                // A message's final state (delivered or refused, for its revision) is not asked again: only those on their way are.
                // S23 2026-11-24 («states» 0.6-0.8 s a pass: 100 own messages asked each time): one the other side read shows
                // «read» whatever its state - not asked; the newest 20 (and the last two minutes') every pass, the older ones on
                // their way every 10 s, their last state shown meanwhile.
                val readUpTo=source.peer?.let { folded.readUpTo[it] } ?: -1L
                val tick=android.os.SystemClock.elapsedRealtime();val recentFrom=own.size-20;val recentTs=System.currentTimeMillis()-120_000L
                val older=tick-olderStatesAt>=10_000L
                if(older)olderStatesAt=tick
                val ask=own.withIndex().filter { (i,m) -> val id=m.id.substringAfter(':')
                    finalStates[id]?.first!=m.revision && m.ts>readUpTo &&
                        (older || i>=recentFrom || m.ts>=recentTs || wayStates[id]?.first!=m.revision) }.map { it.value.id.substringAfter(':') }
                val asked=if(ask.isEmpty())emptyMap() else runCatching { source.delivery(ask) }.getOrDefault(emptyMap())
                val revisions=own.associate { it.id.substringAfter(':') to it.revision }
                for((id,state) in asked) revisions[id]?.let { r -> if(state=="delivered" || state=="refused")finalStates[id]=r to state else wayStates[id]=r to state }
                wayStates.keys.retainAll(revisions.keys)
                val states=HashMap<String,String>().apply { for(m in own) { val id=m.id.substringAfter(':')
                    (finalStates[id]?.takeIf { it.first==m.revision } ?: wayStates[id]?.takeIf { it.first==m.revision })?.let { put(id,it.second) } }
                    putAll(asked) }
                val peerRead=source.peer?.let { folded.readUpTo[it] } ?: 0L
                val newestOther=folded.messages.filter { it.sender!=source.me }.maxOfOrNull { it.ts }
                // What was unread when the chat opened gets «Непрочитанные сообщения»
                // above it - the seen mark read once, before this pass moves it.
                if(unreadFrom<0L) { val mark=runCatching { source.seenMark() }.getOrDefault(Long.MAX_VALUE)
                    unreadFrom=if(newestOther==null || newestOther<=mark)Long.MAX_VALUE else mark }
                // Only a newer message is marked; a failed write is tried again by the next pass.
                if(newestOther!=null && looking && newestOther>seenMarked)runCatching { source.seen(newestOther) }.onSuccess { seenMarked=newestOther }
                // A message coming in while the chat is looked at sounds - not what was there on opening, not
                // an old one that came late (a minute), not a call's line; the setting read every 10 s.
                val newestHeard=folded.messages.filter { it.sender!=source.me && !it.deleted && !it.notice && !it.isCall }.maxOfOrNull { it.ts }
                val heardBefore=heardOther;heardOther=maxOf(heardBefore,newestHeard ?: 0L)
                // 2026-11-24 (emulator: the setting was read every 10 s on every chat screen, the prewarmed ones under the list too
                // - up to 0.36 s of the lane each): read for a chat looked at only (its sent tone reads it too).
                if(looking) { val soundAt=android.os.SystemClock.elapsedRealtime()
                    if(soundsReadAt==0L || soundAt-soundsReadAt>10_000) { soundsReadAt=soundAt;soundsOn=runCatching { source.chatSounds }.getOrDefault(false) } }
                if(heardBefore>=0 && newestHeard!=null && newestHeard>heardBefore && looking && soundsOn && newestHeard>System.currentTimeMillis()-60_000)
                    main.post { if(!closed.get() && onTop())com.skammessenger.MessageSound.chat(activity,sent=false) }
                val tStates=android.os.SystemClock.elapsedRealtime()
                // A group names its authors (asked once each, from the vault).
                if(source.peer==null)for(m in folded.messages) if(m.sender!=source.me && !authors.containsKey(m.sender))
                    authors[m.sender]=runCatching { source.name(m.sender) }.getOrNull()
                // A reply's quote names who wrote the quoted message (asked once each).
                for(m in folded.messages) m.replyAuthor?.let { r -> if(r!=source.me && !authors.containsKey(r))authors[r]=runCatching { source.name(r) }.getOrNull() }
                // «Переслано от …» names the original author (asked once each).
                for(m in folded.messages) m.forwardedFrom?.let { f -> if(f!=source.me && !authors.containsKey(f))authors[f]=runCatching { source.name(f) }.getOrNull() }
                if(source.peer==null && System.currentTimeMillis()-membersRead>30_000) { membersRead=System.currentTimeMillis()
                    runCatching { source.members() }.getOrNull()?.let { members=it } }
                // Group invitation cards: who sent each and where it stands (the page's nativeInviteState).
                for(m in folded.messages) if(m.isInvite && m.inviteGroup!=null && m.inviteId!=null) {
                    if(!authors.containsKey(m.sender))authors[m.sender]=runCatching { source.name(m.sender) }.getOrNull()
                    // «joined» and «expired» are final: not read again every second.
                    if(m.sender!=source.me && !m.deleted && invites[m.id]!="joined" && invites[m.id]!="expired")
                        runCatching { source.inviteState(m.inviteGroup,m.inviteId) }.getOrNull()?.let { invites[m.id]=it }
                }
                val tNames=android.os.SystemClock.elapsedRealtime()
                val pending=if(headless)emptyList() else pendingRows(folded);val online=wasOnline;val names=HashMap(authors)
                // The header's line as the page keeps it current (chatlist.js renderHeader): network, verified, the members.
                val headerLeft=System.currentTimeMillis()-subtitleRead<5000
                val sub=if(headerLeft)null else { subtitleRead=System.currentTimeMillis();runCatching { source.subtitle() }.getOrNull() }
                // A group's name read with its line (emulator check 2026-11-19: a member's open chat kept the inviter's name after the
                // group's name arrived with its first key).
                val groupName=if(sub==null || source.peer!=null)null else runCatching { source.title() }.getOrNull()
                val other=runCatching { source.otherUnread() }.getOrDefault(0)
                // Read with the header line (every 5 s), not every second (review 2026-10-21: two vault reads a second).
                val addable=if(sub==null)null else source.peer!=null && runCatching { source.canAddContact() }.getOrDefault(false)
                val tHeader=android.os.SystemClock.elapsedRealtime()
                val lines=lines(folded,states,peerRead,HashMap(authors))+pending.map { (_,row) -> pendingLine(row) }
                // A tiny chat's pass still held the shared lane 0.35-1 s; a slow one says where it went.
                val tLines=android.os.SystemClock.elapsedRealtime()
                if(tLines-tRead>=300)runCatching { android.util.Log.w("SKAM","timing: chat pass "+(tLines-tRead)+" ms (read "+(tFold-tRead)+
                    ", fold "+(tRest-tFold)+", states "+(tStates-tRest)+", names "+(tNames-tStates)+", header "+(tHeader-tNames)+
                    ", lines "+(tLines-tHeader)+", "+rows.size+" rows)") }
                // Where a first look's time goes.
                if(!firstLogged)passParts="read "+(tFold-tRead)+", fold "+(tRest-tFold)+", rest "+(android.os.SystemClock.elapsedRealtime()-tRest)+" ms, "+rows.size+" rows"
                val byId=folded.messages.associateBy { it.id }
                val photoKeys=folded.messages.flatMap { m -> albumKeys(m) ?: listOfNotNull(if(m.mediaId!=null && m.mediaKey!=null)m.mediaId to m.mediaKey else null) }.toMap()
                val shownAttachments=folded.messages.mapNotNull { m -> m.attachment?.let { m.id to it } }.toMap()
                val more=!historyRead
                // A look made in the background keeps its «Непрочитанные сообщения» (nothing was seen): the opening starts there.
                if(headless) { main.post { passEnded();if(source.alive() && ScreenCache.get(cacheKey)===replacing && cacheKey !in Open.keys)
                    ScreenCache.put(cacheKey,Snapshot(lines,byId,folded.reactions,photoKeys,shownAttachments,names,headerTitle,subtitle,headerPhoto)) }
                    return@Runnable }
                main.post { passEnded();if(!closed.get()) { val same=lines==lastLines && settling.isEmpty();val before=lastLines
                    for(k in settling) { optimistic.remove(k);settleAfterRead.remove(k) }
                    shown=byId;reactionsShown=folded.reactions;lastLines=lines;albumIds=albumIdsOf(lines);keys=photoKeys;attachments=shownAttachments;authorsShown=names
                    if(folded.pinned!=null || pinnedId!=null)showPinned(folded.pinned) // its words follow an edit (review 2026-11-23)
                    ttlNow=folded.ttl
                    ScreenCache.put(cacheKey,Snapshot(lines.filter { it.key!=UNREAD_KEY },byId,folded.reactions,photoKeys,shownAttachments,names,headerTitle,subtitle,headerPhoto))
                    firstShown(false)
                    // The line came back: the photos that failed are tried again (once per return).
                    if(online && !onlineShown && failedPhotos.isNotEmpty()) { failedPhotos.clear();view.refreshPhotos() };onlineShown=online
                    VoicePlayback.item?.let { v -> if(v.chat==chatKey() && v.key !in shownAttachments)VoicePlayback.stop() } // Deleted.
                    // Nothing changed: the list is not drawn again (it redrew every message each second).
                    selected.retainAll(byId.filterValues { !it.deleted }.keys)
                    // A chat read for the first time while it still slides in shows its
                    // messages once the slide is over - their first layout (tens of ms) would stop the slide halfway.
                    val slideLeft=Motion.slidingUntil-android.os.SystemClock.uptimeMillis()
                    if(openUnread) { openUnread=false;view.openAt(UNREAD_KEY) }
                    if(!same) { if(!live && slideLeft>0)main.postDelayed({ if(!closed.get())showLines(quiet=true) },slideLeft) else showLines(quiet=!live) }
                    live=true
                    if(ChatNades.on && source.peer==null)throwFresh(before,lines)
                    view.setBackUnread(other)
                    if(headerLeft && !fromPoll && !headerFollow) { headerFollow=true
                        main.postDelayed({ headerFollow=false;if(!closed.get())refresh(fromPoll=true) },5_000L) }
                    if(!adding && addable!=null)view.setAddContact(addable) { addContact() }
                    // A group's line changed (its members): who may write is read again now, not at the next 30 s (a removal).
                    if(sub!=null && sub!=subtitle) { val was=subtitle;subtitle=sub;if(!typingNow)view.setSubtitle(shownSub(sub))
                        if(source.peer==null && was.isNotEmpty())recheckWrite() }
                    if(groupName!=null && groupName!=headerTitle) { headerTitle=groupName;view.setTitle(groupName,if(typingNow)view.subtitleText() else subtitle)
                        view.avatar.set(groupName.trim().take(1).uppercase(),AvatarTone.colors(source.avatarId),headerPhoto) }
                    emptyShown=lines.none { it is ChatLine.Bubble };view.setEmptyHint(if(emptyShown)emptyHint() else null)
                    focusKey?.let { k -> if(lines.any { it.key==k }) { focusKey=null;view.post { view.scrollTo(k) } } } } }
                // The tail was shown: the rest at once - after a pass that worked only (review 2026-10-25: a failing read
                // waits for the poll instead of spinning).
                if(more)main.post { if(!closed.get())refresh(first=false,catchingUp=true) }
            } catch(error:Throwable) {
                main.post { passEnded();if(!source.alive())close() }
            }
        }
        val accepted=if(first)source.runFirst(pass) else source.run(pass)
        if(!accepted) { reading=false;close() }
    }

    /** Text thread: someone else's voice message not on this phone while «Автоматическое скачивание» is off - it shows its
     * download button until tapped. */
    private fun voiceUntapped(id:String):Boolean {
        val auto=autoMedia ?: runCatching { source.autoMedia }.getOrDefault(true).also { autoMedia=it }
        return !auto && !runCatching { source.hasKept(id) }.getOrDefault(false)
    }
    // Each received message checked once
    // (id, revision, whether its sender is a contact) on the text thread; nothing leaves the phone.
    private val fraudSeen=java.util.concurrent.ConcurrentHashMap<String,String>()
    private val contactKnown=java.util.concurrent.ConcurrentHashMap<String,Pair<Boolean,Long>>()
    @Volatile private var fraudTrusted:Set<String> = emptySet()
    @Volatile private var fraudTrustedRead=0L
    private fun fraudWarning(m:FoldedMessage):String? {
        if(m.sender==source.me || m.notice || m.deleted || m.sender in fraudTrusted)return null
        val now=System.currentTimeMillis()
        val contact=contactKnown[m.sender]?.takeIf { now-it.second<30_000L }?.first
            ?: runCatching { source.isContact(m.sender) }.getOrDefault(true).also { contactKnown[m.sender]=it to now }
        val key="${m.id}:${m.revision}:$contact"
        fraudSeen[key]?.let { return it.ifEmpty { null } }
        val w=runCatching { com.skammessenger.antifraud.AntifraudCheck.warning(activity,m.text,m.attachment?.name,contact) }.getOrNull()
        if(fraudSeen.size>4000)fraudSeen.clear()
        fraudSeen[key]=w ?: "";return w
    }
    /** Main: a warning tapped - a report («Мошенничество» chosen) or «Это не мошенничество» (no warnings for this person). */
    private fun fraudSheet(b:ChatLine.Bubble) {
        val sender=shown[b.key]?.sender ?: return
        val choices=ArrayList<Pair<String,()->Unit>>()
        source.reportFraud?.let { report -> choices.add(activity.getString(R.string.af_report) to { report(sender) }) }
        choices.add(activity.getString(R.string.af_not_fraud) to {
            fraudTrusted=fraudTrusted+sender
            source.run(Runnable { runCatching { source.trustFraud(sender) } })
            toast(activity.getString(R.string.af_trusted));refresh() })
        NativeChoiceSheet.show(activity,activity.getString(R.string.af_sheet_title),b.warning,choices,activity.getString(R.string.af_close))
    }
    private fun lines(folded:NativeRowFold.Result,states:Map<String,String>,peerRead:Long,names:Map<String,String?>):List<ChatLine> {
        val zone=TimeZone.getDefault();val now=System.currentTimeMillis();val locale=Locale.getDefault()
        if(now-fraudTrustedRead>10_000L) { fraudTrustedRead=now;runCatching { source.fraudTrusted() }.getOrNull()?.let { fraudTrusted=it } }
        val shown=folded.messages.filter { !it.deleted }
        val byId=shown.associateBy { it.id }
        val deletedIds=folded.messages.filter { it.deleted }.mapTo(HashSet()) { it.id }
        // The day chips in the language's own order («28. Oktober», not «28 Oktober»); English as its texts, British.
        val dayLocale=if(locale.language=="en" && locale.country.isEmpty())Locale.UK else locale
        val dayPatterns=runCatching { android.text.format.DateFormat.getBestDateTimePattern(dayLocale,"dMMMM") to
            android.text.format.DateFormat.getBestDateTimePattern(dayLocale,"dMMMMy") }.getOrNull()
        val placed=ChatLayout.place(shown,{ it.ts },{ it.sender },{ !it.notice },true,
            { ts -> ChatLayout.dayLabel(ts,now,zone,activity.getString(R.string.chats_today),activity.getString(R.string.chats_yesterday),locale,dayPatterns) },zone)
        val time=ChatTime.clock(activity,locale,zone) // the phone's 12 or 24 hours
        // A group this account was added to says by whom, at its start (an automatic join shows no card).
        val added=runCatching { source.addedBy() }.getOrNull()
        // Several forwarded together - the same sender,
        // the same original author, within a minute - are named once, on the first of them.
        var before:FoldedMessage?=null
        val items:List<ChatLine> = placed.map { p -> when(p) {
            is ChatLayout.Placed.Day -> { before=null;ChatLine.Day("day:"+p.key,p.label) }
            is ChatLayout.Placed.Item -> if(p.value.service) { before=null;ChatLine.Day("svc:"+p.value.id,p.value.text.orEmpty()) } else {
                val m=p.value;val mine=m.sender==source.me
                val prev=before;before=m
                val sameForward=m.forwardedFrom!=null && prev!=null && prev.sender==m.sender && prev.forwardedFrom==m.forwardedFrom &&
                    Math.abs(m.ts-prev.ts)<60_000L && !prev.deleted
                val state=states[m.id.substringAfter(':')]
                // «queued»: not on the server yet - the clock, as an outbox row (emulators 2026-11-19: sent with the server down,
                // a group message showed ✓ as if the server had it).
                val ticks=if(!mine || m.notice)null else if(state=="refused")"refused" else if(peerRead>=m.ts)"read" else when(state) {
                    "delivered" -> "delivered";"queued" -> "pending";null -> null;else -> "sent" }
                val reactions=folded.reactions[m.id]?.values?.groupingBy { it }?.eachCount()?.entries?.joinToString(" ") { (e,n) -> if(n>1)"$e $n" else e }.orEmpty()
                // A quoted photo, voice message or file is named here, in this phone's language (its quote may be empty: owner
                // 2026-11-01, replies to them showed no quote); a quoted text keeps the words it had when it was answered.
                val target=m.replyId?.let { byId[it] }
                // An answered text edited since shows its new words, as Telegram's quote does (Fold5 2026-11-19: «змінено» above,
                // the old words in the answer's quote). A deleted one is «Сообщение удалено», as Telegram's.
                val replyQuote=m.replyId?.takeIf { it in deletedIds }?.let { activity.getString(R.string.chats_deleted) }
                    ?: target?.takeIf { it.attachment!=null || it.mediaKind!=null }?.let(::quotedText)
                    ?: target?.takeIf { it.editedAt!=null && !it.deleted }?.let(::quotedText)?.takeIf { it.isNotEmpty() }
                    ?: m.replyText?.takeIf { it.isNotEmpty() } ?: target?.let(::quotedText)?.takeIf { it.isNotEmpty() }
                val attachment=m.attachment?.let { a -> if(a.kind=="voice")ChatLine.AttachmentLine("voice","",clock(a.durationMs ?: 0L),a.waveform,
                        download=!mine && voiceUntapped(a.id),durationMs=a.durationMs ?: 0L)
                    else ChatLine.AttachmentLine("file",a.name ?: activity.getString(R.string.chats_file),android.text.format.Formatter.formatShortFileSize(activity,a.bytes),
                        download=!runCatching { source.hasKept(a.id) }.getOrDefault(false)) }
                // A shared contact is drawn as a card (its two lines of text are what an older app shows).
                val shared=if(m.notice || m.deleted || m.isInvite || m.isCall || m.mediaId!=null || m.mediaKind!=null || attachment!=null)null else ContactShare.parse(m.text)
                ChatLine.Bubble(m.id,mine,m.text.orEmpty().let { body -> if(m.mediaId!=null || attachment!=null)body else m.mediaKind?.let { kind -> mediaLabel(kind)+(if(body.isNotEmpty())": $body" else "") } ?: body },
                    time.format(java.util.Date(m.ts)),ticks,replyQuote,m.editedAt!=null,m.deleted,reactions,p.seriesStart,p.seriesEnd,
                    author=if(source.peer==null && !mine && p.seriesStart && !m.notice)(names[m.sender] ?: activity.getString(R.string.chats_no_name)) else null,
                    authorAccount=if(source.peer==null && !mine && p.seriesStart && !m.notice)m.sender else null,
                    mentionsMe=!mine && m.mentions?.contains(source.me)==true,
                    replyAuthor=replyQuote?.let { _ -> m.replyAuthor?.let { r -> if(r==source.me)activity.getString(R.string.chats_you) else names[r] ?: activity.getString(R.string.chats_no_name) } },
                    photoId=m.mediaId,photoWidth=m.mediaWidth,photoHeight=m.mediaHeight,photoThumb=m.mediaThumb,gif=m.mediaKind=="gif",attachment=attachment,replyTo=m.replyId,
                    album=albumCells(m),warning=fraudWarning(m),
                    invite=if(m.isInvite)inviteCard(m,names) else null,
                    call=if(m.isCall)callCard(m) else shared?.let { ChatLine.CallCard(it.first,activity.getString(R.string.chats_contact),false,icon="profile") },
                    contactCode=shared?.second,
                    nade=if(source.peer==null && !m.notice && m.mediaId==null && m.mediaKind==null && attachment==null && m.editedAt==null && nades?.may(m.sender)==true)ChatNades.kind(m.text) else null,
                    mentionSpans=m.mentions?.takeIf { it.isNotEmpty() && !m.deleted && m.mediaId==null && attachment==null }?.let { tagged ->
                        ChatMentions.spans(m.text.orEmpty(),tagged,members).map { (s,e,who) -> Triple(s,e,who==source.me) } } ?: emptyList(),
                    // «Переслано» for this account's own words, «Переслано от» and the name (in bold) for someone else's.
                    forwarded=m.forwardedFrom?.takeIf { !sameForward }?.let { f -> if(f==source.me)activity.getString(R.string.chats_forwarded)
                        else activity.getString(R.string.chats_forwarded_from,names[f] ?: activity.getString(R.string.chats_no_name)) },
                    forwardedName=m.forwardedFrom?.takeIf { !sameForward && it!=source.me }?.let { f -> names[f] ?: activity.getString(R.string.chats_no_name) })
            }
        } }
        // «Непрочитанные сообщения» over the first message that was unread on opening; a long run opens at it (owner
        // 2026-12-01: read from the first new message on, not from the end), a chat read for the first time too (at its first
        // message). Only once that first new message is surely among the lines: a message read before it, or the whole history.
        val from=unreadFrom
        val firstNew=if(from<0L || from==Long.MAX_VALUE)-1 else items.indexOfFirst { l -> l is ChatLine.Bubble && byId[l.key]?.let { it.sender!=source.me && !it.notice && it.ts>from }==true }
        val long=firstNew>=0 && items.size-firstNew>8
        val surely=firstNew>=0 && (historyRead || items.take(firstNew).any { it is ChatLine.Bubble })
        val marked=if(surely && (firstNew>1 || (firstNew==1 && items[0] !is ChatLine.Day) || long)) {
            if(!unreadJumped) { unreadJumped=true;if(long)openUnread=true }
            items.take(firstNew)+ChatLine.Day(UNREAD_KEY,activity.getString(R.string.chats_unread_since))+items.drop(firstNew)
        } else items
        // Under the first day's date, not above it (UI audit 2026-10-31: «… added you» stood over «28 October»).
        if(added==null)return marked
        val at=if(marked.firstOrNull() is ChatLine.Day)1 else 0
        return marked.take(at)+ChatLine.Day("added",added)+marked.drop(at)
    }
    // A group invitation's state by message id (written on the text thread, where lines() reads it) and the ones being joined.
    private val invites=java.util.concurrent.ConcurrentHashMap<String,String>()
    private val joining=java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String,Boolean>())
    private fun inviteCard(m:FoldedMessage,names:Map<String,String?>):ChatLine.InviteCard {
        val sub=activity.getString(R.string.chats_invite_from,names[m.sender] ?: activity.getString(R.string.chats_no_name))
        if(m.sender==source.me)return ChatLine.InviteCard(sub,note=activity.getString(R.string.chats_invite_sent))
        if(m.id in joining)return ChatLine.InviteCard(sub,button=activity.getString(R.string.chats_invite_joining),busy=true)
        return when(invites[m.id]) {
            "joined" -> ChatLine.InviteCard(sub,button=activity.getString(R.string.chats_invite_open))
            "accepted" -> ChatLine.InviteCard(sub,note=activity.getString(R.string.chats_invite_accepted))
            "expired" -> ChatLine.InviteCard(sub,note=activity.getString(R.string.chats_invite_expired))
            "open" -> ChatLine.InviteCard(sub,button=activity.getString(R.string.chats_invite_join))
            else -> ChatLine.InviteCard(sub,note=activity.getString(R.string.chats_invite_checking))
        }
    }
    /** The card's button: join (the server records the acceptance, the owner's phone adds this account) or open the group. */
    private fun inviteAction(line:ChatLine.Bubble) {
        val m=shown[line.key] ?: return
        val group=m.inviteGroup ?: return
        if(invites[m.id]=="joined") { if(!closed.get() && source.alive())source.openGroup(group);return }
        if(invites[m.id]!="open" || !joining.add(m.id))return
        refresh()
        val accepted=source.run {
            val ok=runCatching { source.acceptInvite(m.sender,m.id) }.isSuccess
            if(ok)m.inviteId?.let { id -> runCatching { source.inviteState(group,id) }.getOrNull()?.let { invites[m.id]=it } }
            main.post { joining.remove(m.id);if(closed.get())return@post
                toast(activity.getString(if(ok)R.string.chats_invite_accepted_toast else R.string.chats_invite_failed));refresh() }
        }
        if(!accepted)joining.remove(m.id)
    }
    private fun mediaLabel(kind:String)=activity.getString(when(kind) { "photo","album" -> R.string.chats_photo;"voice" -> R.string.chats_voice_message;"gif" -> R.string.chats_gif;else -> R.string.chats_file })
    /** What a reply quotes of [m]: its words, and for a photo, voice message or file what it is. */
    private fun quotedText(m:FoldedMessage):String {
        // Review 2026-11-24: a call is «Звонок» to both sides (the replier's «Пропущенный» is the other's «Нет ответа»).
        if(m.isCall)return activity.getString(R.string.chats_call_short)
        val words=m.text.orEmpty().trim();val a=m.attachment;val kind=m.mediaKind
        val what=when {
            a?.kind=="voice" -> activity.getString(R.string.chats_voice_message)+" · "+clock(a.durationMs ?: 0L)
            a!=null -> a.name ?: activity.getString(R.string.chats_file)
            kind!=null -> mediaLabel(kind)
            else -> return words
        }
        return if(words.isEmpty())what else "$what: $words"
    }
    /** A call as its own card - what happened, then how long it lasted or a tap to call back. */
    private fun callCard(m:FoldedMessage):ChatLine.CallCard {
        val out=m.callDirection=="out"
        val title=activity.getString(when(m.callOutcome) {
            "answered" -> if(out)R.string.chats_call_out_short else R.string.chats_call_in_short
            "declined" -> if(out)R.string.chats_call_declined_out else R.string.chats_call_declined_in
            "cancelled" -> R.string.chats_call_cancelled
            else -> if(out)R.string.chats_call_no_answer else R.string.chats_call_missed }).removePrefix("📞").trim()
        val seconds=m.callSeconds ?: 0
        val sub=if(m.callOutcome=="answered")"%d:%02d".format(seconds/60,seconds%60) else activity.getString(R.string.chats_call_back)
        return ChatLine.CallCard(title,sub,missed=!out && m.callOutcome!="answered")
    }
    private fun callText(direction:String,outcome:String,seconds:Int?):String = when(outcome) {
        "answered" -> activity.getString(if(direction=="out")R.string.chats_call_out else R.string.chats_call_in,"%d:%02d".format((seconds ?: 0)/60,(seconds ?: 0)%60))
        "declined" -> activity.getString(if(direction=="out")R.string.chats_call_declined_out else R.string.chats_call_declined_in)
        "cancelled" -> activity.getString(R.string.chats_call_cancelled)
        else -> activity.getString(if(direction=="out")R.string.chats_call_no_answer else R.string.chats_call_missed)
    }

    /** The text thread: this chat's outbox rows not yet in its history; those in it are removed, the rest sent again every 5 s. */
    private fun pendingRows(folded:NativeRowFold.Result):List<Pair<String,JSONObject>> {
        // A direct chat's rows, or a group's.
        val type=if(source.peer!=null)"dm" else "group"
        val peer=source.peer ?: groupOf() ?: return emptyList()
        val ids=folded.messages.mapTo(HashSet()) { it.id }
        val out=ArrayList<Pair<String,JSONObject>>()
        val readAt=android.os.SystemClock.elapsedRealtime()
        if(!outboxDirty && !outboxHeld && readAt-outboxReadAt<5_000)return emptyList()
        outboxDirty=false;outboxReadAt=readAt
        for((id,json) in runCatching { source.outbox() }.getOrDefault(emptyList())) {
            val row=runCatching { JSONObject(json) }.getOrNull() ?: continue
            val target=row.optJSONObject("target") ?: continue
            if(row.optString("kind")!="text" || target.optString("type")!=type || target.optString("id")!=peer)continue
            if(source.me+":"+row.optString("nativeId") in ids) { runCatching { source.outboxRemove(id) };continue }
            out.add(id to row)
        }
        val now=System.currentTimeMillis();val online=runCatching { source.online() || source.linked() || source.relayed() }.getOrDefault(false)
        if(out.isNotEmpty() && online && !peerUnreachable && (!wasOnline || now-outboxTried>=30_000)) { outboxTried=now;for((id,row) in out)sendRow(id,row) }
        wasOnline=online;outboxHeld=out.isNotEmpty()
        return out.sortedBy { it.second.optLong("ts") }
    }
    /** One outbox row through the native queue (the same logical id and time every try: never a second message). */
    private fun sendRow(id:String,row:JSONObject):Boolean {
        val content=JSONObject().put("type","text").put("text",row.optString("text"))
        row.optJSONObject("nativeReply")?.let { content.put("reply",it) }
        row.optJSONArray("nativeMentions")?.let { content.put("mentions",it) }
        val result=runCatching { source.sendContent(row.optString("nativeId"),0,row.optLong("ts"),content) }
        val refusal=result.getOrNull()
        if(result.isFailure || refusal==HELD)return false
        // Gone (a group refused it for good): the row goes, and says why once.
        runCatching { source.outboxRemove(id) }
        if(refusal!=null)main.post { if(!closed.get())toast(refusalText(refusal)) }
        return true
    }
    /** The open group's id (its avatar id is "group:" and the id); null in a direct chat. */
    private fun groupOf():String?=source.avatarId.takeIf { source.peer==null && it.startsWith("group:") }?.removePrefix("group:")?.takeIf { it.toLongOrNull()!=null }
    private fun pendingLine(row:JSONObject)=ChatLine.Bubble("outbox:"+row.optString("id"),true,row.optString("text"),
        ChatTime.clock(activity).format(java.util.Date(row.optLong("ts"))),if(peerUnreachable)"refused" else "pending",
        row.optJSONObject("nativeReply")?.optString("quote"))
    /** The chat's photos full screen (NativePhotoViewer: zoom, pan, the previous and next photo, a swipe down closes), from
     * [id]: the small preview at once, the full size when it comes. The chat's lock closes it. */
    private fun viewPhoto(id:String) {
        if(keys[id]==null)return
        val ids=lastLines.flatMap { l -> (l as? ChatLine.Bubble)?.let { b -> b.album?.map { it.id } ?: listOfNotNull(b.photoId) } ?: emptyList() }
            .filter { keys.containsKey(it) }.distinct().ifEmpty { listOf(id) }
        val side=maxOf(activity.resources.displayMetrics.widthPixels,activity.resources.displayMetrics.heightPixels).coerceAtMost(2560)
        val holder=arrayOfNulls<NativePhotoViewer>(1)
        val viewer=NativePhotoViewer(activity,ui,ids,ids.indexOf(id).coerceAtLeast(0),{ p -> photos[p] ?: photoOf(p) },{ p,done ->
            val key=keys[p]
            askedPhotos.add(p) // Seen full size: its bubble's own load is the person's too (review: no download button after).
            val accepted=key!=null && plainOf(p,key,"photo",asked=true) { plain ->
                val got=plain?.let { b -> try { ChatMedia.decode(b,side) } finally { b.fill(0) } }
                main.post { if(closed.get()) { got?.let { if(it.isMutable)it.eraseColor(0);it.recycle() };done(null) } else done(got) }
            }
            if(!accepted)done(null)
        },{ !closed.get() && source.alive() },{ p -> photoMenu(p) { holder[0]?.close() } }) { holder[0]?.let { dialogs.remove(it.dialog) } }
        holder[0]=viewer;dialogs.add(viewer.dialog)
        viewer.show()
    }
    /** The viewer's «⋮»: save to the gallery, share, forward the photo's message. */
    private fun photoMenu(id:String,closeViewer:()->Unit):List<Pair<String,(android.graphics.Bitmap?)->Unit>> {
        val key=lastLines.firstOrNull { l -> (l as? ChatLine.Bubble)?.let { b -> b.photoId==id || b.album?.any { it.id==id }==true }==true }?.key
        val out=ArrayList<Pair<String,(android.graphics.Bitmap?)->Unit>>()
        out.add(activity.getString(R.string.photo_menu_save) to { b -> photoTask(b,{ bmp -> PhotoActions.save(activity,bmp) }) { ok -> toast(activity.getString(if(ok)R.string.photo_saved else R.string.photo_save_failed)) } })
        out.add(activity.getString(R.string.photo_menu_share) to { b -> photoTask(b,{ bmp -> PhotoActions.share(activity,bmp,activity.getString(R.string.photo_menu_share)) }) { ok -> if(!ok)toast(activity.getString(R.string.photo_save_failed)) } })
        if(key!=null)out.add(activity.getString(R.string.photo_menu_forward) to { _ -> closeViewer();selected.clear();selected.add(key);forwardSelected() })
        return out
    }
    /** The chat's time now in seconds (0: off), as the last fold said. */
    @Volatile private var ttlNow=0L
    /** The notice of a change: «Вы включили автоудаление: 1 день», «Автоудаление выключено» (no names: the fold runs off Main). */
    private fun ttlNotice(mine:Boolean,seconds:Long):String = when {
        seconds<=0L -> activity.getString(if(mine)R.string.ttl_notice_off_mine else R.string.ttl_notice_off)
        else -> activity.getString(if(mine)R.string.ttl_notice_on_mine else R.string.ttl_notice_on,ttlName(seconds))
    }
    private fun ttlName(seconds:Long)=activity.getString(when(seconds) { 86_400L -> R.string.ttl_day;604_800L -> R.string.ttl_week
        2_592_000L -> R.string.ttl_month;else -> R.string.ttl_off })
    /** Whether this account may change the chat's time here: a direct chat's either side, a group's moderators. */
    fun ttlAllowed()=TTL_SEND && !closed.get() && (source.peer!=null || source.me in moderatorsKnown)
    /** The ⋮ menu's «Автоудаление»: off, a day, a week or a month; a change goes as a quiet control message, as a pin. */
    fun askTtl() {
        if(!ttlAllowed())return
        val choices=com.skammessenger.ratchet.DmChatContent.TTL_CHOICES.sorted()
        val labels=choices.map { ttlName(it) }.toTypedArray()
        val d=held(android.app.AlertDialog.Builder(activity).setTitle(R.string.ttl_title)
            .setSingleChoiceItems(labels,choices.indexOf(ttlNow).coerceAtLeast(0)) { dialog,which ->
                dialog.dismiss()
                val s=choices[which]
                if(s!=ttlNow && !closed.get())dispatch(logicalId(),0,nextCreatedAt(),JSONObject().put("type","ttl").put("seconds",s),restore=null) { }
            }.setNegativeButton(R.string.chats_cancel,null).create())
        com.skammessenger.ScreenCapturePolicy.follow(activity,d.window);ui.showSteady(d)
    }
    /** The message pinned now ("author:logicalId"), as the last fold said. */
    @Volatile private var pinnedId:String?=null
    /** A pin (or its removal) sent as a quiet control message, as a reaction is. */
    private fun pinMessage(author:String,logical:String,on:Boolean) {
        if(closed.get())return
        val content=JSONObject().put("type","pin").put("target",JSONObject().put("author",author).put("logicalId",logical)).put("pinned",on)
        dispatch(logicalId(),0,nextCreatedAt(),content,restore=null) { }
    }
    /** Main: the bar under the header for [id] (null: none). */
    private fun showPinned(id:String?) {
        pinnedId=id
        val m=id?.let { shown[it] }
        if(m==null) { view.setPinned(null,"",{},null);return }
        val may=PINS_SEND && (source.peer!=null || source.me in moderatorsKnown)
        view.setPinned(id,quotedText(m).ifEmpty { activity.getString(R.string.chats_pinned_message) },{ if(!closed.get())view.scrollTo(id) },
            if(may) { { pinMessage(m.sender,logicalOf(m),false) } } else null)
    }
    /** «Сохранить в галерею» from a photo message's menu: each photo of it opened full
     * size and saved to Pictures/SKAM; one line says how it went. */
    private fun savePhotos(ids:List<String>) {
        val side=maxOf(activity.resources.displayMetrics.widthPixels,activity.resources.displayMetrics.heightPixels).coerceAtMost(4096)
        val left=java.util.concurrent.atomic.AtomicInteger(ids.size);val failed=java.util.concurrent.atomic.AtomicBoolean(false)
        val one={ ok:Boolean -> if(!ok)failed.set(true)
            if(left.decrementAndGet()==0)main.post { if(!closed.get())toast(activity.getString(if(failed.get())R.string.photo_save_failed else R.string.photo_saved)) } }
        for(p in ids) {
            val key=keys[p];askedPhotos.add(p)
            val accepted=key!=null && plainOf(p,key,"photo",asked=true) { plain ->
                val bmp=plain?.let { b -> try { runCatching { ChatMedia.decode(b,side) }.getOrNull() } finally { b.fill(0) } }
                val ok=bmp!=null && runCatching { PhotoActions.save(activity,bmp) }.getOrDefault(false)
                bmp?.let { if(it.isMutable)it.eraseColor(0);it.recycle() }
                one(ok)
            }
            if(!accepted)one(false)
        }
    }
    /** [work] on a copy of [shown] off the main thread; its answer posted back (null: nothing to work on). */
    private fun photoTask(shown:android.graphics.Bitmap?,work:(android.graphics.Bitmap)->Boolean,done:(Boolean)->Unit) {
        val copy=shown?.takeIf { !it.isRecycled }?.let { runCatching { it.copy(android.graphics.Bitmap.Config.ARGB_8888,false) }.getOrNull() }
        if(copy==null) { done(false);return }
        Thread({ val ok=runCatching { work(copy) }.getOrDefault(false);copy.recycle()
            main.post { if(!closed.get())done(ok) } },"skam-photo-action").apply { isDaemon=true }.start()
    }
    /** Main thread: GIFs that play (Android 9+), a few at a time; their bytes stay with them while they play. */
    private val gifs=object:LinkedHashMap<String,android.graphics.drawable.Drawable>(8,.75f,true) {
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,android.graphics.drawable.Drawable>?):Boolean {
            if(size<=6)return false
            (eldest?.value as? android.graphics.drawable.Animatable)?.stop();return true } }
    private val gifLoading=HashSet<String>();private val gifFailed=HashSet<String>()
    /** Main thread: a GIF's moving picture if loaded; otherwise its loading starts (its still photo shows meanwhile). */
    private fun gifOf(id:String):android.graphics.drawable.Drawable? {
        gifs[id]?.let { return it }
        if(android.os.Build.VERSION.SDK_INT<28 || id in gifLoading || id in gifFailed || closed.get())return null
        if(id in untapped && id !in askedPhotos)return null // Waits for a tap (automatic download off).
        val key=keys[id] ?: return null
        gifLoading.add(id)
        val side=(activity.resources.displayMetrics.widthPixels*.7f).toInt().coerceAtLeast(320)
        val accepted=plainOf(id,key,"gif",asked=id in askedPhotos) { plain ->
            val d=plain?.let { p -> runCatching {
                android.graphics.ImageDecoder.decodeDrawable(android.graphics.ImageDecoder.createSource(java.nio.ByteBuffer.wrap(p))) { decoder,info,_ ->
                    val big=maxOf(info.size.width,info.size.height);if(big>side)decoder.setTargetSampleSize(maxOf(1,big/side)) } }.getOrNull() }
            // Only a moving picture keeps its bytes (it reads them while it plays); otherwise they are wiped now (review).
            if(d !is android.graphics.drawable.AnimatedImageDrawable)plain?.fill(0)
            main.post {
                gifLoading.remove(id)
                if(closed.get()) { (d as? android.graphics.drawable.Animatable)?.stop();return@post }
                if(d is android.graphics.drawable.AnimatedImageDrawable) { gifs[id]=d;view.refreshPhotos() } else if(id !in untapped)gifFailed.add(id)
            }
        }
        if(!accepted)gifLoading.remove(id)
        return null
    }
    /** Main thread: the photo if loaded; otherwise its loading starts (once; a failed one, or one waiting for a tap with
     * «Автоматическое скачивание» off, only when [asked]). */
    /** An album's photos: id, sent size and blurred preview, in order. */
    private fun albumCells(m:FoldedMessage):List<ChatLine.AlbumCell>? {
        if(m.mediaKind!="album")return null
        val items=runCatching { JSONObject(m.mediaJson ?: return null).optJSONArray("items") }.getOrNull() ?: return null
        return (0 until items.length()).mapNotNull { n -> items.optJSONObject(n)?.let { o ->
            o.optString("id").takeIf { it.isNotEmpty() }?.let { id -> ChatLine.AlbumCell(id,o.optInt("width"),o.optInt("height"),o.optString("thumb").takeIf { it.isNotEmpty() }) } } }
            .takeIf { it.size>=2 }
    }
    /** Each album photo's id and key, so every one of them loads as a single photo does. */
    private fun albumKeys(m:FoldedMessage):List<Pair<String,String>>? {
        if(m.mediaKind!="album")return null
        val items=runCatching { JSONObject(m.mediaJson ?: return null).optJSONArray("items") }.getOrNull() ?: return null
        return (0 until items.length()).mapNotNull { n -> items.optJSONObject(n)?.let { o ->
            val id=o.optString("id");val key=o.optString("key");if(id.isEmpty() || key.isEmpty())null else id to key } }
    }
    private fun photoOf(id:String,asked:Boolean=false):android.graphics.Bitmap? {
        photos[id]?.let { return it }
        val key=keys[id] ?: return null
        // Its box came over the direct link after it was tried: tried again now.
        if(id in failedPhotos && ChatMedia.arrived.remove(id))failedPhotos.remove(id)
        if(id in loading || (!asked && (id in failedPhotos || id in untapped)) || closed.get())return null
        loading.add(id)
        // An album's photo stands at most half the bubble wide (AlbumGrid): a smaller copy is enough.
        val side=(activity.resources.displayMetrics.widthPixels*(if(id in albumIds).4f else .7f)).toInt().coerceAtLeast(320)
        val accepted=plainOf(id,key,"photo",asked=asked || id in askedPhotos) { plain ->
            val bitmap=plain?.let { p -> try { ChatMedia.decode(p,side) } finally { p.fill(0) } }
            main.post {
                loading.remove(id)
                if(closed.get()) { bitmap?.recycle();return@post }
                // Not come: its frost shows the download button (or the expired clock) now.
                if(bitmap!=null)photos[id]=bitmap else if(id !in untapped)failedPhotos.add(id)
                view.refreshPhotos()
            }
        }
        if(!accepted)loading.remove(id)
        return null
    }
    /** Main thread: what a photo's frost shows while it is not drawn (NativeChatView PHOTO_*), or 0. */
    private fun photoState(id:String):Int = when {
        photos[id]!=null || keys[id]==null -> 0
        id in gone -> PHOTO_GONE
        id in loading -> if(id in askedPhotos)PHOTO_LOADING else 0
        id in untapped || id in failedPhotos -> PHOTO_DOWNLOAD
        else -> 0
    }
    /** A tap on a photo: full screen when it is here; otherwise it is downloaded now, or said expired. */
    private fun tapPhoto(id:String) {
        if(photos[id]!=null || gifs[id]!=null || keys[id]==null) { viewPhoto(id);return }
        if(id in gone) { toast(activity.getString(R.string.chats_photo_gone));return }
        // Coming by itself: full screen as before (it shows there when it comes); tapped and coming: it pulses already.
        if(id in loading) { if(id !in askedPhotos)viewPhoto(id);return }
        if(id in untapped || id in failedPhotos) { failedPhotos.remove(id);gifFailed.remove(id);askedPhotos.add(id);photoOf(id,asked=true);view.refreshPhotos();return }
        viewPhoto(id)
    }
    private fun clock(ms:Long):String { val s=(ms+500)/1000;return "%d:%02d".format(s/60,s%60) }
    /** The lines with the picks marked, the voice playing and the attachment being fetched, and the selection bar. */
    // A sent text is drawn at once with its
    // clock, before the vault write and the network; it goes once a read after its write has the message (main thread).
    private val optimistic=LinkedHashMap<String,ChatLine.Bubble>()
    // The text thread: the messages hidden from this account's view (read once, again after a hide) and the fold they made.
    @Volatile private var hiddenIds:Set<String>?=null
    private var keptDecisions:Map<String,Boolean>?=null
    private var lastFoldHidden:Set<String>?=null
    /** A group's owner and administrators as last read (the delete question offers «для всех» to them). */
    @Volatile private var moderatorsKnown:Set<String> = emptySet()
    private val settleAfterRead=HashSet<String>()
    private fun showLines(quiet:Boolean=false) {
        val playing=VoicePlayback.item?.key;val progress=if(playing!=null)VoicePlayback.progress() else 0f
        val all=if(optimistic.isEmpty())lastLines else { val keys=lastLines.mapTo(HashSet()) { it.key };lastLines+optimistic.values.filter { it.key !in keys } }
        // Messages deleted a moment ago stay away until the history has them deleted (or gone), or their sending failed.
        if(vanishing.isNotEmpty()) { val hidden=hiddenIds.orEmpty();vanishing.removeAll { k -> k in hidden || shown[k]?.deleted!=false } }
        val base=if(vanishing.isEmpty())all else all.filter { !(it is ChatLine.Bubble && it.key in vanishing) }
        val marked=if(selected.isEmpty() && playing==null && fetching==null && fetchedHere.isEmpty() && fileLoads.isEmpty())base else base.map { line ->
            if(line !is ChatLine.Bubble)return@map line
            var out=if(line.key in selected)line.copy(selected=true) else line
            out.attachment?.let { a -> if(a.download && line.key in fetchedHere)out=out.copy(attachment=a.copy(download=false)) }
            fileLoads[line.key]?.let { p -> out.attachment?.let { a -> out=out.copy(attachment=a.copy(load=p)) } }
            val a=out.attachment
            if(a!=null && (line.key==playing || line.key==fetching))out=out.copy(attachment=a.copy(playing=line.key==playing && !VoicePlayback.paused,
                progress=if(line.key==playing)progress else 0f,busy=line.key==fetching,sub=if(line.key==playing)clock(VoicePlayback.position()) else a.sub))
            out
        }
        view.setLines(marked,quiet)
        view.setSelection(selected.size,{ selected.clear();showLines() },::copySelected,::forwardSelected) { askDelete(selected.mapNotNull { shown[it] }) }
    }
    /** A message picked or unpicked. A call is picked as a message is (deleted, answered); a gift or an unreadable message is not. */
    private fun toggle(id:String) {
        val m=shown[id] ?: return
        if(m.deleted || (m.notice && !m.isCall))return
        if(!selected.remove(id))selected.add(id)
        showLines()
    }
    /** The picked messages in the chat's order. */
    private fun picked()=lastLines.filterIsInstance<ChatLine.Bubble>().mapNotNull { if(it.key in selected)shown[it.key] else null }
    private fun label(account:String)=if(account==source.me)activity.getString(R.string.chats_you) else (authorsShown[account] ?: view.titleText())
    /** The messages go from this phone; with the box ticked, from everyone - this
     * account's own by their tombstone, another's (either side of a direct chat; a group's owner or administrator) by a
     * «remove». Otherwise they are hidden here only. */
    private fun askDelete(list:List<FoldedMessage>) {
        if(list.isEmpty() || closed.get())return
        val dm=source.peer!=null
        val moderator=source.me in moderatorsKnown
        val forAll=list.all { m -> !m.isInvite && (m.sender==source.me || dm || moderator) }
        // «Избранное»: the notes go from every phone of this account, no box to tick (there is no one else).
        val self=source.peer==source.me
        val box=android.widget.CheckBox(activity).apply {
            text=if(dm)activity.getString(R.string.chats_delete_for_peer,view.titleText()) else activity.getString(R.string.chats_delete_for_all)
            isChecked=list.all { it.sender==source.me };setTextColor(ui.ink);textSize=15f
            buttonTintList=android.content.res.ColorStateList.valueOf(ui.accent)
        }
        val b=android.app.AlertDialog.Builder(activity).setTitle(if(list.size==1)R.string.chats_delete_title else R.string.chats_delete_many)
            .setPositiveButton(R.string.chats_delete) { _,_ -> if(forAll && (self || box.isChecked))deleteForAll(list) else deleteForMe(list) }
            .setNegativeButton(R.string.chats_cancel,null)
        if(forAll && !self)b.setView(FrameLayout(activity).apply { setPadding(ui.dp(20),ui.dp(8),ui.dp(20),0);addView(box) })
        val d=held(b.create())
        com.skammessenger.ScreenCapturePolicy.follow(activity,d.window);ui.showSteady(d)
    }
    /** The chosen messages go from the screen at once; each
     * is then sent on its way, and one that could not be comes back. */
    private val vanishing=HashSet<String>()
    private fun deleteForAll(list:List<FoldedMessage>) {
        for(m in list)vanishing.add(m.id)
        selected.clear();showLines()
        for(m in list) {
            val back={ if(vanishing.remove(m.id))showLines() }
            if(m.sender==source.me)revise(m,JSONObject().put("type","deleted"),null,failed=back) { }
            else dispatch(logicalId(),0,nextCreatedAt(),JSONObject().put("type","remove")
                .put("target",JSONObject().put("author",m.sender).put("logicalId",logicalOf(m))),restore=null,failed=back) { }
        }
    }
    private fun deleteForMe(list:List<FoldedMessage>) {
        val ids=list.map { it.id }
        vanishing.addAll(ids);selected.removeAll(ids.toSet());showLines()
        val accepted=source.run {
            val ok=runCatching { source.hide(ids) }.isSuccess
            if(ok)hiddenIds=runCatching { source.hidden() }.getOrNull()
            main.post { if(closed.get())return@post;if(!ok) { vanishing.removeAll(ids.toSet());showLines();toast(activity.getString(R.string.chats_delete_failed)) } else { selected.removeAll(ids.toSet());showLines();refresh();source.hiddenChanged() } }
        }
        if(!accepted) { vanishing.removeAll(ids.toSet());showLines();toast(activity.getString(R.string.chats_delete_failed)) }
    }
    private fun copySelected() {
        val list=picked().filter { !it.notice } // a call's own line is no text to copy
        if(list.isEmpty()) { toast(activity.getString(R.string.chats_calls_not_copied));return }
        // One message: its text; several: each with its author, as a person reads them.
        val text=if(list.size==1)list[0].text.orEmpty() else list.joinToString("\n") { m -> label(m.sender)+": "+m.text.orEmpty() }
        activity.getSystemService(android.content.ClipboardManager::class.java)?.setPrimaryClip(android.content.ClipData.newPlainText("SKAM",text))
        toast(activity.getString(R.string.chats_copied));selected.clear();showLines()
    }
    private fun forwardSelected() { // a call is not forwarded (its menu has no «Переслать» either)
        val list=picked().filter { !it.notice }
        if(list.isEmpty())toast(activity.getString(R.string.chats_calls_not_forwarded)) else forward(list)
    }
    /** [list] forwarded: a chat picked, each message goes there naming its original author. */
    private fun forward(list:List<FoldedMessage>) {
        if(list.isEmpty())return
        // Photos, files and voice messages are forwarded too (their stored descriptor; none: not yet).
        if(list.any { it.mediaKind!=null && it.mediaJson==null }) { toast(activity.getString(R.string.chats_forward_media_soon));return }
        source.run {
            val targets=runCatching { source.targets() }.getOrDefault(emptyList())
            main.post { if(!closed.get())forwardPage(targets,list) }
        }
    }
    /** «Переслать» offers the chats (NativeForwardPage; 2026-11-13 Telegram's sheet over this chat, the
     * messages being forwarded kept in sight above it); the chat picked opens with them waiting over its field («Переслать N
     * сообщений») - a comment typed there goes first, then they do. */
    private fun forwardPage(targets:List<Pair<String,String>>,list:List<FoldedMessage>) {
        val items=list.map { m -> ForwardItem(m.text.orEmpty(),m.forwardedFrom ?: m.sender,m.mediaJson) }
        val side=ui.dp(56)
        val page=NativeForwardPage(activity,ui,targets,{ key,done -> source.run { val b=runCatching { ChatAvatar.decode(source.targetPhoto(key),side) }.getOrNull()
            main.post { done(b) } } },{ top -> if(!closed.get() && ::view.isInitialized)view.liftOver(list.map { it.id },top) }) { key ->
            if(::view.isInitialized)view.lower()
            if(key==null || closed.get())return@NativeForwardPage
            selected.clear();showLines()
            if(key==ownKey())offerForward(items) else source.openForward(key,items)
        }
        page.show()
    }
    /** This chat's key as forward targets name it. */
    private fun ownKey()=source.peer?.let { "dm:$it" } ?: source.avatarId
    /** Messages to forward here, waiting over the field until Send (nothing typed: they alone) or the banner's ×. Main. */
    private var pendingForward:List<ForwardItem>?=null
    fun offerForward(items:List<ForwardItem>) {
        if(items.isEmpty() || closed.get())return
        if(!::view.isInitialized) { main.post { offerForward(items) };return }
        editing=null;replyTo=null;pendingForward=items;view.forwardPending=true
        val first=items.first();val preview=first.text.ifBlank { first.media?.let { runCatching { mediaLabel(JSONObject(it).optString("kind")) }.getOrNull() }.orEmpty() }
        view.showBanner(activity.resources.getQuantityString(R.plurals.chats_forward_n,items.size,items.size),preview,"forward") { dropForward() }
        view.input.requestFocus()
    }
    private fun dropForward() { pendingForward=null;if(::view.isInitialized) { view.forwardPending=false;view.hideBanner() } }
    /** The waiting forwards sent, in order, after [comment] (what was typed with them, sent first on the same thread so it
     * stands first everywhere); each shows at once, waiting. A comment that cannot go now keeps them all back, in the field. */
    private fun sendForwards(items:List<ForwardItem>,comment:String?) {
        val target=ownKey()
        val clock=ChatTime.clock(activity)
        val said=comment?.let { c -> val logical=logicalId();val createdAt=nextCreatedAt();val key=source.me+":"+logical
            optimistic[key]=ChatLine.Bubble(key,true,c,clock.format(java.util.Date(createdAt)),"pending");Triple(logical,createdAt,key) }
        val queued=items.map { item -> val logical=logicalId();val createdAt=nextCreatedAt();val key=source.me+":"+logical
            val shownText=item.text.ifBlank { item.media?.let { runCatching { mediaLabel(JSONObject(it).optString("kind")) }.getOrNull() }.orEmpty() }
            val name=if(item.author==source.me)null else authorsShown[item.author] ?: activity.getString(R.string.chats_no_name)
            optimistic[key]=ChatLine.Bubble(key,true,shownText,clock.format(java.util.Date(createdAt)),"pending",
                forwarded=if(name==null)activity.getString(R.string.chats_forwarded) else activity.getString(R.string.chats_forwarded_from,name),forwardedName=name)
            Triple(item,logical,createdAt) to key }
        showLines()
        source.run {
            if(said!=null) { val (logical,createdAt,key)=said
                val r=runCatching { source.sendContent(logical,0,createdAt,JSONObject().put("type","text").put("text",comment)) }
                val refusal=r.getOrNull()
                if(r.isFailure || refusal!=null) { main.post { if(closed.get())return@post
                    optimistic.remove(key);for((_,k) in queued)optimistic.remove(k);showLines()
                    if(view.input.text.isNullOrEmpty())view.setInput(comment!!);offerForward(items)
                    toast(if(r.isFailure || refusal==HELD)activity.getString(R.string.chats_send_failed) else refusalText(refusal!!)) }
                    return@run }
                main.post { if(!closed.get()) { settleAfterRead.add(key);refresh() } }
            }
            for((q,key) in queued) { val (item,logical,createdAt)=q
                val r=runCatching { source.forward(target,item.text,item.author,logical,createdAt,item.media) }
                val refusal=r.getOrNull();val failed=r.isFailure
                main.post { if(closed.get())return@post
                    if(failed || refusal!=null) { optimistic.remove(key);showLines();toast(if(failed)activity.getString(R.string.chats_send_failed) else refusalText(refusal!!)) }
                    else { settleAfterRead.add(key);refresh() } }
                if(failed || refusal!=null) { main.post { for((_,k) in queued)if(k!=key && optimistic[k]?.ticks=="pending")optimistic.remove(k);if(!closed.get())showLines() };break }
            }
        }
    }
    private fun refusalText(refusal:String)=when(refusal) {
        "Not a member" -> activity.getString(R.string.chats_group_not_member)
        "Group not found" -> activity.getString(R.string.chats_group_gone)
        "group_closed" -> activity.getString(R.string.chats_group_closed)
        "group_admins_only" -> activity.getString(R.string.group_write_admins)
        "privacy_media" -> activity.getString(R.string.privacy_no_media)
        "privacy_voice" -> activity.getString(R.string.privacy_no_voice)
        "privacy_offline" -> activity.getString(R.string.privacy_offline)
        "privacy_gone" -> activity.getString(R.string.privacy_gone)
        "group_restricted" -> activity.getString(R.string.group_write_restricted)
        else -> activity.getString(R.string.chats_group_refused,refusal)
    }
    private fun nextCreatedAt()=maxOf(System.currentTimeMillis(),lastCreatedAt+1).also { lastCreatedAt=it }
    private fun logicalOf(m:FoldedMessage)=m.id.substring(m.sender.length+1)
    /** The page's nativeReference quote: the first 140 characters (code points) of the text. */
    private fun quote(text:String):String { val cps=text.codePoints().limit(140).toArray();return String(cps,0,cps.size) }

    /** «+»: a photo from the system picker, sent as the page sends one: shrunk and made a new
     * JPEG on the media thread, sealed with a new key, uploaded with the account's media token, then a media message through
     * the same queue as a text. The preview shows at once; a failure says so and nothing is sent. */
    /** The «+»: a photo from the gallery, a photo from the camera or any file (the page's attachment sheet). */
    private fun attachMenu() {
        if(closed.get() || editing!=null)return
        val dialog=held(android.app.Dialog(activity,android.R.style.Theme_DeviceDefault_Dialog_NoActionBar))
        val sheet=android.widget.LinearLayout(activity).apply {
            orientation=android.widget.LinearLayout.VERTICAL;setPadding(ui.dp(12),ui.dp(12),ui.dp(12),ui.dp(16));background=ui.card(24,ui.surface) }
        fun action(icon:String,label:Int,run:()->Unit)=sheet.addView(android.widget.LinearLayout(activity).apply {
            orientation=android.widget.LinearLayout.HORIZONTAL;gravity=android.view.Gravity.CENTER_VERTICAL
            setPadding(ui.dp(14),ui.dp(12),ui.dp(14),ui.dp(12));background=ui.pressable(14,ui.surface);contentDescription=activity.getString(label)
            addView(android.widget.ImageView(activity).apply { setImageDrawable(ui.icon(icon,ui.accent)) },android.widget.LinearLayout.LayoutParams(ui.dp(24),ui.dp(24)).apply { rightMargin=ui.dp(16) })
            addView(ui.text(activity.getString(label),17f))
            setOnClickListener { dialog.dismiss();run() }
        })
        action("photo",R.string.chats_attach_photo) { attachPhoto() }
        action("camera",R.string.chats_attach_camera) { takePhoto() }
        action("clip",R.string.chats_attach_file) { attachFile() }
        action("profile",R.string.chats_attach_contact) { pickContact() }
        // A gift from the chat itself, as from the contact card.
        source.gift?.let { send -> action("gem",R.string.chats_attach_gift) { if(!closed.get() && source.alive())send() } }
        SheetLook.apply(sheet,ui);dialog.setContentView(sheet)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            setGravity(android.view.Gravity.BOTTOM);setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT,android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            com.skammessenger.ScreenCapturePolicy.follow(activity,this)
        }
        dialog.window?.setWindowAnimations(R.style.SkamSheetWindow) // it slides back down when it goes
        dialog.show();Motion.sheetUp(sheet,dialog) // The page's sheet-up / context-in.
    }
    /** «Контакт»: a person picked on the same sheet as «Переслать», sent here as their name and profile link (ContactShare). */
    private fun pickContact() {
        if(closed.get() || editing!=null)return
        source.run {
            val targets=runCatching { source.contactTargets() }.getOrDefault(emptyList())
            main.post {
                if(closed.get())return@post
                if(targets.isEmpty()) { toast(activity.getString(R.string.chats_contact_none));return@post }
                val side=ui.dp(56)
                NativeForwardPage(activity,ui,targets,{ key,done -> source.run { val b=runCatching { ChatAvatar.decode(source.targetPhoto(key),side) }.getOrNull()
                    main.post { done(b) } } }) { key -> key?.removePrefix("dm:")?.let(::shareContact) }.show()
            }
        }
    }
    private fun shareContact(account:String) {
        if(closed.get())return
        source.run {
            val shared=runCatching { source.contactLink(account) }.getOrNull()
            main.post {
                if(closed.get())return@post
                if(shared==null) { toast(activity.getString(R.string.chats_contact_failed));return@post }
                // What was being typed stays in the field (a send clears it).
                val draft=view.input.text?.toString().orEmpty()
                send(ContactShare.text(shared.first,shared.second))
                if(draft.isNotEmpty() && view.input.text.isNullOrEmpty())view.setInput(draft)
            }
        }
    }
    private fun takePhoto() {
        if(closed.get() || editing!=null)return
        val opened=source.takePhoto { uri -> if(uri==null)return@takePhoto
            // Not handed on (the chat closed, the account locked meanwhile): the plain photo goes at once (review 2026-10-20).
            if(!closed.get() && source.alive())review(uri,temporary=true) else runCatching { activity.contentResolver.delete(uri,null,null) } }
        if(!opened)toast(activity.getString(R.string.chats_photo_failed))
    }
    private fun attachFile() {
        if(closed.get() || editing!=null)return
        val opened=source.pickFile { uri -> if(uri!=null && !closed.get() && source.alive())sendFile(uri) }
        if(!opened)toast(activity.getString(R.string.chats_file_send_failed))
    }
    /** Any file as the page sends it: at most 12 MB, sealed here, uploaded, then the media message (kind file). */
    private fun sendFile(uri:android.net.Uri) {
        activityNotice("file")
        val resolver=activity.contentResolver
        toast(activity.getString(R.string.chats_file_sending));sentSound()
        media {
            var name="file";var size=-1L
            runCatching { resolver.query(uri,arrayOf(android.provider.OpenableColumns.DISPLAY_NAME,android.provider.OpenableColumns.SIZE),null,null,null)?.use { c ->
                if(c.moveToFirst()) { c.getString(0)?.takeIf { it.isNotBlank() }?.let { name=it.take(200) };if(!c.isNull(1))size=c.getLong(1) } } }
            val mime=resolver.getType(uri)?.takeIf { it.length<=100 } ?: "application/octet-stream"
            val tooBig={ main.post { if(!closed.get())toast(activity.getString(R.string.chats_file_too_big)) } }
            if(size>MAX_FILE) { tooBig();return@media }
            var over=false
            // Read into one array that grows by doubling (wiped as it goes), so no stale plain copy is left behind.
            val plain=runCatching { resolver.openInputStream(uri)?.use { input ->
                var arr=ByteArray(if(size in 1..MAX_FILE)size.toInt() else 256*1024);var total=0
                while(true) {
                    if(total==arr.size) {
                        if(arr.size>=MAX_FILE) { if(input.read()>=0) { over=true;arr.fill(0);return@use null };break }
                        val bigger=arr.copyOf(minOf(MAX_FILE,arr.size*2L).toInt());arr.fill(0);arr=bigger
                    }
                    val n=input.read(arr,total,arr.size-total);if(n<0)break;total+=n
                }
                if(total==arr.size)arr else arr.copyOf(total).also { arr.fill(0) } } }.getOrNull()
            if(plain==null) { if(over)tooBig() else main.post { if(!closed.get())toast(activity.getString(R.string.chats_file_send_failed)) };return@media }
            val bytes=plain.size
            val (key,box)=try { ChatMedia.seal(plain) } finally { plain.fill(0) }
            main.post {
                if(closed.get())return@post
                uploadSealed(box,"file") { id ->
                    if(id==null) { toast(activity.getString(R.string.chats_file_send_failed));return@uploadSealed }
                    val media=JSONObject().put("kind","file").put("id",id).put("key",key).put("bytes",bytes).put("mime",mime).put("name",name)
                    dispatch(logicalId(),0,nextCreatedAt(),JSONObject().put("type","media").put("media",media),restore=null) { }
                }
            }
        }
    }
    private fun attachPhoto() {
        if(closed.get() || editing!=null)return
        // Several photos at once go as one album (up to 10), as the page's chat sent them.
        val opened=source.pickPhotos(ALBUM_MAX) { uris ->
            if(closed.get() || !source.alive() || uris.isEmpty())return@pickPhotos
            if(uris.size==1)review(uris[0]) else reviewAlbum(uris.take(ALBUM_MAX))
        } || source.pickPhoto { uri -> if(uri!=null && !closed.get() && source.alive())review(uri) }
        if(!opened)toast(activity.getString(R.string.chats_photo_failed))
    }
    private var photoReview:NativePhotoReview?=null
    /** The photo is looked at first (NativePhotoReview: turn, caption), then sent; dropped there, it is not. */
    /** The camera's plain file while its review is prepared or shown: the chat closing removes it (review 2026-10-21). */
    private var reviewTemp:android.net.Uri?=null
    private fun review(uri:android.net.Uri,temporary:Boolean=false) {
        val resolver=activity.contentResolver
        if(temporary)reviewTemp=uri
        val drop={ if(temporary) { runCatching { resolver.delete(uri,null,null) };if(reviewTemp==uri)reviewTemp=null } }
        val started=media {
            val side=maxOf(activity.resources.displayMetrics.widthPixels,activity.resources.displayMetrics.heightPixels).coerceAtMost(1600)
            val small=runCatching { ChatMedia.preparePhoto(resolver,uri,side) }.getOrNull()
            val preview=small?.let { p -> try { runCatching { ChatMedia.decode(p.jpeg,side) }.getOrNull() } finally { p.jpeg.fill(0) } }
            main.post {
                if(closed.get() || !source.alive()) { preview?.recycle();drop();return@post }
                if(preview==null) { drop();toast(activity.getString(R.string.chats_photo_failed));return@post }
                photoReview?.close()
                var made:NativePhotoReview?=null
                made=NativePhotoReview.show(activity,preview) { answer ->
                    if(photoReview===made)photoReview=null
                    if(answer==null || closed.get() || !source.alive())drop() else { if(reviewTemp==uri)reviewTemp=null;sendPhoto(uri,temporary,answer.turns,answer.caption,answer.hd) }
                }
                photoReview=made
            }
        }
        if(!started)drop()
    }
    /** An album's review: its first photo with the count; a caption for the whole album. */
    private fun reviewAlbum(uris:List<android.net.Uri>) {
        val resolver=activity.contentResolver
        val started=media {
            val side=maxOf(activity.resources.displayMetrics.widthPixels,activity.resources.displayMetrics.heightPixels).coerceAtMost(1600)
            val small=runCatching { ChatMedia.preparePhoto(resolver,uris[0],side) }.getOrNull()
            val preview=small?.let { p -> try { runCatching { ChatMedia.decode(p.jpeg,side) }.getOrNull() } finally { p.jpeg.fill(0) } }
            main.post {
                if(closed.get() || !source.alive()) { preview?.recycle();return@post }
                if(preview==null) { toast(activity.getString(R.string.chats_photo_failed));return@post }
                photoReview?.close()
                var made:NativePhotoReview?=null
                made=NativePhotoReview.show(activity,preview,uris.size) { answer ->
                    if(photoReview===made)photoReview=null
                    if(answer!=null && !closed.get() && source.alive())sendAlbum(uris,answer.caption,answer.hd)
                }
                photoReview=made
            }
        }
        if(!started)toast(activity.getString(R.string.chats_photo_failed))
    }
    /** Each photo prepared and sealed in turn, uploaded one after another, then one album message (the first one's preview). */
    /** «записывает голосовое…» / «отправляет фото…» / «отправляет файл…» told to the other side, at most every 2.5 s. */
    private fun activityNotice(kind:String) {
        val now=android.os.SystemClock.elapsedRealtime()
        if(now-typingSent<2500)return
        typingSent=now;runCatching { source.typing(kind) }
    }
    private fun sendAlbum(uris:List<android.net.Uri>,caption:String,hd:Boolean=false) {
        activityNotice("photo")
        val resolver=activity.contentResolver
        toast(activity.getString(R.string.chats_photo_sending));sentSound()
        val items=org.json.JSONArray()
        var firstPreview:android.graphics.Bitmap?=null
        fun fail() { firstPreview?.recycle();firstPreview=null;if(!closed.get())toast(activity.getString(R.string.chats_photo_failed)) }
        fun next(index:Int) {
            if(closed.get()) { firstPreview?.recycle();return }
            if(index>=uris.size) {
                val firstId=items.optJSONObject(0)?.optString("id")
                firstPreview?.let { p -> if(firstId!=null)photos[firstId]=p else p.recycle() };firstPreview=null
                val content=JSONObject().put("type","media").put("media",JSONObject().put("kind","album").put("items",items))
                if(caption.isNotBlank())content.put("caption",caption.take(1024))
                dispatch(logicalId(),0,nextCreatedAt(),content,restore=null) { }
                return
            }
            val started=media {
                val prepared=runCatching { ChatMedia.preparePhoto(resolver,uris[index],if(hd)ChatMedia.HD_SIDE else ChatMedia.SD_SIDE,
                    if(hd)ChatMedia.HD_QUALITY else ChatMedia.SD_QUALITY) }.getOrNull()
                if(prepared==null) { main.post { fail() };return@media }
                val sealed:Pair<String,ByteArray>;val plainSize=prepared.jpeg.size;var preview:android.graphics.Bitmap?=null;var thumb:String?=null
                try {
                    sealed=ChatMedia.seal(prepared.jpeg)
                    if(index==0)preview=runCatching { ChatMedia.decode(prepared.jpeg,(activity.resources.displayMetrics.widthPixels*.7f).toInt().coerceAtLeast(320)) }.getOrNull()
                    if(com.skammessenger.ratchet.DmChatContent.SEND_THUMBS)thumb=runCatching { ChatMedia.thumbOf(prepared.jpeg) }.getOrNull()
                } finally { prepared.jpeg.fill(0) }
                main.post {
                    if(closed.get()) { preview?.recycle();return@post }
                    if(index==0)firstPreview=preview
                    uploadSealed(sealed.second,"photo") { id ->
                        if(id==null) { fail();return@uploadSealed }
                        items.put(JSONObject().put("id",id).put("key",sealed.first).put("bytes",plainSize).put("mime","image/jpeg")
                            .put("width",prepared.width).put("height",prepared.height).also { o -> thumb?.let { o.put("thumb",it) } })
                        next(index+1)
                    }
                }
            }
            if(!started)fail()
        }
        next(0)
    }
    /** [temporary]: the camera's own file, removed once read (no plain photo stays in the cache). [turns]/[caption]: the review's. */
    private fun sendPhoto(uri:android.net.Uri,temporary:Boolean=false,turns:Int=0,caption:String="",hd:Boolean=false) {
        activityNotice("photo")
        val resolver=activity.contentResolver
        // The photo stands in the chat with its clock as soon as it is prepared, under the key
        // its message will have, so the sent message takes its place without a flicker; the upload goes on behind it.
        val logical=logicalId();val createdAt=nextCreatedAt();val key=source.me+":"+logical;val local="local:$logical"
        val text=caption.take(1024).takeIf { it.isNotBlank() } ?: ""
        sentSound()
        val started=media {
            val prepared=runCatching { ChatMedia.preparePhoto(resolver,uri,if(hd)ChatMedia.HD_SIDE else ChatMedia.SD_SIDE,
                if(hd)ChatMedia.HD_QUALITY else ChatMedia.SD_QUALITY,turns) }.getOrNull()
            if(temporary)runCatching { resolver.delete(uri,null,null) }
            if(prepared==null) { main.post { if(!closed.get())toast(activity.getString(R.string.chats_photo_failed)) };return@media }
            val sealed:Pair<String,ByteArray>;val plainSize=prepared.jpeg.size;val preview:android.graphics.Bitmap?;var thumb:String?=null
            try {
                sealed=ChatMedia.seal(prepared.jpeg)
                preview=runCatching { ChatMedia.decode(prepared.jpeg,(activity.resources.displayMetrics.widthPixels*.7f).toInt().coerceAtLeast(320)) }.getOrNull()
                // Its blurred preview goes inside the message once every app reads it (DmChatContent.SEND_THUMBS).
                if(com.skammessenger.ratchet.DmChatContent.SEND_THUMBS)thumb=runCatching { ChatMedia.thumbOf(prepared.jpeg) }.getOrNull()
            } finally { prepared.jpeg.fill(0) }
            val (mediaKey,box)=sealed
            main.post {
                if(closed.get()) { preview?.recycle();return@post }
                if(preview!=null)photos[local]=preview
                optimistic[key]=ChatLine.Bubble(key,true,text,ChatTime.clock(activity).format(java.util.Date(createdAt)),"pending",
                    photoId=local,photoWidth=prepared.width,photoHeight=prepared.height);showLines()
                val drop:()->Unit={ optimistic.remove(key);showLines();photos.remove(local) }
                uploadSealed(box,"photo") { id ->
                    // Not recycled: the bubble may still be drawing it.
                    if(id==null) { drop();toast(activity.getString(R.string.chats_photo_failed));return@uploadSealed }
                    if(preview!=null)photos[id]=preview
                    val media=JSONObject().put("kind","photo").put("id",id).put("key",mediaKey).put("bytes",plainSize)
                        .put("mime","image/jpeg").put("name","photo.jpg").put("width",prepared.width).put("height",prepared.height)
                    thumb?.let { media.put("thumb",it) }
                    // A media message has no reply field in V2 (DmChatContent): a pending reply stays for the next text.
                    val content=JSONObject().put("type","media").put("media",media)
                    if(text.isNotEmpty())content.put("caption",text)
                    dispatch(logical,0,createdAt,content,restore=null,failed=drop) { settleAfterRead.add(key) }
                }
            }
        }
        if(!started && temporary)runCatching { resolver.delete(uri,null,null) }
    }
    /** Main thread: uploads the sealed [box] with the account's media token (a refused token: one new one, one more try);
     * [done] gets the server's id, or null. Not called back once the chat is closed. */
    private fun uploadSealed(box:ByteArray,kind:String,done:(String?)->Unit) {
        fun token(fresh:Boolean)=(if(fresh)null else mediaToken?.takeIf { it.second>System.currentTimeMillis() })
            ?: runCatching { source.mediaToken() }.getOrNull()?.let { (t,ttl) -> (t to System.currentTimeMillis()+maxOf(0L,ttl-60_000L)).also { mediaToken=it } }
        /** The server and a token, read on the text thread; null when it is not taken or the connection is not back yet. */
        fun ask(fresh:Boolean):Pair<String,String>? {
            val task=java.util.concurrent.FutureTask { runCatching { source.mediaServer() }.getOrDefault("").takeIf { it.isNotEmpty() }?.let { s -> token(fresh)?.let { s to it.first } } }
            if(!source.run(task))return null
            return runCatching { task.get(20,java.util.concurrent.TimeUnit.SECONDS) }.getOrNull()
        }
        // Back from the system picker the connection is coming back (the app was
        // in the background), so a token or the upload that fails is tried again for about 20 s while the chat is open.
        Thread({
            // Links without the internet: no server but the contact nearby - the box goes over the direct link under its content id
            // (the server gives it that id once it is uploaded later), kept here meanwhile.
            // Back from a picker the contact may be identified again only a few seconds later: offline, up to 8 s for it.
            if(!runCatching { source.online() }.getOrDefault(true)) for(i in 0 until 16) {
                if(closed.get() || runCatching { source.linked() || source.online() }.getOrDefault(true))break
                try { Thread.sleep(500) } catch(_:InterruptedException) { break }
            }
            if(!runCatching { source.online() }.getOrDefault(true) && runCatching { source.linked() }.getOrDefault(false)) {
                val linkedId=ChatMedia.contentId(box)
                val task=java.util.concurrent.FutureTask { runCatching { source.linkBox(linkedId,kind,box) }.getOrDefault(false) }
                if(source.run(task) && runCatching { task.get(30,java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(false)) {
                    main.post { if(!closed.get())done(linkedId) };return@Thread
                }
            }
            var id:String?=null
            for(wait in longArrayOf(0L,1000L,2000L,3000L,4000L,5000L,5000L)) {
                if(closed.get())break
                if(wait>0)try { Thread.sleep(wait) } catch(_:InterruptedException) { break }
                val (server,first)=ask(false) ?: continue
                id=runCatching { ChatMedia.upload(server,first,box,kind) }.recoverCatching { e ->
                    if(e !is ChatMedia.Expired)throw e
                    val again=ask(true) ?: throw e
                    ChatMedia.upload(again.first,again.second,box,kind)
                }.getOrNull()
                if(id!=null)break
            }
            // The sent box is kept as the page keeps its uploads (offline, after the server's day).
            val sent=id
            if(sent!=null && runCatching { source.keepMedia }.getOrDefault(false))source.run { runCatching { source.keepBox(sent,kind,box) } }
            main.post { if(!closed.get())done(sent) }
        },"skam-chat-upload").apply { isDaemon=true }.start()
    }

    /** The mic: a voice message as the page records one - AAC in MP4, into memory (memfd:
     * Android 11+), at most 5 minutes, the voice bar with cancel and send; shorter than 0.8 s is not sent. */
    private fun startVoice() {
        if(recorder!=null || take!=null || closed.get() || editing!=null)return
        if(android.os.Build.VERSION.SDK_INT<30) { toast(activity.getString(R.string.chats_voice_unavailable));return }
        if(androidx.core.content.ContextCompat.checkSelfPermission(activity,android.Manifest.permission.RECORD_AUDIO)!=android.content.pm.PackageManager.PERMISSION_GRANTED) {
            val asked=source.requestMic { ok -> if(closed.get())return@requestMic;if(ok)startVoice() else toast(activity.getString(R.string.chats_mic_denied)) }
            if(!asked)toast(activity.getString(R.string.chats_mic_denied))
            return
        }
        pauseVoice()
        val fd=try { android.system.Os.memfd_create("skam-voice",0) } catch(_:Throwable) { toast(activity.getString(R.string.chats_voice_record_failed));return }
        val r=if(android.os.Build.VERSION.SDK_INT>=31)android.media.MediaRecorder(activity) else @Suppress("DEPRECATION") android.media.MediaRecorder()
        try {
            r.setAudioSource(android.media.MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(android.media.MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(android.media.MediaRecorder.AudioEncoder.AAC)
            r.setAudioChannels(1);r.setAudioSamplingRate(44100);r.setAudioEncodingBitRate(64000)
            r.setMaxDuration(ChatVoice.MAX_MS)
            r.setOutputFile(fd)
            r.setOnInfoListener { _,what,_ -> if(what==android.media.MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) main.post { if(recorder===r) { recordFull=true;finishVoice(false,review=true) } } }
            r.prepare();r.start()
        } catch(_:Throwable) {
            r.release();runCatching { android.system.Os.close(fd) };toast(activity.getString(R.string.chats_voice_record_failed));return
        }
        recorder=r;recordFd=fd;recordFull=false;levels.clear();recordStart=android.os.SystemClock.elapsedRealtime()
        view.setRecording(true,{ finishVoice(false) },{ finishVoice(true) },{ finishVoice(false,review=true) })
        main.removeCallbacks(recordTick);main.post(recordTick)
    }
    /** A recorded voice message in the preview: heard first, then sent or deleted. Still in memory only. */
    private class VoiceTake(val fd:java.io.FileDescriptor,val ms:Long,val bars:List<Int>)
    private var take:VoiceTake?=null
    private var takePlayer:android.media.MediaPlayer?=null
    private val takeTick=object:Runnable { override fun run() { val p=takePlayer ?: return;showTake();if(runCatching { p.isPlaying }.getOrDefault(false))main.postDelayed(this,100) } }
    /** Ends the recording: [send] reads it out of memory, seals, uploads and sends it; [review] keeps it for the preview;
     * otherwise it is dropped. */
    private fun finishVoice(send:Boolean,review:Boolean=false) {
        val r=recorder ?: return;val fd=recordFd
        recorder=null;recordFd=null;main.removeCallbacks(recordTick)
        val ms=android.os.SystemClock.elapsedRealtime()-recordStart
        val stopped=runCatching { r.stop() }.isSuccess || recordFull
        r.release()
        val keep=send || review
        if(!keep || !stopped || ms<800 || fd==null || closed.get()) {
            if(!closed.get())view.setRecording(false)
            fd?.let { f -> runCatching { android.system.Os.ftruncate(f,0) };runCatching { android.system.Os.close(f) } }
            if(keep && !closed.get())toast(activity.getString(if(ms<800)R.string.chats_voice_short else R.string.chats_voice_record_failed))
            return
        }
        val bars=ChatVoice.waveform(levels.toList());val duration=minOf(ms,ChatVoice.MAX_MS.toLong())
        if(review) { take=VoiceTake(fd,duration,bars);showTake();return }
        view.setRecording(false)
        sendVoice(fd,duration,bars)
    }
    /** The recording and the preview both go (a lock, the app away, the chat covered or closed). */
    private fun dropVoice() { finishVoice(false);dropTake() }
    private fun showTake() {
        val t=take ?: return;if(closed.get())return
        val p=takePlayer
        val at=p?.let { runCatching { it.currentPosition.toLong() }.getOrNull() }
        val playing=p!=null && runCatching { p.isPlaying }.getOrDefault(false)
        val progress=if(at!=null && t.ms>0)(at.toFloat()/t.ms).coerceIn(0f,1f) else 0f
        view.setVoiceReview(t.bars,clock(if(at!=null && at>0)at else t.ms),playing,progress,::toggleTake,::dropTake,::sendTake)
    }
    private fun releaseTake() {
        main.removeCallbacks(takeTick)
        takePlayer?.let { runCatching { it.stop() };it.release() };takePlayer=null
    }
    /** Listen to the recording (from memory) or pause it; a voice message playing in the chat stops. */
    private fun toggleTake() {
        val t=take ?: return
        val p=takePlayer
        if(p!=null) {
            if(runCatching { p.isPlaying }.getOrDefault(false)) { p.pause();main.removeCallbacks(takeTick) }
            else { pauseVoice();p.start();main.removeCallbacks(takeTick);main.post(takeTick) } // Review 2026-10-21: never two at once.
            showTake();return
        }
        pauseVoice()
        val np=android.media.MediaPlayer()
        try {
            np.setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
            np.setDataSource(t.fd)
            np.setOnCompletionListener { if(takePlayer===np) { releaseTake();showTake() } }
            np.setOnErrorListener { _,_,_ -> if(takePlayer===np) { releaseTake();showTake();toast(activity.getString(R.string.chats_voice_failed)) };true }
            np.prepare();takePlayer=np;np.start();main.post(takeTick)
        } catch(_:Throwable) { np.release();if(takePlayer===np)takePlayer=null;toast(activity.getString(R.string.chats_voice_failed)) }
        showTake()
    }
    private fun dropTake() {
        releaseTake()
        val t=take ?: return;take=null
        runCatching { android.system.Os.ftruncate(t.fd,0) };runCatching { android.system.Os.close(t.fd) }
        if(!closed.get())view.setRecording(false)
    }
    private fun sendTake() {
        releaseTake()
        val t=take ?: return;take=null
        if(closed.get()) { runCatching { android.system.Os.ftruncate(t.fd,0) };runCatching { android.system.Os.close(t.fd) };return }
        view.setRecording(false)
        sendVoice(t.fd,t.ms,t.bars)
    }
    /** Reads the recording out of memory, seals, uploads and sends it; the memory is wiped either way. */
    /** Recordings handed to the media thread and not yet taken by it: a close wipes them (review 2026-10-21: shutdownNow drops
     * a queued task, which then never wiped its recording). Whoever takes one first wipes it, never both. */
    private class QueuedVoice(val fd:java.io.FileDescriptor) { val taken=java.util.concurrent.atomic.AtomicBoolean(false)
        fun wipe() { runCatching { android.system.Os.ftruncate(fd,0) };runCatching { android.system.Os.close(fd) } } }
    private val queuedVoices=java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<QueuedVoice,Boolean>())
    private fun sendVoice(fd:java.io.FileDescriptor,duration:Long,bars:List<Int>) {
        // In the chat at once (it came only after the upload, with «Голосовое отправляется»): its card with an
        // up arrow in a turning ring while it uploads, under the key its message will have; no notice.
        val logical=logicalId();val createdAt=nextCreatedAt();val key=source.me+":"+logical
        optimistic[key]=ChatLine.Bubble(key,true,"",ChatTime.clock(activity).format(java.util.Date(createdAt)),"pending",
            attachment=ChatLine.AttachmentLine("voice","",clock(duration),bars,durationMs=duration,upload=true));showLines()
        sentSound()
        val drop:()->Unit={ optimistic.remove(key);showLines() }
        val held=QueuedVoice(fd);queuedVoices.add(held)
        val queued=media {
            queuedVoices.remove(held)
            if(!held.taken.compareAndSet(false,true))return@media
            val bytes=runCatching { readAll(fd) }.getOrNull()
            held.wipe()
            if(bytes==null || bytes.isEmpty()) { main.post { if(!closed.get()) { drop();toast(activity.getString(R.string.chats_voice_record_failed)) } };return@media }
            val size=bytes.size;val (mediaKey,box)=try { ChatMedia.seal(bytes) } finally { bytes.fill(0) }
            main.post {
                if(closed.get())return@post
                uploadSealed(box,"voice") { id ->
                    if(id==null) { drop();toast(activity.getString(R.string.chats_voice_send_failed));return@uploadSealed }
                    val media=JSONObject().put("kind","voice").put("id",id).put("key",mediaKey).put("bytes",size).put("mime","audio/mp4")
                        .put("durationMs",duration).put("waveform",org.json.JSONArray(bars))
                    dispatch(logical,0,createdAt,JSONObject().put("type","media").put("media",media),restore=null,failed=drop) { settleAfterRead.add(key) }
                }
            }
        }
        if(!queued) { queuedVoices.remove(held);if(held.taken.compareAndSet(false,true))held.wipe();drop() }
    }
    private fun readAll(fd:java.io.FileDescriptor):ByteArray {
        val size=android.system.Os.lseek(fd,0,android.system.OsConstants.SEEK_END)
        require(size in 1..(12L*1024*1024-40))
        android.system.Os.lseek(fd,0,android.system.OsConstants.SEEK_SET)
        val out=ByteArray(size.toInt());var off=0
        while(off<out.size) { val n=android.system.Os.read(fd,out,off,out.size-off);if(n<=0)break;off+=n }
        require(off==out.size);return out
    }
    /** The decrypted bytes of [a] on the main thread (null: not here, the network, or it did not open); the caller wipes them. */
    private fun fetch(a:ChatAttachment,done:(ByteArray?)->Unit) {
        val accepted=plainOf(a.id,a.key,a.kind,asked=true) { bytes -> main.post { if(closed.get()) bytes?.fill(0) else done(bytes) } }
        if(!accepted)done(null)
    }
    /** The decrypted attachment [id] for [work] on the media thread (null: not here, the network, or it did not open; [work]
     * wipes it): the box this account's vault keeps if any - offline too - otherwise the server's, which is then kept when
     * the page's «keep attachments» is on. [keepOnly]: only fetched to be kept ([work] is not called when it is kept already
     * or nothing is kept). [asked]: the person tapped it - with «Автоматическое скачивание» off nothing else comes from the
     * server ([untapped] then; [work] gets null). False when the text thread is gone. */
    private fun plainOf(id:String,key:String,kind:String,keepOnly:Boolean=false,asked:Boolean=false,expected:Long=0L,progress:((Float)->Unit)?=null,
                        work:(ByteArray?)->Unit):Boolean = source.run {
        if(keepOnly && runCatching { source.hasKept(id) }.getOrDefault(true))return@run
        val kept=runCatching { source.keptBox(id) }.getOrNull()
        if(kept!=null) {
            if(keepOnly) { kept.fill(0);return@run }
            if(!media { val plain=try { ChatMedia.open(kept,key) } finally { kept.fill(0) };work(plain) })kept.fill(0)
            return@run
        }
        val keep=runCatching { source.keepMedia }.getOrDefault(false)
        val auto=autoMedia ?: runCatching { source.autoMedia }.getOrDefault(true).also { autoMedia=it }
        if(keepOnly && (!keep || !auto))return@run
        if(!asked && !auto) { untapped.add(id);media { work(null) };return@run }
        untapped.remove(id)
        val token=mediaToken?.takeIf { it.second>System.currentTimeMillis() } ?: runCatching { source.mediaToken() }.getOrNull()
            ?.let { (t,ttl) -> (t to System.currentTimeMillis()+maxOf(0L,ttl-60_000L)).also { mediaToken=it } }
        val server=runCatching { source.mediaServer() }.getOrDefault("")
        if(token==null || server.isEmpty()) { media { work(null) };return@run }
        media(keepOnly) {
            val got=runCatching { ChatMedia.download(server,token.first,id,expected=expected,progress=progress) }.recoverCatching { e ->
                if(e !is ChatMedia.Expired)throw e
                mediaToken=null
                val again=java.util.concurrent.FutureTask { runCatching { source.mediaToken() }.getOrNull()
                    ?.let { (t,ttl) -> (t to System.currentTimeMillis()+maxOf(0L,ttl-60_000L)).also { mediaToken=it } } }
                if(!source.run(again))throw e
                val t=again.get(20,java.util.concurrent.TimeUnit.SECONDS) ?: throw e
                ChatMedia.download(server,t.first,id,expected=expected,progress=progress)
            }
            if(got.exceptionOrNull() is ChatMedia.Gone)gone.add(id)
            val box=got.getOrNull()
            val plain=box?.let { ChatMedia.open(it,key) }
            // Only a box that opened is kept (a forged one never takes the vault's room).
            if(box!=null) { if(plain!=null && keep)source.run { runCatching { source.keepBox(id,kind,box) };box.fill(0) } else box.fill(0) }
            work(plain)
        }
    }
    /** A voice message, played by VoicePlayback from memory: a tap on it again pauses it and the next one goes on from there, a tap while it is still being fetched lets it go, another one ends
     * the first. */
    private fun toggleVoice(key:String,a:ChatAttachment) {
        if(VoicePlayback.current(key)) { VoicePlayback.toggle(activity);return }
        if(fetching==key) { fetching=null;showLines();return } // Its bytes are wiped when they come.
        takePlayer?.let { p -> if(runCatching { p.isPlaying }.getOrDefault(false)) { p.pause();main.removeCallbacks(takeTick);showTake() } }
        if(fetching!=null)return
        fetching=key;showLines()
        val name=shown[key]?.sender?.let(::label) ?: view.titleText()
        fetch(a) { bytes ->
            if(fetching!=key) { bytes?.fill(0);return@fetch } // Let go meanwhile.
            fetching=null
            if(bytes==null || closed.get()) { bytes?.fill(0);showLines()
                if(!closed.get())toast(activity.getString(if(a.id in gone)R.string.chats_voice_gone else R.string.chats_voice_failed));return@fetch }
            fetchedHere.add(key) // Its download button becomes play.
            VoicePlayback.start(activity,VoicePlayback.Item(key,chatKey(),name,a.durationMs ?: 0L),bytes) {
                if(!closed.get())toast(activity.getString(R.string.chats_voice_failed)) }
            showLines()
        }
    }
    /** This chat as the plugin opens it ("dm:<peer>" / "group:<id>"), for the voice bar's tap. */
    private fun chatKey():String?=source.peer?.let { "dm:$it" } ?: source.avatarId.takeIf { it.startsWith("group:") }
    /** An incoming voice message on the screen: its box is fetched and kept here once (with «keep attachments» on), as a
     * shown photo is, so it still plays after the server's 24 hours. */
    private fun keepVoice(line:ChatLine.Bubble) {
        if(line.mine || line.deleted || closed.get() || line.key in voiceAsked)return
        val a=attachments[line.key]?.takeIf { it.kind=="voice" } ?: return
        voiceAsked.add(line.key)
        // Older than the server keeps it (24 hours, with an hour's slack for clocks): gone, so nothing is asked (review).
        val ts=shown[line.key]?.ts ?: return
        if(System.currentTimeMillis()-ts>25*60*60*1000L)return
        plainOf(a.id,a.key,"voice",keepOnly=true) { it?.fill(0) }
    }
    /** Recording, or listening to the take: the voice message playing waits paused (review 2026-10-21: never two at once). */
    private fun pauseVoice() { if(VoicePlayback.item!=null && !VoicePlayback.paused)VoicePlayback.pause() }
    /** A picture, video or audio file opens inside the app (the photo viewer, NativeMediaPlayer), fetched
     * with the bubble's busy animation; any other file is saved where the person picks. */
    private fun openFile(key:String,a:ChatAttachment) {
        if(key in fileLoads)return // Coming already: its ring shows how far.
        if(!fileHere(key)) { downloadFile(key,a);return }
        showFile(key,a,null)
    }
    /** The file is on this phone (kept in the vault, or fetched in this chat). */
    private fun fileHere(key:String)=key in fetchedHere || (lastLines.firstOrNull { it.key==key } as? ChatLine.Bubble)?.attachment?.download==false
    /** A file comes only when its button is tapped (it may be large: the traffic), with a ring that fills
     * as it really comes (no numbers), then a check says it is here; the next tap opens it. Without «keep attachments» it
     * cannot stay, so it opens as soon as it has come. */
    private fun downloadFile(key:String,a:ChatAttachment) {
        fileLoads[key]=0f;showLines()
        val accepted=plainOf(a.id,a.key,a.kind,asked=true,expected=a.bytes+64,progress={ p -> main.post {
                val was=fileLoads[key] ?: return@post
                if(p>=was+.02f || (p>=1f && was<1f)) { fileLoads[key]=p;showLines() } } }) { bytes -> main.post {
            fileLoads.remove(key)
            if(closed.get()) { bytes?.fill(0);return@post }
            if(bytes==null) { showLines();toast(activity.getString(if(a.id in gone)R.string.chats_file_gone else R.string.chats_file_failed));return@post }
            fetchedHere.add(key);showLines()
            if(runCatching { source.keepMedia }.getOrDefault(false))bytes.fill(0) else showFile(key,a,bytes)
        } }
        if(!accepted) { fileLoads.remove(key);showLines() }
    }
    /** Opens the file: a picture, video or audio inside the app, any other saved where the person picks; [got]: its bytes
     * already here (wiped after), else they are read (the vault's copy) with the bubble's busy pulse. */
    private fun showFile(key:String,a:ChatAttachment,got:ByteArray?) {
        val mime=a.mime.substringBefore(';').trim().lowercase()
        val picture=mime=="image/jpeg" || mime=="image/png" || mime=="image/webp" || mime=="image/gif"
        val av=mime.startsWith("video/") || mime.startsWith("audio/")
        if(!picture && !av) { saveFile(a,got);return }
        if(got!=null) { present(a,got,picture,mime);return }
        if(fetching!=null)return
        fetching=key;showLines()
        fetch(a) { bytes ->
            fetching=null;showLines()
            if(bytes==null || closed.get()) { bytes?.fill(0);if(!closed.get())toast(activity.getString(if(a.id in gone)R.string.chats_file_gone else R.string.chats_file_failed));return@fetch }
            present(a,bytes,picture,mime)
        }
    }
    private fun present(a:ChatAttachment,bytes:ByteArray,picture:Boolean,mime:String) {
            val title=a.name ?: activity.getString(R.string.chats_photo)
            val alive={ !closed.get() && source.alive() }
            if(picture) {
                // The viewer decodes these bytes once and wipes them (AvatarViewer).
                val viewer=AvatarViewer.open(activity,ui,title,null,{ bytes },alive,listOf(activity.getString(R.string.media_save) to { saveFile(a) }))
                dialogs.add(viewer.dialog)
            } else {
                val player=NativeMediaPlayer.show(activity,ui,bytes,title,mime.startsWith("video/"),{ saveFile(a) },alive)
                dialogs.add(player.dialog)
            }
    }
    /** A file: where to save it first (the system «save as»), then it is fetched, decrypted and written there. */
    private fun saveFile(a:ChatAttachment,got:ByteArray?=null) {
        val name=(a.name ?: "file").replace(Regex("[\\/\u0000-\u001f]"),"_").take(120).ifEmpty { "file" }
        val mime=a.mime.substringBefore(';').trim().takeIf { Regex("[a-z]+/[a-z0-9.+-]+").matches(it) } ?: "application/octet-stream"
        val opened=source.saveDocument(name,mime) { uri ->
            if(uri==null || closed.get()) { got?.fill(0);return@saveDocument }
            val write:(ByteArray?)->Unit={ bytes ->
                if(bytes==null) toast(activity.getString(if(a.id in gone)R.string.chats_file_gone else R.string.chats_file_failed))
                else {
                    val resolver=activity.contentResolver
                    val written=media {
                        val ok=runCatching { resolver.openOutputStream(uri,"wt")?.use { it.write(bytes) } != null }.getOrDefault(false)
                        bytes.fill(0)
                        main.post { if(!closed.get())toast(activity.getString(if(ok)R.string.chats_file_saved else R.string.chats_file_failed)) }
                    }
                    if(!written)bytes.fill(0)
                }
            }
            if(got!=null)write(got) else fetch(a,write)
        }
        if(!opened) { got?.fill(0);toast(activity.getString(R.string.chats_file_failed)) }
    }
    /** The first look of this screen was had: a throw seen after it came while the chat is open. */
    private var nadesArmed=false
    /** Grenades (QA). An opened chat shows only what its grenades left;
     * only a throw that comes while the chat is open flies (the last three of a pass, of the last 90 s). A throw is looked at
     * once per app run: the HE ones left unseen get their damage, the last five. */
    private fun throwFresh(before:List<ChatLine>,now:List<ChatLine>) {
        val had=before.mapTo(HashSet()) { it.key };val armed=nadesArmed;nadesArmed=true
        // Review 2026-11-10: each throw is looked at once by this screen (past 500 of them the app-wide memory forgot the old
        // ones and every pass worked their blasts out again), and the duds do nothing anywhere.
        val dud=duds(now)
        val unseen=now.filterIsInstance<ChatLine.Bubble>().filter { it.nade!=null && looked.add(it.key) && ChatNades.firstSight(it.key) && it.key !in dud }
        val live=if(!armed)emptyList() else unseen.filter { it.key !in had && (shown[it.key]?.ts ?: 0L)>System.currentTimeMillis()-90_000 }.takeLast(3)
        for(b in live)view.throwNade(b.nade ?: continue,b.key)
        for(b in unseen.filter { it.nade=="he" && it !in live }.takeLast(5))view.nadeAftermath(b.key)
    }
    private val looked=HashSet<String>()
    /** Review 2026-11-10 (a member could keep other phones busy): one throw of a member's per the group's time counts (owner
     * 2026-11-11: 30 s to 1 h, set by its managers; never under 3 s), the rest are duds. Told by the messages' own times, so
     * every phone with the same history has the same duds. */
    private fun duds(lines:List<ChatLine>):Set<String> {
        val last=HashMap<String,Long>();val out=HashSet<String>();val gap=maxOf(nades?.cooldownMs ?: NADE_GAP_MS,NADE_GAP_MS)
        for(b in lines) { if(b !is ChatLine.Bubble || b.nade==null)continue
            val m=shown[b.key] ?: continue;val prev=last[m.sender]
            if(prev!=null && m.ts-prev<gap)out.add(b.key) else last[m.sender]=m.ts }
        return out
    }
    /** When this person last threw one (on this phone's clock). */
    private var ownThrowAt=0L
    /** Why this account may not throw a grenade now, or null: the group's managers did not turn them on,
     * did not allow this member, or its time since the last throw is not up. */
    private fun nadeRefusal():String? {
        val r=nades
        if(r==null || !r.enabled)return activity.getString(R.string.chats_nade_off)
        if(!r.may(source.me))return activity.getString(R.string.chats_nade_not_yours)
        val thrown=shown.values.filter { it.sender==source.me && !it.deleted && !it.notice && it.editedAt==null && ChatNades.kind(it.text)!=null }.maxOfOrNull { it.ts } ?: 0L
        val left=maxOf(ownThrowAt,thrown)+r.cooldownMs-System.currentTimeMillis()
        return if(left<=0)null else activity.getString(R.string.chats_nade_wait,ChatNades.every(activity,((left+999)/1000).toInt()))
    }
    /** «@…» before the cursor in a group: the matching members above the composer; a tap puts "@token " in the text. */
    private fun offerMentions() {
        if(source.peer!=null || closed.get())return
        // Grenades (QA): "/" opens the menu of them all; a tap throws the one tapped.
        val kinds=if(editing==null && nades?.may(source.me)==true)ChatNades.offer(view.input.text?.toString().orEmpty()) else emptyList()
        view.setNadeMenu(kinds) { k -> view.input.setText("");send(ChatNades.command(k)) }
        if(kinds.isNotEmpty()) { view.setMentionChoices(emptyList()) { };return }
        val input=view.input;val at=input.selectionStart
        val q=if(at<0 || at!=input.selectionEnd)null else ChatMentions.typing(input.text?.subSequence(0,at)?.toString().orEmpty())
        val list=if(q==null)emptyList() else ChatMentions.candidates(q,members,source.me)
        view.setMentionChoices(list.map { it.name to it.handle }) { i ->
            val c=list.getOrNull(i) ?: return@setMentionChoices
            val now=input.selectionStart;val start=now-q!!.length-1
            if(start<0 || now>input.text.length)return@setMentionChoices
            input.text.replace(start,now,"@"+c.token+" ");view.setMentionChoices(emptyList()) { }
        }
    }
    /** The composer's send: a new text (with the reply it quotes) or the edit being made. */
    private fun send(typed:String) {
        // A comment goes first, then the forwarded messages.
        val forwards=pendingForward
        if(forwards!=null) { dropForward();sentSound();sendForwards(forwards,typed.takeIf { it.isNotBlank() });return }
        sendTyped(typed)
    }
    /** Main: the chat's sound of a message sent, when the chat's sounds are on. */
    private fun sentSound() { if(soundsOn)com.skammessenger.MessageSound.chat(activity,sent=true) }
    private fun sendTyped(typed:String) {
        val edit=editing;val reply=replyTo
        // A grenade's name in a group (QA) goes as its command, whichever of its names was typed.
        val nade=if(edit==null && source.peer==null)ChatNades.kind(typed) else null
        val text=if(nade!=null)ChatNades.command(nade) else typed
        // A grenade goes only with the managers' leave and once per the group's time.
        if(nade!=null) nadeRefusal()?.let { why -> toast(why);return }
        if(edit!=null) {
            revise(edit,JSONObject().put("type","text").put("text",text),text) { editing=null;view.hideBanner() }
            return
        }
        sentSound()
        val content=JSONObject().put("type","text").put("text",text)
        val replyRef=reply?.let { JSONObject().put("author",it.sender).put("logicalId",logicalOf(it)).put("quote",quote(quotedText(it))) }
        if(replyRef!=null)content.put("reply",replyRef)
        if(source.peer!=null) { queueText(text,replyRef);return }
        // A group text carries the members it tags (the server sees neither the text nor them).
        ChatMentions.collect(text,members,source.me).takeIf { it.isNotEmpty() }?.let { content.put("mentions",JSONArray(it)) }
        view.setMentionChoices(emptyList()) { }
        val logical=logicalId();val createdAt=nextCreatedAt();val key=source.me+":"+logical
        optimistic[key]=ChatLine.Bubble(key,true,text,ChatTime.clock(activity).format(java.util.Date(createdAt)),"pending",
            replyRef?.optString("quote"),nade=nade);showLines()
        if(nade!=null) { ownThrowAt=createdAt;if(ChatNades.firstSight(key)) { looked.add(key);view.throwNade(nade,key,own=true) } }
        replyTo=null;view.hideBanner()
        dispatch(logical,0,createdAt,content,restore=text,failed={ optimistic.remove(key);showLines() },
            held={ holdGroupText(key,logical,createdAt,text,replyRef,content.optJSONArray("mentions")) }) { settleAfterRead.add(key) }
    }
    /** Main: a group text the group could not take now ([HELD]) is written to the outbox (the same id and time, so it is never a
     * second message) and shown waiting; it goes from there when the line is back (pendingRows, the plugin's outbox pass). */
    private fun holdGroupText(key:String,logical:String,createdAt:Long,text:String,reply:JSONObject?,mentions:JSONArray?) {
        val group=groupOf()?.toLong() ?: run { optimistic.remove(key);showLines();if(view.input.text.isNullOrEmpty())view.setInput(text);return }
        val id=ByteArray(24).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val row=JSONObject().put("v",1).put("kind","text").put("id",id).put("ts",createdAt).put("nativeId",logical)
            .put("target",JSONObject().put("type","group").put("id",group)).put("text",text).put("parts",JSONArray()).put("state","waiting")
        if(reply!=null)row.put("nativeReply",reply)
        if(mentions!=null)row.put("nativeMentions",mentions)
        val pending="outbox:$id"
        optimistic.remove(key);optimistic[pending]=pendingLine(row);showLines()
        val accepted=source.run {
            val kept=runCatching { source.outboxPut(id,row.toString()) }.isSuccess;outboxDirty=true
            main.post {
                if(closed.get())return@post
                if(!kept) { optimistic.remove(pending);showLines();if(view.input.text.isNullOrEmpty())view.setInput(text);toast(activity.getString(R.string.chats_send_failed));return@post }
                settleAfterRead.add(pending);refresh()
            }
        }
        if(!accepted) { optimistic.remove(pending);view.input.setText(text);close() }
    }
    /** The text is written to the vault's outbox first (the page's
     * row format), the field is cleared, then it goes to the native queue; without a connection it stays in the chat with a
     * clock and is sent when the line comes back (and by the page at its next start). Only a failed local write keeps it. */
    private fun queueText(text:String,reply:JSONObject?) {
        val peer=source.peer ?: return
        val id=ByteArray(24).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val row=JSONObject().put("v",1).put("kind","text").put("id",id).put("ts",nextCreatedAt()).put("nativeId",logicalId())
            .put("target",JSONObject().put("type","dm").put("id",peer)).put("text",text).put("parts",org.json.JSONArray()).put("state","waiting")
        if(reply!=null)row.put("nativeReply",reply)
        view.input.setText("");replyTo=null;view.hideBanner()
        val key="outbox:$id"
        optimistic[key]=pendingLine(row);showLines()
        val accepted=source.run {
            val kept=runCatching { source.outboxPut(id,row.toString()) }.isSuccess;outboxDirty=true
            val online=kept && runCatching { source.online() || source.linked() || source.relayed() }.getOrDefault(false)
            main.post {
                if(closed.get())return@post
                if(!kept) { optimistic.remove(key);showLines();if(view.input.text.isNullOrEmpty())view.setInput(text);toast(activity.getString(R.string.chats_send_failed));return@post }
                // The written row is read first (its clock stays), then it goes: the network never holds the bubble back.
                settleAfterRead.add(key);refresh()
                if(online)source.run { sendRow(id,row);main.post { if(!closed.get())refresh() } }
            }
        }
        if(!accepted) { optimistic.remove(key);view.input.setText(text);close() }
    }
    /** The next revision of this account's own message (an edit or a tombstone); a retry keeps its time. */
    private fun revise(m:FoldedMessage,content:JSONObject,text:String?,failed:()->Unit={},done:()->Unit) {
        val identity=m.id+"\n"+(m.revision+1)+"\n"+content.optString("type")+"\n"+(text ?: "")
        val createdAt=pendingRevision?.takeIf { it.first==identity }?.second ?: nextCreatedAt().also { pendingRevision=identity to it }
        dispatch(logicalOf(m),m.revision+1,createdAt,content,restore=text,failed=failed) { pendingRevision=null;done() }
    }
    /** Queues [content] on the text thread; a failure says so and keeps [restore] in the field. */
    private fun dispatch(logicalId:String,revision:Long,createdAt:Long,content:JSONObject,restore:String?,failed:()->Unit={},
                         held:(()->Unit)?=null,done:()->Unit) {
        val accepted=source.run {
            val result=runCatching { source.sendContent(logicalId,revision,createdAt,content) }
            val error=result.exceptionOrNull();val refusal=result.getOrNull()
            main.post {
                if(closed.get())return@post
                if(refusal==HELD && held!=null)held()
                else if(refusal==HELD) {
                    // An edit or a deletion is not queued: it is tried again by hand.
                    failed()
                    if(restore!=null && view.input.text.isNullOrEmpty())view.setInput(restore)
                    toast(activity.getString(R.string.chats_send_failed))
                } else if(refusal!=null) {
                    // A group refused it for good (the page's groupRefusalText): the text stays in the field.
                    failed()
                    if(restore!=null && view.input.text.isNullOrEmpty())view.setInput(restore)
                    // A closed group (its owner's account deleted) or one that is gone says so in place of
                    // the composer, «Эта группа больше недоступна», instead of a pop-up at each try.
                    if(refusal=="group_closed" || refusal=="Group not found") { groupUnavailable() }
                    else toast(refusalText(refusal))
                } else if(error!=null) {
                    // Nothing was queued: the text goes back into the field (sending again is the same edit or a new message).
                    failed()
                    if(restore!=null && view.input.text.isNullOrEmpty())view.setInput(restore)
                    toast(activity.getString(R.string.chats_send_failed))
                } else { done();refresh() }
            }
        }
        if(!accepted) { if(restore!=null)view.input.setText(restore);close() }
    }

    /** The long-press menu: quick reactions, reply, copy, and for this account's own message edit and delete. */
    /** [m]'s quote over the field (the menu's «Ответить», a swipe); [keyboard]: the keyboard comes up too. */
    private fun startReply(m:FoldedMessage,keyboard:Boolean=false) {
        if(pendingForward!=null) { pendingForward=null;view.forwardPending=false }
        editing=null;replyTo=m
        // «В ответ <имя>» over the quote; own words «В ответ себе».
        val heading=if(m.sender==source.me)activity.getString(R.string.chats_reply_to_self) else activity.getString(R.string.chats_reply_to,label(m.sender))
        view.showBanner(heading,quotedText(m),"reply") { replyTo=null;view.hideBanner() }
        view.input.requestFocus()
        if(keyboard)keyboardSoon()
    }
    /** The keyboard for the field once this window has its focus back (S23 2026-11-19: asked right as the message menu's
     * dialog went, it was ignored and the quote stood with no keyboard). */
    private fun keyboardSoon() {
        view.input.postDelayed({ if(!closed.get()) { view.input.requestFocus()
            activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.showSoftInput(view.input,android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT) } },200)
    }
    /** The message's menu up now: a second quick tap opens no second one over it (Fold5 2026-11-19: two taps, two menus -
     * a reaction closed one and the other stayed). */
    private var menuDialog:android.app.Dialog?=null
    private fun menu(m:FoldedMessage) {
        if(closed.get() || m.deleted || menuDialog?.isShowing==true)return
        val mine=m.sender==source.me
        val dialog=held(android.app.Dialog(activity,android.R.style.Theme_DeviceDefault_Dialog_NoActionBar));menuDialog=dialog
        val sheet=android.widget.LinearLayout(activity).apply {
            orientation=android.widget.LinearLayout.VERTICAL;setPadding(ui.dp(12),ui.dp(12),ui.dp(12),ui.dp(16))
            background=ui.card(24,ui.surface)
        }
        if(!m.notice) {
            val mineNow=reactionsShown[m.id]?.get(source.me)
            val row=android.widget.LinearLayout(activity).apply { orientation=android.widget.LinearLayout.HORIZONTAL;gravity=android.view.Gravity.CENTER }
            for(emoji in listOf("👍","❤️","😂","😮","😢","🔥")) row.addView(android.widget.TextView(activity).apply {
                text=emoji;textSize=24f;typeface=ui.bodyFont;gravity=android.view.Gravity.CENTER;setPadding(ui.dp(6),ui.dp(6),ui.dp(6),ui.dp(6))
                if(emoji==mineNow)background=ui.card(18,ui.surface2)
                contentDescription=emoji
                setOnClickListener {
                    dialog.dismiss()
                    // Tapping the same emoji again removes it (an empty emoji), as on the page.
                    val content=JSONObject().put("type","reaction").put("target",JSONObject().put("author",m.sender).put("logicalId",logicalOf(m)))
                        .put("emoji",if(emoji==mineNow)"" else emoji)
                    dispatch(logicalId(),0,nextCreatedAt(),content,restore=null) { }
                }
            },android.widget.LinearLayout.LayoutParams(0,android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,1f))
            sheet.addView(row)
        }
        // One list, an icon before each item, as Telegram's message menu.
        fun action(label:Int,icon:String,danger:Boolean=false,run:()->Unit) = sheet.addView(android.widget.LinearLayout(activity).apply {
            orientation=android.widget.LinearLayout.HORIZONTAL;gravity=android.view.Gravity.CENTER_VERTICAL
            setPadding(ui.dp(14),ui.dp(12),ui.dp(14),ui.dp(12));minimumHeight=ui.dp(48)
            background=android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf((ui.accent and 0xffffff) or 0x33000000),null,
                android.graphics.drawable.GradientDrawable().apply { setColor(android.graphics.Color.WHITE);cornerRadius=ui.dp(14).toFloat() });isClickable=true;isFocusable=true
            contentDescription=activity.getString(label)
            addView(android.widget.ImageView(activity).apply { setImageDrawable(ui.icon(icon,if(danger)ui.danger else ui.muted))
                importantForAccessibility=android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO },android.widget.LinearLayout.LayoutParams(ui.dp(22),ui.dp(22)))
            addView(ui.text(activity.getString(label),17f).apply { if(danger)setTextColor(ui.danger)
                importantForAccessibility=android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO },
                android.widget.LinearLayout.LayoutParams(0,android.view.ViewGroup.LayoutParams.WRAP_CONTENT,1f).apply { leftMargin=ui.dp(16) })
            setOnClickListener { dialog.dismiss();run() }
        })
        if(!m.notice || m.isCall) action(R.string.chats_reply,"reply") { startReply(m,keyboard=true) } // the keyboard comes up to type the answer (Fold5 2026-11-19)
        // The message's first link from its menu too (review 2026-10-21: TalkBack reaches the menu, not a link in the text).
        if(!m.notice && !m.isInvite)MessageText.links(m.text.orEmpty()).firstOrNull()?.let { l -> action(R.string.chats_link_menu,"globe") { openLink(l) } }
        if(!m.text.isNullOrEmpty() && !m.notice) action(R.string.chats_copy,"copy") {
            val clip=activity.getSystemService(android.content.ClipboardManager::class.java)
            clip?.setPrimaryClip(android.content.ClipData.newPlainText("SKAM",m.text))
            toast(activity.getString(R.string.chats_copied))
        }
        val lineKey=shown.entries.firstOrNull { it.value===m }?.key
        val photoIds=(lastLines.firstOrNull { it.key==lineKey } as? ChatLine.Bubble)?.let { b -> b.album?.map { it.id } ?: listOfNotNull(b.photoId) }.orEmpty().filter { keys.containsKey(it) }
        if(photoIds.isNotEmpty()) action(R.string.photo_menu_save,"download") { savePhotos(photoIds) }
        if(!m.notice && !m.isInvite) action(R.string.chats_forward,"forward") { forward(listOf(m)) }
        if(mine && !m.notice && m.mediaKind==null && System.currentTimeMillis()-m.ts<=NativeRowFold.EDIT_WINDOW_MS) action(R.string.chats_edit,"pencil") {
            if(pendingForward!=null) { pendingForward=null;view.forwardPending=false }
            replyTo=null;editing=m
            view.showBanner(activity.getString(R.string.chats_editing),m.text.orEmpty(),"pencil") { editing=null;view.hideBanner();view.input.setText("") }
            view.setInput(m.text.orEmpty())
            // The keyboard comes up to edit (Fold5 2026-11-19: the words were in the field and no keyboard).
            view.input.requestFocus();keyboardSoon()
        }
        // Pinned on top for both sides; in a group by its owner and administrators.
        if(PINS_SEND && !m.notice && !m.deleted && !m.isInvite && (source.peer!=null || source.me in moderatorsKnown)) {
            val on=pinnedId!=m.id
            action(if(on)R.string.chats_pin else R.string.chats_unpin,if(on)"pin" else "pin-off") { pinMessage(m.sender,logicalOf(m),on) }
        }
        if(lineKey!=null && (!m.notice || m.isCall)) action(R.string.chats_select,"select") { if(!closed.get()) { selected.add(lineKey);showLines() } }
        if(!m.isInvite) action(R.string.chats_delete,"trash",danger=true) { askDelete(listOf(m)) }
        if(spotlight(m,dialog,sheet))return
        SheetLook.apply(sheet,ui);dialog.setContentView(sheet)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            setGravity(android.view.Gravity.BOTTOM);setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT,android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            com.skammessenger.ScreenCapturePolicy.follow(activity,this)
        }
        dialog.window?.setWindowAnimations(R.style.SkamSheetWindow) // it slides back down when it goes
        dialog.show();Motion.sheetUp(sheet,dialog) // The page's sheet-up / context-in.
    }
    /** The header's name, line and photo read (the text thread first), then shown. */
    private fun readHeader() {
        val side=(36f*activity.resources.displayMetrics.density).toInt()
        source.runFirst { val name=runCatching { source.title() }.getOrNull();val sub=runCatching { source.subtitle() }.getOrDefault(activity.getString(R.string.chats_encrypted))
            val photo=runCatching { ChatAvatar.decode(source.photo(),side) }.getOrNull()
            main.post { if(!closed.get()) { subtitle=sub;val shown=name ?: activity.getString(R.string.chats_no_name);view.setTitle(shown,shownSub(sub))
                view.avatar.set(shown.trim().take(1).uppercase(),AvatarTone.colors(source.avatarId),photo)
                headerTitle=shown;headerPhoto=photo } } }
    }
    private var adding=false
    /** «Добавить в контакты» (the contact card's own exchange): what came of it is told, the bar goes once it is done. */
    private fun addContact() {
        if(adding || closed.get())return
        adding=true;view.setAddContact(true,busy=true) { }
        val accepted=source.run {
            val stage=runCatching { source.addContact() }.getOrNull()
            main.post {
                adding=false;if(closed.get())return@post
                toast(activity.getString(when(stage) { "applied" -> R.string.contact_added;"pending" -> R.string.contact_pending_add
                    "conflict" -> R.string.contact_conflict;"deleted" -> R.string.peer_deleted_write;"blocked" -> R.string.peer_blocked_write
                    else -> R.string.contact_failed }))
                view.setAddContact(stage==null || stage=="conflict") { addContact() }
                if(stage=="deleted" || stage=="blocked")main.post(writeCheck)
                if(stage!=null)runCatching { source.contactChanged() }
                refresh()
            }
        }
        if(!accepted)adding=false
    }
    /** The page's .chat-empty-hint: nothing written yet, and who sees what will be. */
    /** The empty chat's words are shown (its lines were read and none is a message). */
    private var emptyShown=false
    /** «Сообщений пока нет» and what to do - nothing to do where writing is barred (2026-11-19: a closed group said «Напишите
     * первое сообщение» above «Эта группа больше недоступна»). */
    private fun emptyHint():CharSequence=android.text.SpannableStringBuilder().apply {
        // «Избранное» (the chat with oneself) says what it is for, in one line.
        if(source.peer!=null && source.peer==source.me) { append(activity.getString(R.string.saved_empty));return@apply }
        append(activity.getString(R.string.chats_empty_title),android.text.style.StyleSpan(android.graphics.Typeface.BOLD),android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if(writeShown==null) { append("\n");append(activity.getString(if(source.peer==null)R.string.chats_empty_group else R.string.chats_empty_direct)) }
    }
    /** A link in a message (messages.js renderLinkedText): an e-mail opens the mail app; a web one asks first, naming the
     * host it really goes to and the whole address, then opens in the browser. */
    private fun openLink(link:MessageText.Link) {
        if(closed.get())return
        // An invite link to this server's group asks «Вступить в группу?», as a tap on its bubble does (emulators 2026-11-19:
        // a tap on the underlined link itself offered the browser).
        if(!link.email && runCatching { source.groupLink(link.href) }.getOrDefault(false))return
        // A SKAM profile link opens the person in the app, not the browser.
        if(!link.email && ContactShare.code(link.href)?.let { code -> runCatching { source.profileLink(code) }.getOrDefault(false) }==true)return
        val go={ runCatching { activity.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,android.net.Uri.parse(link.href).normalizeScheme())
            .addCategory(android.content.Intent.CATEGORY_BROWSABLE)) }.onFailure { toast(activity.getString(R.string.chats_link_failed)) } }
        if(link.email) { go();return }
        // A disguised link says what it really is before it opens.
        val warn=runCatching { com.skammessenger.antifraud.AntifraudCheck.linkWarning(activity,link.href) }.getOrNull()
        android.app.AlertDialog.Builder(activity).setTitle(if(warn!=null)R.string.af_sheet_title else R.string.chats_link_title)
            .setMessage(if(warn!=null)warn+"\n\n"+link.href else activity.getString(R.string.chats_link_text,link.host,link.href))
            .setNegativeButton(R.string.chats_cancel,null)
            .setPositiveButton(if(warn!=null)R.string.af_open_anyway else R.string.chats_link_open) { _,_ -> if(!closed.get())go() }
            .create().let(::held).also { d -> ui.showSteady(d) }
    }
    /** The page's message spotlight (message-spotlight.js, the tone skin): the chat dims, the message stands where it was
     * over it and the menu opens beside it (spotlight-in, context-in); a tap on the dim closes it. False: the message is not
     * on the screen (the sheet from below then). The copy of the bubble is wiped with the menu. */
    private fun spotlight(m:FoldedMessage,dialog:android.app.Dialog,sheet:android.widget.LinearLayout):Boolean {
        val key=shown.entries.firstOrNull { it.value===m }?.key ?: return false
        val row=view.rowFor(key) ?: return false
        val bubble=(row as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).map { g.getChildAt(it) }.maxByOrNull { it.width*it.height } } ?: row
        if(bubble.width<=0 || bubble.height<=0)return false
        // The copy and the whole menu must fit between the bars (review 2026-10-21: a tall message or landscape cut it off).
        val width=minOf(ui.dp(300),activity.resources.displayMetrics.widthPixels-ui.dp(16))
        sheet.measure(android.view.View.MeasureSpec.makeMeasureSpec(width,android.view.View.MeasureSpec.EXACTLY),android.view.View.MeasureSpec.UNSPECIFIED)
        val bars=androidx.core.view.ViewCompat.getRootWindowInsets(view)?.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        val room=activity.resources.displayMetrics.heightPixels-(bars?.top ?: 0)-(bars?.bottom ?: 0)-ui.dp(24)
        if(bubble.height+ui.dp(8)+sheet.measuredHeight>room)return false
        val shot=runCatching { android.graphics.Bitmap.createBitmap(bubble.width,bubble.height,android.graphics.Bitmap.Config.ARGB_8888) }.getOrNull() ?: return false
        bubble.draw(android.graphics.Canvas(shot))
        val at=IntArray(2);bubble.getLocationOnScreen(at)
        val mine=m.sender==source.me
        val root=android.widget.FrameLayout(activity).apply { setBackgroundColor(android.graphics.Color.argb(158,0,0,0));isClickable=true;setOnClickListener { dialog.dismiss() } }
        val copy=android.widget.ImageView(activity).apply { setImageBitmap(shot);importantForAccessibility=android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        val column=android.widget.LinearLayout(activity).apply { orientation=android.widget.LinearLayout.VERTICAL;isClickable=true
            gravity=if(mine)android.view.Gravity.END else android.view.Gravity.START }
        column.addView(copy,android.widget.LinearLayout.LayoutParams(bubble.width,bubble.height))
        column.addView(sheet,android.widget.LinearLayout.LayoutParams(width,android.view.ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin=ui.dp(8) })
        root.addView(column,android.widget.FrameLayout.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT,android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT,android.view.ViewGroup.LayoutParams.MATCH_PARENT)
            addFlags(android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS);com.skammessenger.ScreenCapturePolicy.follow(activity,this)
            clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setWindowAnimations(R.style.SkamFadeWindow)
        }
        dialog.setOnDismissListener { dialogs.remove(dialog);copy.setImageDrawable(null);if(shot.isMutable)shot.eraseColor(0);shot.recycle();blurChat(false) }
        column.visibility=android.view.View.INVISIBLE
        if(Motion.enabled())root.alpha=0f // no full dim for a frame before it fades in
        dialog.show()
        // Placed once measured: the message where it stood (the window's own offset taken off), the menu below it, the whole
        // kept between the system bars.
        column.post {
            if(!dialog.isShowing)return@post
            val origin=IntArray(2);root.getLocationOnScreen(origin)
            val bars=androidx.core.view.ViewCompat.getRootWindowInsets(root)?.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            val gap=ui.dp(8);val maxBottom=root.height-gap-(bars?.bottom ?: 0);val minTop=gap+(bars?.top ?: 0)
            val lp=column.layoutParams as android.widget.FrameLayout.LayoutParams
            val left=(if(mine)at[0]+bubble.width-column.width else at[0])-origin[0]
            lp.leftMargin=left.coerceIn(gap,maxOf(gap,root.width-column.width-gap))
            lp.topMargin=(at[1]-origin[1]).coerceIn(minTop,maxOf(minTop,maxBottom-column.height))
            column.layoutParams=lp
            column.visibility=android.view.View.VISIBLE
            blurChat(true)
            if(Motion.enabled()) {
                val ease=android.view.animation.PathInterpolator(.32f,.72f,0f,1f)
                root.alpha=0f;root.animate().alpha(1f).setDuration(160).start()
                copy.translationY=ui.dp(6).toFloat();copy.animate().translationY(0f).setDuration(200).setInterpolator(ease).start()
                sheet.alpha=0f;sheet.scaleX=.96f;sheet.scaleY=.96f;sheet.pivotX=if(mine)sheet.width.toFloat() else 0f;sheet.pivotY=0f
                sheet.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).setInterpolator(ease).start()
            }
        }
        return true
    }

    private var blur:android.animation.ValueAnimator?=null
    /**
     * The chat behind the spotlight blurred (message-spotlight.js: backdrop-filter blur(6px) under the dim). Android 12 and later; older phones keep the dim alone.
     */
    private fun blurChat(on:Boolean) {
        if(android.os.Build.VERSION.SDK_INT<31)return
        blur?.cancel();blur=null
        val target=view
        val full=ui.dp(6).toFloat()
        val set={ r:Float -> target.setRenderEffect(if(r<.5f)null else android.graphics.RenderEffect.createBlurEffect(r,r,android.graphics.Shader.TileMode.CLAMP)) }
        if(!Motion.enabled() || closed.get()) { set(if(on && !closed.get())full else 0f);return }
        blur=android.animation.ValueAnimator.ofFloat(if(on)0f else full,if(on)full else 0f).apply { duration=if(on)160 else 140
            addUpdateListener { set(it.animatedValue as Float) };start() }
    }
    /** The page shows something over everything (its call screen, a sheet it opened for this chat): the chat steps aside
     * and comes back when it is gone. Back goes to the page meanwhile. Main thread. */
    /** The page's chat look: the colour and size at once, the photo background from the vault when it is chosen. Owner
     * 2026-10-28: no «Матрица 3D» any more - the chat stands on the theme's own ground. */
    private fun applyLook() {
        source.look { look ->
            if(closed.get() || look==null)return@look
            val color=look.optString("color").takeIf { Regex("#[0-9a-fA-F]{6}").matches(it) }?.let { android.graphics.Color.parseColor(it) }
            val scale=look.optDouble("scale",1.0).toFloat().takeIf { it.isFinite() } ?: 1f
            val density=activity.resources.displayMetrics.density
            ground.setPhoto(look.optString("background")=="photo")
            when(look.optString("background")) {
                "dots" -> view.setLook(color,ChatBackdrop.dots(ui.ground,ui.muted,density),scale)
                "photo" -> {
                    view.setLook(color,null,scale)
                    val side=maxOf(activity.resources.displayMetrics.widthPixels,activity.resources.displayMetrics.heightPixels)
                    source.run {
                        val bytes=runCatching { source.backgroundPhoto() }.getOrNull()
                        val bitmap=bytes?.let { b -> try { ChatMedia.decode(b,side) } catch(_:Throwable) { null } finally { b.fill(0) } }
                        main.post { if(!closed.get() && bitmap!=null)view.setLook(color,ChatBackdrop.photo(ui.ground,bitmap),scale) }
                    }
                }
                else -> view.setLook(color,null,scale)
            }
        }
    }
    /** The chat shows message [key] (the shared media of its panel): now when it is drawn, else once it is. */
    @Volatile private var focusKey:String?=null
    /** The chat's «⋮» → «Поиск по сообщениям». */
    fun startSearch() { if(!closed.get() && ::view.isInitialized)view.startSearch() }
    fun focus(key:String) { if(closed.get())return;if(lastLines.any { it.key==key })view.scrollTo(key) else focusKey=key }
    /** Over everything again (a list mounted later must not hide the chat; review 9). */
    fun raise() { if(!closed.get())cover.bringToFront() }
    /** Main: the chat's name or photo may have changed (its group panel closed, its contact renamed on the card): the header
     * is read again, and a group's requests' bar too. */
    fun headerChanged() { if(!closed.get()) { readHeader();recheckWrite() } }
    fun setCovered(covered:Boolean) {
        if(closed.get())return
        val was=cover.visibility!=View.VISIBLE
        cover.visibility=if(covered)View.GONE else View.VISIBLE;if(covered)Motion.stepAside(cover)
        back?.isEnabled=!covered
        // Back from the group's panel the header kept the old name (and photo) until the chat was opened again.
        if(was && !covered)readHeader()
        if(covered) { view.closeSearch();view.closeEmoji();ChatInsets.hideKeyboard(cover);dropVoice() }
    }
    private var stopPhotoSignal:(()->Unit)?=null
    /** The list's width this chat stands beside (0: the whole window), -1 before it is placed. */
    private var paneLeft=-1
    private val paneWatch=View.OnLayoutChangeListener { _,l,_,r,_,ol,_,orr,_ -> if(r-l!=orr-ol)main.post { fitPane() } }
    private fun fitPane() {
        if(closed.get())return
        val parent=cover.parent as? View ?: return
        val left=TwoPane.listWidth(activity,parent.width.takeIf { it>0 } ?: activity.resources.displayMetrics.widthPixels)
        if(left==paneLeft)return
        // Unfolded with the chat open: the list it covered (moved aside and dimmed by pushIn) comes back beside it.
        if(left>0 && paneLeft==0)Motion.stepAside(cover)
        paneLeft=left
        cover.layoutParams=FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT).apply { leftMargin=left }
    }
    override fun close() {
        if(!closed.compareAndSet(false,true))return
        (cover.parent as? View)?.removeOnLayoutChangeListener(paneWatch)
        stopPhotoSignal?.invoke();stopPhotoSignal=null
        stopChange();stopDelivery();stopLink()
        // How often the open chat read.
        if(com.skammessenger.BuildConfig.QA_BUILD)runCatching { android.util.Log.w("SKAM","timing: chat passes "+passes+" in "+
            (android.os.SystemClock.elapsedRealtime()-openedAt)/1000+" s") }
        main.post { captureHold?.let { h -> runCatching { h.close() } };captureHold=null } // The group's screenshot ban goes with it.
        // A background first look (prewarm) has no view and was never counted as open (S23 2026-10-26: its failed pass at a
        // sign-in closed it and the view's teardown crashed the app).
        if(headless) {
            val finish={ main.removeCallbacks(poll);stopWatch();mediaThread.shutdownNow();keepThread.shutdownNow();ground.release()
                photos.clear();keys=emptyMap();attachments=emptyMap();mediaToken=null;onClosed() }
            if(Looper.myLooper()==Looper.getMainLooper())finish() else main.post { finish() }
            return
        }
        if(Open.count>0)Open.count--
        Open.keys.remove(cacheKey)
        source.peer?.let { p -> if(com.skammessenger.history.NativeIntakeFocus.peer==p)com.skammessenger.history.NativeIntakeFocus.peer=null }
        groupOf()?.toLongOrNull()?.let { g -> if(com.skammessenger.history.NativeIntakeFocus.group==g)com.skammessenger.history.NativeIntakeFocus.group=null }
        frames.closed=true
        reviewTemp?.let { u -> runCatching { activity.contentResolver.delete(u,null,null) } };reviewTemp=null
        sweepCamera()
        val finish={
            main.removeCallbacks(poll);stopWatch();main.removeCallbacks(typingEnd);main.removeCallbacks(presenceTick);stopTyping();if(::view.isInitialized)view.closeSearch();ChatInsets.hideKeyboard(cover)
            dropVoice();VoicePlayback.unlisten(voiceChanged) // A voice message playing goes on.
            // At once, no exit animation (review 2026-10-21: a lock must not leave a message's copy on screen while it fades).
            for(d in ArrayList(dialogs))runCatching { d.window?.setWindowAnimations(0);d.dismiss() };dialogs.clear()
            photoReview?.close();photoReview=null
            mediaThread.shutdownNow();keepThread.shutdownNow();ChatMedia.forget()
            for(v in queuedVoices.toList()) { queuedVoices.remove(v);if(v.taken.compareAndSet(false,true))v.wipe() }
            // The decrypted photos' pixels are cleared now, not left to the collector; the media keys and the token go too.
            // ...once the screen has slid away (it still draws them while it goes - Motion.pushOut).
            val shownPhotos=ArrayList(photos.values)
            for(g in gifs.values)(g as? android.graphics.drawable.Animatable)?.stop();gifs.clear()
            photos.clear();keys=emptyMap();attachments=emptyMap();mediaToken=null
            back?.remove();back=null
            activity.lifecycle.removeObserver(observer);ground.release()
            if(::view.isInitialized)view.input.setText("")
            stopInsets();Motion.pushOut(cover) {
                (cover.parent as? ViewGroup)?.removeView(cover)
                for(b in shownPhotos)runCatching { if(!b.isRecycled) { if(b.isMutable)b.eraseColor(0);b.recycle() } }
                if(::view.isInitialized)runCatching { view.clearPreviews() } // The senders' blurred previews too (review).
            }
            onClosed()
        }
        if(Looper.myLooper()==Looper.getMainLooper())finish() else main.post { finish() }
    }
}
